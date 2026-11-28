package simple.hook.wahost.core

import android.app.Activity
import android.app.AlertDialog
import android.content.Intent
import android.graphics.Typeface
import android.net.Uri
import android.provider.OpenableColumns
import android.view.Gravity
import android.view.Menu
import android.view.MenuItem
import android.view.ViewGroup
import android.widget.Button
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.Switch
import android.widget.TextView
import android.widget.Toast
import de.robv.android.xposed.XC_MethodHook
import de.robv.android.xposed.XposedBridge
import de.robv.android.xposed.XposedHelpers
import simple.hook.wahost.plugin.PluginHost
import simple.hook.wahost.plugin.PluginInfo
import simple.hook.wahost.plugin.PluginScanner
import java.io.File
import java.util.UUID
import java.util.zip.ZipInputStream

/**
 * 微信设置页注入:在新版设置页(MainSettingsUI)标题栏菜单加「WAHost 插件管理」,
 * 打开宿主的插件管理弹窗(与微信同进程,启停立即生效,可直接触发插件 openSettings)。
 *
 * 类名 com.tencent.mm.plugin.setting.ui.setting_new.MainSettingsUI /
 * com.tencent.mm.ui.MMActivity 在 8.0.76 已核实不混淆。
 */
object SettingsInjector {

    private const val MENU_ID = 0x5A5A21
    private const val REQUEST_IMPORT_PLUGIN = 0x5A5A22
    private const val TITLE = "WAHost 插件管理"
    private const val CLS_MAIN_SETTINGS_UI =
        "com.tencent.mm.plugin.setting.ui.setting_new.MainSettingsUI"
    private const val CLS_MM_ACTIVITY = "com.tencent.mm.ui.MMActivity"

    private val bound = java.util.concurrent.atomic.AtomicBoolean(false)

    fun hook(classLoader: ClassLoader) {
        if (!bound.compareAndSet(false, true)) return
        runCatching {
            XposedHelpers.findClass(CLS_MAIN_SETTINGS_UI, classLoader)
            val clsMMActivity = XposedHelpers.findClass(CLS_MM_ACTIVITY, classLoader)

            XposedBridge.hookAllMethods(clsMMActivity, "onCreateOptionsMenu", object : XC_MethodHook() {
                override fun afterHookedMethod(param: MethodHookParam) {
                    try {
                        val activity = param.thisObject
                        if (activity.javaClass.name != CLS_MAIN_SETTINGS_UI) return
                        val menu = param.args[0] as? Menu ?: return
                        if (menu.findItem(MENU_ID) == null) {
                            menu.add(0, MENU_ID, 0, TITLE)
                        }
                    } catch (_: Throwable) {}
                }
            })

            XposedBridge.hookAllMethods(clsMMActivity, "onOptionsItemSelected", object : XC_MethodHook() {
                override fun beforeHookedMethod(param: MethodHookParam) {
                    try {
                        val activity = param.thisObject as? Activity ?: return
                        if (activity.javaClass.name != CLS_MAIN_SETTINGS_UI) return
                        val item = param.args[0] as? MenuItem ?: return
                        if (item.itemId == MENU_ID) {
                            showPluginManager(activity)
                            param.result = true
                        }
                    } catch (_: Throwable) {}
                }
            })

            // 「导入插件」的文件选择器结果:挂在 Activity 基类上,只认自己的 requestCode + 设置页
            val clsActivity = XposedHelpers.findClass("android.app.Activity", classLoader)
            XposedBridge.hookAllMethods(clsActivity, "onActivityResult", object : XC_MethodHook() {
                override fun beforeHookedMethod(param: MethodHookParam) {
                    try {
                        val activity = param.thisObject as? Activity ?: return
                        if (activity.javaClass.name != CLS_MAIN_SETTINGS_UI) return
                        if ((param.args.getOrNull(0) as? Int) != REQUEST_IMPORT_PLUGIN) return
                        if ((param.args.getOrNull(1) as? Int) != Activity.RESULT_OK) return
                        val uri = (param.args.getOrNull(2) as? Intent)?.data ?: return
                        handleImportResult(activity, uri)
                    } catch (_: Throwable) {}
                }
            })
            Logger.i("SettingsInjector: 已挂载")
        }.onFailure { Logger.w("SettingsInjector: 挂载失败: $it") }
    }

    /** 插件管理弹窗:列出全部插件,可启停,可打开插件设置,可导入插件,可打开模块设置页。 */
    private fun showPluginManager(activity: Activity) {
        val ctx = activity
        fun dp(v: Int): Int = (v * ctx.resources.displayMetrics.density).toInt()
        var dialog: AlertDialog? = null

        val root = LinearLayout(ctx).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(20), dp(12), dp(20), dp(8))
        }
        root.addView(TextView(ctx).apply {
            text = "插件目录(优先):${PluginScanner.privateRoot().absolutePath}\n插件目录(备用):${PluginScanner.ROOT.absolutePath}\n启停立即生效;「设置」调用插件的 openSettings()。"
            textSize = 12f
            setTextColor(0xFF757575.toInt())
            setPadding(0, 0, 0, dp(8))
        })
        root.addView(Button(ctx).apply {
            text = "导入插件(zip)"
            setOnClickListener {
                dialog?.dismiss()
                runCatching {
                    val intent = Intent(Intent.ACTION_OPEN_DOCUMENT).apply {
                        addCategory(Intent.CATEGORY_OPENABLE)
                        type = "application/zip"
                        putExtra(
                            Intent.EXTRA_MIME_TYPES,
                            arrayOf("application/zip", "application/x-zip-compressed")
                        )
                    }
                    ctx.startActivityForResult(intent, REQUEST_IMPORT_PLUGIN)
                }.onFailure {
                    Toast.makeText(ctx, "拉不起文件选择器:$it", Toast.LENGTH_SHORT).show()
                }
            }
        })

        val entries = PluginScanner.scan()
        if (entries.isEmpty()) {
            root.addView(TextView(ctx).apply {
                text = "还没有插件。把插件文件夹(内含 info.prop + main.java)放进上面的目录,重启微信即可。\n仓库附带了一个防撤回示例插件。"
                textSize = 14f
            })
        }
        entries.forEach { entry ->
            val row = LinearLayout(ctx).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                setPadding(0, dp(8), 0, dp(8))
            }
            val col = LinearLayout(ctx).apply { orientation = LinearLayout.VERTICAL }
            col.addView(TextView(ctx).apply {
                text = entry.info.name
                textSize = 15f
                typeface = Typeface.DEFAULT_BOLD
                setTextColor(0xFF1F1F1F.toInt())
            })
            col.addView(TextView(ctx).apply {
                val parts = listOfNotNull(
                    entry.id,
                    entry.info.version?.let { "v$it" },
                    entry.info.author?.let { "@$it" },
                    if (PluginHost.isLoaded(entry.id)) "已加载" else null
                )
                text = parts.joinToString(" · ")
                textSize = 12f
                setTextColor(0xFF9E9E9E.toInt())
            })
            row.addView(col, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))

            val settingsBtn = Button(ctx).apply {
                text = "设置"
                setOnClickListener {
                    if (!PluginHost.openSettings(entry.id)) {
                        Toast.makeText(ctx, "插件未加载或未定义 openSettings()", Toast.LENGTH_SHORT).show()
                    }
                }
            }
            row.addView(settingsBtn)

            val sw = Switch(ctx).apply {
                isChecked = entry.enabled
                setOnCheckedChangeListener { _, checked ->
                    PluginHost.setEnabled(entry.id, checked)
                }
            }
            row.addView(sw)
            root.addView(row)
        }

        val scroll = ScrollView(ctx).apply { addView(root) }
        dialog = AlertDialog.Builder(ctx)
            .setTitle("WAHost 插件管理")
            .setView(scroll)
            .setPositiveButton("打开模块设置页") { _, _ ->
                runCatching {
                    val intent = android.content.Intent()
                    intent.setClassName(Prefs.MODULE_PKG, "simple.hook.wahost.ui.MainActivity")
                    intent.addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK)
                    ctx.startActivity(intent)
                }
            }
            .setNegativeButton("关闭", null)
            .show()
    }

    // ---- 导入插件(zip → 微信私有插件目录) ----

    private fun handleImportResult(activity: Activity, uri: Uri) {
        Thread {
            val result = runCatching { importPluginZip(activity, uri) }
            activity.runOnUiThread {
                result.onSuccess { folder ->
                    // 立即加载(总开关关着或已加载时 reloadPlugin 内部会自行处理)
                    runCatching {
                        val entry = PluginScanner.scan().firstOrNull { it.id == folder }
                        if (entry != null && entry.enabled) PluginHost.reloadPlugin(folder)
                    }
                    Toast.makeText(activity, "已导入插件:$folder", Toast.LENGTH_SHORT).show()
                }.onFailure {
                    Logger.e("SettingsInjector: 导入插件失败", it)
                    Toast.makeText(
                        activity, "导入失败:${it.message ?: it}", Toast.LENGTH_LONG
                    ).show()
                }
                // 刷新管理页(重新扫描后的列表)
                showPluginManager(activity)
            }
        }.start()
    }

    /**
     * 把用户选的 zip 解压成一个插件装进私有插件目录,返回插件文件夹名(= 插件 ID)。
     * 兼容两种结构:① zip 内含一层插件文件夹(AntiRecall/info.prop + main.java);
     * ② zip 根目录直接是 info.prop + main.java —— 自动包一层,文件夹名优先取
     * info.prop 的 name(清洗后不可用则退回 zip 文件名去后缀)。
     * 目标文件夹已存在时先删旧再装(覆盖更新)。防 zip slip:条目不得逃出解压区。
     */
    private fun importPluginZip(activity: Activity, uri: Uri): String {
        val zipName = queryDisplayName(activity, uri) ?: "plugin.zip"
        val root = PluginScanner.privateRoot()
        // 临时目录建在插件根的父目录(files/WAHost)下。旧实现在这里真机偶发
        // "建不了临时目录":父链 mkdirs 的结果被 runCatching 吞掉没校验,
        // 且目录名只有毫秒级唯一性 —— mkdirs() 对"已存在"也返回 false,
        // 并发导入/残留目录同名即误报失败,还不带任何路径信息无从排查。
        // 现在:父链逐级确保存在并校验结果;名字带 UUID 防撞;重试 3 次;
        // 仍失败则把尝试的完整路径与父目录状态写进日志和异常(Toast 会显示)。
        if (!root.exists() && !root.mkdirs() && !root.exists()) {
            throw IllegalStateException("建不了插件目录:${root.absolutePath}")
        }
        val stagingParent = root.parentFile
            ?: throw IllegalStateException("插件目录没有父目录:${root.absolutePath}")
        if (!stagingParent.exists()) stagingParent.mkdirs()
        var stagingDir: File? = null
        var lastAttempt = ""
        for (attempt in 1..3) {
            val candidate = File(
                stagingParent,
                ".import_${System.currentTimeMillis()}_${UUID.randomUUID()}"
            )
            if (candidate.mkdirs() || candidate.isDirectory) {
                stagingDir = candidate
                break
            }
            lastAttempt = "${candidate.absolutePath}" +
                "(父目录 exists=${stagingParent.exists()}, canWrite=${stagingParent.canWrite()})"
            Logger.e("SettingsInjector: 建导入临时目录失败(第 $attempt 次): $lastAttempt")
        }
        val staging = stagingDir
            ?: throw IllegalStateException("建不了临时目录,最后一次尝试: $lastAttempt")
        try {
            val input = activity.contentResolver.openInputStream(uri)
                ?: throw IllegalStateException("打不开所选文件")
            input.use { ins ->
                ZipInputStream(ins).use { zis ->
                    var entry = zis.nextEntry
                    while (entry != null) {
                        val dest = File(staging, entry.name)
                        val destPath = dest.canonicalPath
                        val stagingPath = staging.canonicalPath
                        if (destPath != stagingPath &&
                            !destPath.startsWith(stagingPath + File.separator)
                        ) {
                            throw IllegalStateException("zip 含非法路径:${entry.name}")
                        }
                        if (entry.isDirectory) {
                            dest.mkdirs()
                        } else {
                            dest.parentFile?.mkdirs()
                            dest.outputStream().use { out -> zis.copyTo(out) }
                        }
                        zis.closeEntry()
                        entry = zis.nextEntry
                    }
                }
            }

            val pluginRoot: File
            val folderName: String
            if (File(staging, "info.prop").exists() && File(staging, "main.java").exists()) {
                pluginRoot = staging
                val infoName = PluginInfo.parseFile(File(staging, "info.prop"))?.name
                folderName = sanitizeFolderName(infoName)
                    ?: sanitizeFolderName(zipName.removeSuffix(".zip"))
                    ?: "ImportedPlugin"
            } else {
                val sub = staging.listFiles { f -> f.isDirectory }
                    ?.firstOrNull { d ->
                        File(d, "info.prop").exists() && File(d, "main.java").exists()
                    }
                    ?: throw IllegalStateException("zip 里没找到插件(需要 info.prop + main.java)")
                pluginRoot = sub
                folderName = sanitizeFolderName(sub.name) ?: "ImportedPlugin"
            }

            val target = File(root, folderName)
            if (target.exists()) target.deleteRecursively()
            if (pluginRoot == staging) {
                // 插件文件就在解压区根下:逐个搬进目标文件夹
                target.mkdirs()
                staging.listFiles()?.forEach { child ->
                    moveInto(child, File(target, child.name))
                }
            } else if (!pluginRoot.renameTo(target)) {
                pluginRoot.copyRecursively(target, overwrite = true)
                pluginRoot.deleteRecursively()
            }
            Logger.i("SettingsInjector: 插件已导入 $folderName -> ${target.absolutePath}")
            return folderName
        } finally {
            runCatching { staging.deleteRecursively() }
        }
    }

    /** 同盘优先 renameTo,失败退回拷贝+删除。 */
    private fun moveInto(src: File, dest: File) {
        if (!src.renameTo(dest)) {
            src.copyRecursively(dest, overwrite = true)
            src.deleteRecursively()
        }
    }

    /** 文件夹名只留字母数字与 ._-;清洗后不含字母数字视为不可用,返回 null。 */
    private fun sanitizeFolderName(raw: String?): String? {
        if (raw.isNullOrBlank()) return null
        val cleaned = raw.trim()
            .replace(Regex("[^A-Za-z0-9._-]"), "_")
            .trim('.', '_')
        return cleaned.takeIf { it.any { c -> c.isLetterOrDigit() } }
    }

    private fun queryDisplayName(activity: Activity, uri: Uri): String? = runCatching {
        activity.contentResolver.query(
            uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null
        )?.use { c -> if (c.moveToFirst()) c.getString(0) else null }
    }.getOrNull()
}
