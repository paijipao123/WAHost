package simple.hook.webox.core

import me.hd.wauxv.data.bean.RedPacketBean

/**
 * 红包面(第八批):解析 / 只读信息 / 打开领取页。
 *
 * 识别与解析口径全部移植 Ujhhgtg/WeKit:
 * - 类型码:features/api/core/models/MessageType —— RED_PACKET =
 *   436207665、SPECIAL_RED_PACKET(专属红包)= 469762097,
 *   isRedPacket 只认这两个(红包封面 536936497 不算);
 * - 解析:features/items/payment/AutoOpenRedPackets.handleRedPacket
 *   —— 群聊 content 先剥 "wxid:" 前缀,再取 XML 的 <nativeurl>,
 *   从其查询参数读 sendid / msgtype / channelid,XML 里另有
 *   <sceneid> / <headimgurl> / <sendertitle>;祝福语取 appmsg 的
 *   <title>。金额不在消息 XML 内,本文件不提供金额。
 *
 * 打开领取页(openRedPacket)走 WeKit 同文件的「点击领取」模式
 * (launchClickReceiveUi):以 Intent 打开宿主领取页
 * LuckyMoneyNotHookReceiveUI(Targets 定位),extras 传
 * key_native_url / key_username / key_way=1 /
 * KEY_HOME_PAGE_CLS=LauncherUI。**只是打开宿主页面,「开」按钮由
 * 用户自己点**,宿主不发任何领取/拆包网络请求;但自动打开红包
 * 领取页本身已属敏感自动化行为,存在被微信风控的风险,插件应
 * 谨慎使用(见 README 第八批条目)。
 */
object WeChatRedPacket {

    const val TYPE_RED_PACKET = 436207665
    const val TYPE_SPECIAL_RED_PACKET = 469762097

    /** 消息类型是否为红包(同 WeKit MessageType.isRedPacket)。 */
    fun isRedPacketType(type: Int): Boolean =
        type == TYPE_RED_PACKET || type == TYPE_SPECIAL_RED_PACKET

    /** 解析结果(nativeUrl 与 sendId 任一为空视为解析失败)。 */
    class Parsed(
        val nativeUrl: String,
        val sendId: String,
        val msgType: Int,
        val channelId: Int,
        val sceneId: Int,
        val wish: String,
        val senderTitle: String,
        val headImgUrl: String
    )

    /** 解析红包消息 content(XML);非红包/解析失败返回 null。 */
    fun parse(content: String): Parsed? {
        if (content.isEmpty()) return null
        var xml = content
        if (!xml.startsWith("<") && xml.contains(":")) {
            xml = xml.substring(xml.indexOf(":") + 1).trim()
        }
        val nativeUrl = xmlTag(xml, "nativeurl")
        if (nativeUrl.isEmpty()) return null
        val sendId = queryParam(nativeUrl, "sendid")
        if (sendId.isEmpty()) return null
        return Parsed(
            nativeUrl = nativeUrl,
            sendId = sendId,
            msgType = queryParam(nativeUrl, "msgtype").toIntOrNull() ?: 1,
            channelId = queryParam(nativeUrl, "channelid").toIntOrNull() ?: 1,
            sceneId = xmlTag(xml, "sceneid").toIntOrNull() ?: 0,
            wish = xmlTag(xml, "title"),
            senderTitle = xmlTag(xml, "sendertitle"),
            headImgUrl = xmlTag(xml, "headimgurl")
        )
    }

    /** 从消息模型组装回调 bean;解析失败返回 null。 */
    fun beanFrom(model: MsgInfoModel): RedPacketBean? {
        val parsed = parse(model.content) ?: return null
        return RedPacketBean(
            msgId = model.msgId,
            talker = model.talker,
            sender = model.sender,
            isSend = model.isSelfSender,
            createTime = model.createTime,
            sendId = parsed.sendId,
            nativeUrl = parsed.nativeUrl,
            msgType = parsed.msgType,
            channelId = parsed.channelId,
            sceneId = parsed.sceneId,
            wish = parsed.wish,
            senderTitle = parsed.senderTitle,
            headImgUrl = parsed.headImgUrl
        )
    }

    /** message 表里的一行红包相关原始字段。 */
    private class Row(
        val talker: String,
        val type: Int,
        val isSend: Int,
        val createTime: Long,
        val content: String
    )

    private fun queryRow(msgId: Long): Row? {
        if (msgId <= 0) return null
        val sql = "SELECT talker, type, isSend, createTime, content FROM message WHERE msgId = ? LIMIT 1"
        return try {
            val cursor = DbCapture.rawQueryOrThrow(sql, arrayOf(msgId.toString()))
            cursor.use { c ->
                if (!c.moveToFirst()) {
                    null
                } else {
                    Row(
                        talker = c.getString(0) ?: "",
                        type = c.getInt(1),
                        isSend = c.getInt(2),
                        createTime = c.getLong(3),
                        content = c.getString(4) ?: ""
                    )
                }
            }
        } catch (e: Throwable) {
            Logger.w("WeChatRedPacket: 按 msgId 查消息失败 msgId=$msgId: ${DbCapture.describe(e)}")
            null
        }
    }

    /**
     * 只读解析一条红包消息(第八批 getRedPacketInfo):按 msgId 查
     * message 表并解析 XML,返回打包 Map;消息不存在返回 null,
     * 存在但不是红包时 isRedPacket=false 且解析字段为空。
     */
    fun getInfo(msgId: Long): Map<String, Any?>? {
        val row = queryRow(msgId) ?: return null
        val parsed = if (isRedPacketType(row.type)) parse(row.content) else null
        val info = LinkedHashMap<String, Any?>()
        info["msgId"] = msgId
        info["talker"] = row.talker
        info["type"] = row.type
        info["isSend"] = row.isSend != 0
        info["createTime"] = row.createTime
        info["isRedPacket"] = parsed != null
        info["sendId"] = parsed?.sendId ?: ""
        info["nativeUrl"] = parsed?.nativeUrl ?: ""
        info["msgType"] = parsed?.msgType ?: 0
        info["channelId"] = parsed?.channelId ?: 0
        info["sceneId"] = parsed?.sceneId ?: 0
        info["wish"] = parsed?.wish ?: ""
        info["senderTitle"] = parsed?.senderTitle ?: ""
        info["headImgUrl"] = parsed?.headImgUrl ?: ""
        return info
    }

    /**
     * 打开红包领取页(第八批 openRedPacket):按 msgId 查消息 → 解析
     * nativeUrl → 打开宿主领取页(WeKit 点击领取模式同款 extras)。
     * **风险提示:自动打开红包领取页属敏感自动化,可能触发微信
     * 风控;本方法只打开页面,不自动点击「开」、不发领取请求。**
     * 消息不存在 / 非红包 / 领取页未定位返回 false。
     */
    fun open(msgId: Long): Boolean {
        val row = queryRow(msgId) ?: run {
            Logger.w("WeChatRedPacket: openRedPacket 消息不存在 msgId=$msgId")
            return false
        }
        if (!isRedPacketType(row.type)) {
            Logger.w("WeChatRedPacket: openRedPacket 目标不是红包消息 type=${row.type}")
            return false
        }
        val parsed = parse(row.content) ?: run {
            Logger.w("WeChatRedPacket: openRedPacket 解析 nativeurl 失败 msgId=$msgId")
            return false
        }
        val uiClass = Targets.luckyMoneyReceiveUiClass ?: run {
            Logger.w("WeChatRedPacket: 红包领取页未定位,openRedPacket 不可用")
            return false
        }
        return WeChatUiExt.openActivityTyped(
            uiClass.name,
            mapOf(
                "key_native_url" to parsed.nativeUrl,
                "key_username" to row.talker,
                "key_way" to 1,
                "KEY_HOME_PAGE_CLS" to "com.tencent.mm.ui.LauncherUI"
            )
        )
    }

    /** 取 XML 标签值(处理 CDATA;同 DbCapture 的解析口径)。 */
    private fun xmlTag(xml: String, name: String): String {
        Regex("<$name>(?:<!\\[CDATA\\[)?(.*?)(?:]]>)?</$name>", RegexOption.DOT_MATCHES_ALL)
            .find(xml)?.let { return it.groupValues[1].trim() }
        return ""
    }

    /** 取 URL 查询参数(手工切分,不依赖 android.net.Uri 的解码行为)。 */
    private fun queryParam(url: String, name: String): String {
        val q = url.substringAfter('?', "")
        if (q.isEmpty()) return ""
        for (part in q.split('&')) {
            val kv = part.split('=', limit = 2)
            if (kv.size == 2 && kv[0] == name) {
                return runCatching { java.net.URLDecoder.decode(kv[1], "UTF-8") }
                    .getOrDefault(kv[1])
            }
        }
        return ""
    }
}
