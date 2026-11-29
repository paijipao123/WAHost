package simple.hook.webox.plugin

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
import me.hd.wauxv.data.bean.MsgInfoBean
import me.hd.wauxv.data.bean.info.ContactLabelBean
import me.hd.wauxv.data.bean.info.FriendInfo
import me.hd.wauxv.data.bean.info.GroupInfo
import org.json.JSONObject
import simple.hook.webox.core.CurrentConversation
import simple.hook.webox.core.DexResolver
import simple.hook.webox.core.Logger
import simple.hook.webox.core.Reflect
import simple.hook.webox.core.SelfInfo
import simple.hook.webox.core.WeChatContacts
import simple.hook.webox.core.WeChatConversationState
import simple.hook.webox.core.WeChatMsgQuery
import simple.hook.webox.core.WeChatOpenDb
import simple.hook.webox.core.WeChatRedPacket
import simple.hook.webox.core.WeChatToolExt
import simple.hook.webox.core.WeChatSnsGuard
import simple.hook.webox.core.WeChatSnsMedia
import simple.hook.webox.core.WeChatSnsQuery
import simple.hook.webox.core.WeChatSystemExt
import simple.hook.webox.core.WeChatExtraSender
import simple.hook.webox.core.WeChatMediaSender
import simple.hook.webox.core.WeChatSender
import simple.hook.webox.core.WeChatSnsSender
import simple.hook.webox.core.WeChatUiExt
import simple.hook.webox.core.WeChatUiHooks
import simple.hook.webox.core.WeChatVoiceSender
import simple.hook.webox.core.WeChatXmlMsgSender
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
 * 生态全局 API 的宿主实现(桥对象)。
 *
 * 插件解释器启动时先执行一段 prelude 脚本(见 PluginHost.PRELUDE),把 生态的全局函数
 * (log/toast/sendText/...)定义为对本桥的转发,脚本即可按 生态文档的方式调用。
 *
 * 已实现范围见项目 README 的「API 兼容清单」。
 */
class ApiBridge(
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
            val channelId = "webox_plugin_$pluginId"
            nm.createNotificationChannel(
                NotificationChannel(channelId, "WeBox 插件 $pluginId", NotificationManager.IMPORTANCE_DEFAULT)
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

    /**
     * 给插件 UI 用的 Java 侧点击监听器:点击时经 PluginHost 健康路径回调
     * 插件的指定方法(void m(View))。脚本对象转接口在 Android 的 Proxy
     * 分发下 interpreter 为 null、方法内赋值即 NPE 闪退,故设点击必须走这里
     * (PRELUDE 的 setClick(view, "methodName"))。
     */
    fun clickListener(method: String): android.view.View.OnClickListener =
        android.view.View.OnClickListener { v ->
            runCatching {
                // 约定优先:处理函数带 View 参数 onX(View v);没命中
                // 再回退无参 onX()——两种签名都认,免得插件作者写错
                // 形参时点击静默没反应(2026-11-29 真机实证:跳转
                // 按钮写的无参版,宿主按 View 签名找方法找不到,
                // 点了跟没点一样,日志里还什么都不留)。
                val ok = PluginHost.invokePluginMethod(
                    pluginId, method, arrayOf(v), arrayOf(android.view.View::class.java)
                )
                if (!ok) {
                    PluginHost.invokePluginMethod(
                        pluginId, method, emptyArray(), emptyArray()
                    )
                }
            }.onFailure { Logger.e("[$pluginId] clickListener $method 失败", it) }
        }

    fun getTopActivity(): Activity? {
        // 宿主 UI 锚点优先:平板双栏下 ActivityThread 扫到的"顶层"
        // 可能是左栏的 Activity,插件面板会开错栏(2026-11-29 真机
        // 实证)。插件管理弹窗打开期间,宿主把自己的 Activity 记
        // 在 PluginHost 上,面板就开在管理弹窗所在的窗口里。
        PluginHost.uiHostActivity()?.let { return it }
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

    /** loadJava:相对路径以 pluginDir 为基准(同 生态文档)。源码同样过方言预处理器。 */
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

    // ===== 插件目录文件(第九批:只许插件读写自己目录内) =====

    /** getPluginDir():本插件目录的绝对路径。 */
    /**
     * 打开本插件自己的整页界面(onCreatePage 定义的那个)。
     * 双模式约定:小插件只写 openSettings 小面板;大插件写
     * onCreatePage 整页;两者都写时点「设置」先开小面板,面板里
     * 调本函数跳整页(调用前先关掉自己的面板弹窗,窗口层级在
     * 整页之上会盖住它)。
     */
    fun openMyPage(): Boolean = PluginHost.openPluginPage(pluginId)

    fun getPluginDir(): String = pluginDir.absolutePath

    /**
     * 在插件目录内解析相对路径并做越界校验:canonical 后必须落在插件
     * 目录内(../ 逃逸、指向外部的绝对路径一律拒绝并打日志)。
     */
    private fun pluginFile(name: String): File? {
        if (name.isBlank()) return null
        val base = runCatching { pluginDir.canonicalFile }.getOrNull() ?: return null
        val target = runCatching { File(base, name).canonicalFile }.getOrNull() ?: return null
        if (target != base && !target.path.startsWith(base.path + File.separator)) {
            Logger.w("[$pluginId] 插件文件路径越界,拒绝: $name")
            return null
        }
        return target
    }

    /** readPluginFile(name):读插件自己目录内的文本文件(UTF-8);不存在/越界返回空串。 */
    fun readPluginFile(name: String): String {
        val f = pluginFile(name) ?: return ""
        if (!f.isFile) return ""
        return runCatching { f.readText(Charsets.UTF_8) }.getOrElse {
            Logger.w("[$pluginId] readPluginFile 失败 name=$name: $it")
            ""
        }
    }

    /** writePluginFile(name, text):写插件自己目录内的文本文件(UTF-8,父目录自动建);越界/失败返回 false。 */
    fun writePluginFile(name: String, text: String): Boolean {
        val f = pluginFile(name) ?: return false
        return runCatching {
            f.parentFile?.mkdirs()
            f.writeText(text, Charsets.UTF_8)
            true
        }.getOrElse {
            Logger.w("[$pluginId] writePluginFile 失败 name=$name: $it")
            false
        }
    }

    // ===== 消息(PluginMsgMethod 子集) =====

    /**
     * sendText:经宿主 WeChatSender(NetSceneSendMsg + NetSceneQueue)发送。
     * 异步提交:返回 true 表示已提交到宿主发送线程,构造场景与入队在后台
     * 完成,成败看日志(生态文档本就是 void/回调形态,语义兼容)。
     */
    fun sendText(talker: String, content: String): Boolean {
        return WeChatSender.sendText(talker, content)
    }

    /**
     * insertSystemMsg:生态文档的 createTime 传毫秒(System.currentTimeMillis()),
     * 微信 message 表的 createTime 本就是毫秒,原样往下传。旧实现误换算成秒,
     * 消息被排到聊天记录最顶端,表现为插入了却看不见。
     * 与 sendText 一样异步提交:返回 1 表示已提交到宿主发送线程(入库在
     * 后台完成,成败看日志),0 表示参数非法未提交(生态返回插入后的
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
     * sendImage(talker, path, msgId):生态语义为图片引用发送。宿主暂无图片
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
     * sendQuoteMsg:原生引用文本(生态签名 (talker, content, msgId))。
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

    /** sendEmoji(talker, path, msgId):生态语义为表情引用,宿主降级普通表情发送并打日志。 */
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

    /** sendVoice(talker, path, duration):duration 单位秒(生态文档)。 */
    fun sendVoice(talker: String, sendPath: String, duration: Int): Boolean {
        return WeChatVoiceSender.sendVoice(talker, sendPath, duration)
    }

    // ===== 第三批:位置 / 名片 / 拍一拍 / 媒体与分享(PluginMsgMethod + PluginMediaMsgMethod) =====

    /**
     * sendLocation 六参形态(生态文档):poiName 地点名、label 描述、
     * x 经度、y 纬度、scale 缩放级别(均字符串)。实现见 WeChatExtraSender
     * (JSON 走 NetSceneSendMsg 通道,同 WeKit)。坐标非法/talker 空同步
     * 返回 false,其余返回 true 表示已提交。
     */
    fun sendLocation(
        talker: String, poiName: String, label: String,
        x: String, y: String, scale: String
    ): Boolean {
        return WeChatExtraSender.sendLocation(talker, poiName, label, x, y, scale)
    }

    /** sendLocation 的 JSONObject 形态(生态文档):键 poiName/label/x/y/scale。 */
    fun sendLocationJson(talker: String, jsonObj: org.json.JSONObject): Boolean {
        return WeChatExtraSender.sendLocation(talker, jsonObj)
    }

    /**
     * sendShareCard(talker, wxid):分享联系人名片。异步提交语义同
     * sendText(显示名查库与组装在发送线程做)。
     */
    fun sendShareCard(talker: String, wxid: String): Boolean {
        return WeChatExtraSender.sendShareCard(talker, wxid)
    }

    /** sendPat(talker, pattedUser):拍一拍。异步提交语义同 sendText。 */
    fun sendPat(talker: String, pattedUser: String): Boolean {
        return WeChatExtraSender.sendPat(talker, pattedUser)
    }

    /**
     * sendMediaMsg(talker, mediaMessage, appId):mediaMessage 须为宿主
     * opensdk 的 WXMediaMessage(插件用 WXWebpageObject 等组装)。
     * 类名不符同步返回 false。
     */
    fun sendMediaMsg(talker: String, mediaMessage: Any?, appId: String?): Boolean {
        return WeChatExtraSender.sendMediaMsg(talker, mediaMessage, appId)
    }

    /** shareFile(talker, title, filePath, appId):分享本地文件。文件不存在同步返回 false。 */
    fun shareFile(talker: String, title: String, filePath: String, appId: String?): Boolean {
        return WeChatExtraSender.shareFile(talker, title, filePath, appId)
    }

    /** shareWebpage(talker, title, description, webpageUrl, thumbData, appId)。 */
    fun shareWebpage(
        talker: String, title: String, description: String,
        webpageUrl: String, thumbData: ByteArray?, appId: String?
    ): Boolean {
        return WeChatExtraSender.shareWebpage(
            talker, title, description, webpageUrl, thumbData, appId
        )
    }

    /** shareVideo(talker, title, description, videoUrl, thumbData, appId)。 */
    fun shareVideo(
        talker: String, title: String, description: String,
        videoUrl: String, thumbData: ByteArray?, appId: String?
    ): Boolean {
        return WeChatExtraSender.shareVideo(
            talker, title, description, videoUrl, thumbData, appId
        )
    }

    /** shareText(talker, text, appId)。 */
    fun shareText(talker: String, text: String, appId: String?): Boolean {
        return WeChatExtraSender.shareText(talker, text, appId)
    }

    /** shareMusic(talker, title, description, musicUrl, musicDataUrl, thumbData, appId)。 */
    fun shareMusic(
        talker: String, title: String, description: String,
        musicUrl: String, musicDataUrl: String, thumbData: ByteArray?, appId: String?
    ): Boolean {
        return WeChatExtraSender.shareMusic(
            talker, title, description, musicUrl, musicDataUrl, thumbData, appId
        )
    }

    /** shareMusicVideo(talker, title, description, musicUrl, musicDataUrl, singerName, duration 秒, songLyric, thumbData, appId)。 */
    fun shareMusicVideo(
        talker: String, title: String, description: String,
        musicUrl: String, musicDataUrl: String, singerName: String,
        duration: Int, songLyric: String, thumbData: ByteArray?, appId: String?
    ): Boolean {
        return WeChatExtraSender.shareMusicVideo(
            talker, title, description, musicUrl, musicDataUrl,
            singerName, duration, songLyric, thumbData, appId
        )
    }

    /** shareMiniProgram(talker, title, description, userName 小程序原始 ID, path 页面路径, thumbData, appId)。 */
    fun shareMiniProgram(
        talker: String, title: String, description: String,
        userName: String, path: String, thumbData: ByteArray?, appId: String?
    ): Boolean {
        return WeChatExtraSender.shareMiniProgram(
            talker, title, description, userName, path, thumbData, appId
        )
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

    /** getContactByLabelId(labelId):命中该标签的联系人 wxid 列表。 */
    fun getContactByLabelId(labelId: String): List<String> =
        WeChatContacts.getContactByLabelId(labelId)

    /** getContactByLabelName(labelName):按标签名取联系人 wxid 列表。 */
    fun getContactByLabelName(labelName: String): List<String> =
        WeChatContacts.getContactByLabelName(labelName)

    /**
     * getImgFlagRaw(username):img_flag 两列的原始值(诊断用,非兼容 API)。
     * 第二批真机 getAvatarUrl 对 filehelper 返回空串,靠它区分「该用户
     * 本就无头像 URL 数据」与「宿主查询有误」,ApiSmokeTest 在用。
     */
    fun getImgFlagRaw(username: String): String = WeChatContacts.imgFlagRaw(username)

    /**
     * queryHistoryMsg(talker, startTime, isAsc, count):查 message 表历史
     * 消息(生态文档签名),返回 MsgInfoBean 列表(与 onHandleMsg 的 bean
     * 同形)。startTime 毫秒,0=不限;count 夹在 1..500。
     */
    fun queryHistoryMsg(
        talker: String, startTime: Long, isAsc: Boolean, count: Int
    ): List<MsgInfoBean> {
        return WeChatContacts.queryHistoryMsg(talker, startTime, isAsc, count)
    }

    /** verifyUser(wxid, ticket, scene):通过好友申请(生态三参形态,privacy=0)。 */
    fun verifyUser(wxid: String, ticket: String, scene: Int) {
        WeChatExtraSender.verifyUser(wxid, ticket, scene, 0)
    }

    /** verifyUser(wxid, ticket, scene, privacy):通过好友申请(生态四参形态)。 */
    fun verifyUser(wxid: String, ticket: String, scene: Int, privacy: Int) {
        WeChatExtraSender.verifyUser(wxid, ticket, scene, privacy)
    }

    // 群成员管理:PRELUDE 按第二参类型(String/List)分发到 One/List 两组
    // 桥方法,生态侧仍是同名函数。均为异步提交(构造 NetScene + 入队在
    // 发送线程),生态文档返回 void。

    fun addChatroomMemberOne(roomId: String, member: String, reason: String?) {
        WeChatExtraSender.addChatroomMember(roomId, listOf(member), reason)
    }

    fun addChatroomMemberList(roomId: String, members: List<String>, reason: String?) {
        WeChatExtraSender.addChatroomMember(roomId, members, reason)
    }

    fun inviteChatroomMemberOne(roomId: String, member: String, reason: String?) {
        WeChatExtraSender.inviteChatroomMember(roomId, listOf(member), reason)
    }

    fun inviteChatroomMemberList(roomId: String, members: List<String>, reason: String?) {
        WeChatExtraSender.inviteChatroomMember(roomId, members, reason)
    }

    fun delChatroomMemberOne(roomId: String, member: String) {
        WeChatExtraSender.delChatroomMember(roomId, listOf(member))
    }

    fun delChatroomMemberList(roomId: String, members: List<String>) {
        WeChatExtraSender.delChatroomMember(roomId, members)
    }

    /** modifyContactLabelList(username, labelName):整表替换该联系人的标签(单名形态)。 */
    fun modifyContactLabelList(username: String, labelName: String) {
        WeChatExtraSender.modifyContactLabelList(username, listOf(labelName))
    }

    /** modifyContactLabelList 的 List 形态(桥内改名,PRELUDE 按类型分发)。 */
    fun modifyContactLabelListNames(username: String, labelNames: List<String>) {
        WeChatExtraSender.modifyContactLabelList(username, labelNames)
    }

    // ===== 网络(PluginHttpMethod 子集:download) =====

    private val downloadPool = Executors.newCachedThreadPool { r ->
        Thread(r, "webox-download").apply { isDaemon = true }
    }

    /** download(url, path, headerMap, callback):异步下载,回调 Consumer<File>,失败传 null(生态文档形态)。 */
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
        val consumer = ScriptAdapters.asConsumer(callback)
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
            // path 给的是目录:文件名取 URL 最后一段(同 生态文档说明)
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
            conn.setRequestProperty("User-Agent", "Mozilla/5.0 (Linux; Android) WeBox")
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

    // ===== 网络(PluginHttpMethod:get / post,第三批) =====

    /** get(url, headerMap, callback):异步 GET,回调 Consumer<String>,失败传 null(生态文档形态)。 */
    fun httpGet(url: String, headerMap: Map<*, *>?, callback: Any?) {
        httpRequest("GET", url, null, headerMap, 30_000L, callback)
    }

    /** get(url, headerMap, timeout, callback):timeout 口径同 download 的启发式(见 httpRequest)。 */
    fun httpGet(url: String, headerMap: Map<*, *>?, timeout: Long, callback: Any?) {
        httpRequest("GET", url, null, headerMap, normalizeTimeoutMs(timeout), callback)
    }

    /** post(url, paramMap, headerMap, callback):异步 POST,回调 Consumer<String>。 */
    fun httpPost(url: String, paramMap: Map<*, *>?, headerMap: Map<*, *>?, callback: Any?) {
        httpRequest("POST", url, paramMap, headerMap, 30_000L, callback)
    }

    /** post(url, paramMap, headerMap, timeout, callback)。 */
    fun httpPost(
        url: String, paramMap: Map<*, *>?, headerMap: Map<*, *>?,
        timeout: Long, callback: Any?
    ) {
        httpRequest("POST", url, paramMap, headerMap, normalizeTimeoutMs(timeout), callback)
    }

    /**
     * timeout 归一化:生态文档对 get/post 写「单位秒、默认 30」,而 download
     * 的语料实证有传毫秒(10000)的习惯。沿用 download 的启发式:小数值
     * (<1000)按秒换算,其余按毫秒 —— 文档派(30)与语料派(10000)都不误判。
     */
    private fun normalizeTimeoutMs(timeout: Long): Long =
        if (timeout in 1..999) timeout * 1000 else timeout

    private fun httpRequest(
        method: String,
        url: String,
        paramMap: Map<*, *>?,
        headerMap: Map<*, *>?,
        timeoutMs: Long,
        callback: Any?
    ) {
        val consumer = ScriptAdapters.asConsumer(callback)
        if (callback != null && consumer == null) {
            Logger.w("[$pluginId] $method 回调类型不支持/适配失败: ${callback.javaClass.name}")
            return
        }
        downloadPool.execute {
            val body = runCatching { httpRequestBlocking(method, url, paramMap, headerMap, timeoutMs) }
                .getOrElse {
                    Logger.e("[$pluginId] $method 请求失败 url=$url", it)
                    null
                }
            if (consumer != null) {
                runCatching { consumer.accept(body) }
                    .onFailure { Logger.e("[$pluginId] $method 回调执行失败", it) }
            }
        }
    }

    private fun httpRequestBlocking(
        method: String,
        url: String,
        paramMap: Map<*, *>?,
        headerMap: Map<*, *>?,
        timeoutMs: Long
    ): String {
        val conn = URL(url).openConnection() as HttpURLConnection
        try {
            val t = timeoutMs.coerceIn(1_000L, 600_000L).toInt()
            conn.connectTimeout = t
            conn.readTimeout = t
            conn.instanceFollowRedirects = true
            conn.requestMethod = method
            conn.setRequestProperty("User-Agent", "Mozilla/5.0 (Linux; Android) WeBox")
            var contentType: String? = null
            headerMap?.forEach { (k, v) ->
                if (k != null && v != null) {
                    conn.setRequestProperty(k.toString(), v.toString())
                    if (k.toString().equals("Content-Type", ignoreCase = true)) {
                        contentType = v.toString()
                    }
                }
            }
            if (method == "POST") {
                val payload: ByteArray = when {
                    paramMap.isNullOrEmpty() -> ByteArray(0)
                    contentType?.contains("application/json", ignoreCase = true) == true -> {
                        val json = org.json.JSONObject()
                        paramMap.forEach { (k, v) ->
                            if (k != null && v != null) json.put(k.toString(), v)
                        }
                        json.toString().toByteArray(Charsets.UTF_8)
                    }
                    else -> paramMap.entries.joinToString("&") { (k, v) ->
                        val ek = java.net.URLEncoder.encode(k?.toString() ?: "", "UTF-8")
                        val ev = java.net.URLEncoder.encode(v?.toString() ?: "", "UTF-8")
                        "$ek=$ev"
                    }.toByteArray(Charsets.UTF_8)
                }
                if (contentType == null) {
                    conn.setRequestProperty(
                        "Content-Type", "application/x-www-form-urlencoded; charset=UTF-8"
                    )
                }
                conn.doOutput = true
                conn.outputStream.use { it.write(payload) }
            }
            val code = conn.responseCode
            // 有响应体就回传(4xx/5xx 的错误 JSON 对插件也有用,如 API 报错),
            // 只有 IO 异常才算失败回 null。
            val stream = if (code in 200..299) conn.inputStream else conn.errorStream
            val text = stream?.use { it.readBytes().toString(Charsets.UTF_8) } ?: ""
            if (code !in 200..299) {
                Logger.w("[$pluginId] $method HTTP $code url=$url")
            }
            return text
        } finally {
            conn.disconnect()
        }
    }

    // ===== 音频(PluginAudioMethod)/ 设备步数 / 图片下载 =====

    /**
     * getDuration(filePath):音频时长毫秒,走平台 MediaMetadataRetriever
     * (mp3/wav/m4a 等平台可解格式)。silk 是微信私有格式,平台解析不了,
     * 失败返回 0 并打日志 —— WeKit 的同名实现是其自带 JNI 库,宿主没有
     * 对应原生库,不冒充。
     */
    fun getDuration(filePath: String): Long {
        return runCatching {
            val retriever = android.media.MediaMetadataRetriever()
            try {
                retriever.setDataSource(filePath)
                retriever.extractMetadata(
                    android.media.MediaMetadataRetriever.METADATA_KEY_DURATION
                )?.toLongOrNull() ?: 0L
            } finally {
                runCatching { retriever.release() }
            }
        }.getOrElse {
            Logger.w("[$pluginId] getDuration 失败 path=$filePath: $it")
            0L
        }
    }

    /** mp3ToSilk 二参形态:未实现桩(见下)。 */
    fun mp3ToSilk(mp3Path: String, silkPath: String): Int =
        mp3ToSilk(mp3Path, silkPath, 24000)

    /**
     * mp3ToSilk:未实现,返回 -1 并打明确日志。silk 编码需要专用编解码库
     * (WeKit 靠其自带 JNI 原生库,WeBox 未集成),没有可靠路线,不编造
     * 结果码。插件拿到 -1 即知失败(生态文档:0 才表示成功)。
     */
    fun mp3ToSilk(mp3Path: String, silkPath: String, hz: Int): Int {
        Logger.w("[$pluginId] mp3ToSilk 未实现:宿主未集成 silk 编解码库,返回 -1")
        return -1
    }

    /** silkToMp3 二参形态:未实现桩(见下)。 */
    fun silkToMp3(silkPath: String, mp3Path: String): Int =
        silkToMp3(silkPath, mp3Path, 24000)

    /** silkToMp3:未实现,返回 -1 并打明确日志(理由同 mp3ToSilk)。 */
    fun silkToMp3(silkPath: String, mp3Path: String, hz: Int): Int {
        Logger.w("[$pluginId] silkToMp3 未实现:宿主未集成 silk 编解码库,返回 -1")
        return -1
    }

    /**
     * uploadDeviceStep(step):上传微信运动步数。同 WeKit 的 生态兼容层:
     * 未混淆类 com.tencent.mm.plugin.sport.model.DeviceStepManager,
     * 静态无参方法拿实例,再调 (long 时间戳秒, long 步数) 方法。
     * 非正步数视为无效调用直接忽略(ApiSmokeTest 用 0 走校验路径)。
     */
    fun uploadDeviceStep(step: Long) {
        if (step <= 0) {
            Logger.w("[$pluginId] uploadDeviceStep 忽略非正步数: $step")
            return
        }
        runCatching {
            val cls = hostLoader.loadClass(
                "com.tencent.mm.plugin.sport.model.DeviceStepManager"
            )
            val getter = Reflect.allMethods(cls).firstOrNull { m ->
                Modifier.isStatic(m.modifiers) && m.parameterCount == 0
            } ?: error("DeviceStepManager 无静态无参实例方法")
            val manager = getter.invoke(null) ?: error("DeviceStepManager 实例为 null")
            val upload = Reflect.allMethods(cls).firstOrNull { m ->
                m.parameterCount == 2 &&
                    m.parameterTypes.all { it == Long::class.javaPrimitiveType }
            } ?: error("DeviceStepManager 无 (long,long) 上传方法")
            upload.invoke(manager, System.currentTimeMillis() / 1000, step)
            Logger.i("[$pluginId] uploadDeviceStep 已提交 step=$step")
        }.onFailure { Logger.e("[$pluginId] uploadDeviceStep 失败", it) }
    }

    /**
     * downloadImg(md5, cdnUrl, aesKey, savePath):未实现桩。生态语义是从
     * 微信 CDN 拉 aes 加密的原图并解密落盘;WeKit 的 生态兼容层对它也只是
     * 占位(把参数当普通 URL 直下),没有实证的 CDN 解密路线,故只打明确
     * 日志并忽略,不冒充下载成功。
     */
    fun downloadImg(md5: String, cdnUrl: String, aesKey: String, savePath: String) {
        Logger.w(
            "[$pluginId] downloadImg 未实现:CDN 加密图片下载无实证路线," +
                "本次调用已忽略 savePath=$savePath"
        )
    }

    /** downloadImg(ImageMsg, savePath):未实现桩(理由同上)。 */
    fun downloadImgBean(imageMsg: Any?, savePath: String) {
        Logger.w(
            "[$pluginId] downloadImg(ImageMsg) 未实现:CDN 加密图片下载无实证路线," +
                "本次调用已忽略 savePath=$savePath"
        )
    }

    // ===== 第四批:朋友圈(PluginSnsMethod,实现见 WeChatSnsSender) =====

    /** uploadText(content):发纯文字朋友圈。 */
    fun uploadText(content: String): Boolean =
        WeChatSnsSender.uploadText(content, null, null)

    /** uploadText(content, sdkId, sdkAppName):带 SDK 标识的纯文字朋友圈。 */
    fun uploadText(content: String, sdkId: String?, sdkAppName: String?): Boolean =
        WeChatSnsSender.uploadText(content, sdkId, sdkAppName)

    /**
     * uploadText(JSONObject):键 content / sdkId / sdkAppName
     * (生态文档的 JSONObject 形态)。content 为空返回 false。
     */
    fun uploadTextJson(jsonObj: JSONObject): Boolean {
        val content = jsonObj.optString("content", "")
        if (content.isEmpty()) {
            Logger.w("[$pluginId] uploadText(JSONObject) content 为空")
            return false
        }
        return WeChatSnsSender.uploadText(
            content,
            jsonObj.optString("sdkId", "").ifEmpty { null },
            jsonObj.optString("sdkAppName", "").ifEmpty { null }
        )
    }

    /**
     * uploadTextAndPicList(content, picPathList[, sdkId, sdkAppName]):
     * picPathList 接受 List 或单个 String 路径(PRELUDE 只按参数个数
     * 分发,这里做归一化)。图片不存在同步返回 false。
     */
    fun uploadTextAndPicList(
        content: String,
        pics: Any?,
        sdkId: String?,
        sdkAppName: String?
    ): Boolean {
        val paths = when (pics) {
            null -> emptyList()
            is String -> listOf(pics)
            is Collection<*> -> pics.map { it?.toString() ?: "" }
            else -> {
                Logger.w("[$pluginId] uploadTextAndPicList 图片参数类型不支持: ${pics.javaClass.name}")
                return false
            }
        }
        return WeChatSnsSender.uploadTextAndPics(content, paths, sdkId, sdkAppName)
    }

    /**
     * uploadTextAndPicList(JSONObject):键 content / picPathList /
     * sdkId / sdkAppName(生态文档的 JSONObject 形态)。
     */
    fun uploadTextAndPicListJson(jsonObj: JSONObject): Boolean {
        val content = jsonObj.optString("content", "")
        val arr = jsonObj.optJSONArray("picPathList")
        val paths = ArrayList<String>()
        if (arr != null) {
            for (i in 0 until arr.length()) {
                val p = arr.optString(i, "")
                if (p.isNotEmpty()) paths.add(p)
            }
        }
        if (paths.isEmpty()) {
            Logger.w("[$pluginId] uploadTextAndPicList(JSONObject) picPathList 为空")
            return false
        }
        return WeChatSnsSender.uploadTextAndPics(
            content,
            paths,
            jsonObj.optString("sdkId", "").ifEmpty { null },
            jsonObj.optString("sdkAppName", "").ifEmpty { null }
        )
    }

    // ===== 第四批:appmsg XML 变体(PluginMsgMethod,实现见 WeChatXmlMsgSender) =====

    /** sendXmlMsg(talker, xml):发送任意 appmsg XML(WeKit 兼容层同名项)。 */
    fun sendXmlMsg(talker: String, xml: String): Boolean =
        WeChatXmlMsgSender.sendXmlAppMsg(talker, xml)

    /** sendCipherMsg(talker, title, content):密文消息。 */
    fun sendCipherMsg(talker: String, title: String, content: String): Boolean =
        WeChatXmlMsgSender.sendCipherMsg(talker, title, content)

    /** sendNoteMsg(talker, content):接龙消息。 */
    fun sendNoteMsg(talker: String, content: String): Boolean =
        WeChatXmlMsgSender.sendNoteMsg(talker, content)

    /** sendAppBrandMsg(talker, title, pagePath, ghName):小程序消息。 */
    fun sendAppBrandMsg(talker: String, title: String, pagePath: String, ghName: String): Boolean =
        WeChatXmlMsgSender.sendAppBrandMsg(talker, title, pagePath, ghName)

    /**
     * sendText(talker, content, callback):生态文档的三参形态。
     * 回调经 ScriptAdapters 适配(脚本对象/Consumer 均可),收到的是
     * 「是否已提交」的 Boolean —— 生态文档称回调参数为服务端 msgId,
     * 但宿主发送通道是 fire-and-forget、拿不到 svrId,WeKit 的同类
     * 兼容层同样回传其 sendText 的 Boolean 结果,这里与 WeKit 对齐。
     * 返回值同普通 sendText:true=已提交到发送线程。
     */
    fun sendTextCb(talker: String, content: String, callback: Any?): Boolean {
        val submitted = WeChatSender.sendText(talker, content)
        val consumer = ScriptAdapters.asConsumer(callback)
        if (callback != null && consumer == null) {
            Logger.w("[$pluginId] sendText 回调类型不支持/适配失败: ${callback.javaClass.name}")
        }
        if (consumer != null) {
            runCatching { consumer.accept(submitted) }
                .onFailure { Logger.e("[$pluginId] sendText 回调执行失败", it) }
        }
        return submitted
    }

    // ===== 第四批:NetScene 直送(WeKit 兼容层额外项,非 生态文档) =====

    /**
     * sendNetScene(scene) / addToQueue(scene):把已组装的 NetScene
     * 对象入队到微信 MMKernel 队列(同 verifyUser 的入队通道)。
     * null 直接忽略并打日志。
     */
    fun sendNetScene(scene: Any?) {
        if (scene == null) {
            Logger.w("[$pluginId] sendNetScene 忽略 null 参数")
            return
        }
        WeChatSender.runAsync("sendNetScene") {
            val ok = WeChatSender.enqueueScene(scene)
            Logger.i("[$pluginId] sendNetScene 入队=$ok scene=${scene.javaClass.name}")
        }
    }

    // ===== 第四批:未实现桩(调用只打日志,不静默失败) =====

    /**
     * compileSnapshot / evalSnapshot:生态的 bshs 快照是其闭源引擎的
     * 私有格式,宿主的补丁版 BeanShell 无快照编译/求值能力,WeKit 的
     * 快照反编译亦依赖其私有密钥 —— 无兼容路线,留桩打日志。
     */
    fun compileSnapshot(path: String) {
        Logger.w("[$pluginId] compileSnapshot 未实现:生态快照格式为其闭源引擎私有格式,本次调用已忽略 path=$path")
    }

    /** evalSnapshot(path):未实现桩(理由同 compileSnapshot)。 */
    fun evalSnapshot(path: String) {
        Logger.w("[$pluginId] evalSnapshot 未实现:生态快照格式为其闭源引擎私有格式,本次调用已忽略 path=$path")
    }

    /** evalSnapshot(InputStream):未实现桩(理由同 compileSnapshot)。 */
    fun evalSnapshotStream(input: java.io.InputStream) {
        Logger.w("[$pluginId] evalSnapshot(InputStream) 未实现:生态快照格式为其闭源引擎私有格式,本次调用已忽略")
    }

    // ===== 第五批:菜单注册(转正) + UI 辅助 =====

    /**
     * 当前菜单收集会话:由 PluginHost 在分发 onCreateChatItemMenu /
     * onCreateHomePopMenu / onCreateConversationItemMenu 期间挂上,
     * 分发结束即摘除。add*MenuItem 只在会话内登记(生态文档:在其他
     * 位置调用会被忽略),登记结果由 PluginHost 收集后交给
     * WeChatUiHooks 注入微信真实菜单,点击时才回调 action。
     */
    @Volatile
    var menuSession: MenuCollectSession? = null

    /** addChatItemMenuItem(title, icon, action):只能在 onCreateChatItemMenu 中调用(生态文档)。icon 为内置图标名,宿主统一用默认图标(与 生态现行行为一致)。 */
    fun addChatItemMenuItem(title: String, icon: String, action: Any?) {
        collectMenuItem(MENU_KIND_CHAT, title, icon, action, "addChatItemMenuItem")
    }

    /** addHomePopMenuItem(title, icon, action):只能在 onCreateHomePopMenu 中调用(生态文档)。 */
    fun addHomePopMenuItem(title: String, icon: String, action: Any?) {
        collectMenuItem(MENU_KIND_HOME, title, icon, action, "addHomePopMenuItem")
    }

    /** addConversationItemMenuItem(title, action):只能在 onCreateConversationItemMenu 中调用(生态文档);该菜单无图标参数。 */
    fun addConversationItemMenuItem(title: String, action: Any?) {
        collectMenuItem(MENU_KIND_CONVERSATION, title, null, action, "addConversationItemMenuItem")
    }

    private fun collectMenuItem(kind: Int, title: String, icon: String?, action: Any?, api: String) {
        val session = menuSession
        if (session == null || session.kind != kind) {
            Logger.w("[$pluginId] $api 只能在对应的菜单创建回调中调用,本次登记已忽略 title=$title")
            return
        }
        if (title.isBlank()) {
            Logger.w("[$pluginId] $api 标题为空,已忽略")
            return
        }
        // 生态文档:同一插件在同一次构建中添加相同标题时只保留第一项
        if (session.items.any { it.title == title }) return
        session.items.add(CollectedMenuItem(pluginId, title, icon, action))
    }

    /** getInputText:读当前聊天页输入框文本(不在聊天页/未捕获到输入框时为空串)。 */
    fun getInputText(): String = WeChatUiHooks.getInputText()

    /** setInputText:把文本写进当前聊天页输入框(经主线程执行);成功返回 true。 */
    fun setInputText(text: String): Boolean = WeChatUiHooks.setInputText(text)

    // ===== 身份 =====

    fun getTargetTalker(): String = CurrentConversation.targetTalker

    /** getCurrentTalker:getTargetTalker 的同义别名(生态文档名为 getTargetTalker)。 */
    fun getCurrentTalker(): String = CurrentConversation.targetTalker

    // ===== 第六批:UI 家族扩容(页面打开 / 当前界面查询 / 对话框 / 会话状态) =====
    // 页面打开与对话框实现在 WeChatUiExt,会话状态在
    // WeChatConversationState;本节只做参数校验与回调接线:对话框的
    // 按钮/结果回调一律经 PluginHost 分发(dispatchLock 串行),不在
    // UI 线程的监听里直接跑插件代码。

    /** openChat(talker):打开与某人的聊天页;空 talker 返回 false。 */
    fun openChat(talker: String): Boolean {
        if (talker.isBlank()) {
            Logger.w("[$pluginId] openChat 忽略空 talker")
            return false
        }
        return WeChatUiExt.openChat(talker)
    }

    /** openContactInfo(wxid):打开好友资料页;空 wxid 返回 false。 */
    fun openContactInfo(wxid: String): Boolean {
        if (wxid.isBlank()) {
            Logger.w("[$pluginId] openContactInfo 忽略空 wxid")
            return false
        }
        return WeChatUiExt.openContactInfo(wxid)
    }

    /** openContactSettings(wxid):打开好友资料设置页;空 wxid 返回 false。 */
    fun openContactSettings(wxid: String): Boolean {
        if (wxid.isBlank()) {
            Logger.w("[$pluginId] openContactSettings 忽略空 wxid")
            return false
        }
        return WeChatUiExt.openContactSettings(wxid)
    }

    /** openUserMoments(wxid):打开某人的朋友圈页;空 wxid 返回 false。 */
    fun openUserMoments(wxid: String): Boolean {
        if (wxid.isBlank()) {
            Logger.w("[$pluginId] openUserMoments 忽略空 wxid")
            return false
        }
        return WeChatUiExt.openUserMoments(wxid)
    }

    /** openMoments():打开朋友圈时间线。 */
    fun openMoments(): Boolean = WeChatUiExt.openMoments()

    /** openScan():打开扫一扫。 */
    fun openScan(): Boolean = WeChatUiExt.openScan()

    /** openWeChatSettings():打开微信设置页。 */
    fun openWeChatSettings(): Boolean = WeChatUiExt.openWeChatSettings()

    /** openFavorites():打开收藏页。 */
    fun openFavorites(): Boolean = WeChatUiExt.openFavorites()

    /** openFinder():打开视频号主页。 */
    fun openFinder(): Boolean = WeChatUiExt.openFinder()

    /** openAddFriends():打开添加朋友页。 */
    fun openAddFriends(): Boolean = WeChatUiExt.openAddFriends()

    /**
     * openActivity(className, extras):通用页面打开 —— 以显式组件打开
     * 任意微信内部 Activity(宿主自创,供命名 API 没覆盖的页面使用)。
     * extras 为 String→String 的 Map(可为 null);空类名返回 false。
     */
    fun openActivity(className: String, extras: Map<*, *>?): Boolean {
        if (className.isBlank()) {
            Logger.w("[$pluginId] openActivity 忽略空类名")
            return false
        }
        val map = LinkedHashMap<String, String>()
        extras?.forEach { (k, v) ->
            if (k != null && v != null) map[k.toString()] = v.toString()
        }
        return WeChatUiExt.openActivity(className, map)
    }

    /** getCurrentActivity():当前界面 Activity 的完整类名(取不到为空串)。 */
    fun getCurrentActivityName(): String = WeChatUiExt.getCurrentActivityName()

    /** isInChat():当前是否在聊天页。 */
    fun isInChat(): Boolean = WeChatUiExt.isInChat()

    /** getCurrentPage():当前页面标识(home/chat/moments/settings/contact_info/webview 或简单类名)。 */
    fun getCurrentPage(): String = WeChatUiExt.getCurrentPage()

    /** isForeground():微信是否在前台。 */
    fun isForeground(): Boolean = WeChatUiExt.isForeground()

    /**
     * showDialog(title, content, onOk, onCancel):在当前界面弹对话框
     * (优先微信 MMAlert,退回系统 AlertDialog)。onOk/onCancel 为无参
     * 回调(可为 null),经 PluginHost 分发执行。标题与内容同时为空
     * 返回 false。
     */
    fun showDialog(title: String, content: String, onOk: Any?, onCancel: Any?): Boolean {
        if (title.isBlank() && content.isBlank()) {
            Logger.w("[$pluginId] showDialog 忽略空标题与空内容")
            return false
        }
        return WeChatUiExt.showDialog(
            title, content, "确定", "取消",
            onOk = {
                if (onOk != null) {
                    PluginHost.dispatchCallbackAction(pluginId, onOk, "showDialog 确定")
                }
            },
            onCancel = {
                if (onCancel != null) {
                    PluginHost.dispatchCallbackAction(pluginId, onCancel, "showDialog 取消")
                }
            }
        )
    }

    /**
     * showConfirmDialog(title, content, callback):确认框,callback 为
     * Consumer<Boolean>(确定 true / 取消 false),经 PluginHost 分发。
     * 标题与内容同时为空返回 false。
     */
    fun showConfirmDialog(title: String, content: String, callback: Any?): Boolean {
        if (title.isBlank() && content.isBlank()) {
            Logger.w("[$pluginId] showConfirmDialog 忽略空标题与空内容")
            return false
        }
        return WeChatUiExt.showConfirmDialog(title, content) { result ->
            if (callback != null) {
                PluginHost.dispatchConsumerCallback(pluginId, callback, result, "showConfirmDialog")
            }
        }
    }

    /**
     * showInputDialog(title, hint, callback):输入框弹窗,callback 为
     * Consumer<String?>(确定回传输入文本 / 取消回传 null),经
     * PluginHost 分发。标题为空返回 false。
     */
    fun showInputDialog(title: String, hint: String, callback: Any?): Boolean {
        if (title.isBlank()) {
            Logger.w("[$pluginId] showInputDialog 忽略空标题")
            return false
        }
        return WeChatUiExt.showInputDialog(title, hint, "") { text ->
            if (callback != null) {
                PluginHost.dispatchConsumerCallback(pluginId, callback, text, "showInputDialog")
            }
        }
    }

    /** setConversationTop(talker, top):置顶/取消置顶会话;空 talker 返回 false。 */
    fun setConversationTop(talker: String, top: Boolean): Boolean {
        if (talker.isBlank()) {
            Logger.w("[$pluginId] setConversationTop 忽略空 talker")
            return false
        }
        return WeChatConversationState.setTop(talker, top)
    }

    /** isConversationTop(talker):会话是否已置顶;空 talker 返回 false。 */
    fun isConversationTop(talker: String): Boolean {
        if (talker.isBlank()) return false
        return WeChatConversationState.isTop(talker)
    }

    /** setConversationDnd(talker, dnd):设置消息免打扰(仅非群;群返回 false);空 talker 返回 false。 */
    fun setConversationDnd(talker: String, dnd: Boolean): Boolean {
        if (talker.isBlank()) {
            Logger.w("[$pluginId] setConversationDnd 忽略空 talker")
            return false
        }
        return WeChatConversationState.setDnd(talker, dnd)
    }

    /** isConversationDnd(talker):会话是否免打扰;空 talker 返回 false。 */
    fun isConversationDnd(talker: String): Boolean {
        if (talker.isBlank()) return false
        return WeChatConversationState.isDnd(talker)
    }

    /** markConversationRead(talker):清除某会话未读;空 talker 返回 false。 */
    fun markConversationRead(talker: String): Boolean {
        if (talker.isBlank()) {
            Logger.w("[$pluginId] markConversationRead 忽略空 talker")
            return false
        }
        return WeChatConversationState.markRead(talker)
    }

    /** markAllConversationsRead():清除全部会话未读,返回处理数。 */
    fun markAllConversationsRead(): Int = WeChatConversationState.markAllRead()

    /** getUnreadCount(talker):某会话未读数(自创,查 rconversation);空 talker 返回 0。 */
    fun getUnreadCount(talker: String): Int {
        if (talker.isBlank()) return 0
        return WeChatConversationState.getUnreadCount(talker)
    }

    /** getTotalUnreadCount():全部会话未读总数(自创)。 */
    fun getTotalUnreadCount(): Int = WeChatConversationState.getTotalUnreadCount()

    /** getChatInfo(talker):会话信息包(自创:显示名/是否群/成员数/未读/置顶/免打扰);空 talker 返回空 Map。 */
    fun getChatInfo(talker: String): Map<String, Any?> {
        if (talker.isBlank()) return emptyMap()
        return WeChatConversationState.getChatInfo(talker)
    }

    // ===== 第七批:聊天界面家族补项(群信息页 / 发朋友圈 / 当前聊天信息 / 键盘) =====

    /** openChatroomInfo(talker):打开群聊信息页;空 talker 或非群 id 返回 false(该页只接受群 id)。 */
    fun openChatroomInfo(talker: String): Boolean {
        if (talker.isBlank()) {
            Logger.w("[$pluginId] openChatroomInfo 忽略空 talker")
            return false
        }
        if (!talker.endsWith("@chatroom") && !talker.endsWith("@im.chatroom")) {
            Logger.w("[$pluginId] openChatroomInfo 忽略非群 id: $talker")
            return false
        }
        return WeChatUiExt.openChatroomInfo(talker)
    }

    /** openSnsPost():打开发朋友圈编辑页(空白图文编辑)。 */
    fun openSnsPost(): Boolean = WeChatUiExt.openSnsPost()

    /**
     * getCurrentChatInfo():当前聊天会话的信息包(自创打包:
     * getChatInfo(getTargetTalker()));不在聊天页(无当前会话或
     * 当前界面不是聊天页)返回 null。
     */
    fun getCurrentChatInfo(): Map<String, Any?>? {
        val talker = CurrentConversation.targetTalker
        if (talker.isBlank() || !WeChatUiExt.isInChat()) return null
        return getChatInfo(talker)
    }

    /** showKeyboard():弹出软键盘(聚焦当前聊天输入框);不在聊天页返回 false。 */
    fun showKeyboard(): Boolean = WeChatUiHooks.showKeyboard()

    /** hideKeyboard():收起软键盘;不在聊天页返回 false。 */
    fun hideKeyboard(): Boolean = WeChatUiHooks.hideKeyboard()

    // ===== 第八批:批发扩容(会话列表 / 聊天界面 / 个人 / 通讯录 / 发现 / 系统工具 / 红包) =====
    // 实现分别在 WeChatConversationState(会话列表)、WeChatUiExt /
    // WeChatUiHooks(界面)、WeChatContacts(通讯录/消息查)、
    // WeChatSystemExt(系统工具)、WeChatRedPacket(红包);本节只做
    // 参数校验与转发。各 API 的证据与置信度见 README 第八批条目。

    /** getConversationList():全部会话打包列表(显示名/未读/置顶/免打扰/最后消息摘要,按时间倒序)。 */
    fun getConversationList(): List<Map<String, Any?>> =
        WeChatConversationState.getConversationList()

    /** getTopConversations():只含置顶会话的列表。 */
    fun getTopConversations(): List<Map<String, Any?>> =
        WeChatConversationState.getTopConversations()

    /** searchConversation(keyword):按会话 id/显示名/摘要搜会话;空关键词返回空列表。 */
    fun searchConversation(keyword: String): List<Map<String, Any?>> {
        if (keyword.isBlank()) return emptyList()
        return WeChatConversationState.searchConversation(keyword)
    }

    /** deleteConversation(talker):删会话不删聊天记录(微信原生「不显示该聊天」);空 talker 返回 false。 */
    fun deleteConversation(talker: String): Boolean {
        if (talker.isBlank()) {
            Logger.w("[$pluginId] deleteConversation 忽略空 talker")
            return false
        }
        return WeChatConversationState.deleteConversation(talker)
    }

    /** switchToTab(name):按名切主页 tab(wechat/contacts/discover/me 或 微信/通讯录/发现/我)。 */
    fun switchToTab(name: String): Boolean = WeChatUiExt.switchToTabByName(name)

    /** switchToTabIndex(index):按序号切主页 tab(0 微信 / 1 通讯录 / 2 发现 / 3 我)。 */
    fun switchToTabIndex(index: Int): Boolean = WeChatUiExt.switchToTab(index)

    /** clickSendButton():点击聊天页发送按钮(走微信原生发送监听);不在聊天页/输入为空返回 false。 */
    fun clickSendButton(): Boolean = WeChatUiHooks.clickSendButton()

    /** sendInputContent():把当前输入框内容直接发出并清空输入框;不在聊天页/输入为空返回 false。 */
    fun sendInputContent(): Boolean = WeChatUiHooks.sendInputContent()

    /** getChatTitle():当前聊天页标题文本;不在聊天页返回空串。 */
    fun getChatTitle(): String = WeChatUiExt.getChatTitle()

    /** openAddressBook():打开通讯录 —— 通讯录是主页 tab 而非独立 Activity,等价 switchToTab(1)。 */
    fun openAddressBook(): Boolean = WeChatUiExt.switchToTab(1)

    /**
     * getSelfInfo():本人资料打包 —— wxid / alias(微信号)/ nickname /
     * avatarUrl(大图)/ gender(1 男 / 2 女 / 0 未设置)/ signature /
     * country / province / city。来源:ConfigStorage 资料键(WeKit
     * SelfProfileField)+ img_flag 头像,拿不到的字段为空串/0。
     */
    fun getSelfInfo(): Map<String, Any?> {
        val wxid = SelfInfo.wxId
        val info = LinkedHashMap<String, Any?>()
        info["wxid"] = wxid
        info["alias"] = SelfInfo.alias
        info["nickname"] = runCatching { SelfInfo.nickname }.getOrDefault("")
        info["avatarUrl"] = if (wxid.isEmpty()) "" else
            runCatching { WeChatContacts.getAvatarUrl(wxid, true) }.getOrDefault("")
        info["gender"] = runCatching { SelfInfo.gender }.getOrDefault(0)
        info["signature"] = runCatching { SelfInfo.signature }.getOrDefault("")
        info["country"] = runCatching { SelfInfo.countryCode }.getOrDefault("")
        info["province"] = runCatching { SelfInfo.province }.getOrDefault("")
        info["city"] = runCatching { SelfInfo.city }.getOrDefault("")
        return info
    }

    /** openSelfInfo():打开个人信息页(setting_new 容器 + 个人信息组,失败回退旧版页)。 */
    fun openSelfInfo(): Boolean = WeChatUiExt.openSelfInfo()

    /** openMyQrCode():打开我的二维码页。 */
    fun openMyQrCode(): Boolean = WeChatUiExt.openMyQrCode()

    /** openShopping():打开购物页(MallIndexUIv2)。 */
    fun openShopping(): Boolean = WeChatUiExt.openShopping()

    /** openMomentsMsg():打开朋友圈互动消息页(全部互动)。 */
    fun openMomentsMsg(): Boolean = WeChatUiExt.openMomentsMsg()

    /** searchContact(keyword):按昵称/备注/wxid/微信号模糊查好友;空关键词返回空列表。 */
    fun searchContact(keyword: String): List<FriendInfo> {
        if (keyword.isBlank()) return emptyList()
        return WeChatContacts.searchContacts(keyword)
    }

    /** getFriendInfo(wxid):单个好友的完整 FriendInfo;查不到返回 null。 */
    fun getFriendInfo(wxid: String): FriendInfo? {
        if (wxid.isBlank()) return null
        return WeChatContacts.getFriendInfo(wxid)
    }

    /** getContactCount():好友总数。 */
    fun getContactCount(): Int = WeChatContacts.getContactCount()

    /** getBlackList():黑名单好友列表(rcontact type 黑名单位)。 */
    fun getBlackList(): List<FriendInfo> = WeChatContacts.getBlackList()

    /** getNewFriendList():收到的好友申请列表(wxid/ticket/scene/content)。 */
    fun getNewFriendList(): List<Map<String, Any?>> = WeChatContacts.getNewFriendList()

    /** getContactInfo(wxid):单个联系人全字段打包(rcontact + img_flag);查不到返回 null。 */
    fun getContactInfo(wxid: String): Map<String, Any?>? {
        if (wxid.isBlank()) return null
        return WeChatContacts.getContactInfo(wxid)
    }

    /** getChatroomInfo(chatroomId):群详情打包(群名/群主/人数/公告);查不到返回 null。 */
    fun getChatroomInfo(chatroomId: String): Map<String, Any?>? {
        if (chatroomId.isBlank()) return null
        return WeChatContacts.getChatroomInfo(chatroomId)
    }

    /**
     * getSnsList(limit):最近朋友圈列表(SnsInfo 表,独立 SNS 库)。
     * SNS 库连接靠写事件截获,本进程还没写过朋友圈表时返回空列表
     * (先打开一次朋友圈);content 为 protobuf 字节的 UTF-8 解码串,
     * 非 XML 原文(见 WeChatSnsQuery 类头)。
     */
    fun getSnsList(limit: Int): List<Map<String, Any?>> = WeChatSnsQuery.getSnsList(limit)

    /** getSnsById(snsId):按 snsId 查单条朋友圈;查不到返回 null。 */
    fun getSnsById(snsId: Long): Map<String, Any?>? {
        if (snsId == 0L) return null
        return WeChatSnsQuery.getSnsById(snsId)
    }

    /** getMessageById(msgId):按本地 msgId 查单条消息(扫尾差集);查不到返回 null。 */
    fun getMessageById(msgId: Long): MsgInfoBean? {
        if (msgId <= 0) return null
        return WeChatContacts.getMessageById(msgId)
    }

    /** getMessageBySvrId(svrId):按服务端 msgSvrId 查单条消息(扫尾差集);查不到返回 null。 */
    fun getMessageBySvrId(svrId: Long): MsgInfoBean? {
        if (svrId <= 0) return null
        return WeChatContacts.getMessageBySvrId(svrId)
    }

    /** getRedPacketInfo(msgId):只读解析一条红包消息(金额不在消息 XML 内,不提供);消息不存在返回 null。 */
    fun getRedPacketInfo(msgId: Long): Map<String, Any?>? {
        if (msgId <= 0) return null
        return WeChatRedPacket.getInfo(msgId)
    }

    /**
     * openRedPacket(msgId):打开该红包的宿主领取页(「开」由用户自己
     * 点,宿主不发领取请求)。**敏感自动化:自动打开红包领取页可能
     * 触发微信风控,谨慎使用。** 非红包/不存在返回 false。
     */
    fun openRedPacket(msgId: Long): Boolean {
        if (msgId <= 0) return false
        return WeChatRedPacket.open(msgId)
    }

    /** showToast(text):微信进程内 Toast(无插件前缀);空文本返回 false。 */
    fun showToast(text: String): Boolean = WeChatSystemExt.showToast(text)

    /** getClipboardText():系统剪贴板纯文本(无内容为空串)。 */
    fun getClipboardText(): String = WeChatSystemExt.getClipboardText()

    /** setClipboardText(text):写系统剪贴板纯文本。 */
    fun setClipboardText(text: String): Boolean = WeChatSystemExt.setClipboardText(text)

    /** vibrate(ms):震动指定毫秒;非正数返回 false。 */
    fun vibrate(ms: Long): Boolean = WeChatSystemExt.vibrate(ms)

    /** saveImageToGallery(path):把本地图片存进系统相册(需 Android 10+);文件不存在返回 false。 */
    fun saveImageToGallery(path: String): Boolean {
        if (path.isBlank()) return false
        return WeChatSystemExt.saveImageToGallery(path)
    }

    /** getDeviceModel():设备型号(Build 直读)。 */
    fun getDeviceModel(): String = WeChatSystemExt.getDeviceModel()

    /** getAndroidVersion():系统版本串("Android 14 (API 34)" 形态)。 */
    fun getAndroidVersion(): String = WeChatSystemExt.getAndroidVersion()

    /** getWeChatVersionName():当前微信版本名(如 8.0.80)。 */
    fun getWeChatVersionName(): String = PluginHost.hostVerName

    /** openUrl(url):用系统浏览器打开 http/https 链接;其他协议返回 false。 */
    fun openUrl(url: String): Boolean {
        if (url.isBlank()) return false
        return WeChatSystemExt.openUrl(url)
    }

    /** getBatteryLevel():电量百分比 0..100,失败返回 -1。 */
    fun getBatteryLevel(): Int = WeChatSystemExt.getBatteryLevel()

    /** isCharging():是否正在充电(含已充满)。 */
    fun isCharging(): Boolean = WeChatSystemExt.isCharging()

    /** getNetworkType():"wifi" / "mobile" / "none" / "other"。 */
    fun getNetworkType(): String = WeChatSystemExt.getNetworkType()

    /** isScreenOn():屏幕是否点亮。 */
    fun isScreenOn(): Boolean = WeChatSystemExt.isScreenOn()

    /**
     * isNightMode():宿主当前是否夜间模式(供插件整页界面/面板配色)。
     * 读微信 Application 的 uiMode,与宿主管理弹窗的判定同口径。
     */
    fun isNightMode(): Boolean {
        val ctx = app() ?: return false
        return (ctx.resources.configuration.uiMode and
            android.content.res.Configuration.UI_MODE_NIGHT_MASK) ==
            android.content.res.Configuration.UI_MODE_NIGHT_YES
    }

    /** restartWeChat():挂拉起闹钟后杀本进程重启微信(只应在主进程调用)。 */
    fun restartWeChat(): Boolean = WeChatSystemExt.restartWeChat()

    /** openAppDetailSettings():打开微信在系统设置里的应用详情页。 */
    fun openAppDetailSettings(): Boolean = WeChatSystemExt.openAppDetailSettings()

    fun getLoginWxid(): String = SelfInfo.wxId

    /** getLoginAlias:当前账号微信号(ConfigStorage 键 42);未设置时按 生态文档回退 wxid。 */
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
        // 回调形态统一经 ScriptAdapters 归一成真 Consumer 再分发:真 Consumer
        // 实例、Script* 镜像实例、以及 bsh 脚本对象(bsh.This,经 getInterface
        // 拿 Proxy 实现 —— 真机上唯一可靠的脚本回调形态,见 ScriptFn.kt 文件头)。
        // 都不匹配则打警告,避免回调被静默丢弃还无从排查;bsh 适配过程自身
        // 的失败原因由 ScriptAdapters 打日志。
        val consumer = ScriptAdapters.asConsumer(callback)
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
        // 回调适配同 hookBefore(真 Consumer / Script* 镜像 / bsh 脚本对象)。
        val consumer = ScriptAdapters.asConsumer(callback)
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
        // 回调适配同 hookBefore(真 Function / Script* 镜像 / bsh 脚本对象,
        // 脚本对象需在命名空间里定义 apply(param) 方法)。
        val fn = ScriptAdapters.asFunction(function)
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

    // ===== 第十批:开放 SQL(只读逃生舱,校验在 WeChatOpenDb) =====

    /** 脚本传来的参数(List/数组/单值)→ 字符串数组,给 SQL 占位符绑定用。 */
    private fun toStringArray(args: Any?): Array<String> = when (args) {
        null -> emptyArray()
        is Array<*> -> Array(args.size) { args[it]?.toString() ?: "" }
        is List<*> -> Array(args.size) { args[it]?.toString() ?: "" }
        else -> arrayOf(args.toString())
    }

    /** 脚本传来的集合(List/数组/单值)→ 字符串列表。 */
    private fun toStringList(v: Any?): List<String> = when (v) {
        null -> emptyList()
        is Array<*> -> v.map { it?.toString() ?: "" }
        is List<*> -> v.map { it?.toString() ?: "" }
        else -> listOf(v.toString())
    }

    fun querySql(sql: String): List<Map<String, Any?>> =
        WeChatOpenDb.queryMain(sql, emptyArray())

    fun querySql(sql: String, args: Any?): List<Map<String, Any?>> =
        WeChatOpenDb.queryMain(sql, toStringArray(args))

    fun querySnsSql(sql: String): List<Map<String, Any?>> =
        WeChatOpenDb.querySns(sql, emptyArray())

    fun querySnsSql(sql: String, args: Any?): List<Map<String, Any?>> =
        WeChatOpenDb.querySns(sql, toStringArray(args))

    // ===== 第十批:联系人扩展(只读查询,走 DbCapture) =====

    fun contactExists(wxid: String): Boolean = WeChatContacts.contactExists(wxid)

    fun getContactType(wxid: String): Int = WeChatContacts.getContactType(wxid)

    fun isFriend(wxid: String): Boolean = WeChatContacts.isFriend(wxid)

    fun isBlacklisted(wxid: String): Boolean = WeChatContacts.isBlacklisted(wxid)

    fun getAlias(wxid: String): String = WeChatContacts.getAlias(wxid)

    fun getWxidByAlias(alias: String): String = WeChatContacts.getWxidByAlias(alias)

    fun getWxidByNickname(nickname: String): String =
        WeChatContacts.getWxidByNickname(nickname)

    fun getContactLabelNames(wxid: String): List<String> =
        WeChatContacts.getContactLabelNames(wxid)

    fun getLabelMemberCount(labelId: String): Int =
        WeChatContacts.getLabelMemberCount(labelId)

    fun getGroupCount(): Int = WeChatContacts.getGroupCount()

    fun getOfficialCount(): Int = WeChatContacts.getOfficialCount()

    fun getGroupOwner(roomId: String): String = WeChatContacts.getGroupOwner(roomId)

    fun isGroupOwner(roomId: String, wxid: String): Boolean =
        WeChatContacts.isGroupOwner(roomId, wxid)

    fun getGroupsOfMember(wxid: String): List<String> =
        WeChatContacts.getGroupsOfMember(wxid)

    fun getCommonGroups(wxid: String): List<String> =
        WeChatContacts.getCommonGroups(wxid)

    fun getGroupMemberDisplayNames(roomId: String): Map<String, String> =
        WeChatContacts.getGroupMemberDisplayNames(roomId)

    fun searchGroups(keyword: String): List<GroupInfo> =
        WeChatContacts.searchGroups(keyword)

    fun getFriendRequestCount(): Int = WeChatContacts.getFriendRequestCount()

    // ===== 第十批:消息只读查询(message 表,走 DbCapture) =====

    fun countMessages(talker: String): Int = WeChatMsgQuery.countMessages(talker)

    fun countAllMessages(): Int = WeChatMsgQuery.countAllMessages()

    fun countMessagesByType(talker: String, type: Int): Int =
        WeChatMsgQuery.countMessagesByType(talker, type)

    fun countMessagesToday(): Int = WeChatMsgQuery.countMessagesToday()

    fun searchMessages(keyword: String, limit: Int): List<MsgInfoBean> =
        WeChatMsgQuery.searchMessages(keyword, limit)

    fun searchMessagesInTalker(
        talker: String,
        keyword: String,
        limit: Int
    ): List<MsgInfoBean> = WeChatMsgQuery.searchMessagesInTalker(talker, keyword, limit)

    fun getMessagesByType(talker: String, type: Int, limit: Int): List<MsgInfoBean> =
        WeChatMsgQuery.getMessagesByType(talker, type, limit)

    fun getMessagesBetween(
        talker: String,
        startMs: Long,
        endMs: Long,
        limit: Int
    ): List<MsgInfoBean> = WeChatMsgQuery.getMessagesBetween(talker, startMs, endMs, limit)

    fun getLatestMessage(talker: String): MsgInfoBean? =
        WeChatMsgQuery.getLatestMessage(talker)

    fun getMessagesAfter(talker: String, msgId: Long, limit: Int): List<MsgInfoBean> =
        WeChatMsgQuery.getMessagesAfter(talker, msgId, limit)

    fun getImageMessages(talker: String, limit: Int): List<MsgInfoBean> =
        WeChatMsgQuery.getImageMessages(talker, limit)

    fun getVideoMessages(talker: String, limit: Int): List<MsgInfoBean> =
        WeChatMsgQuery.getVideoMessages(talker, limit)

    fun getVoiceMessages(talker: String, limit: Int): List<MsgInfoBean> =
        WeChatMsgQuery.getVoiceMessages(talker, limit)

    fun getSystemMessages(talker: String, limit: Int): List<MsgInfoBean> =
        WeChatMsgQuery.getSystemMessages(talker, limit)

    fun getMsgImgPath(msgId: Long): String = WeChatMsgQuery.getMsgImgPath(msgId)

    // ===== 第十批:朋友圈扩展(SNS 独立库只读查询) =====

    fun getSnsListByUser(userName: String, limit: Int): List<Map<String, Any?>> =
        WeChatSnsQuery.getSnsListByUser(userName, limit)

    fun getSnsCount(): Int = WeChatSnsQuery.getSnsCount()

    fun getSnsCountByUser(userName: String): Int =
        WeChatSnsQuery.getSnsCountByUser(userName)

    fun getSnsCommentCount(snsId: Long): Int = WeChatSnsQuery.getSnsCommentCount(snsId)

    fun getSnsComments(snsId: Long, limit: Int): List<Map<String, Any?>> =
        WeChatSnsQuery.getSnsComments(snsId, limit)

    fun getSnsAuthorList(limit: Int): List<String> =
        WeChatSnsQuery.getSnsAuthorList(limit)

    fun getSnsSince(sinceSec: Long, limit: Int): List<Map<String, Any?>> =
        WeChatSnsQuery.getSnsSince(sinceSec, limit)

    // ===== 第十一批:朋友圈防删除归档 + 媒体解析(WeChatSnsGuard / WeChatSnsMedia) =====

    /** getDeletedSnsList(limit):宿主归档的已删除朋友圈(最新删除在前,行口径同 getSnsList,多 deletedAt)。 */
    fun getDeletedSnsList(limit: Int): List<Map<String, Any?>> =
        WeChatSnsGuard.deletedSnsList(limit)

    /** getDeletedSnsById(snsId):归档里的一条已删除朋友圈;没有返回 null。 */
    fun getDeletedSnsById(snsId: Long): Map<String, Any?>? =
        WeChatSnsGuard.deletedSnsById(snsId)

    /** getDeletedSnsComments(snsId):某条朋友圈下已删除的评论归档(含 contentText 解出的评论文本)。 */
    fun getDeletedSnsComments(snsId: Long): List<Map<String, Any?>> =
        WeChatSnsGuard.deletedSnsComments(snsId)

    /** clearDeletedSns():清空宿主已删除归档(动态+评论)。 */
    fun clearDeletedSns(): Boolean = WeChatSnsGuard.clearDeleted()

    /** setSnsArchiveEnabled(b):宿主已删除归档总开关(只管存不存,删除回调照常分发)。 */
    fun setSnsArchiveEnabled(enabled: Boolean) =
        WeChatSnsGuard.setArchiveEnabled(enabled)

    /** isSnsArchiveEnabled():归档开关当前状态(默认开)。 */
    fun isSnsArchiveEnabled(): Boolean = WeChatSnsGuard.isArchiveEnabled()

    /** 一条朋友圈的 content 原始字节:活行优先,已删除的从归档取。 */
    private fun snsContentBytes(snsId: Long): Pair<ByteArray, Boolean>? {
        WeChatSnsQuery.getSnsContentBytes(snsId)?.let { return it to false }
        WeChatSnsGuard.deletedSnsContentBytes(snsId)?.let { return it to true }
        return null
    }

    /**
     * getSnsMediaList(snsId):从 TimeLineObject protobuf 解出的媒体
     * 数组(id/type/url/thumbUrl/宽高/实况标记;字段证据见
     * WeChatSnsMedia)。活行与已删除归档都可解;无此条/无媒体返回空。
     */
    fun getSnsMediaList(snsId: Long): List<Map<String, Any?>> {
        val (bytes, _) = snsContentBytes(snsId) ?: return emptyList()
        return WeChatSnsMedia.parseMediaList(bytes)
    }

    /**
     * getSnsDetail(snsId):解析后的朋友圈详情——text(正文)/
     * contentType/userName/createTime/title/description/media,
     * 附 snsId 与 deleted(是否来自已删除归档)。解析不出返回 null。
     */
    fun getSnsDetail(snsId: Long): Map<String, Any?>? {
        val (bytes, fromArchive) = snsContentBytes(snsId) ?: return null
        val detail = WeChatSnsMedia.parseTimeline(bytes) ?: return null
        val out = LinkedHashMap<String, Any?>(detail)
        out["snsId"] = snsId
        out["deleted"] = fromArchive
        return out
    }

    // ===== 第十批:会话状态扩展(只读) =====

    fun getMuteUnreadTotal(): Int = WeChatConversationState.getMuteUnreadTotal()

    fun getUnreadConversationCount(): Int =
        WeChatConversationState.getUnreadConversationCount()

    fun getTotalConversationCount(): Int =
        WeChatConversationState.getTotalConversationCount()

    fun getAtMeConversationList(): List<String> =
        WeChatConversationState.getAtMeConversationList()

    fun getConversationLastTime(talker: String): Long =
        WeChatConversationState.getConversationLastTime(talker)

    fun getDndConversationList(): List<String> =
        WeChatConversationState.getDndConversationList()

    // ===== 第十批:系统/进程扩展 + Intent 逃生舱 =====

    fun getScreenWidthPx(): Int = WeChatSystemExt.getScreenWidthPx()

    fun getScreenHeightPx(): Int = WeChatSystemExt.getScreenHeightPx()

    fun getScreenDensity(): Float = WeChatSystemExt.getScreenDensity()

    fun getScreenDpi(): Int = WeChatSystemExt.getScreenDpi()

    fun getLocaleLanguage(): String = WeChatSystemExt.getLocaleLanguage()

    fun getTimeZoneId(): String = WeChatSystemExt.getTimeZoneId()

    fun isPackageInstalled(pkg: String): Boolean =
        WeChatSystemExt.isPackageInstalled(pkg)

    fun getWeChatVersionCode(): Int = WeChatSystemExt.getWeChatVersionCode()

    fun getTotalMemoryBytes(): Long = WeChatSystemExt.getTotalMemoryBytes()

    fun getAvailableMemoryBytes(): Long = WeChatSystemExt.getAvailableMemoryBytes()

    fun getStorageTotalBytes(): Long = WeChatSystemExt.getStorageTotalBytes()

    fun getStorageFreeBytes(): Long = WeChatSystemExt.getStorageFreeBytes()

    fun getBatteryTemperature(): Float = WeChatSystemExt.getBatteryTemperature()

    fun getBatteryVoltage(): Int = WeChatSystemExt.getBatteryVoltage()

    fun getUptimeMillis(): Long = WeChatSystemExt.getUptimeMillis()

    fun getProcessName(): String = WeChatSystemExt.getProcessName()

    fun isMainProcess(): Boolean = WeChatSystemExt.isMainProcess()

    fun getMyPid(): Int = WeChatSystemExt.getMyPid()

    /** 逃生舱:按类名在微信内启动任意 Activity(extras 走 Map 归一灌入)。 */
    fun startActivity(className: String, extras: Map<*, *>?): Boolean =
        WeChatSystemExt.startActivity(className, extras)

    /** 逃生舱:发任意 action 的 Intent(data 为 URI 字符串,可空)。 */
    fun sendIntent(action: String, data: String?, extras: Map<*, *>?): Boolean =
        WeChatSystemExt.sendIntent(action, data, extras)

    /** 逃生舱:打开任意 scheme(weixin:// / tel: / geo: 等)。 */
    fun openScheme(uri: String): Boolean = WeChatSystemExt.openScheme(uri)

    // ===== 第十批:纯工具箱(哈希/编解码/zip/图片/文件/JSON/时间) =====

    fun fileMd5(path: String): String = WeChatToolExt.fileMd5(path)

    fun fileSha1(path: String): String = WeChatToolExt.fileSha1(path)

    fun fileSha256(path: String): String = WeChatToolExt.fileSha256(path)

    fun textMd5(text: String): String = WeChatToolExt.textMd5(text)

    fun textSha1(text: String): String = WeChatToolExt.textSha1(text)

    fun textSha256(text: String): String = WeChatToolExt.textSha256(text)

    fun base64Encode(text: String): String = WeChatToolExt.base64Encode(text)

    fun base64Decode(text: String): String = WeChatToolExt.base64Decode(text)

    fun base64EncodeFile(path: String): String = WeChatToolExt.base64EncodeFile(path)

    fun urlEncode(text: String): String = WeChatToolExt.urlEncode(text)

    fun urlDecode(text: String): String = WeChatToolExt.urlDecode(text)

    fun zipFiles(paths: Any?, zipPath: String): Boolean =
        WeChatToolExt.zipFiles(toStringList(paths), zipPath)

    fun unzipFile(zipPath: String, destDir: String): Boolean =
        WeChatToolExt.unzipFile(zipPath, destDir)

    fun getImageSize(path: String): Map<String, Any?> =
        WeChatToolExt.getImageSize(path)

    fun compressImage(srcPath: String, dstPath: String, quality: Int): Boolean =
        WeChatToolExt.compressImage(srcPath, dstPath, quality)

    fun readTextFile(path: String): String = WeChatToolExt.readTextFile(path)

    fun writeTextFile(path: String, text: String): Boolean =
        WeChatToolExt.writeTextFile(path, text)

    fun appendTextFile(path: String, text: String): Boolean =
        WeChatToolExt.appendTextFile(path, text)

    fun fileExists(path: String): Boolean = WeChatToolExt.fileExists(path)

    fun isFile(path: String): Boolean = WeChatToolExt.isFile(path)

    fun isDirectory(path: String): Boolean = WeChatToolExt.isDirectory(path)

    fun getFileSize(path: String): Long = WeChatToolExt.getFileSize(path)

    fun getFileLastModified(path: String): Long =
        WeChatToolExt.getFileLastModified(path)

    fun deleteFile(path: String): Boolean = WeChatToolExt.deleteFile(path)

    fun listDir(path: String): List<String> = WeChatToolExt.listDir(path)

    fun copyFile(srcPath: String, dstPath: String): Boolean =
        WeChatToolExt.copyFile(srcPath, dstPath)

    fun moveFile(srcPath: String, dstPath: String): Boolean =
        WeChatToolExt.moveFile(srcPath, dstPath)

    fun createDirs(path: String): Boolean = WeChatToolExt.createDirs(path)

    fun getFileName(path: String): String = WeChatToolExt.getFileName(path)

    fun getFileExtension(path: String): String = WeChatToolExt.getFileExtension(path)

    fun parseJson(text: String): Map<String, Any?> = WeChatToolExt.parseJson(text)

    fun toJson(value: Any?): String = WeChatToolExt.toJsonText(value)

    fun formatTime(millis: Long): String =
        WeChatToolExt.formatTime(millis, "yyyy-MM-dd HH:mm:ss")

    fun formatTime(millis: Long, pattern: String): String =
        WeChatToolExt.formatTime(millis, pattern)

    fun randomUUID(): String = WeChatToolExt.randomUUID()

    fun getCurrentTimeMillis(): Long = WeChatToolExt.currentTimeMillis()

    // ===== 第十批:宿主协作(共享 KV / 广播 / 跨插件调用 / 自管理) =====

    /** 全局共享 KV 写入(所有插件可见;value 为 null 等价删除)。 */
    fun setSharedValue(key: String, value: Any?) =
        PluginHost.setSharedValue(key, value)

    fun getSharedValue(key: String): Any? = PluginHost.getSharedValue(key)

    fun removeSharedValue(key: String): Any? = PluginHost.removeSharedValue(key)

    fun getSharedKeys(): Set<String> = PluginHost.sharedKeys()

    fun clearSharedValues() = PluginHost.clearSharedValues()

    /** 向其他全部插件广播(onPluginBroadcast 回调接收)。 */
    fun broadcastToPlugins(action: String, data: Any?) =
        PluginHost.broadcastToPlugins(pluginId, action, data)

    /**
     * 调用另一个插件的全局方法并拿返回值。args 可传 List/数组/
     * 单值/null,桥内归一成实参数组;目标未加载或方法不存在返回 null。
     */
    fun callPluginMethod(targetId: String, method: String, args: Any?): Any? {
        val arr: Array<Any?> = when (args) {
            null -> emptyArray()
            is Array<*> -> Array(args.size) { args[it] }
            is List<*> -> Array(args.size) { args[it] }
            else -> arrayOf(args)
        }
        return PluginHost.callPluginMethod(targetId, method, arr)
    }

    /** 卸载本插件自己(脚本后续代码仍会跑完本次调用)。 */
    fun unloadSelf(): Boolean = runCatching {
        PluginHost.unloadPlugin(pluginId)
        true
    }.getOrDefault(false)

    /** 打开本插件自己的设置(等价于管理页点本插件的「设置」)。 */
    fun openPluginSettings(): Boolean = PluginHost.openSettings(pluginId)

    /** 模块版本(宿主写死,与发布版本对齐时改这里)。 */
    fun getModuleVersion(): String = "1.0.0"

    /** 是否群聊会话(@chatroom 后缀)。 */
    fun isChatroom(wxid: String): Boolean = wxid.endsWith("@chatroom")

    /** 是否公众号(gh_ 前缀)。 */
    fun isOfficialAccount(wxid: String): Boolean = wxid.startsWith("gh_")

    /** 是否登录账号自己。 */
    fun isSelfWxid(wxid: String): Boolean =
        wxid.isNotEmpty() && wxid == SelfInfo.wxId
}
