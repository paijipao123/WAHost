package simple.hook.wahost.core

import android.content.Context
import de.robv.android.xposed.XSharedPreferences

/**
 * 模块配置(开关/模板等)。
 *
 * - 模块进程(设置页):通过 [appContext] 使用标准 SharedPreferences 读写;
 * - 微信进程(hook):通过 LSPosed 的 XSharedPreferences 只读同一文件。
 *
 * 文件名 wahost_prefs,包名 simple.hook.wahost。
 * 插件自己的配置不走这里,走各插件目录下的 config.prop(见 plugin/PluginConfig)。
 */
object Prefs {

    const val FILE_NAME = "wahost_prefs"
    const val MODULE_PKG = "simple.hook.wahost"

    // ---- 宿主开关 key ----
    // 纯插件宿主:本体没有面向用户的功能开关,这里只有插件系统总开关。
    const val KEY_PLUGINS = "feat_plugins"                       // 插件系统总开关(默认开)
    const val KEY_DIALECT_PREPROCESS = "feat_dialect_preprocess" // WA 方言源码预处理(默认开)

    @Volatile
    var appContext: Context? = null

    private val cache = HashMap<String, Any?>()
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
