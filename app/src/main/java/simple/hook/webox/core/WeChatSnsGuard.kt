package simple.hook.webox.core

import android.content.ContentValues
import android.database.Cursor
import android.util.Base64
import de.robv.android.xposed.XC_MethodHook
import de.robv.android.xposed.XposedBridge
import de.robv.android.xposed.XposedHelpers
import org.json.JSONArray
import org.json.JSONObject
import java.io.File

/**
 * 朋友圈删除感知 + 已删除归档(第十一批,宿主通用能力,业务在插件层)。
 *
 * 删除在本地怎么落地(证据):
 * - 动态:微信对 SnsInfo 执行真 DELETE(旧 WeChatKit 按 8.0.71 dex
 *   核实:classes 里多条 `DELETE FROM SnsInfo where ...`;其防删即
 *   hook WCDB 的 delete(table, whereClause, whereArgs) 按表名拦)。
 * - 评论:两条路——①存储层硬删 SnsCommentStorage.deleteComment /
 *   deleteBySnsId(WeKit AntiMomentCommentsDelete 的 DexKit 定位,
 *   eqStrings "deleteComment"/"com.tencent.mm.plugin.sns.storage.
 *   SnsCommentStorage"),落到底层是 WCDB 的 delete 或 SnsSqliteDB
 *   的 execSQL DELETE(WeKit 还专门 hook execSQL 做安全网);
 *   ②软删:SnsComment.commentflag 的 bit 0 是微信自己的删除标记
 *   (WeKit 同一功能实证),行留在库里、靠 update 写回 commentflag。
 *
 * 本层路线(只感知+归档,不拦删、不写微信的库):
 * 1. hook WCDB SQLiteDatabase 的 delete/deleteWithOnConflict:
 *    表是 SnsInfo/SnsComment 时,在删除执行**前**用删除方自己的
 *    连接按 whereClause 把待删行整行抓下来(快照),执行后归档+回调;
 * 2. hook execSQL:SQL 形如 DELETE FROM SnsInfo/SnsComment 时,从
 *    SQL 文本/绑定参数里解出 snsId/commentSvrID 再按 id 抓快照
 *    (解不出 id 只打日志,不硬猜);
 * 3. hook update/updateWithOnConflict:SnsComment 的 values 里
 *    commentflag 带 bit 0 → 软删事件,同样抓快照(尽力而为:
 *    存储层若不走 ContentValues 写 commentflag 则此路不触发,
 *    硬删两路不受影响)。
 * 快照轮询 diff 没采用:删除路径证据确凿,hook 是即时且零轮询成本。
 *
 * 归档:宿主私有文件 files/WeBox/sns_deleted_archive.json(与插件
 * 目录同级,不是哪个插件的私有数据),content/curActionBuf 等
 * BLOB 以 Base64 原样保存(UTF-8 串是有损的,媒体解析要原始字节)。
 * 上限:动态 500 条 / 评论 1000 条,超出丢最旧。归档开关只管
 * 「存不存」,回调分发不受开关影响(插件自己决定理不理)。
 */
object WeChatSnsGuard {

    /** 动态被删监听:(snsId, 快照 Map),由 PluginHost 注册后转分发 onSnsDelete。 */
    var snsDeleteListener: ((Long, Map<String, Any?>) -> Unit)? = null

    /** 评论被删监听:(所属 snsId, 评论快照 Map),转分发 onSnsCommentDelete。 */
    var snsCommentDeleteListener: ((Long, Map<String, Any?>) -> Unit)? = null

    private const val TBL_SNS = "SnsInfo"
    private const val TBL_COMMENT = "SnsComment"
    private const val MAX_SNS = 500
    private const val MAX_COMMENTS = 1000
    private const val SNAPSHOT_LIMIT = 200

    private val hooked = java.util.concurrent.atomic.AtomicBoolean(false)

    /** 待处理删除(before 抓快照存这里,after 归档+分发;同 DbCapture 的 chatroom 前后配对)。 */
    private class Pending(val table: String, val rows: List<LinkedHashMap<String, Any?>>)

    private val pending = ThreadLocal<MutableList<Pending>>()

    // ---- 归档状态(全部在 archiveLock 下访问) ----

    private val archiveLock = Any()
    private var archiveLoaded = false
    private var archiveEnabled = true
    private val snsRecords = ArrayList<JSONObject>()
    private val commentRecords = ArrayList<JSONObject>()

    /** 同一删除被多个候选类 hook 重复上报的去重(key → 时间戳,5 秒窗)。 */
    private val recentEvents = HashMap<String, Long>()

    // ================= 挂载 =================

    fun hook(classLoader: ClassLoader) {
        if (!hooked.compareAndSet(false, true)) return
        val candidates = listOf(
            "com.tencent.wcdb.database.SQLiteDatabase",
            "com.tencent.wcdb.compat.SQLiteDatabase"
        )
        candidates.forEach { clsName ->
            runCatching {
                val clazz = XposedHelpers.findClass(clsName, classLoader)
                listOf("delete", "deleteWithOnConflict").forEach { mn ->
                    runCatching {
                        XposedBridge.hookAllMethods(clazz, mn, object : XC_MethodHook() {
                            override fun beforeHookedMethod(param: MethodHookParam) {
                                runCatching { onDeleteBefore(param) }
                                    .onFailure { Logger.w("WeChatSnsGuard: delete 前处理异常: ${DbCapture.describe(it)}") }
                            }

                            override fun afterHookedMethod(param: MethodHookParam) {
                                runCatching { flushPending() }
                                    .onFailure { Logger.w("WeChatSnsGuard: delete 后处理异常: ${DbCapture.describe(it)}") }
                            }
                        })
                    }
                }
                runCatching {
                    XposedBridge.hookAllMethods(clazz, "execSQL", object : XC_MethodHook() {
                        override fun beforeHookedMethod(param: MethodHookParam) {
                            runCatching { onExecSqlBefore(param) }
                                .onFailure { Logger.w("WeChatSnsGuard: execSQL 前处理异常: ${DbCapture.describe(it)}") }
                        }

                        override fun afterHookedMethod(param: MethodHookParam) {
                            runCatching { flushPending() }
                                .onFailure { Logger.w("WeChatSnsGuard: execSQL 后处理异常: ${DbCapture.describe(it)}") }
                        }
                    })
                }
                listOf("update", "updateWithOnConflict").forEach { mn ->
                    runCatching {
                        XposedBridge.hookAllMethods(clazz, mn, object : XC_MethodHook() {
                            override fun beforeHookedMethod(param: MethodHookParam) {
                                runCatching { onUpdateBefore(param) }
                                    .onFailure { Logger.w("WeChatSnsGuard: update 前处理异常: ${DbCapture.describe(it)}") }
                            }

                            override fun afterHookedMethod(param: MethodHookParam) {
                                runCatching { flushPending() }
                                    .onFailure { Logger.w("WeChatSnsGuard: update 后处理异常: ${DbCapture.describe(it)}") }
                            }
                        })
                    }
                }
                Logger.i("WeChatSnsGuard: 已监听 $clsName (delete/execSQL/update)")
            }.onFailure { Logger.w("WeChatSnsGuard: hook $clsName 失败: $it") }
        }
    }

    // ================= 删除事件入口 =================

    /** WCDB delete/deleteWithOnConflict(table, whereClause, whereArgs[, conflict])。 */
    private fun onDeleteBefore(param: XC_MethodHook.MethodHookParam) {
        val table = param.args.getOrNull(0) as? String ?: return
        if (table != TBL_SNS && table != TBL_COMMENT) return
        DbCapture.noteSnsConnection(param.thisObject)
        val where = param.args.getOrNull(1) as? String
        val args = normalizeArgs(param.args.getOrNull(2))
        snapshotInto(param.thisObject, table, where, args)
    }

    private val deleteSqlRe = Regex(
        """^\s*delete\s+from\s+(SnsInfo|SnsComment)\b""", RegexOption.IGNORE_CASE
    )
    private val idEqRe = Regex(
        """(snsId|commentSvrID)\s*=\s*(\d+)""", RegexOption.IGNORE_CASE
    )

    /** execSQL("DELETE FROM SnsInfo WHERE snsId = ?"[, bindArgs]) 安全网。 */
    private fun onExecSqlBefore(param: XC_MethodHook.MethodHookParam) {
        val sql = param.args.getOrNull(0) as? String ?: return
        val m = deleteSqlRe.find(sql) ?: return
        val table = if (m.groupValues[1].equals(TBL_SNS, ignoreCase = true)) {
            TBL_SNS
        } else {
            TBL_COMMENT
        }
        DbCapture.noteSnsConnection(param.thisObject)
        // ? 占位符按绑定参数顺序替换成字面值,再统一用正则解 id
        val bind = (param.args.getOrNull(1) as? Array<*>)?.map { it?.toString() ?: "" }
            ?: emptyList()
        var bi = 0
        val resolved = StringBuilder()
        for (ch in sql) {
            if (ch == '?' && bi < bind.size) {
                resolved.append(bind[bi++])
            } else {
                resolved.append(ch)
            }
        }
        var snsId: String? = null
        var commentSvrId: String? = null
        idEqRe.findAll(resolved).forEach { hit ->
            if (hit.groupValues[1].equals("commentSvrID", ignoreCase = true)) {
                commentSvrId = hit.groupValues[2]
            } else {
                snsId = hit.groupValues[2]
            }
        }
        when {
            table == TBL_SNS && snsId != null ->
                snapshotInto(param.thisObject, table, "snsId = ?", arrayOf(snsId!!))
            table == TBL_COMMENT && commentSvrId != null -> {
                val where = if (snsId != null) {
                    "snsID = ? AND commentSvrID = ?"
                } else {
                    "commentSvrID = ?"
                }
                val args = if (snsId != null) {
                    arrayOf(snsId!!, commentSvrId!!)
                } else {
                    arrayOf(commentSvrId!!)
                }
                snapshotInto(param.thisObject, table, where, args)
            }
            table == TBL_COMMENT && snsId != null ->
                snapshotInto(param.thisObject, table, "snsID = ?", arrayOf(snsId!!))
            else -> Logger.w(
                "WeChatSnsGuard: execSQL 删除未解出 id,未归档 | SQL: " +
                    sql.replace(Regex("\\s+"), " ").take(160)
            )
        }
    }

    /** SnsComment 软删感知:update 写 commentflag 且 bit 0 置位(微信自己的删除标记)。 */
    private fun onUpdateBefore(param: XC_MethodHook.MethodHookParam) {
        val table = param.args.getOrNull(0) as? String ?: return
        if (table != TBL_COMMENT) return
        val values = param.args.getOrNull(1) as? ContentValues ?: return
        val flag = values.getAsInteger("commentflag") ?: return
        if (flag and 1 == 0) return
        DbCapture.noteSnsConnection(param.thisObject)
        val where = param.args.getOrNull(2) as? String
        val args = normalizeArgs(param.args.getOrNull(3))
        snapshotInto(param.thisObject, table, where, args)
    }

    private fun normalizeArgs(raw: Any?): Array<String> = when (raw) {
        is Array<*> -> raw.map { it?.toString() ?: "" }.toTypedArray()
        else -> emptyArray()
    }

    /** 按 where 在删除方连接上把待删行整行抓进 pending(删除执行前调用)。 */
    private fun snapshotInto(dbObj: Any, table: String, where: String?, args: Array<String>) {
        val rows = runCatching {
            val sql = buildString {
                append("SELECT * FROM ").append(table)
                if (!where.isNullOrBlank()) append(" WHERE ").append(where)
                append(" LIMIT ").append(SNAPSHOT_LIMIT)
            }
            val cursor = DbCapture.queryOn(dbObj, sql, args)
            cursor.use { c -> readRawRows(c) }
        }.getOrElse {
            Logger.w(
                "WeChatSnsGuard: 抓删除快照失败 table=$table where=$where: " +
                    DbCapture.describe(it)
            )
            emptyList()
        }
        if (rows.isEmpty()) return
        val list = pending.get() ?: ArrayList<Pending>().also { pending.set(it) }
        list.add(Pending(table, rows))
    }

    private fun readRawRows(c: Cursor): List<LinkedHashMap<String, Any?>> {
        val out = ArrayList<LinkedHashMap<String, Any?>>()
        val cols = c.columnCount
        if (cols <= 0) return out
        while (out.size < SNAPSHOT_LIMIT && c.moveToNext()) {
            val row = LinkedHashMap<String, Any?>()
            for (i in 0 until cols) {
                val name = runCatching { c.getColumnName(i) }.getOrNull() ?: "col$i"
                row[name] = runCatching {
                    when (c.getType(i)) {
                        Cursor.FIELD_TYPE_INTEGER -> c.getLong(i)
                        Cursor.FIELD_TYPE_FLOAT -> c.getDouble(i)
                        Cursor.FIELD_TYPE_BLOB -> c.getBlob(i)
                        Cursor.FIELD_TYPE_NULL -> null
                        else -> c.getString(i)
                    }
                }.getOrNull()
            }
            out.add(row)
        }
        return out
    }

    // ================= 归档 + 分发 =================

    private fun flushPending() {
        val list = pending.get() ?: return
        pending.remove()
        for (pd in list) {
            for (row in pd.rows) {
                val record = toRecord(pd.table, row) ?: continue
                val key = dedupeKey(pd.table, record) ?: continue
                if (!markRecent(key)) continue
                if (isArchiveEnabled()) archiveRecord(pd.table, record)
                val snap = recordToMap(pd.table, record)
                runCatching {
                    if (pd.table == TBL_SNS) {
                        snsDeleteListener?.invoke(record.optLong("snsId"), snap)
                    } else {
                        snsCommentDeleteListener?.invoke(record.optLong("snsID"), snap)
                    }
                }.onFailure {
                    Logger.w("WeChatSnsGuard: 删除回调分发异常: ${DbCapture.describe(it)}")
                }
                Logger.i(
                    "WeChatSnsGuard: 已归档删除 table=${pd.table} " +
                        "key=$key"
                )
            }
        }
    }

    private fun dedupeKey(table: String, record: JSONObject): String? = if (table == TBL_SNS) {
        val id = record.optLong("snsId")
        if (id == 0L) null else "sns:$id"
    } else {
        val cid = record.optLong("commentSvrID")
        if (cid == 0L) null else "comment:$cid"
    }

    @Synchronized
    private fun markRecent(key: String): Boolean {
        val now = System.currentTimeMillis()
        val last = recentEvents[key]
        if (last != null && now - last < 5_000) return false
        recentEvents[key] = now
        if (recentEvents.size > 512) {
            recentEvents.entries.removeAll { now - it.value >= 5_000 }
        }
        return true
    }

    /** 原始行 → 归档记录:BLOB 列进 Base64 字段,其余列原样保留在 raw 里。 */
    private fun toRecord(table: String, row: LinkedHashMap<String, Any?>): JSONObject? {
        val record = JSONObject()
        val raw = JSONObject()
        for ((k, v) in row) {
            when (v) {
                is ByteArray -> raw.put(k, JSONObject().put("\$b64", b64(v)))
                is Long -> raw.put(k, v)
                is Int -> raw.put(k, v)
                is Double -> raw.put(k, v)
                is String -> raw.put(k, v)
                null -> raw.put(k, JSONObject.NULL)
                else -> raw.put(k, v.toString())
            }
        }
        record.put("raw", raw)
        record.put("deletedAt", System.currentTimeMillis())
        if (table == TBL_SNS) {
            val snsId = (row["snsId"] as? Number)?.toLong() ?: 0L
            if (snsId == 0L) return null
            record.put("snsId", snsId)
            record.put("userName", row["userName"] as? String ?: "")
            record.put("createTime", (row["createTime"] as? Number)?.toLong() ?: 0L)
            record.put("type", (row["type"] as? Number)?.toInt() ?: 0)
            record.put("sourceType", (row["sourceType"] as? Number)?.toInt() ?: 0)
            record.put(
                "contentB64",
                (row["content"] as? ByteArray)?.let { b64(it) } ?: ""
            )
        } else {
            val cid = (row["commentSvrID"] as? Number)?.toLong() ?: 0L
            if (cid == 0L) return null
            record.put("commentSvrID", cid)
            record.put("snsID", (row["snsID"] as? Number)?.toLong() ?: 0L)
            record.put(
                "commentflag",
                (row["commentflag"] as? Number)?.toInt() ?: 0
            )
            record.put(
                "curActionBufB64",
                (row["curActionBuf"] as? ByteArray)?.let { b64(it) } ?: ""
            )
        }
        return record
    }

    /** 归档记录 → 对外 Map(与 WeChatSnsQuery 的行口径一致,BLOB 给 UTF-8 尽力串)。 */
    private fun recordToMap(table: String, record: JSONObject): Map<String, Any?> {
        val out = LinkedHashMap<String, Any?>()
        val raw = record.optJSONObject("raw")
        if (raw != null) {
            val keys = raw.keys()
            while (keys.hasNext()) {
                val k = keys.next()
                val v = raw.opt(k)
                out[k] = when {
                    v is JSONObject && v.has("\$b64") ->
                        String(unb64(v.optString("\$b64")), Charsets.UTF_8)
                    v == JSONObject.NULL -> null
                    else -> v
                }
            }
        }
        out["deletedAt"] = record.optLong("deletedAt")
        if (table == TBL_COMMENT) {
            val buf = unb64(record.optString("curActionBufB64"))
            out["contentText"] = WeChatSnsMedia.parseCommentText(buf)
        }
        return out
    }

    // ================= 归档存取 =================

    private fun archiveFile(): File {
        val app = DexResolver.hostApp()
        val dir = if (app != null && app.packageName == "com.tencent.mm") {
            File(app.filesDir, "WeBox")
        } else {
            File("/data/data/com.tencent.mm/files/WeBox")
        }
        runCatching { if (!dir.exists()) dir.mkdirs() }
        return File(dir, "sns_deleted_archive.json")
    }

    private fun ensureLoadedLocked() {
        if (archiveLoaded) return
        archiveLoaded = true
        val f = archiveFile()
        if (!f.exists()) return
        runCatching {
            val root = JSONObject(f.readText())
            archiveEnabled = root.optBoolean("enabled", true)
            val sns = root.optJSONArray("sns")
            if (sns != null) {
                for (i in 0 until sns.length()) {
                    sns.optJSONObject(i)?.let { snsRecords.add(it) }
                }
            }
            val comments = root.optJSONArray("comments")
            if (comments != null) {
                for (i in 0 until comments.length()) {
                    comments.optJSONObject(i)?.let { commentRecords.add(it) }
                }
            }
            Logger.i(
                "WeChatSnsGuard: 归档已加载 sns=${snsRecords.size} " +
                    "comments=${commentRecords.size} enabled=$archiveEnabled"
            )
        }.onFailure {
            Logger.w("WeChatSnsGuard: 归档读取失败(按空归档继续): ${DbCapture.describe(it)}")
        }
    }

    private fun saveLocked() {
        runCatching {
            val root = JSONObject()
            root.put("enabled", archiveEnabled)
            root.put("sns", JSONArray(snsRecords))
            root.put("comments", JSONArray(commentRecords))
            archiveFile().writeText(root.toString())
        }.onFailure {
            Logger.w("WeChatSnsGuard: 归档保存失败: ${DbCapture.describe(it)}")
        }
    }

    private fun archiveRecord(table: String, record: JSONObject) {
        synchronized(archiveLock) {
            ensureLoadedLocked()
            if (table == TBL_SNS) {
                snsRecords.removeAll { it.optLong("snsId") == record.optLong("snsId") }
                snsRecords.add(record)
                while (snsRecords.size > MAX_SNS) snsRecords.removeAt(0)
            } else {
                commentRecords.removeAll {
                    it.optLong("commentSvrID") == record.optLong("commentSvrID")
                }
                commentRecords.add(record)
                while (commentRecords.size > MAX_COMMENTS) commentRecords.removeAt(0)
            }
            saveLocked()
        }
    }

    // ================= 对外 API(ApiBridge 调用) =================

    fun isArchiveEnabled(): Boolean = synchronized(archiveLock) {
        ensureLoadedLocked()
        archiveEnabled
    }

    fun setArchiveEnabled(enabled: Boolean) {
        synchronized(archiveLock) {
            ensureLoadedLocked()
            archiveEnabled = enabled
            saveLocked()
        }
        Logger.i("WeChatSnsGuard: 归档开关 -> $enabled")
    }

    /** 已删除动态列表(最新删除在前)。 */
    fun deletedSnsList(limit: Int): List<Map<String, Any?>> {
        val n = limit.coerceIn(1, 500)
        return synchronized(archiveLock) {
            ensureLoadedLocked()
            snsRecords.asReversed().take(n).map { recordToMap(TBL_SNS, it) }
        }
    }

    fun deletedSnsById(snsId: Long): Map<String, Any?>? {
        if (snsId == 0L) return null
        return synchronized(archiveLock) {
            ensureLoadedLocked()
            snsRecords.lastOrNull { it.optLong("snsId") == snsId }
                ?.let { recordToMap(TBL_SNS, it) }
        }
    }

    /** 某条动态下已删除的评论列表(最新删除在前)。 */
    fun deletedSnsComments(snsId: Long): List<Map<String, Any?>> {
        if (snsId == 0L) return emptyList()
        return synchronized(archiveLock) {
            ensureLoadedLocked()
            commentRecords.asReversed()
                .filter { it.optLong("snsID") == snsId }
                .map { recordToMap(TBL_COMMENT, it) }
        }
    }

    /** 归档里某条动态的 content 原始字节(媒体解析用)。 */
    fun deletedSnsContentBytes(snsId: Long): ByteArray? {
        if (snsId == 0L) return null
        return synchronized(archiveLock) {
            ensureLoadedLocked()
            snsRecords.lastOrNull { it.optLong("snsId") == snsId }
                ?.optString("contentB64")
                ?.takeIf { it.isNotEmpty() }
                ?.let { unb64(it) }
        }
    }

    fun clearDeleted(): Boolean {
        synchronized(archiveLock) {
            ensureLoadedLocked()
            snsRecords.clear()
            commentRecords.clear()
            saveLocked()
        }
        Logger.i("WeChatSnsGuard: 归档已清空")
        return true
    }

    private fun b64(bytes: ByteArray): String =
        Base64.encodeToString(bytes, Base64.NO_WRAP)

    private fun unb64(s: String): ByteArray =
        if (s.isEmpty()) ByteArray(0)
        else runCatching { Base64.decode(s, Base64.NO_WRAP) }.getOrDefault(ByteArray(0))
}
