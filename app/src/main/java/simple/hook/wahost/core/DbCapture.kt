package simple.hook.wahost.core

import android.content.ContentValues
import android.database.Cursor
import de.robv.android.xposed.XC_MethodHook
import de.robv.android.xposed.XposedBridge
import de.robv.android.xposed.XposedHelpers
import java.lang.ref.WeakReference

/**
 * WCDB 数据库捕获与监听。
 *
 * 微信的消息库是 WCDB 的 SQLiteDatabase(com.tencent.wcdb.database.SQLiteDatabase,
 * 旧路径 compat.SQLiteDatabase)。hook 其 insert/update 系列方法可以:
 * 1. 捕获一个真实的数据库连接对象,供防撤回查原消息、插入系统提示、群成员变动对比用
 *    (参考 WeKit WeDatabaseApi 直接持有 db 对象的思路,但这里不自己开库,复用微信的连接);
 * 2. 作为消息分发兜底:MsgInfoStorage 入库方法定位失败时,用 message 表 insert 事件分发;
 * 3. fmessage_msginfo 表 insert → 好友申请回调;chatroom 表 update → 群成员变动回调
 *    (事件推导逻辑参考 WeKit JavaScriptingHook 的数据库监听实现)。
 */
object DbCapture {

    /** 消息兜底分发监听(由 PluginHost 注册)。 */
    var fallbackMsgListener: ((ContentValues) -> Unit)? = null

    /** 好友申请监听:(wxid, ticket, scene, 原始 msgContent)。 */
    var newFriendListener: ((String, String, Int, String) -> Unit)? = null

    /** 群成员变动监听:(type join/left, groupWxid, userWxid)。 */
    var memberChangeListener: ((String, String, String) -> Unit)? = null

    /** 是否启用兜底消息分发(主分发点定位失败时由 HookEntry 打开)。 */
    @Volatile
    var fallbackDispatch = false

    private var dbRef: WeakReference<Any>? = null
    private val hooked = java.util.concurrent.atomic.AtomicBoolean(false)

    /** 捕获到的微信消息库连接(可能为空:微信还没写过库时)。 */
    val db: Any? get() = dbRef?.get()

    fun hook(classLoader: ClassLoader) {
        if (!hooked.compareAndSet(false, true)) return
        val candidates = listOf(
            "com.tencent.wcdb.database.SQLiteDatabase",
            "com.tencent.wcdb.compat.SQLiteDatabase"
        )
        val insertMethods = listOf("insertWithOnConflict", "insert", "replace", "insertOrThrow")
        candidates.forEach { clsName ->
            runCatching {
                val clazz = XposedHelpers.findClass(clsName, classLoader)
                insertMethods.forEach { mn ->
                    runCatching {
                        XposedBridge.hookAllMethods(clazz, mn, object : XC_MethodHook() {
                            override fun afterHookedMethod(param: MethodHookParam) {
                                runCatching { onInsert(param) }
                            }
                        })
                    }
                }
                // chatroom 更新:需要在写入前读旧成员列表,before/after 配对
                listOf("updateWithOnConflict", "update").forEach { mn ->
                    runCatching {
                        XposedBridge.hookAllMethods(clazz, mn, object : XC_MethodHook() {
                            override fun beforeHookedMethod(param: MethodHookParam) {
                                runCatching { onChatroomUpdateBefore(param) }
                            }
                            override fun afterHookedMethod(param: MethodHookParam) {
                                runCatching { onChatroomUpdateAfter(param) }
                            }
                        })
                    }
                }
                Logger.i("DbCapture: 已监听 $clsName")
            }.onFailure { Logger.w("DbCapture: hook $clsName 失败: $it") }
        }
    }

    private fun captureDb(obj: Any) {
        if (dbRef?.get() == null) {
            dbRef = WeakReference(obj)
        }
    }

    private fun onInsert(param: XC_MethodHook.MethodHookParam) {
        val table = param.args.getOrNull(0) as? String ?: return
        val values = param.args.getOrNull(2) as? ContentValues ?: return
        captureDb(param.thisObject)
        when (table) {
            "message" -> {
                if (fallbackDispatch) {
                    fallbackMsgListener?.invoke(values)
                }
            }
            "fmessage_msginfo" -> {
                // 参考 WeKit JavaScriptingHook.onInsert:仅处理收到的(isSend=0)好友申请
                if ((values.getAsInteger("isSend") ?: 0) != 0) return
                val content = values.getAsString("msgContent") ?: return
                val wxid = xmlAttrOrTag(content, "encryptusername")
                    .ifEmpty { xmlAttrOrTag(content, "fromusername") }
                val ticket = xmlAttrOrTag(content, "ticket")
                val scene = xmlAttrOrTag(content, "scene").toIntOrNull() ?: 0
                if (wxid.isNotEmpty()) newFriendListener?.invoke(wxid, ticket, scene, content)
            }
        }
    }

    // ---- chatroom 成员变动(before 读旧名单,after 对比新名单) ----

    private data class PendingRoom(
        val room: String,
        val oldMembers: Set<String>,
        val oldCount: Int
    )

    private val pendingRoom = ThreadLocal<PendingRoom?>()

    private fun onChatroomUpdateBefore(param: XC_MethodHook.MethodHookParam) {
        val table = param.args.getOrNull(0) as? String ?: return
        if (table != "chatroom") return
        val values = param.args.getOrNull(1) as? ContentValues ?: return
        val room = values.getAsString("chatroomname") ?: return
        val newList = values.getAsString("memberlist") ?: return
        if (newList.isBlank()) return
        captureDb(param.thisObject)
        val old = queryRoomMembers(param.thisObject, room) ?: return
        pendingRoom.set(PendingRoom(room, old.first, old.second))
    }

    private fun onChatroomUpdateAfter(param: XC_MethodHook.MethodHookParam) {
        val pending = pendingRoom.get() ?: return
        pendingRoom.remove()
        val values = param.args.getOrNull(1) as? ContentValues ?: return
        val newList = values.getAsString("memberlist") ?: return
        val newCount = values.getAsInteger("memberCount") ?: return
        val newMembers = newList.split(";").filter { it.isNotBlank() }.toSet()
        val listener = memberChangeListener ?: return
        if (newCount > pending.oldCount) {
            (newMembers - pending.oldMembers).forEach { listener("join", pending.room, it) }
        } else if (newCount < pending.oldCount) {
            (pending.oldMembers - newMembers).forEach { listener("left", pending.room, it) }
        }
    }

    private fun queryRoomMembers(dbObj: Any, room: String): Pair<Set<String>, Int>? {
        return runCatching {
            val cursor = rawQueryOn(dbObj, "SELECT memberlist, memberCount FROM chatroom WHERE chatroomname = ?", arrayOf(room))
                ?: return null
            cursor.use { c ->
                if (!c.moveToFirst()) return null
                val list = c.getString(0) ?: ""
                val count = c.getInt(1)
                list.split(";").filter { it.isNotBlank() }.toSet() to count
            }
        }.getOrNull()
    }

    // ---- 通用读写(反射调用 WCDB 的 rawQuery / insert,与 android.database 接口同名) ----

    fun rawQuery(sql: String, args: Array<String>): Cursor? {
        val d = db ?: return null
        return rawQueryOn(d, sql, args)
    }

    private fun rawQueryOn(dbObj: Any, sql: String, args: Array<String>): Cursor? {
        return runCatching {
            val m = Reflect.allMethods(dbObj.javaClass).firstOrNull { mm ->
                mm.name == "rawQuery" && mm.parameterCount == 2 &&
                    mm.parameterTypes[0] == String::class.java
            } ?: return null
            m.invoke(dbObj, sql, args) as? Cursor
        }.getOrNull()
    }

    /** 直接往 message 表插一行(插入系统提示用)。返回是否成功。 */
    fun insertMessageRow(values: ContentValues): Boolean {
        val d = db ?: return false
        return runCatching {
            val m = Reflect.allMethods(d.javaClass).firstOrNull { mm ->
                (mm.name == "insert" || mm.name == "insertWithOnConflict") &&
                    mm.parameterCount >= 3 && mm.parameterTypes[0] == String::class.java
            } ?: return false
            val args: Array<Any?> = if (m.parameterCount == 4) {
                arrayOf("message", null, values, 0)
            } else {
                arrayOf("message", null, values)
            }
            val r = m.invoke(d, *args)
            (r as? Long)?.let { it != -1L } ?: true
        }.getOrElse {
            Logger.w("DbCapture: 插入 message 行失败: $it")
            false
        }
    }

    /** 从 XML 里取属性或标签值(好友申请解析用,同 WeKit 的 extractXmlAttr/extractXmlTag 用法)。 */
    private fun xmlAttrOrTag(xml: String, name: String): String {
        Regex("$name\\s*=\\s*\"([^\"]*)\"").find(xml)?.let { return it.groupValues[1] }
        Regex("<$name>(?:<!\\[CDATA\\[)?(.*?)(?:]]>)?</$name>").find(xml)?.let { return it.groupValues[1] }
        return ""
    }
}
