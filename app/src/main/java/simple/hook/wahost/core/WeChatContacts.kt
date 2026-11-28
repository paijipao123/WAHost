package simple.hook.wahost.core

import android.database.Cursor
import me.hd.wauxv.data.bean.info.FriendInfo
import me.hd.wauxv.data.bean.info.GroupInfo

/**
 * 联系人/群聊数据查询(WA 插件 API 的联系人类接口后端)。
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
            val out = ArrayList<FriendInfo>()
            cursor.use { c ->
                val iUser = c.getColumnIndex("username")
                val iAlias = c.getColumnIndex("alias")
                val iRemark = c.getColumnIndex("conRemark")
                val iNick = c.getColumnIndex("nickname")
                val iAvatar = c.getColumnIndex("avatarUrl")
                check(iUser >= 0) { "rcontact 查询结果缺 username 列" }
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
            }
            out
        }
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
