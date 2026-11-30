package simple.hook.webox.core

import android.content.ContentValues
import android.database.Cursor
import me.hd.wauxv.data.bean.MsgInfoBean
import java.text.SimpleDateFormat
import java.util.Calendar
import java.util.Locale

/**
 * 消息查询组合与统计(第十三批):在 message 表上把「类型 × 会话 ×
 * 发送方 × 时间窗 × 关键词」的组合查询与 GROUP BY 统计铺满。
 *
 * 口径与 [WeChatMsgQuery] 完全一致:DbCapture 存储层句柄只读查询、
 * 列集 MSG_COLUMNS、行 → MsgInfoBean 映射、计数失败返 -1(与查到 0
 * 区分)、列表失败返空。类型常量同 MsgInfoBean/微信通行口径:
 * 1 文本 / 3 图片 / 34 语音 / 43 视频 / 42 名片 / 47 表情 / 48 位置 /
 * 49 应用 / 50 通话 / 10000 系统;转账 419430449、红包
 * 436207665/469762097 与 MsgInfoBean 的 isTransfer/isRedBag 同源。
 *
 * 群聊发送者统计走 content 前缀:群消息 content 形如 "wxid:\n正文",
 * 发送者即第一个 ':' 前的段(substr/instr 提取);自己发的群消息
 * isSend=1 且无前缀,单独计数后并入。
 */
object WeChatMsgStats {

    private const val MSG_COLUMNS =
        "msgId, msgSvrId, type, isSend, createTime, talker, content, imgPath, lvbuffer"

    private const val SLOW_QUERY_MS = 500L

    private fun <T> timedQuery(what: String, sql: String, block: () -> T): T {
        val start = System.nanoTime()
        try {
            return block()
        } finally {
            val ms = (System.nanoTime() - start) / 1_000_000
            if (ms > SLOW_QUERY_MS) {
                Logger.w(
                    "WeChatMsgStats: 慢查询 ${ms}ms [$what] SQL: " +
                        sql.replace(Regex("\\s+"), " ").trim().take(160)
                )
            }
        }
    }

    private fun countWhere(what: String, where: String, args: Array<String>): Int {
        val sql = "SELECT COUNT(*) FROM message WHERE $where"
        return try {
            timedQuery(what, sql) {
                val cursor = DbCapture.rawQueryOrThrow(sql, args)
                cursor.use { c -> if (c.moveToFirst()) c.getInt(0) else 0 }
            }
        } catch (e: Throwable) {
            Logger.w("WeChatMsgStats: $what 查询失败: ${DbCapture.describe(e)}")
            -1
        }
    }

    /** LIKE 关键词转义(配合 SQL 里的 ESCAPE '\'):%/_/\ 一律按字面匹配。 */
    private fun escapeLike(kw: String): String =
        kw.replace("\\", "\\\\").replace("%", "\\%").replace("_", "\\_")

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
            timedQuery(what, sql) {
                val cursor = DbCapture.rawQueryOrThrow(sql, args)
                cursor.use { c -> readMsgBeans(c) }
            }
        } catch (e: Throwable) {
            Logger.w("WeChatMsgStats: $what 查询失败: ${DbCapture.describe(e)}")
            emptyList()
        }
    }

    // ===== 时间窗工具(本地时区;周一起始) =====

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

    // ===== 命名类型计数(单会话) =====

    private fun countType(talker: String, type: Int, what: String): Int {
        if (talker.isEmpty()) return -1
        return countWhere(what, "talker = ? AND type = ?", arrayOf(talker, type.toString()))
    }

    fun countTextMessages(talker: String): Int = countType(talker, 1, "countTextMessages")
    fun countImageMessages(talker: String): Int = countType(talker, 3, "countImageMessages")
    fun countVoiceMessages(talker: String): Int = countType(talker, 34, "countVoiceMessages")
    fun countVideoMessages(talker: String): Int = countType(talker, 43, "countVideoMessages")
    fun countEmojiMessages(talker: String): Int = countType(talker, 47, "countEmojiMessages")
    fun countAppMessages(talker: String): Int = countType(talker, 49, "countAppMessages")
    fun countLocationMessages(talker: String): Int =
        countType(talker, 48, "countLocationMessages")
    fun countShareCardMessages(talker: String): Int =
        countType(talker, 42, "countShareCardMessages")
    fun countVoipMessages(talker: String): Int = countType(talker, 50, "countVoipMessages")
    fun countSystemMessages(talker: String): Int =
        countType(talker, 10000, "countSystemMessages")

    fun countTransferMessages(talker: String): Int =
        countType(talker, 419430449, "countTransferMessages")

    fun countRedPacketMessages(talker: String): Int {
        if (talker.isEmpty()) return -1
        return countWhere(
            "countRedPacketMessages", "talker = ? AND type IN (436207665, 469762097)",
            arrayOf(talker)
        )
    }

    // ===== 命名类型计数(全局) =====

    private fun countTypeAll(type: Int, what: String): Int =
        countWhere(what, "type = ?", arrayOf(type.toString()))

    fun countAllTextMessages(): Int = countTypeAll(1, "countAllTextMessages")
    fun countAllImageMessages(): Int = countTypeAll(3, "countAllImageMessages")
    fun countAllVoiceMessages(): Int = countTypeAll(34, "countAllVoiceMessages")
    fun countAllVideoMessages(): Int = countTypeAll(43, "countAllVideoMessages")
    fun countAllEmojiMessages(): Int = countTypeAll(47, "countAllEmojiMessages")
    fun countAllAppMessages(): Int = countTypeAll(49, "countAllAppMessages")
    fun countAllSystemMessages(): Int = countTypeAll(10000, "countAllSystemMessages")

    /** 全局按类型计数(任意类型码)。 */
    fun countAllMessagesByType(type: Int): Int = countTypeAll(type, "countAllMessagesByType")

    // ===== 全局按会话类别计数 =====

    fun countGroupMessages(): Int = countWhere(
        "countGroupMessages",
        "talker LIKE '%@chatroom' OR talker LIKE '%@im.chatroom'", emptyArray()
    )

    fun countPrivateMessages(): Int = countWhere(
        "countPrivateMessages",
        "talker NOT LIKE '%@chatroom' AND talker NOT LIKE '%@im.chatroom' " +
            "AND talker NOT LIKE 'gh_%'", emptyArray()
    )

    fun countOfficialMessages(): Int = countWhere(
        "countOfficialMessages", "talker LIKE 'gh_%'", emptyArray()
    )

    fun countSentMessages(): Int = countWhere("countSentMessages", "isSend = 1", emptyArray())
    fun countReceivedMessages(): Int =
        countWhere("countReceivedMessages", "isSend = 0", emptyArray())

    // ===== 命名类型列表(单会话 / 全局) =====

    private fun listType(talker: String, type: Int, limit: Int, what: String) =
        queryBeans(what, "talker = ? AND type = ?", arrayOf(talker, type.toString()), limit)

    fun getTextMessages(talker: String, limit: Int): List<MsgInfoBean> =
        listType(talker, 1, limit, "getTextMessages")
    fun getEmojiMessages(talker: String, limit: Int): List<MsgInfoBean> =
        listType(talker, 47, limit, "getEmojiMessages")
    fun getAppMessages(talker: String, limit: Int): List<MsgInfoBean> =
        listType(talker, 49, limit, "getAppMessages")
    fun getLocationMessages(talker: String, limit: Int): List<MsgInfoBean> =
        listType(talker, 48, limit, "getLocationMessages")
    fun getShareCardMessages(talker: String, limit: Int): List<MsgInfoBean> =
        listType(talker, 42, limit, "getShareCardMessages")
    fun getVoipMessages(talker: String, limit: Int): List<MsgInfoBean> =
        listType(talker, 50, limit, "getVoipMessages")

    private fun listTypeAll(type: Int, limit: Int, what: String) =
        queryBeans(what, "type = ?", arrayOf(type.toString()), limit)

    fun getAllTextMessages(limit: Int): List<MsgInfoBean> =
        listTypeAll(1, limit, "getAllTextMessages")
    fun getAllImageMessages(limit: Int): List<MsgInfoBean> =
        listTypeAll(3, limit, "getAllImageMessages")
    fun getAllVideoMessages(limit: Int): List<MsgInfoBean> =
        listTypeAll(43, limit, "getAllVideoMessages")
    fun getAllVoiceMessages(limit: Int): List<MsgInfoBean> =
        listTypeAll(34, limit, "getAllVoiceMessages")
    fun getAllAppMessages(limit: Int): List<MsgInfoBean> =
        listTypeAll(49, limit, "getAllAppMessages")
    fun getAllEmojiMessages(limit: Int): List<MsgInfoBean> =
        listTypeAll(47, limit, "getAllEmojiMessages")
    fun getAllSystemMessages(limit: Int): List<MsgInfoBean> =
        listTypeAll(10000, limit, "getAllSystemMessages")

    /** 全局按类型列表(任意类型码)。 */
    fun getAllMessagesByType(type: Int, limit: Int): List<MsgInfoBean> =
        listTypeAll(type, limit, "getAllMessagesByType")

    /** 多类型组合列表(类型码逗号分隔,如 "1,3,49";解析不出类型返空)。 */
    fun getMessagesByTypes(talker: String, typesCsv: String, limit: Int): List<MsgInfoBean> {
        val types = parseTypes(typesCsv)
        if (talker.isEmpty() || types.isEmpty()) return emptyList()
        val placeholders = types.joinToString(",") { "?" }
        return queryBeans(
            "getMessagesByTypes", "talker = ? AND type IN ($placeholders)",
            arrayOf(talker, *types.map { it.toString() }.toTypedArray()), limit
        )
    }

    /** 多类型组合计数(类型码逗号分隔)。 */
    fun countMessagesByTypes(talker: String, typesCsv: String): Int {
        val types = parseTypes(typesCsv)
        if (talker.isEmpty() || types.isEmpty()) return -1
        val placeholders = types.joinToString(",") { "?" }
        return countWhere(
            "countMessagesByTypes", "talker = ? AND type IN ($placeholders)",
            arrayOf(talker, *types.map { it.toString() }.toTypedArray())
        )
    }

    private fun parseTypes(csv: String): List<Int> =
        csv.split(",").mapNotNull { it.trim().toIntOrNull() }.distinct()

    // ===== 发送方维度 =====

    private fun isGroupTalker(talker: String): Boolean =
        talker.endsWith("@chatroom") || talker.endsWith("@im.chatroom")

    /**
     * 某会话中某人发的消息数:自己=isSend 计;群聊他人=content 前缀
     * 匹配(substr 精确比对,避开 LIKE 通配符);私聊他人=对方即 talker。
     */
    fun countMessagesBySender(talker: String, wxid: String): Int {
        if (talker.isEmpty() || wxid.isEmpty()) return -1
        val me = SelfInfo.wxId
        if (wxid == me) {
            return countWhere(
                "countMessagesBySender", "talker = ? AND isSend = 1", arrayOf(talker)
            )
        }
        if (isGroupTalker(talker)) {
            val prefix = "$wxid:"
            return countWhere(
                "countMessagesBySender",
                "talker = ? AND isSend = 0 AND substr(content, 1, ?) = ?",
                arrayOf(talker, prefix.length.toString(), prefix)
            )
        }
        if (wxid != talker) return 0
        return countWhere(
            "countMessagesBySender", "talker = ? AND isSend = 0", arrayOf(talker)
        )
    }

    /** 某会话中某人发的消息(倒序)。发送者过滤同 [countMessagesBySender]。 */
    fun getMessagesBySender(talker: String, wxid: String, limit: Int): List<MsgInfoBean> {
        if (talker.isEmpty() || wxid.isEmpty()) return emptyList()
        val me = SelfInfo.wxId
        if (wxid == me) {
            return queryBeans(
                "getMessagesBySender", "talker = ? AND isSend = 1", arrayOf(talker), limit
            )
        }
        if (isGroupTalker(talker)) {
            val prefix = "$wxid:"
            return queryBeans(
                "getMessagesBySender",
                "talker = ? AND isSend = 0 AND substr(content, 1, ?) = ?",
                arrayOf(talker, prefix.length.toString(), prefix), limit
            )
        }
        if (wxid != talker) return emptyList()
        return queryBeans(
            "getMessagesBySender", "talker = ? AND isSend = 0", arrayOf(talker), limit
        )
    }

    fun countMyMessages(talker: String): Int {
        if (talker.isEmpty()) return -1
        return countWhere("countMyMessages", "talker = ? AND isSend = 1", arrayOf(talker))
    }

    fun countTheirMessages(talker: String): Int {
        if (talker.isEmpty()) return -1
        return countWhere("countTheirMessages", "talker = ? AND isSend = 0", arrayOf(talker))
    }

    fun getMyMessages(talker: String, limit: Int): List<MsgInfoBean> =
        queryBeans("getMyMessages", "talker = ? AND isSend = 1", arrayOf(talker), limit)

    fun getTheirMessages(talker: String, limit: Int): List<MsgInfoBean> =
        queryBeans("getTheirMessages", "talker = ? AND isSend = 0", arrayOf(talker), limit)

    // ===== 时间窗计数 =====

    fun countMessagesYesterday(): Int = countWhere(
        "countMessagesYesterday", "createTime >= ? AND createTime < ?",
        arrayOf(startOfDay(-1).toString(), startOfDay(0).toString())
    )

    fun countMessagesYesterdayIn(talker: String): Int {
        if (talker.isEmpty()) return -1
        return countWhere(
            "countMessagesYesterdayIn", "talker = ? AND createTime >= ? AND createTime < ?",
            arrayOf(talker, startOfDay(-1).toString(), startOfDay(0).toString())
        )
    }

    fun countMessagesThisWeek(): Int = countWhere(
        "countMessagesThisWeek", "createTime >= ?", arrayOf(startOfWeek().toString())
    )

    fun countMessagesThisWeekIn(talker: String): Int {
        if (talker.isEmpty()) return -1
        return countWhere(
            "countMessagesThisWeekIn", "talker = ? AND createTime >= ?",
            arrayOf(talker, startOfWeek().toString())
        )
    }

    fun countMessagesThisMonth(): Int = countWhere(
        "countMessagesThisMonth", "createTime >= ?", arrayOf(startOfMonth().toString())
    )

    fun countMessagesThisMonthIn(talker: String): Int {
        if (talker.isEmpty()) return -1
        return countWhere(
            "countMessagesThisMonthIn", "talker = ? AND createTime >= ?",
            arrayOf(talker, startOfMonth().toString())
        )
    }

    fun countMessagesLastDays(days: Int): Int {
        if (days <= 0) return -1
        return countWhere(
            "countMessagesLastDays", "createTime >= ?",
            arrayOf(startOfDay(-(days - 1)).toString())
        )
    }

    fun countMessagesLastDaysIn(talker: String, days: Int): Int {
        if (talker.isEmpty() || days <= 0) return -1
        return countWhere(
            "countMessagesLastDaysIn", "talker = ? AND createTime >= ?",
            arrayOf(talker, startOfDay(-(days - 1)).toString())
        )
    }

    fun countMessagesSince(sinceMs: Long): Int = countWhere(
        "countMessagesSince", "createTime >= ?", arrayOf(sinceMs.toString())
    )

    fun countMessagesSinceIn(talker: String, sinceMs: Long): Int {
        if (talker.isEmpty()) return -1
        return countWhere(
            "countMessagesSinceIn", "talker = ? AND createTime >= ?",
            arrayOf(talker, sinceMs.toString())
        )
    }

    fun countMessagesBetweenAll(startMs: Long, endMs: Long): Int = countWhere(
        "countMessagesBetweenAll", "createTime >= ? AND createTime <= ?",
        arrayOf(startMs.toString(), endMs.toString())
    )

    // ===== 时间窗列表 =====

    fun getMessagesTodayList(talker: String, limit: Int): List<MsgInfoBean> =
        queryBeans(
            "getMessagesTodayList", "talker = ? AND createTime >= ?",
            arrayOf(talker, startOfDay(0).toString()), limit
        )

    fun getAllMessagesToday(limit: Int): List<MsgInfoBean> =
        queryBeans(
            "getAllMessagesToday", "createTime >= ?",
            arrayOf(startOfDay(0).toString()), limit
        )

    fun getMessagesYesterdayList(talker: String, limit: Int): List<MsgInfoBean> =
        queryBeans(
            "getMessagesYesterdayList", "talker = ? AND createTime >= ? AND createTime < ?",
            arrayOf(talker, startOfDay(-1).toString(), startOfDay(0).toString()), limit
        )

    fun getAllMessagesYesterday(limit: Int): List<MsgInfoBean> =
        queryBeans(
            "getAllMessagesYesterday", "createTime >= ? AND createTime < ?",
            arrayOf(startOfDay(-1).toString(), startOfDay(0).toString()), limit
        )

    fun getMessagesThisWeekList(talker: String, limit: Int): List<MsgInfoBean> =
        queryBeans(
            "getMessagesThisWeekList", "talker = ? AND createTime >= ?",
            arrayOf(talker, startOfWeek().toString()), limit
        )

    fun getMessagesThisMonthList(talker: String, limit: Int): List<MsgInfoBean> =
        queryBeans(
            "getMessagesThisMonthList", "talker = ? AND createTime >= ?",
            arrayOf(talker, startOfMonth().toString()), limit
        )

    fun getAllMessagesSince(sinceMs: Long, limit: Int): List<MsgInfoBean> =
        queryBeans(
            "getAllMessagesSince", "createTime >= ?", arrayOf(sinceMs.toString()), limit
        )

    fun getAllMessagesBetween(startMs: Long, endMs: Long, limit: Int): List<MsgInfoBean> =
        queryBeans(
            "getAllMessagesBetween", "createTime >= ? AND createTime <= ?",
            arrayOf(startMs.toString(), endMs.toString()), limit
        )

    fun getMessagesBefore(talker: String, beforeMs: Long, limit: Int): List<MsgInfoBean> =
        queryBeans(
            "getMessagesBefore", "talker = ? AND createTime < ?",
            arrayOf(talker, beforeMs.toString()), limit
        )

    fun getMessagesSinceIn(talker: String, sinceMs: Long, limit: Int): List<MsgInfoBean> =
        queryBeans(
            "getMessagesSinceIn", "talker = ? AND createTime >= ?",
            arrayOf(talker, sinceMs.toString()), limit
        )

    /** 指定日期(yyyy-MM-dd,本地时区)的消息。日期非法返空。 */
    fun getMessagesOnDate(talker: String, dateStr: String, limit: Int): List<MsgInfoBean> {
        val range = dayRange(dateStr) ?: return emptyList()
        return queryBeans(
            "getMessagesOnDate", "talker = ? AND createTime >= ? AND createTime < ?",
            arrayOf(talker, range.first.toString(), range.second.toString()), limit
        )
    }

    fun countMessagesOnDate(talker: String, dateStr: String): Int {
        val range = dayRange(dateStr) ?: return -1
        return countWhere(
            "countMessagesOnDate", "talker = ? AND createTime >= ? AND createTime < ?",
            arrayOf(talker, range.first.toString(), range.second.toString())
        )
    }

    private fun dayRange(dateStr: String): Pair<Long, Long>? {
        val fmt = SimpleDateFormat("yyyy-MM-dd", Locale.US)
        fmt.isLenient = false
        val date = runCatching { fmt.parse(dateStr.trim()) }.getOrNull() ?: return null
        return date.time to (date.time + 24L * 3600 * 1000)
    }

    // ===== 关键词组合 =====

    fun countKeywordMessages(keyword: String): Int {
        val kw = keyword.trim()
        if (kw.isEmpty()) return -1
        return countWhere(
            "countKeywordMessages", "content LIKE '%' || ? || '%' ESCAPE '\\'",
            arrayOf(escapeLike(kw))
        )
    }

    fun countKeywordMessagesIn(talker: String, keyword: String): Int {
        val kw = keyword.trim()
        if (talker.isEmpty() || kw.isEmpty()) return -1
        return countWhere(
            "countKeywordMessagesIn",
            "talker = ? AND content LIKE '%' || ? || '%' ESCAPE '\\'",
            arrayOf(talker, escapeLike(kw))
        )
    }

    fun searchMessagesSince(keyword: String, sinceMs: Long, limit: Int): List<MsgInfoBean> {
        val kw = keyword.trim()
        if (kw.isEmpty()) return emptyList()
        return queryBeans(
            "searchMessagesSince",
            "content LIKE '%' || ? || '%' ESCAPE '\\' AND createTime >= ?",
            arrayOf(escapeLike(kw), sinceMs.toString()), limit
        )
    }

    fun searchMessagesBetween(
        keyword: String, startMs: Long, endMs: Long, limit: Int
    ): List<MsgInfoBean> {
        val kw = keyword.trim()
        if (kw.isEmpty()) return emptyList()
        return queryBeans(
            "searchMessagesBetween",
            "content LIKE '%' || ? || '%' ESCAPE '\\' AND createTime >= ? AND createTime <= ?",
            arrayOf(escapeLike(kw), startMs.toString(), endMs.toString()), limit
        )
    }

    fun searchMessagesInTalkerBetween(
        talker: String, keyword: String, startMs: Long, endMs: Long, limit: Int
    ): List<MsgInfoBean> {
        val kw = keyword.trim()
        if (talker.isEmpty() || kw.isEmpty()) return emptyList()
        return queryBeans(
            "searchMessagesInTalkerBetween",
            "talker = ? AND content LIKE '%' || ? || '%' ESCAPE '\\' AND createTime >= ? AND createTime <= ?",
            arrayOf(talker, escapeLike(kw), startMs.toString(), endMs.toString()), limit
        )
    }

    /** 含某关键词最多的会话排行(全局 GROUP BY talker)。 */
    fun getKeywordTopTalkers(keyword: String, limit: Int): List<Map<String, Any?>> {
        val kw = keyword.trim()
        if (kw.isEmpty()) return emptyList()
        val n = limit.coerceIn(1, 100)
        val sql = "SELECT talker, COUNT(*) AS c FROM message " +
            "WHERE content LIKE '%' || ? || '%' ESCAPE '\\' GROUP BY talker ORDER BY c DESC LIMIT $n"
        return try {
            timedQuery("getKeywordTopTalkers", sql) {
                val cursor = DbCapture.rawQueryOrThrow(sql, arrayOf(escapeLike(kw)))
                cursor.use { c ->
                    val out = ArrayList<Map<String, Any?>>()
                    while (c.moveToNext()) {
                        out.add(
                            linkedMapOf<String, Any?>(
                                "talker" to (c.getString(0) ?: ""),
                                "count" to c.getInt(1)
                            )
                        )
                    }
                    out
                }
            }
        } catch (e: Throwable) {
            Logger.w("WeChatMsgStats: getKeywordTopTalkers 失败: ${DbCapture.describe(e)}")
            emptyList()
        }
    }

    /** 正则搜索(SQLite 无 REGEXP,拉最近一批在内存过滤;talker 空 = 全局)。 */
    fun searchMessagesByRegex(talker: String, regex: String, limit: Int): List<MsgInfoBean> {
        val re = runCatching { Regex(regex) }.getOrElse {
            Logger.w("WeChatMsgStats: searchMessagesByRegex 正则非法: $it")
            return emptyList()
        }
        val pool = if (talker.isEmpty()) {
            queryBeans("searchMessagesByRegex", "1 = 1", emptyArray(), 1000)
        } else {
            queryBeans("searchMessagesByRegex", "talker = ?", arrayOf(talker), 1000)
        }
        return pool.filter { re.containsMatchIn(it.getContent()) }
            .take(limit.coerceIn(1, 500))
    }

    // ===== 上下文 / 首末条 =====

    /** 某条消息前后各 N 条(按 msgId 序,整体正序返回,含目标条本身)。 */
    fun getMessagesAround(
        talker: String, msgId: Long, before: Int, after: Int
    ): List<MsgInfoBean> {
        if (talker.isEmpty() || msgId <= 0) return emptyList()
        val b = before.coerceIn(0, 200)
        val a = after.coerceIn(0, 200)
        // queryBeans 的 limit 下限为 1,before=0 必须短路,否则会多带回前一条
        val beforeList = if (b == 0) emptyList() else queryBeans(
            "getMessagesAround.before", "talker = ? AND msgId < ?",
            arrayOf(talker, msgId.toString()), b, asc = false
        ).reversed()
        val selfAndAfter = queryBeans(
            "getMessagesAround.after", "talker = ? AND msgId >= ?",
            arrayOf(talker, msgId.toString()), a + 1, asc = true
        )
        return beforeList + selfAndAfter
    }

    fun getFirstMessage(talker: String): MsgInfoBean? =
        queryBeans("getFirstMessage", "talker = ?", arrayOf(talker), 1, asc = true)
            .firstOrNull()

    fun getFirstMessageTime(talker: String): Long =
        getFirstMessage(talker)?.getCreateTime() ?: 0L

    fun getLastMessageTime(talker: String): Long {
        if (talker.isEmpty()) return 0L
        return try {
            val cursor = DbCapture.rawQueryOrThrow(
                "SELECT MAX(createTime) FROM message WHERE talker = ?",
                arrayOf(talker)
            )
            cursor.use { c -> if (c.moveToFirst() && !c.isNull(0)) c.getLong(0) else 0L }
        } catch (e: Throwable) {
            Logger.w("WeChatMsgStats: getLastMessageTime 失败: ${DbCapture.describe(e)}")
            0L
        }
    }

    /** 全局最早 / 最新一条消息。 */
    fun getEarliestMessage(): MsgInfoBean? =
        queryBeans("getEarliestMessage", "1 = 1", emptyArray(), 1, asc = true).firstOrNull()

    fun getLatestMessageAll(): MsgInfoBean? =
        queryBeans("getLatestMessageAll", "1 = 1", emptyArray(), 1, asc = false).firstOrNull()

    /** 随机一条(ORDER BY RANDOM,大库慎用)。 */
    fun getRandomMessage(talker: String): MsgInfoBean? {
        if (talker.isEmpty()) return null
        val sql = "SELECT $MSG_COLUMNS FROM message WHERE talker = ? " +
            "ORDER BY RANDOM() LIMIT 1"
        return try {
            timedQuery("getRandomMessage", sql) {
                val cursor = DbCapture.rawQueryOrThrow(sql, arrayOf(talker))
                cursor.use { c -> readMsgBeans(c).firstOrNull() }
            }
        } catch (e: Throwable) {
            Logger.w("WeChatMsgStats: getRandomMessage 失败: ${DbCapture.describe(e)}")
            null
        }
    }

    /** 正文最长的一条。 */
    fun getLongestMessage(talker: String): MsgInfoBean? {
        if (talker.isEmpty()) return null
        val sql = "SELECT $MSG_COLUMNS FROM message WHERE talker = ? " +
            "ORDER BY LENGTH(content) DESC LIMIT 1"
        return try {
            timedQuery("getLongestMessage", sql) {
                val cursor = DbCapture.rawQueryOrThrow(sql, arrayOf(talker))
                cursor.use { c -> readMsgBeans(c).firstOrNull() }
            }
        } catch (e: Throwable) {
            Logger.w("WeChatMsgStats: getLongestMessage 失败: ${DbCapture.describe(e)}")
            null
        }
    }

    // ===== GROUP BY 统计 =====

    /** 最近 N 天(含今天)每天的消息数,零条日期也补齐。 */
    fun getMessageCountByDay(talker: String, days: Int): List<Map<String, Any?>> {
        if (talker.isEmpty() || days <= 0) return emptyList()
        val n = days.coerceAtMost(366)
        val since = startOfDay(-(n - 1))
        val sql = "SELECT strftime('%Y-%m-%d', createTime/1000, 'unixepoch', 'localtime') AS d, " +
            "COUNT(*) AS c FROM message WHERE talker = ? AND createTime >= ? " +
            "GROUP BY d ORDER BY d ASC"
        val counts = HashMap<String, Int>()
        try {
            timedQuery("getMessageCountByDay", sql) {
                val cursor = DbCapture.rawQueryOrThrow(
                    sql, arrayOf(talker, since.toString())
                )
                cursor.use { c ->
                    while (c.moveToNext()) counts[c.getString(0) ?: ""] = c.getInt(1)
                }
            }
        } catch (e: Throwable) {
            Logger.w("WeChatMsgStats: getMessageCountByDay 失败: ${DbCapture.describe(e)}")
            return emptyList()
        }
        val fmt = SimpleDateFormat("yyyy-MM-dd", Locale.US)
        val cal = Calendar.getInstance()
        cal.timeInMillis = since
        val out = ArrayList<Map<String, Any?>>()
        repeat(n) {
            val d = fmt.format(cal.time)
            out.add(linkedMapOf<String, Any?>("date" to d, "count" to (counts[d] ?: 0)))
            cal.add(Calendar.DAY_OF_YEAR, 1)
        }
        return out
    }

    /** 按月归档计数(全部历史,月份升序)。 */
    fun getMessageCountByMonth(talker: String): List<Map<String, Any?>> {
        if (talker.isEmpty()) return emptyList()
        val sql = "SELECT strftime('%Y-%m', createTime/1000, 'unixepoch', 'localtime') AS m, " +
            "COUNT(*) AS c FROM message WHERE talker = ? GROUP BY m ORDER BY m ASC"
        return groupCount(sql, arrayOf(talker), "month", "getMessageCountByMonth")
    }

    /** 24 小时分布(0..23 点各一行,补零)。 */
    fun getMessageCountByHour(talker: String): List<Map<String, Any?>> {
        if (talker.isEmpty()) return emptyList()
        val sql = "SELECT CAST(strftime('%H', createTime/1000, 'unixepoch', 'localtime') AS INTEGER) AS h, " +
            "COUNT(*) AS c FROM message WHERE talker = ? GROUP BY h"
        val counts = HashMap<Int, Int>()
        try {
            timedQuery("getMessageCountByHour", sql) {
                val cursor = DbCapture.rawQueryOrThrow(sql, arrayOf(talker))
                cursor.use { c -> while (c.moveToNext()) counts[c.getInt(0)] = c.getInt(1) }
            }
        } catch (e: Throwable) {
            Logger.w("WeChatMsgStats: getMessageCountByHour 失败: ${DbCapture.describe(e)}")
            return emptyList()
        }
        return (0..23).map {
            linkedMapOf<String, Any?>("hour" to it, "count" to (counts[it] ?: 0))
        }
    }

    private fun groupCount(
        sql: String, args: Array<String>, keyName: String, what: String
    ): List<Map<String, Any?>> {
        return try {
            timedQuery(what, sql) {
                val cursor = DbCapture.rawQueryOrThrow(sql, args)
                cursor.use { c ->
                    val out = ArrayList<Map<String, Any?>>()
                    while (c.moveToNext()) {
                        out.add(
                            linkedMapOf<String, Any?>(
                                keyName to (c.getString(0) ?: ""), "count" to c.getInt(1)
                            )
                        )
                    }
                    out
                }
            }
        } catch (e: Throwable) {
            Logger.w("WeChatMsgStats: $what 失败: ${DbCapture.describe(e)}")
            emptyList()
        }
    }

    fun countMessagesByHour(talker: String, hour: Int): Int {
        if (talker.isEmpty() || hour !in 0..23) return -1
        return countWhere(
            "countMessagesByHour",
            "talker = ? AND CAST(strftime('%H', createTime/1000, 'unixepoch', 'localtime') AS INTEGER) = ?",
            arrayOf(talker, hour.toString())
        )
    }

    fun getMessagesByHour(talker: String, hour: Int, limit: Int): List<MsgInfoBean> {
        if (talker.isEmpty() || hour !in 0..23) return emptyList()
        return queryBeans(
            "getMessagesByHour",
            "talker = ? AND CAST(strftime('%H', createTime/1000, 'unixepoch', 'localtime') AS INTEGER) = ?",
            arrayOf(talker, hour.toString()), limit
        )
    }

    /** 最活跃的小时(0..23);无消息返 -1。 */
    fun getBusiestHour(talker: String): Int {
        val dist = getMessageCountByHour(talker)
        if (dist.isEmpty()) return -1
        // getMessageCountByHour 对无消息的会话也返 24 行补零表:全 0 即无数据,按约定返 -1
        if (dist.none { ((it["count"] as? Number)?.toInt() ?: 0) > 0 }) return -1
        return dist.maxByOrNull { (it["count"] as? Number)?.toInt() ?: 0 }
            ?.get("hour") as? Int ?: -1
    }

    /** 消息量最大的会话排行。 */
    fun getTopTalkers(limit: Int): List<Map<String, Any?>> =
        topTalkers("", emptyArray(), limit, "getTopTalkers")

    fun getTopGroupTalkers(limit: Int): List<Map<String, Any?>> = topTalkers(
        "talker LIKE '%@chatroom' OR talker LIKE '%@im.chatroom'",
        emptyArray(), limit, "getTopGroupTalkers"
    )

    fun getTopPrivateTalkers(limit: Int): List<Map<String, Any?>> = topTalkers(
        "talker NOT LIKE '%@chatroom' AND talker NOT LIKE '%@im.chatroom'",
        emptyArray(), limit, "getTopPrivateTalkers"
    )

    private fun topTalkers(
        where: String, args: Array<String>, limit: Int, what: String
    ): List<Map<String, Any?>> {
        val n = limit.coerceIn(1, 100)
        val cond = if (where.isEmpty()) "1 = 1" else where
        val sql = "SELECT talker, COUNT(*) AS c FROM message WHERE $cond " +
            "GROUP BY talker ORDER BY c DESC LIMIT $n"
        return try {
            timedQuery(what, sql) {
                val cursor = DbCapture.rawQueryOrThrow(sql, args)
                cursor.use { c ->
                    val out = ArrayList<Map<String, Any?>>()
                    while (c.moveToNext()) {
                        out.add(
                            linkedMapOf<String, Any?>(
                                "talker" to (c.getString(0) ?: ""),
                                "count" to c.getInt(1)
                            )
                        )
                    }
                    out
                }
            }
        } catch (e: Throwable) {
            Logger.w("WeChatMsgStats: $what 失败: ${DbCapture.describe(e)}")
            emptyList()
        }
    }

    fun getMostActiveTalker(): String =
        getTopTalkers(1).firstOrNull()?.get("talker") as? String ?: ""

    // ===== 群发言统计(content 前缀 GROUP BY) =====

    private fun groupSpeakerRows(
        roomId: String, extraWhere: String, args: Array<String>, limit: Int, what: String
    ): List<Map<String, Any?>> {
        val n = limit.coerceIn(1, 2000)
        val sql = "SELECT substr(content, 1, instr(content, ':') - 1) AS sender, " +
            "COUNT(*) AS c FROM message WHERE talker = ? AND isSend = 0 " +
            "AND instr(content, ':') > 1 $extraWhere GROUP BY sender ORDER BY c DESC LIMIT $n"
        return try {
            timedQuery(what, sql) {
                val cursor = DbCapture.rawQueryOrThrow(sql, arrayOf(roomId, *args))
                cursor.use { c ->
                    val out = ArrayList<Map<String, Any?>>()
                    while (c.moveToNext()) {
                        val sender = c.getString(0) ?: ""
                        if (sender.isEmpty()) continue
                        out.add(
                            linkedMapOf<String, Any?>("wxid" to sender, "count" to c.getInt(1))
                        )
                    }
                    out
                }
            }
        } catch (e: Throwable) {
            Logger.w("WeChatMsgStats: $what 失败: ${DbCapture.describe(e)}")
            emptyList()
        }
    }

    /** 群发言排行(他人走前缀统计,自己单独计数后并入排序)。 */
    fun getGroupTopSpeakers(roomId: String, limit: Int): List<Map<String, Any?>> {
        if (roomId.isEmpty()) return emptyList()
        val rows = groupSpeakerRows(roomId, "", emptyArray(), 500, "getGroupTopSpeakers")
            .toMutableList()
        val myCount = countMyMessages(roomId)
        val me = SelfInfo.wxId
        if (myCount > 0 && me.isNotEmpty()) {
            rows.add(linkedMapOf<String, Any?>("wxid" to me, "count" to myCount))
        }
        return rows.sortedByDescending { (it["count"] as? Number)?.toInt() ?: 0 }
            .take(limit.coerceIn(1, 500))
    }

    fun getGroupMemberMessageCount(roomId: String, wxid: String): Int =
        countMessagesBySender(roomId, wxid)

    /** 近 N 天在群里发过言的不同成员数(含自己)。 */
    fun getGroupActiveMemberCount(roomId: String, days: Int): Int {
        if (roomId.isEmpty() || days <= 0) return -1
        val since = startOfDay(-(days - 1))
        val rows = groupSpeakerRows(
            roomId, "AND createTime >= ?", arrayOf(since.toString()), 2000,
            "getGroupActiveMemberCount"
        )
        var count = rows.size
        if (countWhere(
                "getGroupActiveMemberCount.self",
                "talker = ? AND isSend = 1 AND createTime >= ?",
                arrayOf(roomId, since.toString())
            ) > 0
        ) {
            count += 1
        }
        return count
    }

    /** 近 N 天没在群里发过言的成员(潜水名单;成员表减发言者集合)。 */
    fun getGroupSilentMembers(roomId: String, days: Int, limit: Int): List<String> {
        if (roomId.isEmpty() || days <= 0) return emptyList()
        val members = runCatching { WeChatContacts.getGroupMemberList(roomId) }
            .getOrDefault(emptyList())
        if (members.isEmpty()) return emptyList()
        val since = startOfDay(-(days - 1))
        val speakers = groupSpeakerRows(
            roomId, "AND createTime >= ?", arrayOf(since.toString()), 2000,
            "getGroupSilentMembers"
        ).mapNotNull { it["wxid"] as? String }.toHashSet()
        val selfSpoke = countWhere(
            "getGroupSilentMembers.self", "talker = ? AND isSend = 1 AND createTime >= ?",
            arrayOf(roomId, since.toString())
        ) > 0
        if (selfSpoke) SelfInfo.wxId.takeIf { it.isNotEmpty() }?.let { speakers.add(it) }
        return members.filter { it !in speakers }.take(limit.coerceIn(1, 1000))
    }

    // ===== 衍生指标 / 导出 =====

    /** 会话跨度天数(首条到末条,按自然日差;无消息返 -1)。 */
    fun getChatSpanDays(talker: String): Int {
        val first = getFirstMessageTime(talker)
        val last = getLastMessageTime(talker)
        if (first <= 0 || last <= 0) return -1
        val dayMs = 24L * 3600 * 1000
        return ((startOfDayTs(last) - startOfDayTs(first)) / dayMs).toInt()
    }

    private fun startOfDayTs(ms: Long): Long {
        val cal = Calendar.getInstance()
        cal.timeInMillis = ms
        cal.set(Calendar.HOUR_OF_DAY, 0)
        cal.set(Calendar.MINUTE, 0)
        cal.set(Calendar.SECOND, 0)
        cal.set(Calendar.MILLISECOND, 0)
        return cal.timeInMillis
    }

    /** 日均消息数(总数 / 跨度天数,跨度 0 天按 1 天算);无消息返 -1。 */
    fun getAvgMessagesPerDay(talker: String): Double {
        val span = getChatSpanDays(talker)
        if (span < 0) return -1.0
        val total = WeChatMsgQuery.countMessages(talker)
        if (total < 0) return -1.0
        return total.toDouble() / maxOf(span, 1)
    }

    /** 把最近 N 条消息导出成纯文本(正序,每行 "[时间] 发送者: 正文")。 */
    fun exportMessagesText(talker: String, limit: Int): String {
        if (talker.isEmpty()) return ""
        val beans = queryBeans(
            "exportMessagesText", "talker = ?", arrayOf(talker),
            limit.coerceIn(1, 2000), asc = false, cap = 2000
        ).reversed()
        val fmt = SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.US)
        val sb = StringBuilder()
        for (b in beans) {
            sb.append('[').append(fmt.format(b.getCreateTime())).append("] ")
                .append(b.getSendTalker()).append(": ")
                .append(b.getContent().replace("\n", " ")).append('\n')
        }
        return sb.toString()
    }

    /** message 表查询结果 → MsgInfoBean 列表(映射口径同 WeChatMsgQuery)。 */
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
        check(iMsgId >= 0 && iType >= 0 && iTalker >= 0) {
            "message 查询结果缺关键列 msgId=$iMsgId type=$iType talker=$iTalker"
        }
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
}
