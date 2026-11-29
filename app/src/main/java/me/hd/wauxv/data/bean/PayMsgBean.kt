package me.hd.wauxv.data.bean

import org.json.JSONObject

/**
 * 收款消息结构(生态onRecvPayMsg 回调的 payMsgBean,类名/包名与 生态一致,
 * 插件可按 生态文档的 PayMsgBean 使用)。
 *
 * 字段来源:微信收款分发方法(Targets.payMsgMethod)的首参对象,字段名
 * 已混淆,只能按「类型 + 声明顺序」反射抓取 —— 与 WeKit 的同名类
 * (JavaScriptingHook 配套)完全同款的抓法:
 * - fee:第一个 double 字段;
 * - username / displayName:String 字段的第 1 / 第 3 个;
 * - timestamp / status:int 字段的第 1 / 第 3 个;
 * - statusDesc:按 status 映射(0 支付中 / 1 支付成功 / 2 取消支付)。
 * 该抓法属结构推断,微信改版后字段顺序变化可能错位,数值仅供插件
 * 参考;原始对象保留在 [origin],插件可自行反射深挖。
 */
class PayMsgBean(val origin: Any) {

    val username: String
    val displayName: String
    val fee: Double
    val timestamp: Int
    val status: Int
    val statusDesc: String

    /**
     * 支付面类型标记(第八批补):本 bean 来自收款到账分发,恒为
     * "transfer"(转账/收款);红包消息走独立的 RedPacketBean
     * (payType = "redpacket"),插件可用本字段区分支付消息类型。
     */
    val payType: String = "transfer"

    init {
        val fields = origin.javaClass.declaredFields
        fields.forEach { it.isAccessible = true }

        val doubleField = fields.firstOrNull {
            it.type == Double::class.java || it.type == Double::class.javaPrimitiveType
        }
        fee = (doubleField?.get(origin) as? Double) ?: 0.0

        val stringFields = fields.filter { it.type == String::class.java }
        username = if (stringFields.isNotEmpty()) {
            stringFields[0].get(origin) as? String ?: ""
        } else ""
        displayName = if (stringFields.size > 2) {
            stringFields[2].get(origin) as? String ?: ""
        } else ""

        val intFields = fields.filter {
            it.type == Int::class.java || it.type == Int::class.javaPrimitiveType
        }
        timestamp = if (intFields.isNotEmpty()) {
            intFields[0].get(origin) as? Int ?: 0
        } else 0
        status = if (intFields.size > 2) {
            intFields[2].get(origin) as? Int ?: 0
        } else 0

        statusDesc = when (status) {
            0 -> "支付中..."
            1 -> "支付成功"
            2 -> "取消支付"
            else -> "未知状态"
        }
    }

    override fun toString(): String {
        return JSONObject().apply {
            put("timestamp", timestamp)
            put("username", username)
            put("displayName", displayName)
            put("fee", fee)
            put("status", status)
            put("statusDesc", statusDesc)
            put("payType", payType)
        }.toString()
    }
}
