package simple.hook.webox.core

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
 * 旧路径 compat.SQLiteDatabase)。
 *
 * 查询句柄的来源(优先级从高到低):
 * 1. **存储层正规句柄**(主):同 WeKit WeDatabaseApi 的取法——hook
 *    MMKernel.getStorage() 在微信自己拿到 CoreStorage 时顺手取其 SqliteDB
 *    wrapper 字段,再调 wrapper 的无参方法得到微信存储层正在用的那个
 *    SQLiteDatabase(WeDatabaseApi.kt:330-371);没等到 hook 触发时也可在
 *    查询时直接反射调用 getStorage 懒解析。这块句柄与微信自身读写同源,
 *    是联系人/消息查询的正规通道;
 * 2. insert/update hook 截获的连接对象(兜底):早期版本只靠它查 rcontact
 *    全灭——截获到的是哪个库的连接不受控(微信进程内有多个 WCDB 库),
 *    且在写路径上借连接查询有与聊天 UI 抢连接池的嫌疑(真机出现过主线程
 *    停在 SQLiteConnectionPool.waitForConnection 的 ANR),故只作最后兜底。
 *
 * hook insert/update 系列方法还用于:
 * 1. 作为消息分发兜底:MsgInfoStorage 入库方法定位失败时,用 message 表 insert 事件分发;
 * 2. fmessage_msginfo 表 insert → 好友申请回调;chatroom 表 update → 群成员变动回调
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

    /** 捕获到的微信消息库连接(可能为空:微信还没写过库时)。仅作查询兜底。 */
    val db: Any? get() = dbRef?.get()

    // ---- SNS 库连接(朋友圈在独立的 SnsMicroMsg.db,主库句柄查不到 SnsInfo) ----

    private var snsDbRef: WeakReference<Any>? = null

    /**
     * 截获到的 SNS 库连接:SnsInfo/SnsComment 写事件(insert/update)的
     * thisObject 即 SNS 库的连接对象(路线证据:旧 WeChatKit 的朋友圈
     * 防删就是在 WCDB 连接上按表名 SnsInfo 拦写/删事件)。微信在本进程
     * 写过一次朋友圈表之前为 null,查询方据此打真实原因,不许假装查到。
     */
    fun snsDb(): Any? = snsDbRef?.get()

    /**
     * 外部钩子(如朋友圈删除感知 WeChatSnsGuard)在 SNS 表的 delete/
     * execSQL/update 事件上认出 SNS 库连接时回填捕获——删除事件往往
     * 是本进程第一次碰 SNS 表,只靠 insert/update 截获会漏。
     */
    fun noteSnsConnection(obj: Any) = captureSnsDb(obj)

    /** 在指定连接上查询(删除感知在删除执行前用删除方自己的连接抓快照)。失败抛异常。 */
    fun queryOn(dbObj: Any, sql: String, args: Array<String>): Cursor =
        rawQueryOn(dbObj, sql, args)

    private fun captureSnsDb(obj: Any) {
        if (snsDbRef?.get() == null) {
            snsDbRef = WeakReference(obj)
            Logger.i("DbCapture: SNS 库连接已捕获(${obj.javaClass.name})")
        }
    }

    private fun isSnsTable(table: String): Boolean =
        table == "SnsInfo" || table == "SnsComment"

    // ---- 存储层正规句柄(WeKit WeDatabaseApi 同款链路) ----

    @Volatile
    private var storageDbRef: WeakReference<Any>? = null

    @Volatile
    private var storageDbResolveFailed = false

    private val storageHooked = java.util.concurrent.atomic.AtomicBoolean(false)

    /**
     * 查询应使用的数据库句柄:存储层正规句柄优先,截获连接兜底。
     * 两者都拿不到返回 null(调用方据此打日志,注意与「查询抛异常」区分)。
     */
    fun queryDb(): Any? = storageDb() ?: db

    /** 存储层正规句柄:已缓存直接返回;未缓存则懒解析一次(直接调 getStorage)。 */
    fun storageDb(): Any? {
        storageDbRef?.get()?.let { return it }
        if (storageDbResolveFailed) return null
        return resolveStorageDb()
    }

    /**
     * hook MMKernel.getStorage():微信自己取 CoreStorage 时顺手把其中的
     * SQLiteDatabase 抽出来缓存(同 WeKit WeDatabaseApi.onEnable,WeDatabaseApi.kt:330-336)。
     * 由 [hook] 在 Targets 定位完成后调用;定位不到该方法时静默跳过(懒解析兜底)。
     */
    private fun hookStorageDb() {
        if (!storageHooked.compareAndSet(false, true)) return
        val method = Targets.mmKernelGetStorageMethod ?: run {
            Logger.w("DbCapture: MMKernel getStorage 未定位,存储层句柄改走懒解析")
            return
        }
        runCatching {
            XposedBridge.hookMethod(method, object : XC_MethodHook() {
                override fun afterHookedMethod(param: MethodHookParam) {
                    if (storageDbRef?.get() != null) return
                    val storage = param.result ?: return
                    runCatching { extractDbFromCoreStorage(storage) }
                        .onFailure { Logger.w("DbCapture: 从 CoreStorage 抽取 DB 失败: ${describe(it)}") }
                }
            })
            Logger.i("DbCapture: 已监听 MMKernel getStorage(存储层 DB 句柄)")
        }.onFailure { Logger.w("DbCapture: 监听 getStorage 失败: ${describe(it)}") }
    }

    /** 直接反射调用 MMKernel.getStorage() 懒解析存储层句柄(hook 触发前的兜底)。 */
    @Synchronized
    private fun resolveStorageDb(): Any? {
        storageDbRef?.get()?.let { return it }
        val method = Targets.mmKernelGetStorageMethod ?: run {
            storageDbResolveFailed = true
            Logger.w("DbCapture: MMKernel getStorage 未定位,无法解析存储层 DB 句柄")
            return null
        }
        return runCatching {
            val storage = method.invoke(null)
                ?: throw IllegalStateException("getStorage 返回 null(内核未初始化?)")
            extractDbFromCoreStorage(storage)
        }.getOrElse {
            // 内核可能只是还没初始化完,不把失败钉死:下次查询再试,但打真实异常
            Logger.w("DbCapture: 解析存储层 DB 句柄失败: ${describe(it)}")
            null
        }
    }

    /**
     * CoreStorage → SqliteDB wrapper 字段 → wrapper 无参方法 → SQLiteDatabase
     * (同 WeKit WeDatabaseApi.initializeDatabase,WeDatabaseApi.kt:357-371:
     * 字段类型 == wrapper 类或其首个接口;方法为无参且返回 SQLiteDatabase)。
     * 成功后回填缓存并返回;任一环失败抛异常,由调用方打日志。
     */
    private fun extractDbFromCoreStorage(storage: Any): Any? {
        val wrapperCls = Targets.sqliteDbWrapperClass
            ?: throw IllegalStateException("SqliteDB wrapper 类未定位")
        val field = Reflect.allFields(storage.javaClass).firstOrNull { f ->
            f.type == wrapperCls || f.type == wrapperCls.interfaces.firstOrNull()
        } ?: throw IllegalStateException(
            "CoreStorage(${storage.javaClass.name}) 上找不到 SqliteDB wrapper 字段" +
                "(wrapper=${wrapperCls.name})"
        )
        val wrapper = field.get(storage)
            ?: throw IllegalStateException("SqliteDB wrapper 字段 ${field.name} 为 null")
        val getter = Reflect.allMethods(wrapper.javaClass).firstOrNull { m ->
            m.parameterCount == 0 &&
                m.returnType.name == "com.tencent.wcdb.database.SQLiteDatabase"
        } ?: throw IllegalStateException(
            "SqliteDB wrapper(${wrapper.javaClass.name}) 上找不到返回 SQLiteDatabase 的无参方法"
        )
        val dbObj = getter.invoke(wrapper)
            ?: throw IllegalStateException("SqliteDB wrapper 的 DB getter 返回 null")
        storageDbRef = WeakReference(dbObj)
        Logger.i("DbCapture: 存储层 DB 句柄就绪(${dbObj.javaClass.name})")
        return dbObj
    }

    /** 异常摘要:类名 + message(反射调用的 InvocationTargetException 解包到根因)。 */
    fun describe(t: Throwable): String {
        var cur: Throwable = t
        while (cur is java.lang.reflect.InvocationTargetException && cur.targetException != null) {
            cur = cur.targetException
        }
        return "${cur.javaClass.name}: ${cur.message ?: "(无 message)"}"
    }

    fun hook(classLoader: ClassLoader) {
        if (!hooked.compareAndSet(false, true)) return
        hookStorageDb()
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
        if (isSnsTable(table)) captureSnsDb(param.thisObject)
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
        if (isSnsTable(table)) captureSnsDb(param.thisObject)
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
            cursor.use { c ->
                if (!c.moveToFirst()) return null
                val list = c.getString(0) ?: ""
                val count = c.getInt(1)
                list.split(";").filter { it.isNotBlank() }.toSet() to count
            }
        }.getOrNull()
    }

    // ---- 通用读写(反射调用 WCDB 的 rawQuery / insert,与 android.database 接口同名) ----

    /**
     * 在 [queryDb] 句柄上查询。失败返回 null 并把**真实异常**(类名+message)
     * 与 SQL 摘要打进日志——旧实现把异常吞成 null,上层只能报「DB 未就绪或
     * 表结构不符」的猜测话,真机排障无从下手,禁止再那样做。
     * 返回的 Cursor 由调用方负责关闭(用 `.use{}`)。
     */
    fun rawQuery(sql: String, args: Array<String>): Cursor? {
        val d = queryDb() ?: run {
            Logger.w("DbCapture: rawQuery 无可用 DB 句柄 | SQL: ${sqlSummary(sql)}")
            return null
        }
        return runCatching { rawQueryOn(d, sql, args) }.getOrElse {
            Logger.w("DbCapture: rawQuery 失败 ${describe(it)} | SQL: ${sqlSummary(sql)}")
            null
        }
    }

    /** 同 [rawQuery] 但失败抛异常(解包后的根因),供需要区分失败细节的调用方。 */
    fun rawQueryOrThrow(sql: String, args: Array<String>): Cursor {
        val d = queryDb()
            ?: throw IllegalStateException("无可用 DB 句柄(存储层未就绪且未截获到连接)")
        return try {
            rawQueryOn(d, sql, args)
        } catch (e: Throwable) {
            var cur: Throwable = e
            while (cur is java.lang.reflect.InvocationTargetException && cur.targetException != null) {
                cur = cur.targetException
            }
            throw cur
        }
    }

    /**
     * 在 SNS 库连接上查询(朋友圈 SnsInfo 表专用):连接未截获抛
     * IllegalStateException 并写明前置条件;其余失败同 [rawQueryOrThrow]
     * 解包根因后抛。返回的 Cursor 由调用方负责关闭。
     */
    fun snsRawQueryOrThrow(sql: String, args: Array<String>): Cursor {
        val d = snsDb()
            ?: throw IllegalStateException(
                "SNS 库连接尚未捕获(本进程微信还没写过 SnsInfo/SnsComment,先打开一次朋友圈再试)"
            )
        return try {
            rawQueryOn(d, sql, args)
        } catch (e: Throwable) {
            var cur: Throwable = e
            while (cur is java.lang.reflect.InvocationTargetException && cur.targetException != null) {
                cur = cur.targetException
            }
            throw cur
        }
    }

    /** 在指定句柄上执行 rawQuery,失败抛异常(不再吞)。 */
    private fun rawQueryOn(dbObj: Any, sql: String, args: Array<String>): Cursor {
        val m = Reflect.allMethods(dbObj.javaClass).firstOrNull { mm ->
            mm.name == "rawQuery" && mm.parameterCount == 2 &&
                mm.parameterTypes[0] == String::class.java
        } ?: throw IllegalStateException("${dbObj.javaClass.name} 上找不到 rawQuery(String, String[])")
        return m.invoke(dbObj, sql, args) as? Cursor
            ?: throw IllegalStateException("rawQuery 返回 null 或非 Cursor")
    }

    private fun sqlSummary(sql: String): String =
        sql.replace(Regex("\\s+"), " ").trim().take(160)

    /**
     * 游标 → 行 Map 列表(通用只读查询共用,第十批):列名取游标自带
     * 列名,值按字段类型转——整数 Long、浮点 Double、文本 String、
     * BLOB 按 UTF-8 解码成串(与 SnsInfo content 的口径一致,二进制
     * 段为替换符)、NULL 保留 null。最多读 [maxRows] 行(防插件
     * 一条无 LIMIT 的查询把整表拉进内存)。
     */
    fun cursorToMaps(c: Cursor, maxRows: Int = 1000): List<Map<String, Any?>> {
        val out = ArrayList<Map<String, Any?>>()
        val cols = c.columnCount
        if (cols <= 0) return out
        while (out.size < maxRows && c.moveToNext()) {
            val row = LinkedHashMap<String, Any?>()
            for (i in 0 until cols) {
                val name = runCatching { c.getColumnName(i) }.getOrNull() ?: "col$i"
                row[name] = runCatching {
                    when (c.getType(i)) {
                        Cursor.FIELD_TYPE_INTEGER -> c.getLong(i)
                        Cursor.FIELD_TYPE_FLOAT -> c.getDouble(i)
                        Cursor.FIELD_TYPE_BLOB ->
                            c.getBlob(i)?.let { String(it, Charsets.UTF_8) }
                        Cursor.FIELD_TYPE_NULL -> null
                        else -> c.getString(i)
                    }
                }.getOrNull()
            }
            out.add(row)
        }
        return out
    }

    /** 直接往 message 表插一行(插入系统提示用)。返回是否成功。 */
    fun insertMessageRow(values: ContentValues): Boolean {
        val d = queryDb() ?: return false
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
            Logger.w("DbCapture: 插入 message 行失败: ${describe(it)}")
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
