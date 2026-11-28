package me.hd.wauxv.data.bean

import simple.hook.wahost.core.Reflect

/**
 * 会话结构(WA onCreateConversationItemMenu 回调的 conversationBean,
 * 类名/包名/字段与 WA 一致,插件可按 WA 文档的 ConversationBean 使用)。
 *
 * 字段来源:微信会话列表长按监听器持有的会话存储实体
 * (com.tencent.mm.storage.* 下的 Conversation 类),按 field_* 字段名
 * 反射抓取 —— 与 WeKit 的同名类(me.hd.wauxv.data.bean.ConversationBean)
 * 完全同款的抓法,仅把 reflekt 换成宿主的 Reflect(同样沿父类链查找,
 * 存储实体的字段多声明在基类上)。抓不到的字段回退默认值
 * (字符串 ""、数值 0),不抛异常;原始对象保留在 [origin],插件可
 * 自行反射深挖。
 *
 * 与 WA 文档的出入:文档标注 getContent / getDigest「可能为 null」,
 * 这里与 WeKit 一致统一回退空串(WeKit 兼容层同款行为)。
 */
class ConversationBean(@JvmField val origin: Any) {

    // @JvmField 压掉属性自带的 getter,避免与下面手写的 WA 风格
    // getXxx() 撞 JVM 签名(WeKit 同名类同款处理)
    @JvmField
    val username: String = strField("field_username")
    @JvmField
    val unReadCount: Int = intField("field_unReadCount")
    @JvmField
    val msgCount: Int = intField("field_msgCount")
    @JvmField
    val isSendInt: Int = intField("field_isSend")
    @JvmField
    val conversationTime: Long = longField("field_conversationTime")
    @JvmField
    val content: String = strField("field_content")
    @JvmField
    val msgType: String = strField("field_msgType")
    @JvmField
    val flag: Long = longField("field_flag")
    @JvmField
    val digest: String = strField("field_digest")
    @JvmField
    val digestUser: String = strField("field_digestUser")
    @JvmField
    val parentRef: String = strField("field_parentRef")

    private fun strField(name: String): String =
        runCatching { Reflect.getField(origin, name) as? String ?: "" }.getOrDefault("")

    private fun intField(name: String): Int =
        runCatching { (Reflect.getField(origin, name) as? Number)?.toInt() ?: 0 }.getOrDefault(0)

    private fun longField(name: String): Long =
        runCatching { (Reflect.getField(origin, name) as? Number)?.toLong() ?: 0L }.getOrDefault(0L)

    fun getUsername(): String = username
    fun getUnReadCount(): Int = unReadCount
    fun getMsgCount(): Int = msgCount
    fun isSendInt(): Int = isSendInt
    fun isSend(): Boolean = isSendInt == 1
    fun getConversationTime(): Long = conversationTime
    fun getContent(): String = content
    fun getMsgType(): String = msgType
    fun getFlag(): Long = flag
    fun getDigest(): String = digest
    fun getDigestUser(): String = digestUser
    fun getParentRef(): String = parentRef
    fun getOrigin(): Any = origin

    override fun toString(): String =
        "ConversationBean(username=$username, unReadCount=$unReadCount, content=$content)"
}
