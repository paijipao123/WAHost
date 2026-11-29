package simple.hook.webox.core

import android.content.ContentValues
import android.database.Cursor
import me.hd.wauxv.data.bean.MsgInfoBean

/**
 * 消息只读统计/检索(第十批):全部在 message 表上跑只读 SQL,
 * 句柄与失败口径同 [WeChatContacts](DbCapture 存储层句柄 +
 * timedQuery 慢查询日志 + 失败打真实异常后返回空/0)。
 *
 * 列口径同 WeChatContacts.queryHistoryMsg(msgId/msgSvrId/type/
 * isSend/createTime/talker/content/imgPath/lvbuffer),行映射成
 * MsgInfoBean 的方式也与它一致(ContentValues → MsgInfoModel)。
 * 类型常量按微信通行口径:1 文本 / 3 图片 / 34 语音 / 43 视频 /
 * 10000 系统消息。
 */
object WeChatMsgQuery {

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
                    "WeChatMsgQuery: 慢查询 ${ms}ms [$what] SQL: " +
                        sql.replace(Regex("\\s+"), " ").trim().take(160)
                )
            }
        }
    }

    /** 计数查询共用:失败返回 -1(与「查到 0 条」区分)。 */
    private fun countWhere(what: String, where: String, args: Array<String>): Int {
        val sql = "SELECT COUNT(*) FROM message WHERE $where"
        return try {
            timedQuery(what, sql) {
                val cursor = DbCapture.rawQueryOrThrow(sql, args)
                cursor.use { c -> if (c.moveToFirst()) c.getInt(0) else 0 }
            }
        } catch (e: Throwable) {
            Logger.w("WeChatMsgQuery: $what 查询失败: ${DbCapture.describe(e)}")
            -1
        }
    }

    /** 某个会话的消息总数。 */
    fun countMessages(talker: String): Int {
        if (talker.isEmpty()) return -1
        return countWhere("countMessages", "talker = ?", arrayOf(talker))
    }

    /** 全部消息总数(整表计数,大库上可能慢,有慢查询日志兜底)。 */
    fun countAllMessages(): Int = countWhere("countAllMessages", "1 = 1", emptyArray())

    /** 某会话中指定类型的消息数。 */
    fun countMessagesByType(talker: String, type: Int): Int {
        if (talker.isEmpty()) return -1
        return countWhere(
            "countMessagesByType", "talker = ? AND type = ?",
            arrayOf(talker, type.toString())
        )
    }

    /** 今天(本地时区零点起)的全部消息数。 */
    fun countMessagesToday(): Int {
        val cal = java.util.Calendar.getInstance()
        cal.set(java.util.Calendar.HOUR_OF_DAY, 0)
        cal.set(java.util.Calendar.MINUTE, 0)
        cal.set(java.util.Calendar.SECOND, 0)
        cal.set(java.util.Calendar.MILLISECOND, 0)
        return countWhere(
            "countMessagesToday", "createTime >= ?",
            arrayOf(cal.timeInMillis.toString())
        )
    }

    /** 行查询共用:附加 WHERE + 参数,按 createTime 倒序取 limit 条。 */
    private fun queryBeans(
        what: String,
        where: String,
        args: Array<String>,
        limit: Int
    ): List<MsgInfoBean> {
        val n = limit.coerceIn(1, 500)
        val sql = "SELECT $MSG_COLUMNS FROM message WHERE $where " +
            "ORDER BY createTime DESC LIMIT $n"
        return try {
            timedQuery(what, sql) {
                val cursor = DbCapture.rawQueryOrThrow(sql, args)
                cursor.use { c -> readMsgBeans(c) }
            }
        } catch (e: Throwable) {
            Logger.w("WeChatMsgQuery: $what 查询失败: ${DbCapture.describe(e)}")
            emptyList()
        }
    }

    /** 全局关键词搜索(content LIKE,跨会话)。 */
    fun searchMessages(keyword: String, limit: Int): List<MsgInfoBean> {
        val kw = keyword.trim()
        if (kw.isEmpty()) return emptyList()
        return queryBeans(
            "searchMessages", "content LIKE '%' || ? || '%'", arrayOf(kw), limit
        )
    }

    /** 会话内关键词搜索。 */
    fun searchMessagesInTalker(talker: String, keyword: String, limit: Int): List<MsgInfoBean> {
        val kw = keyword.trim()
        if (talker.isEmpty() || kw.isEmpty()) return emptyList()
        return queryBeans(
            "searchMessagesInTalker",
            "talker = ? AND content LIKE '%' || ? || '%'",
            arrayOf(talker, kw), limit
        )
    }

    /** 某会话中指定类型的消息(倒序)。 */
    fun getMessagesByType(talker: String, type: Int, limit: Int): List<MsgInfoBean> {
        if (talker.isEmpty()) return emptyList()
        return queryBeans(
            "getMessagesByType", "talker = ? AND type = ?",
            arrayOf(talker, type.toString()), limit
        )
    }

    /** 某会话在时间段 [startMs, endMs] 内的消息(毫秒,倒序;端点 <=0 视为不限)。 */
    fun getMessagesBetween(
        talker: String,
        startMs: Long,
        endMs: Long,
        limit: Int
    ): List<MsgInfoBean> {
        if (talker.isEmpty()) return emptyList()
        val conds = StringBuilder("talker = ?")
        val args = ArrayList<String>()
        args.add(talker)
        if (startMs > 0) {
            conds.append(" AND createTime >= ?")
            args.add(startMs.toString())
        }
        if (endMs > 0) {
            conds.append(" AND createTime <= ?")
            args.add(endMs.toString())
        }
        return queryBeans("getMessagesBetween", conds.toString(), args.toTypedArray(), limit)
    }

    /** 某会话最新一条消息;无消息/失败返回 null。 */
    fun getLatestMessage(talker: String): MsgInfoBean? {
        if (talker.isEmpty()) return null
        return queryBeans("getLatestMessage", "talker = ?", arrayOf(talker), 1).firstOrNull()
    }

    /** 某会话中 msgId 之后的消息(分页/增量拉取用,按 createTime 正序)。 */
    fun getMessagesAfter(talker: String, msgId: Long, limit: Int): List<MsgInfoBean> {
        if (talker.isEmpty()) return emptyList()
        val n = limit.coerceIn(1, 500)
        val sql = "SELECT $MSG_COLUMNS FROM message WHERE talker = ? AND msgId > ? " +
            "ORDER BY createTime ASC LIMIT $n"
        return try {
            timedQuery("getMessagesAfter", sql) {
                val cursor = DbCapture.rawQueryOrThrow(sql, arrayOf(talker, msgId.toString()))
                cursor.use { c -> readMsgBeans(c) }
            }
        } catch (e: Throwable) {
            Logger.w("WeChatMsgQuery: getMessagesAfter 查询失败: ${DbCapture.describe(e)}")
            emptyList()
        }
    }

    /** 图片消息列表(type=3)。 */
    fun getImageMessages(talker: String, limit: Int): List<MsgInfoBean> =
        getMessagesByType(talker, 3, limit)

    /** 视频消息列表(type=43)。 */
    fun getVideoMessages(talker: String, limit: Int): List<MsgInfoBean> =
        getMessagesByType(talker, 43, limit)

    /** 语音消息列表(type=34)。 */
    fun getVoiceMessages(talker: String, limit: Int): List<MsgInfoBean> =
        getMessagesByType(talker, 34, limit)

    /** 系统消息列表(type=10000,如撤回提示/入群提示)。 */
    fun getSystemMessages(talker: String, limit: Int): List<MsgInfoBean> =
        getMessagesByType(talker, 10000, limit)

    /** 一条消息的 imgPath 列(图片/视频消息的本地文件相对路径);查不到返回空串。 */
    fun getMsgImgPath(msgId: Long): String {
        if (msgId <= 0) return ""
        val sql = "SELECT imgPath FROM message WHERE msgId = ? LIMIT 1"
        return try {
            timedQuery("getMsgImgPath", sql) {
                val cursor = DbCapture.rawQueryOrThrow(sql, arrayOf(msgId.toString()))
                cursor.use { c ->
                    if (!c.moveToFirst()) "" else (c.getString(0) ?: "")
                }
            }
        } catch (e: Throwable) {
            Logger.w("WeChatMsgQuery: getMsgImgPath 查询失败 msgId=$msgId: ${DbCapture.describe(e)}")
            ""
        }
    }

    /** message 表查询结果 → MsgInfoBean 列表(映射口径同 WeChatContacts.readMsgBeans)。 */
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
                    runCatching { c.getBlob(iLv) }.getOrNull()
                        ?.let { put("lvbuffer", it) }
                }
            }
            out.add(MsgInfoBean(MsgInfoModel.fromContentValues(values)))
        }
        return out
    }

    private fun str(c: Cursor, index: Int): String =
        if (index < 0) "" else (runCatching { c.getString(index) }.getOrNull() ?: "")
}
