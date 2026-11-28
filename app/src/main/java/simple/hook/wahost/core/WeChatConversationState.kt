package simple.hook.wahost.core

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
