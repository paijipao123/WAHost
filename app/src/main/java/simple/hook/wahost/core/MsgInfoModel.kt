package simple.hook.wahost.core

import android.content.ContentValues
import java.nio.ByteBuffer

/**
 * 微信 MsgInfo 的统一只读模型(字段语义参考 Ujhhgtg/WeKit 的 models/MessageInfo,独立实现)。
 *
 * 两种来源:
 * - 微信 MsgInfo 实例:读 field_type / field_msgId / field_msgSvrId / field_isSend /
 *   field_createTime / field_talker / field_content / field_imgPath / field_lvbuffer 等字段
 *   (字段声明在存储基类上,Reflect 沿父类链查找);
 * - 数据库 ContentValues(入库监听兜底路径):键名去掉 field_ 前缀。
 */
class MsgInfoModel private constructor(
    val type: Int,
    val msgId: Long,
    val msgSvrId: Long,
    val isSend: Int,
    /** 毫秒级时间戳(message 表 createTime 与 System.currentTimeMillis() 同单位) */
    val createTime: Long,
    val talker: String,
    val content: String,
    val imgPath: String?,
    val lvBuffer: ByteArray?
) {
    val isSelfSender: Boolean get() = isSend != 0

    val isGroupChat: Boolean
        get() = talker.endsWith("@chatroom") || talker.endsWith("@im.chatroom")

    /** 去掉群聊内容前的 "wxid:\n" 前缀后的正文。 */
    val actualContent: String
        get() {
            if (!isGroupChat) return content
            val idx = content.indexOf(":\n")
            return if (idx >= 0) content.substring(idx + 2) else content
        }

    /** 发送者 wxid:自己发=登录 wxid;私聊=talker;群聊=内容前缀。 */
    val sender: String
        get() {
            if (type == TYPE_SYSTEM) return "system"
            if (isSelfSender) return SelfInfo.wxId
            if (!isGroupChat) return talker
            val idx = content.indexOf(':')
            return if (idx > 0) content.substring(0, idx) else talker
        }

    /** lvbuffer 中编码的 msgSource(解析方式同 WeKit MessageInfo.msgSource,简化移植)。 */
    val msgSource: String by lazy {
        val buffer = lvBuffer ?: return@lazy ""
        if (buffer.size < 2) return@lazy ""
        if (buffer[0] != '{'.code.toByte() || buffer[buffer.size - 1] != '}'.code.toByte()) return@lazy ""
        runCatching {
            val bb = ByteBuffer.wrap(buffer)
            bb.position(1)
            if (bb.remaining() >= 2) {
                val n1 = bb.short.toInt()
                if (n1 > 3072) return@lazy ""
                if (n1 != 0 && bb.remaining() >= n1) bb.position(bb.position() + n1)
            }
            if (bb.remaining() >= 4) bb.position(bb.position() + 4)
            if (bb.remaining() < 2) return@lazy ""
            val n2 = bb.short.toInt()
            if (n2 > 3072 || n2 == 0 || bb.remaining() < n2) return@lazy ""
            val bytes = ByteArray(n2)
            bb.get(bytes)
            String(bytes, Charsets.UTF_8)
        }.getOrElse { "" }
    }

    /** @ 到的 wxid 列表(从 msgSource 的 atuserlist 提取)。 */
    val atUserList: List<String> by lazy {
        val src = msgSource
        if (src.isEmpty()) return@lazy emptyList()
        val m = Regex("<atuserlist>(.*?)</atuserlist>").find(src) ?: return@lazy emptyList()
        m.groupValues[1].split(",").map { it.trim() }.filter { it.isNotEmpty() }
    }

    companion object {
        const val TYPE_SYSTEM = 10000

        fun fromInstance(instance: Any): MsgInfoModel {
            fun longField(name: String): Long =
                (Reflect.getField(instance, name) as? Number)?.toLong() ?: 0L
            fun intField(name: String): Int =
                (Reflect.getField(instance, name) as? Number)?.toInt() ?: 0
            return MsgInfoModel(
                type = intField("field_type"),
                msgId = longField("field_msgId"),
                msgSvrId = longField("field_msgSvrId"),
                isSend = intField("field_isSend"),
                createTime = longField("field_createTime"),
                talker = Reflect.getField(instance, "field_talker") as? String ?: "",
                content = Reflect.getField(instance, "field_content") as? String ?: "",
                imgPath = Reflect.getField(instance, "field_imgPath") as? String,
                lvBuffer = Reflect.getField(instance, "field_lvbuffer") as? ByteArray
            )
        }

        /**
         * 由 ContentValues 构造一个微信 MsgInfo 实例(WeKit
         * WeMessageApi.convertMsgInfoInstanceFromContentValues 的对应物):
         * 无参构造 MsgInfo 类,再调其存储基类上的 convertFrom(ContentValues, boolean)
         * 把字段灌进去(布尔参传 true,同 WeKit)。失败返回 null。
         */
        fun createMsgInfoInstance(values: ContentValues): Any? {
            val cls = Targets.msgInfoClass ?: return null
            return runCatching {
                val ctor = cls.getDeclaredConstructor().apply { isAccessible = true }
                val instance = ctor.newInstance()
                val candidates = Reflect.allMethods(cls).filter {
                    it.name == "convertFrom" && it.parameterCount >= 1 &&
                        it.parameterTypes[0] == ContentValues::class.java
                }
                val twoArg = candidates.firstOrNull {
                    it.parameterCount == 2 &&
                        (it.parameterTypes[1] == Boolean::class.javaPrimitiveType ||
                            it.parameterTypes[1] == Boolean::class.java)
                }
                when {
                    twoArg != null -> twoArg.invoke(instance, values, true)
                    else -> {
                        val oneArg = candidates.firstOrNull { it.parameterCount == 1 }
                            ?: return null
                        oneArg.invoke(instance, values)
                    }
                }
                instance
            }.getOrElse {
                Logger.w("MsgInfoModel: createMsgInfoInstance 失败: $it")
                null
            }
        }

        fun fromContentValues(values: ContentValues): MsgInfoModel {
            return MsgInfoModel(
                type = values.getAsInteger("type") ?: 0,
                msgId = values.getAsLong("msgId") ?: 0L,
                msgSvrId = values.getAsLong("msgSvrId") ?: 0L,
                isSend = values.getAsInteger("isSend") ?: 0,
                createTime = values.getAsLong("createTime") ?: 0L,
                talker = values.getAsString("talker") ?: "",
                content = values.getAsString("content") ?: "",
                imgPath = values.getAsString("imgPath"),
                lvBuffer = values.getAsByteArray("lvbuffer")
            )
        }
    }
}
