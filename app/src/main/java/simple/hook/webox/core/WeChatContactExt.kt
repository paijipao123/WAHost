package simple.hook.webox.core

import android.database.Cursor
import me.hd.wauxv.data.bean.info.FriendInfo
import me.hd.wauxv.data.bean.info.GroupInfo

/**
 * 联系人 / 群深化(第十三批):字段直读、分类列表与计数、标签补全、
 * 群成员画像与群维度统计。
 *
 * 口径全部与 [WeChatContacts] 既有实现同源:
 * - 好友过滤 FRIEND_WHERE 与 queryFriends/isFriend 逐字一致
 *   (verifyFlag=0、type 含好友位 1、不含黑名单位 8 与删除位 32、
 *   有 encryptUsername 或本人、排除群聊);
 * - type 位语义:8 = 黑名单(getBlackList/isBlacklisted 同源)、
 *   32 = 已删除/假好友(好友过滤里被排除的那一位);
 * - 公众号判定 verifyFlag != 0 与 gh_ 前缀两条既有口径并存,
 *   getVerifiedAccountList 用 verifyFlag(认证号);
 * - 群成员群内昵称走 chatroom.roomdata 解析(既有
 *   getGroupMemberDisplayNames),成员名单走 chatroom.memberlist。
 * sex/province/city/signature 等 rcontact 列在本工程与 WeKit 的
 * CONTACT_FIELDS 里都没有实证,本批不给,不编造。
 */
object WeChatContactExt {

    private const val FRIEND_COLUMNS =
        "r.username AS username, r.alias AS alias, r.conRemark AS conRemark, r.nickname AS nickname"

    private const val FRIEND_WHERE = """
        (r.encryptUsername != '' OR r.username = (SELECT value FROM userinfo WHERE id = 2))
          AND r.verifyFlag = 0
          AND (r.type & 1) != 0 AND (r.type & 8) = 0 AND (r.type & 32) = 0
          AND r.username NOT LIKE '%@chatroom' AND r.username NOT LIKE '%@im.chatroom'
    """

    private const val SLOW_QUERY_MS = 500L

    private fun <T> timedQuery(what: String, sql: String, block: () -> T): T {
        val start = System.nanoTime()
        try {
            return block()
        } finally {
            val ms = (System.nanoTime() - start) / 1_000_000
            if (ms > SLOW_QUERY_MS) {
                Logger.w(
                    "WeChatContactExt: 慢查询 ${ms}ms [$what] SQL: " +
                        sql.replace(Regex("\\s+"), " ").trim().take(160)
                )
            }
        }
    }

    private fun countWhere(what: String, where: String, args: Array<String>): Int {
        val sql = "SELECT COUNT(*) FROM rcontact r WHERE $where"
        return try {
            timedQuery(what, sql) {
                val cursor = DbCapture.rawQueryOrThrow(sql, args)
                cursor.use { c -> if (c.moveToFirst()) c.getInt(0) else 0 }
            }
        } catch (e: Throwable) {
            Logger.w("WeChatContactExt: $what 查询失败: ${DbCapture.describe(e)}")
            -1
        }
    }

    private fun friendListWhere(
        what: String, extraWhere: String, args: Array<String>, limit: Int
    ): List<FriendInfo> {
        val n = limit.coerceIn(1, 2000)
        val sql = """
            SELECT $FRIEND_COLUMNS, i.reserved2 AS avatarUrl
            FROM rcontact r LEFT JOIN img_flag i ON r.username = i.username
            WHERE $FRIEND_WHERE AND $extraWhere
            LIMIT $n
        """.trimIndent()
        return try {
            timedQuery(what, sql) {
                val cursor = DbCapture.rawQueryOrThrow(sql, args)
                cursor.use { c -> readFriendInfos(c) }
            }
        } catch (e: Throwable) {
            Logger.w("WeChatContactExt: $what 查询失败: ${DbCapture.describe(e)}")
            emptyList()
        }
    }

    private fun contactMaps(
        what: String, where: String, args: Array<String>, limit: Int
    ): List<Map<String, Any?>> {
        val n = limit.coerceIn(1, 2000)
        val sql = """
            SELECT r.username AS wxid, r.alias AS alias, r.conRemark AS remark,
                   r.nickname AS nickname, r.type AS type, r.verifyFlag AS verifyFlag
            FROM rcontact r WHERE $where LIMIT $n
        """.trimIndent()
        return try {
            timedQuery(what, sql) {
                val cursor = DbCapture.rawQueryOrThrow(sql, args)
                cursor.use { c -> DbCapture.cursorToMaps(c, n) }
            }
        } catch (e: Throwable) {
            Logger.w("WeChatContactExt: $what 查询失败: ${DbCapture.describe(e)}")
            emptyList()
        }
    }

    private fun readFriendInfos(c: Cursor): List<FriendInfo> {
        val iUser = c.getColumnIndex("username")
        val iAlias = c.getColumnIndex("alias")
        val iRemark = c.getColumnIndex("conRemark")
        val iNick = c.getColumnIndex("nickname")
        val iAvatar = c.getColumnIndex("avatarUrl")
        check(iUser >= 0) { "rcontact 查询结果缺 username 列" }
        val out = ArrayList<FriendInfo>()
        while (c.moveToNext()) {
            out.add(
                FriendInfo(
                    wxid = str(c, iUser),
                    nickname = str(c, iNick),
                    remark = str(c, iRemark),
                    alias = str(c, iAlias),
                    avatarUrl = str(c, iAvatar)
                )
            )
        }
        return out
    }

    private fun str(c: Cursor, index: Int): String =
        if (index < 0) "" else (runCatching { c.getString(index) }.getOrNull() ?: "")

    // ===== 字段直读(走既有 getContactInfo 的字段集) =====

    private fun infoField(wxid: String, key: String): Any? {
        if (wxid.isEmpty()) return null
        return runCatching { WeChatContacts.getContactInfo(wxid) }.getOrNull()?.get(key)
    }

    fun contactPyInitial(wxid: String): String = infoField(wxid, "pyInitial") as? String ?: ""
    fun contactQuanPin(wxid: String): String = infoField(wxid, "quanPin") as? String ?: ""
    fun contactVerifyFlag(wxid: String): Int =
        (infoField(wxid, "verifyFlag") as? Number)?.toInt() ?: -1
    fun contactLabelIdsRaw(wxid: String): String =
        infoField(wxid, "labelIds") as? String ?: ""
    fun contactLabelIdList(wxid: String): List<Int> =
        contactLabelIdsRaw(wxid).split(",").mapNotNull { it.trim().toIntOrNull() }
    fun contactEncryptWxid(wxid: String): String =
        infoField(wxid, "encryptUsername") as? String ?: ""
    fun contactAvatarBig(wxid: String): String =
        infoField(wxid, "avatarUrlBig") as? String ?: ""

    /** 按字段名取联系人字段(字段名同 getContactInfo 返回的键)。 */
    fun contactField(wxid: String, field: String): Any? = infoField(wxid, field)

    /** 是否认证号(rcontact.verifyFlag != 0;公众号/服务号的认证标记)。 */
    fun isVerifiedAccount(wxid: String): Boolean = contactVerifyFlag(wxid).let { it > 0 }

    // ===== 好友分类 =====

    fun getFriendsWithRemark(limit: Int): List<FriendInfo> =
        friendListWhere("getFriendsWithRemark", "r.conRemark != ''", emptyArray(), limit)

    fun getFriendsWithoutRemark(limit: Int): List<FriendInfo> =
        // conRemark 为 NULL 的行既不满足 = '' 也不满足 != '',不加 IS NULL 会两边都漏
        friendListWhere(
            "getFriendsWithoutRemark", "(r.conRemark IS NULL OR r.conRemark = '')",
            emptyArray(), limit
        )

    fun countFriendsWithRemark(): Int =
        countWhere("countFriendsWithRemark", "$FRIEND_WHERE AND r.conRemark != ''", emptyArray())

    fun countFriendsWithoutRemark(): Int =
        countWhere(
            "countFriendsWithoutRemark",
            "$FRIEND_WHERE AND (r.conRemark IS NULL OR r.conRemark = '')", emptyArray()
        )

    fun getFriendsByPyInitial(initial: String, limit: Int): List<FriendInfo> {
        val ini = initial.trim().uppercase()
        if (ini.isEmpty()) return emptyList()
        return friendListWhere(
            "getFriendsByPyInitial", "r.pyInitial = ?", arrayOf(ini), limit
        )
    }

    fun getContactsByPyInitial(initial: String, limit: Int): List<Map<String, Any?>> {
        val ini = initial.trim().uppercase()
        if (ini.isEmpty()) return emptyList()
        return contactMaps(
            "getContactsByPyInitial", "r.pyInitial = ?", arrayOf(ini), limit
        )
    }

    /** 有标签的好友数(contactLabelIds 非空)。 */
    fun countLabeledFriends(): Int = countWhere(
        "countLabeledFriends",
        "$FRIEND_WHERE AND r.contactLabelIds IS NOT NULL AND r.contactLabelIds != ''",
        emptyArray()
    )

    // ===== 认证号 / 企业互通 / 已删除联系人 =====

    fun getVerifiedAccountList(limit: Int): List<Map<String, Any?>> = contactMaps(
        "getVerifiedAccountList",
        "r.verifyFlag != 0 AND r.username NOT LIKE '%@chatroom'",
        emptyArray(), limit
    )

    fun getVerifiedAccountCount(): Int = countWhere(
        "getVerifiedAccountCount",
        "r.verifyFlag != 0 AND r.username NOT LIKE '%@chatroom'", emptyArray()
    )

    fun getOpenImContactList(limit: Int): List<Map<String, Any?>> = contactMaps(
        "getOpenImContactList", "r.username LIKE '%@openim'", emptyArray(), limit
    )

    fun getOpenImContactCount(): Int =
        countWhere("getOpenImContactCount", "r.username LIKE '%@openim'", emptyArray())

    /** 已删除/假好友(type 含删除位 32,好友过滤里被排除的那批)。 */
    fun getDeletedContactList(limit: Int): List<Map<String, Any?>> = contactMaps(
        "getDeletedContactList",
        "(r.type & 32) != 0 AND r.username NOT LIKE '%@chatroom'",
        emptyArray(), limit
    )

    fun getDeletedContactCount(): Int = countWhere(
        "getDeletedContactCount",
        "(r.type & 32) != 0 AND r.username NOT LIKE '%@chatroom'", emptyArray()
    )

    /** 黑名单人数(计数版 getBlackList)。 */
    fun countBlacklisted(): Int =
        countWhere("countBlacklisted", "(r.type & 8) != 0", emptyArray())

    // ===== 企业微信群(@im.chatroom) =====

    fun getImChatroomList(): List<GroupInfo> {
        val sql = """
            SELECT r.username AS username, r.nickname AS nickname,
                   IFNULL(cr.memberCount, 0) AS memberCount
            FROM rcontact r
            LEFT JOIN chatroom cr ON r.username = cr.chatroomname
            WHERE r.username LIKE '%@im.chatroom'
        """.trimIndent()
        return try {
            timedQuery("getImChatroomList", sql) {
                val cursor = DbCapture.rawQueryOrThrow(sql, emptyArray())
                cursor.use { c ->
                    val out = ArrayList<GroupInfo>()
                    val iUser = c.getColumnIndex("username")
                    val iNick = c.getColumnIndex("nickname")
                    val iCount = c.getColumnIndex("memberCount")
                    while (c.moveToNext()) {
                        out.add(
                            GroupInfo(
                                roomId = str(c, iUser), name = str(c, iNick),
                                avatarUrl = "",
                                memberCount = if (iCount >= 0) c.getInt(iCount) else 0
                            )
                        )
                    }
                    out
                }
            }
        } catch (e: Throwable) {
            Logger.w("WeChatContactExt: getImChatroomList 失败: ${DbCapture.describe(e)}")
            emptyList()
        }
    }

    fun getImChatroomCount(): Int =
        countWhere("getImChatroomCount", "r.username LIKE '%@im.chatroom'", emptyArray())

    // ===== 标签补全 =====

    fun getLabelIdByName(name: String): Int =
        runCatching { WeChatContacts.getContactLabelIdByName(name) }.getOrNull() ?: -1

    fun getLabelNameById(labelId: Int): String =
        runCatching { WeChatContacts.getContactLabelList() }.getOrDefault(emptyList())
            .firstOrNull { it.getLabelID() == labelId }?.getLabelName() ?: ""

    fun getAllLabelIds(): List<Int> =
        runCatching { WeChatContacts.getContactLabelList() }.getOrDefault(emptyList())
            .map { it.getLabelID() }

    fun getLabelCount(): Int =
        runCatching { WeChatContacts.getContactLabelList() }.getOrDefault(emptyList()).size

    /** 成员最多的标签(labelId/labelName/count);无标签返 null。 */
    fun getMostUsedLabel(): Map<String, Any?>? {
        val labels = runCatching { WeChatContacts.getContactLabelList() }
            .getOrDefault(emptyList())
        if (labels.isEmpty()) return null
        var best: Map<String, Any?>? = null
        var bestCount = -1
        for (label in labels) {
            val count = runCatching {
                WeChatContacts.getLabelMemberCount(label.getLabelID().toString())
            }.getOrDefault(0)
            if (count > bestCount) {
                bestCount = count
                best = linkedMapOf<String, Any?>(
                    "labelId" to label.getLabelID(),
                    "labelName" to label.getLabelName(),
                    "count" to count
                )
            }
        }
        return best
    }

    // ===== 好友申请(fmessage_msginfo) =====

    /** 好友申请原始行列表(SELECT *,列名以游标为准)。 */
    fun getFriendRequestList(limit: Int): List<Map<String, Any?>> {
        val n = limit.coerceIn(1, 200)
        val sql = "SELECT * FROM fmessage_msginfo WHERE isSend = 0 ORDER BY rowid DESC LIMIT $n"
        return try {
            timedQuery("getFriendRequestList", sql) {
                val cursor = DbCapture.rawQueryOrThrow(sql, emptyArray())
                cursor.use { c -> DbCapture.cursorToMaps(c, n) }
            }
        } catch (e: Throwable) {
            Logger.w("WeChatContactExt: getFriendRequestList 失败: ${DbCapture.describe(e)}")
            emptyList()
        }
    }

    /** 好友申请的 msgContent 原文列表(口径同 getNewFriendList 的取数)。 */
    fun getFriendRequestMessages(limit: Int): List<String> {
        val n = limit.coerceIn(1, 200)
        val sql = "SELECT msgContent FROM fmessage_msginfo WHERE isSend = 0 " +
            "ORDER BY rowid DESC LIMIT $n"
        return try {
            timedQuery("getFriendRequestMessages", sql) {
                val cursor = DbCapture.rawQueryOrThrow(sql, emptyArray())
                cursor.use { c ->
                    val out = ArrayList<String>()
                    while (c.moveToNext()) out.add(c.getString(0) ?: "")
                    out
                }
            }
        } catch (e: Throwable) {
            Logger.w(
                "WeChatContactExt: getFriendRequestMessages 失败: ${DbCapture.describe(e)}"
            )
            emptyList()
        }
    }

    // ===== 群字段直读(走既有 getChatroomInfo) =====

    private fun roomField(roomId: String, key: String): Any? {
        if (roomId.isEmpty()) return null
        return runCatching { WeChatContacts.getChatroomInfo(roomId) }.getOrNull()?.get(key)
    }

    fun groupNotice(roomId: String): String = roomField(roomId, "notice") as? String ?: ""
    fun groupNoticeEditor(roomId: String): String =
        roomField(roomId, "noticeEditor") as? String ?: ""
    fun groupNoticeTime(roomId: String): Long =
        (roomField(roomId, "noticeTime") as? Number)?.toLong() ?: 0L
    fun groupName(roomId: String): String = roomField(roomId, "name") as? String ?: ""
    fun groupOwnerName(roomId: String): String {
        val owner = runCatching { WeChatContacts.getGroupOwner(roomId) }.getOrDefault("")
        if (owner.isEmpty()) return ""
        return runCatching { WeChatContacts.getDisplayName(owner) }.getOrDefault(owner)
    }
    fun groupAvatarUrl(roomId: String): String =
        runCatching { WeChatContacts.getAvatarUrl(roomId, true) }.getOrDefault("")

    // ===== 我管理的群 / 群总量 =====

    fun getGroupsOwnedBy(wxid: String): List<GroupInfo> {
        if (wxid.isEmpty()) return emptyList()
        val sql = """
            SELECT r.username AS username, r.nickname AS nickname,
                   IFNULL(cr.memberCount, 0) AS memberCount
            FROM chatroom cr
            LEFT JOIN rcontact r ON r.username = cr.chatroomname
            WHERE cr.roomowner = ?
        """.trimIndent()
        return try {
            timedQuery("getGroupsOwnedBy", sql) {
                val cursor = DbCapture.rawQueryOrThrow(sql, arrayOf(wxid))
                cursor.use { c ->
                    val out = ArrayList<GroupInfo>()
                    val iUser = c.getColumnIndex("username")
                    val iNick = c.getColumnIndex("nickname")
                    val iCount = c.getColumnIndex("memberCount")
                    while (c.moveToNext()) {
                        out.add(
                            GroupInfo(
                                roomId = str(c, iUser), name = str(c, iNick),
                                avatarUrl = "",
                                memberCount = if (iCount >= 0) c.getInt(iCount) else 0
                            )
                        )
                    }
                    out
                }
            }
        } catch (e: Throwable) {
            Logger.w("WeChatContactExt: getGroupsOwnedBy 失败: ${DbCapture.describe(e)}")
            emptyList()
        }
    }

    fun getMyOwnedGroups(): List<GroupInfo> = getGroupsOwnedBy(SelfInfo.wxId)

    fun countGroupsOwnedBy(wxid: String): Int {
        if (wxid.isEmpty()) return -1
        val sql = "SELECT COUNT(*) FROM chatroom WHERE roomowner = ?"
        return try {
            timedQuery("countGroupsOwnedBy", sql) {
                val cursor = DbCapture.rawQueryOrThrow(sql, arrayOf(wxid))
                cursor.use { c -> if (c.moveToFirst()) c.getInt(0) else 0 }
            }
        } catch (e: Throwable) {
            Logger.w("WeChatContactExt: countGroupsOwnedBy 失败: ${DbCapture.describe(e)}")
            -1
        }
    }

    /** 成员最多的群(roomId/name/memberCount);无群返 null。 */
    fun getBiggestGroup(): Map<String, Any?>? {
        val sql = """
            SELECT cr.chatroomname AS roomId, r.nickname AS name,
                   IFNULL(cr.memberCount, 0) AS memberCount
            FROM chatroom cr
            LEFT JOIN rcontact r ON r.username = cr.chatroomname
            ORDER BY memberCount DESC LIMIT 1
        """.trimIndent()
        return try {
            timedQuery("getBiggestGroup", sql) {
                val cursor = DbCapture.rawQueryOrThrow(sql, emptyArray())
                cursor.use { c ->
                    if (!c.moveToFirst()) {
                        null
                    } else {
                        linkedMapOf<String, Any?>(
                            "roomId" to str(c, c.getColumnIndex("roomId")),
                            "name" to str(c, c.getColumnIndex("name")),
                            "memberCount" to c.getInt(c.getColumnIndex("memberCount"))
                        )
                    }
                }
            }
        } catch (e: Throwable) {
            Logger.w("WeChatContactExt: getBiggestGroup 失败: ${DbCapture.describe(e)}")
            null
        }
    }

    /** 所有群的成员总数(chatroom.memberCount 求和)。 */
    fun getGroupTotalMembers(): Int {
        val sql = "SELECT IFNULL(SUM(memberCount), 0) FROM chatroom"
        return try {
            timedQuery("getGroupTotalMembers", sql) {
                val cursor = DbCapture.rawQueryOrThrow(sql, emptyArray())
                cursor.use { c -> if (c.moveToFirst()) c.getInt(0) else 0 }
            }
        } catch (e: Throwable) {
            Logger.w("WeChatContactExt: getGroupTotalMembers 失败: ${DbCapture.describe(e)}")
            -1
        }
    }

    /** 群总数(chatroom 全表行数,与 getGroupTotalMembers 的求和口径同表)。 */
    private fun countChatrooms(): Int {
        val sql = "SELECT COUNT(*) FROM chatroom"
        return try {
            timedQuery("countChatrooms", sql) {
                val cursor = DbCapture.rawQueryOrThrow(sql, emptyArray())
                cursor.use { c -> if (c.moveToFirst()) c.getInt(0) else 0 }
            }
        } catch (e: Throwable) {
            Logger.w("WeChatContactExt: countChatrooms 失败: ${DbCapture.describe(e)}")
            -1
        }
    }

    /** 群平均人数;无群返 -1。 */
    fun getAverageGroupSize(): Double {
        // 分母必须与分子同口径:分子是对 chatroom 全表(含 @im.chatroom)
        // 求和,旧分母 WeChatContacts.getGroupCount 只数 rcontact 的
        // %@chatroom,有企业微信群时分母少计、平均被放大
        val groups = countChatrooms()
        if (groups <= 0) return -1.0
        val total = getGroupTotalMembers()
        if (total < 0) return -1.0
        return total.toDouble() / groups
    }

    // ===== 群成员画像 =====

    fun isGroupMember(roomId: String, wxid: String): Boolean {
        if (roomId.isEmpty() || wxid.isEmpty()) return false
        return runCatching { WeChatContacts.getGroupMemberList(roomId) }
            .getOrDefault(emptyList()).contains(wxid)
    }

    /** 成员在群成员名单里的位置(0 起);不在群返 -1。 */
    fun getGroupMemberIndex(roomId: String, wxid: String): Int {
        if (roomId.isEmpty() || wxid.isEmpty()) return -1
        return runCatching { WeChatContacts.getGroupMemberList(roomId) }
            .getOrDefault(emptyList()).indexOf(wxid)
    }

    fun groupMemberNickname(roomId: String, wxid: String): String =
        // 用双参版:群内显示名优先;单参版忽略 roomId,返的是备注/全局名
        runCatching { WeChatContacts.getFriendName(wxid, roomId) }.getOrDefault("")

    fun groupMemberRemark(roomId: String, wxid: String): String =
        runCatching { WeChatContacts.getFriendRemarkName(wxid) }.getOrDefault("")

    fun groupMemberAvatarUrl(roomId: String, wxid: String): String =
        runCatching { WeChatContacts.getAvatarUrl(wxid, true) }.getOrDefault("")

    /** 单个成员画像:群内昵称/昵称/备注/微信号/头像/是否群主/群内发言数。 */
    fun getGroupMemberInfo(roomId: String, wxid: String): Map<String, Any?>? {
        if (roomId.isEmpty() || wxid.isEmpty()) return null
        if (!isGroupMember(roomId, wxid)) return null
        val displayNames = runCatching {
            WeChatContacts.getGroupMemberDisplayNames(roomId)
        }.getOrDefault(emptyMap())
        val info = runCatching { WeChatContacts.getContactInfo(wxid) }.getOrNull()
        val out = LinkedHashMap<String, Any?>()
        out["wxid"] = wxid
        out["displayName"] = displayNames[wxid] ?: ""
        out["nickname"] = info?.get("nickname") as? String ?: ""
        out["remark"] = info?.get("remark") as? String ?: ""
        out["alias"] = info?.get("alias") as? String ?: ""
        out["avatarUrl"] = info?.get("avatarUrl") as? String ?: ""
        out["isOwner"] = wxid == runCatching {
            WeChatContacts.getGroupOwner(roomId)
        }.getOrDefault("")
        out["msgCount"] = WeChatMsgStats.getGroupMemberMessageCount(roomId, wxid)
        return out
    }

    /** 全群成员画像列表(名单顺序,limit 截断)。 */
    fun getGroupMembersInfo(roomId: String, limit: Int): List<Map<String, Any?>> {
        if (roomId.isEmpty()) return emptyList()
        val members = runCatching { WeChatContacts.getGroupMemberList(roomId) }
            .getOrDefault(emptyList()).take(limit.coerceIn(1, 2000))
        if (members.isEmpty()) return emptyList()
        val displayNames = runCatching {
            WeChatContacts.getGroupMemberDisplayNames(roomId)
        }.getOrDefault(emptyMap())
        val owner = runCatching { WeChatContacts.getGroupOwner(roomId) }.getOrDefault("")
        // 一次 IN 查询拿全员的 rcontact 字段,避免逐人查库
        val placeholders = members.joinToString(",") { "?" }
        val sql = """
            SELECT r.username AS username, r.alias AS alias, r.conRemark AS conRemark,
                   r.nickname AS nickname, i.reserved2 AS avatarUrl
            FROM rcontact r LEFT JOIN img_flag i ON r.username = i.username
            WHERE r.username IN ($placeholders)
        """.trimIndent()
        val byWxid = HashMap<String, Map<String, Any?>>()
        try {
            timedQuery("getGroupMembersInfo", sql) {
                val cursor = DbCapture.rawQueryOrThrow(sql, members.toTypedArray())
                cursor.use { c ->
                    val iUser = c.getColumnIndex("username")
                    val iAlias = c.getColumnIndex("alias")
                    val iRemark = c.getColumnIndex("conRemark")
                    val iNick = c.getColumnIndex("nickname")
                    val iAvatar = c.getColumnIndex("avatarUrl")
                    while (c.moveToNext()) {
                        val wxid = str(c, iUser)
                        byWxid[wxid] = linkedMapOf<String, Any?>(
                            "nickname" to str(c, iNick),
                            "remark" to str(c, iRemark),
                            "alias" to str(c, iAlias),
                            "avatarUrl" to str(c, iAvatar)
                        )
                    }
                }
            }
        } catch (e: Throwable) {
            Logger.w("WeChatContactExt: getGroupMembersInfo 失败: ${DbCapture.describe(e)}")
        }
        return members.map { wxid ->
            val base = byWxid[wxid]
            linkedMapOf<String, Any?>(
                "wxid" to wxid,
                "displayName" to (displayNames[wxid] ?: ""),
                "nickname" to (base?.get("nickname") as? String ?: ""),
                "remark" to (base?.get("remark") as? String ?: ""),
                "alias" to (base?.get("alias") as? String ?: ""),
                "avatarUrl" to (base?.get("avatarUrl") as? String ?: ""),
                "isOwner" to (wxid == owner)
            )
        }
    }

    /** 与某人的共同群名列表(共同群 id 走既有 getCommonGroups)。 */
    fun getCommonGroupNames(wxid: String): List<String> {
        val rooms = runCatching { WeChatContacts.getCommonGroups(wxid) }
            .getOrDefault(emptyList())
        return rooms.map { room ->
            groupName(room).ifEmpty { room }
        }
    }

    fun getCommonGroupCount(wxid: String): Int =
        runCatching { WeChatContacts.getCommonGroups(wxid) }.getOrDefault(emptyList()).size

    // ===== 好友消息量排行(WeKit friendsOrderedByMessageCount 同源) =====

    // ===== 第十四批:联系人/群组合补缺 =====

    /** 按字段名取群详情单字段(字段名同 getChatroomInfo 的 Map 键)。 */
    fun groupField(roomId: String, field: String): Any? =
        runCatching { WeChatContacts.getChatroomInfo(roomId) }.getOrNull()?.get(field)

    /** 某人所在群的 GroupInfo 列表(getGroupsOfMember 的 Bean 版)。 */
    fun getGroupsOfMemberInfos(wxid: String, limit: Int): List<GroupInfo> {
        if (wxid.isEmpty()) return emptyList()
        val ids = runCatching { WeChatContacts.getGroupsOfMember(wxid) }
            .getOrDefault(emptyList())
        val all = runCatching { WeChatContacts.getGroupList() }.getOrDefault(emptyList())
        val byId = all.associateBy { it.getRoomId() }
        return ids.mapNotNull { byId[it] }.take(limit.coerceIn(1, 500))
    }

    /** 群按成员数排行:[{roomId, name, memberCount}]。 */
    fun getChatroomsSortedByMemberCount(limit: Int): List<Map<String, Any?>> {
        val n = limit.coerceIn(1, 500)
        val sql = """
            SELECT chatroomname AS roomId, memberCount AS memberCount
            FROM chatroom ORDER BY memberCount DESC LIMIT $n
        """.trimIndent()
        return try {
            timedQuery("getChatroomsSortedByMemberCount", sql) {
                val cursor = DbCapture.rawQueryOrThrow(sql, emptyArray())
                cursor.use { c ->
                    val rows = DbCapture.cursorToMaps(c, n)
                    rows.map { r ->
                        val roomId = r["roomId"] as? String ?: ""
                        linkedMapOf<String, Any?>(
                            "roomId" to roomId,
                            "name" to groupName(roomId),
                            "memberCount" to r["memberCount"]
                        )
                    }
                }
            }
        } catch (e: Throwable) {
            Logger.w(
                "WeChatContactExt: getChatroomsSortedByMemberCount 失败: " +
                    DbCapture.describe(e)
            )
            emptyList()
        }
    }

    /** 成员数落在 [minCount, maxCount] 的群:[{roomId, name, memberCount}]。 */
    fun getGroupsByMemberCountRange(
        minCount: Int, maxCount: Int, limit: Int
    ): List<Map<String, Any?>> {
        val n = limit.coerceIn(1, 500)
        val sql = """
            SELECT chatroomname AS roomId, memberCount AS memberCount
            FROM chatroom WHERE memberCount >= ? AND memberCount <= ?
            ORDER BY memberCount DESC LIMIT $n
        """.trimIndent()
        return try {
            timedQuery("getGroupsByMemberCountRange", sql) {
                val cursor = DbCapture.rawQueryOrThrow(
                    sql, arrayOf(minCount.toString(), maxCount.toString())
                )
                cursor.use { c ->
                    DbCapture.cursorToMaps(c, n).map { r ->
                        val roomId = r["roomId"] as? String ?: ""
                        linkedMapOf<String, Any?>(
                            "roomId" to roomId,
                            "name" to groupName(roomId),
                            "memberCount" to r["memberCount"]
                        )
                    }
                }
            }
        } catch (e: Throwable) {
            Logger.w(
                "WeChatContactExt: getGroupsByMemberCountRange 失败: " +
                    DbCapture.describe(e)
            )
            emptyList()
        }
    }

    /** 按 rcontact.type 原值列联系人(Map 口径同 contactMaps)。 */
    fun getContactsByType(type: Int, limit: Int): List<Map<String, Any?>> =
        contactMaps("getContactsByType", "r.type = ?", arrayOf(type.toString()), limit)

    fun countContactsByType(type: Int): Int =
        countWhere("countContactsByType", "type = ?", arrayOf(type.toString()))

    /** 某标签下成员的全字段 Map 列表(经 getContactInfo 逐个打包)。 */
    fun getLabelMembersInfo(labelId: Int, limit: Int): List<Map<String, Any?>> {
        val wxids = runCatching { WeChatContacts.getContactByLabelId(labelId.toString()) }
            .getOrDefault(emptyList())
        val out = ArrayList<Map<String, Any?>>()
        for (wxid in wxids) {
            runCatching { WeChatContacts.getContactInfo(wxid) }.getOrNull()?.let { out.add(it) }
            if (out.size >= limit.coerceIn(1, 500)) break
        }
        return out
    }

    /** 好友按「与我的共同群数」排行:[{wxid, nickname, commonGroupCount}]。 */
    fun getFriendsByCommonGroupCount(limit: Int): List<Map<String, Any?>> {
        val friends = runCatching { WeChatContacts.getFriendList() }
            .getOrDefault(emptyList())
        val rows = ArrayList<Map<String, Any?>>()
        for (f in friends) {
            val wxid = f.getWxid()
            val n = runCatching { WeChatContacts.getCommonGroups(wxid) }
                .getOrDefault(emptyList()).size
            if (n > 0) {
                rows.add(
                    linkedMapOf<String, Any?>(
                        "wxid" to wxid,
                        "nickname" to f.getNickname(),
                        "commonGroupCount" to n
                    )
                )
            }
        }
        return rows.sortedByDescending {
            (it["commonGroupCount"] as? Number)?.toInt() ?: 0
        }.take(limit.coerceIn(1, 500))
    }

    /** 群成员按发言量排行 + 成员资料合并:[{wxid, nickname, count}]。 */
    fun getGroupMembersRankedByMsgCount(
        roomId: String, limit: Int
    ): List<Map<String, Any?>> {
        if (roomId.isEmpty()) return emptyList()
        val speakers = runCatching {
            WeChatMsgStats.getGroupTopSpeakers(roomId, limit.coerceIn(1, 500))
        }.getOrDefault(emptyList())
        return speakers.map { s ->
            val wxid = s["wxid"] as? String ?: ""
            linkedMapOf<String, Any?>(
                "wxid" to wxid,
                "nickname" to groupMemberNickname(roomId, wxid),
                "count" to (s["count"] ?: 0)
            )
        }
    }

    /** 好友按历史消息量排行:[{wxid, nickname, remark, msgCount}]。 */
    fun getFriendsByMessageCount(limit: Int): List<Map<String, Any?>> {
        val n = limit.coerceIn(1, 200)
        val sql = """
            SELECT r.username AS wxid, r.nickname AS nickname,
                   r.conRemark AS remark, COUNT(m.msgId) AS msgCount
            FROM rcontact r JOIN message m ON m.talker = r.username
            WHERE $FRIEND_WHERE
            GROUP BY r.username ORDER BY msgCount DESC LIMIT $n
        """.trimIndent()
        return try {
            timedQuery("getFriendsByMessageCount", sql) {
                val cursor = DbCapture.rawQueryOrThrow(sql, emptyArray())
                cursor.use { c -> DbCapture.cursorToMaps(c, n) }
            }
        } catch (e: Throwable) {
            Logger.w(
                "WeChatContactExt: getFriendsByMessageCount 失败: ${DbCapture.describe(e)}"
            )
            emptyList()
        }
    }
}
