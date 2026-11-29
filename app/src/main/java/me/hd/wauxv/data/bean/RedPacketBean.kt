package me.hd.wauxv.data.bean

import org.json.JSONObject

/**
 * 红包消息结构(第八批新增回调 onRecvRedPacket 的参数,宿主自创,
 * 与 PayMsgBean 并列的支付面 bean)。
 *
 * 字段来源:红包消息(type 436207665 / 469762097,同 WeKit
 * MessageType.RED_PACKET / SPECIAL_RED_PACKET)的 content XML,
 * 解析口径同 WeKit AutoOpenRedPackets.handleRedPacket:
 * - nativeUrl:XML 的 <nativeurl>(领取链路的 wxpay:// 地址);
 * - sendId / msgType / channelId:nativeUrl 的查询参数
 *   sendid / msgtype / channelid;
 * - sceneId:XML 的 <sceneid>(1005 = 企业微信/OpenIM 群 union 链路);
 * - wish:appmsg 的 <title>(即发送者写的祝福语);
 * - senderTitle / headImgUrl:XML 的 <sendertitle> / <headimgurl>。
 * 金额不在消息 XML 里(只有领取后才知道),本 bean 不提供金额字段。
 */
@Suppress("unused")
class RedPacketBean(
    val msgId: Long,
    val talker: String,
    val sender: String,
    val isSend: Boolean,
    val createTime: Long,
    val sendId: String,
    val nativeUrl: String,
    val msgType: Int,
    val channelId: Int,
    val sceneId: Int,
    val wish: String,
    val senderTitle: String,
    val headImgUrl: String
) {
    /** 支付面类型标记(与 PayMsgBean.payType 对齐:此处恒为 redpacket)。 */
    val payType: String = "redpacket"

    override fun toString(): String {
        return JSONObject().apply {
            put("msgId", msgId)
            put("talker", talker)
            put("sender", sender)
            put("sendId", sendId)
            put("msgType", msgType)
            put("channelId", channelId)
            put("sceneId", sceneId)
            put("wish", wish)
            put("payType", payType)
        }.toString()
    }
}
