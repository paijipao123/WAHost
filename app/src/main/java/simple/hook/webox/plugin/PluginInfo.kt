package simple.hook.webox.plugin

import simple.hook.webox.core.DexResolver
import simple.hook.webox.core.Logger
import java.io.File
import java.util.concurrent.atomic.AtomicBoolean

/**
 * 插件元信息(info.prop 解析)。
 *
 * 格式与既有插件生态一致:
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
    val enabled: Boolean,
    /** 扫描期源码解析结果:插件是否带真正的设置面板(见 PluginScanner.detectSettingsPanel)。 */
    val hasSettingsPanel: Boolean = false,
    /** 扫描期源码解析结果:插件是否声明了整页界面(onCreatePage/buildPage,第九批 H)。 */
    val hasPageMethod: Boolean = false,
    /** 扫描期源码解析结果:插件是否定义了 openSettings 小面板(双模式分流用)。 */
    val hasOpenSettings: Boolean = false
)

object PluginScanner {

    /**
     * 备用插件根目录:sdcard 共享存储。
     * 装了存储重定向/隔离的设备上,微信进程读不到这里(实机已证实扫到 0 个),
     * 故仅作第二扫描目录保留;没隔离的设备上照常可用。
     */
    val ROOT: File = File("/storage/emulated/0/WeBox/plugins")

    private const val PKG_WECHAT = "com.tencent.mm"

    /** 微信私有目录字面路径(模块进程算不出微信 filesDir 时的兜底/展示用)。 */
    private val PRIVATE_ROOT_LITERAL: File =
        File("/data/data/$PKG_WECHAT/files/WeBox/plugins")

    /**
     * 改名前的旧插件目录名(运行时拼装,不写字面量),仅供一次性迁移:
     * 新目录不存在且旧目录存在时,把旧目录整目录拷到新目录,老插件不丢。
     * 拷贝而非移动,旧目录原样保留;每进程只尝试一次。
     */
    private val LEGACY_DIR_NAME: String =
        listOf('W', 'A', 'H', 'o', 's', 't').joinToString("")

    private val migrated = AtomicBoolean(false)

    private fun migrateDir(legacy: File, target: File) {
        runCatching {
            if (legacy.isDirectory && !target.exists()) {
                legacy.copyRecursively(target, overwrite = false)
                Logger.i("PluginScanner: 已将旧插件目录迁移到 ${target.absolutePath}")
            }
        }
    }

    private fun ensureMigrated() {
        if (!migrated.compareAndSet(false, true)) return
        runCatching {
            migrateDir(File("/storage/emulated/0/$LEGACY_DIR_NAME/plugins"), ROOT)
            migrateDir(
                File("/data/data/$PKG_WECHAT/files/$LEGACY_DIR_NAME/plugins"),
                PRIVATE_ROOT_LITERAL
            )
            val app = DexResolver.hostApp()
            if (app != null && app.packageName == PKG_WECHAT) {
                migrateDir(
                    File(app.filesDir, "$LEGACY_DIR_NAME/plugins"),
                    File(app.filesDir, "WeBox/plugins")
                )
            }
        }
    }

    /**
     * 主插件根目录:微信自己的私有目录 files/WeBox/plugins(同既有生态的放法),
     * 在微信进程内用宿主 Application 的 filesDir 拼,不受存储重定向隔离影响。
     * 微信进程内目录不存在时自动创建;模块进程里只能给出字面路径(无权访问,扫描为空)。
     */
    fun privateRoot(): File {
        ensureMigrated()
        val app = DexResolver.hostApp()
        if (app != null && app.packageName == PKG_WECHAT) {
            val dir = File(app.filesDir, "WeBox/plugins")
            runCatching { if (!dir.exists()) dir.mkdirs() }
            return dir
        }
        return PRIVATE_ROOT_LITERAL
    }

    /** 全部扫描目录,按优先级排序:私有目录在前,同名插件以先扫到的为准。 */
    fun roots(): List<File> = listOf(privateRoot(), ROOT).distinctBy { it.absolutePath }

    const val DISABLED_FLAG = "disabled.flag"

    /** 扫描全部根目录并合并:同名插件以私有目录(高优先级)的为准。 */
    fun scan(): List<PluginEntry> {
        val merged = LinkedHashMap<String, PluginEntry>()
        for (root in roots()) {
            val subDirs = runCatching {
                root.listFiles { f -> f.isDirectory }?.size ?: 0
            }.getOrDefault(0)
            runCatching {
                Logger.i(
                    "PluginScanner: 目录 ${root.absolutePath} " +
                        "exists=${root.exists()} 子目录=$subDirs"
                )
            }
            scan(root).forEach { entry -> merged.putIfAbsent(entry.id, entry) }
        }
        return merged.values.sortedBy { it.id }
    }

    fun scan(root: File): List<PluginEntry> {
        val dirs = root.listFiles { f -> f.isDirectory } ?: return emptyList()
        return dirs.sortedBy { it.name }.mapNotNull { dir ->
            val infoFile = File(dir, "info.prop")
            val mainFile = File(dir, "main.java")
            if (!infoFile.exists() || !mainFile.exists()) return@mapNotNull null
            val info = PluginInfo.parseFile(infoFile) ?: return@mapNotNull null
            val mainText = runCatching { mainFile.readText() }.getOrDefault("")
            PluginEntry(
                id = dir.name,
                dir = dir,
                info = info,
                enabled = !File(dir, DISABLED_FLAG).exists(),
                hasSettingsPanel = detectSettingsPanel(mainText),
                hasPageMethod = detectPageMethod(mainText),
                hasOpenSettings = detectOpenSettings(mainText)
            )
        }
    }

    /**
     * 扫描期判定插件有没有整页界面:源码里有 onCreatePage/buildPage 定义即算。
     * 用朴素 contains,不用正则:先前用 Regex("""...\("""") 写过一版,
     * 原始字符串收尾多吞了一个引号,模式变成要求方法名后跟 `("`,
     * 永远匹配不上(hasPage 恒 false,真机与本地复现均实证)。
     */
    private fun detectPageMethod(mainText: String): Boolean =
        mainText.contains("onCreatePage(") || mainText.contains("buildPage(")

    /**
     * 扫描期判定插件有没有设置面板(按他的设计:安装/扫描时解析源码,
     * 不靠运行时试探):定义了 openSettings 且源码里真建了弹窗/面板
     * (Dialog / setContentView / showDialog / PopupWindow)才算有;
     * 只弹一句 toast 的(防撤回那种)不算,管理页不给它设置按钮。
     * 第九批 H 起:声明了整页界面方法(onCreatePage/buildPage)也算
     * 有设置界面——管理页点「设置」优先打开宿主托管的整页界面。
     */
    private fun detectSettingsPanel(mainText: String): Boolean {
        if (detectPageMethod(mainText)) return true
        return detectOpenSettings(mainText)
    }

    /** openSettings 小面板判定:有 openSettings 定义且源码里真搭了 UI。 */
    private fun detectOpenSettings(mainText: String): Boolean {
        if (!Regex("""openSettings\s*\(""").containsMatchIn(mainText)) return false
        return listOf("Dialog", "setContentView", "showDialog", "PopupWindow")
            .any { mainText.contains(it) }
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
