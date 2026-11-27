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
 * insertSystemMsg 的 ContentValues 字段组合参考 WeKit 的
 * createSimpleMsgInfoAndInsert(msgid=0 / msgSvrId=时间+随机 / type / status=3 /
 * createTime / talker / content),区别是这里直接写 WCDB 的 message 表
 * (见 DbCapture.insertMessageRow),不依赖 MsgInfoStorage 实例链。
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
     * @param createTimeSec 秒级时间戳
     * @return 插入是否成功
     */
    fun insertSystemMsg(talker: String, content: String, createTimeSec: Long): Boolean {
        val values = ContentValues().apply {
            put("msgId", 0)
            // 负的随机 svrId 避免与服务端消息冲突
            put("msgSvrId", -(createTimeSec + Random.nextInt(1, 100000)))
            put("type", MsgInfoModel.TYPE_SYSTEM)
            put("status", 3)
            put("isSend", 0)
            put("createTime", createTimeSec)
            put("talker", talker)
            put("content", content)
        }
        return DbCapture.insertMessageRow(values)
    }
}
