package simple.hook.webox.core

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.ColorDrawable
import android.graphics.drawable.GradientDrawable
import android.os.Handler
import android.os.Looper
import android.text.SpannableStringBuilder
import android.text.Spanned
import android.text.style.ForegroundColorSpan
import android.text.style.StyleSpan
import android.util.Base64
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.webkit.WebView
import android.widget.ArrayAdapter
import android.widget.Button
import android.widget.CheckBox
import android.widget.CompoundButton
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.GridView
import android.widget.HorizontalScrollView
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ListView
import android.widget.ProgressBar
import android.widget.RadioButton
import android.widget.RadioGroup
import android.widget.RatingBar
import android.widget.RelativeLayout
import android.widget.ScrollView
import android.widget.SeekBar
import android.widget.Space
import android.widget.Spinner
import android.widget.Switch
import android.widget.TextView
import android.widget.ToggleButton
import java.net.URL
import java.util.Collections
import java.util.WeakHashMap
import java.util.concurrent.Executors

/**
 * 第十四批:UI 构建件工厂。第十三批 WeChatUiTools 是「对已有 View 读写
 * 属性」,本文件补「从零造控件」:常用控件构造(以宿主 Application 为
 * Context)、数据装配(Spinner/ListView/GridView)、WebView 助手、
 * 布局参数助手、整页标准件(标题栏/设置行/开关行/分组头)。
 *
 * 标准件约定:标题栏的返回键 tag = "webox_title_back",右按钮 tag =
 * "webox_title_right",插件可用 findViewByTag 取到后 setClick 挂回调;
 * 开关行的 Switch tag = "webox_row_switch",用 getRowSwitchView 取。
 */
object WeChatUiBuild {

    private val mainHandler = Handler(Looper.getMainLooper())

    private fun ctx(): Context? = DexResolver.hostApp()

    private fun dp(v: Int): Int {
        val app = ctx() ?: return v
        val density = runCatching {
            app.resources?.displayMetrics?.density ?: 1f
        }.getOrDefault(1f)
        // 四舍五入:截断会让标准件所有尺寸系统性偏小近 1px(同 UiTools)
        return Math.round(v * density)
    }

    private fun densityF(): Float {
        val app = ctx() ?: return 1f
        return runCatching {
            app.resources?.displayMetrics?.density ?: 1f
        }.getOrDefault(1f)
    }

    // ===== 控件构造 =====

    fun createTextView(text: String): TextView? {
        val c = ctx() ?: return null
        return TextView(c).apply { this.text = text }
    }

    fun createButton(text: String): Button? {
        val c = ctx() ?: return null
        return Button(c).apply { this.text = text }
    }

    fun createEditText(hint: String): EditText? {
        val c = ctx() ?: return null
        return EditText(c).apply { this.hint = hint }
    }

    fun createImageView(): ImageView? {
        val c = ctx() ?: return null
        return ImageView(c)
    }

    fun createCheckBox(text: String): CheckBox? {
        val c = ctx() ?: return null
        return CheckBox(c).apply { this.text = text }
    }

    fun createSwitchView(text: String): Switch? {
        val c = ctx() ?: return null
        return Switch(c).apply { this.text = text }
    }

    fun createRadioButton(text: String): RadioButton? {
        val c = ctx() ?: return null
        return RadioButton(c).apply { this.text = text }
    }

    fun createToggleButton(text: String): ToggleButton? {
        val c = ctx() ?: return null
        return ToggleButton(c).apply {
            this.text = text
            textOn = text
            textOff = text
        }
    }

    fun createSeekBar(): SeekBar? {
        val c = ctx() ?: return null
        return SeekBar(c)
    }

    fun createProgressBar(): ProgressBar? {
        val c = ctx() ?: return null
        return ProgressBar(c)
    }

    fun createRatingBar(): RatingBar? {
        val c = ctx() ?: return null
        return RatingBar(c)
    }

    fun createSpinner(): Spinner? {
        val c = ctx() ?: return null
        return Spinner(c)
    }

    fun createListView(): ListView? {
        val c = ctx() ?: return null
        return ListView(c)
    }

    fun createGridView(): GridView? {
        val c = ctx() ?: return null
        return GridView(c)
    }

    fun createScrollView(): ScrollView? {
        val c = ctx() ?: return null
        return ScrollView(c)
    }

    fun createHorizontalScrollView(): HorizontalScrollView? {
        val c = ctx() ?: return null
        return HorizontalScrollView(c)
    }

    fun createLinearLayout(vertical: Boolean): LinearLayout? {
        val c = ctx() ?: return null
        return LinearLayout(c).apply {
            orientation = if (vertical) LinearLayout.VERTICAL else LinearLayout.HORIZONTAL
        }
    }

    fun createFrameLayout(): FrameLayout? {
        val c = ctx() ?: return null
        return FrameLayout(c)
    }

    fun createRelativeLayout(): RelativeLayout? {
        val c = ctx() ?: return null
        return RelativeLayout(c)
    }

    fun createRadioGroup(): RadioGroup? {
        val c = ctx() ?: return null
        return RadioGroup(c)
    }

    fun createSpaceView(widthDp: Int, heightDp: Int): Space? {
        val c = ctx() ?: return null
        return Space(c).apply {
            layoutParams = ViewGroup.LayoutParams(dp(widthDp), dp(heightDp))
        }
    }

    /** 分隔线:一条 heightDp 高的色块 View。 */
    fun createDividerView(color: Int, heightDp: Int): View? {
        val c = ctx() ?: return null
        return View(c).apply {
            setBackgroundColor(color)
            layoutParams = ViewGroup.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, dp(heightDp)
            )
        }
    }

    /** 数字角标:红底白字圆角小 TextView(数字 > 99 显示 99+)。 */
    fun createBadgeView(text: String): TextView? {
        val c = ctx() ?: return null
        val label = text.toIntOrNull()?.let { if (it > 99) "99+" else text } ?: text
        return TextView(c).apply {
            this.text = label
            setTextColor(Color.WHITE)
            textSize = 10f
            gravity = Gravity.CENTER
            setPadding(dp(5), dp(1), dp(5), dp(1))
            background = GradientDrawable().apply {
                shape = GradientDrawable.RECTANGLE
                cornerRadius = dp(9).toFloat()
                setColor(Color.rgb(250, 81, 81))
            }
        }
    }

    /** 小红点:8dp 红色圆点 View。 */
    fun createRedDotView(): View? {
        val c = ctx() ?: return null
        return View(c).apply {
            background = GradientDrawable().apply {
                shape = GradientDrawable.OVAL
                setColor(Color.rgb(250, 81, 81))
            }
            layoutParams = ViewGroup.LayoutParams(dp(8), dp(8))
        }
    }

    fun createWebView(): WebView? {
        val c = ctx() ?: return null
        return WebView(c)
    }

    // ===== 数据装配 =====

    fun setSpinnerItems(view: Any?, items: List<String>): Boolean {
        val sp = view as? Spinner ?: return false
        val c = ctx() ?: return false
        return runCatching {
            val adapter = ArrayAdapter(
                c, android.R.layout.simple_spinner_item, ArrayList(items)
            )
            adapter.setDropDownViewResource(android.R.layout.simple_spinner_dropdown_item)
            sp.adapter = adapter
            true
        }.getOrDefault(false)
    }

    fun getSpinnerSelectedIndex(view: Any?): Int =
        (view as? Spinner)?.selectedItemPosition ?: -1

    fun setSpinnerSelection(view: Any?, index: Int): Boolean {
        val sp = view as? Spinner ?: return false
        return runCatching { sp.setSelection(index); true }.getOrDefault(false)
    }

    fun setListViewItems(view: Any?, items: List<String>): Boolean {
        val lv = view as? ListView ?: return false
        val c = ctx() ?: return false
        return runCatching {
            lv.adapter = ArrayAdapter(
                c, android.R.layout.simple_list_item_1, ArrayList(items)
            )
            true
        }.getOrDefault(false)
    }

    fun setGridViewItems(view: Any?, items: List<String>): Boolean {
        val gv = view as? GridView ?: return false
        val c = ctx() ?: return false
        return runCatching {
            gv.adapter = ArrayAdapter(
                c, android.R.layout.simple_list_item_1, ArrayList(items)
            )
            true
        }.getOrDefault(false)
    }

    // ===== WebView 助手 =====

    private fun webView(view: Any?): WebView? = view as? WebView

    fun loadWebViewUrl(view: Any?, url: String): Boolean {
        val wv = webView(view) ?: return false
        return runCatching { wv.loadUrl(url); true }.getOrDefault(false)
    }

    fun loadWebViewHtml(view: Any?, html: String): Boolean {
        val wv = webView(view) ?: return false
        return runCatching {
            wv.loadDataWithBaseURL(null, html, "text/html", "UTF-8", null)
            true
        }.getOrDefault(false)
    }

    fun webViewGoBack(view: Any?): Boolean {
        val wv = webView(view) ?: return false
        return runCatching {
            if (wv.canGoBack()) { wv.goBack(); true } else false
        }.getOrDefault(false)
    }

    fun webViewCanGoBack(view: Any?): Boolean =
        runCatching { webView(view)?.canGoBack() ?: false }.getOrDefault(false)

    fun webViewReload(view: Any?): Boolean {
        val wv = webView(view) ?: return false
        return runCatching { wv.reload(); true }.getOrDefault(false)
    }

    fun setWebViewJsEnabled(view: Any?, enabled: Boolean): Boolean {
        val wv = webView(view) ?: return false
        return runCatching {
            wv.settings.javaScriptEnabled = enabled
            true
        }.getOrDefault(false)
    }

    fun getWebViewCurrentUrl(view: Any?): String = webView(view)?.url ?: ""

    fun getWebViewPageTitle(view: Any?): String = webView(view)?.title ?: ""

    // ===== 布局参数助手 =====

    /** 给子 View 的 LayoutParams 设置 gravity(Linear/Frame 参数均支持)。 */
    fun setViewLayoutGravity(view: Any?, gravity: Int): Boolean {
        val v = view as? View ?: return false
        val lp = v.layoutParams ?: return false
        return runCatching {
            when (lp) {
                is LinearLayout.LayoutParams -> lp.gravity = gravity
                is FrameLayout.LayoutParams -> lp.gravity = gravity
                else -> return false
            }
            v.layoutParams = lp
            true
        }.getOrDefault(false)
    }

    private val gravityNames = setOf(
        "left", "right", "top", "bottom", "center", "centerh",
        "center_horizontal", "centerv", "center_vertical", "start", "end", "fill"
    )

    fun setViewLayoutGravityName(view: Any?, name: String): Boolean {
        // 未知名字先拦截:getGravityValue 的兜底是 NO_GRAVITY,直接套用
        // 会把已有 gravity 静默清零还返 true(与 getRelativeRuleValue 的
        // 未知返 -1 并被调用方拦截不对齐)
        if (name.lowercase() !in gravityNames) return false
        return setViewLayoutGravity(view, getGravityValue(name))
    }

    /** 给 RelativeLayout 子 View 加一条相对规则(verb 名见 getRelativeRuleValue)。 */
    fun addRelativeLayoutRule(view: Any?, verbName: String, subjectId: Int): Boolean {
        val v = view as? View ?: return false
        val lp = v.layoutParams as? RelativeLayout.LayoutParams ?: return false
        val verb = getRelativeRuleValue(verbName)
        if (verb < 0) return false
        return runCatching {
            if (subjectId >= 0) lp.addRule(verb, subjectId) else lp.addRule(verb)
            v.layoutParams = lp
            true
        }.getOrDefault(false)
    }

    /** gravity 名 → 常量:left/right/top/bottom/center/centerH/start/end/fill。 */
    fun getGravityValue(name: String): Int = when (name.lowercase()) {
        "left" -> Gravity.LEFT
        "right" -> Gravity.RIGHT
        "top" -> Gravity.TOP
        "bottom" -> Gravity.BOTTOM
        "center" -> Gravity.CENTER
        "centerh", "center_horizontal" -> Gravity.CENTER_HORIZONTAL
        "centerv", "center_vertical" -> Gravity.CENTER_VERTICAL
        "start" -> Gravity.START
        "end" -> Gravity.END
        "fill" -> Gravity.FILL
        else -> Gravity.NO_GRAVITY
    }

    /** RelativeLayout 规则名 → 常量,未知返 -1。 */
    fun getRelativeRuleValue(name: String): Int = when (name.lowercase()) {
        "align_parent_top" -> RelativeLayout.ALIGN_PARENT_TOP
        "align_parent_bottom" -> RelativeLayout.ALIGN_PARENT_BOTTOM
        "align_parent_left" -> RelativeLayout.ALIGN_PARENT_LEFT
        "align_parent_right" -> RelativeLayout.ALIGN_PARENT_RIGHT
        "center_in_parent" -> RelativeLayout.CENTER_IN_PARENT
        "center_horizontal" -> RelativeLayout.CENTER_HORIZONTAL
        "center_vertical" -> RelativeLayout.CENTER_VERTICAL
        "below" -> RelativeLayout.BELOW
        "above" -> RelativeLayout.ABOVE
        else -> -1
    }

    // ===== 文本装饰 =====

    /** 给 TextView 某一侧设置本地图片作为 compound drawable。 */
    fun setTextCompoundDrawableFile(
        view: Any?, side: String, path: String
    ): Boolean {
        val tv = view as? TextView ?: return false
        val bmp = runCatching { BitmapFactory.decodeFile(path) }.getOrNull() ?: return false
        val d = android.graphics.drawable.BitmapDrawable(ctx()?.resources, bmp)
        return runCatching {
            when (side.lowercase()) {
                "left", "start" -> tv.setCompoundDrawablesWithIntrinsicBounds(d, null, null, null)
                "top" -> tv.setCompoundDrawablesWithIntrinsicBounds(null, d, null, null)
                "right", "end" -> tv.setCompoundDrawablesWithIntrinsicBounds(null, null, d, null)
                "bottom" -> tv.setCompoundDrawablesWithIntrinsicBounds(null, null, null, d)
                else -> return false
            }
            true
        }.getOrDefault(false)
    }

    fun setTextShadow(
        view: Any?, radiusDp: Float, dxDp: Float, dyDp: Float, color: Int
    ): Boolean {
        val tv = view as? TextView ?: return false
        return runCatching {
            // setShadowLayer 的参数单位是 px:参数名既然是 Dp,必须先换算,
            // 否则高密度机上阴影只有预期的几分之一
            val d = densityF()
            tv.setShadowLayer(radiusDp * d, dxDp * d, dyDp * d, color)
            true
        }.getOrDefault(false)
    }

    /** 把 TextView 现有文本的 [start, end) 区间染成 color。 */
    fun setViewTextColorRange(
        view: Any?, start: Int, end: Int, color: Int
    ): Boolean {
        val tv = view as? TextView ?: return false
        val text = tv.text?.toString() ?: return false
        if (start < 0 || end > text.length || start >= end) return false
        return runCatching {
            val sb = SpannableStringBuilder(text)
            sb.setSpan(
                ForegroundColorSpan(color), start, end,
                Spanned.SPAN_EXCLUSIVE_EXCLUSIVE
            )
            tv.text = sb
            true
        }.getOrDefault(false)
    }

    /** 往 TextView 末尾追加一段带颜色/粗体的文本。 */
    fun appendStyledText(
        view: Any?, text: String, color: Int, bold: Boolean
    ): Boolean {
        val tv = view as? TextView ?: return false
        return runCatching {
            val sb = SpannableStringBuilder(tv.text ?: "")
            val from = sb.length
            sb.append(text)
            sb.setSpan(
                ForegroundColorSpan(color), from, sb.length,
                Spanned.SPAN_EXCLUSIVE_EXCLUSIVE
            )
            if (bold) {
                sb.setSpan(
                    StyleSpan(Typeface.BOLD), from, sb.length,
                    Spanned.SPAN_EXCLUSIVE_EXCLUSIVE
                )
            }
            tv.text = sb
            true
        }.getOrDefault(false)
    }

    // ===== 整页标准件 =====

    private fun roundedBg(color: Int, radiusDp: Int): GradientDrawable =
        GradientDrawable().apply {
            shape = GradientDrawable.RECTANGLE
            cornerRadius = dp(radiusDp).toFloat()
            setColor(color)
        }

    /**
     * 标准标题栏:左「‹」返回键(tag=webox_title_back)+ 居中标题 +
     * 右侧空位(可经 tag=webox_title_right 的 TextView 填字当按钮)。
     */
    fun createTitleBarView(title: String): View? {
        val c = ctx() ?: return null
        val bar = LinearLayout(c).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(6), dp(6), dp(6), dp(6))
            layoutParams = ViewGroup.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            )
        }
        val back = TextView(c).apply {
            text = "‹"
            textSize = 26f
            gravity = Gravity.CENTER
            tag = "webox_title_back"
            layoutParams = LinearLayout.LayoutParams(dp(40), dp(40))
        }
        val titleView = TextView(c).apply {
            text = title
            textSize = 17f
            gravity = Gravity.CENTER
            setTypeface(typeface, Typeface.BOLD)
            layoutParams = LinearLayout.LayoutParams(0, dp(40), 1f)
        }
        val right = TextView(c).apply {
            text = ""
            textSize = 14f
            gravity = Gravity.CENTER
            tag = "webox_title_right"
            layoutParams = LinearLayout.LayoutParams(dp(40), dp(40))
        }
        bar.addView(back)
        bar.addView(titleView)
        bar.addView(right)
        return bar
    }

    /** 标准设置行:标题 + 副标题(可空)+ 右侧箭头。整行可点。 */
    fun createSettingRowView(title: String, subtitle: String): View? {
        val c = ctx() ?: return null
        val row = LinearLayout(c).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(14), dp(10), dp(12), dp(10))
            layoutParams = ViewGroup.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            )
        }
        val texts = LinearLayout(c).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        }
        texts.addView(TextView(c).apply {
            text = title
            textSize = 15f
        })
        if (subtitle.isNotEmpty()) {
            texts.addView(TextView(c).apply {
                text = subtitle
                textSize = 12f
                setTextColor(Color.rgb(140, 140, 140))
            })
        }
        val arrow = TextView(c).apply {
            text = "›"
            textSize = 18f
            setTextColor(Color.rgb(180, 180, 180))
        }
        row.addView(texts)
        row.addView(arrow)
        return row
    }

    /** 标准开关行:标题 + 右侧 Switch(tag=webox_row_switch)。 */
    fun createSwitchRowView(title: String, checked: Boolean): View? {
        val c = ctx() ?: return null
        val row = LinearLayout(c).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(14), dp(8), dp(12), dp(8))
            layoutParams = ViewGroup.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            )
        }
        row.addView(TextView(c).apply {
            text = title
            textSize = 15f
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        })
        row.addView(Switch(c).apply {
            isChecked = checked
            tag = "webox_row_switch"
        })
        return row
    }

    /** 分组小标题(灰字,整页分区用)。 */
    fun createSectionHeaderView(text: String): View? {
        val c = ctx() ?: return null
        return TextView(c).apply {
            this.text = text
            textSize = 12f
            setTextColor(Color.rgb(140, 140, 140))
            setPadding(dp(14), dp(14), dp(14), dp(4))
            layoutParams = ViewGroup.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            )
        }
    }

    /** 取开关行里的 Switch(配合 createSwitchRowView)。 */
    fun getRowSwitchView(row: Any?): View? {
        val g = row as? ViewGroup ?: return null
        return runCatching { g.findViewWithTag<View>("webox_row_switch") }.getOrNull()
    }

    // ===== 图片加载 =====

    /** 每个 ImageView 最近一次请求的 URL:回填前核对,防慢图乱序覆盖。 */
    private val imageLatestUrl =
        Collections.synchronizedMap(WeakHashMap<ImageView, String>())

    /** 全宿主共享的图片加载池(固定 3 线程):不再每次加载裸开新线程。 */
    private val imagePool = Executors.newFixedThreadPool(3) { r ->
        Thread(r, "WeBox-ImgLoad").apply { isDaemon = true }
    }

    /** 从网络 URL 异步加载图片进 ImageView(共享池下图,主线程回填)。 */
    fun setImageFromUrl(view: Any?, url: String): Boolean {
        val iv = view as? ImageView ?: return false
        if (url.isEmpty()) return false
        // 只认 http/https:file/content 等协议一律拒绝,走失败路径(不回填)
        val lower = url.lowercase()
        if (!lower.startsWith("http://") && !lower.startsWith("https://")) return false
        imageLatestUrl[iv] = url
        imagePool.execute {
            val bmp = runCatching { decodeImageFromUrl(url) }.getOrNull()
            if (bmp != null) {
                mainHandler.post {
                    runCatching {
                        // 同一 View 先后发了两次请求(或列表项已被复用):
                        // 只认最后一次,旧图晚到也不许盖掉新图
                        if (imageLatestUrl[iv] == url) iv.setImageBitmap(bmp)
                    }
                }
            }
        }
        return true
    }

    /**
     * 下载并解码网络图片:先探边界(inJustDecodeBounds),任一边超过
     * 4096 就按 2 的幂采样缩小再正式解码,防超大图全尺寸解码爆内存。
     * 非图片内容 decodeStream 返回 null,按加载失败处理。
     */
    private fun decodeImageFromUrl(url: String): Bitmap? {
        val maxDim = 4096
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        URL(url).openStream().use { BitmapFactory.decodeStream(it, null, bounds) }
        if (bounds.outWidth <= 0 || bounds.outHeight <= 0) return null
        var sample = 1
        while (bounds.outWidth / sample > maxDim || bounds.outHeight / sample > maxDim) {
            sample *= 2
        }
        val opts = BitmapFactory.Options().apply { inSampleSize = sample }
        return URL(url).openStream().use { BitmapFactory.decodeStream(it, null, opts) }
    }

    /** 从 Base64 文本解码图片进 ImageView。 */
    fun setImageFromBase64(view: Any?, base64: String): Boolean {
        val iv = view as? ImageView ?: return false
        val bytes = runCatching { Base64.decode(base64, Base64.DEFAULT) }.getOrNull()
            ?: return false
        val bmp = runCatching {
            BitmapFactory.decodeByteArray(bytes, 0, bytes.size)
        }.getOrNull() ?: return false
        return runCatching { iv.setImageBitmap(bmp); true }.getOrDefault(false)
    }

    /** 占位:ColorDrawable 背景(加载中/失败时垫色)。 */
    fun setImagePlaceholderColor(view: Any?, color: Int): Boolean {
        val iv = view as? ImageView ?: return false
        return runCatching {
            iv.background = ColorDrawable(color)
            true
        }.getOrDefault(false)
    }
}
