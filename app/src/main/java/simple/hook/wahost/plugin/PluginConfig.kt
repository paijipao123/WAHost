package simple.hook.wahost.plugin

import org.json.JSONArray
import java.io.File
import java.util.Properties

/**
 * 插件配置(WA 的 PluginConfigMethod 对应实现)。
 *
 * 数据存插件目录下的 config.prop(java.util.Properties 格式),
 * 首次写入时自动创建——与 WeKit JavaEngine 的配置实现同法。
 * StringSet 按 WA/WeKit 的约定以 JSON 数组字符串存储。
 */
class PluginConfig(private val pluginDir: File) {

    private val file: File get() = File(pluginDir, "config.prop")

    @Synchronized
    private fun load(): Properties {
        val props = Properties()
        runCatching {
            if (file.exists()) {
                file.inputStream().use { props.load(it) }
            }
        }
        return props
    }

    @Synchronized
    private fun save(props: Properties) {
        runCatching {
            pluginDir.mkdirs()
            file.outputStream().use { props.store(it, "WAHost plugin config") }
        }
    }

    fun getString(key: String, def: String): String = load().getProperty(key) ?: def

    fun putString(key: String, value: String) {
        val p = load(); p.setProperty(key, value); save(p)
    }

    fun getBoolean(key: String, def: Boolean): Boolean =
        when (load().getProperty(key)) {
            "true" -> true
            "false" -> false
            else -> def
        }

    fun putBoolean(key: String, value: Boolean) = putString(key, value.toString())

    fun getInt(key: String, def: Int): Int =
        load().getProperty(key)?.toIntOrNull() ?: def

    fun putInt(key: String, value: Int) = putString(key, value.toString())

    fun getLong(key: String, def: Long): Long =
        load().getProperty(key)?.toLongOrNull() ?: def

    fun putLong(key: String, value: Long) = putString(key, value.toString())

    fun getFloat(key: String, def: Float): Float =
        load().getProperty(key)?.toFloatOrNull() ?: def

    fun putFloat(key: String, value: Float) = putString(key, value.toString())

    fun getStringSet(key: String, def: Set<String>): Set<String> {
        val raw = load().getProperty(key) ?: return def
        return runCatching {
            val arr = JSONArray(raw)
            val out = LinkedHashSet<String>()
            for (i in 0 until arr.length()) out.add(arr.optString(i))
            out
        }.getOrDefault(def)
    }

    fun putStringSet(key: String, value: Set<String>) {
        putString(key, JSONArray(value.toList()).toString())
    }
}
