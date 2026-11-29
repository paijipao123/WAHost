package simple.hook.webox.core

import android.content.ContentValues
import android.database.Cursor
import me.hd.wauxv.data.bean.MsgInfoBean
import me.hd.wauxv.data.bean.info.ContactLabelBean
import me.hd.wauxv.data.bean.info.FriendInfo
import me.hd.wauxv.data.bean.info.GroupInfo

/**
 * 联系人/群聊数据查询(生态插件 API 的联系人类接口后端)。
 *
 * 取数路线同 Ujhhgtg/WeKit 的 WeDatabaseApi(实证路线):直接在微信主库上跑
 * SQL —— rcontact(联系人主表)/ chatroom(群表)/ img_flag(头像表)。
 * 本工程不自己开库,句柄由 [DbCapture.queryDb] 提供:优先微信存储层的正规
 * SQLiteDatabase(MMKernel.getStorage → CoreStorage → SqliteDB wrapper,
 * 同 WeKit),截获连接只作兜底。
 *
 * 查询失败一律打**真实异常**(类名+message),不向脚本层抛异常(失败返回
 * 空结果/回退值);旧实现把异常吞成「DB 未就绪或表结构不符」的猜测话,
 * 真机全灭时无从定位,禁止重蹈。
 *
 * 好友过滤条件照 WeKit 的 FRIENDS 语句:verifyFlag=0、type 含好友位(1)、
 * 排除黑名单位(8)/免打扰删除位(32)、encryptUsername 非空(真好友)或本人。
 */
object WeChatContacts {

    private const val FRIEND_COLUMNS =
        "r.username AS username, r.alias AS alias, r.conRemark AS conRemark, r.nickname AS nickname"

    /** 慢查询阈值:整段(取句柄 + 查询 + 读完游标)超过它打一条 W 日志。 */
    private const val SLOW_QUERY_MS = 500L

    /**
     * 查询耗时自检(轻量):只在超阈值时打日志(含接口名、SQL 摘要与耗时),
     * 便于真机再卡时直接指认是哪条查询在等连接池/扫大表。正常情况零输出。
     */
    private fun <T> timedQuery(what: String, sql: String, block: () -> T): T {
        val start = System.nanoTime()
        try {
            return block()
        } finally {
            val ms = (System.nanoTime() - start) / 1_000_000
            if (ms > SLOW_QUERY_MS) {
                Logger.w(
                    "WeChatContacts: 慢查询 ${ms}ms [$what] SQL: " +
                        sql.replace(Regex("\\s+"), " ").trim().take(160)
                )
            }
        }
    }

    /** 好友列表(含本人,与 WeKit FRIENDS 语句一致)。查询失败返回空列表并打真实异常。 */
    fun getFriendList(): List<FriendInfo> {
        return try {
            queryFriends(withAvatar = true)
        } catch (e: Throwable) {
            Logger.w(
                "WeChatContacts: getFriendList 带头像查询失败,退回无头像查询: " +
                    DbCapture.describe(e)
            )
            try {
                queryFriends(withAvatar = false)
            } catch (e2: Throwable) {
                Logger.w("WeChatContacts: getFriendList 查询失败: ${DbCapture.describe(e2)}")
                emptyList()
            }
        }
    }

    private fun queryFriends(withAvatar: Boolean): List<FriendInfo> {
        val avatarSelect = if (withAvatar) ", i.reserved2 AS avatarUrl" else ", '' AS avatarUrl"
        val join = if (withAvatar) "LEFT JOIN img_flag i ON r.username = i.username" else ""
        val sql = """
            SELECT $FRIEND_COLUMNS$avatarSelect
            FROM rcontact r $join
            WHERE (r.encryptUsername != '' OR r.username = (SELECT value FROM userinfo WHERE id = 2))
              AND r.verifyFlag = 0
              AND (r.type & 1) != 0 AND (r.type & 8) = 0 AND (r.type & 32) = 0
              AND r.username NOT LIKE '%@chatroom' AND r.username NOT LIKE '%@im.chatroom'
        """.trimIndent()
        return timedQuery(if (withAvatar) "getFriendList(avatar)" else "getFriendList", sql) {
            val cursor = DbCapture.rawQueryOrThrow(sql, emptyArray())
            cursor.use { c -> readFriendInfos(c) }
        }
    }

    /** rcontact(+img_flag) 查询结果 → FriendInfo 列表(列别名口径同 FRIEND_COLUMNS)。 */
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
                    wxid = c.str(iUser),
                    nickname = c.str(iNick),
                    remark = c.str(iRemark),
                    alias = c.str(iAlias),
                    avatarUrl = c.str(iAvatar)
                )
            )
        }
        return out
    }

    /** 群聊列表(rcontact 中 %@chatroom 行 + chatroom 表成员数)。 */
    fun getGroupList(): List<GroupInfo> {
        val sql = """
            SELECT r.username AS username, r.nickname AS nickname,
                   IFNULL(cr.memberCount, 0) AS memberCount
            FROM rcontact r
            LEFT JOIN chatroom cr ON r.username = cr.chatroomname
            WHERE r.username LIKE '%@chatroom'
        """.trimIndent()
        return try {
            timedQuery("getGroupList", sql) {
                val cursor = DbCapture.rawQueryOrThrow(sql, emptyArray())
                val out = ArrayList<GroupInfo>()
                cursor.use { c ->
                    val iUser = c.getColumnIndex("username")
                    val iNick = c.getColumnIndex("nickname")
                    val iCount = c.getColumnIndex("memberCount")
                    check(iUser >= 0) { "群列表查询结果缺 username 列" }
                    while (c.moveToNext()) {
                        out.add(
                            GroupInfo(
                                roomId = c.str(iUser),
                                name = c.str(iNick),
                                avatarUrl = "",
                                memberCount = if (iCount >= 0) c.getInt(iCount) else 0
                            )
                        )
                    }
                }
                out
            }
        } catch (e: Throwable) {
            Logger.w("WeChatContacts: getGroupList 查询失败: ${DbCapture.describe(e)}")
            emptyList()
        }
    }

    /** 群成员 wxid 列表:chatroom.memberlist 以 ';' 分隔(同 WeKit GROUP_MEMBERS)。 */
    fun getGroupMemberList(roomId: String): List<String> {
        if (roomId.isEmpty()) return emptyList()
        val sql = "SELECT memberlist FROM chatroom WHERE chatroomname = ?"
        return try {
            timedQuery("getGroupMemberList", sql) {
                val cursor = DbCapture.rawQueryOrThrow(sql, arrayOf(roomId))
                cursor.use { c ->
                    if (!c.moveToFirst()) {
                        emptyList()
                    } else {
                        val list = c.getString(0) ?: ""
                        list.split(";").filter { it.isNotBlank() }
                    }
                }
            }
        } catch (e: Throwable) {
            Logger.w(
                "WeChatContacts: getGroupMemberList 查询失败 roomId=$roomId: " +
                    DbCapture.describe(e)
            )
            emptyList()
        }
    }

    /**
     * 显示名(单参,WAAuxiliary 语料高频的 getDisplayName(wxid)):
     * 群聊取群名;私聊按 备注 > 昵称 > wxid 回退(同 WeKit getDisplayName)。
     */
    fun getDisplayName(wxid: String): String {
        if (wxid.isEmpty()) return ""
        if (wxid.endsWith("@chatroom") || wxid.endsWith("@im.chatroom")) {
            val nick = querySingleColumn(
                "SELECT nickname FROM rcontact WHERE username = ?", wxid
            )
            return nick?.ifEmpty { wxid } ?: wxid
        }
        val sql = "SELECT conRemark, nickname FROM rcontact WHERE username = ?"
        return try {
            timedQuery("getDisplayName", sql) {
                val cursor = DbCapture.rawQueryOrThrow(sql, arrayOf(wxid))
                cursor.use { c ->
                    if (!c.moveToFirst()) {
                        wxid
                    } else {
                        val remark = c.str(0)
                        if (remark.isNotEmpty()) remark else c.str(1).ifEmpty { wxid }
                    }
                }
            }
        } catch (e: Throwable) {
            Logger.w(
                "WeChatContacts: getDisplayName 查询失败 wxid=$wxid: ${DbCapture.describe(e)}"
            )
            wxid
        }
    }

    /**
     * 群内显示名(双参):优先 chatroom.roomdata 里的成员群昵称
     * (protobuf:ChatRoomData.field1=成员列表,成员 field1=wxid / field2=显示名,
     * 字段号同 WeKit ChatRoomDataProto),取不到回退单参显示名。
     */
    fun getDisplayName(wxid: String, roomId: String): String {
        if (wxid.isEmpty()) return ""
        if (roomId.isNotEmpty()) {
            val inRoom = groupMemberDisplayName(roomId, wxid)
            if (inRoom.isNotEmpty()) return inRoom
        }
        return getDisplayName(wxid)
    }

    private fun groupMemberDisplayName(roomId: String, memberWxid: String): String {
        val sql = "SELECT roomdata FROM chatroom WHERE chatroomname = ?"
        return try {
            timedQuery("getDisplayName(roomdata)", sql) {
                val cursor = DbCapture.rawQueryOrThrow(sql, arrayOf(roomId))
                cursor.use { c ->
                    if (!c.moveToFirst()) {
                        ""
                    } else {
                        val blob = runCatching { c.getBlob(0) }.getOrNull()
                        if (blob == null) "" else parseRoomDataDisplayName(blob, memberWxid)
                    }
                }
            }
        } catch (e: Throwable) {
            Logger.w(
                "WeChatContacts: 查 roomdata 失败 roomId=$roomId: ${DbCapture.describe(e)}"
            )
            ""
        }
    }

    /** 极简 protobuf 遍历:只解 length-delimited 字段,找目标成员的显示名。 */
    private fun parseRoomDataDisplayName(data: ByteArray, memberWxid: String): String {
        return runCatching {
            val top = ProtoReader(data)
            while (top.hasNext()) {
                val (field, wire, len) = top.nextTag() ?: break
                if (field == 1 && wire == 2) {
                    val memberBytes = top.readBytes(len)
                    val member = ProtoReader(memberBytes)
                    var wxid = ""
                    var display = ""
                    while (member.hasNext()) {
                        val (mf, mw, ml) = member.nextTag() ?: break
                        when {
                            mf == 1 && mw == 2 -> wxid = member.readString(ml)
                            mf == 2 && mw == 2 -> display = member.readString(ml)
                            else -> member.skip(mw, ml)
                        }
                    }
                    if (wxid == memberWxid) return display
                } else {
                    top.skip(wire, len)
                }
            }
            ""
        }.getOrElse {
            Logger.w("WeChatContacts: roomdata 解析失败: $it")
            ""
        }
    }

    /** 只支持本场景需要的 wire type(0 varint / 2 length-delimited / 5 / 1)的极简读取器。 */
    private class ProtoReader(private val data: ByteArray) {
        private var pos = 0

        fun hasNext(): Boolean = pos < data.size

        /** 返回 (fieldNumber, wireType, lengthOrMinus)。 */
        fun nextTag(): Triple<Int, Int, Int>? {
            if (pos >= data.size) return null
            val tag = readVarint()
            val field = (tag ushr 3).toInt()
            val wire = (tag and 0x7).toInt()
            val len = if (wire == 2) readVarint().toInt() else -1
            return Triple(field, wire, len)
        }

        fun readBytes(len: Int): ByteArray {
            val end = minOf(pos + len, data.size)
            val out = data.copyOfRange(pos, end)
            pos = end
            return out
        }

        fun readString(len: Int): String = String(readBytes(len), Charsets.UTF_8)

        fun skip(wire: Int, len: Int) {
            when (wire) {
                0 -> readVarint()
                2 -> pos = minOf(pos + len, data.size)
                5 -> pos = minOf(pos + 4, data.size)
                1 -> pos = minOf(pos + 8, data.size)
                else -> pos = data.size
            }
        }

        private fun readVarint(): Long {
            var result = 0L
            var shift = 0
            while (pos < data.size && shift < 64) {
                val b = data[pos++].toInt()
                result = result or ((b and 0x7F).toLong() shl shift)
                if (b and 0x80 == 0) break
                shift += 7
            }
            return result
        }
    }

    // ===== 第二批:好友名家族 / 群成员数 / 头像 / 公众号 / 标签 =====

    private fun isRoomId(s: String): Boolean =
        s.endsWith("@chatroom") || s.endsWith("@im.chatroom")

    /**
     * 生态文档 getFriendDisplayName(friendWxid, roomId) 与 WeKit 的 生态兼容层
     * getFriendDisplayName(groupId, memberId) 参数序相反,语料两种叫法都有。
     * 这里按「哪个参数长得像群 ID」归一,两种序都给对结果。
     */
    private fun splitMemberAndRoom(a: String, b: String): Pair<String, String> =
        if (isRoomId(b) || !isRoomId(a)) a to b else b to a

    /** 查单个联系人的 (昵称, 备注);查不到/失败返回 null 并打真实异常。 */
    private fun queryNameColumns(wxid: String, what: String): Pair<String, String>? {
        val sql = "SELECT nickname, conRemark FROM rcontact WHERE username = ?"
        return try {
            timedQuery(what, sql) {
                val cursor = DbCapture.rawQueryOrThrow(sql, arrayOf(wxid))
                cursor.use { c ->
                    if (!c.moveToFirst()) null else c.str(0) to c.str(1)
                }
            }
        } catch (e: Throwable) {
            Logger.w("WeChatContacts: $what 查询失败 wxid=$wxid: ${DbCapture.describe(e)}")
            null
        }
    }

    /** 取好友昵称(rcontact.nickname);无此好友返回空串(同 WeKit 生态兼容层)。 */
    fun getFriendNickName(wxid: String): String {
        if (wxid.isEmpty()) return ""
        return queryNameColumns(wxid, "getFriendNickName")?.first ?: ""
    }

    /** 取好友备注(rcontact.conRemark);没设备注返回空串(同 WeKit 生态兼容层)。 */
    fun getFriendRemarkName(wxid: String): String {
        if (wxid.isEmpty()) return ""
        return queryNameColumns(wxid, "getFriendRemarkName")?.second ?: ""
    }

    /**
     * 取好友名称(单参):生态文档称「综合名称,按备注、群显示名、好友昵称等
     * 逻辑返回」,与 getDisplayName(wxid) 的口径一致(备注 > 昵称 > wxid),
     * WeKit 的 生态兼容层也是直接转 getDisplayName。
     */
    fun getFriendName(wxid: String): String = getDisplayName(wxid)

    /** 取好友名称(双参):群内显示名 > 备注 > 昵称 > wxid(参数序容错同 splitMemberAndRoom)。 */
    fun getFriendName(wxid: String, roomId: String): String {
        val (member, room) = splitMemberAndRoom(wxid, roomId)
        if (member.isEmpty()) return ""
        if (room.isNotEmpty()) {
            val inRoom = groupMemberDisplayName(room, member)
            if (inRoom.isNotEmpty()) return inRoom
        }
        return getDisplayName(member)
    }

    /** 取好友群内显示名(单参,语料高频):无群上下文,等同 getDisplayName(wxid)。 */
    fun getFriendDisplayName(wxid: String): String = getDisplayName(wxid)

    /**
     * 取好友群内显示名(双参):群昵称(roomdata)> 好友昵称 > wxid
     * (生态文档:取不到群内显示名时回退为好友昵称;参数序容错同 splitMemberAndRoom)。
     */
    fun getFriendDisplayName(wxid: String, roomId: String): String {
        val (member, room) = splitMemberAndRoom(wxid, roomId)
        if (member.isEmpty()) return ""
        if (room.isNotEmpty()) {
            val inRoom = groupMemberDisplayName(room, member)
            if (inRoom.isNotEmpty()) return inRoom
        }
        return getFriendNickName(member).ifEmpty { member }
    }

    /**
     * 群成员数量:优先 chatroom.memberCount 列(同 getGroupList 的取数),
     * 列缺失/为负时退回成员列表长度;查不到群返回 0 并打真实异常。
     */
    fun getGroupMemberCount(roomId: String): Int {
        if (roomId.isEmpty()) return 0
        val sql = "SELECT memberCount FROM chatroom WHERE chatroomname = ?"
        return try {
            val count = timedQuery("getGroupMemberCount", sql) {
                val cursor = DbCapture.rawQueryOrThrow(sql, arrayOf(roomId))
                cursor.use { c ->
                    if (!c.moveToFirst()) -1 else c.getInt(0)
                }
            }
            if (count >= 0) count else getGroupMemberList(roomId).size
        } catch (e: Throwable) {
            Logger.w(
                "WeChatContacts: getGroupMemberCount 查询失败 roomId=$roomId: " +
                    DbCapture.describe(e)
            )
            0
        }
    }

    /** 取头像链接(单参):小图,即 img_flag.reserved2(同 WeKit getAvatarUrl)。 */
    fun getAvatarUrl(username: String): String = getAvatarUrl(username, false)

    /**
     * 取头像链接(双参):img_flag 表 reserved1/reserved2 双列 —— WeKit 只用
     * reserved2 并注为头像 URL;按微信头像存储的通行口径,reserved1 为大图、
     * reserved2 为小图。大图请求时 reserved1 为空退小图,反之亦然,任一列
     * 缺失/查不到返回空串。
     */
    fun getAvatarUrl(username: String, isBigHeadImg: Boolean): String {
        if (username.isEmpty()) return ""
        val sql = "SELECT reserved1, reserved2 FROM img_flag WHERE username = ?"
        return try {
            timedQuery("getAvatarUrl", sql) {
                val cursor = DbCapture.rawQueryOrThrow(sql, arrayOf(username))
                cursor.use { c ->
                    if (!c.moveToFirst()) {
                        ""
                    } else {
                        val big = c.str(0)
                        val small = c.str(1)
                        if (isBigHeadImg) big.ifEmpty { small } else small.ifEmpty { big }
                    }
                }
            }
        } catch (e: Throwable) {
            Logger.w(
                "WeChatContacts: getAvatarUrl 查询失败 username=$username: " +
                    DbCapture.describe(e)
            )
            ""
        }
    }

    /**
     * 公众号列表:rcontact 中 username LIKE 'gh_%' 的行(同 WeKit
     * OFFICIAL_LIST 语句),返回形状与 getFriendList 相同的 FriendInfo。
     */
    fun getOfficialList(): List<FriendInfo> {
        val sql = """
            SELECT $FRIEND_COLUMNS, i.reserved2 AS avatarUrl
            FROM rcontact r
            LEFT JOIN img_flag i ON r.username = i.username
            WHERE r.username LIKE 'gh_%'
        """.trimIndent()
        return try {
            timedQuery("getOfficialList", sql) {
                val cursor = DbCapture.rawQueryOrThrow(sql, emptyArray())
                cursor.use { c -> readFriendInfos(c) }
            }
        } catch (e: Throwable) {
            Logger.w("WeChatContacts: getOfficialList 查询失败: ${DbCapture.describe(e)}")
            emptyList()
        }
    }

    /**
     * 标签列表:ContactLabel 表(labelID / labelName),按名排序
     * (同 WeKit WeContactLabelApi.getAllLabels 的 SQL)。
     */
    fun getContactLabelList(): List<ContactLabelBean> {
        val sql = "SELECT labelID, labelName FROM ContactLabel ORDER BY labelName"
        return try {
            timedQuery("getContactLabelList", sql) {
                val cursor = DbCapture.rawQueryOrThrow(sql, emptyArray())
                val out = ArrayList<ContactLabelBean>()
                cursor.use { c ->
                    val iId = c.getColumnIndex("labelID")
                    val iName = c.getColumnIndex("labelName")
                    check(iId >= 0 && iName >= 0) { "ContactLabel 查询结果缺 labelID/labelName 列" }
                    while (c.moveToNext()) {
                        out.add(ContactLabelBean(c.getInt(iId), c.str(iName)))
                    }
                }
                out
            }
        } catch (e: Throwable) {
            Logger.w(
                "WeChatContacts: getContactLabelList 查询失败: ${DbCapture.describe(e)}"
            )
            emptyList()
        }
    }

    // ===== 第三批:标签反查 / 头像原始值 / 历史消息 =====

    /**
     * 按标签 ID 取联系人 wxid 列表:rcontact.contactLabelIds 是逗号分隔的
     * 标签 ID 串,用首尾补逗号的 LIKE 精确命中单个 ID(同 WeKit
     * WeContactLabelApi.getContactsByLabelId 的 SQL)。
     */
    fun getContactByLabelId(labelId: String): List<String> {
        val id = labelId.trim().toIntOrNull() ?: run {
            Logger.w("WeChatContacts: getContactByLabelId 标签 ID 非数字: $labelId")
            return emptyList()
        }
        val sql = "SELECT username FROM rcontact WHERE ',' || contactLabelIds || ',' LIKE ?"
        return try {
            timedQuery("getContactByLabelId", sql) {
                val cursor = DbCapture.rawQueryOrThrow(sql, arrayOf("%,$id,%"))
                val out = ArrayList<String>()
                cursor.use { c -> while (c.moveToNext()) out.add(c.str(0)) }
                out
            }
        } catch (e: Throwable) {
            Logger.w(
                "WeChatContacts: getContactByLabelId 查询失败 labelId=$labelId: " +
                    DbCapture.describe(e)
            )
            emptyList()
        }
    }

    /** 按标签名取标签 ID(ContactLabel 表按名精确匹配);不存在返回 null。 */
    fun getContactLabelIdByName(labelName: String): Int? {
        if (labelName.isEmpty()) return null
        val sql = "SELECT labelID FROM ContactLabel WHERE labelName = ?"
        return try {
            timedQuery("getContactLabelIdByName", sql) {
                val cursor = DbCapture.rawQueryOrThrow(sql, arrayOf(labelName))
                cursor.use { c -> if (!c.moveToFirst()) null else c.getInt(0) }
            }
        } catch (e: Throwable) {
            Logger.w(
                "WeChatContacts: getContactLabelIdByName 查询失败 name=$labelName: " +
                    DbCapture.describe(e)
            )
            null
        }
    }

    /** 按标签名取联系人 wxid 列表:先名→ID 再走 [getContactByLabelId](同 WeKit)。 */
    fun getContactByLabelName(labelName: String): List<String> {
        val id = getContactLabelIdByName(labelName) ?: return emptyList()
        return getContactByLabelId(id.toString())
    }

    /**
     * img_flag 原始值(诊断用):返回 "reserved1=<值> reserved2=<值>",
     * 无行时返回 "reserved1=<无行> reserved2=<无行>"。第二批真机上
     * getAvatarUrl 对 filehelper 返回空串 —— filehelper 在 img_flag 里
     * 本就可能没有行/没有 URL,靠本方法在真机日志里区分「无数据」与
     * 「查询有误」。失败打真实异常并返回空串。
     */
    fun imgFlagRaw(username: String): String {
        if (username.isEmpty()) return ""
        val sql = "SELECT reserved1, reserved2 FROM img_flag WHERE username = ?"
        return try {
            timedQuery("imgFlagRaw", sql) {
                val cursor = DbCapture.rawQueryOrThrow(sql, arrayOf(username))
                cursor.use { c ->
                    if (!c.moveToFirst()) {
                        "reserved1=<无行> reserved2=<无行>"
                    } else {
                        "reserved1=${c.str(0)} reserved2=${c.str(1)}"
                    }
                }
            }
        } catch (e: Throwable) {
            Logger.w(
                "WeChatContacts: imgFlagRaw 查询失败 username=$username: " +
                    DbCapture.describe(e)
            )
            ""
        }
    }

    /**
     * 历史消息查询(生态queryHistoryMsg):message 表按 talker 取消息,
     * startTime>0 时只取 createTime >= startTime 的(毫秒,与表内单位一致;
     * 生态文档示例传 0 表示不限),isAsc 控制正/倒序,count 夹在 1..500。
     * 行经 ContentValues → MsgInfoModel → MsgInfoBean 映射,与 onHandleMsg
     * 分发的 bean 同形。列名口径同 WeKit WeDatabaseApi.getMessages
     * (msgId/msgSvrId/type/isSend/createTime/talker/content,另补
     * imgPath/lvbuffer 供 bean 的子结构解析)。
     */
    fun queryHistoryMsg(
        talker: String,
        startTime: Long,
        isAsc: Boolean,
        count: Int
    ): List<MsgInfoBean> {
        if (talker.isEmpty()) return emptyList()
        val limit = count.coerceIn(1, 500)
        val timeCond = if (startTime > 0) " AND createTime >= $startTime" else ""
        val order = if (isAsc) "ASC" else "DESC"
        val sql = """
            SELECT msgId, msgSvrId, type, isSend, createTime, talker, content, imgPath, lvbuffer
            FROM message WHERE talker = ?$timeCond ORDER BY createTime $order LIMIT $limit
        """.trimIndent()
        return try {
            timedQuery("queryHistoryMsg", sql) {
                val cursor = DbCapture.rawQueryOrThrow(sql, arrayOf(talker))
                cursor.use { c -> readMsgBeans(c) }
            }
        } catch (e: Throwable) {
            Logger.w(
                "WeChatContacts: queryHistoryMsg 查询失败 talker=$talker: " +
                    DbCapture.describe(e)
            )
            emptyList()
        }
    }

    /** message 表查询结果 → MsgInfoBean 列表(列口径同 [queryHistoryMsg])。 */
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
                put("talker", c.str(iTalker))
                put("content", c.str(iContent))
                if (iImgPath >= 0) put("imgPath", c.str(iImgPath))
                if (iLv >= 0) {
                    runCatching { c.getBlob(iLv) }.getOrNull()
                        ?.let { put("lvbuffer", it) }
                }
            }
            out.add(MsgInfoBean(MsgInfoModel.fromContentValues(values)))
        }
        return out
    }

    private const val MSG_COLUMNS =
        "msgId, msgSvrId, type, isSend, createTime, talker, content, imgPath, lvbuffer"

    /** 按本地 msgId 查单条消息(扫尾差集;列与映射同 [queryHistoryMsg])。查不到返回 null。 */
    fun getMessageById(msgId: Long): MsgInfoBean? {
        if (msgId <= 0) return null
        val sql = "SELECT $MSG_COLUMNS FROM message WHERE msgId = ? LIMIT 1"
        return try {
            timedQuery("getMessageById", sql) {
                val cursor = DbCapture.rawQueryOrThrow(sql, arrayOf(msgId.toString()))
                cursor.use { c -> readMsgBeans(c).firstOrNull() }
            }
        } catch (e: Throwable) {
            Logger.w(
                "WeChatContacts: getMessageById 查询失败 msgId=$msgId: " +
                    DbCapture.describe(e)
            )
            null
        }
    }

    /** 按服务端 msgSvrId 查单条消息(扫尾差集)。查不到返回 null。 */
    fun getMessageBySvrId(svrId: Long): MsgInfoBean? {
        if (svrId <= 0) return null
        val sql = "SELECT $MSG_COLUMNS FROM message WHERE msgSvrId = ? LIMIT 1"
        return try {
            timedQuery("getMessageBySvrId", sql) {
                val cursor = DbCapture.rawQueryOrThrow(sql, arrayOf(svrId.toString()))
                cursor.use { c -> readMsgBeans(c).firstOrNull() }
            }
        } catch (e: Throwable) {
            Logger.w(
                "WeChatContacts: getMessageBySvrId 查询失败 svrId=$svrId: " +
                    DbCapture.describe(e)
            )
            null
        }
    }

    // ===== 第八批:联系人搜索 / 单个好友 / 计数 / 黑名单 / 新的朋友 =====

    /**
     * 按关键词模糊查好友(昵称 / 备注 / wxid / 微信号 任一包含即命中,
     * 过滤条件同 [getFriendList])。空关键词返回空列表。
     */
    fun searchContacts(keyword: String): List<FriendInfo> {
        val kw = keyword.trim()
        if (kw.isEmpty()) return emptyList()
        return try {
            queryFriendsFiltered(
                extraWhere = "AND (r.nickname LIKE '%' || ? || '%' OR r.conRemark LIKE '%' || ? || '%' " +
                    "OR r.username LIKE '%' || ? || '%' OR r.alias LIKE '%' || ? || '%')",
                args = arrayOf(kw, kw, kw, kw),
                withAvatar = true
            )
        } catch (e: Throwable) {
            Logger.w("WeChatContacts: searchContacts 带头像查询失败,退回无头像: ${DbCapture.describe(e)}")
            try {
                queryFriendsFiltered(
                    extraWhere = "AND (r.nickname LIKE '%' || ? || '%' OR r.conRemark LIKE '%' || ? || '%' " +
                        "OR r.username LIKE '%' || ? || '%' OR r.alias LIKE '%' || ? || '%')",
                    args = arrayOf(kw, kw, kw, kw),
                    withAvatar = false
                )
            } catch (e2: Throwable) {
                Logger.w("WeChatContacts: searchContacts 查询失败: ${DbCapture.describe(e2)}")
                emptyList()
            }
        }
    }

    /** 好友过滤基底 + 附加条件(queryFriends 的参数化版本,供搜索/黑名单复用)。 */
    private fun queryFriendsFiltered(
        extraWhere: String,
        args: Array<String>,
        withAvatar: Boolean
    ): List<FriendInfo> {
        val avatarSelect = if (withAvatar) ", i.reserved2 AS avatarUrl" else ", '' AS avatarUrl"
        val join = if (withAvatar) "LEFT JOIN img_flag i ON r.username = i.username" else ""
        val sql = """
            SELECT $FRIEND_COLUMNS$avatarSelect
            FROM rcontact r $join
            WHERE (r.encryptUsername != '' OR r.username = (SELECT value FROM userinfo WHERE id = 2))
              AND r.verifyFlag = 0
              AND (r.type & 1) != 0 AND (r.type & 8) = 0 AND (r.type & 32) = 0
              AND r.username NOT LIKE '%@chatroom' AND r.username NOT LIKE '%@im.chatroom'
              $extraWhere
        """.trimIndent()
        return timedQuery("queryFriendsFiltered", sql) {
            val cursor = DbCapture.rawQueryOrThrow(sql, args)
            cursor.use { c -> readFriendInfos(c) }
        }
    }

    /** 单个好友的完整 FriendInfo(不过滤黑名单等状态位,查到行即返回);查不到返回 null。 */
    fun getFriendInfo(wxid: String): FriendInfo? {
        if (wxid.isEmpty()) return null
        val sql = """
            SELECT $FRIEND_COLUMNS, i.reserved2 AS avatarUrl
            FROM rcontact r
            LEFT JOIN img_flag i ON r.username = i.username
            WHERE r.username = ?
        """.trimIndent()
        return try {
            timedQuery("getFriendInfo", sql) {
                val cursor = DbCapture.rawQueryOrThrow(sql, arrayOf(wxid))
                cursor.use { c -> readFriendInfos(c).firstOrNull() }
            }
        } catch (e: Throwable) {
            Logger.w("WeChatContacts: getFriendInfo 查询失败 wxid=$wxid: ${DbCapture.describe(e)}")
            null
        }
    }

    /** 好友总数(过滤条件同 [getFriendList],只计数不拉行)。 */
    fun getContactCount(): Int {
        val sql = """
            SELECT COUNT(*) FROM rcontact r
            WHERE (r.encryptUsername != '' OR r.username = (SELECT value FROM userinfo WHERE id = 2))
              AND r.verifyFlag = 0
              AND (r.type & 1) != 0 AND (r.type & 8) = 0 AND (r.type & 32) = 0
              AND r.username NOT LIKE '%@chatroom' AND r.username NOT LIKE '%@im.chatroom'
        """.trimIndent()
        return try {
            timedQuery("getContactCount", sql) {
                val cursor = DbCapture.rawQueryOrThrow(sql, emptyArray())
                cursor.use { c -> if (c.moveToFirst()) c.getInt(0) else 0 }
            }
        } catch (e: Throwable) {
            Logger.w("WeChatContacts: getContactCount 查询失败: ${DbCapture.describe(e)}")
            0
        }
    }

    /**
     * 黑名单列表:rcontact 中 type 含黑名单位(8)的行 —— 好友过滤条件
     * 里 (type & 8) = 0 排除的正是这批(见类头注释的 WeKit FRIENDS
     * 口径),反着查即黑名单。返回 FriendInfo 列表。
     */
    fun getBlackList(): List<FriendInfo> {
        val sql = """
            SELECT $FRIEND_COLUMNS, i.reserved2 AS avatarUrl
            FROM rcontact r
            LEFT JOIN img_flag i ON r.username = i.username
            WHERE (r.type & 8) != 0
              AND r.username NOT LIKE '%@chatroom' AND r.username NOT LIKE '%@im.chatroom'
        """.trimIndent()
        return try {
            timedQuery("getBlackList", sql) {
                val cursor = DbCapture.rawQueryOrThrow(sql, emptyArray())
                cursor.use { c -> readFriendInfos(c) }
            }
        } catch (e: Throwable) {
            Logger.w("WeChatContacts: getBlackList 查询失败: ${DbCapture.describe(e)}")
            emptyList()
        }
    }

    /**
     * 新的朋友申请列表(收到的):fmessage_msginfo 表 isSend=0 的行,
     * 从 msgContent XML 里解出申请人 wxid / ticket / scene(解析口径
     * 与 DbCapture 的好友申请监听一致:encryptusername 优先、
     * fromusername 兜底)。该表在本工程只有 msgContent / isSend 两列
     * 有监听实证,其余字段(时间/状态)无实证口径,故只返回这三项 +
     * 原始 XML(content),按 rowid 倒序最多 200 条。置信度:中低。
     */
    fun getNewFriendList(): List<Map<String, Any?>> {
        val sql = "SELECT msgContent FROM fmessage_msginfo WHERE isSend = 0 ORDER BY rowid DESC LIMIT 200"
        return try {
            timedQuery("getNewFriendList", sql) {
                val cursor = DbCapture.rawQueryOrThrow(sql, emptyArray())
                val out = ArrayList<Map<String, Any?>>()
                cursor.use { c ->
                    while (c.moveToNext()) {
                        val content = c.str(0)
                        if (content.isEmpty()) continue
                        val wxid = xmlAttrOrTag(content, "encryptusername")
                            .ifEmpty { xmlAttrOrTag(content, "fromusername") }
                        if (wxid.isEmpty()) continue
                        val item = LinkedHashMap<String, Any?>()
                        item["wxid"] = wxid
                        item["ticket"] = xmlAttrOrTag(content, "ticket")
                        item["scene"] = xmlAttrOrTag(content, "scene").toIntOrNull() ?: 0
                        item["content"] = content
                        out.add(item)
                    }
                }
                out
            }
        } catch (e: Throwable) {
            Logger.w("WeChatContacts: getNewFriendList 查询失败: ${DbCapture.describe(e)}")
            emptyList()
        }
    }

    // ===== 第九批:联系人全字段 / 群详情 =====

    /**
     * 单个联系人全字段(rcontact + img_flag 一次查回):列口径取两处
     * 实证——本工程既有查询(username/alias/conRemark/nickname/type/
     * verifyFlag/contactLabelIds)+ WeKit WeDatabaseApi.CONTACT_FIELDS
     * 的 pyInitial/quanPin/encryptUsername。查不到返回 null;列与当前
     * 微信版本对不上时 rawQueryOrThrow 抛真实异常,打日志后返回 null。
     */
    fun getContactInfo(wxid: String): Map<String, Any?>? {
        if (wxid.isEmpty()) return null
        val sql = """
            SELECT r.username AS username, r.alias AS alias, r.conRemark AS conRemark,
                   r.nickname AS nickname, r.pyInitial AS pyInitial, r.quanPin AS quanPin,
                   r.encryptUsername AS encryptUsername, r.type AS type,
                   r.verifyFlag AS verifyFlag, r.contactLabelIds AS contactLabelIds,
                   i.reserved1 AS avatarBig, i.reserved2 AS avatarSmall
            FROM rcontact r
            LEFT JOIN img_flag i ON r.username = i.username
            WHERE r.username = ?
        """.trimIndent()
        return try {
            timedQuery("getContactInfo", sql) {
                val cursor = DbCapture.rawQueryOrThrow(sql, arrayOf(wxid))
                cursor.use { c ->
                    if (!c.moveToFirst()) {
                        null
                    } else {
                        val item = LinkedHashMap<String, Any?>()
                        item["wxid"] = c.str(c.getColumnIndex("username"))
                        item["alias"] = c.str(c.getColumnIndex("alias"))
                        item["nickname"] = c.str(c.getColumnIndex("nickname"))
                        item["remark"] = c.str(c.getColumnIndex("conRemark"))
                        item["pyInitial"] = c.str(c.getColumnIndex("pyInitial"))
                        item["quanPin"] = c.str(c.getColumnIndex("quanPin"))
                        item["encryptUsername"] = c.str(c.getColumnIndex("encryptUsername"))
                        val iType = c.getColumnIndex("type")
                        item["type"] = if (iType >= 0) c.getInt(iType) else 0
                        val iVerify = c.getColumnIndex("verifyFlag")
                        item["verifyFlag"] = if (iVerify >= 0) c.getInt(iVerify) else 0
                        item["labelIds"] = c.str(c.getColumnIndex("contactLabelIds"))
                        item["avatarUrl"] = c.str(c.getColumnIndex("avatarSmall"))
                        item["avatarUrlBig"] = c.str(c.getColumnIndex("avatarBig"))
                        item
                    }
                }
            }
        } catch (e: Throwable) {
            Logger.w("WeChatContacts: getContactInfo 查询失败 wxid=$wxid: ${DbCapture.describe(e)}")
            null
        }
    }

    /**
     * 群详情:群主/公告走 chatroom 表(roomowner / chatroomnotice /
     * chatroomnoticePublishTime / chatroomnoticeEditor——SQL 同 WeKit
     * me.hd.wauxv.data.bean.info.GroupData 的构造查询),群名 join
     * rcontact.nickname,人数取 memberCount 列(本工程既有口径)。
     * 查不到群返回 null。
     */
    fun getChatroomInfo(roomId: String): Map<String, Any?>? {
        if (roomId.isEmpty()) return null
        val sql = """
            SELECT cr.roomowner AS roomowner, cr.chatroomnotice AS chatroomnotice,
                   cr.chatroomnoticePublishTime AS noticeTime,
                   cr.chatroomnoticeEditor AS noticeEditor,
                   cr.memberCount AS memberCount, r.nickname AS nickname
            FROM chatroom cr
            LEFT JOIN rcontact r ON r.username = cr.chatroomname
            WHERE cr.chatroomname = ?
        """.trimIndent()
        return try {
            timedQuery("getChatroomInfo", sql) {
                val cursor = DbCapture.rawQueryOrThrow(sql, arrayOf(roomId))
                cursor.use { c ->
                    if (!c.moveToFirst()) {
                        null
                    } else {
                        val item = LinkedHashMap<String, Any?>()
                        item["roomId"] = roomId
                        item["name"] = c.str(c.getColumnIndex("nickname"))
                        item["owner"] = c.str(c.getColumnIndex("roomowner"))
                        val iCount = c.getColumnIndex("memberCount")
                        item["memberCount"] = if (iCount >= 0) c.getInt(iCount) else 0
                        item["notice"] = c.str(c.getColumnIndex("chatroomnotice"))
                        item["noticeEditor"] = c.str(c.getColumnIndex("noticeEditor"))
                        val iTime = c.getColumnIndex("noticeTime")
                        item["noticeTime"] = if (iTime >= 0) c.getLong(iTime) else 0L
                        item
                    }
                }
            }
        } catch (e: Throwable) {
            Logger.w("WeChatContacts: getChatroomInfo 查询失败 roomId=$roomId: ${DbCapture.describe(e)}")
            null
        }
    }

    // ===== 第十批:联系人/群只读扩展(判定/反查/计数/群成员全量) =====

    /** 查联系人单列整数(type/verifyFlag 等状态列共用);查不到/失败返回 null。 */
    private fun queryContactInt(wxid: String, column: String, what: String): Int? {
        if (wxid.isEmpty()) return null
        val sql = "SELECT $column FROM rcontact WHERE username = ?"
        return try {
            timedQuery(what, sql) {
                val cursor = DbCapture.rawQueryOrThrow(sql, arrayOf(wxid))
                cursor.use { c -> if (!c.moveToFirst()) null else c.getInt(0) }
            }
        } catch (e: Throwable) {
            Logger.w("WeChatContacts: $what 查询失败 wxid=$wxid: ${DbCapture.describe(e)}")
            null
        }
    }

    /** 联系人行是否存在(rcontact 有行即 true,含公众号/群/陌生人行)。 */
    fun contactExists(wxid: String): Boolean {
        if (wxid.isEmpty()) return false
        val sql = "SELECT 1 FROM rcontact WHERE username = ? LIMIT 1"
        return try {
            timedQuery("contactExists", sql) {
                val cursor = DbCapture.rawQueryOrThrow(sql, arrayOf(wxid))
                cursor.use { c -> c.moveToFirst() }
            }
        } catch (e: Throwable) {
            Logger.w("WeChatContacts: contactExists 查询失败 wxid=$wxid: ${DbCapture.describe(e)}")
            false
        }
    }

    /** 联系人原始 type 位掩码(判定好友/黑名单/免打扰删除等状态位的原始数据);查不到返回 -1。 */
    fun getContactType(wxid: String): Int = queryContactInt(wxid, "type", "getContactType") ?: -1

    /**
     * 是否真好友:行存在且命中好友口径(verifyFlag=0、type 含好友位 1、
     * 不含黑名单位 8 与删除位 32、有 encryptUsername 或本人)——与
     * [getFriendList] 的过滤条件同源,只是落到单个 wxid 上。
     */
    fun isFriend(wxid: String): Boolean {
        if (wxid.isEmpty()) return false
        val sql = """
            SELECT 1 FROM rcontact r
            WHERE r.username = ?
              AND (r.encryptUsername != '' OR r.username = (SELECT value FROM userinfo WHERE id = 2))
              AND r.verifyFlag = 0
              AND (r.type & 1) != 0 AND (r.type & 8) = 0 AND (r.type & 32) = 0
              AND r.username NOT LIKE '%@chatroom' AND r.username NOT LIKE '%@im.chatroom'
            LIMIT 1
        """.trimIndent()
        return try {
            timedQuery("isFriend", sql) {
                val cursor = DbCapture.rawQueryOrThrow(sql, arrayOf(wxid))
                cursor.use { c -> c.moveToFirst() }
            }
        } catch (e: Throwable) {
            Logger.w("WeChatContacts: isFriend 查询失败 wxid=$wxid: ${DbCapture.describe(e)}")
            false
        }
    }

    /** 是否在黑名单:type 含黑名单位(8)即 true(口径同 [getBlackList])。 */
    fun isBlacklisted(wxid: String): Boolean {
        val type = getContactType(wxid)
        return type >= 0 && (type and 8) != 0
    }

    /** 取微信号(rcontact.alias);没设微信号/查不到返回空串。 */
    fun getAlias(wxid: String): String {
        if (wxid.isEmpty()) return ""
        return querySingleColumn("SELECT alias FROM rcontact WHERE username = ?", wxid) ?: ""
    }

    /** 按微信号反查 wxid(rcontact.alias 精确匹配);查不到返回空串。 */
    fun getWxidByAlias(alias: String): String {
        if (alias.isEmpty()) return ""
        return querySingleColumn("SELECT username FROM rcontact WHERE alias = ?", alias) ?: ""
    }

    /** 按昵称反查 wxid(rcontact.nickname 精确匹配,多命中取首行);查不到返回空串。 */
    fun getWxidByNickname(nickname: String): String {
        if (nickname.isEmpty()) return ""
        return querySingleColumn(
            "SELECT username FROM rcontact WHERE nickname = ?", nickname
        ) ?: ""
    }

    /** 某联系人的标签名列表:contactLabelIds(逗号分隔)→ ContactLabel 名映射,保序去空。 */
    fun getContactLabelNames(wxid: String): List<String> {
        if (wxid.isEmpty()) return emptyList()
        val idsRaw = querySingleColumn(
            "SELECT contactLabelIds FROM rcontact WHERE username = ?", wxid
        ) ?: return emptyList()
        val ids = idsRaw.split(",").mapNotNull { it.trim().toIntOrNull() }
        if (ids.isEmpty()) return emptyList()
        val nameById = getContactLabelList().associate { it.getLabelID() to it.getLabelName() }
        return ids.mapNotNull { nameById[it] }
    }

    /** 某标签下的联系人数(计数版 [getContactByLabelId],不拉行)。 */
    fun getLabelMemberCount(labelId: String): Int {
        val id = labelId.trim().toIntOrNull() ?: run {
            Logger.w("WeChatContacts: getLabelMemberCount 标签 ID 非数字: $labelId")
            return 0
        }
        val sql = "SELECT COUNT(*) FROM rcontact WHERE ',' || contactLabelIds || ',' LIKE ?"
        return try {
            timedQuery("getLabelMemberCount", sql) {
                val cursor = DbCapture.rawQueryOrThrow(sql, arrayOf("%,$id,%"))
                cursor.use { c -> if (c.moveToFirst()) c.getInt(0) else 0 }
            }
        } catch (e: Throwable) {
            Logger.w(
                "WeChatContacts: getLabelMemberCount 查询失败 labelId=$labelId: " +
                    DbCapture.describe(e)
            )
            0
        }
    }

    /** 群聊总数(rcontact 中 %@chatroom 行计数,口径同 [getGroupList])。 */
    fun getGroupCount(): Int = countContactsWhere("r.username LIKE '%@chatroom'", "getGroupCount")

    /** 公众号总数(rcontact 中 gh_% 行计数,口径同 [getOfficialList])。 */
    fun getOfficialCount(): Int = countContactsWhere("r.username LIKE 'gh_%'", "getOfficialCount")

    private fun countContactsWhere(where: String, what: String): Int {
        val sql = "SELECT COUNT(*) FROM rcontact r WHERE $where"
        return try {
            timedQuery(what, sql) {
                val cursor = DbCapture.rawQueryOrThrow(sql, emptyArray())
                cursor.use { c -> if (c.moveToFirst()) c.getInt(0) else 0 }
            }
        } catch (e: Throwable) {
            Logger.w("WeChatContacts: $what 查询失败: ${DbCapture.describe(e)}")
            0
        }
    }

    /** 群主 wxid(chatroom.roomowner 列,口径同 [getChatroomInfo]);查不到返回空串。 */
    fun getGroupOwner(roomId: String): String {
        if (roomId.isEmpty()) return ""
        return querySingleColumn(
            "SELECT roomowner FROM chatroom WHERE chatroomname = ?", roomId
        ) ?: ""
    }

    /** 是否群主(wxid == chatroom.roomowner)。 */
    fun isGroupOwner(roomId: String, wxid: String): Boolean =
        wxid.isNotEmpty() && getGroupOwner(roomId) == wxid

    /**
     * 某成员所在全部群的 roomId 列表:chatroom.memberlist 是 ';' 分隔
     * 的 wxid 串,用 instr 在补齐分隔符的串里找 ';wxid;',避开 LIKE
     * 的下划线通配误伤(wxid 里带下划线)。
     */
    fun getGroupsOfMember(wxid: String): List<String> {
        if (wxid.isEmpty()) return emptyList()
        val sql = "SELECT chatroomname FROM chatroom " +
            "WHERE instr(';' || memberlist || ';', ';' || ? || ';') > 0"
        return try {
            timedQuery("getGroupsOfMember", sql) {
                val cursor = DbCapture.rawQueryOrThrow(sql, arrayOf(wxid))
                val out = ArrayList<String>()
                cursor.use { c -> while (c.moveToNext()) out.add(c.str(0)) }
                out
            }
        } catch (e: Throwable) {
            Logger.w(
                "WeChatContacts: getGroupsOfMember 查询失败 wxid=$wxid: ${DbCapture.describe(e)}"
            )
            emptyList()
        }
    }

    /** 与我共同的群:成员列表同时含对方 wxid 与本人 wxid 的群([getGroupsOfMember] 的交集版)。 */
    fun getCommonGroups(wxid: String): List<String> {
        val self = SelfInfo.wxId
        if (wxid.isEmpty() || self.isEmpty()) return emptyList()
        val sql = "SELECT chatroomname FROM chatroom " +
            "WHERE instr(';' || memberlist || ';', ';' || ? || ';') > 0 " +
            "AND instr(';' || memberlist || ';', ';' || ? || ';') > 0"
        return try {
            timedQuery("getCommonGroups", sql) {
                val cursor = DbCapture.rawQueryOrThrow(sql, arrayOf(wxid, self))
                val out = ArrayList<String>()
                cursor.use { c -> while (c.moveToNext()) out.add(c.str(0)) }
                out
            }
        } catch (e: Throwable) {
            Logger.w(
                "WeChatContacts: getCommonGroups 查询失败 wxid=$wxid: ${DbCapture.describe(e)}"
            )
            emptyList()
        }
    }

    /**
     * 群成员群昵称全量表:解析 chatroom.roomdata protobuf(字段口径同
     * [getDisplayName] 双参版的单成员解析:成员 field1=wxid /
     * field2=群内显示名),返回 wxid → 群昵称(只含设了群昵称的成员)。
     */
    fun getGroupMemberDisplayNames(roomId: String): Map<String, String> {
        if (roomId.isEmpty()) return emptyMap()
        val sql = "SELECT roomdata FROM chatroom WHERE chatroomname = ?"
        return try {
            timedQuery("getGroupMemberDisplayNames", sql) {
                val cursor = DbCapture.rawQueryOrThrow(sql, arrayOf(roomId))
                cursor.use { c ->
                    if (!c.moveToFirst()) {
                        emptyMap()
                    } else {
                        val blob = runCatching { c.getBlob(0) }.getOrNull()
                        if (blob == null) emptyMap() else parseRoomDataAllDisplayNames(blob)
                    }
                }
            }
        } catch (e: Throwable) {
            Logger.w(
                "WeChatContacts: getGroupMemberDisplayNames 查询失败 roomId=$roomId: " +
                    DbCapture.describe(e)
            )
            emptyMap()
        }
    }

    /** roomdata protobuf 全量遍历:收集每个成员的 (wxid, 群昵称)。 */
    private fun parseRoomDataAllDisplayNames(data: ByteArray): Map<String, String> {
        return runCatching {
            val out = LinkedHashMap<String, String>()
            val top = ProtoReader(data)
            while (top.hasNext()) {
                val (field, wire, len) = top.nextTag() ?: break
                if (field == 1 && wire == 2) {
                    val member = ProtoReader(top.readBytes(len))
                    var wxid = ""
                    var display = ""
                    while (member.hasNext()) {
                        val (mf, mw, ml) = member.nextTag() ?: break
                        when {
                            mf == 1 && mw == 2 -> wxid = member.readString(ml)
                            mf == 2 && mw == 2 -> display = member.readString(ml)
                            else -> member.skip(mw, ml)
                        }
                    }
                    if (wxid.isNotEmpty() && display.isNotEmpty()) out[wxid] = display
                } else {
                    top.skip(wire, len)
                }
            }
            out
        }.getOrElse {
            Logger.w("WeChatContacts: roomdata 全量解析失败: $it")
            emptyMap()
        }
    }

    /** 按关键词模糊查群(群名 / roomId 任一包含即命中),返回形状同 [getGroupList]。 */
    fun searchGroups(keyword: String): List<GroupInfo> {
        val kw = keyword.trim()
        if (kw.isEmpty()) return emptyList()
        val sql = """
            SELECT r.username AS username, r.nickname AS nickname,
                   IFNULL(cr.memberCount, 0) AS memberCount
            FROM rcontact r
            LEFT JOIN chatroom cr ON r.username = cr.chatroomname
            WHERE r.username LIKE '%@chatroom'
              AND (r.nickname LIKE '%' || ? || '%' OR r.username LIKE '%' || ? || '%')
        """.trimIndent()
        return try {
            timedQuery("searchGroups", sql) {
                val cursor = DbCapture.rawQueryOrThrow(sql, arrayOf(kw, kw))
                val out = ArrayList<GroupInfo>()
                cursor.use { c ->
                    val iUser = c.getColumnIndex("username")
                    val iNick = c.getColumnIndex("nickname")
                    val iCount = c.getColumnIndex("memberCount")
                    check(iUser >= 0) { "群搜索查询结果缺 username 列" }
                    while (c.moveToNext()) {
                        out.add(
                            GroupInfo(
                                roomId = c.str(iUser),
                                name = c.str(iNick),
                                avatarUrl = "",
                                memberCount = if (iCount >= 0) c.getInt(iCount) else 0
                            )
                        )
                    }
                }
                out
            }
        } catch (e: Throwable) {
            Logger.w("WeChatContacts: searchGroups 查询失败: ${DbCapture.describe(e)}")
            emptyList()
        }
    }

    /** 收到的好友申请总数(fmessage_msginfo isSend=0 计数,口径同 [getNewFriendList])。 */
    fun getFriendRequestCount(): Int {
        val sql = "SELECT COUNT(*) FROM fmessage_msginfo WHERE isSend = 0"
        return try {
            timedQuery("getFriendRequestCount", sql) {
                val cursor = DbCapture.rawQueryOrThrow(sql, emptyArray())
                cursor.use { c -> if (c.moveToFirst()) c.getInt(0) else 0 }
            }
        } catch (e: Throwable) {
            Logger.w(
                "WeChatContacts: getFriendRequestCount 查询失败: ${DbCapture.describe(e)}"
            )
            0
        }
    }

    /** 从 XML 里取属性或标签值(同 DbCapture 的好友申请解析口径)。 */
    private fun xmlAttrOrTag(xml: String, name: String): String {
        Regex("$name\\s*=\\s*\"([^\"]*)\"").find(xml)?.let { return it.groupValues[1] }
        Regex("<$name>(?:<!\\[CDATA\\[)?(.*?)(?:]]>)?</$name>").find(xml)?.let { return it.groupValues[1] }
        return ""
    }

    private fun querySingleColumn(sql: String, arg: String): String? {
        return try {
            timedQuery("querySingleColumn", sql) {
                val cursor = DbCapture.rawQueryOrThrow(sql, arrayOf(arg))
                cursor.use { c ->
                    if (!c.moveToFirst()) null else c.getString(0)
                }
            }
        } catch (e: Throwable) {
            Logger.w("WeChatContacts: 单列查询失败 arg=$arg: ${DbCapture.describe(e)}")
            null
        }
    }

    private fun Cursor.str(index: Int): String =
        if (index < 0) "" else (runCatching { getString(index) }.getOrNull() ?: "")
}
