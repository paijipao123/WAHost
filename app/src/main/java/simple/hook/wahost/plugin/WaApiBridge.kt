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
import simple.hook.wahost.core.CurrentConversation
import simple.hook.wahost.core.DexResolver
import simple.hook.wahost.core.Logger
import simple.hook.wahost.core.Reflect
import simple.hook.wahost.core.SelfInfo
import simple.hook.wahost.core.WeChatSender
import java.io.File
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
        Thread {
            runCatching { PluginHost.reloadPlugin(pluginId) }
        }.start()
        return true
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

    /** sendText:经宿主 WeChatSender(NetSceneSendMsg + NetSceneQueue)发送。 */
    fun sendText(talker: String, content: String): Boolean {
        return WeChatSender.sendText(talker, content)
    }

    /**
     * insertSystemMsg:WA 文档的 createTime 传毫秒(System.currentTimeMillis()),
     * 宿主内部换算为 message 表的秒级 createTime。成功返回 1,失败返回 0
     * (WA 返回插入后的 msgId,宿主直插 WCDB 拿不到微信分配的 msgId,故用 1/0 近似)。
     */
    fun insertSystemMsg(talker: String, content: String, createTimeMs: Long): Long {
        val sec = if (createTimeMs > 100000000000L) createTimeMs / 1000 else createTimeMs
        return if (WeChatSender.insertSystemMsg(talker, content, sec)) 1L else 0L
    }

    // ===== 身份 =====

    fun getTargetTalker(): String = CurrentConversation.targetTalker
    fun getLoginWxid(): String = SelfInfo.wxId
    fun getLoginAlias(): String = ""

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
