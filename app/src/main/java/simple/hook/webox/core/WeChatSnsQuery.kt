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
