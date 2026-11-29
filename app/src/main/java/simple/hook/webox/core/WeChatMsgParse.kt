package simple.hook.webox.core

import me.hd.wauxv.data.bean.MsgInfoBean

/**
 * 支付类消息只读解析(第十四批):转账(appmsg 的 wcpayinfo 段)与
 * 红包消息的字段直读。**只解析已收到的消息内容,不发起任何领取
 * 动作**(红线:不碰红包领取)。
 *
 * 字段口径:
 * - 转账全出自 WeKit TransferMessage 的生产解析路径
 *   (msg.appmsg.wcpayinfo.*):transcationid(微信原拼写)、transferid、
 *   begintransfertime、payer_username、receiver_username、invalidtime、
 *   feedesc、total_fee(分)、fee_type、pay_memo;paysubtype 口径同
 *   WeKit AutoAcceptTransfers 的正则。
 * - 红包走既有 [WeChatRedPacket.beanFrom](口径同 WeKit
 *   AutoOpenRedPackets 的字段来源说明,见 RedPacketBean 类头)。
 *
 * 查不到消息 / 不是该类消息时:字符串返空串、数值返 0、Map 返 null。
 */
object WeChatMsgParse {

    private fun bean(msgId: Long): MsgInfoBean? {
        if (msgId <= 0) return null
        return runCatching { WeChatContacts.getMessageById(msgId) }.getOrNull()
    }

    private fun beanBySvr(svrId: Long): MsgInfoBean? {
        if (svrId <= 0) return null
        return runCatching { WeChatContacts.getMessageBySvrId(svrId) }.getOrNull()
    }

    // ===== 转账(wcpayinfo 段) =====

    private fun payTag(b: MsgInfoBean?, tag: String): String {
        if (b == null) return ""
        val sec = MsgInfoBean.XmlLite.section(b.getOriginContent(), "wcpayinfo")
        return MsgInfoBean.XmlLite.tag(sec, tag)
    }

    fun msgTransferTransactionId(msgId: Long): String = payTag(bean(msgId), "transcationid")
    fun msgTransferTransactionIdBySvr(svrId: Long): String =
        payTag(beanBySvr(svrId), "transcationid")
    fun msgTransferId(msgId: Long): String = payTag(bean(msgId), "transferid")
    fun msgTransferIdBySvr(svrId: Long): String = payTag(beanBySvr(svrId), "transferid")
    fun msgTransferBeginTime(msgId: Long): Long =
        payTag(bean(msgId), "begintransfertime").toLongOrNull() ?: 0L
    fun msgTransferBeginTimeBySvr(svrId: Long): Long =
        payTag(beanBySvr(svrId), "begintransfertime").toLongOrNull() ?: 0L
    fun msgTransferPayer(msgId: Long): String = payTag(bean(msgId), "payer_username")
    fun msgTransferPayerBySvr(svrId: Long): String = payTag(beanBySvr(svrId), "payer_username")
    fun msgTransferReceiver(msgId: Long): String = payTag(bean(msgId), "receiver_username")
    fun msgTransferReceiverBySvr(svrId: Long): String =
        payTag(beanBySvr(svrId), "receiver_username")
    fun msgTransferInvalidTime(msgId: Long): Int =
        payTag(bean(msgId), "invalidtime").toIntOrNull() ?: 0
    fun msgTransferInvalidTimeBySvr(svrId: Long): Int =
        payTag(beanBySvr(svrId), "invalidtime").toIntOrNull() ?: 0
    fun msgTransferFeeDesc(msgId: Long): String = payTag(bean(msgId), "feedesc")
    fun msgTransferFeeDescBySvr(svrId: Long): String = payTag(beanBySvr(svrId), "feedesc")

    /** 转账金额(分)。 */
    fun msgTransferTotalFee(msgId: Long): Long =
        payTag(bean(msgId), "total_fee").toLongOrNull() ?: 0L
    fun msgTransferTotalFeeBySvr(svrId: Long): Long =
        payTag(beanBySvr(svrId), "total_fee").toLongOrNull() ?: 0L
    fun msgTransferFeeType(msgId: Long): String = payTag(bean(msgId), "fee_type")
    fun msgTransferFeeTypeBySvr(svrId: Long): String = payTag(beanBySvr(svrId), "fee_type")
    fun msgTransferMemo(msgId: Long): String = payTag(bean(msgId), "pay_memo")
    fun msgTransferMemoBySvr(svrId: Long): String = payTag(beanBySvr(svrId), "pay_memo")

    fun msgTransferPaySubtype(msgId: Long): Int = paySubtype(bean(msgId))
    fun msgTransferPaySubtypeBySvr(svrId: Long): Int = paySubtype(beanBySvr(svrId))

    private fun paySubtype(b: MsgInfoBean?): Int {
        if (b == null) return 0
        val m = Regex("""<paysubtype.*?(\d+)</paysubtype>""").find(b.getOriginContent())
            ?: return 0
        return m.groupValues[1].toIntOrNull() ?: 0
    }

    fun msgTransferMap(msgId: Long): Map<String, Any?>? = transferMap(bean(msgId))
    fun msgTransferMapBySvr(svrId: Long): Map<String, Any?>? = transferMap(beanBySvr(svrId))

    private fun transferMap(b: MsgInfoBean?): Map<String, Any?>? {
        if (b == null) return null
        val sec = MsgInfoBean.XmlLite.section(b.getOriginContent(), "wcpayinfo")
        if (sec.isEmpty()) return null
        fun tag(t: String) = MsgInfoBean.XmlLite.tag(sec, t)
        val m = LinkedHashMap<String, Any?>()
        m["transactionId"] = tag("transcationid")
        m["transferId"] = tag("transferid")
        m["beginTime"] = tag("begintransfertime").toLongOrNull() ?: 0L
        m["payer"] = tag("payer_username")
        m["receiver"] = tag("receiver_username")
        m["invalidTime"] = tag("invalidtime").toIntOrNull() ?: 0
        m["feeDesc"] = tag("feedesc")
        m["totalFee"] = tag("total_fee").toLongOrNull() ?: 0L
        m["feeType"] = tag("fee_type")
        m["memo"] = tag("pay_memo")
        m["paySubtype"] = paySubtype(b)
        return m
    }

    // ===== 红包(只读解析,走 WeChatRedPacket.beanFrom) =====

    private fun rpBean(msgId: Long) =
        bean(msgId)?.let { runCatching { WeChatRedPacket.beanFrom(it.model) }.getOrNull() }

    private fun rpBeanBySvr(svrId: Long) =
        beanBySvr(svrId)?.let { runCatching { WeChatRedPacket.beanFrom(it.model) }.getOrNull() }

    fun msgRedPacketSendId(msgId: Long): String = rpBean(msgId)?.sendId ?: ""
    fun msgRedPacketSendIdBySvr(svrId: Long): String = rpBeanBySvr(svrId)?.sendId ?: ""
    fun msgRedPacketNativeUrl(msgId: Long): String = rpBean(msgId)?.nativeUrl ?: ""
    fun msgRedPacketNativeUrlBySvr(svrId: Long): String = rpBeanBySvr(svrId)?.nativeUrl ?: ""
    fun msgRedPacketType(msgId: Long): Int = rpBean(msgId)?.msgType ?: 0
    fun msgRedPacketTypeBySvr(svrId: Long): Int = rpBeanBySvr(svrId)?.msgType ?: 0
    fun msgRedPacketChannelId(msgId: Long): Int = rpBean(msgId)?.channelId ?: 0
    fun msgRedPacketChannelIdBySvr(svrId: Long): Int = rpBeanBySvr(svrId)?.channelId ?: 0
    fun msgRedPacketSceneId(msgId: Long): Int = rpBean(msgId)?.sceneId ?: 0
    fun msgRedPacketSceneIdBySvr(svrId: Long): Int = rpBeanBySvr(svrId)?.sceneId ?: 0
    fun msgRedPacketWish(msgId: Long): String = rpBean(msgId)?.wish ?: ""
    fun msgRedPacketWishBySvr(svrId: Long): String = rpBeanBySvr(svrId)?.wish ?: ""
    fun msgRedPacketSenderTitle(msgId: Long): String = rpBean(msgId)?.senderTitle ?: ""
    fun msgRedPacketSenderTitleBySvr(svrId: Long): String =
        rpBeanBySvr(svrId)?.senderTitle ?: ""
    fun msgRedPacketHeadImgUrl(msgId: Long): String = rpBean(msgId)?.headImgUrl ?: ""
    fun msgRedPacketHeadImgUrlBySvr(svrId: Long): String =
        rpBeanBySvr(svrId)?.headImgUrl ?: ""

    fun msgRedPacketMap(msgId: Long): Map<String, Any?>? = rpMap(rpBean(msgId))
    fun msgRedPacketMapBySvr(svrId: Long): Map<String, Any?>? = rpMap(rpBeanBySvr(svrId))

    private fun rpMap(b: me.hd.wauxv.data.bean.RedPacketBean?): Map<String, Any?>? {
        if (b == null) return null
        val m = LinkedHashMap<String, Any?>()
        m["sendId"] = b.sendId
        m["nativeUrl"] = b.nativeUrl
        m["msgType"] = b.msgType
        m["channelId"] = b.channelId
        m["sceneId"] = b.sceneId
        m["wish"] = b.wish
        m["senderTitle"] = b.senderTitle
        m["headImgUrl"] = b.headImgUrl
        m["talker"] = b.talker
        m["sender"] = b.sender
        return m
    }
}
