package simple.hook.wahost.ui

import android.app.Activity
import android.graphics.Typeface
import android.os.Bundle
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.Switch
import android.widget.TextView
import androidx.appcompat.app.AppCompatActivity
import simple.hook.wahost.core.Prefs
import simple.hook.wahost.plugin.PluginScanner

/**
 * 模块设置页(模块进程)。
 *
 * 纯插件宿主没有功能开关,这里只有:
 * - 插件系统总开关;
 * - 插件列表与启停(写 disabled.flag;微信进程下次加载/在微信内管理页操作时立即生效);
 * - 插件目录说明。
 */
class MainActivity : AppCompatActivity() {

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        Prefs.appContext = applicationContext
        Prefs.reload()
        requestStoragePermission()
        setContentView(buildContent())
    }

    override fun onResume() {
        super.onResume()
        // 从微信内管理页改过启停后,回到本页刷新
        setContentView(buildContent())
    }

    private fun buildContent(): ScrollView {
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(20), dp(16), dp(20), dp(24))
        }

        root.addView(TextView(this).apply {
            text = "WAHost"
            textSize = 24f
            typeface = Typeface.DEFAULT_BOLD
            setTextColor(0xFF1F1F1F.toInt())
        })
        root.addView(TextView(this).apply {
            text = "纯插件宿主:本体零功能,功能全靠插件(WA 格式 BeanShell 插件)。"
            textSize = 13f
            setTextColor(0xFF757575.toInt())
            setPadding(0, dp(4), 0, dp(16))
        })

        // 总开关
        root.addView(switchRow(
            title = "插件系统",
            desc = "关闭后微信启动时不加载任何插件",
            checked = Prefs.getBoolean(Prefs.KEY_PLUGINS, true),
            onChange = { Prefs.setBoolean(Prefs.KEY_PLUGINS, it) }
        ))
        root.addView(divider())

        root.addView(switchRow(
            title = "WA 方言兼容",
            desc = "加载插件时自动转换 WA 魔改 BeanShell 的 lambda 与 \${} 插值,转换失败自动回退原始源码",
            checked = Prefs.getBoolean(Prefs.KEY_DIALECT_PREPROCESS, true),
            onChange = { Prefs.setBoolean(Prefs.KEY_DIALECT_PREPROCESS, it) }
        ))
        root.addView(divider())

        root.addView(TextView(this).apply {
            text = "插件目录(优先,微信私有目录)\n${PluginScanner.privateRoot().absolutePath}\n插件目录(备用)\n${PluginScanner.ROOT.absolutePath}\n每个插件一个文件夹,内含 info.prop + main.java;同名插件以私有目录为准。私有目录需用 root 文件管理器把插件放进去。本页启停在微信下次启动时生效;微信内「设置 → WAHost 插件管理」里启停立即生效。"
            textSize = 12f
            setTextColor(0xFF757575.toInt())
            setPadding(0, dp(8), 0, dp(12))
        })

        val entries = PluginScanner.scan()
        if (entries.isEmpty()) {
            root.addView(TextView(this).apply {
                text = "还没有插件。仓库附带了一个防撤回示例插件(plugins/AntiRecall),把它整个文件夹拷进上面的目录即可。"
                textSize = 14f
            })
        }
        entries.forEach { entry ->
            root.addView(switchRow(
                title = entry.info.name,
                desc = listOfNotNull(
                    entry.id,
                    entry.info.version?.let { "v$it" },
                    entry.info.author?.let { "@$it" },
                    entry.info.updateTime?.let { "更新 $it" }
                ).joinToString(" · "),
                checked = entry.enabled,
                onChange = { PluginScanner.setEnabled(entry.dir, it) }
            ))
            root.addView(divider())
        }

        return ScrollView(this).apply {
            addView(root, ViewGroup.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
        }
    }

    private fun switchRow(
        title: String,
        desc: String,
        checked: Boolean,
        onChange: (Boolean) -> Unit
    ): LinearLayout {
        val row = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(0, dp(10), 0, dp(10))
        }
        val col = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        col.addView(TextView(this).apply {
            text = title
            textSize = 15f
            setTextColor(0xFF1F1F1F.toInt())
        })
        col.addView(TextView(this).apply {
            text = desc
            textSize = 12f
            setTextColor(0xFF9E9E9E.toInt())
            setPadding(0, dp(2), 0, 0)
        })
        row.addView(col, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        row.addView(Switch(this).apply {
            isChecked = checked
            setOnCheckedChangeListener { _, v -> onChange(v) }
        })
        return row
    }

    private fun divider(): View = View(this).apply {
        setBackgroundColor(0xFFE0E0E0.toInt())
        layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(1))
    }

    private fun dp(v: Int): Int = (v * resources.displayMetrics.density).toInt()

    // ---- 存储权限(插件目录在 sdcard) ----

    private fun requestStoragePermission() {
        try {
            if (android.os.Build.VERSION.SDK_INT >= 30) {
                if (!android.os.Environment.isExternalStorageManager()) {
                    val intent = android.content.Intent(
                        android.provider.Settings.ACTION_MANAGE_APP_ALL_FILES_ACCESS_PERMISSION,
                        android.net.Uri.parse("package:$packageName")
                    )
                    try {
                        startActivity(intent)
                    } catch (_: Throwable) {
                        startActivity(android.content.Intent(
                            android.provider.Settings.ACTION_MANAGE_ALL_FILES_ACCESS_PERMISSION))
                    }
                }
            } else if (android.os.Build.VERSION.SDK_INT >= 23) {
                requestPermissions(
                    arrayOf(
                        android.Manifest.permission.READ_EXTERNAL_STORAGE,
                        android.Manifest.permission.WRITE_EXTERNAL_STORAGE
                    ), 100
                )
            }
        } catch (_: Throwable) {}
    }
}
