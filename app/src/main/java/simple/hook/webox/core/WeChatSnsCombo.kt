package simple.hook.webox.core

import android.database.Cursor

/**
 * 朋友圈查询排列组合(第十四批):第十三批 WeChatSnsExt 已给单维度
 * (作者 / 类型 / 关键词 / 时间各自为政),本文件补两两组合、评论
 * (SnsComment)按 commentSvrId 的字段矩阵、我发出/收到的互动
 * 排行,以及第十二批缓存侧的组合查询。
 *
 * 口径:SNS 独立库只读查询(DbCapture.snsRawQueryOrThrow);
 * 内容类型/正文走 WeChatSnsMedia.parseTimeline 解 TimeLineObject;
 * SnsComment 列名候选与 WeChatSnsExt.readCommentRows 完全一致
 * (commentSvrID / type / userName 候选 / createTime / curActionBuf);
 * type 1 = 点赞、2 = 评论(同 WeChatSnsExt)。时间一律秒(SnsInfo
 * .createTime 单位),limit 恒在末位。计数失败返 -1,列表失败返空。
 */
object WeChatSnsCombo {

    private const val TYPE_LIKE = 1
    private const val TYPE_COMMENT = 2

    private const val SNS_COLUMNS = "snsId, userName, createTime, type, sourceType, content"

    // ===== 基础件 =====

    private fun snsCount(what: String, where: String, args: Array<String>): Int {
        val sql = "SELECT COUNT(*) FROM SnsInfo WHERE $where"
        return try {
            val cursor = DbCapture.snsRawQueryOrThrow(sql, args)
            cursor.use { c -> if (c.moveToFirst()) c.getInt(0) else 0 }
        } catch (e: Throwable) {
            Logger.w("WeChatSnsCombo: $what 查询失败: ${DbCapture.describe(e)}")
            -1
        }
    }

    /** 查 (snsId, content 字节) 对:按解析维度过滤时用。 */
    private fun snsBytes(
        what: String, where: String, args: Array<String>, scanLimit: Int
    ): List<Pair<Long, ByteArray>> {
        val sql = "SELECT snsId, content FROM SnsInfo WHERE $where " +
            "ORDER BY createTime DESC LIMIT ${scanLimit.coerceIn(1, 100000)}"
        return try {
            val cursor = DbCapture.snsRawQueryOrThrow(sql, args)
            cursor.use { c ->
                val out = ArrayList<Pair<Long, ByteArray>>()
                val iId = c.getColumnIndex("snsId")
                val iContent = c.getColumnIndex("content")
                while (c.moveToNext()) {
                    val id = if (iId >= 0) c.getLong(iId) else 0L
                    val bytes = if (iContent >= 0) {
                        runCatching { c.getBlob(iContent) }.getOrNull()
                    } else null
                    if (id != 0L && bytes != null) out.add(id to bytes)
                }
                out
            }
        } catch (e: Throwable) {
            Logger.w("WeChatSnsCombo: $what 查询失败: ${DbCapture.describe(e)}")
            emptyList()
        }
    }

    /** 把 (snsId, bytes) 解析成与 WeChatSnsQuery 行口径一致的 Map 并附解析字段。 */
    private fun parsedRow(snsId: Long, bytes: ByteArray): Map<String, Any?>? {
        val parsed = WeChatSnsMedia.parseTimeline(bytes) ?: return null
        val row = WeChatSnsQuery.getSnsById(snsId) ?: LinkedHashMap<String, Any?>().apply {
            put("snsId", snsId)
            put("userName", parsed["userName"])
            put("createTime", parsed["createTime"])
        }
        val out = LinkedHashMap(row)
        out["text"] = parsed["text"]
        out["title"] = parsed["title"]
        out["contentType"] = parsed["contentType"]
        out["mediaCount"] = parsed["mediaCount"]
        return out
    }

    /** 计数专用:全量扫描数命中,不受列表版 500 条出参上限与 1000 条扫描窗截断。 */
    private fun countParsed(
        what: String,
        where: String,
        args: Array<String>,
        keep: (Map<String, Any?>) -> Boolean
    ): Int {
        var n = 0
        for ((id, bytes) in snsBytes(what, where, args, 100000)) {
            val row = parsedRow(id, bytes) ?: continue
            if (keep(row)) n++
        }
        return n
    }

    private fun filterParsed(
        what: String,
        where: String,
        args: Array<String>,
        scanLimit: Int,
        limit: Int,
        keep: (Map<String, Any?>) -> Boolean
    ): List<Map<String, Any?>> {
        val out = ArrayList<Map<String, Any?>>()
        for ((id, bytes) in snsBytes(what, where, args, scanLimit)) {
            val row = parsedRow(id, bytes) ?: continue
            if (keep(row)) {
                out.add(row)
                if (out.size >= limit.coerceIn(1, 500)) break
            }
        }
        return out
    }

    private fun str(c: Cursor, index: Int): String =
        if (index < 0) "" else (runCatching { c.getString(index) }.getOrNull() ?: "")

    // ===== 作者 × 类型 / 作者 × 时间 / 关键词组合 =====

    fun getSnsByUserAndType(
        userName: String, contentType: Int, limit: Int
    ): List<Map<String, Any?>> {
        if (userName.isEmpty()) return emptyList()
        return filterParsed(
            "getSnsByUserAndType", "userName = ? AND snsId != 0",
            arrayOf(userName), 1000, limit
        ) { (it["contentType"] as? Number)?.toInt() == contentType }
    }

    fun countSnsByUserAndType(userName: String, contentType: Int): Int {
        if (userName.isEmpty()) return -1
        // 不能拿列表版 .size 当计数:列表版出参封顶 500、扫描窗只有
        // 1000 条,帖子一多计数恒为假数。走全量扫描计数。
        return countParsed(
            "countSnsByUserAndType", "userName = ? AND snsId != 0", arrayOf(userName)
        ) { (it["contentType"] as? Number)?.toInt() == contentType }
    }

    fun getSnsByUserSince(
        userName: String, sinceSec: Long, limit: Int
    ): List<Map<String, Any?>> {
        if (userName.isEmpty()) return emptyList()
        val n = limit.coerceIn(1, 200)
        val sql = "SELECT $SNS_COLUMNS FROM SnsInfo WHERE userName = ? AND snsId != 0 " +
            "AND createTime > ? ORDER BY createTime DESC LIMIT $n"
        return snsRows("getSnsByUserSince", sql, arrayOf(userName, sinceSec.toString()))
    }

    fun getSnsByUserBetween(
        userName: String, startSec: Long, endSec: Long, limit: Int
    ): List<Map<String, Any?>> {
        if (userName.isEmpty()) return emptyList()
        val n = limit.coerceIn(1, 200)
        val sql = "SELECT $SNS_COLUMNS FROM SnsInfo WHERE userName = ? AND snsId != 0 " +
            "AND createTime >= ? AND createTime < ? ORDER BY createTime DESC LIMIT $n"
        return snsRows(
            "getSnsByUserBetween", sql,
            arrayOf(userName, startSec.toString(), endSec.toString())
        )
    }

    fun countSnsByUserBetween(userName: String, startSec: Long, endSec: Long): Int {
        if (userName.isEmpty()) return -1
        return snsCount(
            "countSnsByUserBetween",
            "userName = ? AND snsId != 0 AND createTime >= ? AND createTime < ?",
            arrayOf(userName, startSec.toString(), endSec.toString())
        )
    }

    fun searchSnsByUserAndKeyword(
        userName: String, keyword: String, limit: Int
    ): List<Map<String, Any?>> {
        if (userName.isEmpty() || keyword.isEmpty()) return emptyList()
        return filterParsed(
            "searchSnsByUserAndKeyword", "userName = ? AND snsId != 0",
            arrayOf(userName), 1000, limit
        ) {
            // 与 Ext 版同口径:不分大小写,正文+标题双搜
            val text = it["text"] as? String ?: ""
            val title = it["title"] as? String ?: ""
            text.contains(keyword, ignoreCase = true) ||
                title.contains(keyword, ignoreCase = true)
        }
    }

    fun searchSnsByKeywordAndType(
        keyword: String, contentType: Int, limit: Int
    ): List<Map<String, Any?>> {
        if (keyword.isEmpty()) return emptyList()
        return filterParsed(
            "searchSnsByKeywordAndType", "snsId != 0", emptyArray(), 1000, limit
        ) {
            val text = it["text"] as? String ?: ""
            val title = it["title"] as? String ?: ""
            (it["contentType"] as? Number)?.toInt() == contentType &&
                (text.contains(keyword, ignoreCase = true) ||
                    title.contains(keyword, ignoreCase = true))
        }
    }

    // ===== 类型 × 时间 / 类型计数 / 游标翻页 =====

    fun countSnsByContentType(contentType: Int): Int {
        var n = 0
        for ((_, bytes) in snsBytes("countSnsByContentType", "snsId != 0", emptyArray(), 100000)) {
            val parsed = WeChatSnsMedia.parseTimeline(bytes) ?: continue
            if ((parsed["contentType"] as? Number)?.toInt() == contentType) n++
        }
        return n
    }

    fun getSnsByTypeBetween(
        contentType: Int, startSec: Long, endSec: Long, limit: Int
    ): List<Map<String, Any?>> =
        filterParsed(
            "getSnsByTypeBetween",
            "snsId != 0 AND createTime >= ? AND createTime < ?",
            arrayOf(startSec.toString(), endSec.toString()), 1000, limit
        ) { (it["contentType"] as? Number)?.toInt() == contentType }

    /** 游标翻页:比 beforeSec 更旧的一页(配合 getSnsList/getSnsSince 正序翻)。 */
    fun getSnsListBefore(beforeSec: Long, limit: Int): List<Map<String, Any?>> {
        val n = limit.coerceIn(1, 200)
        val sql = "SELECT $SNS_COLUMNS FROM SnsInfo WHERE snsId != 0 AND createTime < ? " +
            "ORDER BY createTime DESC LIMIT $n"
        return snsRows("getSnsListBefore", sql, arrayOf(beforeSec.toString()))
    }

    fun getSnsByUserBefore(
        userName: String, beforeSec: Long, limit: Int
    ): List<Map<String, Any?>> {
        if (userName.isEmpty()) return emptyList()
        val n = limit.coerceIn(1, 200)
        val sql = "SELECT $SNS_COLUMNS FROM SnsInfo WHERE userName = ? AND snsId != 0 " +
            "AND createTime < ? ORDER BY createTime DESC LIMIT $n"
        return snsRows(
            "getSnsByUserBefore", sql, arrayOf(userName, beforeSec.toString())
        )
    }

    private fun snsRows(
        what: String, sql: String, args: Array<String>
    ): List<Map<String, Any?>> {
        return try {
            val cursor = DbCapture.snsRawQueryOrThrow(sql, args)
            cursor.use { c -> DbCapture.cursorToMaps(c, 1000) }
        } catch (e: Throwable) {
            Logger.w("WeChatSnsCombo: $what 查询失败: ${DbCapture.describe(e)}")
            emptyList()
        }
    }

    // ===== 我发出的互动 / 我收到的互动排行 =====
    // 作者列名在不同版本上不稳定(WeChatSnsExt.readCommentRows 用候选
    // 列名兼容),故按作者过滤一律走「扫描最近行 + 内存过滤」,不把
    // 作者列名写进 SQL。扫描上限 5000 行,计数口径即最近 5000 行内。

    private fun scanCommentRows(type: Int?, scanLimit: Int): List<Map<String, Any?>> {
        val where = if (type != null) "WHERE type = ${type}" else ""
        val sql = "SELECT * FROM SnsComment $where ORDER BY rowid DESC " +
            "LIMIT ${scanLimit.coerceIn(1, 5000)}"
        return try {
            val cursor = DbCapture.snsRawQueryOrThrow(sql, emptyArray())
            cursor.use { c -> readCommentRows(c) }
        } catch (e: Throwable) {
            Logger.w("WeChatSnsCombo: scanCommentRows 失败: ${DbCapture.describe(e)}")
            emptyList()
        }
    }

    private fun myCommentRows(type: Int, limit: Int): List<Map<String, Any?>> {
        val me = SelfInfo.wxId
        if (me.isEmpty()) return emptyList()
        return scanCommentRows(type, 5000)
            .filter { it["userName"] == me }
            .take(limit.coerceIn(1, 1000))
    }

    /** 我评论过的朋友圈互动行(含被评论帖的 snsId 与评论文本)。 */
    fun getMySnsComments(limit: Int): List<Map<String, Any?>> = myCommentRows(TYPE_COMMENT, limit)

    fun countMySnsComments(): Int {
        val me = SelfInfo.wxId
        if (me.isEmpty()) return -1
        return scanCommentRows(TYPE_COMMENT, 5000).count { it["userName"] == me }
    }

    /** 我点过赞的互动行。 */
    fun getMySnsLikesGiven(limit: Int): List<Map<String, Any?>> = myCommentRows(TYPE_LIKE, limit)

    /** 我点过赞的帖子全行(经互动行反查 SnsInfo)。 */
    fun getMyLikedSnsList(limit: Int): List<Map<String, Any?>> {
        val ids = myCommentRows(TYPE_LIKE, 1000).mapNotNull {
            (it["snsId"] as? Number)?.toLong()
        }.distinct()
        val out = ArrayList<Map<String, Any?>>()
        for (id in ids) {
            WeChatSnsQuery.getSnsById(id)?.let { out.add(it) }
            if (out.size >= limit.coerceIn(1, 500)) break
        }
        return out
    }

    /** 我的帖子上的全部互动行(JOIN 只用 snsID 关联,不碰作者列名)。 */
    private fun commentRowsOnMyPosts(type: Int, scanLimit: Int): List<Map<String, Any?>> {
        val me = SelfInfo.wxId
        if (me.isEmpty()) return emptyList()
        val sql = "SELECT c.* FROM SnsComment c JOIN SnsInfo i ON c.snsID = i.snsId " +
            "WHERE i.userName = ? AND c.type = ? ORDER BY c.rowid DESC " +
            "LIMIT ${scanLimit.coerceIn(1, 5000)}"
        return try {
            val cursor = DbCapture.snsRawQueryOrThrow(sql, arrayOf(me, type.toString()))
            cursor.use { c -> readCommentRows(c) }
        } catch (e: Throwable) {
            Logger.w("WeChatSnsCombo: commentRowsOnMyPosts 失败: ${DbCapture.describe(e)}")
            emptyList()
        }
    }

    /** 在我的帖子上互动最多的人排行(type 分开:点赞榜 / 评论榜)。 */
    private fun topInteractorsOfMe(type: Int, limit: Int): List<Map<String, Any?>> {
        val me = SelfInfo.wxId
        if (me.isEmpty()) return emptyList()
        val counts = HashMap<String, Int>()
        commentRowsOnMyPosts(type, 5000).forEach { r ->
            val u = r["userName"] as? String ?: return@forEach
            if (u.isNotEmpty() && u != me) counts[u] = (counts[u] ?: 0) + 1
        }
        return counts.entries.sortedByDescending { it.value }
            .take(limit.coerceIn(1, 500))
            .map { linkedMapOf<String, Any?>("userName" to it.key, "count" to it.value) }
    }

    fun getTopLikersOfMe(limit: Int): List<Map<String, Any?>> =
        topInteractorsOfMe(TYPE_LIKE, limit)

    fun getTopCommentersOfMe(limit: Int): List<Map<String, Any?>> =
        topInteractorsOfMe(TYPE_COMMENT, limit)

    /** 某人给我的帖子点过的赞数(与 getLikesGivenTo 对偶:方向相反)。 */
    fun getLikesReceivedFrom(userName: String): Int {
        val me = SelfInfo.wxId
        if (me.isEmpty() || userName.isEmpty()) return -1
        return commentRowsOnMyPosts(TYPE_LIKE, 5000).count { it["userName"] == userName }
    }

    /** 某人在全部帖子下的评论行(JOIN 版,按帖作者过滤;作者列内存比对)。 */
    private fun commentRowsOnPostsOf(author: String, type: Int): List<Map<String, Any?>> {
        val sql = "SELECT c.* FROM SnsComment c JOIN SnsInfo i ON c.snsID = i.snsId " +
            "WHERE i.userName = ? AND c.type = ? ORDER BY c.rowid DESC LIMIT 5000"
        return try {
            val cursor = DbCapture.snsRawQueryOrThrow(sql, arrayOf(author, type.toString()))
            cursor.use { c -> readCommentRows(c) }
        } catch (e: Throwable) {
            Logger.w("WeChatSnsCombo: commentRowsOnPostsOf 失败: ${DbCapture.describe(e)}")
            emptyList()
        }
    }

    /** 我与某人的评论往来总数(他评我的 + 我评他的)。 */
    fun getCommentCountWith(userName: String): Int {
        val me = SelfInfo.wxId
        if (me.isEmpty() || userName.isEmpty()) return -1
        val a = commentRowsOnMyPosts(TYPE_COMMENT, 5000).count { it["userName"] == userName }
        // userName 是自己时 a、b 是同一集合(我评自己的帖),加两遍会翻倍
        if (userName == me) return a
        val b = commentRowsOnPostsOf(userName, TYPE_COMMENT).count { it["userName"] == me }
        return a + b
    }

    /** 我收到的评论行列表(别人评我的帖子)。 */
    fun getSnsCommentsReceivedList(limit: Int): List<Map<String, Any?>> =
        receivedRows(TYPE_COMMENT, limit)

    /** 我收到的点赞行列表。 */
    fun getSnsLikesReceivedList(limit: Int): List<Map<String, Any?>> =
        receivedRows(TYPE_LIKE, limit)

    private fun receivedRows(type: Int, limit: Int): List<Map<String, Any?>> {
        val me = SelfInfo.wxId
        if (me.isEmpty()) return emptyList()
        val n = limit.coerceIn(1, 1000)
        val sql = "SELECT c.* FROM SnsComment c JOIN SnsInfo i ON c.snsID = i.snsId " +
            "WHERE i.userName = ? AND c.type = ? ORDER BY c.rowid DESC LIMIT $n"
        return try {
            val cursor = DbCapture.snsRawQueryOrThrow(sql, arrayOf(me, type.toString()))
            cursor.use { c -> readCommentRows(c) }
        } catch (e: Throwable) {
            Logger.w("WeChatSnsCombo: receivedRows 失败: ${DbCapture.describe(e)}")
            emptyList()
        }
    }

    // ===== 评论字段矩阵(按 commentSvrId) =====

    private fun commentRowBySvr(commentSvrId: Long): Map<String, Any?>? {
        if (commentSvrId == 0L) return null
        val sql = "SELECT * FROM SnsComment WHERE commentSvrID = ? LIMIT 1"
        return try {
            val cursor = DbCapture.snsRawQueryOrThrow(sql, arrayOf(commentSvrId.toString()))
            cursor.use { c -> readCommentRows(c).firstOrNull() }
        } catch (e: Throwable) {
            Logger.w("WeChatSnsCombo: commentRowBySvr 失败: ${DbCapture.describe(e)}")
            null
        }
    }

    /** 读 SnsComment 行并统一成 Map(列名候选同 WeChatSnsExt)。 */
    private fun readCommentRows(c: Cursor): List<Map<String, Any?>> {
        val names = (0 until c.columnCount).map { i ->
            runCatching { c.getColumnName(i) }.getOrNull() ?: ""
        }
        fun col(vararg candidates: String): Int {
            for (cand in candidates) {
                val idx = names.indexOfFirst { it.equals(cand, ignoreCase = true) }
                if (idx >= 0) return idx
            }
            return -1
        }
        val iSvr = col("commentSvrID", "commentSvrId")
        val iSns = col("snsID", "snsId")
        val iType = col("type")
        val iUser = col("userName", "fromUser", "username", "talker", "opUser")
        val iTime = col("createTime")
        val iBuf = col("curActionBuf")
        val out = ArrayList<Map<String, Any?>>()
        while (c.moveToNext()) {
            val buf = if (iBuf >= 0) runCatching { c.getBlob(iBuf) }.getOrNull() else null
            val m = LinkedHashMap<String, Any?>()
            m["commentSvrId"] = if (iSvr >= 0) {
                runCatching { c.getLong(iSvr) }.getOrDefault(0L)
            } else 0L
            m["snsId"] = if (iSns >= 0) {
                runCatching { c.getLong(iSns) }.getOrDefault(0L)
            } else 0L
            m["type"] = if (iType >= 0) runCatching { c.getInt(iType) }.getOrDefault(0) else 0
            m["userName"] = if (iUser >= 0) str(c, iUser) else ""
            m["createTime"] = if (iTime >= 0) {
                runCatching { c.getLong(iTime) }.getOrDefault(0L)
            } else 0L
            m["contentText"] = WeChatSnsMedia.parseCommentText(buf)
            out.add(m)
        }
        return out
    }

    fun getSnsCommentMapById(commentSvrId: Long): Map<String, Any?>? =
        commentRowBySvr(commentSvrId)

    fun getSnsCommentFieldById(commentSvrId: Long, field: String): Any? =
        commentRowBySvr(commentSvrId)?.get(field)

    fun getSnsCommentTextById(commentSvrId: Long): String =
        commentRowBySvr(commentSvrId)?.get("contentText") as? String ?: ""

    fun getSnsCommentAuthorById(commentSvrId: Long): String =
        commentRowBySvr(commentSvrId)?.get("userName") as? String ?: ""

    fun getSnsCommentTimeById(commentSvrId: Long): Long =
        (commentRowBySvr(commentSvrId)?.get("createTime") as? Number)?.toLong() ?: 0L

    fun getSnsCommentTypeById(commentSvrId: Long): Int =
        (commentRowBySvr(commentSvrId)?.get("type") as? Number)?.toInt() ?: 0

    fun getSnsCommentSnsIdById(commentSvrId: Long): Long =
        (commentRowBySvr(commentSvrId)?.get("snsId") as? Number)?.toLong() ?: 0L

    fun isSnsCommentLikeById(commentSvrId: Long): Boolean =
        getSnsCommentTypeById(commentSvrId) == TYPE_LIKE

    /** 某条帖子的评论文本纯列表(只要文本,不要行结构)。 */
    fun getSnsCommentTextList(snsId: Long, limit: Int): List<String> {
        if (snsId == 0L) return emptyList()
        val n = limit.coerceIn(1, 1000)
        val sql = "SELECT * FROM SnsComment WHERE snsID = ? AND type = ? " +
            "ORDER BY rowid DESC LIMIT $n"
        return try {
            val cursor = DbCapture.snsRawQueryOrThrow(
                sql, arrayOf(snsId.toString(), TYPE_COMMENT.toString())
            )
            cursor.use { c ->
                readCommentRows(c).mapNotNull {
                    (it["contentText"] as? String)?.takeIf { t -> t.isNotEmpty() }
                }
            }
        } catch (e: Throwable) {
            Logger.w("WeChatSnsCombo: getSnsCommentTextList 失败: ${DbCapture.describe(e)}")
            emptyList()
        }
    }

    /** 某人在全部帖子下的评论行(跨帖;扫描最近 5000 行内存过滤)。 */
    fun getCommentsByUserGlobal(userName: String, limit: Int): List<Map<String, Any?>> {
        if (userName.isEmpty()) return emptyList()
        return scanCommentRows(TYPE_COMMENT, 5000)
            .filter { it["userName"] == userName }
            .take(limit.coerceIn(1, 1000))
    }

    fun countCommentsByUserGlobal(userName: String): Int {
        if (userName.isEmpty()) return -1
        return scanCommentRows(TYPE_COMMENT, 5000).count { it["userName"] == userName }
    }

    // ===== 作者排行 / 媒体聚合 / 导出 =====

    /** 发帖量作者排行(本地库口径)。 */
    fun getSnsAuthorRanking(limit: Int): List<Map<String, Any?>> {
        val sql = "SELECT userName AS u, COUNT(*) AS n FROM SnsInfo WHERE snsId != 0 " +
            "AND userName != '' GROUP BY userName ORDER BY n DESC " +
            "LIMIT ${limit.coerceIn(1, 500)}"
        return try {
            val cursor = DbCapture.snsRawQueryOrThrow(sql, emptyArray())
            cursor.use { c ->
                val out = ArrayList<Map<String, Any?>>()
                val iU = c.getColumnIndex("u")
                val iN = c.getColumnIndex("n")
                while (c.moveToNext()) {
                    out.add(
                        linkedMapOf<String, Any?>(
                            "userName" to str(c, iU),
                            "count" to (if (iN >= 0) c.getInt(iN) else 0)
                        )
                    )
                }
                out
            }
        } catch (e: Throwable) {
            Logger.w("WeChatSnsCombo: getSnsAuthorRanking 失败: ${DbCapture.describe(e)}")
            emptyList()
        }
    }

    /** 某人全部帖子的媒体 url 扁平列表。 */
    fun getSnsMediaUrlsByUser(userName: String, limit: Int): List<String> {
        if (userName.isEmpty()) return emptyList()
        val out = ArrayList<String>()
        for ((id, _) in snsBytes(
            "getSnsMediaUrlsByUser", "userName = ? AND snsId != 0",
            arrayOf(userName), 500
        )) {
            out.addAll(runCatching { WeChatSnsExt.snsMediaUrls(id) }.getOrDefault(emptyList()))
            if (out.size >= limit.coerceIn(1, 2000)) break
        }
        return out.take(limit.coerceIn(1, 2000))
    }

    /** 某条帖子中指定媒体类型(type 口径同 WeChatSnsMedia 媒体 Map)的媒体列表。 */
    fun getSnsMediaByType(snsId: Long, mediaType: Int): List<Map<String, Any?>> {
        if (snsId == 0L) return emptyList()
        val bytes = runCatching { WeChatSnsQuery.getSnsContentBytes(snsId) }.getOrNull()
            ?: return emptyList()
        return WeChatSnsMedia.parseMediaList(bytes)
            .filter { (it["type"] as? Number)?.toInt() == mediaType }
    }

    /** 某人的帖子导出成纯文本(每条一行:时间 + 正文摘要)。 */
    fun exportSnsTextByUser(userName: String, limit: Int): String {
        if (userName.isEmpty()) return ""
        val rows = filterParsed(
            "exportSnsTextByUser", "userName = ? AND snsId != 0",
            arrayOf(userName), 1000, limit
        ) { true }
        val sb = StringBuilder()
        rows.forEach { r ->
            sb.append('[').append(r["createTime"]).append("] ")
                .append((r["text"] as? String)?.replace('\n', ' ') ?: "")
                .append('\n')
        }
        return sb.toString()
    }

    // ===== 缓存侧组合(第十二批缓存,WeChatSnsGuard) =====

    private fun cacheRows(): List<Map<String, Any?>> =
        runCatching { WeChatSnsGuard.cachedSnsList(2000) }.getOrDefault(emptyList())

    fun getCachedSnsBetween(
        startSec: Long, endSec: Long, limit: Int
    ): List<Map<String, Any?>> =
        cacheRows().filter {
            val t = (it["createTime"] as? Number)?.toLong() ?: 0L
            t >= startSec && t < endSec
        }.take(limit.coerceIn(1, 2000))

    fun getCachedSnsBefore(beforeSec: Long, limit: Int): List<Map<String, Any?>> =
        cacheRows().filter {
            ((it["createTime"] as? Number)?.toLong() ?: Long.MAX_VALUE) < beforeSec
        }.take(limit.coerceIn(1, 2000))

    fun searchCachedSnsByUser(
        userName: String, keyword: String, limit: Int
    ): List<Map<String, Any?>> {
        if (userName.isEmpty() || keyword.isEmpty()) return emptyList()
        return cacheRows().filter {
            it["userName"] == userName &&
                ((it["snsId"] as? Number)?.toLong()?.let { id ->
                    runCatching { WeChatSnsExt.getCachedSnsText(id) }.getOrDefault("")
                } ?: "").contains(keyword, ignoreCase = true)
        }.take(limit.coerceIn(1, 500))
    }

    fun getDeletedSnsCountByUser(userName: String): Int {
        if (userName.isEmpty()) return -1
        return cacheRows().count { it["userName"] == userName && it["deleted"] == true }
    }

    fun getCachedSnsByUserAndType(
        userName: String, contentType: Int, limit: Int
    ): List<Map<String, Any?>> {
        if (userName.isEmpty()) return emptyList()
        return cacheRows().filter {
            it["userName"] == userName &&
                ((it["snsId"] as? Number)?.toLong()?.let { id ->
                    runCatching { WeChatSnsExt.snsContentType(id) }.getOrDefault(-1)
                } ?: -1) == contentType
        }.take(limit.coerceIn(1, 500))
    }

    /** 缓存全部帖子导出成纯文本(已删除条目带 [已删除] 标记)。 */
    fun exportCachedSnsText(limit: Int): String {
        val sb = StringBuilder()
        cacheRows().take(limit.coerceIn(1, 2000)).forEach { r ->
            val id = (r["snsId"] as? Number)?.toLong() ?: 0L
            val text = runCatching { WeChatSnsExt.getCachedSnsText(id) }.getOrDefault("")
            sb.append('[').append(r["createTime"]).append("] ")
                .append(r["userName"]).append(": ")
                .append(text.replace('\n', ' '))
            if (r["deleted"] == true) sb.append(" [已删除]")
            sb.append('\n')
        }
        return sb.toString()
    }
}
