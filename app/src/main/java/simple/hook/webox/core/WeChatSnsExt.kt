package simple.hook.webox.core

import android.database.Cursor

/**
 * 朋友圈深化(第十三批):点赞/评论拆分、互动统计、按内容类型筛、
 * 时间窗、缓存侧统计。
 *
 * 证据与口径:
 * - SnsInfo.likeFlag 列出自 WeKit AutoLikeMoments 的查询
 *   (SELECT snsId, userName, IFNULL(likeFlag, 0) FROM SnsInfo):
 *   非 0 = 当前账号赞过这条;
 * - SnsComment 的列 snsID / commentSvrID / curActionBuf 出自
 *   WeKit AntiMomentCommentsDelete 的删除 whereClause 实证;
 *   curActionBuf 是 SnsCommentActionProto,field 1 = 评论文本
 *   (既有 WeChatSnsMedia.parseCommentText 解);
 * - 点赞与评论同在 SnsComment 表,靠 type 列区分:口径取微信
 *   SnsComment 存储层 deleteComment(snsId, commentSvrId, type)
 *   的 type 语义 1 = 点赞 / 2 = 评论。取行时按游标实际列名
 *   读 type/userName(大小写不敏感、多候选名兜底),表里没有
 *   type 列时拆分接口返 -1/空并打日志,不硬凑;
 * - 内容类型(ContentObj.type,WeKit TimelineObjectProto 字段图):
 *   1 图文 / 2 纯文字 / 3 链接 / 4 音乐 / 5 视频 / 15 小视频 /
 *   28 视频号 / 54 实况照片。按类型筛走原始 content 字节解析
 *   (getSnsList 的字符串口径有损,不能解 protobuf)。
 */
object WeChatSnsExt {

    private const val TYPE_LIKE = 1
    private const val TYPE_COMMENT = 2

    // ===== SnsComment 原始行(显式读 blob,保住评论文本) =====

    private data class CommentRow(
        val svrId: Long,
        val type: Int,
        val userName: String,
        val createTime: Long,
        val text: String
    )

    private fun commentRows(snsId: Long, limit: Int): List<CommentRow> {
        if (snsId == 0L) return emptyList()
        val n = limit.coerceIn(1, 10000)
        val sql = "SELECT * FROM SnsComment WHERE snsID = ? ORDER BY rowid DESC LIMIT $n"
        return try {
            val cursor = DbCapture.snsRawQueryOrThrow(sql, arrayOf(snsId.toString()))
            cursor.use { c -> readCommentRows(c) }
        } catch (e: Throwable) {
            Logger.w(
                "WeChatSnsExt: commentRows 查询失败 snsId=$snsId: ${DbCapture.describe(e)}"
            )
            emptyList()
        }
    }

    private fun readCommentRows(c: Cursor): List<CommentRow> {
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
        val iType = col("type")
        val iUser = col("userName", "fromUser", "username", "talker", "opUser")
        val iTime = col("createTime")
        val iBuf = col("curActionBuf")
        if (iType < 0) {
            Logger.w("WeChatSnsExt: SnsComment 无 type 列,点赞/评论拆分不可用,列=${names}")
        }
        val out = ArrayList<CommentRow>()
        while (c.moveToNext()) {
            val buf = if (iBuf >= 0) runCatching { c.getBlob(iBuf) }.getOrNull() else null
            out.add(
                CommentRow(
                    svrId = if (iSvr >= 0) runCatching { c.getLong(iSvr) }.getOrDefault(0L)
                    else 0L,
                    type = if (iType >= 0) runCatching { c.getInt(iType) }.getOrDefault(0)
                    else 0,
                    userName = if (iUser >= 0) str(c, iUser) else "",
                    createTime = if (iTime >= 0) runCatching { c.getLong(iTime) }
                        .getOrDefault(0L) else 0L,
                    text = WeChatSnsMedia.parseCommentText(buf)
                )
            )
        }
        return out
    }

    private fun rowMap(r: CommentRow): Map<String, Any?> = linkedMapOf<String, Any?>(
        "commentSvrId" to r.svrId,
        "type" to r.type,
        "userName" to r.userName,
        "createTime" to r.createTime,
        "contentText" to r.text
    )

    private fun str(c: Cursor, index: Int): String =
        if (index < 0) "" else (runCatching { c.getString(index) }.getOrNull() ?: "")

    // ===== 点赞 / 评论拆分 =====

    fun getSnsLikes(snsId: Long, limit: Int): List<Map<String, Any?>> =
        commentRows(snsId, 10000).filter { it.type == TYPE_LIKE }
            .take(limit.coerceIn(1, 1000)).map { rowMap(it) }

    fun getSnsCommentRows(snsId: Long, limit: Int): List<Map<String, Any?>> =
        commentRows(snsId, 10000).filter { it.type == TYPE_COMMENT }
            .take(limit.coerceIn(1, 1000)).map { rowMap(it) }

    fun getSnsLikeCount(snsId: Long): Int {
        if (snsId == 0L) return -1
        return countCommentsByType(snsId, TYPE_LIKE)
    }

    fun getSnsRealCommentCount(snsId: Long): Int {
        if (snsId == 0L) return -1
        return countCommentsByType(snsId, TYPE_COMMENT)
    }

    /** SQL 计数优先(type 列),失败返 -1。 */
    private fun countCommentsByType(snsId: Long, type: Int): Int {
        val sql = "SELECT COUNT(*) FROM SnsComment WHERE snsID = ? AND type = ?"
        return try {
            val cursor = DbCapture.snsRawQueryOrThrow(
                sql, arrayOf(snsId.toString(), type.toString())
            )
            cursor.use { c -> if (c.moveToFirst()) c.getInt(0) else 0 }
        } catch (e: Throwable) {
            Logger.w(
                "WeChatSnsExt: countCommentsByType 失败 snsId=$snsId type=$type: " +
                    DbCapture.describe(e)
            )
            -1
        }
    }

    fun getSnsLikeUsers(snsId: Long): List<String> =
        commentRows(snsId, 10000).filter { it.type == TYPE_LIKE }
            .map { it.userName }.filter { it.isNotEmpty() }.distinct()

    fun getSnsCommentUsers(snsId: Long): List<String> =
        commentRows(snsId, 10000).filter { it.type == TYPE_COMMENT }
            .map { it.userName }.filter { it.isNotEmpty() }.distinct()

    fun getSnsInteractionUsers(snsId: Long): List<String> =
        commentRows(snsId, 10000).map { it.userName }.filter { it.isNotEmpty() }.distinct()

    fun getSnsCommentsByUser(snsId: Long, userName: String): List<Map<String, Any?>> =
        commentRows(snsId, 10000)
            .filter { it.type == TYPE_COMMENT && it.userName == userName }
            .map { rowMap(it) }

    /** 一条朋友圈最近一次互动的时间(秒,SnsComment.createTime 口径);无互动返 0。 */
    fun getSnsLastInteractionTime(snsId: Long): Long =
        commentRows(snsId, 1000).maxOfOrNull { it.createTime } ?: 0L

    // ===== 我赞过的(likeFlag) =====

    fun isSnsLikedByMe(snsId: Long): Boolean {
        if (snsId == 0L) return false
        val sql = "SELECT IFNULL(likeFlag, 0) FROM SnsInfo WHERE snsId = ? LIMIT 1"
        return try {
            val cursor = DbCapture.snsRawQueryOrThrow(sql, arrayOf(snsId.toString()))
            cursor.use { c -> c.moveToFirst() && c.getInt(0) != 0 }
        } catch (e: Throwable) {
            Logger.w("WeChatSnsExt: isSnsLikedByMe 失败: ${DbCapture.describe(e)}")
            false
        }
    }

    fun getMyLikedSnsIds(limit: Int): List<Long> {
        val n = limit.coerceIn(1, 500)
        val sql = "SELECT snsId FROM SnsInfo WHERE snsId != 0 AND IFNULL(likeFlag, 0) != 0 " +
            "ORDER BY createTime DESC LIMIT $n"
        return try {
            val cursor = DbCapture.snsRawQueryOrThrow(sql, emptyArray())
            cursor.use { c ->
                val out = ArrayList<Long>()
                while (c.moveToNext()) out.add(c.getLong(0))
                out
            }
        } catch (e: Throwable) {
            Logger.w("WeChatSnsExt: getMyLikedSnsIds 失败: ${DbCapture.describe(e)}")
            emptyList()
        }
    }

    fun getMyLikedSnsCount(): Int {
        val sql = "SELECT COUNT(*) FROM SnsInfo WHERE snsId != 0 AND IFNULL(likeFlag, 0) != 0"
        return try {
            val cursor = DbCapture.snsRawQueryOrThrow(sql, emptyArray())
            cursor.use { c -> if (c.moveToFirst()) c.getInt(0) else 0 }
        } catch (e: Throwable) {
            Logger.w("WeChatSnsExt: getMyLikedSnsCount 失败: ${DbCapture.describe(e)}")
            -1
        }
    }

    // ===== 我收到的互动(JOIN 我发的帖) =====

    private fun countReceived(type: Int?): Int {
        val me = SelfInfo.wxId
        if (me.isEmpty()) return -1
        val typeCond = if (type != null) " AND c.type = $type" else ""
        val sql = "SELECT COUNT(*) FROM SnsComment c " +
            "JOIN SnsInfo i ON c.snsID = i.snsId WHERE i.userName = ?$typeCond"
        return try {
            val cursor = DbCapture.snsRawQueryOrThrow(sql, arrayOf(me))
            cursor.use { c -> if (c.moveToFirst()) c.getInt(0) else 0 }
        } catch (e: Throwable) {
            Logger.w("WeChatSnsExt: countReceived 失败: ${DbCapture.describe(e)}")
            -1
        }
    }

    fun getSnsLikesReceivedCount(): Int = countReceived(TYPE_LIKE)
    fun getSnsCommentsReceivedCount(): Int = countReceived(TYPE_COMMENT)
    fun getSnsInteractionsReceivedCount(): Int = countReceived(null)

    /** 赞过我的人排行:[{userName, count}](扫我最近 100 条帖的点赞行汇总)。 */
    fun getWhoLikedMe(limit: Int): List<Map<String, Any?>> {
        val me = SelfInfo.wxId
        if (me.isEmpty()) return emptyList()
        val myPosts = runCatching { WeChatSnsQuery.getSnsListByUser(me, 100) }
            .getOrDefault(emptyList())
        val counts = HashMap<String, Int>()
        for (post in myPosts) {
            val snsId = (post["snsId"] as? Number)?.toLong() ?: continue
            for (row in commentRows(snsId, 500)) {
                if (row.type == TYPE_LIKE && row.userName.isNotEmpty() && row.userName != me) {
                    counts[row.userName] = (counts[row.userName] ?: 0) + 1
                }
            }
        }
        return counts.entries.sortedByDescending { it.value }
            .take(limit.coerceIn(1, 200))
            .map { linkedMapOf<String, Any?>("userName" to it.key, "count" to it.value) }
    }

    /** 我给某个作者点过的赞数(扫其最近 100 条帖的点赞行)。 */
    fun getLikesGivenTo(userName: String): Int {
        val me = SelfInfo.wxId
        if (me.isEmpty() || userName.isEmpty()) return -1
        val posts = runCatching { WeChatSnsQuery.getSnsListByUser(userName, 100) }
            .getOrDefault(emptyList())
        var total = 0
        for (post in posts) {
            val snsId = (post["snsId"] as? Number)?.toLong() ?: continue
            total += commentRows(snsId, 500).count { it.type == TYPE_LIKE && it.userName == me }
        }
        return total
    }

    // ===== 单条字段直读 =====

    private fun liveRow(snsId: Long): Map<String, Any?>? =
        runCatching { WeChatSnsQuery.getSnsById(snsId) }.getOrNull()

    fun snsUserName(snsId: Long): String = liveRow(snsId)?.get("userName") as? String ?: ""
    fun snsCreateTimeSec(snsId: Long): Long =
        (liveRow(snsId)?.get("createTime") as? Number)?.toLong() ?: 0L
    fun snsTypeValue(snsId: Long): Int =
        (liveRow(snsId)?.get("type") as? Number)?.toInt() ?: 0
    fun snsSourceType(snsId: Long): Int =
        (liveRow(snsId)?.get("sourceType") as? Number)?.toInt() ?: 0

    /** 详情解析(活行字节优先,缓存字节兜底;口径同 getSnsDetail)。 */
    private fun detail(snsId: Long): Map<String, Any?>? {
        val liveBytes = runCatching { WeChatSnsQuery.getSnsContentBytes(snsId) }.getOrNull()
        val bytes = liveBytes
            ?: runCatching { WeChatSnsGuard.cachedContentBytes(snsId) }.getOrNull()?.first
            ?: return null
        return WeChatSnsMedia.parseTimeline(bytes)
    }

    fun snsText(snsId: Long): String = detail(snsId)?.get("text") as? String ?: ""
    fun snsContentType(snsId: Long): Int =
        (detail(snsId)?.get("contentType") as? Number)?.toInt() ?: 0
    fun snsTitle(snsId: Long): String = detail(snsId)?.get("title") as? String ?: ""
    fun snsDescription(snsId: Long): String =
        detail(snsId)?.get("description") as? String ?: ""
    fun snsMediaCount(snsId: Long): Int =
        (detail(snsId)?.get("mediaCount") as? Number)?.toInt() ?: 0

    fun snsMediaUrls(snsId: Long): List<String> =
        mediaList(snsId).mapNotNull { it["url"] as? String }.filter { it.isNotEmpty() }

    fun snsThumbUrls(snsId: Long): List<String> =
        mediaList(snsId).mapNotNull { it["thumbUrl"] as? String }.filter { it.isNotEmpty() }

    fun snsFirstMediaUrl(snsId: Long): String = snsMediaUrls(snsId).firstOrNull() ?: ""

    /** 视频类帖的第一条媒体 url(内容类型 5/15/28 时才取);非视频返空串。 */
    fun snsVideoUrl(snsId: Long): String {
        val ct = snsContentType(snsId)
        if (ct != 5 && ct != 15 && ct != 28) return ""
        return snsFirstMediaUrl(snsId)
    }

    private fun mediaList(snsId: Long): List<Map<String, Any?>> {
        val liveBytes = runCatching { WeChatSnsQuery.getSnsContentBytes(snsId) }.getOrNull()
        val bytes = liveBytes
            ?: runCatching { WeChatSnsGuard.cachedContentBytes(snsId) }.getOrNull()?.first
            ?: return emptyList()
        return WeChatSnsMedia.parseMediaList(bytes)
    }

    // ===== 按内容类型 / 关键词筛(原始字节解析) =====

    private fun recentBytes(limit: Int): List<Pair<Long, ByteArray>> {
        val n = limit.coerceIn(1, 500)
        val sql = "SELECT snsId, content FROM SnsInfo WHERE snsId != 0 " +
            "ORDER BY createTime DESC LIMIT $n"
        return try {
            val cursor = DbCapture.snsRawQueryOrThrow(sql, emptyArray())
            cursor.use { c ->
                val out = ArrayList<Pair<Long, ByteArray>>()
                while (c.moveToNext()) {
                    val blob = runCatching { c.getBlob(1) }.getOrNull() ?: continue
                    out.add(c.getLong(0) to blob)
                }
                out
            }
        } catch (e: Throwable) {
            Logger.w("WeChatSnsExt: recentBytes 失败: ${DbCapture.describe(e)}")
            emptyList()
        }
    }

    private fun filterParsed(
        limit: Int, predicate: (Map<String, Any?>) -> Boolean
    ): List<Map<String, Any?>> {
        val out = ArrayList<Map<String, Any?>>()
        for ((snsId, bytes) in recentBytes(300)) {
            val detail = WeChatSnsMedia.parseTimeline(bytes) ?: continue
            if (!predicate(detail)) continue
            val item = LinkedHashMap<String, Any?>(detail)
            item["snsId"] = snsId
            out.add(item)
            if (out.size >= limit.coerceIn(1, 200)) break
        }
        return out
    }

    fun getSnsByContentType(contentType: Int, limit: Int): List<Map<String, Any?>> =
        filterParsed(limit) {
            ((it["contentType"] as? Number)?.toInt() ?: 0) == contentType
        }

    fun getSnsImagePosts(limit: Int): List<Map<String, Any?>> =
        getSnsByContentType(1, limit)

    fun getSnsVideoPosts(limit: Int): List<Map<String, Any?>> =
        filterParsed(limit) {
            val ct = (it["contentType"] as? Number)?.toInt() ?: 0
            ct == 5 || ct == 15 || ct == 28
        }

    fun getSnsTextPosts(limit: Int): List<Map<String, Any?>> =
        getSnsByContentType(2, limit)

    fun getSnsLinkPosts(limit: Int): List<Map<String, Any?>> =
        getSnsByContentType(3, limit)

    /** 朋友圈全文搜索(最近 300 条解析后按正文/标题包含匹配)。 */
    fun searchSnsByKeyword(keyword: String, limit: Int): List<Map<String, Any?>> {
        val kw = keyword.trim()
        if (kw.isEmpty()) return emptyList()
        return filterParsed(limit) {
            val text = it["text"] as? String ?: ""
            val title = it["title"] as? String ?: ""
            text.contains(kw, ignoreCase = true) || title.contains(kw, ignoreCase = true)
        }
    }

    /** 最近 300 条朋友圈的媒体总数。 */
    fun getSnsTotalMediaCount(): Int {
        var total = 0
        for ((_, bytes) in recentBytes(300)) {
            val detail = WeChatSnsMedia.parseTimeline(bytes) ?: continue
            total += (detail["mediaCount"] as? Number)?.toInt() ?: 0
        }
        return total
    }

    // ===== 时间窗 / 来源类型 =====

    private fun startOfTodaySec(): Long {
        val cal = java.util.Calendar.getInstance()
        cal.set(java.util.Calendar.HOUR_OF_DAY, 0)
        cal.set(java.util.Calendar.MINUTE, 0)
        cal.set(java.util.Calendar.SECOND, 0)
        cal.set(java.util.Calendar.MILLISECOND, 0)
        return cal.timeInMillis / 1000
    }

    fun getSnsTodayCount(): Int = runCatching {
        countSnsSince(startOfTodaySec())
    }.getOrDefault(-1)

    private fun countSnsSince(sinceSec: Long): Int {
        val sql = "SELECT COUNT(*) FROM SnsInfo WHERE snsId != 0 AND createTime >= ?"
        return try {
            val cursor = DbCapture.snsRawQueryOrThrow(sql, arrayOf(sinceSec.toString()))
            cursor.use { c -> if (c.moveToFirst()) c.getInt(0) else 0 }
        } catch (e: Throwable) {
            Logger.w("WeChatSnsExt: countSnsSince 失败: ${DbCapture.describe(e)}")
            -1
        }
    }

    fun getSnsTodayList(limit: Int): List<Map<String, Any?>> =
        runCatching { WeChatSnsQuery.getSnsSince(startOfTodaySec() - 1, limit) }
            .getOrDefault(emptyList())
            .filter { ((it["createTime"] as? Number)?.toLong() ?: 0) >= startOfTodaySec() }

    fun getSnsBetween(
        startSec: Long, endSec: Long, limit: Int
    ): List<Map<String, Any?>> {
        val n = limit.coerceIn(1, 200)
        val sql = "SELECT snsId, userName, createTime, type, sourceType, content " +
            "FROM SnsInfo WHERE snsId != 0 AND createTime >= ? AND createTime <= ? " +
            "ORDER BY createTime DESC LIMIT $n"
        return try {
            val cursor = DbCapture.snsRawQueryOrThrow(
                sql, arrayOf(startSec.toString(), endSec.toString())
            )
            cursor.use { c -> DbCapture.cursorToMaps(c, n) }
        } catch (e: Throwable) {
            Logger.w("WeChatSnsExt: getSnsBetween 失败: ${DbCapture.describe(e)}")
            emptyList()
        }
    }

    fun getSnsBySourceType(sourceType: Int, limit: Int): List<Map<String, Any?>> {
        val n = limit.coerceIn(1, 200)
        val sql = "SELECT snsId, userName, createTime, type, sourceType, content " +
            "FROM SnsInfo WHERE snsId != 0 AND sourceType = ? " +
            "ORDER BY createTime DESC LIMIT $n"
        return try {
            val cursor = DbCapture.snsRawQueryOrThrow(sql, arrayOf(sourceType.toString()))
            cursor.use { c -> DbCapture.cursorToMaps(c, n) }
        } catch (e: Throwable) {
            Logger.w("WeChatSnsExt: getSnsBySourceType 失败: ${DbCapture.describe(e)}")
            emptyList()
        }
    }

    fun countSnsBySourceType(sourceType: Int): Int {
        val sql = "SELECT COUNT(*) FROM SnsInfo WHERE snsId != 0 AND sourceType = ?"
        return try {
            val cursor = DbCapture.snsRawQueryOrThrow(sql, arrayOf(sourceType.toString()))
            cursor.use { c -> if (c.moveToFirst()) c.getInt(0) else 0 }
        } catch (e: Throwable) {
            Logger.w("WeChatSnsExt: countSnsBySourceType 失败: ${DbCapture.describe(e)}")
            -1
        }
    }

    // ===== 我的朋友圈 / 作者统计 =====

    fun getMySnsList(limit: Int): List<Map<String, Any?>> {
        val me = SelfInfo.wxId
        if (me.isEmpty()) return emptyList()
        return runCatching { WeChatSnsQuery.getSnsListByUser(me, limit) }
            .getOrDefault(emptyList())
    }

    fun getMySnsCount(): Int {
        val me = SelfInfo.wxId
        if (me.isEmpty()) return -1
        return runCatching { WeChatSnsQuery.getSnsCountByUser(me) }.getOrDefault(-1)
    }

    /** 作者统计:{userName, postCount, firstTime, lastTime, totalMedia}。 */
    fun getSnsUserStats(userName: String): Map<String, Any?>? {
        if (userName.isEmpty()) return null
        val sql = "SELECT COUNT(*), IFNULL(MIN(createTime), 0), IFNULL(MAX(createTime), 0) " +
            "FROM SnsInfo WHERE userName = ? AND snsId != 0"
        var count = 0
        var first = 0L
        var last = 0L
        try {
            val cursor = DbCapture.snsRawQueryOrThrow(sql, arrayOf(userName))
            cursor.use { c ->
                if (c.moveToFirst()) {
                    count = c.getInt(0)
                    first = c.getLong(1)
                    last = c.getLong(2)
                }
            }
        } catch (e: Throwable) {
            Logger.w("WeChatSnsExt: getSnsUserStats 失败: ${DbCapture.describe(e)}")
            return null
        }
        if (count == 0) return null
        // totalMedia 必须与 postCount(全量 COUNT)同口径:此前只取最近
        // 100 条帖求和,发帖过百的作者系统性少算。改为直接扫该作者
        // 全部帖的 content 逐条解析求和。
        var media = 0
        try {
            val cursor = DbCapture.snsRawQueryOrThrow(
                "SELECT content FROM SnsInfo WHERE userName = ? AND snsId != 0",
                arrayOf(userName)
            )
            cursor.use { c ->
                val iContent = c.getColumnIndex("content")
                while (c.moveToNext()) {
                    val bytes = if (iContent >= 0) {
                        runCatching { c.getBlob(iContent) }.getOrNull()
                    } else null
                    if (bytes == null) continue
                    val detail = WeChatSnsMedia.parseTimeline(bytes) ?: continue
                    media += (detail["mediaCount"] as? Number)?.toInt() ?: 0
                }
            }
        } catch (e: Throwable) {
            Logger.w("WeChatSnsExt: getSnsUserStats 媒体求和失败: ${DbCapture.describe(e)}")
        }
        return linkedMapOf<String, Any?>(
            "userName" to userName,
            "postCount" to count,
            "firstTime" to first,
            "lastTime" to last,
            "totalMedia" to media
        )
    }

    fun getSnsFirstTimeByUser(userName: String): Long =
        (getSnsUserStats(userName)?.get("firstTime") as? Number)?.toLong() ?: 0L

    fun getSnsLastTimeByUser(userName: String): Long =
        (getSnsUserStats(userName)?.get("lastTime") as? Number)?.toLong() ?: 0L

    // ===== 缓存侧统计(第十二批 WeChatSnsGuard 缓存) =====

    private fun cacheAll(): List<Map<String, Any?>> =
        runCatching { WeChatSnsGuard.cachedSnsList(2000) }.getOrDefault(emptyList())

    fun getCachedSnsDeletedCount(): Int = cacheAll().count { it["deleted"] == true }

    fun getCachedSnsByUser(userName: String, limit: Int): List<Map<String, Any?>> =
        cacheAll().filter { (it["userName"] as? String) == userName }
            .take(limit.coerceIn(1, 500))

    fun getCachedDeletedSnsByUser(userName: String, limit: Int): List<Map<String, Any?>> =
        cacheAll().filter {
            (it["userName"] as? String) == userName && it["deleted"] == true
        }.take(limit.coerceIn(1, 500))

    fun getCachedSnsCountByUser(userName: String): Int =
        cacheAll().count { (it["userName"] as? String) == userName }

    /** 缓存作者排行:[{userName, count, deletedCount}]。 */
    fun getCachedSnsAuthors(limit: Int): List<Map<String, Any?>> {
        val byUser = cacheAll().groupBy { it["userName"] as? String ?: "" }
        return byUser.entries.filter { it.key.isNotEmpty() }
            .map { (user, rows) ->
                linkedMapOf<String, Any?>(
                    "userName" to user,
                    "count" to rows.size,
                    "deletedCount" to rows.count { it["deleted"] == true }
                )
            }
            .sortedByDescending { (it["count"] as? Number)?.toInt() ?: 0 }
            .take(limit.coerceIn(1, 200))
    }

    /** 缓存全文搜索(缓存行的 text 字段包含匹配)。 */
    fun searchCachedSns(keyword: String, limit: Int): List<Map<String, Any?>> {
        val kw = keyword.trim()
        if (kw.isEmpty()) return emptyList()
        return cacheAll().filter {
            (it["text"] as? String ?: "").contains(kw, ignoreCase = true)
        }.take(limit.coerceIn(1, 500))
    }

    fun getCachedSnsMediaTotal(): Int =
        cacheAll().sumOf { (it["mediaCount"] as? Number)?.toInt() ?: 0 }

    fun isSnsCached(snsId: Long): Boolean =
        runCatching { WeChatSnsGuard.cachedSnsById(snsId) }.getOrNull() != null

    fun isSnsMarkedDeleted(snsId: Long): Boolean =
        runCatching { WeChatSnsGuard.cachedSnsById(snsId) }.getOrNull()
            ?.get("deleted") == true

    fun getCachedSnsText(snsId: Long): String =
        runCatching { WeChatSnsGuard.cachedSnsById(snsId) }.getOrNull()
            ?.get("text") as? String ?: ""

    fun getCachedSnsMediaList(snsId: Long): List<Map<String, Any?>> {
        val bytes = runCatching { WeChatSnsGuard.cachedContentBytes(snsId) }
            .getOrNull()?.first ?: return emptyList()
        return WeChatSnsMedia.parseMediaList(bytes)
    }

    /** 已删评论数(计数版 getDeletedSnsComments)。 */
    fun getDeletedSnsCommentCount(snsId: Long): Int =
        runCatching { WeChatSnsGuard.deletedSnsComments(snsId) }.getOrDefault(emptyList()).size
}
