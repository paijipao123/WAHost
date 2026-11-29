package simple.hook.webox.core

/**
 * 朋友圈 protobuf 解析(第十一批):SnsInfo.content 是 TimeLineObject
 * 的序列化字节、SnsComment.curActionBuf 是 SnsCommentAction 的
 * 序列化字节,本层按字段号把正文/媒体解出来。
 *
 * 字段图证据(WeKit 的 kotlinx-proto 生产模型
 * models/protobuf/TimelineObjectProto.kt 与 SnsCommentActionProto.kt,
 * 其朋友圈转发功能在真机上以此为准):
 * - TimeLineObject:1=id(String) 2=userName 3=privated 4=createTime
 *   5=contentDesc(正文) 8=contentObj(子消息)
 * - ContentObj:1=id 2=type(内容类型,口径同 MomentsContentType:
 *   1=图片 2=纯文字 3=链接 5=视频 54=实况照片…) 3=title
 *   4=description(链接卡片的跳转 url) 5=mediaList(重复子消息)
 * - MediaObj:1=id 2=type 3=title 4=description 6=url(String,WeKit
 *   直接当 http 地址用) 7=width 8=height 9=thumbUrl
 *   43=livePhotoVideo(实况照片的视频子 MediaObj,非空即实况)
 * - SnsCommentAction:1=content(评论文本;表情评论无此字段)
 *
 * 只解上表字段,再多没有证据的(aeskey/md5 等)一律不编造:
 * MediaObj 的 url 在个别版本里可能是包了一层的 UrlObject 子消息,
 * 解出的串不可读时退一步取其字段 1 当 url(尽力而为,注释标明)。
 */
object WeChatSnsMedia {

    /** 解析一条朋友圈的 content 字节 → 详情 Map;字节为空/解析不出正文与媒体时返回 null。 */
    fun parseTimeline(content: ByteArray?): Map<String, Any?>? {
        if (content == null || content.isEmpty()) return null
        return runCatching {
            var idStr = ""
            var userName = ""
            var createTime = 0L
            var text = ""
            var contentObj: ByteArray? = null
            forEachField(content) { field, wire, bytes, varint ->
                when (field) {
                    1 -> if (bytes != null) idStr = utf8(bytes)
                    2 -> if (bytes != null) userName = utf8(bytes)
                    4 -> createTime = varint
                    5 -> if (bytes != null) text = utf8(bytes)
                    8 -> contentObj = bytes
                }
            }
            var type = 0
            var title = ""
            var description = ""
            val media = ArrayList<Map<String, Any?>>()
            val obj = contentObj
            if (obj != null) {
                forEachField(obj) { field, wire, bytes, varint ->
                    when (field) {
                        2 -> type = varint.toInt()
                        3 -> if (bytes != null) title = utf8(bytes)
                        4 -> if (bytes != null) description = utf8(bytes)
                        5 -> if (bytes != null) parseMedia(bytes)?.let { media.add(it) }
                    }
                }
            }
            if (text.isEmpty() && media.isEmpty() && type == 0) return@runCatching null
            val out = LinkedHashMap<String, Any?>()
            out["id"] = idStr
            out["userName"] = userName
            out["createTime"] = createTime
            out["text"] = text
            out["contentType"] = type
            out["title"] = title
            out["description"] = description
            out["mediaCount"] = media.size
            out["media"] = media
            out
        }.getOrElse {
            Logger.w("WeChatSnsMedia: parseTimeline 失败: ${DbCapture.describe(it)}")
            null
        }
    }

    /** 只取媒体列表(详情解析的媒体段)。 */
    fun parseMediaList(content: ByteArray?): List<Map<String, Any?>> {
        if (content == null || content.isEmpty()) return emptyList()
        @Suppress("UNCHECKED_CAST")
        return parseTimeline(content)?.get("media") as? List<Map<String, Any?>>
            ?: emptyList()
    }

    /** 评论 curActionBuf → 评论文本(字段 1);表情评论/解析失败返回空串。 */
    fun parseCommentText(buf: ByteArray?): String {
        if (buf == null || buf.isEmpty()) return ""
        var text = ""
        runCatching {
            forEachField(buf) { field, wire, bytes, varint ->
                if (field == 1 && bytes != null && text.isEmpty()) text = utf8(bytes)
            }
        }
        return text
    }

    private fun parseMedia(bytes: ByteArray): Map<String, Any?>? {
        var id = ""
        var type = 0
        var title = ""
        var description = ""
        var url = ""
        var thumbUrl = ""
        var width = 0
        var height = 0
        var liveVideoUrl = ""
        forEachField(bytes) { field, wire, b, varint ->
            when (field) {
                1 -> if (b != null) id = utf8(b)
                2 -> type = varint.toInt()
                3 -> if (b != null) title = utf8(b)
                4 -> if (b != null) description = utf8(b)
                6 -> if (b != null) url = urlString(b)
                7 -> width = varint.toInt()
                8 -> height = varint.toInt()
                9 -> if (b != null) thumbUrl = urlString(b)
                43 -> if (b != null) {
                    // 实况照片的视频子对象:同样按 MediaObj 解一层取 url
                    forEachField(b) { f2, _, b2, _ ->
                        if (f2 == 6 && b2 != null) liveVideoUrl = urlString(b2)
                    }
                }
            }
        }
        if (id.isEmpty() && url.isEmpty() && thumbUrl.isEmpty()) return null
        val out = LinkedHashMap<String, Any?>()
        out["id"] = id
        out["type"] = type
        out["title"] = title
        out["description"] = description
        out["url"] = url
        out["thumbUrl"] = thumbUrl
        out["width"] = width
        out["height"] = height
        out["hasLivePhoto"] = liveVideoUrl.isNotEmpty()
        if (liveVideoUrl.isNotEmpty()) out["liveVideoUrl"] = liveVideoUrl
        return out
    }

    /**
     * url 字段取值:先按 UTF-8 串解,串里含不可见字符(说明这版把
     * url 包成了 UrlObject 子消息)时改取子消息字段 1。
     */
    private fun urlString(bytes: ByteArray): String {
        val s = utf8(bytes)
        if (s.isNotEmpty() && s.all { it.code >= 0x20 }) return s
        var nested = ""
        runCatching {
            forEachField(bytes) { field, _, b, _ ->
                if (field == 1 && b != null && nested.isEmpty()) nested = utf8(b)
            }
        }
        return nested.ifEmpty { s }
    }

    private fun utf8(bytes: ByteArray): String = String(bytes, Charsets.UTF_8)

    /**
     * 极简 protobuf 遍历:回调 (field, wireType, lengthDelimitedBytes?, varintValue)。
     * wire 0 回调 varint;wire 2 回调 bytes;wire 1/5 跳过(回调 bytes=null,varint=0)。
     * 结构损坏即停(尽力解析,不抛)。
     */
    private fun forEachField(
        data: ByteArray,
        handler: (Int, Int, ByteArray?, Long) -> Unit
    ) {
        var pos = 0
        fun readVarint(): Long {
            var result = 0L
            var shift = 0
            while (pos < data.size && shift < 64) {
                val b = data[pos++].toInt()
                result = result or ((b and 0x7F).toLong() shl shift)
                if (b and 0x80 == 0) break
                shift += 7
            }
            return result
        }
        while (pos < data.size) {
            val tag = readVarint()
            if (tag == 0L) break
            val field = (tag ushr 3).toInt()
            val wire = (tag and 0x7).toInt()
            when (wire) {
                0 -> handler(field, wire, null, readVarint())
                2 -> {
                    val len = readVarint().toInt()
                    if (len < 0 || pos + len > data.size) return
                    val bytes = data.copyOfRange(pos, pos + len)
                    pos += len
                    handler(field, wire, bytes, 0L)
                }
                5 -> {
                    pos = minOf(pos + 4, data.size)
                    handler(field, wire, null, 0L)
                }
                1 -> {
                    pos = minOf(pos + 8, data.size)
                    handler(field, wire, null, 0L)
                }
                else -> return
            }
        }
    }
}
