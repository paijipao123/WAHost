package simple.hook.webox.core

/**
 * 开放式只读 SQL(第十批逃生舱):把 DbCapture 的句柄以「只读
 * SELECT」的形式直接开放给插件——主打开放性,插件可以查宿主
 * 没封装成 API 的任何表/列组合。
 *
 * 安全边界(硬规则):
 * - 只许 SELECT / WITH 开头;语句内出现第二个分号(多语句)或
 *   INSERT/UPDATE/DELETE/REPLACE/DROP/ALTER/CREATE/ATTACH/
 *   DETACH/PRAGMA/VACUUM 等写/管理关键字(词边界匹配)一律拒绝;
 * - 参数一律走占位符绑定,不做字符串拼 SQL;
 * - 结果最多回 1000 行(DbCapture.cursorToMaps 截断);
 * - 查询失败打真实异常(类名+message),返回空列表,不向脚本抛。
 *
 * querySql 走主库(DbCapture.rawQueryOrThrow,存储层正规句柄);
 * querySnsSql 走 SNS 独立库(DbCapture.snsRawQueryOrThrow,连接
 * 未截获时返回空并在日志里写明前置条件)。
 */
object WeChatOpenDb {

    private val WRITE_KEYWORDS = listOf(
        "INSERT", "UPDATE", "DELETE", "REPLACE", "DROP", "ALTER",
        "CREATE", "ATTACH", "DETACH", "PRAGMA", "VACUUM", "REINDEX",
        "TRUNCATE", "GRANT"
    )

    /** 校验是否为只读单语句 SELECT;不合规返回拒绝原因,合规返回 null。 */
    private fun validateReadOnly(sql: String): String? {
        val trimmed = sql.trim().trimEnd(';').trim()
        if (trimmed.isEmpty()) return "SQL 为空"
        if (trimmed.contains(';')) return "不许带分号/多语句"
        val upper = trimmed.uppercase()
        if (!upper.startsWith("SELECT") && !upper.startsWith("WITH")) {
            return "只许 SELECT / WITH 查询"
        }
        for (kw in WRITE_KEYWORDS) {
            if (Regex("\\b$kw\\b").containsMatchIn(upper)) {
                return "含禁用关键字 $kw"
            }
        }
        return null
    }

    /** 主库只读查询:行列表(列名→值);被拒/失败返回空列表并打日志。 */
    fun queryMain(sql: String, args: Array<String>): List<Map<String, Any?>> {
        validateReadOnly(sql)?.let {
            Logger.w("WeChatOpenDb: querySql 被拒($it): ${sql.take(120)}")
            return emptyList()
        }
        return try {
            val cursor = DbCapture.rawQueryOrThrow(sql, args)
            cursor.use { c -> DbCapture.cursorToMaps(c) }
        } catch (e: Throwable) {
            Logger.w("WeChatOpenDb: querySql 失败: ${DbCapture.describe(e)} | SQL: ${sql.take(160)}")
            emptyList()
        }
    }

    /** SNS 库只读查询:同 [queryMain],句柄换 SNS 独立库。 */
    fun querySns(sql: String, args: Array<String>): List<Map<String, Any?>> {
        validateReadOnly(sql)?.let {
            Logger.w("WeChatOpenDb: querySnsSql 被拒($it): ${sql.take(120)}")
            return emptyList()
        }
        return try {
            val cursor = DbCapture.snsRawQueryOrThrow(sql, args)
            cursor.use { c -> DbCapture.cursorToMaps(c) }
        } catch (e: Throwable) {
            Logger.w("WeChatOpenDb: querySnsSql 失败: ${DbCapture.describe(e)} | SQL: ${sql.take(160)}")
            emptyList()
        }
    }
}
