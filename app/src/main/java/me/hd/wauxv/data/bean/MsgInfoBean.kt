package me.hd.wauxv.data.bean

import simple.hook.webox.core.MsgInfoModel
import simple.hook.webox.core.SelfInfo

/**
 * 生态插件 API 的消息对象(类名/包名与既有插件生态保持一致(兼容保留,勿改),脚本可按此类型引用)。
 *
 * 方法集按 生态文档 PluginStruct 的 MsgInfoBean 实现 v1 核心子集,
 * 数据来自宿主的 [MsgInfoModel](微信 MsgInfo 实例 / 入库 ContentValues 的反射模型)。
 * 类型码与 WeKit 的 MsgInfoBean 注释一致(1=文本, 3=图片, 34=语音, 43=视频,
 * 49=应用消息, 10000=系统, 268445456=撤回, 822083633=引用, 922746929=拍一拍 等)。
 */
@Suppress("unused")
class MsgInfoBean(val model: MsgInfoModel) {

    // ---- 基础字段 ----

    fun getMsgId(): Long = model.msgId
    fun getMsgSvrId(): Long = model.msgSvrId
    fun getType(): Int = model.type
    fun getCreateTime(): Long = model.createTime
    fun getTalker(): String = model.talker

    /** 生态文档名 getSendTalker;同时提供任务里用到的 getSender 别名。 */
    fun getSendTalker(): String = model.sender
    fun getSender(): String = model.sender

    fun getContent(): String = if (isText()) model.actualContent else model.content
    fun getOriginContent(): String = model.content
    fun getMsgSource(): String = model.msgSource
    fun getAtUserList(): List<String> = model.atUserList

    // ---- 状态判断 ----

    fun isSend(): Boolean = model.isSelfSender
    fun isGroupChat(): Boolean = model.isGroupChat
    fun isChatroom(): Boolean = model.talker.endsWith("@chatroom")
    fun isImChatroom(): Boolean = model.talker.endsWith("@im.chatroom")
    fun isOpenIM(): Boolean = model.talker.endsWith("@openim")
    fun isOfficialAccount(): Boolean = model.talker.startsWith("gh_")
    fun isPrivateChat(): Boolean {
        if (model.talker.startsWith("wxid_")) return true
        val excluded = listOf("gh_", "@chatroom", "weixin", "filehelper", "qqmail")
        return excluded.none { model.talker.contains(it, ignoreCase = true) }
    }

    fun isAtMe(): Boolean {
        val me = SelfInfo.wxId
        return me.isNotEmpty() && model.atUserList.contains(me)
    }

    fun isAnnounceAll(): Boolean = model.atUserList.contains("announcement@all")

    fun isNotifyAll(): Boolean {
        if (model.atUserList.contains("notify@all") || model.atUserList.contains("announcement@all")) {
            val text = model.actualContent
            return text.contains("@所有人") || text.contains("@ all people")
        }
        return false
    }

    // ---- 类型判断(类型码同 WeKit MsgInfoBean) ----

    fun isText(): Boolean = model.type == 1
    fun isImage(): Boolean = model.type in setOf(3, 13, 39)
    fun isVoice(): Boolean = model.type == 34
    fun isVideo(): Boolean = model.type in setOf(43, 62)
    fun isShareCard(): Boolean = model.type == 42
    fun isEmoji(): Boolean = model.type in setOf(47, 1048625)
    fun isLocation(): Boolean = model.type in setOf(48, 10002)
    fun isApp(): Boolean = model.type == 49
    fun isVoip(): Boolean = model.type in setOf(50, 52, 53)
    fun isVoipVoice(): Boolean = isVoip() && model.content == "voip_content_voice"
    fun isVoipVideo(): Boolean = isVoip() && model.content == "voip_content_video"
    fun isSystem(): Boolean = model.type in setOf(10000, 9999)
    fun isRecalled(): Boolean = model.type == 268445456
    fun isLink(): Boolean = model.type in setOf(16777265, 974127153, 1040187441)
    fun isTransfer(): Boolean = model.type == 419430449
    fun isRedBag(): Boolean = model.type in setOf(436207665, 469762097)
    fun isVideoNumberVideo(): Boolean = model.type == 486539313
    fun isNote(): Boolean = model.type == 805306417
    fun isQuote(): Boolean = model.type == 822083633
    fun isPat(): Boolean = model.type == 922746929
    fun isFile(): Boolean = model.type == 1090519089

    // ---- 子结构 ----

    fun getImageMsg(): ImageMsg? {
        if (!isImage() || model.content.isEmpty()) return null
        return ImageMsg(model.content)
    }

    fun getQuoteMsg(): QuoteMsg? {
        if (!isQuote()) return null
        return QuoteMsg(model.content)
    }

    fun getPatMsg(): PatMsg? {
        if (!isPat()) return null
        return PatMsg(model.content)
    }

    fun getFileMsg(): FileMsg? {
        if (!isFile()) return null
        return FileMsg(model.content)
    }

    // ---- 子结构实现:对 appmsg/img XML 做轻量正则提取 ----

    class ImageMsg(xml: String) {
        private val md5 = XmlLite.tag(xml, "md5")
        private val big = XmlLite.tag(xml, "cdnbigimgurl")
        private val mid = XmlLite.tag(xml, "cdnmidimgurl")
        private val thumb = XmlLite.tag(xml, "cdnthumburl")
        private val key = XmlLite.tag(xml, "aeskey")
        fun getMd5(): String = md5
        fun getBigImgUrl(): String = big
        fun getMidImgUrl(): String = mid
        fun getThumbUrl(): String = thumb
        fun getKey(): String = key
    }

    class QuoteMsg(private val xml: String) {
        private val refer = XmlLite.section(xml, "refermsg")
        fun getTitle(): String = XmlLite.tag(xml, "title")
        fun getMsgSource(): String = XmlLite.tag(refer, "msgsource")
        fun getSendTalker(): String = XmlLite.tag(refer, "chatusr")
        fun getDisplayName(): String = XmlLite.tag(refer, "displayname")
        fun getTalker(): String = XmlLite.tag(refer, "fromusr")
        fun getType(): Int = XmlLite.tag(refer, "type").toIntOrNull() ?: 0
        fun getContent(): String = XmlLite.tag(refer, "content")
    }

    class PatMsg(private val xml: String) {
        private val record = XmlLite.section(xml, "record")
        fun getTalker(): String = XmlLite.tag(xml, "chatUser")
        fun getFromUser(): String = XmlLite.tag(record, "fromUser")
        fun getPattedUser(): String = XmlLite.tag(record, "pattedUser")
        fun getTemplate(): String = XmlLite.tag(record, "template")
        fun getCreateTime(): Long = XmlLite.tag(record, "createTime").toLongOrNull() ?: 0L
    }

    class FileMsg(private val xml: String) {
        fun getTitle(): String = XmlLite.tag(xml, "title")
        fun getSize(): Long = XmlLite.tag(xml, "totallen").toLongOrNull() ?: 0L
        fun getExt(): String = XmlLite.tag(xml, "fileext")
        fun getMd5(): String = XmlLite.tag(xml, "md5")
        fun getUrl(): String = XmlLite.tag(xml, "cdnattachurl")
        fun getKey(): String = XmlLite.tag(xml, "aeskey")
    }

    /** 极简 XML 标签提取(处理 CDATA),仅供子结构解析使用。 */
    internal object XmlLite {
        fun tag(xml: String, name: String): String {
            if (xml.isEmpty()) return ""
            // name 可能来自插件入参:先转义,避免非法正则直接抛 PatternSyntaxException
            val n = Regex.escape(name)
            val m = Regex("<$n>(?:<!\\[CDATA\\[)?(.*?)(?:]]>)?</$n>", RegexOption.DOT_MATCHES_ALL)
                .find(xml) ?: return ""
            return m.groupValues[1].trim()
        }

        fun section(xml: String, name: String): String {
            if (xml.isEmpty()) return ""
            // 开标签允许带属性(真实消息的 <appmsg appid="" sdkver="0"> 等),
            // 否则 section("appmsg") 对真实消息恒返空;name 同样先转义
            val n = Regex.escape(name)
            val m = Regex("<$n(?:\\s[^>]*)?>(.*?)</$n>", RegexOption.DOT_MATCHES_ALL)
                .find(xml) ?: return ""
            return m.groupValues[1]
        }
    }
}
