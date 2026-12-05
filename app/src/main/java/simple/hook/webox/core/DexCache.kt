package simple.hook.webox.core

import android.content.Context
import android.content.SharedPreferences
import java.io.File
import java.security.MessageDigest

/**
 * DexKit 定位结果缓存层(对齐 WeKit `DexCacheManager` 的失效模型,独立实现;
 * WeKit 出处:WeKit/app/src/main/java/dev/ujhhgtg/wekit/dexkit/cache/DexCacheManager.kt)。
 *
 * WeKit 的模型是三段式失效:
 * 1. **全局版本门**:启动时把宿主版本串(versionName+versionCode)存进 prefs
 *    (key `host_version`),与当前宿主不一致就清空全部缓存文件再重扫
 *    (DexCacheManager.init,由 WeLauncher.init 调用);
 * 2. **逐项签名校验**:每个定位项的缓存文件里存 `methodHash`(构建期对
 *    resolveDex 方法体源码生成的 MD5,见 WeKit buildSrc 的
 *    GenerateMethodHashesTask),定位代码一改,该项缓存自动作废;
 * 3. **完整性校验**:缓存里每个委托 key 都必须有非空值,缺一个整项重扫;
 *    读缓存抛异常就删文件、当未命中处理,全程不阻塞启动。
 *
 * WeBox 没有 WeKit 的构建期哈希任务,等价物是 **DexResolver 各查询方法把
 * 全部查询参数拼成的定位签名**(特征串/包范围/结构过滤都在签名内,任一
 * 参数或调用点常量变了,签名就变、旧条目自然够不着)。在此之上补齐
 * WeKit 有而旧版 WeBox 缓存缺的两件:
 *
 * - **宿主指纹门(对应第 1 段,且比 WeKit 更强)**:指纹 =
 *   versionName + versionCode + **宿主 APK 的 sourceDir 路径、文件大小、
 *   文件修改时间 + PackageInfo.lastUpdateTime**,SHA-1 摘要后存 prefs 的
 *   `__fp__` 键。首次读写缓存时比对:不一致(微信升级/同版本热更新/
 *   APK 被替换)→ `clear()` 全部条目后重存指纹,旧定位结果整表作废。
 *   WeKit 只用版本串,同 versionCode 的灰度包改了代码它察觉不到;
 *   APK 大小+mtime 能把这种情况也兜住。指纹取不到(包信息读失败)时
 *   退化为 "unknown",此时 get 恒未命中、put 跳过——宁可每次扫描,
 *   也不用一份来历不明的缓存。
 * - **全查询面统一接入(对应第 2、3 段)**:DexResolver 的全部定位方法
 *   (类名/方法/构造器/MethodData/ClassData)都经本层存取,值统一是
 *   可反射/可经 DexKitBridge.getMethodData/getClassData 按描述符重建的
 *   字符串;重建任一环失败整条作废、回退真实扫描(见 DexResolver)。
 *
 * 存储沿用宿主进程自己的 SharedPreferences 文件 `webox_dex_cache`
 * (与旧版缓存同文件;旧格式条目因指纹门首次比对必然不相等,会被
 * 一次性清掉,无兼容包袱)。键格式 `kind:signature`。
 *
 * 全程 fail-soft:任何异常都吞掉并退化为未命中/不写入,缓存层损坏
 * 最坏结果 = 每次启动全量扫描(即没有缓存时的现状),绝不影响启动。
 */
object DexCache {

    private const val PREFS_NAME = "webox_dex_cache"
    private const val META_FINGERPRINT = "__fp__"
    private const val HOST_PKG = "com.tencent.mm"

    @Volatile
    private var fingerprint: String? = null

    @Volatile
    private var gateChecked = false

    private fun prefs(): SharedPreferences? = runCatching {
        DexResolver.hostApp()?.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
    }.getOrNull()

    /**
     * 宿主指纹(进程内只算一次)。组成见类注释;可读段附在摘要后
     * (形如 `a1b2c3…(8.0.80#3220)`),方便日志里肉眼核对版本。
     * 宿主包信息完全读不到时返回 "unknown"。
     */
    fun hostFingerprint(): String {
        fingerprint?.let { return it }
        val computed = runCatching {
            val app = DexResolver.hostApp() ?: return@runCatching "unknown"
            val pi = app.packageManager?.getPackageInfo(HOST_PKG, 0)
                ?: return@runCatching "unknown"
            val src = pi.applicationInfo?.sourceDir ?: app.applicationInfo?.sourceDir
            val apkFile = src?.let { File(it) }
            val raw = buildString {
                append(pi.versionName ?: "?").append('#').append(pi.versionCode)
                append('#').append(src ?: "?")
                append('#').append(apkFile?.length() ?: -1L)
                append('#').append(apkFile?.lastModified() ?: -1L)
                append('#').append(pi.lastUpdateTime)
            }
            val digest = MessageDigest.getInstance("SHA-1")
                .digest(raw.toByteArray(Charsets.UTF_8))
                .joinToString("") { "%02x".format(it) }
                .take(16)
            "$digest(${pi.versionName ?: "?"}#${pi.versionCode})"
        }.getOrElse { "unknown" }
        fingerprint = computed
        return computed
    }

    /**
     * 指纹门:每次进程首次读写缓存前比对一次。指纹变了就清整表
     * (WeKit DexCacheManager.init 的 clearAllCache 等价物)。
     * 指纹为 "unknown" 时不清空、也不放行——get/put 各自按未命中处理,
     * 避免在包信息读不到的异常环境里反复清表。
     */
    @Synchronized
    private fun ensureGate(sp: SharedPreferences) {
        if (gateChecked) return
        val cur = hostFingerprint()
        if (cur == "unknown") return
        val stored = runCatching { sp.getString(META_FINGERPRINT, null) }.getOrNull()
        if (stored != cur) {
            runCatching { sp.edit().clear().putString(META_FINGERPRINT, cur).apply() }
            Logger.i("DexCache: 宿主指纹变化 [$stored -> $cur],定位缓存全量失效")
        }
        gateChecked = true
    }

    private fun key(kind: String, signature: String) = "$kind:$signature"

    /** 读一条定位缓存;未命中/指纹未知/任何异常都返回 null。 */
    fun get(kind: String, signature: String): String? {
        if (hostFingerprint() == "unknown") return null
        val sp = prefs() ?: return null
        ensureGate(sp)
        val value = runCatching { sp.getString(key(kind, signature), null) }.getOrNull()
        if (value != null) {
            Logger.i("DexCache: 命中 $kind ${signature.take(72)}")
        }
        return value
    }

    /** 写一条定位缓存;失败静默跳过。空值不写(空结果不缓存,与旧版一致)。 */
    fun put(kind: String, signature: String, value: String) {
        if (value.isEmpty()) return
        if (hostFingerprint() == "unknown") return
        val sp = prefs() ?: return
        ensureGate(sp)
        runCatching {
            sp.edit().putString(key(kind, signature), value).apply()
        }
    }
}
