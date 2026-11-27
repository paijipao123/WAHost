package simple.hook.wahost.core

import android.app.Activity
import android.app.AlertDialog
import android.graphics.Typeface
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
import simple.hook.wahost.plugin.PluginScanner

/**
 * 微信设置页注入:在新版设置页(MainSettingsUI)标题栏菜单加「WAHost 插件管理」,
 * 打开宿主的插件管理弹窗(与微信同进程,启停立即生效,可直接触发插件 openSettings)。
 *
 * 类名 com.tencent.mm.plugin.setting.ui.setting_new.MainSettingsUI /
 * com.tencent.mm.ui.MMActivity 在 8.0.76 已核实不混淆。
 */
object SettingsInjector {

    private const val MENU_ID = 0x5A5A21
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
            Logger.i("SettingsInjector: 已挂载")
        }.onFailure { Logger.w("SettingsInjector: 挂载失败: $it") }
    }

    /** 插件管理弹窗:列出全部插件,可启停,可打开插件设置,可打开模块设置页。 */
    private fun showPluginManager(activity: Activity) {
        val ctx = activity
        fun dp(v: Int): Int = (v * ctx.resources.displayMetrics.density).toInt()

        val root = LinearLayout(ctx).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(20), dp(12), dp(20), dp(8))
        }
        root.addView(TextView(ctx).apply {
            text = "插件目录:${PluginScanner.ROOT.absolutePath}\n启停立即生效;「设置」调用插件的 openSettings()。"
            textSize = 12f
            setTextColor(0xFF757575.toInt())
            setPadding(0, 0, 0, dp(8))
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
        AlertDialog.Builder(ctx)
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
}
