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
import java.util.concurrent.ScheduledFuture
import java.util.concurrent.ScheduledThreadPoolExecutor
import java.util.concurrent.TimeUnit

/**
 * 朋友圈全量缓存 + 删除感知(第十一批删除归档,第十二批演进为
 * WA 式全量缓存,宿主通用能力,业务在插件层)。
 *
 * WA 的「朋友圈增强」口径:流经本地的朋友圈**全部缓存下来**,
 * 删掉的帖子在缓存里照样在、打上「已删除」标记。本层即按此做:
 *
 * 1. 持续缓存(写事件):hook WCDB SQLiteDatabase 的
 *    insert/insertWithOnConflict/insertOrThrow/replace/
 *    replaceOrThrow(after)与 update/updateWithOnConflict(after),
 *    只认 SnsMicroMsg.db 上的 SnsInfo/SnsComment 两张表(表名即
 *    连接归属判据,同 DbCapture 截获 SNS 连接的路线),从
 *    ContentValues 组装整行快照 upsert 进缓存;update 的
 *    ContentValues 常不带主键,键从 where/whereArgs 里解
 *    (snsId/commentSvrID),解不出键就跳过。execSQL 形式的
 *    INSERT 拿不到 ContentValues,不硬凑:只打一条日志(每表
 *    一次),其余路径不受影响。另有启动回填(backfillOnce):首
 *    次启动 30 秒后 + 每次 SnsInfo 写事件时,把 SnsInfo 现有行
 *    一次性收进缓存(装模块前已刷过的老帖也进缓存),成功一次
 *    即止;只补缓存里没有的 id,不发 onSnsNewPost。
 * 2. 删除感知(第十一批路线不变):动态是真 DELETE(旧 WeChatKit
 *    按 8.0.71 dex 核实),评论有存储层硬删(最终落到 WCDB
 *    delete 或 SnsSqliteDB 的 execSQL DELETE)与 commentflag
 *    bit 0 软删(WeKit AntiMomentCommentsDelete 实证)两条路。
 *    删除执行**前**在同一条连接上快照待删整行,执行后不再单独
 *    存归档,而是给缓存里对应条目打 deleted 标记 + deletedAt
 *    (缓存里没有的以 deleted 状态直接插入,即第十一批的归档
 *    行为),再分发 onSnsDelete / onSnsCommentDelete 回调。
 * 3. 对账兜底(帖子专用):真机诊断(LSPosed_37,微信 8.0.80)证
 *    明删自己的帖时 delete/execSQL/compileStatement 在 Java
 *    方法层全部零触发,第 2 条抓不到动作。改对账:SnsInfo 写
 *    事件后节流(20 秒)拉一次 live 全表 (snsId, createTime)
 *    与缓存比对,落在 live 时间窗内却不在 live 集合里的帖判
 *    为已删(判定纯函数 reconcilePlan,窗外老帖是微信按龄淘
 *    汰不算删,新帖给 60 秒宽限),同样打标记 + 分发回调;
 *    已标删的帖若又出现在 live 里则撤销标记防误标永久化。
 *
 * 存储:宿主私有文件 files/WeBox/sns_cache.json(与插件目录
 * 同级),帖子与评论同存一份,每条带 deleted/deletedAt/
 * cachedAt;content/curActionBuf 等 BLOB 以 Base64 原样保存
 * (UTF-8 串有损,媒体解析要原始字节)。第十一批的旧归档
 * sns_deleted_archive.json 首次加载时并入缓存(条目本就全是
 * 已删除,标 deleted)并改名 .migrated,不再写它。
 *
 * 落盘策略:SNS 写入频繁,内存态 + 脏标记 + 防抖落盘——变更后
 * 2.5 秒无新变更才整文件写一次(单线程定时器);进程被杀会丢
 * 最近几秒未落盘的变更,可接受。清空/开关变更走立即落盘。
 * 上限:帖子 2000 条 / 评论 3000 条,超限按龄淘汰,但 deleted
 * 条目优先保留(先丢未删的最旧,再丢已删的最旧)。
 *
 * 总开关沿用 setSnsArchiveEnabled 命名:关了既不缓存也不
 * 归档(删除不打标记),删除回调照常分发(插件自己决定理不理)。
 * 本层只感知与缓存,不拦截删除、不写微信的库。
 */
object WeChatSnsGuard {

    /** 动态被删监听:(snsId, 快照 Map),由 PluginHost 注册后转分发 onSnsDelete。 */
    var snsDeleteListener: ((Long, Map<String, Any?>) -> Unit)? = null

    /** 评论被删监听:(所属 snsId, 评论快照 Map),转分发 onSnsCommentDelete。 */
    var snsCommentDeleteListener: ((Long, Map<String, Any?>) -> Unit)? = null

    /** 第十四批:新帖入缓存回调(仅 insert 路径首次见到该 snsId 时)。 */
    var snsInsertListener: ((Long, Map<String, Any?>) -> Unit)? = null

    private const val TBL_SNS = "SnsInfo"
    private const val TBL_COMMENT = "SnsComment"
    private const val MAX_CACHE_SNS = 2000
    private const val MAX_CACHE_COMMENTS = 3000
    private const val SNAPSHOT_LIMIT = 200
    private const val FLUSH_DELAY_MS = 2500L
    /** 对账节流:两次对账至少间隔 20 秒(SnsInfo 写事件很密,不能每次都全表拉)。 */
    private const val RECONCILE_MIN_INTERVAL_MS = 20_000L
    /** 对账宽限:发帖 60 秒内不在 live 里不判删(避开发布未落稳的竞态)。 */
    private const val RECONCILE_GRACE_SEC = 60L

    // ---- 诊断版开关(正式版置 false 一键关全部 SnsDiag 日志) ----
    private const val DIAG = true

    private val diagCounters = HashMap<String, Int>()

    private fun diag(msg: String) {
        if (DIAG) Logger.i("SnsDiag: $msg")
    }

    private fun diagW(msg: String) {
        if (DIAG) Logger.w("SnsDiag: $msg")
    }

    /** 节流版:同 key 前 30 次直打,之后每满 100 次打一条累计汇总。 */
    private fun diagT(key: String, msg: () -> String) {
        if (!DIAG) return
        val n = synchronized(diagCounters) {
            val v = (diagCounters[key] ?: 0) + 1
            diagCounters[key] = v
            v
        }
        when {
            n <= 30 -> Logger.i("SnsDiag: ${msg()}")
            n % 100 == 0 -> Logger.i("SnsDiag: [$key] 已累计 $n 次(节流中,明细略)")
        }
    }

    private val hooked = java.util.concurrent.atomic.AtomicBoolean(false)
    private val snsInsertSqlLogged = java.util.concurrent.atomic.AtomicBoolean(false)
    private val commentInsertSqlLogged = java.util.concurrent.atomic.AtomicBoolean(false)
    /** 启动回填只做一次(成功即置位;库连接未捕获时留待下次写事件再试)。 */
    private val backfillDone = java.util.concurrent.atomic.AtomicBoolean(false)

    /** 待处理删除(before 抓快照存这里,after 打标记+分发;同 DbCapture 的 chatroom 前后配对)。 */
    private class Pending(val table: String, val rows: List<LinkedHashMap<String, Any?>>)

    private val pending = ThreadLocal<MutableList<Pending>>()

    // ---- 缓存状态(全部在 cacheLock 下访问) ----

    private val cacheLock = Any()
    private var cacheLoaded = false
    private var cacheEnabled = true
    private var cacheDirty = false
    private val snsRecords = ArrayList<JSONObject>()
    private val commentRecords = ArrayList<JSONObject>()

    /** 防抖落盘定时器(守护线程,进程退出即弃)。 */
    private val flushExecutor by lazy {
        ScheduledThreadPoolExecutor(1) { r ->
            Thread(r, "WeBox-SnsCacheFlush").apply { isDaemon = true }
        }
    }
    private var flushFuture: ScheduledFuture<*>? = null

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
                                runCatching { flushPending(param) }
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
                            runCatching { flushPending(param) }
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
                                runCatching { flushPending(param) }
                                    .onFailure { Logger.w("WeChatSnsGuard: update 后处理异常: ${DbCapture.describe(it)}") }
                                runCatching { onUpdateAfter(param, mn) }
                                    .onFailure { Logger.w("WeChatSnsGuard: update 后缓存异常: ${DbCapture.describe(it)}") }
                            }
                        })
                    }
                }
                // 持续缓存:insert/replace 系列在写入完成后从
                // ContentValues 组装整行 upsert(after 时机;注意原方法
                // 抛异常时 after 照样回调,成功/失败靠 onWriteAfter 里
                // 查 param.throwable 区分,失败的不缓存)
                listOf(
                    "insert", "insertWithOnConflict", "insertOrThrow",
                    "replace", "replaceOrThrow"
                ).forEach { mn ->
                    runCatching {
                        XposedBridge.hookAllMethods(clazz, mn, object : XC_MethodHook() {
                            override fun afterHookedMethod(param: MethodHookParam) {
                                runCatching { onWriteAfter(param, mn) }
                                    .onFailure { Logger.w("WeChatSnsGuard: 写事件缓存异常: ${DbCapture.describe(it)}") }
                            }
                        })
                    }
                }
                // 诊断专用:预编译语句是 insert/delete/update/execSQL
                // 之外可能漏掉的写/删路径,SQL 含朋友圈表名时只记
                // 日志,不改任何行为
                runCatching {
                    XposedBridge.hookAllMethods(clazz, "compileStatement", object : XC_MethodHook() {
                        override fun beforeHookedMethod(param: MethodHookParam) {
                            runCatching {
                                val sql = param.args.getOrNull(0) as? String
                                if (sql != null && (sql.contains(TBL_SNS) || sql.contains(TBL_COMMENT))) {
                                    diagT("compile") {
                                        "compileStatement " +
                                            sql.replace(Regex("\\s+"), " ").take(200)
                                    }
                                }
                            }
                        }
                    })
                }
                Logger.i("WeChatSnsGuard: 已监听 $clsName (insert/replace/update/delete/execSQL)")
            }.onFailure { Logger.w("WeChatSnsGuard: hook $clsName 失败: $it") }
        }
        // 存储层删除感知(第二条腿):删帖走 SnsInfoStorage/包装层,
        // 不经 WCDB;定位不到就少挂一条并打 W,对账兜底不受影响
        runCatching { hookSnsStorageLayer() }
            .onFailure { Logger.w("WeChatSnsGuard: 存储层挂载失败: $it") }
        // 诊断:缓存落点与启动加载量(排查"缓存到底写到哪/读到没")
        runCatching {
            val cf = cacheFile()
            val state = synchronized(cacheLock) {
                ensureLoadedLocked()
                Triple(snsRecords.size, commentRecords.size, cacheEnabled)
            }
            diag(
                "hook 安装完成 cacheFile=${cf.absolutePath} exists=${cf.exists()} " +
                    "已加载 sns=${state.first} comments=${state.second} enabled=${state.third}"
            )
        }.onFailure { diagW("hook 缓存预加载异常: ${DbCapture.describe(it)}") }
        // 启动回填首次尝试(30 秒后,等微信把 SnsMicroMsg.db 的连接建好;
        // 没成也不急,之后每次 SnsInfo 写事件都会再试,直到成功一次)
        runCatching {
            flushExecutor.schedule({ maybeBackfill() }, 30, TimeUnit.SECONDS)
        }.onFailure { Logger.w("WeChatSnsGuard: 回填首试调度失败: $it") }
    }

    /**
     * 存储层挂载(Targets 定位驱动):
     * - SnsInfoStorage.delete(long):删帖主入口,v40 起拦截——缓存里
     *   有的帖 before 标记+分发后吞掉删除保住本地行,after 仅在放行
     *   且抛异常时撤销标记(见 [onStorageDeleteBefore]);
     * - 其余两条仍只感知不拦截:
     * - 包装层 delete(String,String,String[]):快照→flushPending
     *   与 WCDB 版同款处理(快照走已捕获的 SNS 连接);
     * - 包装层 execSQL(标记串, SQL[, bind]):接进 execSQL 感知。
     * 任一目标未定位就少挂一条,静默降级(对账仍在)。
     */
    private fun hookSnsStorageLayer() {
        val delLong = Targets.snsInfoStorageDeleteMethod
        if (delLong != null) {
            runCatching {
                XposedBridge.hookMethod(delLong, object : XC_MethodHook() {
                    override fun beforeHookedMethod(param: MethodHookParam) {
                        runCatching { onStorageDeleteBefore(param) }
                            .onFailure { Logger.w("WeChatSnsGuard: 存储层 delete 前处理异常: ${DbCapture.describe(it)}") }
                    }

                    override fun afterHookedMethod(param: MethodHookParam) {
                        runCatching { onStorageDeleteAfter(param) }
                            .onFailure { Logger.w("WeChatSnsGuard: 存储层 delete 后处理异常: ${DbCapture.describe(it)}") }
                    }
                })
                Logger.i(
                    "WeChatSnsGuard: 已监听存储层 " +
                        "${Targets.snsInfoStorageClass?.name}.${delLong.name}(long)"
                )
            }.onFailure { Logger.w("WeChatSnsGuard: 存储层 delete(long) 挂载失败: $it") }
        } else {
            Logger.w("WeChatSnsGuard: SnsInfoStorage.delete(long) 未定位,存储层删帖感知降级(对账仍在)")
        }
        val wrapperDel = Targets.snsDbWrapperDeleteMethod
        if (wrapperDel != null) {
            runCatching {
                XposedBridge.hookMethod(wrapperDel, object : XC_MethodHook() {
                    override fun beforeHookedMethod(param: MethodHookParam) {
                        runCatching { onWrapperDeleteBefore(param) }
                            .onFailure { Logger.w("WeChatSnsGuard: 包装层 delete 前处理异常: ${DbCapture.describe(it)}") }
                    }

                    override fun afterHookedMethod(param: MethodHookParam) {
                        runCatching { flushPending(param) }
                            .onFailure { Logger.w("WeChatSnsGuard: 包装层 delete 后处理异常: ${DbCapture.describe(it)}") }
                    }
                })
                Logger.i(
                    "WeChatSnsGuard: 已监听包装层 " +
                        "${Targets.snsDbWrapperClass?.name}.${wrapperDel.name}(String,String,String[])"
                )
            }.onFailure { Logger.w("WeChatSnsGuard: 包装层 delete 挂载失败: $it") }
        }
        Targets.snsDbWrapperExecSqlMethods.forEach { m ->
            runCatching {
                XposedBridge.hookMethod(m, object : XC_MethodHook() {
                    override fun beforeHookedMethod(param: MethodHookParam) {
                        runCatching { onWrapperExecSqlBefore(param) }
                            .onFailure { Logger.w("WeChatSnsGuard: 包装层 execSQL 前处理异常: ${DbCapture.describe(it)}") }
                    }

                    override fun afterHookedMethod(param: MethodHookParam) {
                        runCatching { flushPending(param) }
                            .onFailure { Logger.w("WeChatSnsGuard: 包装层 execSQL 后处理异常: ${DbCapture.describe(it)}") }
                    }
                })
                Logger.i(
                    "WeChatSnsGuard: 已监听包装层 " +
                        "${Targets.snsDbWrapperClass?.name}.${m.name}(execSQL ${m.parameterCount} 参)"
                )
            }.onFailure { Logger.w("WeChatSnsGuard: 包装层 execSQL 挂载失败: $it") }
        }
    }

    // ================= 写事件 → 持续缓存 =================

    /** insert 家族(table, nullColumnHack, values[, conflict]):values 即整行。 */
    private fun onWriteAfter(param: XC_MethodHook.MethodHookParam, src: String) {
        // insertOrThrow/replaceOrThrow 抛异常时 after 照样回调:不查
        // throwable 会把根本没写进库的行缓存成幻影记录
        if (param.throwable != null) return
        val table = param.args.getOrNull(0) as? String ?: return
        if (table != TBL_SNS && table != TBL_COMMENT) return
        DbCapture.noteSnsConnection(param.thisObject)
        if (!isArchiveEnabled()) {
            diagT("write") { "onWriteAfter $src table=$table 被跳过: 缓存开关关闭" }
            return
        }
        val values = param.args.getOrNull(2) as? ContentValues
        if (values == null) {
            diagT("write") { "onWriteAfter $src table=$table 被拒: args[2] 非 ContentValues" }
            return
        }
        val row = valuesToRow(values)
        diagT("write") {
            "onWriteAfter $src table=$table keys=${row.keys}"
        }
        upsertFromRow(table, row, fromInsert = true)
        if (table == TBL_SNS) maybeReconcile()
    }

    /** update 家族(table, values, where, whereArgs[, conflict]):values 常为半行,键从 where 解。 */
    private fun onUpdateAfter(param: XC_MethodHook.MethodHookParam, src: String) {
        // 更新失败(抛异常)时 after 照样回调:别把没生效的半行合并进缓存
        if (param.throwable != null) return
        val table = param.args.getOrNull(0) as? String ?: return
        if (table != TBL_SNS && table != TBL_COMMENT) return
        if (!isArchiveEnabled()) {
            diagT("update") { "onUpdateAfter $src table=$table 被跳过: 缓存开关关闭" }
            return
        }
        val values = param.args.getOrNull(1) as? ContentValues
        if (values == null) {
            diagT("update") { "onUpdateAfter $src table=$table 被拒: args[1] 非 ContentValues" }
            return
        }
        val row = valuesToRow(values)
        val where = param.args.getOrNull(2) as? String
        injectKeyFromWhere(
            table, row,
            where,
            normalizeArgs(param.args.getOrNull(3))
        )
        diagT("update") {
            "onUpdateAfter $src table=$table keys=${row.keys} where=$where"
        }
        upsertFromRow(table, row)
        if (table == TBL_SNS) maybeReconcile()
    }

    private fun valuesToRow(values: ContentValues): LinkedHashMap<String, Any?> {
        val row = LinkedHashMap<String, Any?>()
        runCatching {
            for ((k, v) in values.valueSet()) row[k] = v
        }.onFailure {
            Logger.w("WeChatSnsGuard: ContentValues 展开失败: ${DbCapture.describe(it)}")
        }
        return row
    }

    /** where 里的 ? 按 whereArgs 顺序回填后,用 id 正则把主键注入 row(values 里已有则不覆盖)。 */
    private fun injectKeyFromWhere(
        table: String,
        row: LinkedHashMap<String, Any?>,
        where: String?,
        args: Array<String>
    ) {
        if (where.isNullOrBlank()) return
        var bi = 0
        val resolved = StringBuilder()
        for (ch in where) {
            if (ch == '?' && bi < args.size) {
                resolved.append(args[bi++])
            } else {
                resolved.append(ch)
            }
        }
        idEqRe.findAll(resolved).forEach { hit ->
            val name = hit.groupValues[1]
            val value = hit.groupValues[2].toLongOrNull() ?: return@forEach
            when {
                table == TBL_SNS && name.equals("snsId", ignoreCase = true) &&
                    numOf(row, "snsId") == 0L -> row["snsId"] = value
                table == TBL_COMMENT && name.equals("commentSvrID", ignoreCase = true) &&
                    numOf(row, "commentSvrID") == 0L -> row["commentSvrID"] = value
                table == TBL_COMMENT && name.equals("snsId", ignoreCase = true) &&
                    numOf(row, "snsID") == 0L -> row["snsID"] = value
            }
        }
    }

    private fun upsertFromRow(
        table: String, row: LinkedHashMap<String, Any?>, fromInsert: Boolean = false
    ) {
        val key = keyOf(table, row)
        if (key == 0L) {
            diagT("upsert") {
                "upsert 被拒 table=$table 原因=缺主键(snsId/commentSvrID 解出为 0) rowKeys=${row.keys}"
            }
            return
        }
        var isNew = false
        synchronized(cacheLock) {
            ensureLoadedLocked()
            val list = listOf(table)
            val existing = list.lastOrNull { keyOfRecord(table, it) == key }
            if (existing != null) {
                mergeIntoRecord(table, existing, row)
                diagT("upsert") { "upsert 更新 table=$table key=$key" }
            } else {
                val rec = buildRecord(table, row)
                if (rec == null) {
                    diagT("upsert") {
                        "upsert 被拒 table=$table key=$key 原因=buildRecord 组装失败(记录主键为 0)"
                    }
                    return
                }
                list.add(rec)
                isNew = true
                diagT("upsert") { "upsert 新增 table=$table key=$key" }
            }
            trimLocked(table)
            markDirtyLocked()
        }
        // 第十四批:新帖首次入缓存 → onSnsNewPost 分发(仅 SnsInfo insert 路径)
        if (isNew && fromInsert && table == TBL_SNS) {
            runCatching {
                snsInsertListener?.invoke(key, cachedSnsById(key) ?: emptyMap())
            }.onFailure { Logger.w("WeChatSnsGuard: 新帖回调异常: $it") }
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

    /**
     * 存储层包装 delete(table, where, whereArgs) 入口:参数位置与 WCDB
     * 版一致,但 thisObject 是 storage 实例而非库句柄,快照改走已捕获
     * 的 SNS 连接;after 仍走 flushPending(只看 throwable 与 pending
     * 队列,与连接来源无关)。若包装 delete 内部又落到 WCDB delete,
     * 两路都会抓快照,靠 flushPending 的 5 秒去重只分发一次。
     */
    private fun onWrapperDeleteBefore(param: XC_MethodHook.MethodHookParam) {
        val table = param.args.getOrNull(0) as? String ?: return
        if (table != TBL_SNS && table != TBL_COMMENT) return
        diagT("wrapperDelete") {
            "存储层包装 delete table=$table where=${param.args.getOrNull(1)}"
        }
        val db = DbCapture.snsDb()
        if (db == null) {
            diagW("存储层包装 delete: SNS 连接未捕获,快照跳过 table=$table")
            return
        }
        val where = param.args.getOrNull(1) as? String
        val args = normalizeArgs(param.args.getOrNull(2))
        snapshotInto(db, table, where, args)
    }

    // ================= 存储层 delete(long) 感知 + 拦截(v40) =================

    /** 存储层 delete(long) 的 before/after 配对(after 抛异常要撤销 before 的标记)。 */
    private class StoragePending(val snsId: Long, val marked: Boolean, val swallowed: Boolean = false)

    private val storagePending = ThreadLocal<StoragePending>()

    /**
     * SnsInfoStorage.delete(long) before(v40 起拦截,WA/WeKit 式保帖):先 diag
     * (含调用栈与来源猜测),再走既有标记通路:缓存里有该帖且未标
     * deleted 就标 deleted+deletedAt 落盘,并复用 dispatchDeleteCallback
     * 分发 onSnsDelete(5 秒去重与其它路径共用)。拦截判定:该帖在缓存里
     * 且归档开着 → param.result = true 吞掉删除(原方法不执行,本地行
     * 保留,朋友圈里照旧可见,只是缓存条目带 deleted 标记);不在缓存
     * 里(没归档过的帖)则放行原方法真删。放行后原方法抛异常时由
     * [onStorageDeleteAfter] 撤销标记(回调已分发,撤不回来,只修缓存);
     * 已吞掉的删除原方法根本没跑,after 无需撤销。
     */
    private fun onStorageDeleteBefore(param: XC_MethodHook.MethodHookParam) {
        val snsId = (param.args.getOrNull(0) as? Number)?.toLong() ?: return
        val frames = callerFrames()
        val guess = guessDeleteSource(snsId, frames)
        diag(
            "存储层 delete(long) snsId=$snsId source=$guess stack=" +
                frames.joinToString(" < ") { it.substringAfterLast('.') }
        )
        var record: JSONObject? = null
        var marked = false
        var swallowed = false
        synchronized(cacheLock) {
            ensureLoadedLocked()
            val rec = snsRecords.lastOrNull { it.optLong("snsId") == snsId }
            record = rec
            if (rec != null && isArchiveEnabled()) {
                // 在缓存里 = 要保的帖:无论是否已标过 deleted,每次删除
                // 尝试都吞掉(同步重试删同一帖时同理),不让本地行真没
                swallowed = true
                if (!rec.optBoolean("deleted")) {
                    rec.put("deleted", true)
                    rec.put("deletedAt", System.currentTimeMillis())
                    markDirtyLocked()
                    marked = true
                }
            }
        }
        if (swallowed) {
            // 伪造删除成功(boolean true):调用方(UI/同步)以为删成
            // 了,不会报错重试;本地 SnsInfo 行原样保留
            param.result = true
            diag("存储层 delete(long) 已拦截 snsId=$snsId:本地行保留,伪造删除成功")
        }
        // 行级墓碑探针(仅 DIAG):拦截命中后盯删后紧跟的那次整行
        // update 到底改了哪列(见 probeRowOnIntercept)
        if (swallowed) probeRowOnIntercept(snsId)
        storagePending.set(StoragePending(snsId, marked, swallowed))
        val rec = record
        if (rec != null) {
            val key = dedupeKey(TBL_SNS, rec)
            if (key != null && markRecent(key)) {
                dispatchDeleteCallback(TBL_SNS, rec, key)
            }
        } else {
            diag("存储层 delete(long) snsId=$snsId 不在缓存中,无快照可分发")
        }
    }

    /** SnsInfoStorage.delete(long) after:原方法抛异常 = 删除没成,撤销 before 打的标记。 */
    private fun onStorageDeleteAfter(param: XC_MethodHook.MethodHookParam) {
        val sp = storagePending.get() ?: return
        storagePending.remove()
        // 已拦截的删除原方法没执行,标记就是最终状态,不存在撤销问题
        if (sp.swallowed) return
        if (param.throwable == null || !sp.marked) return
        synchronized(cacheLock) {
            ensureLoadedLocked()
            val rec = snsRecords.lastOrNull { it.optLong("snsId") == sp.snsId }
            if (rec != null && rec.optBoolean("deleted")) {
                rec.put("deleted", false)
                rec.put("deletedAt", 0L)
                markDirtyLocked()
            }
        }
        diag(
            "存储层 delete(long) 原方法抛异常,撤销 deleted 标记 snsId=${sp.snsId}" +
                "(回调已在 before 分发,无法撤回)"
        )
    }

    // ================= 行级墓碑探针(仅 DIAG,定位"行在帖不在") =================

    /** 探针快照逐个打的标量列(顺序即日志顺序;snsId 单独打在行首)。 */
    private val PROBE_SCALAR_COLS = listOf(
        "userName", "localFlag", "sourceType", "type", "head", "subType",
        "localPrivate", "pravited", "likeFlag", "serverExtFlag",
        "createTime", "stringSeq"
    )

    /** 探针盯长度+头部 hex 的 BLOB 列(正文/属性/帖子缓冲,墓碑可能重写其一)。 */
    private val PROBE_BLOB_COLS = listOf("content", "attrBuf", "postBuf")

    /**
     * 墓碑探针入口:存储层 delete(long) 拦截命中时调用(仅 DIAG)。
     * 真机实证(LSPosed_50/51,8.0.80):拦截保住行后约 50ms,同线程
     * 有一次 updateWithOnConflict(where=snsId=?,全列回写),重进
     * 朋友圈帖子仍不显示——疑似那次 update 把某列改成墓碑态被
     * 时间线查询过滤。故拦截当场查一次整行打「拦截时」快照,再
     * 延迟 1.5 秒(盖住那次 update)查第二次并逐列 diff。只读不
     * 写,不改拦截行为;查询失败只打日志。
     */
    private fun probeRowOnIntercept(snsId: Long) {
        if (!DIAG) return
        val before = probeReadRow(snsId)
        probeFormatRow("拦截时", snsId, before)
        runCatching {
            flushExecutor.schedule({
                runCatching {
                    val after = probeReadRow(snsId)
                    probeFormatRow("拦截后1.5s", snsId, after)
                    probeDiffRows(snsId, before, after)
                }.onFailure {
                    diagW("行探针 snsId=$snsId: 延迟复查异常: ${DbCapture.describe(it)}")
                }
            }, 1500, TimeUnit.MILLISECONDS)
        }.onFailure {
            diagW("行探针 snsId=$snsId: 延迟复查调度失败: ${DbCapture.describe(it)}")
        }
    }

    /** 走已捕获的 SNS 连接查一行 SnsInfo 整行;查不到/连接未捕获返回 null(原因打在日志里)。 */
    private fun probeReadRow(snsId: Long): LinkedHashMap<String, Any?>? {
        val db = DbCapture.snsDb()
        if (db == null) {
            diagW("行探针 snsId=$snsId: SNS 库连接未捕获,查行跳过")
            return null
        }
        return runCatching {
            DbCapture.queryOn(
                db, "SELECT * FROM SnsInfo WHERE snsId = ?",
                arrayOf(snsId.toString())
            ).use { c -> readRawRows(c).firstOrNull() }
        }.getOrElse {
            diagW("行探针 snsId=$snsId: 查行失败: ${DbCapture.describe(it)}")
            null
        }
    }

    /** 一行快照打成一条日志:标量列逐个列值,BLOB 列只打长度与前 32 字节 hex(不打全文)。 */
    private fun probeFormatRow(tag: String, snsId: Long, row: Map<String, Any?>?) {
        if (row == null) {
            diag("行快照[$tag] snsId=$snsId: 行不存在(查询落空,可能已被真删)")
            return
        }
        val sb = StringBuilder("行快照[$tag] snsId=$snsId")
        for (col in PROBE_SCALAR_COLS) {
            sb.append(' ').append(col).append('=').append(probeScalarText(row[col]))
        }
        for (col in PROBE_BLOB_COLS) {
            val b = row[col] as? ByteArray
            sb.append(' ').append(col).append("Len=").append(b?.size ?: -1)
            if (b != null) sb.append(' ').append(col).append("Head=").append(probeHexHead(b))
        }
        diag(sb.toString())
    }

    /**
     * 两次快照逐列 diff(覆盖行内全部列,不止快照列单):标量值变了
     * 打 `行diff snsId=... 列名: 旧值 -> 新值`;BLOB 长度变了打
     * `...Len: 旧 -> 新`,长度不变但字节变了打头部 hex 对比;全同
     * 打一条汇总。
     */
    private fun probeDiffRows(
        snsId: Long,
        before: Map<String, Any?>?,
        after: Map<String, Any?>?
    ) {
        if (before == null || after == null) {
            diag(
                "行diff snsId=$snsId: 快照缺失" +
                    "(before=${before != null} after=${after != null}),无法 diff"
            )
            return
        }
        var changed = 0
        val cols = LinkedHashSet<String>().apply {
            addAll(before.keys)
            addAll(after.keys)
        }
        for (col in cols) {
            if (col == "snsId") continue
            val o = before[col]
            val n = after[col]
            if (o is ByteArray || n is ByteArray) {
                val ob = o as? ByteArray
                val nb = n as? ByteArray
                val oLen = ob?.size ?: -1
                val nLen = nb?.size ?: -1
                when {
                    oLen != nLen -> {
                        diag("行diff snsId=$snsId ${col}Len: $oLen -> $nLen")
                        changed++
                    }
                    ob != null && nb != null && !ob.contentEquals(nb) -> {
                        diag(
                            "行diff snsId=$snsId $col: 长度不变($oLen)但字节已变 " +
                                "head ${probeHexHead(ob)} -> ${probeHexHead(nb)}"
                        )
                        changed++
                    }
                }
            } else if (o != n) {
                diag(
                    "行diff snsId=$snsId $col: " +
                        "${probeScalarText(o)} -> ${probeScalarText(n)}"
                )
                changed++
            }
        }
        if (changed == 0) {
            diag("行diff snsId=$snsId: 1.5s 内整行无变化(标量与 BLOB 均同)")
        }
    }

    /** 标量值打日志用文本:字符串截断防刷屏,其余原样。 */
    private fun probeScalarText(v: Any?): String = when (v) {
        null -> "null"
        is String -> if (v.length > 64) v.take(64) + "…" else v
        else -> v.toString()
    }

    /** BLOB 头部 hex(最多前 32 字节),只比对 protobuf 头结构,不打全文。 */
    private fun probeHexHead(b: ByteArray): String {
        val n = minOf(b.size, 32)
        val sb = StringBuilder(n * 2)
        for (i in 0 until n) {
            val v = b[i].toInt() and 0xFF
            sb.append("0123456789abcdef"[v shr 4])
                .append("0123456789abcdef"[v and 0xF])
        }
        return sb.toString()
    }

    /** hook 回调里取调用方类名(全名,跳过 Xposed/宿主自身帧),供来源判别与日志。 */
    private fun callerFrames(limit: Int = 6): List<String> {
        val out = ArrayList<String>()
        for (e in Throwable().stackTrace) {
            val cn = e.className
            if (cn.startsWith("de.robv.") || cn.startsWith("simple.hook.webox.") ||
                cn.startsWith("java.lang.") || cn.contains("XC_MethodHook")
            ) {
                continue
            }
            out.add(cn)
            if (out.size >= limit) break
        }
        return out
    }

    /**
     * 删除来源轻量判别(只记日志,本轮不改回调签名):调用栈含朋友圈
     * UI 类名片段,或该帖作者是自己 → "ui/self";否则多半是同步/
     * 系统侧删除 → "sync"。
     */
    private fun guessDeleteSource(snsId: Long, frames: List<String>): String {
        val uiHit = frames.any {
            it.contains("SnsUploadUI") || it.contains("SnsGalleryUI") ||
                it.contains("Timeline")
        }
        if (uiHit) return "ui/self"
        val self = runCatching { SelfInfo.wxId }.getOrDefault("")
        if (self.isNotEmpty()) {
            val author = synchronized(cacheLock) {
                ensureLoadedLocked()
                snsRecords.lastOrNull { it.optLong("snsId") == snsId }
                    ?.optString("userName")
            }
            if (author == self) return "ui/self"
        }
        return "sync"
    }

    private val deleteSqlRe = Regex(
        """^\s*delete\s+from\s+(SnsInfo|SnsComment)\b""", RegexOption.IGNORE_CASE
    )
    private val insertSqlRe = Regex(
        """^\s*(insert|replace)\s+into\s+(SnsInfo|SnsComment)\b""",
        RegexOption.IGNORE_CASE
    )
    private val idEqRe = Regex(
        """(snsId|commentSvrID)\s*=\s*(\d+)""", RegexOption.IGNORE_CASE
    )

    /** execSQL("DELETE FROM SnsInfo WHERE snsId = ?"[, bindArgs]) 安全网;INSERT 只记一次日志。 */
    private fun onExecSqlBefore(param: XC_MethodHook.MethodHookParam) {
        val sql = param.args.getOrNull(0) as? String ?: return
        execSqlSense(sql, param.args.getOrNull(1) as? Array<*>, param.thisObject, noteConn = true)
    }

    /**
     * 存储层包装 execSQL(标记串, SQL[, bindArgs]) 入口:签名与 WCDB 版
     * 不同,SQL 在 args[1]、bind 在 args[2];快照走已捕获的 SNS 连接
     * (thisObject 是 storage 实例,不是库句柄,不能拿来查快照)。
     */
    private fun onWrapperExecSqlBefore(param: XC_MethodHook.MethodHookParam) {
        val sql = param.args.getOrNull(1) as? String ?: return
        execSqlSense(sql, param.args.getOrNull(2) as? Array<*>, DbCapture.snsDb(), noteConn = false)
    }

    /**
     * execSQL 删除感知共用体(WCDB 版与存储层包装版只差 SQL/bind 的
     * 参数位置与快照连接来源,判定与快照逻辑共用一份)。
     * @param dbObj 快照查询用的连接(WCDB 版 = thisObject;包装版 = 已捕获的 SNS 连接,可为 null)
     * @param noteConn 是否把 dbObj 记为 SNS 连接(WCDB 版顺手捕获;包装版的 thisObject 不是连接,不记)
     */
    private fun execSqlSense(
        sql: String,
        bindArr: Array<*>?,
        dbObj: Any?,
        noteConn: Boolean
    ) {
        // 诊断:凡 SQL 提到朋友圈两表(DELETE/INSERT/UPDATE/其它都算)
        // 先全量记一条,看清删除/写入到底有没有走 execSQL 这条路
        if (sql.contains(TBL_SNS, ignoreCase = true) ||
            sql.contains(TBL_COMMENT, ignoreCase = true)
        ) {
            val bindCount = bindArr?.size ?: 0
            diagT("execSQL") {
                "execSQL bindArgs=$bindCount sql=" +
                    sql.replace(Regex("\\s+"), " ").take(200)
            }
        }
        insertSqlRe.find(sql)?.let { im ->
            // execSQL 直写拿不到 ContentValues,组装不出整行:不硬凑,
            // 每表只打一条日志说明这条路没缓存到(其余路径不受影响)
            val isSns = im.groupValues[2].equals(TBL_SNS, ignoreCase = true)
            val flag = if (isSns) snsInsertSqlLogged else commentInsertSqlLogged
            if (flag.compareAndSet(false, true)) {
                Logger.w(
                    "WeChatSnsGuard: execSQL INSERT INTO " +
                        (if (isSns) TBL_SNS else TBL_COMMENT) +
                        " 无 ContentValues 可组装,该路径未缓存(仅记录一次)"
                )
            }
            return
        }
        val m = deleteSqlRe.find(sql) ?: return
        val table = if (m.groupValues[1].equals(TBL_SNS, ignoreCase = true)) {
            TBL_SNS
        } else {
            TBL_COMMENT
        }
        if (noteConn && dbObj != null) DbCapture.noteSnsConnection(dbObj)
        // ? 占位符按绑定参数顺序替换成字面值,再统一用正则解 id
        val bind = bindArr?.map { it?.toString() ?: "" }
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
        fun snap(tbl: String, where: String, args: Array<String>) {
            if (dbObj != null) {
                snapshotInto(dbObj, tbl, where, args)
            } else {
                diagW("execSQL 删除感知: 无可用 SNS 连接,快照跳过 table=$tbl where=$where")
            }
        }
        when {
            table == TBL_SNS && snsId != null ->
                snap(table, "snsId = ?", arrayOf(snsId!!))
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
                snap(table, where, args)
            }
            table == TBL_COMMENT && snsId != null ->
                snap(table, "snsID = ?", arrayOf(snsId!!))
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
        // 诊断:删除/软删感知第一步——快照抓到几行是重点嫌疑
        // (0 行 = where/args 与库里对不上,后面的打标记无从谈起)
        if (rows.isEmpty()) {
            diagW(
                "快照 0 行 table=$table where=$where args=${args.joinToString(",")}" +
                    "(删除感知落空重点嫌疑)"
            )
            return
        }
        diag(
            "快照命中 table=$table where=$where args=${args.joinToString(",")} " +
                "抓到 ${rows.size} 行"
        )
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

    // ================= 删除 → 打标记 + 分发 =================

    private fun flushPending(param: XC_MethodHook.MethodHookParam) {
        val list = pending.get() ?: return
        pending.remove()
        // 原方法抛异常 = 这次写/删没有成功(after 回调照样会被调):
        // 快照直接作废,不能据此打 deleted 标记、更不能分发删除回调
        if (param.throwable != null) {
            diag("flushPending: 原方法抛异常,${list.size} 组快照作废未打标记")
            return
        }
        var marked = 0
        var skipped = 0
        val markedIds = ArrayList<Long>()
        for (pd in list) {
            for (row in pd.rows) {
                val record = buildRecord(pd.table, row)
                val key = record?.let { dedupeKey(pd.table, it) }
                if (record == null || key == null || !markRecent(key)) {
                    skipped++
                    continue
                }
                if (isArchiveEnabled()) markDeleted(pd.table, record)
                marked++
                markedIds.add(
                    if (pd.table == TBL_SNS) record.optLong("snsId")
                    else record.optLong("commentSvrID")
                )
                dispatchDeleteCallback(pd.table, record, key)
            }
        }
        // 诊断:本批删除落地汇总(快照行数 vs 真正标上 deleted 的条数)
        diag(
            "flushPending: 快照 ${list.sumOf { it.rows.size }} 行,标 deleted $marked 条 " +
                "ids=$markedIds,跳过 $skipped 条(组装失败/无键/5 秒去重)"
        )
    }

    /**
     * 删除回调分发(删除事件 flushPending 与对账标记共用一份,别复制):
     * 回调快照口径同第十一批——这是删除瞬间的行,带本次删除的标记
     * 与时间(缓存关着没落盘时也一样)。
     */
    private fun dispatchDeleteCallback(table: String, record: JSONObject, key: String) {
        val snap = recordToMap(table, record)
        snap["deleted"] = true
        snap["deletedAt"] = System.currentTimeMillis()
        runCatching {
            if (table == TBL_SNS) {
                snsDeleteListener?.invoke(record.optLong("snsId"), snap)
            } else {
                snsCommentDeleteListener?.invoke(record.optLong("snsID"), snap)
            }
        }.onFailure {
            Logger.w("WeChatSnsGuard: 删除回调分发异常: ${DbCapture.describe(it)}")
        }
        Logger.i(
            "WeChatSnsGuard: 删除已感知 table=$table key=$key" +
                "(缓存条目已打已删除标记)"
        )
    }

    // ================= 对账式删除标记(仅帖子) =================

    private val lastReconcileAt = java.util.concurrent.atomic.AtomicLong(0L)
    private val reconcileRunning = java.util.concurrent.atomic.AtomicBoolean(false)

    /** 对账判定输入:缓存帖子的 (snsId, createTime 秒, deleted) 投影。 */
    data class SnsCacheEntry(val snsId: Long, val createTimeSec: Long, val deleted: Boolean)

    /** 对账判定结果:要新标 deleted 的 snsId、要撤销 deleted 的 snsId。 */
    data class ReconcilePlan(val toMarkDeleted: List<Long>, val toUnmarkDeleted: List<Long>)

    /**
     * 对账判定(纯函数,本地驱动单测覆盖):
     * - live 为空不敢判(查不到 ≠ 全删了),整轮空转;
     * - 未删帖不在 live 里、且 createTime 不早于 live 最旧一条
     *   (落在微信仍保留的时间窗内,排除按龄淘汰)、且发帖已过
     *   [RECONCILE_GRACE_SEC] 秒宽限(排除发布竞态)→ 判已删;
     * - 已标删的帖又出现在 live 里 → 撤销(误标不永久化)。
     */
    fun reconcilePlan(
        cached: List<SnsCacheEntry>,
        live: List<Pair<Long, Long>>,
        nowMs: Long
    ): ReconcilePlan {
        if (live.isEmpty()) return ReconcilePlan(emptyList(), emptyList())
        val liveIds = HashSet<Long>(live.size)
        var liveOldest = Long.MAX_VALUE
        for ((id, ct) in live) {
            liveIds.add(id)
            if (ct < liveOldest) liveOldest = ct
        }
        val nowSec = nowMs / 1000L
        val toMark = ArrayList<Long>()
        val toUnmark = ArrayList<Long>()
        for (e in cached) {
            if (e.snsId == 0L) continue
            val inLive = e.snsId in liveIds
            if (e.deleted) {
                if (inLive) toUnmark.add(e.snsId)
            } else if (!inLive &&
                e.createTimeSec >= liveOldest &&
                nowSec - e.createTimeSec > RECONCILE_GRACE_SEC
            ) {
                toMark.add(e.snsId)
            }
        }
        return ReconcilePlan(toMark, toUnmark)
    }

    /** SnsInfo 写事件后触发:20 秒节流 + 单飞,实际对账丢到 flushExecutor 守护线程,不堵写线程。 */
    private fun maybeReconcile() {
        // 开关关着时缓存既不长也不标,对账无从谈起(与 upsert 同口径)
        if (!isArchiveEnabled()) return
        val now = System.currentTimeMillis()
        if (now - lastReconcileAt.get() < RECONCILE_MIN_INTERVAL_MS) return
        if (!reconcileRunning.compareAndSet(false, true)) return
        lastReconcileAt.set(now)
        runCatching {
            flushExecutor.execute {
                try {
                    reconcileOnce()
                } finally {
                    reconcileRunning.set(false)
                }
            }
        }.onFailure {
            reconcileRunning.set(false)
            Logger.w("WeChatSnsGuard: 对账调度失败: ${DbCapture.describe(it)}")
        }
        // 同一趟顺带试回填(没成功过才排队,库连接未捕获时留待下次)
        maybeBackfill()
    }

    /** 一次对账:拉 live 全表 → reconcilePlan 判定 → 锁内落标记 → 锁外分发 onSnsDelete。 */
    private fun reconcileOnce() {
        val db = DbCapture.snsDb()
        if (db == null) {
            diag("对账跳过: SNS 库连接未捕获(本进程还没写过 SnsInfo/SnsComment)")
            return
        }
        val live = runCatching {
            val out = ArrayList<Pair<Long, Long>>()
            DbCapture.queryOn(db, "SELECT snsId, createTime FROM SnsInfo", emptyArray())
                .use { c ->
                    val iId = c.getColumnIndex("snsId")
                    val iCt = c.getColumnIndex("createTime")
                    while (c.moveToNext()) {
                        out.add(c.getLong(iId) to c.getLong(iCt))
                    }
                }
            out
        }.getOrElse {
            diagW("对账查询 SnsInfo 失败,本轮跳过: ${DbCapture.describe(it)}")
            return
        }
        if (live.isEmpty()) {
            diag("对账跳过: live 集合为空(表为空或查询异常,不敢据此判删)")
            return
        }
        val now = System.currentTimeMillis()
        val cached = synchronized(cacheLock) {
            ensureLoadedLocked()
            snsRecords.map {
                SnsCacheEntry(
                    it.optLong("snsId"), it.optLong("createTime"), it.optBoolean("deleted")
                )
            }
        }
        val plan = reconcilePlan(cached, live, now)
        val liveOldest = live.minOf { it.second }
        diag(
            "对账完成: live=${live.size} liveOldest=$liveOldest " +
                "新标 deleted=${plan.toMarkDeleted} 撤销 deleted=${plan.toUnmarkDeleted}"
        )
        if (plan.toMarkDeleted.isEmpty() && plan.toUnmarkDeleted.isEmpty()) return
        // 锁内按当前状态二次核对再落标记(判定用的是锁外快照,期间
        // 可能有真删除事件先标了、或撤销已生效),落盘走脏标记+防抖
        val markedRecords = ArrayList<JSONObject>()
        synchronized(cacheLock) {
            ensureLoadedLocked()
            var changed = false
            for (id in plan.toMarkDeleted) {
                val rec = snsRecords.lastOrNull {
                    it.optLong("snsId") == id && !it.optBoolean("deleted")
                } ?: continue
                rec.put("deleted", true)
                rec.put("deletedAt", now)
                markedRecords.add(rec)
                changed = true
            }
            for (id in plan.toUnmarkDeleted) {
                val rec = snsRecords.lastOrNull {
                    it.optLong("snsId") == id && it.optBoolean("deleted")
                } ?: continue
                rec.put("deleted", false)
                rec.put("deletedAt", 0L)
                diag("对账撤销误标: snsId=$id 又出现在 live 里,deleted 标记已撤销")
                changed = true
            }
            if (changed) markDirtyLocked()
        }
        // 分发 onSnsDelete:与删除事件同一条分发函数,含 5 秒去重
        for (rec in markedRecords) {
            val key = dedupeKey(TBL_SNS, rec) ?: continue
            if (!markRecent(key)) continue
            dispatchDeleteCallback(TBL_SNS, rec, key)
        }
    }

    /**
     * 启动回填:把微信本地 SnsInfo 里已有的帖子一次性收进缓存。
     * 只补"钩子没见过写入"的老帖——装模块之前刷过的朋友圈都在
     * 库里躺着,光靠写事件永远等不到它们;回填后删了也能标出来。
     * 触发点:hook 后 30 秒首次尝试 + 每次 SnsInfo 写事件后重试,
     * 直到成功一次为止。只读不写微信的库,走 upsertFromRow 的
     * 既有转换(不发 onSnsNewPost),已在缓存里的行直接跳过。
     */
    private fun maybeBackfill() {
        if (backfillDone.get() || !isArchiveEnabled()) return
        runCatching {
            flushExecutor.execute {
                try {
                    backfillOnce()
                } catch (t: Throwable) {
                    Logger.w("WeChatSnsGuard: 回填异常: ${DbCapture.describe(t)}")
                }
            }
        }.onFailure {
            Logger.w("WeChatSnsGuard: 回填调度失败: ${DbCapture.describe(it)}")
        }
    }

    private fun backfillOnce() {
        if (backfillDone.get()) return
        val db = DbCapture.snsDb() ?: return
        val cachedIds = synchronized(cacheLock) {
            ensureLoadedLocked()
            snsRecords.mapTo(HashSet()) { it.optLong("snsId") }
        }
        var seen = 0
        var added = 0
        runCatching {
            DbCapture.queryOn(
                db, "SELECT * FROM SnsInfo ORDER BY createTime DESC LIMIT $MAX_CACHE_SNS",
                emptyArray()
            ).use { c ->
                val cols = c.columnCount
                while (c.moveToNext()) {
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
                    seen++
                    val id = numOf(row, "snsId")
                    if (id == 0L || cachedIds.contains(id)) continue
                    upsertFromRow(TBL_SNS, row)
                    cachedIds.add(id)
                    added++
                }
            }
        }.onFailure {
            diagW("回填查询 SnsInfo 失败,下次写事件再试: ${DbCapture.describe(it)}")
            return
        }
        backfillDone.set(true)
        val total = synchronized(cacheLock) { snsRecords.size }
        diag("回填完成: live 表扫到 $seen 行, 新增 $added 条, 缓存现共 $total 条")
    }

    /** 删除落点:缓存里有对应条目就用删除瞬间快照刷新并打标记,没有就以 deleted 状态插入。 */
    private fun markDeleted(table: String, fresh: JSONObject) {
        val key = keyOfRecord(table, fresh)
        if (key == 0L) return
        synchronized(cacheLock) {
            ensureLoadedLocked()
            val list = listOf(table)
            val existing = list.lastOrNull { keyOfRecord(table, it) == key }
            val now = System.currentTimeMillis()
            if (existing != null) {
                val raw = existing.optJSONObject("raw")
                    ?: JSONObject().also { existing.put("raw", it) }
                val add = fresh.optJSONObject("raw")
                if (add != null) {
                    val ks = add.keys()
                    while (ks.hasNext()) {
                        val k = ks.next()
                        raw.put(k, add.opt(k))
                    }
                }
                applyDerived(table, existing)
                existing.put("deleted", true)
                existing.put("deletedAt", now)
            } else {
                fresh.put("deleted", true)
                fresh.put("deletedAt", now)
                list.add(fresh)
            }
            trimLocked(table)
            markDirtyLocked()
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

    // ================= 记录组装 =================

    private fun keyOf(table: String, row: Map<String, Any?>): Long =
        if (table == TBL_SNS) numOf(row, "snsId") else numOf(row, "commentSvrID")

    private fun keyOfRecord(table: String, record: JSONObject): Long =
        if (table == TBL_SNS) record.optLong("snsId") else record.optLong("commentSvrID")

    private fun listOf(table: String): ArrayList<JSONObject> =
        if (table == TBL_SNS) snsRecords else commentRecords

    private fun numOf(row: Map<String, Any?>, key: String): Long = when (val v = row[key]) {
        is Number -> v.toLong()
        is String -> v.toLongOrNull() ?: 0L
        else -> 0L
    }

    /** 原始行 → JSON raw:BLOB 列进 {$b64} 字段,其余列原样。 */
    private fun rowToRawJson(row: Map<String, Any?>): JSONObject {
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
        return raw
    }

    /** 从 raw 派生顶层索引字段(媒体解析/按 id 查都走顶层字段)。 */
    private fun applyDerived(table: String, record: JSONObject) {
        val raw = record.optJSONObject("raw") ?: return
        if (table == TBL_SNS) {
            record.put("snsId", rawNum(raw, "snsId"))
            record.put("userName", raw.optString("userName"))
            record.put("createTime", rawNum(raw, "createTime"))
            record.put("type", rawNum(raw, "type").toInt())
            record.put("sourceType", rawNum(raw, "sourceType").toInt())
            record.put("contentB64", rawB64(raw, "content"))
        } else {
            record.put("commentSvrID", rawNum(raw, "commentSvrID"))
            record.put("snsID", rawNum(raw, "snsID"))
            record.put("commentflag", rawNum(raw, "commentflag").toInt())
            record.put("curActionBufB64", rawB64(raw, "curActionBuf"))
        }
    }

    private fun rawNum(raw: JSONObject, key: String): Long = when (val v = raw.opt(key)) {
        is Number -> v.toLong()
        is String -> v.toLongOrNull() ?: 0L
        else -> 0L
    }

    private fun rawB64(raw: JSONObject, key: String): String {
        val v = raw.optJSONObject(key) ?: return ""
        return if (v.has("\$b64")) v.optString("\$b64") else ""
    }

    /** 整行 → 新缓存记录(未删);主键为 0 组不出记录,返回 null。 */
    private fun buildRecord(table: String, row: Map<String, Any?>): JSONObject? {
        val record = JSONObject()
        record.put("raw", rowToRawJson(row))
        record.put("deleted", false)
        record.put("deletedAt", 0L)
        record.put("cachedAt", System.currentTimeMillis())
        applyDerived(table, record)
        return if (keyOfRecord(table, record) == 0L) null else record
    }

    /** 半行(update 的 values)合并进既有记录:逐列覆盖 raw 并重派生,deleted 标记不动。 */
    private fun mergeIntoRecord(table: String, record: JSONObject, row: Map<String, Any?>) {
        val raw = record.optJSONObject("raw")
            ?: JSONObject().also { record.put("raw", it) }
        val add = rowToRawJson(row)
        val ks = add.keys()
        while (ks.hasNext()) {
            val k = ks.next()
            raw.put(k, add.opt(k))
        }
        record.put("cachedAt", System.currentTimeMillis())
        applyDerived(table, record)
    }

    /** 缓存记录 → 对外 Map(与 WeChatSnsQuery 的行口径一致,BLOB 给 UTF-8 尽力串,多 deleted/deletedAt)。 */
    private fun recordToMap(table: String, record: JSONObject): LinkedHashMap<String, Any?> {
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
        out["deleted"] = record.optBoolean("deleted")
        out["deletedAt"] = record.optLong("deletedAt")
        if (table == TBL_COMMENT) {
            val buf = unb64(record.optString("curActionBufB64"))
            out["contentText"] = WeChatSnsMedia.parseCommentText(buf)
        }
        return out
    }

    /** 缓存列表口径:行 Map + 从 content 解出的 text/mediaCount/contentType(列表页直接用,不必逐条查详情)。 */
    private fun cachedToMap(record: JSONObject): Map<String, Any?> {
        val out = recordToMap(TBL_SNS, record)
        val bytes = record.optString("contentB64")
            .takeIf { it.isNotEmpty() }?.let { unb64(it) }
        val detail = WeChatSnsMedia.parseTimeline(bytes)
        out["text"] = detail?.get("text") as? String ?: ""
        out["mediaCount"] = (detail?.get("mediaCount") as? Number)?.toInt() ?: 0
        out["contentType"] = (detail?.get("contentType") as? Number)?.toInt() ?: 0
        return out
    }

    // ================= 淘汰 =================

    /** 超限淘汰:先丢未删的最旧,再丢已删的最旧(deleted 条目优先保留)。 */
    private fun trimLocked(table: String) {
        val list = listOf(table)
        val cap = if (table == TBL_SNS) MAX_CACHE_SNS else MAX_CACHE_COMMENTS
        while (list.size > cap) {
            var victim = 0
            var victimRank = Int.MAX_VALUE
            var victimAge = Long.MAX_VALUE
            for (i in list.indices) {
                val r = list[i]
                val rank = if (r.optBoolean("deleted")) 1 else 0
                val age = ageOf(table, r)
                if (rank < victimRank || (rank == victimRank && age < victimAge)) {
                    victim = i
                    victimRank = rank
                    victimAge = age
                }
            }
            list.removeAt(victim)
        }
    }

    private fun ageOf(table: String, record: JSONObject): Long {
        // 已删条目按删除时间排队淘汰:刚删的老帖 deletedAt 很新,不该
        // 因为发帖时间早而排在删了很久的新帖前面被先淘汰
        if (record.optBoolean("deleted")) {
            val da = record.optLong("deletedAt")
            if (da > 0) return da
        }
        if (table == TBL_SNS) {
            val ct = record.optLong("createTime")
            if (ct > 0) return ct * 1000L
        }
        val ca = record.optLong("cachedAt")
        if (ca > 0) return ca
        return record.optLong("deletedAt")
    }

    // ================= 缓存存取 =================

    private fun weboxDir(): File {
        val app = DexResolver.hostApp()
        val dir = if (app != null && app.packageName == "com.tencent.mm") {
            File(app.filesDir, "WeBox")
        } else {
            File("/data/data/com.tencent.mm/files/WeBox")
        }
        runCatching { if (!dir.exists()) dir.mkdirs() }
        return dir
    }

    private fun cacheFile(): File = File(weboxDir(), "sns_cache.json")

    /** 原子落盘:先写 .tmp 再 rename,避免写一半进程被杀把缓存截断成坏 JSON。 */
    private fun writeCacheText(text: String) {
        val cf = cacheFile()
        val tmp = File(cf.parentFile, cf.name + ".tmp")
        tmp.writeText(text)
        if (!tmp.renameTo(cf)) {
            // 个别文件系统 rename 失败时退回直写,总比不落盘强
            cf.writeText(text)
            tmp.delete()
        }
    }

    private fun legacyArchiveFile(): File = File(weboxDir(), "sns_deleted_archive.json")

    private fun ensureLoadedLocked() {
        if (cacheLoaded) return
        cacheLoaded = true
        val cf = cacheFile()
        if (cf.exists()) {
            val ok = runCatching {
                val root = JSONObject(cf.readText())
                cacheEnabled = root.optBoolean("enabled", true)
                loadArray(root.optJSONArray("sns"), snsRecords)
                loadArray(root.optJSONArray("comments"), commentRecords)
                Logger.i(
                    "WeChatSnsGuard: 朋友圈缓存已加载 sns=${snsRecords.size} " +
                        "comments=${commentRecords.size} enabled=$cacheEnabled"
                )
                true
            }.getOrElse {
                Logger.w("WeChatSnsGuard: 缓存读取失败(备份坏文件后继续): ${DbCapture.describe(it)}")
                false
            }
            if (ok) {
                trimLocked(TBL_SNS)
                trimLocked(TBL_COMMENT)
                return
            }
            // 文件损坏(多半是旧版本落盘中途被杀截断的):先把坏文件改名
            // 留底,避免后续 flush 用空表覆盖掉它;然后继续往下走旧归档
            // 迁移分支(此前损坏文件存在时迁移永远走不到,归档数据一并丢)
            runCatching { cf.renameTo(File(cf.parentFile, cf.name + ".corrupt")) }
        }
        // 第十一批旧归档迁移:条目全是已删除,标 deleted 并入缓存,
        // 同步落盘一次再把旧文件改名 .migrated,之后不再写它
        val lf = legacyArchiveFile()
        if (!lf.exists()) return
        runCatching {
            val root = JSONObject(lf.readText())
            cacheEnabled = root.optBoolean("enabled", true)
            val sns = root.optJSONArray("sns")
            if (sns != null) {
                for (i in 0 until sns.length()) {
                    sns.optJSONObject(i)?.let {
                        it.put("deleted", true)
                        if (!it.has("cachedAt")) {
                            it.put("cachedAt", it.optLong("deletedAt"))
                        }
                        snsRecords.add(it)
                    }
                }
            }
            val comments = root.optJSONArray("comments")
            if (comments != null) {
                for (i in 0 until comments.length()) {
                    comments.optJSONObject(i)?.let {
                        it.put("deleted", true)
                        if (!it.has("cachedAt")) {
                            it.put("cachedAt", it.optLong("deletedAt"))
                        }
                        commentRecords.add(it)
                    }
                }
            }
            trimLocked(TBL_SNS)
            trimLocked(TBL_COMMENT)
            writeCacheText(serializeLocked())
            val renamed = runCatching {
                lf.renameTo(File(lf.parentFile, lf.name + ".migrated"))
            }.getOrDefault(false)
            Logger.i(
                "WeChatSnsGuard: 旧已删除归档已并入朋友圈缓存 sns=${snsRecords.size} " +
                    "comments=${commentRecords.size} 旧文件改名=$renamed"
            )
        }.onFailure {
            Logger.w("WeChatSnsGuard: 旧归档迁移失败(按空缓存继续): ${DbCapture.describe(it)}")
        }
    }

    private fun loadArray(arr: JSONArray?, into: ArrayList<JSONObject>) {
        if (arr == null) return
        for (i in 0 until arr.length()) {
            arr.optJSONObject(i)?.let { into.add(it) }
        }
    }

    /** 序列化当前内存态(cacheLock 下调用)。 */
    private fun serializeLocked(): String {
        val root = JSONObject()
        root.put("enabled", cacheEnabled)
        root.put("sns", JSONArray(snsRecords))
        root.put("comments", JSONArray(commentRecords))
        return root.toString()
    }

    /** 标脏 + 防抖:2.5 秒无新变更才落盘一次(SNS 写入频繁,不能每条都整文件重写)。 */
    private fun markDirtyLocked() {
        cacheDirty = true
        runCatching {
            flushFuture?.cancel(false)
            flushFuture = flushExecutor.schedule(
                Runnable { flushNow() }, FLUSH_DELAY_MS, TimeUnit.MILLISECONDS
            )
        }.onFailure {
            Logger.w("WeChatSnsGuard: 安排缓存落盘失败: ${DbCapture.describe(it)}")
        }
    }

    /** flushNow 串行锁:防抖线程与任意调用线程的两次落盘不交错(序列化+写整体串行)。 */
    private val flushLock = Any()

    /** 立即落盘(防抖到期/清空/开关变更时调用):序列化在锁内,写文件在锁外。 */
    private fun flushNow() {
        synchronized(flushLock) {
            var counts: Pair<Int, Int>? = null
            val text: String? = synchronized(cacheLock) {
                ensureLoadedLocked()
                if (cacheDirty) {
                    cacheDirty = false
                    counts = snsRecords.size to commentRecords.size
                    serializeLocked()
                } else {
                    null
                }
            }
            if (text == null) return
            runCatching {
                writeCacheText(text)
                diag(
                    "flushNow 落盘成功 path=${cacheFile().absolutePath} " +
                        "sns=${counts?.first} comments=${counts?.second} bytes=${text.length}"
                )
            }.onFailure {
                synchronized(cacheLock) { cacheDirty = true }
                diagW(
                    "flushNow 落盘失败 path=${cacheFile().absolutePath} " +
                        "sns=${counts?.first} comments=${counts?.second}: ${DbCapture.describe(it)}"
                )
                Logger.w("WeChatSnsGuard: 缓存保存失败: ${DbCapture.describe(it)}")
            }
        }
    }

    // ================= 对外 API(ApiBridge 调用) =================

    fun isArchiveEnabled(): Boolean = synchronized(cacheLock) {
        ensureLoadedLocked()
        cacheEnabled
    }

    fun setArchiveEnabled(enabled: Boolean) {
        synchronized(cacheLock) {
            ensureLoadedLocked()
            cacheEnabled = enabled
            cacheDirty = true
        }
        flushNow()
        Logger.i("WeChatSnsGuard: 朋友圈缓存开关 -> $enabled(关=既不缓存也不归档,回调照常)")
    }

    // ---- 全量缓存(第十二批) ----

    /** 全部缓存帖子(按 createTime 新→旧),每条带 deleted 标记与解出的 text/mediaCount。 */
    fun cachedSnsList(limit: Int): List<Map<String, Any?>> {
        // 上限对齐缓存容量:此前钳到 500,Ext/Combo 的缓存统计与搜索
        // 拿满也只能看到最新 500 条(缓存明明存了 2000 条)
        val n = limit.coerceIn(1, MAX_CACHE_SNS)
        val out = synchronized(cacheLock) {
            ensureLoadedLocked()
            snsRecords
                .sortedByDescending { sortKey(it) }
                .take(n)
                .map { cachedToMap(it) }
        }
        diagT("readList") {
            "cachedSnsList 返回 ${out.size} 条,其中 deleted " +
                "${out.count { it["deleted"] == true }} 条"
        }
        return out
    }

    fun cachedSnsById(snsId: Long): Map<String, Any?>? {
        if (snsId == 0L) return null
        return synchronized(cacheLock) {
            ensureLoadedLocked()
            snsRecords.lastOrNull { it.optLong("snsId") == snsId }
                ?.let { cachedToMap(it) }
        }
    }

    /** 缓存帖子总数(只计动态,不含评论)。 */
    fun cachedSnsCount(): Int {
        val counts = synchronized(cacheLock) {
            ensureLoadedLocked()
            snsRecords.size to snsRecords.count { it.optBoolean("deleted") }
        }
        diagT("readCount") {
            "cachedSnsCount 返回 ${counts.first},其中 deleted ${counts.second} 条"
        }
        return counts.first
    }

    /** 某条缓存记录的 content 原始字节 + 是否已删除(详情/媒体解析的缓存兜底)。 */
    fun cachedContentBytes(snsId: Long): Pair<ByteArray, Boolean>? {
        if (snsId == 0L) return null
        return synchronized(cacheLock) {
            ensureLoadedLocked()
            snsRecords.lastOrNull { it.optLong("snsId") == snsId }?.let { rec ->
                rec.optString("contentB64")
                    .takeIf { it.isNotEmpty() }
                    ?.let { unb64(it) to rec.optBoolean("deleted") }
            }
        }
    }

    /** 清空整个缓存(帖子+评论,含已删除条目)。 */
    fun clearCache(): Boolean {
        synchronized(cacheLock) {
            ensureLoadedLocked()
            snsRecords.clear()
            commentRecords.clear()
            cacheDirty = true
        }
        flushNow()
        Logger.i("WeChatSnsGuard: 朋友圈缓存已清空")
        return true
    }

    // ---- 已删除视图(第十一批 API,第十二批起改为从缓存筛 deleted 条目,语义不变) ----

    /** 已删除动态列表(按 deletedAt 新→旧)。 */
    fun deletedSnsList(limit: Int): List<Map<String, Any?>> {
        val n = limit.coerceIn(1, MAX_CACHE_SNS)
        return synchronized(cacheLock) {
            ensureLoadedLocked()
            snsRecords.filter { it.optBoolean("deleted") }
                .sortedByDescending { it.optLong("deletedAt") }
                .take(n)
                .map { recordToMap(TBL_SNS, it) }
        }
    }

    fun deletedSnsById(snsId: Long): Map<String, Any?>? {
        if (snsId == 0L) return null
        return synchronized(cacheLock) {
            ensureLoadedLocked()
            snsRecords.lastOrNull {
                it.optLong("snsId") == snsId && it.optBoolean("deleted")
            }?.let { recordToMap(TBL_SNS, it) }
        }
    }

    /** 某条动态下已删除的评论列表(按 deletedAt 新→旧)。 */
    fun deletedSnsComments(snsId: Long): List<Map<String, Any?>> {
        if (snsId == 0L) return emptyList()
        return synchronized(cacheLock) {
            ensureLoadedLocked()
            commentRecords.filter {
                it.optLong("snsID") == snsId && it.optBoolean("deleted")
            }.sortedByDescending { it.optLong("deletedAt") }
                .map { recordToMap(TBL_COMMENT, it) }
        }
    }

    /** 已删除归档里某条动态的 content 原始字节(媒体解析用;第十二批起即缓存口径)。 */
    fun deletedSnsContentBytes(snsId: Long): ByteArray? =
        cachedContentBytes(snsId)?.first

    /** 只清已删除条目(帖子+评论),未删的缓存保留——与 clearCache 区分。 */
    fun clearDeleted(): Boolean {
        synchronized(cacheLock) {
            ensureLoadedLocked()
            snsRecords.removeAll { it.optBoolean("deleted") }
            commentRecords.removeAll { it.optBoolean("deleted") }
            cacheDirty = true
        }
        flushNow()
        Logger.i("WeChatSnsGuard: 已删除记录已清空(未删缓存保留)")
        return true
    }

    private fun sortKey(record: JSONObject): Long {
        val ct = record.optLong("createTime")
        return if (ct > 0) ct * 1000L else record.optLong("cachedAt")
    }

    private fun b64(bytes: ByteArray): String =
        Base64.encodeToString(bytes, Base64.NO_WRAP)

    private fun unb64(s: String): ByteArray =
        if (s.isEmpty()) ByteArray(0)
        else runCatching { Base64.decode(s, Base64.NO_WRAP) }.getOrDefault(ByteArray(0))
}
