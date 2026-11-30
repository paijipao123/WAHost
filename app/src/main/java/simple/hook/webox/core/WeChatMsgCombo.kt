package simple.hook.webox.core

import android.content.ContentValues
import android.database.Cursor
import me.hd.wauxv.data.bean.MsgInfoBean
import java.text.SimpleDateFormat
import java.util.Calendar
import java.util.Locale

/**
 * 消息查询排列组合(第十四批):第十三批 WeChatMsgStats 已给「单维度」
 * 查询(类型 / 发送者 / 时间窗 / 关键词各自为政),本文件补维度之间
 * 的两两组合(类型×时间、发送者×类型、方向×类型、关键词×类型、
 * 媒体类型×时间段)与少量补缺口径(@我列表、按 msgId 向前翻页、
 * 关键词第 N 条、全库按日/月聚合、今年窗口、星期聚合、去重维度)。
 *
 * 口径与 WeChatMsgStats 完全一致:只读 DbCapture 查询、计数失败
 * 返 -1、列表失败返空、发送者判定走 substr 前缀精确匹配(群聊)。
 * 时间参数一律毫秒(createTime 单位),limit 恒在末位。
 */
object WeChatMsgCombo {

    private const val MSG_COLUMNS =
        "msgId, msgSvrId, type, isSend, createTime, talker, content, imgPath, lvbuffer"

    // ===== 基础查询件(与 WeChatMsgStats 同款实现,本文件自带) =====

    private fun countWhere(what: String, where: String, args: Array<String>): Int {
        val sql = "SELECT COUNT(*) FROM message WHERE $where"
        return try {
            val cursor = DbCapture.rawQueryOrThrow(sql, args)
            cursor.use { c -> if (c.moveToFirst()) c.getInt(0) else 0 }
        } catch (e: Throwable) {
            Logger.w("WeChatMsgCombo: $what 查询失败: ${DbCapture.describe(e)}")
            -1
        }
    }

    /** LIKE 模式串:关键词先转义 %/_/\(配合 SQL 的 ESCAPE '\'),再包 %。 */
    private fun likePattern(keyword: String): String =
        "%" + keyword.replace("\\", "\\\\").replace("%", "\\%")
            .replace("_", "\\_") + "%"

    private fun queryBeans(
        what: String,
        where: String,
        args: Array<String>,
        limit: Int,
        asc: Boolean = false,
        cap: Int = 1000
    ): List<MsgInfoBean> {
        val n = limit.coerceIn(1, cap)
        val sql = "SELECT $MSG_COLUMNS FROM message WHERE $where " +
            "ORDER BY createTime ${if (asc) "ASC" else "DESC"} LIMIT $n"
        return try {
            val cursor = DbCapture.rawQueryOrThrow(sql, args)
            cursor.use { c -> readMsgBeans(c) }
        } catch (e: Throwable) {
            Logger.w("WeChatMsgCombo: $what 查询失败: ${DbCapture.describe(e)}")
            emptyList()
        }
    }

    private fun readMsgBeans(c: Cursor): List<MsgInfoBean> {
        val iMsgId = c.getColumnIndex("msgId")
        val iSvrId = c.getColumnIndex("msgSvrId")
        val iType = c.getColumnIndex("type")
        val iIsSend = c.getColumnIndex("isSend")
        val iTime = c.getColumnIndex("createTime")
        val iTalker = c.getColumnIndex("talker")
        val iContent = c.getColumnIndex("content")
        val iImgPath = c.getColumnIndex("imgPath")
        val iLv = c.getColumnIndex("lvbuffer")
        val out = ArrayList<MsgInfoBean>()
        while (c.moveToNext()) {
            val values = ContentValues().apply {
                put("msgId", if (iMsgId >= 0) c.getLong(iMsgId) else 0L)
                put("msgSvrId", if (iSvrId >= 0) c.getLong(iSvrId) else 0L)
                put("type", if (iType >= 0) c.getInt(iType) else 0)
                put("isSend", if (iIsSend >= 0) c.getInt(iIsSend) else 0)
                put("createTime", if (iTime >= 0) c.getLong(iTime) else 0L)
                put("talker", str(c, iTalker))
                put("content", str(c, iContent))
                if (iImgPath >= 0) put("imgPath", str(c, iImgPath))
                if (iLv >= 0) {
                    runCatching { c.getBlob(iLv) }.getOrNull()?.let { put("lvbuffer", it) }
                }
            }
            out.add(MsgInfoBean(MsgInfoModel.fromContentValues(values)))
        }
        return out
    }

    private fun str(c: Cursor, index: Int): String =
        if (index < 0) "" else (runCatching { c.getString(index) }.getOrNull() ?: "")

    private fun startOfDay(offsetDays: Int = 0): Long {
        val cal = Calendar.getInstance()
        cal.add(Calendar.DAY_OF_YEAR, offsetDays)
        cal.set(Calendar.HOUR_OF_DAY, 0)
        cal.set(Calendar.MINUTE, 0)
        cal.set(Calendar.SECOND, 0)
        cal.set(Calendar.MILLISECOND, 0)
        return cal.timeInMillis
    }

    private fun startOfWeek(): Long {
        val cal = Calendar.getInstance()
        cal.firstDayOfWeek = Calendar.MONDAY
        cal.set(Calendar.DAY_OF_WEEK, Calendar.MONDAY)
        cal.set(Calendar.HOUR_OF_DAY, 0)
        cal.set(Calendar.MINUTE, 0)
        cal.set(Calendar.SECOND, 0)
        cal.set(Calendar.MILLISECOND, 0)
        return cal.timeInMillis
    }

    private fun startOfMonth(): Long {
        val cal = Calendar.getInstance()
        cal.set(Calendar.DAY_OF_MONTH, 1)
        cal.set(Calendar.HOUR_OF_DAY, 0)
        cal.set(Calendar.MINUTE, 0)
        cal.set(Calendar.SECOND, 0)
        cal.set(Calendar.MILLISECOND, 0)
        return cal.timeInMillis
    }

    private fun startOfYear(): Long {
        val cal = Calendar.getInstance()
        cal.set(Calendar.DAY_OF_YEAR, 1)
        cal.set(Calendar.HOUR_OF_DAY, 0)
        cal.set(Calendar.MINUTE, 0)
        cal.set(Calendar.SECOND, 0)
        cal.set(Calendar.MILLISECOND, 0)
        return cal.timeInMillis
    }

    private fun isGroupTalker(talker: String): Boolean =
        talker.endsWith("@chatroom") || talker.endsWith("@im.chatroom")

    /** 发送者过滤片段(与 WeChatMsgStats.countMessagesBySender 同口径)。 */
    private fun senderWhere(talker: String, wxid: String): Pair<String, Array<String>>? {
        val me = SelfInfo.wxId
        if (wxid == me) return "talker = ? AND isSend = 1" to arrayOf(talker)
        if (isGroupTalker(talker)) {
            val prefix = "$wxid:"
            return "talker = ? AND isSend = 0 AND substr(content, 1, ?) = ?" to
                arrayOf(talker, prefix.length.toString(), prefix)
        }
        if (wxid != talker) return null
        return "talker = ? AND isSend = 0" to arrayOf(talker)
    }

    // ===== 类型 × 时间(单会话) =====

    fun countMessagesByTypeSince(talker: String, type: Int, sinceMs: Long): Int {
        if (talker.isEmpty()) return -1
        return countWhere(
            "countMessagesByTypeSince",
            "talker = ? AND type = ? AND createTime >= ?",
            arrayOf(talker, type.toString(), sinceMs.toString())
        )
    }

    fun countMessagesByTypeBetween(
        talker: String, type: Int, startMs: Long, endMs: Long
    ): Int {
        if (talker.isEmpty()) return -1
        return countWhere(
            "countMessagesByTypeBetween",
            "talker = ? AND type = ? AND createTime >= ? AND createTime < ?",
            arrayOf(talker, type.toString(), startMs.toString(), endMs.toString())
        )
    }

    fun getMessagesByTypeSince(
        talker: String, type: Int, sinceMs: Long, limit: Int
    ): List<MsgInfoBean> {
        if (talker.isEmpty()) return emptyList()
        return queryBeans(
            "getMessagesByTypeSince",
            "talker = ? AND type = ? AND createTime >= ?",
            arrayOf(talker, type.toString(), sinceMs.toString()), limit
        )
    }

    fun getMessagesByTypeBetween(
        talker: String, type: Int, startMs: Long, endMs: Long, limit: Int
    ): List<MsgInfoBean> {
        if (talker.isEmpty()) return emptyList()
        return queryBeans(
            "getMessagesByTypeBetween",
            "talker = ? AND type = ? AND createTime >= ? AND createTime < ?",
            arrayOf(talker, type.toString(), startMs.toString(), endMs.toString()), limit
        )
    }

    // ===== 类型 × 时间(全库) =====

    fun countAllMessagesByTypeSince(type: Int, sinceMs: Long): Int =
        countWhere(
            "countAllMessagesByTypeSince", "type = ? AND createTime >= ?",
            arrayOf(type.toString(), sinceMs.toString())
        )

    fun getAllMessagesByTypeSince(
        type: Int, sinceMs: Long, limit: Int
    ): List<MsgInfoBean> =
        queryBeans(
            "getAllMessagesByTypeSince", "type = ? AND createTime >= ?",
            arrayOf(type.toString(), sinceMs.toString()), limit
        )

    // ===== 发送者 × 类型 =====

    fun countMessagesBySenderAndType(talker: String, wxid: String, type: Int): Int {
        if (talker.isEmpty() || wxid.isEmpty()) return -1
        val sw = senderWhere(talker, wxid) ?: return 0
        return countWhere(
            "countMessagesBySenderAndType", "${sw.first} AND type = ?",
            sw.second + type.toString()
        )
    }

    fun getMessagesBySenderAndType(
        talker: String, wxid: String, type: Int, limit: Int
    ): List<MsgInfoBean> {
        if (talker.isEmpty() || wxid.isEmpty()) return emptyList()
        val sw = senderWhere(talker, wxid) ?: return emptyList()
        return queryBeans(
            "getMessagesBySenderAndType", "${sw.first} AND type = ?",
            sw.second + type.toString(), limit
        )
    }

    // ===== 方向 × 类型(全库) / 方向 × 类型(单会话走 isSend) =====

    fun countSentMessagesByType(type: Int): Int =
        countWhere("countSentMessagesByType", "isSend = 1 AND type = ?",
            arrayOf(type.toString()))

    fun countReceivedMessagesByType(type: Int): Int =
        countWhere("countReceivedMessagesByType", "isSend = 0 AND type = ?",
            arrayOf(type.toString()))

    fun getSentMessagesByType(type: Int, limit: Int): List<MsgInfoBean> =
        queryBeans("getSentMessagesByType", "isSend = 1 AND type = ?",
            arrayOf(type.toString()), limit)

    fun getReceivedMessagesByType(type: Int, limit: Int): List<MsgInfoBean> =
        queryBeans("getReceivedMessagesByType", "isSend = 0 AND type = ?",
            arrayOf(type.toString()), limit)

    fun countMyMessagesByType(talker: String, type: Int): Int {
        if (talker.isEmpty()) return -1
        return countWhere(
            "countMyMessagesByType", "talker = ? AND isSend = 1 AND type = ?",
            arrayOf(talker, type.toString())
        )
    }

    fun countTheirMessagesByType(talker: String, type: Int): Int {
        if (talker.isEmpty()) return -1
        return countWhere(
            "countTheirMessagesByType", "talker = ? AND isSend = 0 AND type = ?",
            arrayOf(talker, type.toString())
        )
    }

    // ===== 关键词 × 类型 =====

    fun searchMessagesByType(
        keyword: String, type: Int, limit: Int
    ): List<MsgInfoBean> {
        if (keyword.isEmpty()) return emptyList()
        return queryBeans(
            "searchMessagesByType", "type = ? AND content LIKE ? ESCAPE '\\'",
            arrayOf(type.toString(), likePattern(keyword)), limit
        )
    }

    fun searchMessagesInTalkerByType(
        talker: String, keyword: String, type: Int, limit: Int
    ): List<MsgInfoBean> {
        if (talker.isEmpty() || keyword.isEmpty()) return emptyList()
        return queryBeans(
            "searchMessagesInTalkerByType",
            "talker = ? AND type = ? AND content LIKE ? ESCAPE '\\'",
            arrayOf(talker, type.toString(), likePattern(keyword)), limit
        )
    }

    fun countKeywordMessagesByType(keyword: String, type: Int): Int {
        if (keyword.isEmpty()) return -1
        return countWhere(
            "countKeywordMessagesByType", "type = ? AND content LIKE ? ESCAPE '\\'",
            arrayOf(type.toString(), likePattern(keyword))
        )
    }

    /** 会话内关键词 × 类型计数(上一函数的 talker 限定版)。 */
    fun countKeywordMessagesByType(talker: String, keyword: String, type: Int): Int {
        if (talker.isEmpty() || keyword.isEmpty()) return -1
        return countWhere(
            "countKeywordMessagesByType(talker)",
            "talker = ? AND type = ? AND content LIKE ? ESCAPE '\\'",
            arrayOf(talker, type.toString(), likePattern(keyword))
        )
    }

    // ===== 媒体类型 × 时间段(图片 3 / 视频 43 / 语音 34 的 Between 组合) =====

    fun getImageMessagesBetween(
        talker: String, startMs: Long, endMs: Long, limit: Int
    ): List<MsgInfoBean> = getMessagesByTypeBetween(talker, 3, startMs, endMs, limit)

    fun getVideoMessagesBetween(
        talker: String, startMs: Long, endMs: Long, limit: Int
    ): List<MsgInfoBean> = getMessagesByTypeBetween(talker, 43, startMs, endMs, limit)

    fun getVoiceMessagesBetween(
        talker: String, startMs: Long, endMs: Long, limit: Int
    ): List<MsgInfoBean> = getMessagesByTypeBetween(talker, 34, startMs, endMs, limit)

    fun countImageMessagesBetween(talker: String, startMs: Long, endMs: Long): Int =
        countMessagesByTypeBetween(talker, 3, startMs, endMs)

    fun countVideoMessagesBetween(talker: String, startMs: Long, endMs: Long): Int =
        countMessagesByTypeBetween(talker, 43, startMs, endMs)

    fun countVoiceMessagesBetween(talker: String, startMs: Long, endMs: Long): Int =
        countMessagesByTypeBetween(talker, 34, startMs, endMs)

    // ===== 方向 × 时间(全库) =====

    fun countSentMessagesSince(sinceMs: Long): Int =
        countWhere("countSentMessagesSince", "isSend = 1 AND createTime >= ?",
            arrayOf(sinceMs.toString()))

    fun countReceivedMessagesSince(sinceMs: Long): Int =
        countWhere("countReceivedMessagesSince", "isSend = 0 AND createTime >= ?",
            arrayOf(sinceMs.toString()))

    fun getSentMessagesSince(sinceMs: Long, limit: Int): List<MsgInfoBean> =
        queryBeans("getSentMessagesSince", "isSend = 1 AND createTime >= ?",
            arrayOf(sinceMs.toString()), limit)

    fun getReceivedMessagesSince(sinceMs: Long, limit: Int): List<MsgInfoBean> =
        queryBeans("getReceivedMessagesSince", "isSend = 0 AND createTime >= ?",
            arrayOf(sinceMs.toString()), limit)

    // ===== 方向 × 时间(单会话) =====

    fun getMyMessagesSince(
        talker: String, sinceMs: Long, limit: Int
    ): List<MsgInfoBean> {
        if (talker.isEmpty()) return emptyList()
        return queryBeans(
            "getMyMessagesSince", "talker = ? AND isSend = 1 AND createTime >= ?",
            arrayOf(talker, sinceMs.toString()), limit
        )
    }

    fun getTheirMessagesSince(
        talker: String, sinceMs: Long, limit: Int
    ): List<MsgInfoBean> {
        if (talker.isEmpty()) return emptyList()
        return queryBeans(
            "getTheirMessagesSince", "talker = ? AND isSend = 0 AND createTime >= ?",
            arrayOf(talker, sinceMs.toString()), limit
        )
    }

    fun countMyMessagesSince(talker: String, sinceMs: Long): Int {
        if (talker.isEmpty()) return -1
        return countWhere(
            "countMyMessagesSince", "talker = ? AND isSend = 1 AND createTime >= ?",
            arrayOf(talker, sinceMs.toString())
        )
    }

    fun countTheirMessagesSince(talker: String, sinceMs: Long): Int {
        if (talker.isEmpty()) return -1
        return countWhere(
            "countTheirMessagesSince", "talker = ? AND isSend = 0 AND createTime >= ?",
            arrayOf(talker, sinceMs.toString())
        )
    }

    // ===== @我(第十批只有会话级列表,这里补消息级) =====
    // @ 判定在 lvbuffer 解出的 msgSource 里,SQL 层拿不到:取会话最近
    // 1000 条逐条过 MsgInfoBean.isAtMe(与字段直读同口径),命中即收。

    fun getAtMeMessages(talker: String, limit: Int): List<MsgInfoBean> {
        if (talker.isEmpty()) return emptyList()
        val n = limit.coerceIn(1, 200)
        val scan = queryBeans("getAtMeMessages.scan", "talker = ?", arrayOf(talker), 1000)
        return scan.filter { runCatching { it.isAtMe() }.getOrDefault(false) }.take(n)
    }

    fun countAtMeMessages(talker: String): Int {
        if (talker.isEmpty()) return -1
        val scan = queryBeans("countAtMeMessages.scan", "talker = ?", arrayOf(talker), 1000)
        return scan.count { runCatching { it.isAtMe() }.getOrDefault(false) }
    }

    fun getAllAtMeMessages(limit: Int): List<MsgInfoBean> {
        val n = limit.coerceIn(1, 200)
        val scan = queryBeans("getAllAtMeMessages.scan", "isSend = 0", emptyArray(), 1000)
        return scan.filter { runCatching { it.isAtMe() }.getOrDefault(false) }.take(n)
    }

    // ===== 按 msgId 向前翻页(getMessagesAfter 的反向补缺) =====

    fun getMessagesBeforeId(
        talker: String, msgId: Long, limit: Int
    ): List<MsgInfoBean> {
        if (talker.isEmpty() || msgId <= 0) return emptyList()
        return queryBeans(
            "getMessagesBeforeId", "talker = ? AND msgId < ?",
            arrayOf(talker, msgId.toString()), limit
        )
    }

    // ===== 关键词定位(第 N 条 / id 列表) =====

    /** 会话内第 n 条含关键词的消息(按时间正序数,n 从 1 起);没有返 null。 */
    fun getKeywordNthMessage(talker: String, keyword: String, n: Int): MsgInfoBean? {
        if (talker.isEmpty() || keyword.isEmpty() || n <= 0) return null
        // 用 OFFSET 直达第 n 条:旧实现先取前 1000 条再按下标拿,n>1000 恒返 null
        val sql = "SELECT $MSG_COLUMNS FROM message " +
            "WHERE talker = ? AND content LIKE ? ESCAPE '\\' " +
            "ORDER BY createTime ASC LIMIT 1 OFFSET ${n - 1}"
        return try {
            val cursor = DbCapture.rawQueryOrThrow(
                sql, arrayOf(talker, likePattern(keyword))
            )
            cursor.use { c -> readMsgBeans(c) }
        } catch (e: Throwable) {
            Logger.w("WeChatMsgCombo: getKeywordNthMessage 失败: ${DbCapture.describe(e)}")
            emptyList()
        }.firstOrNull()
    }

    fun getKeywordMessageIds(
        talker: String, keyword: String, limit: Int
    ): List<Long> {
        if (talker.isEmpty() || keyword.isEmpty()) return emptyList()
        return queryBeans(
            "getKeywordMessageIds", "talker = ? AND content LIKE ? ESCAPE '\\'",
            arrayOf(talker, likePattern(keyword)), limit
        ).map { it.getMsgId() }
    }

    /** 全局搜「我发的」含关键词的消息。 */
    fun searchSentMessages(keyword: String, limit: Int): List<MsgInfoBean> {
        if (keyword.isEmpty()) return emptyList()
        return queryBeans(
            "searchSentMessages", "isSend = 1 AND content LIKE ? ESCAPE '\\'",
            arrayOf(likePattern(keyword)), limit
        )
    }

    // ===== 导出组合(格式同 WeChatMsgStats.exportMessagesText) =====

    private fun exportBeans(what: String, beans: List<MsgInfoBean>): String {
        val fmt = SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.US)
        val sb = StringBuilder()
        beans.reversed().forEach { b ->
            sb.append('[').append(fmt.format(b.getCreateTime())).append("] ")
                .append(b.getSendTalker()).append(": ")
                .append(b.getContent().replace('\n', ' ')).append('\n')
        }
        return sb.toString()
    }

    fun exportMessagesTextRange(
        talker: String, startMs: Long, endMs: Long, limit: Int
    ): String {
        if (talker.isEmpty()) return ""
        return exportBeans(
            "exportMessagesTextRange",
            queryBeans(
                "exportMessagesTextRange",
                "talker = ? AND createTime >= ? AND createTime < ?",
                arrayOf(talker, startMs.toString(), endMs.toString()),
                limit.coerceIn(1, 2000), cap = 2000
            )
        )
    }

    fun exportMessagesTextByType(talker: String, type: Int, limit: Int): String {
        if (talker.isEmpty()) return ""
        return exportBeans(
            "exportMessagesTextByType",
            queryBeans(
                "exportMessagesTextByType", "talker = ? AND type = ?",
                arrayOf(talker, type.toString()), limit.coerceIn(1, 2000), cap = 2000
            )
        )
    }

    fun exportMessagesTextSince(talker: String, sinceMs: Long, limit: Int): String {
        if (talker.isEmpty()) return ""
        return exportBeans(
            "exportMessagesTextSince",
            queryBeans(
                "exportMessagesTextSince", "talker = ? AND createTime >= ?",
                arrayOf(talker, sinceMs.toString()), limit.coerceIn(1, 2000), cap = 2000
            )
        )
    }

    // ===== 群发言 × 时间 =====

    fun getGroupTopSpeakersSince(
        roomId: String, sinceMs: Long, limit: Int
    ): List<Map<String, Any?>> {
        if (roomId.isEmpty()) return emptyList()
        // 必须带 ORDER BY:无序 LIMIT 取到的是最旧 2000 条,统计口径全错;
        // 取最近 2000 条与其它扫描类 API 的口径一致(超限截断为已知上限)
        val sql = "SELECT content FROM message WHERE talker = ? AND isSend = 0 " +
            "AND createTime >= ? ORDER BY createTime DESC LIMIT 2000"
        val counts = HashMap<String, Int>()
        try {
            val cursor = DbCapture.rawQueryOrThrow(
                sql, arrayOf(roomId, sinceMs.toString())
            )
            cursor.use { c ->
                val iContent = c.getColumnIndex("content")
                while (c.moveToNext()) {
                    val content = str(c, iContent)
                    val idx = content.indexOf(':')
                    if (idx > 0) {
                        val wxid = content.substring(0, idx)
                        counts[wxid] = (counts[wxid] ?: 0) + 1
                    }
                }
            }
        } catch (e: Throwable) {
            Logger.w("WeChatMsgCombo: getGroupTopSpeakersSince 失败: ${DbCapture.describe(e)}")
            return emptyList()
        }
        val myCount = countWhere(
            "getGroupTopSpeakersSince.self",
            "talker = ? AND isSend = 1 AND createTime >= ?",
            arrayOf(roomId, sinceMs.toString())
        )
        val me = SelfInfo.wxId
        if (myCount > 0 && me.isNotEmpty()) counts[me] = myCount
        return counts.entries.sortedByDescending { it.value }
            .take(limit.coerceIn(1, 500))
            .map { linkedMapOf<String, Any?>("wxid" to it.key, "count" to it.value) }
    }

    fun getGroupMemberMessageCountSince(roomId: String, wxid: String, sinceMs: Long): Int {
        if (roomId.isEmpty() || wxid.isEmpty()) return -1
        val sw = senderWhere(roomId, wxid) ?: return 0
        return countWhere(
            "getGroupMemberMessageCountSince", "${sw.first} AND createTime >= ?",
            sw.second + sinceMs.toString()
        )
    }

    // ===== 全库时间聚合(第十三批只有单会话版) =====

    fun getAllMessageCountByDay(days: Int): List<Map<String, Any?>> {
        if (days <= 0) return emptyList()
        val since = startOfDay(-(days - 1))
        val sql = "SELECT date(createTime / 1000, 'unixepoch', 'localtime') AS d, " +
            "COUNT(*) AS n FROM message WHERE createTime >= ? GROUP BY d ORDER BY d ASC"
        return groupCountRows("getAllMessageCountByDay", sql, arrayOf(since.toString()), "day")
    }

    fun getAllMessageCountByMonth(): List<Map<String, Any?>> {
        val sql = "SELECT strftime('%Y-%m', createTime / 1000, 'unixepoch', 'localtime') AS d, " +
            "COUNT(*) AS n FROM message GROUP BY d ORDER BY d ASC"
        return groupCountRows("getAllMessageCountByMonth", sql, emptyArray(), "month")
    }

    private fun groupCountRows(
        what: String, sql: String, args: Array<String>, keyName: String
    ): List<Map<String, Any?>> {
        return try {
            val cursor = DbCapture.rawQueryOrThrow(sql, args)
            cursor.use { c ->
                val out = ArrayList<Map<String, Any?>>()
                val iD = c.getColumnIndex("d")
                val iN = c.getColumnIndex("n")
                while (c.moveToNext()) {
                    out.add(
                        linkedMapOf<String, Any?>(
                            keyName to str(c, iD),
                            "count" to (if (iN >= 0) c.getInt(iN) else 0)
                        )
                    )
                }
                out
            }
        } catch (e: Throwable) {
            Logger.w("WeChatMsgCombo: $what 查询失败: ${DbCapture.describe(e)}")
            emptyList()
        }
    }

    // ===== 今年窗口 + 全库周/月列表补缺 =====

    fun countMessagesThisYear(): Int =
        countWhere("countMessagesThisYear", "createTime >= ?",
            arrayOf(startOfYear().toString()))

    fun countMessagesThisYearIn(talker: String): Int {
        if (talker.isEmpty()) return -1
        return countWhere(
            "countMessagesThisYearIn", "talker = ? AND createTime >= ?",
            arrayOf(talker, startOfYear().toString())
        )
    }

    fun getMessagesThisYearList(talker: String, limit: Int): List<MsgInfoBean> {
        if (talker.isEmpty()) return emptyList()
        return queryBeans(
            "getMessagesThisYearList", "talker = ? AND createTime >= ?",
            arrayOf(talker, startOfYear().toString()), limit
        )
    }

    fun getAllMessagesThisWeek(limit: Int): List<MsgInfoBean> =
        queryBeans("getAllMessagesThisWeek", "createTime >= ?",
            arrayOf(startOfWeek().toString()), limit)

    fun getAllMessagesThisMonth(limit: Int): List<MsgInfoBean> =
        queryBeans("getAllMessagesThisMonth", "createTime >= ?",
            arrayOf(startOfMonth().toString()), limit)

    // ===== 星期聚合 / 去重维度 / 最短消息 / 时间版 TopTalkers =====

    /** 按星期几(1=周日 … 7=周六,同 Calendar)聚合计数。 */
    fun getMessageCountByWeekday(talker: String): List<Map<String, Any?>> {
        if (talker.isEmpty()) return emptyList()
        val sql = "SELECT strftime('%w', createTime / 1000, 'unixepoch', 'localtime') AS d, " +
            "COUNT(*) AS n FROM message WHERE talker = ? GROUP BY d"
        val rows = groupCountRows("getMessageCountByWeekday", sql, arrayOf(talker), "weekday")
        // %w: 0=周日 … 6=周六;转成 1=周日 … 7=周六
        return rows.map {
            val w = (it["weekday"] as? String)?.toIntOrNull() ?: -1
            linkedMapOf<String, Any?>("weekday" to (w + 1), "count" to (it["count"] ?: 0))
        }.sortedBy { (it["weekday"] as? Int) ?: 0 }
    }

    fun getBusiestWeekday(talker: String): Int {
        val rows = getMessageCountByWeekday(talker)
        if (rows.isEmpty()) return -1
        return rows.maxByOrNull { (it["count"] as? Number)?.toInt() ?: 0 }
            ?.get("weekday") as? Int ?: -1
    }

    fun getDistinctMsgTypes(talker: String): List<Int> {
        if (talker.isEmpty()) return emptyList()
        val sql = "SELECT DISTINCT type FROM message WHERE talker = ? ORDER BY type ASC"
        return intColumn("getDistinctMsgTypes", sql, arrayOf(talker))
    }

    fun countDistinctMsgTypes(talker: String): Int = getDistinctMsgTypes(talker).size

    /** 群聊里出现过的发送者 wxid 列表(内容前缀解析;私聊即对方与自己)。 */
    fun getDistinctSenders(talker: String): List<String> {
        if (talker.isEmpty()) return emptyList()
        if (!isGroupTalker(talker)) {
            val out = ArrayList<String>()
            out.add(talker)
            SelfInfo.wxId.takeIf { it.isNotEmpty() }?.let { out.add(it) }
            // 与自己聊天时 talker == 自己 wxid,不去重会把同一个人算两次
            return out.distinct()
        }
        val sql = "SELECT DISTINCT substr(content, 1, instr(content, ':') - 1) AS s " +
            "FROM message WHERE talker = ? AND isSend = 0 AND instr(content, ':') > 1"
        return try {
            val cursor = DbCapture.rawQueryOrThrow(sql, arrayOf(talker))
            cursor.use { c ->
                val out = ArrayList<String>()
                val iS = c.getColumnIndex("s")
                while (c.moveToNext()) {
                    val s = str(c, iS)
                    if (s.isNotEmpty()) out.add(s)
                }
                out
            }
        } catch (e: Throwable) {
            Logger.w("WeChatMsgCombo: getDistinctSenders 失败: ${DbCapture.describe(e)}")
            emptyList()
        }
    }

    fun countDistinctSenders(talker: String): Int = getDistinctSenders(talker).size

    private fun intColumn(what: String, sql: String, args: Array<String>): List<Int> {
        return try {
            val cursor = DbCapture.rawQueryOrThrow(sql, args)
            cursor.use { c ->
                val out = ArrayList<Int>()
                while (c.moveToNext()) out.add(c.getInt(0))
                out
            }
        } catch (e: Throwable) {
            Logger.w("WeChatMsgCombo: $what 查询失败: ${DbCapture.describe(e)}")
            emptyList()
        }
    }

    /** 正文最短的一条消息(与 getLongestMessage 对偶)。 */
    fun getShortestMessage(talker: String): MsgInfoBean? {
        if (talker.isEmpty()) return null
        val sql = "SELECT $MSG_COLUMNS FROM message WHERE talker = ? AND type = 1 " +
            "ORDER BY length(content) ASC LIMIT 1"
        return try {
            val cursor = DbCapture.rawQueryOrThrow(sql, arrayOf(talker))
            cursor.use { c -> readMsgBeans(c).firstOrNull() }
        } catch (e: Throwable) {
            Logger.w("WeChatMsgCombo: getShortestMessage 失败: ${DbCapture.describe(e)}")
            null
        }
    }

    /** 某时间点之后最活跃的会话 Top(口径同 getTopTalkers,多时间过滤)。 */
    fun getTopTalkersSince(sinceMs: Long, limit: Int): List<Map<String, Any?>> {
        val sql = "SELECT talker, COUNT(*) AS n FROM message WHERE createTime >= ? " +
            "GROUP BY talker ORDER BY n DESC LIMIT ${limit.coerceIn(1, 500)}"
        return try {
            val cursor = DbCapture.rawQueryOrThrow(sql, arrayOf(sinceMs.toString()))
            cursor.use { c ->
                val out = ArrayList<Map<String, Any?>>()
                val iT = c.getColumnIndex("talker")
                val iN = c.getColumnIndex("n")
                while (c.moveToNext()) {
                    out.add(
                        linkedMapOf<String, Any?>(
                            "talker" to str(c, iT),
                            "count" to (if (iN >= 0) c.getInt(iN) else 0)
                        )
                    )
                }
                out
            }
        } catch (e: Throwable) {
            Logger.w("WeChatMsgCombo: getTopTalkersSince 失败: ${DbCapture.describe(e)}")
            emptyList()
        }
    }
}
