package simple.hook.wahost.plugin

import android.app.Activity
import android.app.NotificationChannel
import android.app.NotificationManager
import android.content.Context
import android.os.Handler
import android.os.Looper
import android.widget.Toast
import bsh.Interpreter
import dalvik.system.InMemoryDexClassLoader
import de.robv.android.xposed.XC_MethodHook
import de.robv.android.xposed.XposedBridge
import me.hd.wauxv.data.bean.info.ContactLabelBean
import me.hd.wauxv.data.bean.info.FriendInfo
import me.hd.wauxv.data.bean.info.GroupInfo
import simple.hook.wahost.core.CurrentConversation
import simple.hook.wahost.core.DexResolver
import simple.hook.wahost.core.Logger
import simple.hook.wahost.core.Reflect
import simple.hook.wahost.core.SelfInfo
import simple.hook.wahost.core.WeChatContacts
import simple.hook.wahost.core.WeChatMediaSender
import simple.hook.wahost.core.WeChatSender
import simple.hook.wahost.core.WeChatVoiceSender
import java.io.File
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL
import java.util.concurrent.Executors
import java.lang.reflect.Constructor
import java.lang.reflect.Member
import java.lang.reflect.Method
import java.lang.reflect.Modifier
import java.net.URLClassLoader
import java.nio.ByteBuffer

/**
 * WA 全局 API 的宿主实现(桥对象)。
 *
 * 插件解释器启动时先执行一段 prelude 脚本(见 PluginHost.PRELUDE),把 WA 的全局函数
 * (log/toast/sendText/...)定义为对本桥的转发,脚本即可按 WA 文档的方式调用。
 *
 * 已实现范围见项目 README 的「WA API 兼容清单」。
 */
class WaApiBridge(
    val pluginId: String,
    private val pluginDir: File,
    private val config: PluginConfig,
    private val hostLoader: ClassLoader,
    private val resolver: DexResolver?,
    private val interpreterProvider: () -> Interpreter?,
    private val onHookRegistered: (HookHandle) -> Unit,
    private val onAddClassLoader: (ClassLoader) -> Unit = {}
) {

    private val mainHandler = Handler(Looper.getMainLooper())

    private fun app(): android.app.Application? = DexResolver.hostApp()

    // ===== 日志 / 提示 / 通知 =====

    fun log(msg: Any?) {
        Logger.i("[$pluginId] ${msg?.toString() ?: "null"}")
    }

    fun toast(text: String) {
        mainHandler.post {
            runCatching {
                app()?.let { Toast.makeText(it, "[$pluginId] $text", Toast.LENGTH_SHORT).show() }
            }
        }
    }

    fun notify(title: String, text: String) {
        runCatching {
            val ctx = app() ?: return
            val nm = ctx.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
            val channelId = "wahost_plugin_$pluginId"
            nm.createNotificationChannel(
                NotificationChannel(channelId, "WAHost 插件 $pluginId", NotificationManager.IMPORTANCE_DEFAULT)
            )
            val notification = android.app.Notification.Builder(ctx, channelId)
                .setContentTitle("[$pluginId] $title")
                .setContentText(text)
                .setSmallIcon(android.R.drawable.ic_dialog_info)
                .setAutoCancel(true)
                .build()
            nm.notify(channelId.hashCode(), notification)
        }
    }

    fun delay(millis: Long, action: Runnable) {
        mainHandler.postDelayed({ runCatching { action.run() } }, millis)
    }

    fun getTopActivity(): Activity? {
        return runCatching {
            val at = Class.forName("android.app.ActivityThread")
                .getMethod("currentActivityThread").invoke(null) ?: return null
            @Suppress("UNCHECKED_CAST")
            val activities = Reflect.getField(at, "mActivities") as? Map<Any, Any> ?: return null
            for (record in activities.values) {
                val paused = Reflect.getField(record, "paused") as? Boolean ?: true
                if (!paused) {
                    return Reflect.getField(record, "activity") as? Activity
                }
            }
            null
        }.getOrNull()
    }

    // ===== 脚本加载 =====

    fun eval(code: String): Any? {
        val interp = interpreterProvider() ?: return null
        return runCatching {
            DialectPreprocessor.evalCompat(interp, code, "$pluginId/eval")
        }.getOrElse {
            Logger.e("[$pluginId] eval 失败", it)
            null
        }
    }

    /** loadJava:相对路径以 pluginDir 为基准(同 WA 文档)。源码同样过方言预处理器。 */
    fun loadJava(path: String) {
        val interp = interpreterProvider() ?: return
        val file = if (File(path).isAbsolute) File(path) else File(pluginDir, path)
        if (!file.exists()) {
            Logger.w("[$pluginId] loadJava 文件不存在: ${file.absolutePath}")
            return
        }
        runCatching {
            DialectPreprocessor.evalCompat(interp, file.readText(), "$pluginId/${file.name}")
        }.onFailure { Logger.e("[$pluginId] loadJava 失败: ${file.name}", it) }
    }

    fun loadJar(path: String) {
        val file = if (File(path).isAbsolute) File(path) else File(pluginDir, path)
        runCatching {
            val loader = URLClassLoader(arrayOf(file.toURI().toURL()), hostLoader)
            onAddClassLoader(loader)
        }.onFailure { Logger.e("[$pluginId] loadJar 失败", it) }
    }

    fun loadDex(path: String) {
        val file = if (File(path).isAbsolute) File(path) else File(pluginDir, path)
        runCatching {
            val loader = InMemoryDexClassLoader(ByteBuffer.wrap(file.readBytes()), hostLoader)
            onAddClassLoader(loader)
        }.onFailure { Logger.e("[$pluginId] loadDex 失败", it) }
    }

    fun reloadPlugin(): Boolean {
        // PluginHost.reloadPlugin 内部只把重载提交到专用加载线程,不阻塞调用方
        return runCatching { PluginHost.reloadPlugin(pluginId) }.getOrDefault(false)
    }

    // ===== 配置(PluginConfigMethod) =====

    fun getString(key: String, def: String): String = config.getString(key, def)
    fun putString(key: String, value: String) = config.putString(key, value)
    fun getStringSet(key: String, def: Set<String>): Set<String> = config.getStringSet(key, def)
    fun putStringSet(key: String, value: Set<String>) = config.putStringSet(key, value)
    fun getBoolean(key: String, def: Boolean): Boolean = config.getBoolean(key, def)
    fun putBoolean(key: String, value: Boolean) = config.putBoolean(key, value)
    fun getInt(key: String, def: Int): Int = config.getInt(key, def)
    fun putInt(key: String, value: Int) = config.putInt(key, value)
    fun getFloat(key: String, def: Float): Float = config.getFloat(key, def)
    fun putFloat(key: String, value: Float) = config.putFloat(key, value)
    fun getLong(key: String, def: Long): Long = config.getLong(key, def)
    fun putLong(key: String, value: Long) = config.putLong(key, value)

    // ===== 消息(PluginMsgMethod 子集) =====

    /**
     * sendText:经宿主 WeChatSender(NetSceneSendMsg + NetSceneQueue)发送。
     * 异步提交:返回 true 表示已提交到宿主发送线程,构造场景与入队在后台
     * 完成,成败看日志(WA 文档本就是 void/回调形态,语义兼容)。
     */
    fun sendText(talker: String, content: String): Boolean {
        return WeChatSender.sendText(talker, content)
    }

    /**
     * insertSystemMsg:WA 文档的 createTime 传毫秒(System.currentTimeMillis()),
     * 微信 message 表的 createTime 本就是毫秒,原样往下传。旧实现误换算成秒,
     * 消息被排到聊天记录最顶端,表现为插入了却看不见。
     * 与 sendText 一样异步提交:返回 1 表示已提交到宿主发送线程(入库在
     * 后台完成,成败看日志),0 表示参数非法未提交(WA 返回插入后的
     * msgId,宿主用 1/0 表示已提交/未提交)。
     */
    fun insertSystemMsg(talker: String, content: String, createTimeMs: Long): Long {
        return if (WeChatSender.insertSystemMsg(talker, content, createTimeMs)) 1L else 0L
    }

    /**
     * sendImage:经 ImgUpload 特性服务发送本地图片(见 WeChatMediaSender)。
     * 异步提交:返回 true 表示已提交(参数/文件/定位的同步校验已过),
     * 实际发送成败看日志。
     */
    fun sendImage(talker: String, sendPath: String): Boolean {
        return WeChatMediaSender.sendImage(talker, sendPath)
    }

    /**
     * sendImage(talker, path, msgId):WA 语义为图片引用发送。宿主暂无图片
     * 引用的实证通道,降级为普通图片发送(图片本身可达,引用关系缺失)并打日志。
     */
    fun sendImage(talker: String, sendPath: String, msgId: Long): Boolean {
        if (msgId > 0) {
            Logger.w("[$pluginId] sendImage 引用图暂不支持引用关系,按普通图片发送 msgId=$msgId")
        }
        return WeChatMediaSender.sendImage(talker, sendPath)
    }

    /** sendImage(talker, path, appId):appId 暂未透传,降级普通图片发送并打日志。 */
    fun sendImageWithAppId(talker: String, sendPath: String, appId: String): Boolean {
        if (appId.isNotEmpty()) {
            Logger.w("[$pluginId] sendImage appId 暂未透传,按普通图片发送 appId=$appId")
        }
        return WeChatMediaSender.sendImage(talker, sendPath)
    }

    /**
     * sendVideo:经微信 ImportMultiVideo 导入线程发送本地视频。
     * 异步提交语义同 sendImage。
     */
    fun sendVideo(talker: String, sendPath: String): Boolean {
        return WeChatMediaSender.sendVideo(talker, sendPath)
    }

    /**
     * sendQuoteMsg:原生引用文本(WA 签名 (talker, content, msgId))。
     * 异步提交语义同 sendImage(查被引用消息在后台线程做)。
     */
    fun sendQuoteMsg(talker: String, content: String, msgId: Long): Boolean {
        return WeChatMediaSender.sendQuoteMsg(talker, content, msgId)
    }

    /**
     * revokeMsg:按本地 msgId 撤回自己发出的消息。
     * 异步提交语义同 sendImage(查消息+入队在后台线程做)。
     */
    fun revokeMsg(msgId: Long): Boolean {
        return WeChatMediaSender.revokeMsg(msgId)
    }

    /**
     * sendEmoji:经 EmojiMgrImpl 特性服务发送本地表情文件(见 WeChatVoiceSender)。
     * 异步提交:返回 true 表示已提交,实际发送成败看日志。
     */
    fun sendEmoji(talker: String, sendPath: String): Boolean {
        return WeChatVoiceSender.sendEmoji(talker, sendPath)
    }

    /** sendEmoji(talker, path, msgId):WA 语义为表情引用,宿主降级普通表情发送并打日志。 */
    fun sendEmoji(talker: String, sendPath: String, msgId: Long): Boolean {
        return WeChatVoiceSender.sendEmoji(talker, sendPath, msgId)
    }

    /**
     * sendVoice:经 VoiceLogic + SceneVoiceService 发送本地语音文件
     * (silk/amr,见 WeChatVoiceSender)。无时长重载按 0 传入。
     * 异步提交语义同 sendEmoji。
     */
    fun sendVoice(talker: String, sendPath: String): Boolean {
        return WeChatVoiceSender.sendVoice(talker, sendPath)
    }

    /** sendVoice(talker, path, duration):duration 单位秒(WA 文档)。 */
    fun sendVoice(talker: String, sendPath: String, duration: Int): Boolean {
        return WeChatVoiceSender.sendVoice(talker, sendPath, duration)
    }

    // ===== 联系人 / 群聊(PluginContactMethod 子集,数据走 WeChatContacts 查库) =====

    fun getFriendList(): List<FriendInfo> = WeChatContacts.getFriendList()

    fun getGroupList(): List<GroupInfo> = WeChatContacts.getGroupList()

    fun getGroupMemberList(groupWxid: String): List<String> =
        WeChatContacts.getGroupMemberList(groupWxid)

    /** getDisplayName(wxid):备注 > 昵称 > wxid(群聊为群名)。 */
    fun getDisplayName(wxid: String): String = WeChatContacts.getDisplayName(wxid)

    /** getDisplayName(wxid, roomId):群内显示名 > 备注 > 昵称 > wxid。 */
    fun getDisplayName(wxid: String, roomId: String): String =
        WeChatContacts.getDisplayName(wxid, roomId)

    /** getFriendName(wxid):综合名称,备注 > 昵称 > wxid(同 getDisplayName)。 */
    fun getFriendName(wxid: String): String = WeChatContacts.getFriendName(wxid)

    /** getFriendName(wxid, roomId):群内显示名 > 备注 > 昵称 > wxid(参数序容错见 WeChatContacts)。 */
    fun getFriendName(wxid: String, roomId: String): String =
        WeChatContacts.getFriendName(wxid, roomId)

    /** getFriendDisplayName(wxid):语料单参形态,等同 getDisplayName(wxid)。 */
    fun getFriendDisplayName(wxid: String): String =
        WeChatContacts.getFriendDisplayName(wxid)

    /** getFriendDisplayName(wxid, roomId):群内显示名 > 好友昵称 > wxid(参数序容错见 WeChatContacts)。 */
    fun getFriendDisplayName(wxid: String, roomId: String): String =
        WeChatContacts.getFriendDisplayName(wxid, roomId)

    /** getFriendNickName(wxid):好友昵称,无此好友返回空串。 */
    fun getFriendNickName(wxid: String): String = WeChatContacts.getFriendNickName(wxid)

    /** getFriendRemarkName(wxid):好友备注,没设备注返回空串。 */
    fun getFriendRemarkName(wxid: String): String = WeChatContacts.getFriendRemarkName(wxid)

    /** getGroupMemberCount(groupWxid):群成员数量,查不到返回 0。 */
    fun getGroupMemberCount(groupWxid: String): Int =
        WeChatContacts.getGroupMemberCount(groupWxid)

    /** getAvatarUrl(username):头像小图 URL(img_flag.reserved2)。 */
    fun getAvatarUrl(username: String): String = WeChatContacts.getAvatarUrl(username)

    /** getAvatarUrl(username, isBigHeadImg):大图取 img_flag.reserved1,缺失与小图互退。 */
    fun getAvatarUrl(username: String, isBigHeadImg: Boolean): String =
        WeChatContacts.getAvatarUrl(username, isBigHeadImg)

    /** getOfficialList():公众号列表(rcontact 中 gh_ 前缀),元素同 FriendInfo。 */
    fun getOfficialList(): List<FriendInfo> = WeChatContacts.getOfficialList()

    /** getContactLabelList():当前账号全部标签(ContactLabel 表)。 */
    fun getContactLabelList(): List<ContactLabelBean> = WeChatContacts.getContactLabelList()

    // ===== 网络(PluginHttpMethod 子集:download) =====

    private val downloadPool = Executors.newCachedThreadPool { r ->
        Thread(r, "wahost-download").apply { isDaemon = true }
    }

    /** download(url, path, headerMap, callback):异步下载,回调 Consumer<File>,失败传 null(WA 文档形态)。 */
    fun download(url: String, path: String, headerMap: Map<*, *>?, callback: Any?) {
        downloadInternal(url, path, headerMap, 30_000L, callback)
    }

    /**
     * download(url, path, headerMap, timeout, callback):超时单位以语料为准 ——
     * 真实插件传 10000 表示毫秒;文档对 get/post 写的是秒。故小数值(<1000)
     * 按秒换算,其余按毫秒,与两边证据都不冲突。
     */
    fun download(url: String, path: String, headerMap: Map<*, *>?, timeout: Long, callback: Any?) {
        val timeoutMs = if (timeout in 1..999) timeout * 1000 else timeout
        downloadInternal(url, path, headerMap, timeoutMs, callback)
    }

    private fun downloadInternal(
        url: String,
        path: String,
        headerMap: Map<*, *>?,
        timeoutMs: Long,
        callback: Any?
    ) {
        val consumer = WaAdapters.asConsumer(callback)
        if (callback != null && consumer == null) {
            Logger.w("[$pluginId] download 回调类型不支持/适配失败: ${callback.javaClass.name}")
        }
        downloadPool.execute {
            val file = runCatching { httpDownload(url, path, headerMap, timeoutMs) }
                .getOrElse {
                    Logger.e("[$pluginId] download 失败 url=$url path=$path", it)
                    null
                }
            if (file != null) {
                Logger.i("[$pluginId] download 完成 url=$url -> ${file.absolutePath}")
            }
            if (consumer != null) {
                runCatching { consumer.accept(file) }
                    .onFailure { Logger.e("[$pluginId] download 回调执行失败", it) }
            }
        }
    }

    private fun httpDownload(
        url: String,
        path: String,
        headerMap: Map<*, *>?,
        timeoutMs: Long
    ): File {
        var target = File(path)
        if (target.isDirectory) {
            // path 给的是目录:文件名取 URL 最后一段(同 WA 文档说明)
            val name = url.substringAfterLast('/').substringBefore('?')
                .ifEmpty { "download.bin" }
            target = File(target, name)
        }
        target.parentFile?.mkdirs()
        val conn = URL(url).openConnection() as HttpURLConnection
        try {
            val t = timeoutMs.coerceIn(1_000L, 600_000L).toInt()
            conn.connectTimeout = t
            conn.readTimeout = t
            conn.instanceFollowRedirects = true
            conn.setRequestProperty("User-Agent", "Mozilla/5.0 (Linux; Android) WAHost")
            headerMap?.forEach { (k, v) ->
                if (k != null && v != null) conn.setRequestProperty(k.toString(), v.toString())
            }
            val code = conn.responseCode
            if (code !in 200..299) throw IOException("HTTP $code")
            conn.inputStream.use { input ->
                target.outputStream().use { output -> input.copyTo(output) }
            }
        } finally {
            conn.disconnect()
        }
        return target
    }

    // ===== 身份 =====

    fun getTargetTalker(): String = CurrentConversation.targetTalker
    fun getLoginWxid(): String = SelfInfo.wxId

    /** getLoginAlias:当前账号微信号(ConfigStorage 键 42);未设置时按 WA 文档回退 wxid。 */
    fun getLoginAlias(): String {
        val alias = SelfInfo.alias
        return alias.ifEmpty { SelfInfo.wxId }
    }

    // ===== DexKit(PluginDexKitMethod) =====

    /** 参数可为 List / 数组 / Set / 单个字符串,统一归一化。 */
    private fun normalizeStrings(arg: Any?): List<String> {
        return when (arg) {
            null -> emptyList()
            is String -> listOf(arg)
            is Collection<*> -> arg.mapNotNull { it?.toString() }
            is Array<*> -> arg.mapNotNull { it?.toString() }
            else -> listOf(arg.toString())
        }
    }

    fun findClassList(usingStrings: Any?): List<Class<*>> {
        val r = resolver ?: return emptyList()
        val strings = normalizeStrings(usingStrings).toSet()
        if (strings.isEmpty()) return emptyList()
        return r.findClassNames(strings).mapNotNull { name ->
            runCatching { hostLoader.loadClass(name) }.getOrNull()
        }
    }

    /** 只返回方法(构造器不在 v1 返回范围内,见 README)。 */
    fun findMemberList(usingStrings: Any?): List<Member> {
        val r = resolver ?: return emptyList()
        val strings = normalizeStrings(usingStrings).toSet()
        if (strings.isEmpty()) return emptyList()
        return r.findMethods(hostLoader, strings)
    }

    // ===== Hook(PluginHookMethod) =====

    fun hookBefore(member: Any?, callback: Any?): HookHandle {
        // 回调形态统一经 WaAdapters 归一成真 Consumer 再分发:真 Consumer
        // 实例、Wa* 镜像实例、以及 bsh 脚本对象(bsh.This,经 getInterface
        // 拿 Proxy 实现 —— 真机上唯一可靠的脚本回调形态,见 WaFn.kt 文件头)。
        // 都不匹配则打警告,避免回调被静默丢弃还无从排查;bsh 适配过程自身
        // 的失败原因由 WaAdapters 打日志。
        val consumer = WaAdapters.asConsumer(callback)
        if (callback != null && consumer == null) {
            Logger.w("[$pluginId] hookBefore 回调类型不支持/适配失败: ${callback.javaClass.name}")
        }
        return doHook(member) { unhook ->
            object : XC_MethodHook() {
                override fun beforeHookedMethod(param: MethodHookParam) {
                    consumer?.accept(param)
                }
            }
        }
    }

    fun hookAfter(member: Any?, callback: Any?): HookHandle {
        // 回调适配同 hookBefore(真 Consumer / Wa* 镜像 / bsh 脚本对象)。
        val consumer = WaAdapters.asConsumer(callback)
        if (callback != null && consumer == null) {
            Logger.w("[$pluginId] hookAfter 回调类型不支持/适配失败: ${callback.javaClass.name}")
        }
        return doHook(member) { _ ->
            object : XC_MethodHook() {
                override fun afterHookedMethod(param: MethodHookParam) {
                    consumer?.accept(param)
                }
            }
        }
    }

    fun hookReplace(member: Any?, function: Any?): HookHandle {
        // 回调适配同 hookBefore(真 Function / Wa* 镜像 / bsh 脚本对象,
        // 脚本对象需在命名空间里定义 apply(param) 方法)。
        val fn = WaAdapters.asFunction(function)
        if (function != null && fn == null) {
            Logger.w("[$pluginId] hookReplace 回调类型不支持/适配失败: ${function.javaClass.name}")
        }
        return doHook(member) { _ ->
            object : XC_MethodHook() {
                override fun beforeHookedMethod(param: MethodHookParam) {
                    if (fn != null) param.result = fn.apply(param)
                }
            }
        }
    }

    private fun doHook(member: Any?, hookFactory: (Any?) -> XC_MethodHook): HookHandle {
        val handle = runCatching {
            val unhook = when (member) {
                is Method -> XposedBridge.hookMethod(member, hookFactory(null))
                is Constructor<*> -> XposedBridge.hookMethod(member, hookFactory(null))
                else -> {
                    Logger.w("[$pluginId] hook 目标不是方法/构造器: $member")
                    null
                }
            }
            HookHandle(unhook)
        }.getOrElse {
            Logger.e("[$pluginId] hook 失败", it)
            HookHandle(null)
        }
        if (handle.isActive) onHookRegistered(handle)
        return handle
    }

    fun unhook(handle: Any?) {
        (handle as? HookHandle)?.unhook()
    }

    // ===== 反射(PluginReflectMethod) =====

    private fun targetClass(target: Any?): Class<*>? = when (target) {
        is Class<*> -> target
        null -> null
        else -> target.javaClass
    }

    fun firstMethod(target: Any?, name: String): Method? {
        val cls = targetClass(target) ?: return null
        return Reflect.allMethods(cls).firstOrNull { it.name == name }
    }

    fun firstMethod(target: Any?, name: String, paramCount: Int): Method? {
        val cls = targetClass(target) ?: return null
        return Reflect.allMethods(cls).firstOrNull { it.name == name && it.parameterCount == paramCount }
    }

    fun firstConstructor(target: Any?, paramCount: Int): Constructor<*>? {
        val cls = targetClass(target) ?: return null
        return cls.declaredConstructors.firstOrNull { it.parameterCount == paramCount }
            ?.apply { isAccessible = true }
    }

    fun firstField(target: Any?, name: String): java.lang.reflect.Field? {
        val cls = targetClass(target) ?: return null
        return Reflect.allFields(cls).firstOrNull { it.name == name }
    }

    fun invokeMethod(target: Any?, name: String): Any? =
        invokeMethodInternal(target, name, null, null)

    fun invokeMethod(target: Any?, name: String, params: Array<Any?>): Any? =
        invokeMethodInternal(target, name, null, params)

    fun invokeMethod(target: Any?, name: String, paramCount: Int): Any? =
        invokeMethodInternal(target, name, paramCount, null)

    fun invokeMethod(target: Any?, name: String, paramCount: Int, params: Array<Any?>): Any? =
        invokeMethodInternal(target, name, paramCount, params)

    private fun invokeMethodInternal(
        target: Any?,
        name: String,
        paramCount: Int?,
        params: Array<Any?>?
    ): Any? {
        val cls = targetClass(target) ?: return null
        val method = Reflect.allMethods(cls).firstOrNull { m ->
            m.name == name && (paramCount == null || m.parameterCount == paramCount) &&
                (params == null || m.parameterCount == params.size)
        } ?: return null
        val receiver = if (target is Class<*> || Modifier.isStatic(method.modifiers)) null else target
        return runCatching { method.invoke(receiver, *(params ?: emptyArray())) }
            .getOrElse {
                Logger.e("[$pluginId] invokeMethod $name 失败", it)
                null
            }
    }

    fun createInstance(target: Any?, paramCount: Int): Any? =
        createInstanceInternal(target, paramCount, null)

    fun createInstance(target: Any?, paramCount: Int, params: Array<Any?>): Any? =
        createInstanceInternal(target, paramCount, params)

    private fun createInstanceInternal(target: Any?, paramCount: Int, params: Array<Any?>?): Any? {
        val cls = targetClass(target) ?: return null
        val ctor = cls.declaredConstructors.firstOrNull { c ->
            c.parameterCount == paramCount && (params == null || c.parameterCount == params.size)
        }?.apply { isAccessible = true } ?: return null
        return runCatching { ctor.newInstance(*(params ?: emptyArray())) }
            .getOrElse {
                Logger.e("[$pluginId] createInstance 失败", it)
                null
            }
    }

    fun getField(target: Any?, name: String): Any? {
        if (target == null) return null
        return Reflect.getField(target, name)
    }

    fun setField(target: Any?, name: String, value: Any?) {
        if (target == null) return
        Reflect.setField(target, name, value)
    }
}
