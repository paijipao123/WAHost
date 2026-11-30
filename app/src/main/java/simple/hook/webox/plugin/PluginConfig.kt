package simple.hook.webox.plugin

import org.json.JSONArray
import simple.hook.webox.core.Logger
import java.io.File
import java.util.Properties

/**
 * 插件配置(生态的 PluginConfigMethod 对应实现)。
 *
 * 数据存插件目录下的 config.prop(java.util.Properties 格式),
 * 首次写入时自动创建——与 WeKit JavaEngine 的配置实现同法。
 * StringSet 按既有生态与 WeKit 的约定以 JSON 数组字符串存储。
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

    /**
     * 落盘:成功返回 true;失败(磁盘满/权限/文件被占用)记 error 带堆栈
     * 并返回 false,绝不静默吞——调用方据此决定要不要发变更通知。
     */
    @Synchronized
    private fun save(props: Properties): Boolean {
        return runCatching {
            pluginDir.mkdirs()
            file.outputStream().use { props.store(it, "WeBox plugin config") }
            true
        }.getOrElse {
            Logger.e("配置保存失败 file=${file.path}", it)
            false
        }
    }

    fun getString(key: String, def: String): String = load().getProperty(key) ?: def

    /** 写入并落盘,返回是否真正存下。 */
    fun putString(key: String, value: String): Boolean {
        val p = load(); p.setProperty(key, value); return save(p)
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

    fun putStringSet(key: String, value: Set<String>): Boolean {
        return putString(key, JSONArray(value.toList()).toString())
    }

    // ===== 第十四批:键管理补缺(纯新增) =====

    /** 全部配置键名。 */
    fun keys(): Set<String> = load().stringPropertyNames().toSet()

    /** 删除一个键,返回是否已删除并落盘(原本不存在或落盘失败都返回 false)。 */
    fun remove(key: String): Boolean {
        val p = load()
        if (!p.containsKey(key)) return false
        p.remove(key)
        return save(p)
    }

    /** 清空全部配置,返回是否已落盘。 */
    fun clearAll(): Boolean {
        return save(Properties())
    }

    /** 全部配置的键值快照(字符串口径)。 */
    fun snapshot(): Map<String, String> {
        val p = load()
        val out = LinkedHashMap<String, String>()
        for (k in p.stringPropertyNames()) {
            p.getProperty(k)?.let { out[k] = it }
        }
        return out
    }
}
