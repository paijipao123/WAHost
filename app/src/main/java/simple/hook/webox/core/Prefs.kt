package simple.hook.webox.core

import android.content.Context
import de.robv.android.xposed.XSharedPreferences

/**
 * 模块配置(开关/模板等)。
 *
 * - 模块进程(设置页):通过 [appContext] 使用标准 SharedPreferences 读写;
 * - 微信进程(hook):通过 LSPosed 的 XSharedPreferences 只读同一文件。
 *
 * 文件名 webox_prefs,包名 simple.hook.webox。
 * 插件自己的配置不走这里,走各插件目录下的 config.prop(见 plugin/PluginConfig)。
 */
object Prefs {

    const val FILE_NAME = "webox_prefs"
    const val MODULE_PKG = "simple.hook.webox"

    // ---- 宿主开关 key ----
    // 纯插件宿主:本体没有面向用户的功能开关,这里只有插件系统总开关。
    const val KEY_PLUGINS = "feat_plugins"                       // 插件系统总开关(默认开)
    const val KEY_DIALECT_PREPROCESS = "feat_dialect_preprocess" // 脚本方言源码预处理(默认开)

    @Volatile
    var appContext: Context? = null

    // 第十五批:普通 HashMap 在模块进程写/微信进程读的并发访问下有
    // 结构损坏风险,换 ConcurrentHashMap(公开方法签名/语义不变)。
    private val cache = java.util.concurrent.ConcurrentHashMap<String, Any?>()
    @Volatile private var loaded = false

    @Synchronized
    fun reload() {
        val tmp = HashMap<String, Any?>()
        // 1. 模块进程:标准 SharedPreferences
        val ctx = appContext
        if (ctx != null) {
            runCatching {
                val sp = ctx.getSharedPreferences(FILE_NAME, Context.MODE_PRIVATE)
                for ((k, v) in sp.all) tmp[k] = v
            }
        }
        // 2. 微信进程:XSharedPreferences
        if (tmp.isEmpty()) {
            runCatching {
                val xp = XSharedPreferences(MODULE_PKG, FILE_NAME)
                xp.makeWorldReadable()
                xp.reload()
                for ((k, v) in xp.all) tmp[k] = v
            }
        }
        if (tmp.isNotEmpty() || !loaded) {
            cache.clear()
            cache.putAll(tmp)
            loaded = true
        }
    }

    private fun ensure() {
        if (!loaded) reload()
    }

    fun getBoolean(key: String, def: Boolean): Boolean {
        ensure()
        return (cache[key] as? Boolean) ?: def
    }

    fun getString(key: String, def: String): String {
        ensure()
        return (cache[key] as? String) ?: def
    }

    /** 仅模块进程可写(设置页)。 */
    fun setBoolean(key: String, value: Boolean) {
        val ctx = appContext ?: return
        runCatching {
            ctx.getSharedPreferences(FILE_NAME, Context.MODE_PRIVATE)
                .edit().putBoolean(key, value).apply()
            cache[key] = value
        }
    }

    /** 仅模块进程可写(设置页)。 */
    fun setString(key: String, value: String) {
        val ctx = appContext ?: return
        runCatching {
            ctx.getSharedPreferences(FILE_NAME, Context.MODE_PRIVATE)
                .edit().putString(key, value).apply()
            cache[key] = value
        }
    }
}
