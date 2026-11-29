package simple.hook.webox.core

import android.content.ContentValues
import java.lang.reflect.Modifier
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import kotlin.random.Random

/**
 * 微信消息发送与系统消息插入。
 *
 * sendText 的路径参考 Ujhhgtg/WeKit 的 WeMessageApi.sendText(独立实现):
 * 1. DexKit 定位 NetSceneSendMsg 类与构造器 (String, String, int, int, Object[, String]);
 * 2. 构造场景对象 (talker, content, 1, 0, null[, ""]);
 * 3. 拿到 NetSceneQueue 实例(其静态单例 getter),调 post 方法
 *    (参数为 NetSceneBase、返回 boolean)入队发送。
 *
 * insertSystemMsg 同样参考 WeKit 的 createSimpleMsgInfoAndInsert:
 * ContentValues(msgid=0 / msgSvrId=时间+随机 / type / status=3 / createTime /
 * talker / content)→ MsgInfo 实例 → 调 MsgInfoStorage 的入库方法,由微信
 * 存储层分配 msgId、更新会话并通知 UI;存储层路径失败才兜底直写 WCDB 的
 * message 表(见 DbCapture.insertMessageRow)。
 */
object WeChatSender {

    @Volatile
    private var hostLoader: ClassLoader? = null

    fun init(classLoader: ClassLoader) {
        hostLoader = classLoader
    }

    // ---- 发送执行器 ----

    /**
     * 发送专用后台执行器(WeBox-Sender,单线程守护,FIFO)。
     *
     * 为什么发送必须异步:NetSceneSendMsg 的构造器内部会同步写库
     * (SQLiteDatabase.insertWithOnConflict),微信启动期/繁忙期连接池紧张时
     * 会在 SQLiteConnectionPool.waitForConnection 上长等。真机 v10 ANR 实证:
     * WeBox-PluginLoader 线程在插件 onLoad 里调 sendText,卡在构造场景的
     * DB 插入上,同时持有插件回调锁,把等同一把锁的消息分发线程一起拖死。
     * 故所有发送类 API 的「构造 NetScene / 查库组装 / 入队」一律提交到这条
     * 线程,调用线程只做廉价的参数校验与定位检查后立即返回。单线程保证
     * 宿主内发送提交的先后顺序(FIFO);真正的发送队列仍是微信自己的
     * NetSceneQueue。WeChatMediaSender 的图片/视频/引用/撤回共用本执行器。
     */
    private val sendExecutor: ExecutorService =
        Executors.newSingleThreadExecutor { r ->
            Thread(r, "WeBox-Sender").apply { isDaemon = true }
        }

    /**
     * 把一段发送准备工作提交到 [sendExecutor] 异步执行。任务体内部应自行
     * 打失败日志(带原因);这里只兜底捕获逃逸的异常,避免静默丢任务。
     */
    fun runAsync(what: String, block: () -> Unit) {
        sendExecutor.execute {
            runCatching { block() }
                .onFailure { Logger.e("WeChatSender: 异步发送任务异常($what)", it) }
        }
    }

    /**
     * 发送文本消息(异步提交)。
     *
     * @return true 表示已提交到宿主发送线程(WeBox-Sender),**不表示已
     * 入队**:「构造 NetSceneSendMsg + 队列 post」在后台线程完成,失败打
     * 带原因的日志。生态文档的 sendText 本就是 void / 带完成回调形态,
     * 「已提交」语义与之兼容;旧的同步返回入队结果会把调用线程堵在 DB
     * 插入上(见 [sendExecutor] 注释),已废弃。talker 为空同步返回 false。
     */
    fun sendText(talker: String, content: String): Boolean {
        if (talker.isEmpty()) return false
        runAsync("sendText") { sendTextBlocking(talker, content) }
        return true
    }

    // [AtWx=wxid] 标记(生态文档 sendText 的 @ 语法,扫尾差集补齐):
    // WA 文档示例 sendText(talker, "[AtWx=wxid_123] 你好") 与
    // "[AtWx=notify@all] 请注意"。宿主在此解析:标记从可见文本里
    // 摘除并换成「@显示名」(notify@all 换「@所有人」),目标 wxid
    // 汇总进 msgsource 的 atuserlist,经 NetSceneSendMsg 六参构造
    // 的 msgsource 位传入 —— 该位可传显式 msgsource 是 WeKit
    // WeMessageApi.createSendMsgScene 的原文注释实证(空串 = 宿主
    // 自生成)。五参构造无 msgsource 位,@ 降级为纯文本提及并打日志。
    private val atMarkerRegex = Regex("\\[AtWx=([^\\]]+)\\]")

    /** 解析 [AtWx] 标记,返回 (可见文本, msgsource;无标记时 msgsource 为空串)。 */
    private fun parseAtMarkers(content: String): Pair<String, String> {
        if (!content.contains("[AtWx=")) return content to ""
        val ats = ArrayList<String>()
        val visible = atMarkerRegex.replace(content) { m ->
            val target = m.groupValues[1].trim()
            if (target.isEmpty()) {
                ""
            } else {
                ats.add(target)
                if (target == "notify@all") "@所有人"
                else "@" + WeChatContacts.getDisplayName(target)
            }
        }
        if (ats.isEmpty()) return visible to ""
        return visible to "<msgsource><atuserlist>${ats.joinToString(",")}</atuserlist></msgsource>"
    }

    /** sendText 的实际工作(构造场景 + 入队),只在 WeBox-Sender 线程执行。 */
    private fun sendTextBlocking(talker: String, content: String): Boolean {
        return runCatching {
            val ctor = Targets.sendMsgCtor ?: run {
                Logger.w("WeChatSender: NetSceneSendMsg 构造器未定位,sendText 不可用")
                return false
            }
            val (visibleText, msgSource) = parseAtMarkers(content)
            val scene = if (ctor.parameterCount == 6) {
                ctor.newInstance(talker, visibleText, 1, 0, null, msgSource)
            } else {
                if (msgSource.isNotEmpty()) {
                    Logger.w("WeChatSender: 五参构造无 msgsource 位,@ 降级为纯文本提及")
                }
                ctor.newInstance(talker, visibleText, 1, 0, null)
            }
            val queue = resolveQueueInstance() ?: run {
                Logger.w("WeChatSender: NetSceneQueue 实例获取失败")
                return false
            }
            val post = Targets.queuePostMethod ?: run {
                Logger.w("WeChatSender: NetSceneQueue post 方法未定位")
                return false
            }
            post.invoke(queue, scene) as? Boolean ?: false
        }.getOrElse {
            Logger.e("WeChatSender: sendText 失败", it)
            false
        }
    }

    /**
     * 把任意 NetScene 入队发送(sendText 与 WeChatMediaSender 的撤回共用)。
     * @return 队列 post 方法的返回值(是否接受入队)。
     */
    fun enqueueScene(scene: Any): Boolean {
        return runCatching {
            val queue = resolveQueueInstance() ?: run {
                Logger.w("WeChatSender: NetSceneQueue 实例获取失败,入队中止")
                return false
            }
            val post = Targets.queuePostMethod ?: run {
                Logger.w("WeChatSender: NetSceneQueue post 方法未定位,入队中止")
                return false
            }
            post.invoke(queue, scene) as? Boolean ?: false
        }.getOrElse {
            Logger.e("WeChatSender: enqueueScene 失败", it)
            false
        }
    }

    /** NetSceneQueue 单例:找队列类上「静态、无参、返回队列类自身」的方法。 */
    private fun resolveQueueInstance(): Any? {
        val queueCls = Targets.netSceneQueueClass ?: return null
        return runCatching {
            val getter = Reflect.allMethods(queueCls).firstOrNull { m ->
                Modifier.isStatic(m.modifiers) && m.parameterCount == 0 && m.returnType == queueCls
            } ?: return null
            getter.invoke(null)
        }.getOrNull()
    }

    /**
     * 往会话里插入一条系统消息(type=10000)。
     *
     * 主路径走微信存储层(同 WeKit createSimpleMsgInfoAndInsert):存储层会分配
     * msgId、更新会话并通知 UI 刷新,消息才能在聊天里正常显示。createTime 为
     * 毫秒(message 表 createTime 与 System.currentTimeMillis() 同单位,切勿
     * 换算成秒,否则消息被排到记录最顶端而不可见)。
     *
     * 存储层任一步失败才兜底直写 message 表(DbCapture.insertMessageRow,
     * createTime 同样用毫秒);直写不触发会话更新/UI 通知,仅作最后手段。
     * 两条路径的成败都打日志。
     *
     * 与 sendText 同理异步化:存储层入库就是一次同步 DB 写,调用方常是
     * onHandleMsg 分发线程(如防撤回在回调里插提示),在调用线程上等连接池
     * 会把微信自己的入库/分发线程一起堵住。故本方法只校验 talker 后提交
     * 到 WeBox-Sender 线程执行,返回 true 仅表示已提交,实际成败看日志。
     *
     * @param createTimeMs 毫秒级时间戳
     * @return 是否已提交(true=已提交到发送线程;talker 为空返回 false)
     */
    fun insertSystemMsg(talker: String, content: String, createTimeMs: Long): Boolean {
        if (talker.isEmpty()) return false
        runAsync("insertSystemMsg") { insertSystemMsgBlocking(talker, content, createTimeMs) }
        return true
    }

    /** insertSystemMsg 的实际工作(存储层入库/直写兜底),只在发送线程执行。 */
    private fun insertSystemMsgBlocking(talker: String, content: String, createTimeMs: Long): Boolean {
        // 字段组合与 WeKit 一致:msgid=0 让存储层分配;msgSvrId=时间+随机,
        // 避免与服务端消息撞号;不写 isSend,用 MsgInfo 的默认值(WeKit 亦未写)。
        val values = ContentValues().apply {
            put("msgid", 0)
            put("msgSvrId", createTimeMs + Random.nextInt())
            put("type", MsgInfoModel.TYPE_SYSTEM)
            put("status", 3)
            put("createTime", createTimeMs)
            put("talker", talker)
            put("content", content)
        }
        if (insertViaStorage(values)) return true
        // 兜底直写:列名换回 message 表 schema 的 msgId 拼写,并补 isSend=0
        val rowValues = ContentValues(values).apply {
            remove("msgid")
            put("msgId", 0)
            put("isSend", 0)
        }
        val ok = DbCapture.insertMessageRow(rowValues)
        if (ok) {
            Logger.i("WeChatSender: insertSystemMsg 已直写 message 表 talker=$talker")
        } else {
            Logger.w("WeChatSender: insertSystemMsg 全部路径失败 talker=$talker")
        }
        return ok
    }

    /**
     * 经 MsgInfoStorage 入库方法插入 [values] 构造的 MsgInfo。
     *
     * 方法优先级:主(Targets.msgInsertMethod)→ 备(Targets.msgStorageInsertMethod)。
     * 主方法在 8.0.80 是 (MsgInfo, boolean, boolean)、8.0.79 是 (MsgInfo, boolean):
     * 它是微信自身接收消息的入库分发点(HookEntry 以它为 onHandleMsg 分发点,
     * 每条正常收到的消息都经它入库并显示),尾部 boolean 按同类入库方法的通行
     * 语义推断为 isAppend/notify 类开关(追加进会话并更新会话、通知 UI 刷新),
     * 故一律传 true,让本地插入与正常收到的消息走相同的完整入库待遇。
     * 备方法是单参的 processAddMsg 入库(WeKit 的 createSimpleMsgInfoAndInsert
     * 调的正是它,实证可用),主方法失败/未定位时降级用它。
     *
     * 入库方法返回新消息的 msgId(<=0 视为失败);本方法自己插入的消息随后会
     * 被 HookEntry 的入库 hook 当作普通消息分发给插件(type=10000 系统消息,
     * 与撤回 XML 解析无关,不会被防撤回等插件二次处理)。
     */
    private fun insertViaStorage(values: ContentValues): Boolean {
        val talker = values.getAsString("talker") ?: ""
        val storage = resolveMsgInfoStorage() ?: run {
            Logger.w("WeChatSender: MsgInfoStorage 实例获取失败,跳过存储层入库")
            return false
        }
        val msgInfo = MsgInfoModel.createMsgInfoInstance(values) ?: run {
            Logger.w("WeChatSender: MsgInfo 实例构造失败,跳过存储层入库")
            return false
        }
        val candidates = listOfNotNull(Targets.msgInsertMethod, Targets.msgStorageInsertMethod)
        if (candidates.isEmpty()) {
            Logger.w("WeChatSender: 入库方法未定位,跳过存储层入库")
            return false
        }
        for (method in candidates) {
            val ok = runCatching {
                val tail = method.parameterTypes.drop(1)
                if (tail.any {
                        it != Boolean::class.javaPrimitiveType && it != Boolean::class.java
                    }
                ) {
                    Logger.w("WeChatSender: 入库方法尾参非 boolean,不猜参数,跳过: $method")
                    return@runCatching false
                }
                val args = arrayOfNulls<Any>(method.parameterCount)
                args[0] = msgInfo
                for (i in 1 until method.parameterCount) args[i] = true
                val result = method.invoke(storage, *args)
                val msgId = (result as? Number)?.toLong()
                if (msgId != null && msgId <= 0) {
                    Logger.w("WeChatSender: 入库方法返回 msgId=$msgId,视为失败: $method")
                    false
                } else {
                    Logger.i(
                        "WeChatSender: insertSystemMsg 存储层入库成功 " +
                            "talker=$talker msgId=$msgId via $method"
                    )
                    true
                }
            }.getOrElse {
                Logger.e("WeChatSender: 入库方法调用失败: $method", it)
                false
            }
            if (ok) return true
        }
        return false
    }

    @Volatile
    private var cachedMsgInfoStorage: Any? = null

    /**
     * 路 A(主):由 HookEntry 在 MsgInfoStorage 入库方法的分发 hook 里回填截获到
     * 的存储实例(param.thisObject)。主进程里任何一条真实消息入库都会先填充
     * 缓存,防撤回回调发生时通常已有缓存。幂等:已有缓存不覆盖;我们自己调入库
     * 插入触发同一 hook 时,回填的也是同一个实例,无副作用。
     */
    fun noteMsgInfoStorage(storage: Any?) {
        if (storage == null || cachedMsgInfoStorage != null) return
        cachedMsgInfoStorage = storage
        Logger.i("WeChatSender: 路 A 已截获 MsgInfoStorage 实例(${storage.javaClass.name})")
    }

    /**
     * MsgInfoStorage 实例获取,按优先级:
     * 路 A:分发 hook 截获的缓存(见 [noteMsgInfoStorage]);
     * 路 B:WeKit 服务链(见 [resolveMsgInfoStorageViaService]),成功后回填缓存。
     * 两路都失败返回 null,insertSystemMsg 走直写兜底。
     * (旧的 MMKernel 静态 getter → CoreStorage 结构反射链真机 v7 实证不通,已移除。)
     */
    private fun resolveMsgInfoStorage(): Any? {
        cachedMsgInfoStorage?.let {
            Logger.i("WeChatSender: MsgInfoStorage 路 A 命中(hook 截获缓存)")
            return it
        }
        val viaService = resolveMsgInfoStorageViaService()
        if (viaService != null) cachedMsgInfoStorage = viaService
        return viaService
    }

    /**
     * 本次入库应使用的 MsgInfoStorage 类:主/备入库方法的声明类(两者应是同一个
     * 类,不一致时打日志并以主为准),两者都缺失时退 Targets.msgInfoStorageClass。
     */
    private fun storageClassForInsert(): Class<*>? {
        val fromPrimary = Targets.msgInsertMethod?.declaringClass
        val fromBackup = Targets.msgStorageInsertMethod?.declaringClass
        if (fromPrimary != null && fromBackup != null && fromPrimary != fromBackup) {
            Logger.w(
                "WeChatSender: 主/备入库方法声明类不一致 主=$fromPrimary 备=$fromBackup,以主为准"
            )
        }
        return fromPrimary ?: fromBackup ?: Targets.msgInfoStorageClass
    }

    /**
     * 路 B:WeKit WeServiceApi 同款服务链 —— 服务管理静态 getService(Class) 以
     * StorageFeatureService 类为键拿到存储特性服务实例,再在它上面找「无参且
     * 返回类型 == MsgInfoStorage 类」的方法调用(同 WeKit 的 msgInfoStorage
     * getter)。任一步失败都单独打日志并返回 null。
     */
    private fun resolveMsgInfoStorageViaService(): Any? {
        val getService = Targets.serviceManagerGetServiceMethod ?: run {
            Logger.w("WeChatSender: 路 B 失败:getService 方法未定位")
            return null
        }
        val serviceCls = Targets.storageFeatureServiceClass ?: run {
            Logger.w("WeChatSender: 路 B 失败:StorageFeatureService 类未定位")
            return null
        }
        val storageCls = storageClassForInsert() ?: run {
            Logger.w("WeChatSender: 路 B 失败:MsgInfoStorage 类未定位")
            return null
        }
        val service = runCatching { getService.invoke(null, serviceCls) }.getOrElse {
            Logger.w("WeChatSender: 路 B 失败:getService 调用异常: $it")
            return null
        } ?: run {
            Logger.w("WeChatSender: 路 B 失败:getService(${serviceCls.name}) 返回 null")
            return null
        }
        // 精确匹配(返回类型恰为 MsgInfoStorage 类)优先,退回类型可赋给它的无参方法
        val storage = runCatching {
            val exact = Reflect.allMethods(service.javaClass).firstOrNull { m ->
                !Modifier.isStatic(m.modifiers) && m.parameterCount == 0 && m.returnType == storageCls
            }
            (exact?.let { runCatching { it.invoke(service) }.getOrNull() })
                ?: Reflect.callFirstMethodReturning(service, storageCls)
        }.getOrElse {
            Logger.w("WeChatSender: 路 B 失败:在服务实例上取 MsgInfoStorage 异常: $it")
            null
        } ?: run {
            Logger.w(
                "WeChatSender: 路 B 失败:服务 ${service.javaClass.name} 上没有返回 MsgInfoStorage 的无参方法"
            )
            return null
        }
        if (!storageCls.isInstance(storage)) {
            Logger.w(
                "WeChatSender: 路 B 失败:取到的实例类型不符 ${storage.javaClass.name} 不是 ${storageCls.name}"
            )
            return null
        }
        Logger.i("WeChatSender: MsgInfoStorage 路 B 成功(WeKit 服务链,服务=${service.javaClass.name})")
        return storage
    }
}
