package simple.hook.wahost.core

import android.content.ContentValues
import java.lang.reflect.Modifier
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

    /** 发送文本消息。@return 是否成功入队。 */
    fun sendText(talker: String, content: String): Boolean {
        if (talker.isEmpty()) return false
        return runCatching {
            val ctor = Targets.sendMsgCtor ?: run {
                Logger.w("WeChatSender: NetSceneSendMsg 构造器未定位,sendText 不可用")
                return false
            }
            val scene = if (ctor.parameterCount == 6) {
                ctor.newInstance(talker, content, 1, 0, null, "")
            } else {
                ctor.newInstance(talker, content, 1, 0, null)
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
     * @param createTimeMs 毫秒级时间戳
     * @return 插入是否成功
     */
    fun insertSystemMsg(talker: String, content: String, createTimeMs: Long): Boolean {
        if (talker.isEmpty()) return false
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
     * MsgInfoStorage 实例:MMKernel 静态 getter → CoreStorage → 按返回类型找
     * 无参方法(同 SelfInfo 取 ConfigStorage 的结构反射惯例,不依赖混淆方法名),
     * 方法找不到再按字段类型兜底。成功后缓存。
     */
    private fun resolveMsgInfoStorage(): Any? {
        cachedMsgInfoStorage?.let { return it }
        val storage = runCatching {
            val kernelCls = Targets.mmKernelClass ?: return null
            val coreCls = Targets.coreStorageClass ?: return null
            val storageCls = Targets.msgInfoStorageClass ?: return null
            val getCore = Reflect.allMethods(kernelCls).firstOrNull { m ->
                Modifier.isStatic(m.modifiers) && m.parameterCount == 0 && m.returnType == coreCls
            } ?: return null
            val core = getCore.invoke(null) ?: return null
            val exact = Reflect.allMethods(core.javaClass).firstOrNull { m ->
                m.parameterCount == 0 && m.returnType == storageCls
            }
            (exact?.let { runCatching { it.invoke(core) }.getOrNull() })
                ?: Reflect.callFirstMethodReturning(core, storageCls)
                ?: Reflect.findFieldByType(core, storageCls)
        }.getOrElse {
            Logger.w("WeChatSender: 解析 MsgInfoStorage 失败: $it")
            null
        }
        if (storage != null) cachedMsgInfoStorage = storage
        return storage
    }
}
