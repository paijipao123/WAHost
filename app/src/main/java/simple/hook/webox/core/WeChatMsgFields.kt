package simple.hook.webox.core

import me.hd.wauxv.data.bean.MsgInfoBean

/**
 * 消息字段直读(第十三批):按本地 msgId / 服务器 msgSvrId 取单条消息的
 * 各个字段与子结构(appmsg/图片/文件/引用/拍一拍/位置/语音 XML 提取)。
 *
 * 取数走 [WeChatContacts.getMessageById] / getMessageBySvrId(既有
 * message 表只读查询),字段口径全在 [MsgInfoBean] 上:基础字段、
 * isXxx 类型判定、ImageMsg/FileMsg/QuoteMsg/PatMsg 子结构都是生态
 * 既有实现,本层只做「按 id 取 bean → 读一个字段」的展开,不新造口径。
 * 查不到消息时:字符串返空串、数值返 0、布尔返 false、列表返空、Map 返 null。
 */
object WeChatMsgFields {

    private fun bean(msgId: Long): MsgInfoBean? {
        if (msgId <= 0) return null
        return runCatching { WeChatContacts.getMessageById(msgId) }.getOrNull()
    }

    private fun beanBySvr(svrId: Long): MsgInfoBean? {
        if (svrId <= 0) return null
        return runCatching { WeChatContacts.getMessageBySvrId(svrId) }.getOrNull()
    }

    // ===== 按 msgId 的基础字段 =====

    fun msgType(msgId: Long): Int = bean(msgId)?.getType() ?: 0
    fun msgTalker(msgId: Long): String = bean(msgId)?.getTalker() ?: ""
    fun msgSender(msgId: Long): String = bean(msgId)?.getSendTalker() ?: ""
    fun msgContent(msgId: Long): String = bean(msgId)?.getContent() ?: ""
    fun msgRawContent(msgId: Long): String = bean(msgId)?.getOriginContent() ?: ""
    fun msgCreateTime(msgId: Long): Long = bean(msgId)?.getCreateTime() ?: 0L
    fun msgIsSend(msgId: Long): Boolean = bean(msgId)?.isSend() ?: false
    fun msgSvrId(msgId: Long): Long = bean(msgId)?.getMsgSvrId() ?: 0L
    fun msgSource(msgId: Long): String = bean(msgId)?.getMsgSource() ?: ""
    fun msgAtUsers(msgId: Long): List<String> = bean(msgId)?.getAtUserList() ?: emptyList()

    /** 按服务器 id 反查本地 msgId;查不到返 0。 */
    fun msgIdBySvrId(svrId: Long): Long = beanBySvr(svrId)?.getMsgId() ?: 0L

    // ===== 按 msgSvrId 的基础字段 =====

    fun msgTypeBySvr(svrId: Long): Int = beanBySvr(svrId)?.getType() ?: 0
    fun msgTalkerBySvr(svrId: Long): String = beanBySvr(svrId)?.getTalker() ?: ""
    fun msgSenderBySvr(svrId: Long): String = beanBySvr(svrId)?.getSendTalker() ?: ""
    fun msgContentBySvr(svrId: Long): String = beanBySvr(svrId)?.getContent() ?: ""
    fun msgCreateTimeBySvr(svrId: Long): Long = beanBySvr(svrId)?.getCreateTime() ?: 0L
    fun msgIsSendBySvr(svrId: Long): Boolean = beanBySvr(svrId)?.isSend() ?: false

    // ===== 按 msgId 的类型判定(口径同 MsgInfoBean.isXxx) =====

    fun isTextMsg(msgId: Long): Boolean = bean(msgId)?.isText() ?: false
    fun isImageMsg(msgId: Long): Boolean = bean(msgId)?.isImage() ?: false
    fun isVoiceMsg(msgId: Long): Boolean = bean(msgId)?.isVoice() ?: false
    fun isVideoMsg(msgId: Long): Boolean = bean(msgId)?.isVideo() ?: false
    fun isEmojiMsg(msgId: Long): Boolean = bean(msgId)?.isEmoji() ?: false
    fun isAppMsg(msgId: Long): Boolean = bean(msgId)?.isApp() ?: false
    fun isSystemMsg(msgId: Long): Boolean = bean(msgId)?.isSystem() ?: false
    fun isQuoteMsg(msgId: Long): Boolean = bean(msgId)?.isQuote() ?: false
    fun isPatMsg(msgId: Long): Boolean = bean(msgId)?.isPat() ?: false
    fun isFileMsg(msgId: Long): Boolean = bean(msgId)?.isFile() ?: false
    fun isRecalledMsg(msgId: Long): Boolean = bean(msgId)?.isRecalled() ?: false
    fun isAtMeMsg(msgId: Long): Boolean = bean(msgId)?.isAtMe() ?: false
    fun isGroupMsg(msgId: Long): Boolean = bean(msgId)?.isGroupChat() ?: false
    fun isLinkMsg(msgId: Long): Boolean = bean(msgId)?.isLink() ?: false
    fun isTransferMsg(msgId: Long): Boolean = bean(msgId)?.isTransfer() ?: false
    fun isRedPacketMsg(msgId: Long): Boolean = bean(msgId)?.isRedBag() ?: false
    fun isLocationMsg(msgId: Long): Boolean = bean(msgId)?.isLocation() ?: false
    fun isShareCardMsg(msgId: Long): Boolean = bean(msgId)?.isShareCard() ?: false

    // ===== 图片子结构(MsgInfoBean.ImageMsg:img XML 提取) =====

    fun msgImageMd5(msgId: Long): String = bean(msgId)?.getImageMsg()?.getMd5() ?: ""
    fun msgImageBigUrl(msgId: Long): String = bean(msgId)?.getImageMsg()?.getBigImgUrl() ?: ""
    fun msgImageMidUrl(msgId: Long): String = bean(msgId)?.getImageMsg()?.getMidImgUrl() ?: ""
    fun msgImageThumbUrl(msgId: Long): String = bean(msgId)?.getImageMsg()?.getThumbUrl() ?: ""
    fun msgImageKey(msgId: Long): String = bean(msgId)?.getImageMsg()?.getKey() ?: ""

    // ===== 文件子结构(MsgInfoBean.FileMsg:appmsg 文件提取) =====

    fun msgFileTitle(msgId: Long): String = bean(msgId)?.getFileMsg()?.getTitle() ?: ""
    fun msgFileSize(msgId: Long): Long = bean(msgId)?.getFileMsg()?.getSize() ?: 0L
    fun msgFileExt(msgId: Long): String = bean(msgId)?.getFileMsg()?.getExt() ?: ""
    fun msgFileMd5(msgId: Long): String = bean(msgId)?.getFileMsg()?.getMd5() ?: ""
    fun msgFileUrl(msgId: Long): String = bean(msgId)?.getFileMsg()?.getUrl() ?: ""
    fun msgFileKey(msgId: Long): String = bean(msgId)?.getFileMsg()?.getKey() ?: ""

    // ===== 引用子结构(MsgInfoBean.QuoteMsg:refermsg 提取) =====

    fun msgQuoteTitle(msgId: Long): String = bean(msgId)?.getQuoteMsg()?.getTitle() ?: ""
    fun msgQuoteContent(msgId: Long): String = bean(msgId)?.getQuoteMsg()?.getContent() ?: ""
    fun msgQuoteSender(msgId: Long): String = bean(msgId)?.getQuoteMsg()?.getSendTalker() ?: ""
    fun msgQuoteDisplayName(msgId: Long): String =
        bean(msgId)?.getQuoteMsg()?.getDisplayName() ?: ""
    fun msgQuoteType(msgId: Long): Int = bean(msgId)?.getQuoteMsg()?.getType() ?: 0

    // ===== 拍一拍子结构(MsgInfoBean.PatMsg:record 提取) =====

    fun msgPatFromUser(msgId: Long): String = bean(msgId)?.getPatMsg()?.getFromUser() ?: ""
    fun msgPatTargetUser(msgId: Long): String = bean(msgId)?.getPatMsg()?.getPattedUser() ?: ""
    fun msgPatTemplate(msgId: Long): String = bean(msgId)?.getPatMsg()?.getTemplate() ?: ""
    fun msgPatTime(msgId: Long): Long = bean(msgId)?.getPatMsg()?.getCreateTime() ?: 0L

    // ===== appmsg 通用字段(type=49 的 <appmsg> 段,XmlLite 提取) =====

    private fun appSection(msgId: Long): String {
        val b = bean(msgId) ?: return ""
        return MsgInfoBean.XmlLite.section(b.getOriginContent(), "appmsg")
    }

    fun msgAppTitle(msgId: Long): String =
        MsgInfoBean.XmlLite.tag(appSection(msgId), "title")
    fun msgAppDesc(msgId: Long): String =
        MsgInfoBean.XmlLite.tag(appSection(msgId), "des")
    fun msgAppUrl(msgId: Long): String =
        MsgInfoBean.XmlLite.tag(appSection(msgId), "url")
    fun msgAppType(msgId: Long): Int =
        MsgInfoBean.XmlLite.tag(appSection(msgId), "type").toIntOrNull() ?: 0
    fun msgAppSourceName(msgId: Long): String =
        MsgInfoBean.XmlLite.tag(appSection(msgId), "sourcedisplayname")

    // ===== 位置消息(type=48,<location> 是属性式 XML,走属性提取) =====

    private fun locAttr(msgId: Long, attr: String): String {
        val b = bean(msgId) ?: return ""
        val m = Regex("""<location[^>]*\b$attr="([^"]*)"""").find(b.getOriginContent())
            ?: return ""
        return m.groupValues[1]
    }

    fun msgLocationX(msgId: Long): String = locAttr(msgId, "x")
    fun msgLocationY(msgId: Long): String = locAttr(msgId, "y")
    fun msgLocationLabel(msgId: Long): String = locAttr(msgId, "label")
    fun msgLocationPoiName(msgId: Long): String = locAttr(msgId, "poiname")
    fun msgLocationScale(msgId: Long): String = locAttr(msgId, "scale")

    // ===== 语音消息(<voicemsg voicelength="毫秒">) =====

    fun msgVoiceLengthMs(msgId: Long): Long {
        val b = bean(msgId) ?: return 0L
        val m = Regex("""<voicemsg[^>]*\bvoicelength="(\d+)"""").find(b.getOriginContent())
            ?: return 0L
        return m.groupValues[1].toLongOrNull() ?: 0L
    }

    // ===== 整条消息的字段 Map(与 getMessageById 的 bean 同源) =====

    fun messageMap(msgId: Long): Map<String, Any?>? {
        val b = bean(msgId) ?: return null
        return toMap(b)
    }

    fun messageMapBySvr(svrId: Long): Map<String, Any?>? {
        val b = beanBySvr(svrId) ?: return null
        return toMap(b)
    }

    private fun toMap(b: MsgInfoBean): Map<String, Any?> {
        val m = LinkedHashMap<String, Any?>()
        m["msgId"] = b.getMsgId()
        m["msgSvrId"] = b.getMsgSvrId()
        m["type"] = b.getType()
        m["isSend"] = b.isSend()
        m["createTime"] = b.getCreateTime()
        m["talker"] = b.getTalker()
        m["sender"] = b.getSendTalker()
        m["content"] = b.getContent()
        m["rawContent"] = b.getOriginContent()
        m["msgSource"] = b.getMsgSource()
        m["atUsers"] = b.getAtUserList()
        m["isGroup"] = b.isGroupChat()
        return m
    }

    /** 按字段名取单个字段(字段名同 [messageMap] 的键);未知字段/查不到返 null。 */
    fun msgField(msgId: Long, field: String): Any? {
        val map = messageMap(msgId) ?: return null
        return map[field]
    }
}
