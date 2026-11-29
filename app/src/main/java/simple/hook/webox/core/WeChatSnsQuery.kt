package simple.hook.webox.core

import android.database.Cursor

/**
 * 朋友圈本地查询(第九批):SnsInfo 表在独立的 SNS 库(SnsMicroMsg.db),
 * 不在主库里——用主库句柄(DbCapture.queryDb)查它只会报 no such table。
 * 句柄来自 [DbCapture.snsDb]:对 SnsInfo/SnsComment 写事件连接的截获
 * (路线证据:旧 WeChatKit 的朋友圈防删即在 WCDB 连接上按表名 SnsInfo
 * 拦写/删事件)。连接未截获(本进程还没写过朋友圈表)时返回空/null,
 * 日志打真实原因,不假装查到。
 *
 * 列口径证据(均出自 WeKit 最新代码):
 * - snsId / userName / createTime / sourceType / likeFlag:
 *   AutoLikeMoments.queryCachedTargetSnsIds 的查询 SQL;
 * - type / content(byte[]):AntiMomentsDelete 处理 SnsInfo insert 的
 *   ContentValues(values.get("type") / getAsByteArray("content"))。
 *
 * 注意 content 列:当前微信存的是 TimeLineObject 的 protobuf 序列化
 * 字节(WeKit AntiMomentsDelete 以 WeProtoData 解),**不是 XML 原文**。
 * 本层把 blob 按 UTF-8 解码成串返回——其中的文本/链接片段可读、
 * 二进制段为替换符,脚本拿到的是「尽力可读串」,不是结构化内容。
 * createTime 在 SnsInfo 里是**秒**(WeKit 查询以秒为单位比较)。
 */
object WeChatSnsQuery {

    private const val SNS_COLUMNS = "snsId, userName, createTime, type, sourceType, content"

    /** 最近朋友圈列表(按 createTime 倒序,limit 夹在 1..200)。连接未就绪/失败返回空列表并打真实异常。 */
    fun getSnsList(limit: Int): List<Map<String, Any?>> {
        val n = limit.coerceIn(1, 200)
        val sql = "SELECT $SNS_COLUMNS FROM SnsInfo WHERE snsId != 0 " +
            "ORDER BY createTime DESC LIMIT $n"
        return try {
            val cursor = DbCapture.snsRawQueryOrThrow(sql, emptyArray())
            cursor.use { c -> readSnsRows(c) }
        } catch (e: Throwable) {
            Logger.w("WeChatSnsQuery: getSnsList 查询失败: ${DbCapture.describe(e)}")
            emptyList()
        }
    }

    /** 按 snsId 查单条朋友圈;查不到/连接未就绪返回 null。 */
    fun getSnsById(snsId: Long): Map<String, Any?>? {
        if (snsId == 0L) return null
        val sql = "SELECT $SNS_COLUMNS FROM SnsInfo WHERE snsId = ? LIMIT 1"
        return try {
            val cursor = DbCapture.snsRawQueryOrThrow(sql, arrayOf(snsId.toString()))
            cursor.use { c -> readSnsRows(c).firstOrNull() }
        } catch (e: Throwable) {
            Logger.w(
                "WeChatSnsQuery: getSnsById 查询失败 snsId=$snsId: ${DbCapture.describe(e)}"
            )
            null
        }
    }

    /**
     * 一条朋友圈的 content 原始字节(TimeLineObject protobuf)。
     * getSnsById 返回的是 UTF-8 尽力串(有损),媒体解析必须走原始
     * 字节(第十一批 WeChatSnsMedia)。查不到/连接未就绪返回 null。
     */
    fun getSnsContentBytes(snsId: Long): ByteArray? {
        if (snsId == 0L) return null
        return try {
            val cursor = DbCapture.snsRawQueryOrThrow(
                "SELECT content FROM SnsInfo WHERE snsId = ? LIMIT 1",
                arrayOf(snsId.toString())
            )
            cursor.use { c ->
                if (c.moveToFirst()) runCatching { c.getBlob(0) }.getOrNull() else null
            }
        } catch (e: Throwable) {
            Logger.w(
                "WeChatSnsQuery: getSnsContentBytes 失败 snsId=$snsId: " +
                    DbCapture.describe(e)
            )
            null
        }
    }

    // ===== 第十批:朋友圈只读扩展(作者筛选/计数/评论计数与列表) =====
    /*
     * SnsComment 列证据(WeKit AntiMomentCommentsDelete 的删除
     * whereClause 实证):snsID / commentSvrID 两列确凿;其余列
     * (userName/content 等)不在本层写死——getSnsComments 用
     * SELECT * + DbCapture.cursorToMaps 按游标自带列名回传,
     * 列在不在由真机数据说话。评论 content 同为 protobuf 字节,
     * cursorToMaps 按 UTF-8 尽力解码,不硬解正文。
     */

    /** 某个作者的朋友圈列表(userName 精确匹配,倒序)。 */
    fun getSnsListByUser(userName: String, limit: Int): List<Map<String, Any?>> {
        if (userName.isEmpty()) return emptyList()
        val n = limit.coerceIn(1, 200)
        val sql = "SELECT $SNS_COLUMNS FROM SnsInfo WHERE userName = ? AND snsId != 0 " +
            "ORDER BY createTime DESC LIMIT $n"
        return try {
            val cursor = DbCapture.snsRawQueryOrThrow(sql, arrayOf(userName))
            cursor.use { c -> readSnsRows(c) }
        } catch (e: Throwable) {
            Logger.w(
                "WeChatSnsQuery: getSnsListByUser 查询失败 user=$userName: " +
                    DbCapture.describe(e)
            )
            emptyList()
        }
    }

    /** 朋友圈总数(SnsInfo 计数;snsId=0 的占位行按既有口径排除)。 */
    fun getSnsCount(): Int = snsCountWhere("snsId != 0", emptyArray(), "getSnsCount")

    /** 某个作者的朋友圈数。 */
    fun getSnsCountByUser(userName: String): Int {
        if (userName.isEmpty()) return -1
        return snsCountWhere(
            "userName = ? AND snsId != 0", arrayOf(userName), "getSnsCountByUser"
        )
    }

    private fun snsCountWhere(where: String, args: Array<String>, what: String): Int {
        val sql = "SELECT COUNT(*) FROM SnsInfo WHERE $where"
        return try {
            val cursor = DbCapture.snsRawQueryOrThrow(sql, args)
            cursor.use { c -> if (c.moveToFirst()) c.getInt(0) else 0 }
        } catch (e: Throwable) {
            Logger.w("WeChatSnsQuery: $what 查询失败: ${DbCapture.describe(e)}")
            -1
        }
    }

    /**
     * 一条朋友圈的互动行数(SnsComment 里 snsID 命中的行数,点赞与
     * 评论同表计总数;分开统计需解 type 列语义,本层不硬解)。
     * 失败返回 -1 并打真实异常。
     */
    fun getSnsCommentCount(snsId: Long): Int {
        if (snsId == 0L) return -1
        val sql = "SELECT COUNT(*) FROM SnsComment WHERE snsID = ?"
        return try {
            val cursor = DbCapture.snsRawQueryOrThrow(sql, arrayOf(snsId.toString()))
            cursor.use { c -> if (c.moveToFirst()) c.getInt(0) else 0 }
        } catch (e: Throwable) {
            Logger.w(
                "WeChatSnsQuery: getSnsCommentCount 查询失败 snsId=$snsId: " +
                    DbCapture.describe(e)
            )
            -1
        }
    }

    /** 一条朋友圈的互动行列表(SELECT *,按 rowid 倒序;列名以游标为准)。 */
    fun getSnsComments(snsId: Long, limit: Int): List<Map<String, Any?>> {
        if (snsId == 0L) return emptyList()
        val n = limit.coerceIn(1, 200)
        val sql = "SELECT * FROM SnsComment WHERE snsID = ? ORDER BY rowid DESC LIMIT $n"
        return try {
            val cursor = DbCapture.snsRawQueryOrThrow(sql, arrayOf(snsId.toString()))
            cursor.use { c -> DbCapture.cursorToMaps(c) }
        } catch (e: Throwable) {
            Logger.w(
                "WeChatSnsQuery: getSnsComments 查询失败 snsId=$snsId: " +
                    DbCapture.describe(e)
            )
            emptyList()
        }
    }

    /** 最近活跃的朋友圈作者列表(按各自最新一条的时间倒序)。 */
    fun getSnsAuthorList(limit: Int): List<String> {
        val n = limit.coerceIn(1, 200)
        val sql = "SELECT userName FROM SnsInfo WHERE snsId != 0 AND userName != '' " +
            "GROUP BY userName ORDER BY MAX(createTime) DESC LIMIT $n"
        return try {
            val cursor = DbCapture.snsRawQueryOrThrow(sql, emptyArray())
            val out = ArrayList<String>()
            cursor.use { c -> while (c.moveToNext()) out.add(str(c, 0)) }
            out
        } catch (e: Throwable) {
            Logger.w("WeChatSnsQuery: getSnsAuthorList 查询失败: ${DbCapture.describe(e)}")
            emptyList()
        }
    }

    /** 某时间点(秒,SnsInfo.createTime 口径)之后的朋友圈列表。 */
    fun getSnsSince(sinceSec: Long, limit: Int): List<Map<String, Any?>> {
        val n = limit.coerceIn(1, 200)
        val sql = "SELECT $SNS_COLUMNS FROM SnsInfo WHERE snsId != 0 AND createTime > ? " +
            "ORDER BY createTime DESC LIMIT $n"
        return try {
            val cursor = DbCapture.snsRawQueryOrThrow(sql, arrayOf(sinceSec.toString()))
            cursor.use { c -> readSnsRows(c) }
        } catch (e: Throwable) {
            Logger.w("WeChatSnsQuery: getSnsSince 查询失败: ${DbCapture.describe(e)}")
            emptyList()
        }
    }

    private fun readSnsRows(c: Cursor): List<Map<String, Any?>> {
        val iId = c.getColumnIndex("snsId")
        val iUser = c.getColumnIndex("userName")
        val iTime = c.getColumnIndex("createTime")
        val iType = c.getColumnIndex("type")
        val iSource = c.getColumnIndex("sourceType")
        val iContent = c.getColumnIndex("content")
        check(iId >= 0 && iUser >= 0) { "SnsInfo 查询结果缺关键列 snsId=$iId userName=$iUser" }
        val out = ArrayList<Map<String, Any?>>()
        while (c.moveToNext()) {
            val item = LinkedHashMap<String, Any?>()
            item["snsId"] = if (iId >= 0) c.getLong(iId) else 0L
            item["userName"] = str(c, iUser)
            item["createTime"] = if (iTime >= 0) c.getLong(iTime) else 0L
            item["type"] = if (iType >= 0) c.getInt(iType) else 0
            item["sourceType"] = if (iSource >= 0) c.getInt(iSource) else 0
            item["content"] = blobString(c, iContent)
            out.add(item)
        }
        return out
    }

    private fun str(c: Cursor, index: Int): String =
        if (index < 0) "" else (runCatching { c.getString(index) }.getOrNull() ?: "")

    /** content blob → UTF-8 串(protobuf 字节的尽力可读形态,见类头注释)。 */
    private fun blobString(c: Cursor, index: Int): String {
        if (index < 0) return ""
        val bytes = runCatching { c.getBlob(index) }.getOrNull() ?: return ""
        return String(bytes, Charsets.UTF_8)
    }
}
