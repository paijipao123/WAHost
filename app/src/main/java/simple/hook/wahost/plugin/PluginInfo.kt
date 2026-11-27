package simple.hook.wahost.plugin

import java.io.File

/**
 * 插件元信息(info.prop 解析)。
 *
 * 格式与 WA 一致(见 WA runtime 文档):
 *   name = 插件名称
 *   author = 作者
 *   version = 1.0.0
 *   updateTime = 20260920   (YYYYMMDD)
 */
data class PluginInfo(
    val name: String,
    val author: String? = null,
    val version: String? = null,
    val updateTime: String? = null
) {
    companion object {
        fun parse(content: String): PluginInfo {
            val props = HashMap<String, String>()
            for (line in content.lines()) {
                val trimmed = line.trim()
                if (trimmed.isEmpty() || trimmed.startsWith("#")) continue
                val eq = trimmed.indexOf('=')
                if (eq > 0) {
                    props[trimmed.substring(0, eq).trim()] = trimmed.substring(eq + 1).trim()
                }
            }
            return PluginInfo(
                name = props["name"] ?: "unnamed",
                author = props["author"],
                version = props["version"],
                updateTime = props["updateTime"]
            )
        }

        fun parseFile(file: File): PluginInfo? = runCatching {
            parse(file.readText())
        }.getOrNull()
    }
}

/** 插件目录扫描结果(模块进程与微信进程共用同一份扫描逻辑)。 */
data class PluginEntry(
    /** 目录名,即插件唯一 ID */
    val id: String,
    val dir: File,
    val info: PluginInfo,
    val enabled: Boolean
)

object PluginScanner {

    /** 插件根目录:sdcard,模块进程与微信进程都能访问。 */
    val ROOT: File = File("/storage/emulated/0/WAHost/plugins")

    const val DISABLED_FLAG = "disabled.flag"

    fun scan(root: File = ROOT): List<PluginEntry> {
        val dirs = root.listFiles { f -> f.isDirectory } ?: return emptyList()
        return dirs.sortedBy { it.name }.mapNotNull { dir ->
            val infoFile = File(dir, "info.prop")
            val mainFile = File(dir, "main.java")
            if (!infoFile.exists() || !mainFile.exists()) return@mapNotNull null
            val info = PluginInfo.parseFile(infoFile) ?: return@mapNotNull null
            PluginEntry(
                id = dir.name,
                dir = dir,
                info = info,
                enabled = !File(dir, DISABLED_FLAG).exists()
            )
        }
    }

    /** 启停:以 disabled.flag 文件存在与否为准(同 WeKit JavaScriptingHook 的做法)。 */
    fun setEnabled(dir: File, enabled: Boolean): Boolean = runCatching {
        val flag = File(dir, DISABLED_FLAG)
        if (enabled) {
            if (flag.exists()) flag.delete()
        } else {
            if (!flag.exists()) flag.writeText("")
        }
        true
    }.getOrDefault(false)
}
