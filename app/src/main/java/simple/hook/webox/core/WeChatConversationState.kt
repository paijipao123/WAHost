package simple.hook.webox.core

import android.os.Handler
import android.os.Looper
import java.lang.reflect.Modifier
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/**
 * 会话 UI 状态家族(第六批):置顶 / 免打扰 / 清未读 / 未读数 / 聊天信息包。
 *
 * 路线全部移植 Ujhhgtg/WeKit 的 WeConversationApi(定位串见 Targets):
 * - 置顶与清未读走 ConversationStorage 的原生方法(setPlacedTop /
 *   unSetPlacedTop / isPlacedTop / updateUnreadByTalker),由原生代码写
 *   rconversation 并通知会话列表观察者 —— 这组原生通知会同步改列表
 *   adapter,必须在主线程调用(WeKit reloadConversations 的注释实证),
 *   故写操作一律切主线程并等结果;
 * - 会话存储实例走 WeKit WeServiceApi 同款服务链(与 WeChatSender 取
 *   MsgInfoStorage 的路 B 同法):服务管理静态 getService(Class) 以
 *   StorageFeatureService 类为键拿服务实例,再找其上「无参且返回类型
 *   == ConversationStorage 类」的方法;
 * - 免打扰读走存储层(WeKit isDnd 同法):非群看 rcontact.type 的 512
 *   位,群看 lvbuff 里 ChatRoomNotify 字段(第 12 个 LV 字段 == 0 为静音);
 * - 免打扰写走 WeKit 的 ContactStorageLogic 静态方法对(按 wxid 构造
 *   联系人桩后调用,内部发 modContact oplog 同步服务器);群聊的免打扰
 *   是 OpModChatRoomNotify oplog(另一套),本批不做、返回 false 并打日志;
 * - 未读数与 getChatInfo 的计数部分是宿主自创:直接查 rconversation
 *   (unReadCount 列),与微信角标同源。
 */
object WeChatConversationState {

    private val mainHandler = Handler(Looper.getMainLooper())

    @Volatile
    private var storageCache: Any? = null

    /** ConversationStorage 实例(服务链获取,缓存;失败返回 null 并打日志)。 */
    private fun conversationStorage(): Any? {
        storageCache?.let { return it }
        val storageCls = Targets.conversationStorageClass ?: run {
            Logger.w("WeChatConversationState: ConversationStorage 类未定位")
            return null
        }
        val getService = Targets.serviceManagerGetServiceMethod ?: run {
            Logger.w("WeChatConversationState: getService 方法未定位")
            return null
        }
        val serviceCls = Targets.storageFeatureServiceClass ?: run {
            Logger.w("WeChatConversationState: StorageFeatureService 类未定位")
            return null
        }
        val service = runCatching { getService.invoke(null, serviceCls) }.getOrElse {
            Logger.w("WeChatConversationState: getService 调用异常: $it")
            return null
        } ?: run {
            Logger.w("WeChatConversationState: getService(${serviceCls.name}) 返回 null")
            return null
        }
        val storage = runCatching {
            val exact = Reflect.allMethods(service.javaClass).firstOrNull { m ->
                !Modifier.isStatic(m.modifiers) && m.parameterCount == 0 && m.returnType == storageCls
            }
            (exact?.let { runCatching { it.invoke(service) }.getOrNull() })
                ?: Reflect.callFirstMethodReturning(service, storageCls)
        }.getOrElse {
            Logger.w("WeChatConversationState: 在服务实例上取 ConversationStorage 异常: $it")
            null
        } ?: run {
            Logger.w("WeChatConversationState: 服务 ${service.javaClass.name} 上没有返回 ConversationStorage 的无参方法")
            return null
        }
        if (!storageCls.isInstance(storage)) {
            Logger.w("WeChatConversationState: 取到的实例类型不符 ${storage.javaClass.name}")
            return null
        }
        storageCache = storage
        return storage
    }

    /** 在主线程执行 [block] 并同步等结果(会话存储的通知分发要求主线程)。 */
    private fun <T> onMainSync(block: () -> T): T? {
        if (Looper.myLooper() == Looper.getMainLooper()) {
            return runCatching(block).getOrElse {
                Logger.w("WeChatConversationState: 主线程执行异常: $it")
                null
            }
        }
        val latch = CountDownLatch(1)
        var result: T? = null
        mainHandler.post {
            result = runCatching(block).getOrElse {
                Logger.w("WeChatConversationState: 主线程执行异常: $it")
                null
            }
            latch.countDown()
        }
        if (!latch.await(5, TimeUnit.SECONDS)) {
            Logger.w("WeChatConversationState: 等主线程执行超时")
            return null
        }
        return result
    }

    private fun isGroup(talker: String): Boolean =
        talker.endsWith("@chatroom") || talker.endsWith("@im.chatroom")

    // ---- 置顶 ----

    /** 置顶/取消置顶会话(原生 setPlacedTop/unSetPlacedTop,主线程)。 */
    fun setTop(talker: String, top: Boolean): Boolean {
        val method = (if (top) Targets.convSetPlacedTopMethod else Targets.convUnSetPlacedTopMethod)
            ?: run {
                Logger.w("WeChatConversationState: ${if (top) "setPlacedTop" else "unSetPlacedTop"} 未定位")
                return false
            }
        val storage = conversationStorage() ?: return false
        return onMainSync {
            method.invoke(storage, talker)
            true
        } ?: false
    }

    /** 会话是否已置顶(原生 isPlacedTop)。 */
    fun isTop(talker: String): Boolean {
        val method = Targets.convIsPlacedTopMethod ?: run {
            Logger.w("WeChatConversationState: isPlacedTop 未定位")
            return false
        }
        val storage = conversationStorage() ?: return false
        return runCatching { method.invoke(storage, talker) as? Boolean }.getOrNull() ?: false
    }

    // ---- 免打扰 ----

    /**
     * 会话是否免打扰(存储层读,WeKit isDnd 同法):群看 lvbuff 的
     * ChatRoomNotify 字段,非群看 rcontact.type 的 512 位。
     */
    fun isDnd(talker: String): Boolean {
        return try {
            val cursor = DbCapture.rawQuery(
                "SELECT type, lvbuff FROM rcontact WHERE username = ? LIMIT 1",
                arrayOf(talker)
            ) ?: return false
            cursor.use { c ->
                if (!c.moveToFirst()) return false
                if (isGroup(talker)) {
                    val blob = if (!c.isNull(1)) c.getBlob(1) else null
                    parseChatRoomNotify(blob) == 0
                } else {
                    !c.isNull(0) && (c.getInt(0) and 512) != 0
                }
            }
        } catch (e: Throwable) {
            Logger.w("WeChatConversationState: isDnd 查询失败: ${DbCapture.describe(e)}")
            false
        }
    }

    /**
     * 设置免打扰(仅非群:ContactStorageLogic 静态方法对 + 按 wxid 构造的
     * 联系人桩,WeKit setDnd 同法)。群聊走另一套 oplog,本批不支持。
     */
    fun setDnd(talker: String, dnd: Boolean): Boolean {
        if (isGroup(talker)) {
            Logger.w("WeChatConversationState: 群聊免打扰走 OpModChatRoomNotify,本批不支持 talker=$talker")
            return false
        }
        val method = (if (dnd) Targets.convSetDndMethod else Targets.convSetNoDndMethod) ?: run {
            Logger.w("WeChatConversationState: 免打扰${if (dnd) "开启" else "关闭"}方法未定位")
            return false
        }
        // 联系人桩:第一参类型的 (String) 构造(WeKit createInstance(convId) 同法)
        val stubCls = method.parameterTypes[0]
        val stub = runCatching {
            val ctor = stubCls.getDeclaredConstructor(String::class.java).apply { isAccessible = true }
            ctor.newInstance(talker)
        }.getOrElse {
            Logger.w("WeChatConversationState: 构造联系人桩失败 ${stubCls.name}: $it")
            return false
        }
        return runCatching {
            method.invoke(null, stub, true)
            true
        }.getOrElse {
            Logger.w("WeChatConversationState: 免打扰调用失败: $it")
            false
        }
    }

    /** 解析 rcontact.lvbuff 里的 ChatRoomNotify 字段(WeKit parseChatRoomNotify 同法:LV 格式第 12 个字段)。 */
    private fun parseChatRoomNotify(lvbuff: ByteArray?): Int? {
        if (lvbuff == null || lvbuff.size < 2 || lvbuff[0].toInt() != 0x7B) return null
        return runCatching {
            val buf = ByteBuffer.wrap(lvbuff).order(ByteOrder.BIG_ENDIAN)
            buf.position(1) // 跳过 0x7B 头
            fun skipStr() {
                val len = buf.short.toInt() and 0xFFFF
                buf.position(buf.position() + len)
            }
            buf.int          // H
            buf.int          // I
            skipStr()        // J
            buf.long         // K
            buf.int          // L
            skipStr()        // M
            skipStr()        // N
            buf.int          // P
            buf.int          // Q
            skipStr()        // R
            skipStr()        // S
            buf.int          // T (ChatRoomNotify)
        }.getOrNull()
    }

    // ---- 清未读 / 未读数 ----

    /** 清除某会话未读(原生 updateUnreadByTalker,主线程)。 */
    fun markRead(talker: String): Boolean {
        val method = Targets.convUpdateUnreadMethod ?: run {
            Logger.w("WeChatConversationState: updateUnreadByTalker 未定位")
            return false
        }
        val storage = conversationStorage() ?: return false
        return onMainSync {
            method.invoke(storage, talker)
            true
        } ?: false
    }

    /** 清除全部会话未读(先查有未读的会话再逐个原生清除,主线程);返回处理数。 */
    fun markAllRead(): Int {
        val method = Targets.convUpdateUnreadMethod ?: run {
            Logger.w("WeChatConversationState: updateUnreadByTalker 未定位")
            return 0
        }
        val storage = conversationStorage() ?: return 0
        val talkers = ArrayList<String>()
        runCatching {
            DbCapture.rawQuery(
                "SELECT username FROM rconversation WHERE unReadCount > 0 OR unReadMuteCount > 0 OR atCount > 0",
                emptyArray()
            )?.use { c ->
                while (c.moveToNext()) c.getString(0)?.let { talkers.add(it) }
            }
        }.onFailure { Logger.w("WeChatConversationState: 查未读会话失败: ${DbCapture.describe(it)}") }
        if (talkers.isEmpty()) return 0
        return onMainSync {
            var done = 0
            for (t in talkers) {
                if (runCatching { method.invoke(storage, t) }.isSuccess) done++
            }
            done
        } ?: 0
    }

    /** 某会话未读数(自创:查 rconversation.unReadCount,与微信角标同源)。 */
    fun getUnreadCount(talker: String): Int {
        return runCatching {
            val cursor = DbCapture.rawQuery(
                "SELECT unReadCount FROM rconversation WHERE username = ? LIMIT 1",
                arrayOf(talker)
            ) ?: return 0
            cursor.use { c -> if (c.moveToFirst() && !c.isNull(0)) c.getInt(0) else 0 }
        }.getOrElse {
            Logger.w("WeChatConversationState: getUnreadCount 查询失败: ${DbCapture.describe(it)}")
            0
        }
    }

    /** 全部会话未读总数(自创:SUM(unReadCount),不含免打扰会话的静音未读)。 */
    fun getTotalUnreadCount(): Int {
        return runCatching {
            val cursor = DbCapture.rawQuery(
                "SELECT SUM(unReadCount) FROM rconversation",
                emptyArray()
            ) ?: return 0
            cursor.use { c -> if (c.moveToFirst() && !c.isNull(0)) c.getInt(0) else 0 }
        }.getOrElse {
            Logger.w("WeChatConversationState: getTotalUnreadCount 查询失败: ${DbCapture.describe(it)}")
            0
        }
    }

    // ---- 第十批:会话只读统计扩展(rconversation 直查,口径同未读数) ----

    /** 单列聚合查询共用:失败返回 -1(与查到 0 区分)。 */
    private fun conversationAggregate(sql: String, args: Array<String>, what: String): Int {
        return runCatching {
            val cursor = DbCapture.rawQueryOrThrow(sql, args)
            cursor.use { c -> if (c.moveToFirst() && !c.isNull(0)) c.getInt(0) else 0 }
        }.getOrElse {
            Logger.w("WeChatConversationState: $what 查询失败: ${DbCapture.describe(it)}")
            -1
        }
    }

    /** 免打扰会话的静音未读总数(SUM(unReadMuteCount))。 */
    fun getMuteUnreadTotal(): Int =
        conversationAggregate("SELECT SUM(unReadMuteCount) FROM rconversation", emptyArray(), "getMuteUnreadTotal")

    /** 有未读的会话数(COUNT WHERE unReadCount > 0)。 */
    fun getUnreadConversationCount(): Int =
        conversationAggregate(
            "SELECT COUNT(*) FROM rconversation WHERE unReadCount > 0",
            emptyArray(), "getUnreadConversationCount"
        )

    /** 会话总数(rconversation 行数)。 */
    fun getTotalConversationCount(): Int =
        conversationAggregate("SELECT COUNT(*) FROM rconversation", emptyArray(), "getTotalConversationCount")

    /** 有人 @ 我的会话 username 列表(atCount > 0,按会话时间倒序)。 */
    fun getAtMeConversationList(): List<String> {
        return runCatching {
            val cursor = DbCapture.rawQueryOrThrow(
                "SELECT username FROM rconversation WHERE atCount > 0 " +
                    "ORDER BY conversationTime DESC",
                emptyArray()
            )
            val out = ArrayList<String>()
            cursor.use { c -> while (c.moveToNext()) out.add(c.strAt(0)) }
            out
        }.getOrElse {
            Logger.w("WeChatConversationState: getAtMeConversationList 查询失败: ${DbCapture.describe(it)}")
            emptyList()
        }
    }

    /** 某会话的最后活动时间(rconversation.conversationTime,毫秒);无此会话返回 0。 */
    fun getConversationLastTime(talker: String): Long {
        if (talker.isEmpty()) return 0L
        return runCatching {
            val cursor = DbCapture.rawQueryOrThrow(
                "SELECT conversationTime FROM rconversation WHERE username = ? LIMIT 1",
                arrayOf(talker)
            )
            cursor.use { c -> if (c.moveToFirst() && !c.isNull(0)) c.getLong(0) else 0L }
        }.getOrElse {
            Logger.w("WeChatConversationState: getConversationLastTime 查询失败: ${DbCapture.describe(it)}")
            0L
        }
    }

    /** 免打扰会话 username 列表:在 [getConversationList] 行的 isDnd 判定上过滤(判定口径见该处)。 */
    fun getDndConversationList(): List<String> =
        getConversationList().filter { it["isDnd"] == true }
            .mapNotNull { it["username"] as? String }

    // ---- 第八批:会话列表 / 删除会话 ----

    /**
     * 全部会话列表(第八批):一条 SQL 联查 rconversation + rcontact
     * (列口径同 WeKit WeMessageApi.getConversationUnreadStates 的
     * 联查与 Conversation 存储模型字段:username / unReadCount /
     * unReadMuteCount / conversationTime / content / msgType /
     * isSend / flag / attrflag / parentRef,联系人侧 nickname /
     * conRemark / type / lvbuff)。免打扰在行内按 WeKit 同法判定
     * (群看 lvbuff 的 ChatRoomNotify、非群看 type 的 512 位);
     * 置顶逐行调原生 isPlacedTop(存储实例已缓存)。按会话时间
     * 倒序,上限 500 条。每行打包为 Map(键见 ApiBridge 文档)。
     */
    fun getConversationList(): List<Map<String, Any?>> =
        queryConversationList(extraWhere = "", args = emptyArray())

    /** 只含置顶会话的列表(在 [getConversationList] 结果上过滤)。 */
    fun getTopConversations(): List<Map<String, Any?>> =
        getConversationList().filter { it["isTop"] == true }

    /** 按关键词搜会话(会话 id / 显示名 / 最后消息摘要 任一包含即命中)。 */
    fun searchConversation(keyword: String): List<Map<String, Any?>> {
        val kw = keyword.trim()
        if (kw.isEmpty()) return emptyList()
        return queryConversationList(
            extraWhere = "WHERE c.username LIKE '%' || ? || '%' OR r.nickname LIKE '%' || ? || '%' " +
                "OR r.conRemark LIKE '%' || ? || '%' OR c.content LIKE '%' || ? || '%'",
            args = arrayOf(kw, kw, kw, kw)
        )
    }

    private fun queryConversationList(
        extraWhere: String,
        args: Array<String>
    ): List<Map<String, Any?>> {
        val sql = """
            SELECT c.username, c.unReadCount, c.unReadMuteCount, c.conversationTime,
                   c.content, c.msgType, c.isSend, c.flag, c.attrflag, c.parentRef,
                   r.nickname, r.conRemark, r.type, r.lvbuff
            FROM rconversation c
            LEFT JOIN rcontact r ON r.username = c.username
            $extraWhere
            ORDER BY c.conversationTime DESC LIMIT 500
        """.trimIndent()
        return try {
            val cursor = DbCapture.rawQueryOrThrow(sql, args)
            val out = ArrayList<Map<String, Any?>>()
            cursor.use { c ->
                while (c.moveToNext()) {
                    val username = c.strAt(0)
                    if (username.isEmpty()) continue
                    val group = isGroup(username)
                    val nickname = c.strAt(10)
                    val remark = c.strAt(11)
                    val item = LinkedHashMap<String, Any?>()
                    item["username"] = username
                    item["displayName"] = when {
                        group -> nickname.ifEmpty { username }
                        remark.isNotEmpty() -> remark
                        nickname.isNotEmpty() -> nickname
                        else -> username
                    }
                    item["unreadCount"] = c.intAt(1)
                    item["muteUnreadCount"] = c.intAt(2)
                    item["conversationTime"] = c.longAt(3)
                    item["content"] = c.strAt(4)
                    item["msgType"] = c.strAt(5)
                    item["isSend"] = c.intAt(6) != 0
                    item["flag"] = c.longAt(7)
                    item["attrflag"] = c.intAt(8)
                    item["parentRef"] = c.strAt(9)
                    item["isGroup"] = group
                    item["isDnd"] = if (group) {
                        val blob = runCatching {
                            if (c.isNull(13)) null else c.getBlob(13)
                        }.getOrNull()
                        parseChatRoomNotify(blob) == 0
                    } else {
                        (c.intAt(12) and 512) != 0
                    }
                    item["isTop"] = runCatching { isTop(username) }.getOrDefault(false)
                    out.add(item)
                }
            }
            out
        } catch (e: Throwable) {
            Logger.w("WeChatConversationState: 会话列表查询失败: ${DbCapture.describe(e)}")
            emptyList()
        }
    }

    /**
     * 删除会话(第八批):走 ConversationStorage 的原生 delChatContact
     * (Targets.convDeleteMethod)—— 删 rconversation 行并通知列表
     * 观察者,即微信原生「不显示该聊天」,**不删聊天记录**。原生
     * 通知要求主线程,同置顶一组走 onMainSync。
     */
    fun deleteConversation(talker: String): Boolean {
        val method = Targets.convDeleteMethod ?: run {
            Logger.w("WeChatConversationState: delChatContact 未定位,deleteConversation 不可用")
            return false
        }
        val storage = conversationStorage() ?: return false
        return onMainSync {
            method.invoke(storage, talker)
            true
        } ?: false
    }

    private fun android.database.Cursor.strAt(index: Int): String =
        if (isNull(index)) "" else (runCatching { getString(index) }.getOrNull() ?: "")

    private fun android.database.Cursor.intAt(index: Int): Int =
        if (isNull(index)) 0 else runCatching { getInt(index) }.getOrDefault(0)

    private fun android.database.Cursor.longAt(index: Int): Long =
        if (isNull(index)) 0L else runCatching { getLong(index) }.getOrDefault(0L)

    // ---- 聊天信息包(自创) ----

    /**
     * getChatInfo(自创):把一个会话的常用信息一次打包返回 —— 显示名、
     * 是否群聊、群成员数(仅群)、未读数、置顶、免打扰。组合自
     * WeChatContacts 查询与本文件的状态读法,无新定位。
     */
    fun getChatInfo(talker: String): Map<String, Any?> {
        val group = isGroup(talker)
        val info = LinkedHashMap<String, Any?>()
        info["username"] = talker
        info["displayName"] = runCatching { WeChatContacts.getDisplayName(talker) }.getOrDefault("")
        info["isGroup"] = group
        info["memberCount"] = if (group) {
            runCatching { WeChatContacts.getGroupMemberCount(talker) }.getOrDefault(0)
        } else {
            0
        }
        info["unreadCount"] = getUnreadCount(talker)
        info["isTop"] = isTop(talker)
        info["isDnd"] = isDnd(talker)
        return info
    }
}
