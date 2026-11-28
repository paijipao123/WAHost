package simple.hook.wahost.core

/**
 * appmsg XML 信封发送:sendXmlMsg 本体 + WA 的 sendCipherMsg /
 * sendNoteMsg / sendAppBrandMsg 三个变体。
 *
 * 通道移植 WeKit 的 WA 兼容层(JavaEngine 三变体组装 XML →
 * WeMessageApi.sendXmlAppMsg → WeAppMsgApi.sendXmlAppMsg):
 * AppMessage 内容类的静态解析方法(Targets.appMsgParseXmlMethod)把
 * XML 解析成内容对象,再经 AppMsgLogic 的静态发送方法
 * (Targets.appMsgSendMethod,引用消息已在用)以
 * (contentObj, appId, title, talker, "", null) 发出;appId 从 XML 的
 * appid 属性提取、title 从 <title> 提取(WeKit sendXmlAppMsg 同款)。
 *
 * 三个变体的 XML 模板逐字取自 WeKit JavaEngine:
 * - 密文 type=1:<content> 前缀 "|WA|",正文做 HTML 转义、标题不转义
 *   (WeKit 原样;标题含 < > 会破 XML,属调用方责任,与 WeKit 一致);
 * - 接龙 type=53:<title> 放接龙内容 + 空的 solitaire_info;
 * - 小程序 type=33:weappinfo/item 里 pagepath 用 CDATA 包裹、
 *   username 放小程序原始 id(gh_ 开头)。
 *
 * 同步段只做参数校验与定位检查,组装与发送在 WAHost-Sender 线程;
 * 返回 true 表示已提交,成败看日志。
 */
object WeChatXmlMsgSender {

    /** 发送任意 appmsg XML(WA 兼容层的 sendXmlMsg;WA 文档未单列,WeKit 有)。 */
    fun sendXmlAppMsg(talker: String, xml: String): Boolean {
        if (talker.isEmpty() || xml.isEmpty()) {
            Logger.w("WeChatXmlMsgSender: sendXmlAppMsg talker/xml 为空")
            return false
        }
        if (Targets.appMsgParseXmlMethod == null || Targets.appMsgSendMethod == null) {
            Logger.w(
                "WeChatXmlMsgSender: sendXmlAppMsg 组件未定位 " +
                    "parse=${Targets.appMsgParseXmlMethod} send=${Targets.appMsgSendMethod}"
            )
            return false
        }
        WeChatSender.runAsync("sendXmlAppMsg") { sendXmlAppMsgBlocking(talker, xml) }
        return true
    }

    private fun sendXmlAppMsgBlocking(talker: String, xml: String) {
        val parse = Targets.appMsgParseXmlMethod ?: return
        val send = Targets.appMsgSendMethod ?: return
        runCatching {
            val contentObj = parse.invoke(null, xml) ?: run {
                Logger.w("WeChatXmlMsgSender: sendXmlAppMsg XML 解析返回 null talker=$talker")
                return
            }
            val appId = Regex("""appid\s*=\s*"([^"]*)"""").find(xml)?.groupValues?.get(1) ?: ""
            val title = extractTitle(xml)
            val result = send.invoke(null, contentObj, appId, title, talker, "", null)
            Logger.i("WeChatXmlMsgSender: sendXmlAppMsg 已提交 talker=$talker result=$result")
        }.onFailure { Logger.e("WeChatXmlMsgSender: sendXmlAppMsg 失败", it) }
    }

    /** 从 appmsg XML 里提取 <title> 内容(去 CDATA 包裹),无则空串(WeKit extractXmlTag 口径)。 */
    private fun extractTitle(xml: String): String {
        val raw = Regex("""<title>(.*?)</title>""", RegexOption.DOT_MATCHES_ALL)
            .find(xml)?.groupValues?.get(1) ?: return ""
        return raw.removePrefix("<![CDATA[").removeSuffix("]]>")
    }

    /** XML 文本内容转义(与 android.text.Html.escapeHtml 对 & < > 的处理等价)。 */
    private fun escapeXmlText(text: String): String =
        text.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;")

    /** 发送密文消息(WA sendCipherMsg(talker, title, content))。 */
    fun sendCipherMsg(talker: String, title: String, content: String): Boolean {
        if (talker.isEmpty()) {
            Logger.w("WeChatXmlMsgSender: sendCipherMsg talker 为空")
            return false
        }
        val xml = "<msg><appmsg type=\"1\"><title>$title</title><des>$title</des>" +
            "<content>|WA|${escapeXmlText(content)}</content></appmsg></msg>"
        return sendXmlAppMsg(talker, xml)
    }

    /** 发送接龙消息(WA sendNoteMsg(talker, content))。 */
    fun sendNoteMsg(talker: String, content: String): Boolean {
        if (talker.isEmpty()) {
            Logger.w("WeChatXmlMsgSender: sendNoteMsg talker 为空")
            return false
        }
        val xml = "<msg><appmsg type=\"53\"><title>$content</title>" +
            "<extinfo><solitaire_info></solitaire_info></extinfo></appmsg></msg>"
        return sendXmlAppMsg(talker, xml)
    }

    /** 发送小程序消息(WA sendAppBrandMsg(talker, title, pagePath, ghName))。 */
    fun sendAppBrandMsg(talker: String, title: String, pagePath: String, ghName: String): Boolean {
        if (talker.isEmpty()) {
            Logger.w("WeChatXmlMsgSender: sendAppBrandMsg talker 为空")
            return false
        }
        val xml = "<msg><appmsg type=\"33\"><title>$title</title><weappinfo><item>" +
            "<pagepath><![CDATA[$pagePath]]></pagepath>" +
            "<username>$ghName</username></item></weappinfo></appmsg></msg>"
        return sendXmlAppMsg(talker, xml)
    }
}
