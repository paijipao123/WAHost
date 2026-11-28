package simple.hook.wahost.ui

import android.content.res.ColorStateList
import android.content.res.Configuration
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.os.Bundle
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import androidx.appcompat.app.AppCompatActivity
import androidx.appcompat.widget.SwitchCompat
import simple.hook.wahost.core.Prefs
import simple.hook.wahost.plugin.PluginEntry
import simple.hook.wahost.plugin.PluginScanner

/**
 * 模块设置页(模块进程)。
 *
 * 本页没有桌面入口(清单里不带 LAUNCHER intent-filter),只能从微信内
 * 「设置 → WAHost 插件管理 → 打开模块设置页」以显式组件名拉起。
 *
 * 纯插件宿主没有功能开关,这里只有:
 * - 插件系统总开关;
 * - 插件列表与启停(写 disabled.flag;微信进程下次加载/在微信内管理页操作时立即生效);
 * - 插件目录说明。
 *
 * 界面纯代码构建,视觉对标微信 8.0 设置页:浅灰底 + 分组圆角卡片,
 * 颜色集中在 [Palette] 里按系统夜间模式取日间/夜间两套,不写死单色。
 */
class MainActivity : AppCompatActivity() {

    /** 调色板:构造时按当前 uiMode 定格一套;buildContent 每次重建都会刷新。 */
    private inner class Palette {
        val night: Boolean =
            (resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK) ==
                Configuration.UI_MODE_NIGHT_YES
        val bg: Int = if (night) 0xFF181818.toInt() else 0xFFEDEDED.toInt()
        val card: Int = if (night) 0xFF2C2C2C.toInt() else 0xFFFFFFFF.toInt()
        val textPrimary: Int = if (night) 0xFFECECEC.toInt() else 0xFF191919.toInt()
        val textSecondary: Int = if (night) 0xFF9A9A9A.toInt() else 0xFF888888.toInt()
        val divider: Int = if (night) 0xFF3A3A3A.toInt() else 0xFFE6E6E6.toInt()
        val switchThumbOff: Int = if (night) 0xFF8E8E8E.toInt() else 0xFFF2F2F2.toInt()
        val switchTrackOff: Int = if (night) 0xFF4A4A4A.toInt() else 0xFFD9D9D9.toInt()
    }

    private lateinit var pal: Palette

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
        pal = Palette()
        val entries = PluginScanner.scan()

        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(pal.bg)
            setPadding(dp(12), dp(12), dp(12), dp(12))
        }

        // ---- 头部卡片:模块名 + 版本 + 已启用插件数 + 简介 ----
        val header = card()
        header.setPadding(dp(16), dp(16), dp(16), dp(16))
        header.addView(TextView(this).apply {
            text = "WAHost"
            textSize = 22f
            typeface = Typeface.DEFAULT_BOLD
            setTextColor(pal.textPrimary)
        })
        header.addView(TextView(this).apply {
            val enabledCount = entries.count { it.enabled }
            text = "v${appVersionName()} · 已启用 $enabledCount/${entries.size} 个插件"
            textSize = 13f
            setTextColor(GREEN)
            setPadding(0, dp(4), 0, 0)
        })
        header.addView(TextView(this).apply {
            text = "纯插件宿主:本体零功能,功能全靠插件(WA 格式 BeanShell 插件)。"
            textSize = 13f
            setTextColor(pal.textSecondary)
            setPadding(0, dp(6), 0, 0)
        })
        root.addView(header)

        // ---- 设置卡片:总开关 + 方言兼容 ----
        val settings = card()
        settings.addView(switchRow(
            title = "插件系统",
            desc = "关闭后微信启动时不加载任何插件",
            checked = Prefs.getBoolean(Prefs.KEY_PLUGINS, true),
            onChange = { Prefs.setBoolean(Prefs.KEY_PLUGINS, it) }
        ))
        settings.addView(rowDivider(insetDp = 0))
        settings.addView(switchRow(
            title = "WA 方言兼容",
            desc = "加载插件时自动转换 WA 魔改 BeanShell 的 lambda 与 \${} 插值,转换失败自动回退原始源码",
            checked = Prefs.getBoolean(Prefs.KEY_DIALECT_PREPROCESS, true),
            onChange = { Prefs.setBoolean(Prefs.KEY_DIALECT_PREPROCESS, it) }
        ))
        root.addView(settings)

        // ---- 目录说明卡片 ----
        val dirCard = card()
        dirCard.setPadding(dp(16), dp(14), dp(16), dp(14))
        dirCard.addView(TextView(this).apply {
            text = "插件目录(优先,微信私有目录)\n${PluginScanner.privateRoot().absolutePath}\n插件目录(备用)\n${PluginScanner.ROOT.absolutePath}\n每个插件一个文件夹,内含 info.prop + main.java;同名插件以私有目录为准。私有目录需用 root 文件管理器把插件放进去。本页启停在微信下次启动时生效;微信内「设置 → WAHost 插件管理」里启停立即生效。"
            textSize = 12f
            setTextColor(pal.textSecondary)
            setLineSpacing(0f, 1.3f)
        })
        root.addView(dirCard)

        // ---- 插件卡片:插件行(头像 + 名称 + 状态小字 + 开关)或空状态 ----
        val pluginsCard = card()
        if (entries.isEmpty()) {
            pluginsCard.addView(TextView(this).apply {
                text = "还没有插件。仓库附带了一个防撤回示例插件(plugins/AntiRecall),把它整个文件夹拷进上面的目录即可。"
                textSize = 14f
                setTextColor(pal.textSecondary)
                gravity = Gravity.CENTER
                setPadding(0, dp(16), 0, dp(16))
            })
        }
        entries.forEachIndexed { index, entry ->
            if (index > 0) pluginsCard.addView(rowDivider(insetDp = AVATAR_INSET_DP))
            pluginsCard.addView(pluginRow(entry))
        }
        root.addView(pluginsCard)

        return ScrollView(this).apply {
            setBackgroundColor(pal.bg)
            addView(root, ViewGroup.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
        }
    }

    /** 分组圆角卡片容器:左右贴根布局边距(根 padding 12dp),卡间以 bottomMargin 分隔。 */
    private fun card(): LinearLayout = LinearLayout(this).apply {
        orientation = LinearLayout.VERTICAL
        background = GradientDrawable().apply {
            shape = GradientDrawable.RECTANGLE
            cornerRadius = dp(CARD_RADIUS_DP).toFloat()
            setColor(pal.card)
        }
        setPadding(dp(16), dp(4), dp(16), dp(4))
        layoutParams = LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
        ).apply { bottomMargin = dp(12) }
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
            setPadding(0, dp(14), 0, dp(14))
            applyRowRipple()
        }
        val col = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        col.addView(TextView(this).apply {
            text = title
            textSize = 16f
            setTextColor(pal.textPrimary)
        })
        col.addView(TextView(this).apply {
            text = desc
            textSize = 13f
            setTextColor(pal.textSecondary)
            setPadding(0, dp(3), 0, 0)
        })
        row.addView(col, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        row.addView(SwitchCompat(this).apply {
            isChecked = checked
            styleSwitch(this)
            setOnCheckedChangeListener { _, v -> onChange(v) }
        })
        return row
    }

    private fun pluginRow(entry: PluginEntry): LinearLayout {
        val row = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(0, dp(12), 0, dp(12))
            applyRowRipple()
        }
        row.addView(avatarView(entry.info.name))
        val col = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        col.addView(TextView(this).apply {
            text = entry.info.name
            textSize = 16f
            setTextColor(pal.textPrimary)
        })
        col.addView(TextView(this).apply {
            text = listOfNotNull(
                entry.id,
                entry.info.version?.let { "v$it" },
                entry.info.author?.let { "@$it" },
                entry.info.updateTime?.let { "更新 $it" }
            ).joinToString(" · ")
            textSize = 13f
            setTextColor(pal.textSecondary)
            setPadding(0, dp(3), 0, 0)
        })
        row.addView(col, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        row.addView(SwitchCompat(this).apply {
            isChecked = entry.enabled
            styleSwitch(this)
            setOnCheckedChangeListener { _, v -> PluginScanner.setEnabled(entry.dir, v) }
        })
        return row
    }

    /** 圆角方形首字母头像块(微信头像同款形态):底色按插件名散列,只在克制的深色调里选,同名同色。与微信内管理弹窗同款。 */
    private fun avatarView(name: String): TextView {
        val initial = name.trim().firstOrNull()?.toString() ?: "?"
        val color = AVATAR_COLORS[(name.hashCode() and Int.MAX_VALUE) % AVATAR_COLORS.size]
        return TextView(this).apply {
            text = initial
            textSize = 15f
            typeface = Typeface.DEFAULT_BOLD
            setTextColor(Color.WHITE)
            gravity = Gravity.CENTER
            background = GradientDrawable().apply {
                shape = GradientDrawable.RECTANGLE
                cornerRadius = dp(6).toFloat()
                setColor(color)
            }
            layoutParams = LinearLayout.LayoutParams(dp(40), dp(40)).apply {
                marginEnd = dp(12)
            }
        }
    }

    /** 微信绿开关配色:开 = 绿钮 + 半透明绿轨,关 = 灰钮 + 灰轨(随夜间模式)。 */
    private fun styleSwitch(sw: SwitchCompat) {
        val states = arrayOf(intArrayOf(android.R.attr.state_checked), intArrayOf())
        sw.thumbTintList = ColorStateList(states, intArrayOf(GREEN, pal.switchThumbOff))
        sw.trackTintList = ColorStateList(states, intArrayOf(GREEN_TRACK, pal.switchTrackOff))
    }

    /** 行点击反馈:用当前主题的 selectableItemBackground(水波纹),未按压时透明不遮卡片圆角。 */
    private fun View.applyRowRipple() {
        val tv = TypedValue()
        if (theme.resolveAttribute(android.R.attr.selectableItemBackground, tv, true)) {
            setBackgroundResource(tv.resourceId)
        }
    }

    /** 卡内分割线:1px 细线,左缩进与文字起点对齐。 */
    private fun rowDivider(insetDp: Int): View = View(this).apply {
        setBackgroundColor(pal.divider)
        layoutParams = LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, 1
        ).apply { marginStart = dp(insetDp) }
    }

    private fun appVersionName(): String = runCatching {
        @Suppress("DEPRECATION")
        packageManager.getPackageInfo(packageName, 0).versionName ?: ""
    }.getOrDefault("")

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

    private companion object {
        /** 微信绿 */
        val GREEN: Int = 0xFF07C160.toInt()
        val GREEN_TRACK: Int = 0x8007C160.toInt()
        const val CARD_RADIUS_DP = 12
        /** 插件行分割线左缩进:头像 40 + 间距 12,与名称文字起点对齐 */
        const val AVATAR_INSET_DP = 52
        // 头像底色:只在 3 个低饱和深色调里按名散列选,与微信内管理弹窗同色板
        val AVATAR_COLORS = intArrayOf(
            0xFF3E7C59.toInt(), 0xFF3F5C82.toInt(), 0xFF6B6B6B.toInt()
        )
    }
}
