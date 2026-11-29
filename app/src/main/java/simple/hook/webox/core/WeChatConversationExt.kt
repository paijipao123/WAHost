package simple.hook.webox.core

/**
 * 会话字段直读与分类计数(第十三批)。
 *
 * 字段口径:rconversation 表列名与 ConversationBean 的 field_* 映射
 * 同源(username / unReadCount / msgCount / isSend / conversationTime /
 * content / msgType / flag / digest / digestUser / parentRef);
 * unReadCount 的直查口径与 WeChatConversationState.getUnreadCount
 * 一致。分类计数:群/私聊/公众号按 username 后缀与 gh_ 前缀在
 * rconversation 上 SQL 计数;置顶/免打扰/@我 的计数在既有列表
 * (getTopConversations/getDndConversationList/getAtMeConversationList)
 * 上数行,不另造判定。
 */
object WeChatConversationExt {

    private fun row(talker: String): Map<String, Any?>? {
        if (talker.isEmpty()) return null
        val sql = "SELECT * FROM rconversation WHERE username = ? LIMIT 1"
        return try {
            val cursor = DbCapture.rawQueryOrThrow(sql, arrayOf(talker))
            cursor.use { c -> DbCapture.cursorToMaps(c, 1).firstOrNull() }
        } catch (e: Throwable) {
            Logger.w(
                "WeChatConversationExt: row 查询失败 talker=$talker: ${DbCapture.describe(e)}"
            )
            null
        }
    }

    fun conversationDigest(talker: String): String =
        row(talker)?.get("digest") as? String ?: ""

    fun conversationDigestUser(talker: String): String =
        row(talker)?.get("digestUser") as? String ?: ""

    fun conversationContent(talker: String): String =
        row(talker)?.get("content") as? String ?: ""

    fun conversationMsgType(talker: String): String =
        row(talker)?.get("msgType") as? String ?: ""

    fun conversationFlag(talker: String): Long =
        (row(talker)?.get("flag") as? Number)?.toLong() ?: 0L

    fun conversationParentRef(talker: String): String =
        row(talker)?.get("parentRef") as? String ?: ""

    fun conversationMsgCount(talker: String): Int =
        (row(talker)?.get("msgCount") as? Number)?.toInt() ?: 0

    fun conversationIsSend(talker: String): Boolean =
        ((row(talker)?.get("isSend") as? Number)?.toInt() ?: 0) == 1

    /** 按字段名取 rconversation 单字段(列名同 ConversationBean 字段)。 */
    fun conversationField(talker: String, field: String): Any? = row(talker)?.get(field)

    /** 全部会话的 msgCount 总和。 */
    fun totalConversationMsgCount(): Int {
        val sql = "SELECT IFNULL(SUM(msgCount), 0) FROM rconversation"
        return try {
            val cursor = DbCapture.rawQueryOrThrow(sql, emptyArray())
            cursor.use { c -> if (c.moveToFirst()) c.getInt(0) else 0 }
        } catch (e: Throwable) {
            Logger.w(
                "WeChatConversationExt: totalConversationMsgCount 失败: " +
                    DbCapture.describe(e)
            )
            -1
        }
    }

    private fun countWhere(where: String, what: String): Int {
        val sql = "SELECT COUNT(*) FROM rconversation WHERE $where"
        return try {
            val cursor = DbCapture.rawQueryOrThrow(sql, emptyArray())
            cursor.use { c -> if (c.moveToFirst()) c.getInt(0) else 0 }
        } catch (e: Throwable) {
            Logger.w("WeChatConversationExt: $what 失败: ${DbCapture.describe(e)}")
            -1
        }
    }

    fun countGroupConversations(): Int = countWhere(
        "username LIKE '%@chatroom' OR username LIKE '%@im.chatroom'",
        "countGroupConversations"
    )

    fun countPrivateConversations(): Int = countWhere(
        "username NOT LIKE '%@chatroom' AND username NOT LIKE '%@im.chatroom' " +
            "AND username NOT LIKE 'gh_%'",
        "countPrivateConversations"
    )

    fun countOfficialConversations(): Int = countWhere(
        "username LIKE 'gh_%'", "countOfficialConversations"
    )

    fun countTopConversations(): Int =
        runCatching { WeChatConversationState.getTopConversations() }
            .getOrDefault(emptyList()).size

    fun countDndConversations(): Int =
        runCatching { WeChatConversationState.getDndConversationList() }
            .getOrDefault(emptyList()).size

    fun countAtMeConversations(): Int =
        runCatching { WeChatConversationState.getAtMeConversationList() }
            .getOrDefault(emptyList()).size

    // ===== 第十四批:会话字段补全 + 未读组合 =====

    /** 会话未读数(rconversation.unReadCount 直读)。 */
    fun conversationUnreadCount(talker: String): Int =
        (row(talker)?.get("unReadCount") as? Number)?.toInt() ?: 0

    /** 会话最后消息时间(毫秒,rconversation.conversationTime 直读)。 */
    fun conversationTime(talker: String): Long =
        (row(talker)?.get("conversationTime") as? Number)?.toLong() ?: 0L

    /** 会话 attrflag 直读(置顶/免打扰等位标记的原始值)。 */
    fun conversationAttrFlag(talker: String): Int =
        (row(talker)?.get("attrflag") as? Number)?.toInt() ?: 0

    /** 会话整行原始 Map(SELECT * 口径,列名同 rconversation)。 */
    fun conversationMap(talker: String): Map<String, Any?>? = row(talker)

    private fun countUnreadWhere(where: String, what: String): Int {
        val sql = "SELECT COUNT(*) FROM rconversation WHERE unReadCount > 0 AND $where"
        return try {
            val cursor = DbCapture.rawQueryOrThrow(sql, emptyArray())
            cursor.use { c -> if (c.moveToFirst()) c.getInt(0) else 0 }
        } catch (e: Throwable) {
            Logger.w("WeChatConversationExt: $what 查询失败: ${DbCapture.describe(e)}")
            -1
        }
    }

    private fun sumUnreadWhere(where: String, what: String): Int {
        val sql = "SELECT IFNULL(SUM(unReadCount), 0) FROM rconversation WHERE $where"
        return try {
            val cursor = DbCapture.rawQueryOrThrow(sql, emptyArray())
            cursor.use { c -> if (c.moveToFirst()) c.getInt(0) else 0 }
        } catch (e: Throwable) {
            Logger.w("WeChatConversationExt: $what 查询失败: ${DbCapture.describe(e)}")
            -1
        }
    }

    /** 有未读的群会话数。 */
    fun countUnreadGroupConversations(): Int = countUnreadWhere(
        "(username LIKE '%@chatroom' OR username LIKE '%@im.chatroom')",
        "countUnreadGroupConversations"
    )

    /** 有未读的私聊会话数。 */
    fun countUnreadPrivateConversations(): Int = countUnreadWhere(
        "username NOT LIKE '%@chatroom' AND username NOT LIKE '%@im.chatroom' " +
            "AND username NOT LIKE 'gh_%'",
        "countUnreadPrivateConversations"
    )

    /** 有未读的公众号会话数。 */
    fun countUnreadOfficialConversations(): Int = countUnreadWhere(
        "username LIKE 'gh_%'", "countUnreadOfficialConversations"
    )

    /** 群会话未读总数。 */
    fun getTotalGroupUnread(): Int = sumUnreadWhere(
        "(username LIKE '%@chatroom' OR username LIKE '%@im.chatroom')",
        "getTotalGroupUnread"
    )

    /** 私聊会话未读总数。 */
    fun getTotalPrivateUnread(): Int = sumUnreadWhere(
        "username NOT LIKE '%@chatroom' AND username NOT LIKE '%@im.chatroom' " +
            "AND username NOT LIKE 'gh_%'",
        "getTotalPrivateUnread"
    )

    /** 有未读的会话 talker 列表(按未读数倒序)。 */
    fun getUnreadTalkers(limit: Int): List<String> {
        val n = limit.coerceIn(1, 500)
        val sql = "SELECT username FROM rconversation WHERE unReadCount > 0 " +
            "ORDER BY unReadCount DESC LIMIT $n"
        return try {
            val cursor = DbCapture.rawQueryOrThrow(sql, emptyArray())
            cursor.use { c ->
                val out = ArrayList<String>()
                val iU = c.getColumnIndex("username")
                while (c.moveToNext()) {
                    if (iU >= 0) {
                        (runCatching { c.getString(iU) }.getOrNull() ?: "")
                            .takeIf { it.isNotEmpty() }?.let { out.add(it) }
                    }
                }
                out
            }
        } catch (e: Throwable) {
            Logger.w("WeChatConversationExt: getUnreadTalkers 失败: ${DbCapture.describe(e)}")
            emptyList()
        }
    }

    /**
     * 按 kind 列会话整行:kind = group / private / official
     * (判定口径同分类计数:群=后缀、私聊=其余非 gh_、公众号=gh_ 前缀)。
     */
    fun getConversationListByKind(kind: String, limit: Int): List<Map<String, Any?>> {
        val where = when (kind) {
            "group" -> "(username LIKE '%@chatroom' OR username LIKE '%@im.chatroom')"
            "official" -> "username LIKE 'gh_%'"
            else -> "username NOT LIKE '%@chatroom' AND username NOT LIKE '%@im.chatroom' " +
                "AND username NOT LIKE 'gh_%'"
        }
        val n = limit.coerceIn(1, 500)
        val sql = "SELECT * FROM rconversation WHERE $where " +
            "ORDER BY conversationTime DESC LIMIT $n"
        return try {
            val cursor = DbCapture.rawQueryOrThrow(sql, emptyArray())
            cursor.use { c -> DbCapture.cursorToMaps(c, n) }
        } catch (e: Throwable) {
            Logger.w(
                "WeChatConversationExt: getConversationListByKind 失败: ${DbCapture.describe(e)}"
            )
            emptyList()
        }
    }

    /** 有未读的会话整行列表(按未读数倒序)。 */
    fun getUnreadConversationMaps(limit: Int): List<Map<String, Any?>> {
        val n = limit.coerceIn(1, 500)
        val sql = "SELECT * FROM rconversation WHERE unReadCount > 0 " +
            "ORDER BY unReadCount DESC LIMIT $n"
        return try {
            val cursor = DbCapture.rawQueryOrThrow(sql, emptyArray())
            cursor.use { c -> DbCapture.cursorToMaps(c, n) }
        } catch (e: Throwable) {
            Logger.w(
                "WeChatConversationExt: getUnreadConversationMaps 失败: ${DbCapture.describe(e)}"
            )
            emptyList()
        }
    }
}
