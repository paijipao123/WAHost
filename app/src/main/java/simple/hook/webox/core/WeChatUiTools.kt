package simple.hook.webox.core

import android.app.Activity
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Point
import android.graphics.Rect
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.view.View
import android.view.ViewGroup
import android.view.WindowManager
import android.widget.EditText
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import java.io.File
import java.io.FileOutputStream

/**
 * UI 视图工具(第十三批):给美化回调(onBindChatItem /
 * onBindConversationItem / onProfilePage)与插件整页用的视图树
 * 操作全家桶——查找、文本、可见性、布局参数、背景、动画、截图、
 * 窗口与单位换算。全部是标准 Android View API(证据即 SDK),
 * 不依赖微信内部类;参数一律 Any? 收下再安全转型,类型不对返
 * 默认值/false,不抛异常打断插件。
 *
 * 单位约定:函数名带 Dp 的走 dp(按目标 View 的 density 换算),
 * 带 Px 的是原始像素;setTextSize 系列带 Sp/Px 后缀区分。
 */
object WeChatUiTools {

    private fun view(v: Any?): View? = v as? View
    private fun textView(v: Any?): TextView? = v as? TextView
    private fun group(v: Any?): ViewGroup? = v as? ViewGroup

    private fun densityOf(v: View?): Float {
        val dm = runCatching { v?.resources?.displayMetrics }.getOrNull()
            ?: runCatching { DexResolver.hostApp()?.resources?.displayMetrics }.getOrNull()
        return dm?.density?.takeIf { it > 0 } ?: 1f
    }

    private fun scaledDensityOf(v: View?): Float {
        val dm = runCatching { v?.resources?.displayMetrics }.getOrNull()
            ?: runCatching { DexResolver.hostApp()?.resources?.displayMetrics }.getOrNull()
        return dm?.scaledDensity?.takeIf { it > 0 } ?: 1f
    }

    // ===== 单位换算 =====

    // dp/sp 转 px 一律四舍五入:直接 toInt() 截断会让所有经 dp 设的
    // 尺寸系统性偏小近 1px,且与 px2dp 反算不对称
    fun dp2px(v: Any?, dp: Double): Int = Math.round(dp * densityOf(view(v))).toInt()
    fun px2dp(v: Any?, px: Int): Double = px / densityOf(view(v)).toDouble()
    fun sp2px(v: Any?, sp: Double): Int =
        Math.round(sp * scaledDensityOf(view(v))).toInt()
    fun px2sp(v: Any?, px: Int): Double = px / scaledDensityOf(view(v)).toDouble()

    /** 全局口径(宿主 Application 的 density)。 */
    fun dp2pxGlobal(dp: Double): Int = Math.round(dp * densityOf(null)).toInt()
    fun px2dpGlobal(px: Int): Double = px / densityOf(null).toDouble()

    // ===== 查找 =====

    fun findViewByIdIn(root: Any?, id: Int): View? =
        view(root)?.let { runCatching { it.findViewById<View>(id) }.getOrNull() }

    fun findViewByClass(root: Any?, className: String): View? {
        val r = view(root) ?: return null
        if (matchesClass(r, className)) return r
        val g = r as? ViewGroup ?: return null
        for (i in 0 until g.childCount) {
            findViewByClass(g.getChildAt(i), className)?.let { return it }
        }
        return null
    }

    fun findViewsByClass(root: Any?, className: String, limit: Int): List<View> {
        val out = ArrayList<View>()
        collectByClass(view(root), className, out, limit.coerceIn(1, 500))
        return out
    }

    private fun collectByClass(v: View?, className: String, out: ArrayList<View>, limit: Int) {
        if (v == null || out.size >= limit) return
        if (matchesClass(v, className)) out.add(v)
        val g = v as? ViewGroup ?: return
        for (i in 0 until g.childCount) {
            collectByClass(g.getChildAt(i), className, out, limit)
            if (out.size >= limit) return
        }
    }

    private fun matchesClass(v: View, className: String): Boolean {
        val name = v.javaClass.name
        return name == className || name.endsWith(".$className") ||
            v.javaClass.simpleName == className
    }

    fun findViewByText(root: Any?, text: String): View? =
        findViewByTextMode(root, text, exact = false)

    fun findViewByExactText(root: Any?, text: String): View? =
        findViewByTextMode(root, text, exact = true)

    private fun findViewByTextMode(root: Any?, text: String, exact: Boolean): View? {
        val r = view(root) ?: return null
        if (r is TextView) {
            val t = r.text?.toString() ?: ""
            if (if (exact) t == text else t.contains(text)) return r
        }
        val g = r as? ViewGroup ?: return null
        for (i in 0 until g.childCount) {
            findViewByTextMode(g.getChildAt(i), text, exact)?.let { return it }
        }
        return null
    }

    fun findParentByClass(v: Any?, className: String): View? {
        var p = view(v)?.parent
        while (p != null) {
            val pv = p as? View ?: return null
            if (matchesClass(pv, className)) return pv
            p = pv.parent
        }
        return null
    }

    // ===== 基本属性 =====

    fun getViewClassName(v: Any?): String = view(v)?.javaClass?.name ?: ""
    fun getViewSimpleClassName(v: Any?): String = view(v)?.javaClass?.simpleName ?: ""

    fun getViewId(v: Any?): Int = view(v)?.id ?: View.NO_ID

    fun getViewIdName(v: Any?): String {
        val vw = view(v) ?: return ""
        if (vw.id == View.NO_ID) return ""
        return runCatching { vw.resources.getResourceEntryName(vw.id) }.getOrDefault("")
    }

    fun setViewIdValue(v: Any?, id: Int): Boolean {
        val vw = view(v) ?: return false
        vw.id = id
        return true
    }

    fun getViewVisibility(v: Any?): Int = view(v)?.visibility ?: -1

    fun getViewVisibilityName(v: Any?): String = when (view(v)?.visibility) {
        View.VISIBLE -> "VISIBLE"
        View.INVISIBLE -> "INVISIBLE"
        View.GONE -> "GONE"
        else -> ""
    }

    fun setViewVisibility(v: Any?, visibility: Int): Boolean {
        val vw = view(v) ?: return false
        vw.visibility = visibility
        return true
    }

    fun setViewVisibilityByName(v: Any?, name: String): Boolean {
        val vis = when (name.trim().uppercase()) {
            "VISIBLE" -> View.VISIBLE
            "INVISIBLE" -> View.INVISIBLE
            "GONE" -> View.GONE
            else -> return false
        }
        return setViewVisibility(v, vis)
    }

    fun showView(v: Any?): Boolean = setViewVisibility(v, View.VISIBLE)
    fun hideView(v: Any?): Boolean = setViewVisibility(v, View.INVISIBLE)
    fun goneView(v: Any?): Boolean = setViewVisibility(v, View.GONE)
    fun isViewVisible(v: Any?): Boolean = view(v)?.visibility == View.VISIBLE
    fun isViewShown(v: Any?): Boolean = view(v)?.isShown ?: false
    fun isViewGone(v: Any?): Boolean = view(v)?.visibility == View.GONE

    fun getViewWidth(v: Any?): Int = view(v)?.width ?: 0
    fun getViewHeight(v: Any?): Int = view(v)?.height ?: 0
    fun getViewMeasuredWidth(v: Any?): Int = view(v)?.measuredWidth ?: 0
    fun getViewMeasuredHeight(v: Any?): Int = view(v)?.measuredHeight ?: 0

    /** 未布局时先量一次再报宽(UNSPECIFIED 规格)。 */
    fun measureViewWidth(v: Any?): Int {
        val vw = view(v) ?: return 0
        if (vw.width > 0) return vw.width
        runCatching {
            vw.measure(
                View.MeasureSpec.makeMeasureSpec(0, View.MeasureSpec.UNSPECIFIED),
                View.MeasureSpec.makeMeasureSpec(0, View.MeasureSpec.UNSPECIFIED)
            )
        }
        return vw.measuredWidth
    }

    fun measureViewHeight(v: Any?): Int {
        val vw = view(v) ?: return 0
        if (vw.height > 0) return vw.height
        runCatching {
            vw.measure(
                View.MeasureSpec.makeMeasureSpec(0, View.MeasureSpec.UNSPECIFIED),
                View.MeasureSpec.makeMeasureSpec(0, View.MeasureSpec.UNSPECIFIED)
            )
        }
        return vw.measuredHeight
    }

    fun getViewLeft(v: Any?): Int = view(v)?.left ?: 0
    fun getViewTop(v: Any?): Int = view(v)?.top ?: 0

    fun getViewScreenX(v: Any?): Int {
        val vw = view(v) ?: return 0
        val loc = IntArray(2)
        runCatching { vw.getLocationOnScreen(loc) }
        return loc[0]
    }

    fun getViewScreenY(v: Any?): Int {
        val vw = view(v) ?: return 0
        val loc = IntArray(2)
        runCatching { vw.getLocationOnScreen(loc) }
        return loc[1]
    }

    fun getViewCenterScreenX(v: Any?): Int = getViewScreenX(v) + getViewWidth(v) / 2
    fun getViewCenterScreenY(v: Any?): Int = getViewScreenY(v) + getViewHeight(v) / 2

    fun isViewOnScreen(v: Any?): Boolean {
        val vw = view(v) ?: return false
        val rect = Rect()
        return runCatching { vw.getGlobalVisibleRect(rect, null) }.getOrDefault(false)
    }

    fun getViewAlphaValue(v: Any?): Float = view(v)?.alpha ?: -1f
    fun setViewAlphaValue(v: Any?, alpha: Double): Boolean {
        val vw = view(v) ?: return false
        vw.alpha = alpha.toFloat().coerceIn(0f, 1f)
        return true
    }

    fun setViewEnabledState(v: Any?, enabled: Boolean): Boolean {
        val vw = view(v) ?: return false
        vw.isEnabled = enabled
        return true
    }

    fun isViewEnabledState(v: Any?): Boolean = view(v)?.isEnabled ?: false

    fun setViewClickableState(v: Any?, clickable: Boolean): Boolean {
        val vw = view(v) ?: return false
        vw.isClickable = clickable
        return true
    }

    fun setViewSelectedState(v: Any?, selected: Boolean): Boolean {
        val vw = view(v) ?: return false
        vw.isSelected = selected
        return true
    }

    fun isViewSelectedState(v: Any?): Boolean = view(v)?.isSelected ?: false

    fun setViewFocusableState(v: Any?, focusable: Boolean): Boolean {
        val vw = view(v) ?: return false
        vw.isFocusable = focusable
        return true
    }

    fun requestViewFocus(v: Any?): Boolean =
        view(v)?.let { runCatching { it.requestFocus() }.getOrDefault(false) } ?: false

    fun clearViewFocus(v: Any?): Boolean {
        val vw = view(v) ?: return false
        vw.clearFocus()
        return true
    }

    fun isViewFocused(v: Any?): Boolean = view(v)?.isFocused ?: false

    fun performViewClick(v: Any?): Boolean =
        view(v)?.let { runCatching { it.performClick() }.getOrDefault(false) } ?: false

    fun performViewLongClick(v: Any?): Boolean =
        view(v)?.let { runCatching { it.performLongClick() }.getOrDefault(false) } ?: false

    fun bringViewToFront(v: Any?): Boolean {
        val vw = view(v) ?: return false
        runCatching { vw.bringToFront() }
        return true
    }

    fun getViewTagValue(v: Any?): Any? = view(v)?.tag
    fun setViewTagValue(v: Any?, tag: Any?): Boolean {
        val vw = view(v) ?: return false
        vw.tag = tag
        return true
    }

    fun getViewContentDescription(v: Any?): String =
        view(v)?.contentDescription?.toString() ?: ""

    fun setViewContentDescription(v: Any?, desc: String): Boolean {
        val vw = view(v) ?: return false
        vw.contentDescription = desc
        return true
    }

    fun setViewElevationPx(v: Any?, elevation: Double): Boolean {
        val vw = view(v) ?: return false
        vw.elevation = elevation.toFloat()
        return true
    }

    fun getViewRotationValue(v: Any?): Float = view(v)?.rotation ?: 0f
    fun setViewRotationValue(v: Any?, degrees: Double): Boolean {
        val vw = view(v) ?: return false
        vw.rotation = degrees.toFloat()
        return true
    }

    fun setViewScale(v: Any?, scaleX: Double, scaleY: Double): Boolean {
        val vw = view(v) ?: return false
        vw.scaleX = scaleX.toFloat()
        vw.scaleY = scaleY.toFloat()
        return true
    }

    fun setViewTranslation(v: Any?, xPx: Double, yPx: Double): Boolean {
        val vw = view(v) ?: return false
        vw.translationX = xPx.toFloat()
        vw.translationY = yPx.toFloat()
        return true
    }

    fun invalidateView(v: Any?): Boolean {
        val vw = view(v) ?: return false
        vw.invalidate()
        vw.requestLayout()
        return true
    }

    // ===== 布局参数 / 边距 / 内边距 =====

    fun getViewLayoutWidth(v: Any?): Int = view(v)?.layoutParams?.width ?: Int.MIN_VALUE
    fun getViewLayoutHeight(v: Any?): Int = view(v)?.layoutParams?.height ?: Int.MIN_VALUE

    fun setViewLayoutSize(v: Any?, widthPx: Int, heightPx: Int): Boolean {
        val vw = view(v) ?: return false
        val lp = vw.layoutParams ?: ViewGroup.LayoutParams(widthPx, heightPx)
        lp.width = widthPx
        lp.height = heightPx
        vw.layoutParams = lp
        return true
    }

    fun setViewLayoutSizeDp(v: Any?, widthDp: Double, heightDp: Double): Boolean {
        val vw = view(v) ?: return false
        val w = if (widthDp < 0) widthDp.toInt() else dp2px(vw, widthDp)
        val h = if (heightDp < 0) heightDp.toInt() else dp2px(vw, heightDp)
        return setViewLayoutSize(vw, w, h)
    }

    fun getViewMargins(v: Any?): List<Int> {
        val lp = view(v)?.layoutParams as? ViewGroup.MarginLayoutParams
            ?: return listOf(0, 0, 0, 0)
        return listOf(lp.leftMargin, lp.topMargin, lp.rightMargin, lp.bottomMargin)
    }

    fun setViewMargins(v: Any?, left: Int, top: Int, right: Int, bottom: Int): Boolean {
        val vw = view(v) ?: return false
        val lp = vw.layoutParams as? ViewGroup.MarginLayoutParams ?: return false
        lp.setMargins(left, top, right, bottom)
        vw.layoutParams = lp
        return true
    }

    fun setViewMarginsDp(v: Any?, left: Double, top: Double, right: Double, bottom: Double): Boolean {
        val vw = view(v) ?: return false
        return setViewMargins(
            vw, dp2px(vw, left), dp2px(vw, top), dp2px(vw, right), dp2px(vw, bottom)
        )
    }

    fun setViewPaddingPx(v: Any?, left: Int, top: Int, right: Int, bottom: Int): Boolean {
        val vw = view(v) ?: return false
        vw.setPadding(left, top, right, bottom)
        return true
    }

    fun setViewPaddingDp(v: Any?, left: Double, top: Double, right: Double, bottom: Double): Boolean {
        val vw = view(v) ?: return false
        return setViewPaddingPx(
            vw, dp2px(vw, left), dp2px(vw, top), dp2px(vw, right), dp2px(vw, bottom)
        )
    }

    fun getViewPadding(v: Any?): List<Int> {
        val vw = view(v) ?: return listOf(0, 0, 0, 0)
        return listOf(vw.paddingLeft, vw.paddingTop, vw.paddingRight, vw.paddingBottom)
    }

    fun getViewWeight(v: Any?): Float =
        (view(v)?.layoutParams as? LinearLayout.LayoutParams)?.weight ?: -1f

    fun setViewWeight(v: Any?, weight: Double): Boolean {
        val vw = view(v) ?: return false
        val lp = vw.layoutParams as? LinearLayout.LayoutParams ?: return false
        lp.weight = weight.toFloat()
        vw.layoutParams = lp
        return true
    }

    fun setViewMinSize(v: Any?, widthPx: Int, heightPx: Int): Boolean {
        val vw = view(v) ?: return false
        vw.minimumWidth = widthPx
        vw.minimumHeight = heightPx
        return true
    }

    // ===== 子视图操作 =====

    fun getChildCountOf(v: Any?): Int = group(v)?.childCount ?: -1

    fun getChildViewAt(v: Any?, index: Int): View? =
        group(v)?.let { runCatching { it.getChildAt(index) }.getOrNull() }

    fun getParentView(v: Any?): View? = view(v)?.parent as? View

    fun addChildView(parent: Any?, child: Any?): Boolean {
        val g = group(parent) ?: return false
        val c = view(child) ?: return false
        return runCatching {
            (c.parent as? ViewGroup)?.removeView(c)
            g.addView(c)
            true
        }.getOrDefault(false)
    }

    fun removeChildView(parent: Any?, child: Any?): Boolean {
        val g = group(parent) ?: return false
        val c = view(child) ?: return false
        return runCatching {
            g.removeView(c)
            true
        }.getOrDefault(false)
    }

    fun removeViewFromParent(v: Any?): Boolean {
        val vw = view(v) ?: return false
        val p = vw.parent as? ViewGroup ?: return false
        return runCatching {
            p.removeView(vw)
            true
        }.getOrDefault(false)
    }

    fun removeAllChildViews(v: Any?): Boolean {
        val g = group(v) ?: return false
        g.removeAllViews()
        return true
    }

    fun getChildIndex(parent: Any?, child: Any?): Int {
        val g = group(parent) ?: return -1
        val c = view(child) ?: return -1
        return g.indexOfChild(c)
    }

    fun countViewsInTree(root: Any?): Int {
        val r = view(root) ?: return 0
        val g = r as? ViewGroup ?: return 1
        var total = 1
        for (i in 0 until g.childCount) total += countViewsInTree(g.getChildAt(i))
        return total
    }

    // ===== 文本(TextView / EditText) =====

    fun getViewText(v: Any?): String = textView(v)?.text?.toString() ?: ""

    fun setViewText(v: Any?, text: String): Boolean {
        val tv = textView(v) ?: return false
        tv.text = text
        return true
    }

    fun appendViewText(v: Any?, text: String): Boolean {
        val tv = textView(v) ?: return false
        tv.append(text)
        return true
    }

    fun getViewTextLength(v: Any?): Int = textView(v)?.length() ?: -1

    fun getViewHintText(v: Any?): String = textView(v)?.hint?.toString() ?: ""

    fun setViewHintText(v: Any?, hint: String): Boolean {
        val tv = textView(v) ?: return false
        tv.hint = hint
        return true
    }

    fun getTextSizePx(v: Any?): Float = textView(v)?.textSize ?: -1f

    fun setTextSizeSp(v: Any?, sp: Double): Boolean {
        val tv = textView(v) ?: return false
        tv.setTextSize(sp.toFloat())
        return true
    }

    fun setTextSizePx(v: Any?, px: Double): Boolean {
        val tv = textView(v) ?: return false
        // TypedValue.COMPLEX_UNIT_PX = 0
        tv.setTextSize(0, px.toFloat())
        return true
    }

    fun setTextColorValue(v: Any?, color: Int): Boolean {
        val tv = textView(v) ?: return false
        tv.setTextColor(color)
        return true
    }

    fun setTextColorHex(v: Any?, hex: String): Boolean {
        val tv = textView(v) ?: return false
        val color = runCatching { Color.parseColor(hex) }.getOrNull() ?: return false
        tv.setTextColor(color)
        return true
    }

    fun getTextColorValue(v: Any?): Int = textView(v)?.currentTextColor ?: 0

    // setTypeface 的 style 是整值替换:只改自己那一位,别把另一个开关清掉
    fun setTextBold(v: Any?, bold: Boolean): Boolean {
        val tv = textView(v) ?: return false
        val cur = tv.typeface ?: Typeface.DEFAULT
        val style = cur.style
        tv.setTypeface(
            cur,
            if (bold) style or Typeface.BOLD else style and Typeface.ITALIC
        )
        return true
    }

    fun setTextItalic(v: Any?, italic: Boolean): Boolean {
        val tv = textView(v) ?: return false
        val cur = tv.typeface ?: Typeface.DEFAULT
        val style = cur.style
        tv.setTypeface(
            cur,
            if (italic) style or Typeface.ITALIC else style and Typeface.BOLD
        )
        return true
    }

    fun setTextStyleValue(v: Any?, style: Int): Boolean {
        val tv = textView(v) ?: return false
        val cur = tv.typeface ?: Typeface.DEFAULT
        tv.setTypeface(cur, style)
        return true
    }

    fun setTextGravityValue(v: Any?, gravity: Int): Boolean {
        val tv = textView(v) ?: return false
        tv.gravity = gravity
        return true
    }

    fun getTextGravityValue(v: Any?): Int = textView(v)?.gravity ?: -1

    fun setTextMaxLines(v: Any?, maxLines: Int): Boolean {
        val tv = textView(v) ?: return false
        tv.maxLines = maxLines
        return true
    }

    fun getTextMaxLines(v: Any?): Int = textView(v)?.maxLines ?: -1

    fun setTextMinLines(v: Any?, minLines: Int): Boolean {
        val tv = textView(v) ?: return false
        tv.minLines = minLines
        return true
    }

    fun setTextSingleLine(v: Any?, singleLine: Boolean): Boolean {
        val tv = textView(v) ?: return false
        tv.setSingleLine(singleLine)
        return true
    }

    fun setTextAllCaps(v: Any?, allCaps: Boolean): Boolean {
        val tv = textView(v) ?: return false
        tv.setAllCaps(allCaps)
        return true
    }

    fun getTextLineCount(v: Any?): Int = textView(v)?.lineCount ?: -1

    fun setTextLetterSpacing(v: Any?, spacing: Double): Boolean {
        val tv = textView(v) ?: return false
        return runCatching {
            tv.letterSpacing = spacing.toFloat()
            true
        }.getOrDefault(false)
    }

    fun getTextLetterSpacing(v: Any?): Float =
        textView(v)?.let { runCatching { it.letterSpacing }.getOrDefault(-1f) } ?: -1f

    fun setTextLineSpacing(v: Any?, addPx: Double, mult: Double): Boolean {
        val tv = textView(v) ?: return false
        tv.setLineSpacing(addPx.toFloat(), mult.toFloat())
        return true
    }

    fun setTextUnderline(v: Any?, underline: Boolean): Boolean {
        val tv = textView(v) ?: return false
        // Paint.UNDERLINE_TEXT_FLAG = 0x08, STRIKE_THROUGH = 0x10
        var flags = tv.paintFlags
        flags = if (underline) flags or 0x08 else flags and 0x08.inv()
        tv.paintFlags = flags
        return true
    }

    fun setTextStrikeThrough(v: Any?, strike: Boolean): Boolean {
        val tv = textView(v) ?: return false
        var flags = tv.paintFlags
        flags = if (strike) flags or 0x10 else flags and 0x10.inv()
        tv.paintFlags = flags
        return true
    }

    // ===== EditText =====

    fun setEditSelection(v: Any?, start: Int, end: Int): Boolean {
        val et = v as? EditText ?: return false
        return runCatching {
            et.setSelection(start.coerceAtLeast(0), end.coerceAtLeast(0))
            true
        }.getOrDefault(false)
    }

    fun getEditSelectionStart(v: Any?): Int = (v as? EditText)?.selectionStart ?: -1
    fun getEditSelectionEnd(v: Any?): Int = (v as? EditText)?.selectionEnd ?: -1

    fun selectAllEditText(v: Any?): Boolean {
        val et = v as? EditText ?: return false
        et.selectAll()
        return true
    }

    fun setEditInputType(v: Any?, inputType: Int): Boolean {
        val et = v as? EditText ?: return false
        et.inputType = inputType
        return true
    }

    fun getEditInputType(v: Any?): Int = (v as? EditText)?.inputType ?: -1

    // ===== ImageView =====

    fun setImageFromFile(v: Any?, path: String): Boolean {
        val iv = v as? ImageView ?: return false
        val bmp = runCatching {
            android.graphics.BitmapFactory.decodeFile(path)
        }.getOrNull() ?: return false
        iv.setImageBitmap(bmp)
        return true
    }

    fun setImageScaleType(v: Any?, typeName: String): Boolean {
        val iv = v as? ImageView ?: return false
        val type = runCatching {
            ImageView.ScaleType.valueOf(typeName.trim().uppercase())
        }.getOrNull() ?: return false
        iv.scaleType = type
        return true
    }

    fun getImageScaleType(v: Any?): String =
        (v as? ImageView)?.scaleType?.name ?: ""

    fun setImageTintColor(v: Any?, color: Int): Boolean {
        val iv = v as? ImageView ?: return false
        iv.setColorFilter(color)
        return true
    }

    fun clearImageTint(v: Any?): Boolean {
        val iv = v as? ImageView ?: return false
        iv.clearColorFilter()
        return true
    }

    fun getImageIntrinsicSize(v: Any?): List<Int> {
        val d = (v as? ImageView)?.drawable ?: return listOf(0, 0)
        return listOf(d.intrinsicWidth, d.intrinsicHeight)
    }

    // ===== 背景 =====

    fun setViewBackgroundColorValue(v: Any?, color: Int): Boolean {
        val vw = view(v) ?: return false
        vw.setBackgroundColor(color)
        return true
    }

    fun setViewBackgroundHex(v: Any?, hex: String): Boolean {
        val vw = view(v) ?: return false
        val color = runCatching { Color.parseColor(hex) }.getOrNull() ?: return false
        vw.setBackgroundColor(color)
        return true
    }

    fun setViewCornerBackground(v: Any?, color: Int, radiusDp: Double): Boolean {
        val vw = view(v) ?: return false
        val drawable = GradientDrawable()
        drawable.shape = GradientDrawable.RECTANGLE
        drawable.setColor(color)
        drawable.cornerRadius = dp2px(vw, radiusDp).toFloat()
        vw.background = drawable
        return true
    }

    fun setViewStrokeBackground(
        v: Any?, bgColor: Int, radiusDp: Double, strokeWidthDp: Double, strokeColor: Int
    ): Boolean {
        val vw = view(v) ?: return false
        val drawable = GradientDrawable()
        drawable.shape = GradientDrawable.RECTANGLE
        drawable.setColor(bgColor)
        drawable.cornerRadius = dp2px(vw, radiusDp).toFloat()
        drawable.setStroke(dp2px(vw, strokeWidthDp), strokeColor)
        vw.background = drawable
        return true
    }

    fun setViewGradientBackground(
        v: Any?, startColor: Int, endColor: Int, radiusDp: Double
    ): Boolean {
        val vw = view(v) ?: return false
        val drawable = GradientDrawable(
        )
        drawable.setColors(intArrayOf(startColor, endColor))
        drawable.orientation = GradientDrawable.Orientation.LEFT_RIGHT
        drawable.cornerRadius = dp2px(vw, radiusDp).toFloat()
        vw.background = drawable
        return true
    }

    fun setViewCircleBackground(v: Any?, color: Int): Boolean {
        val vw = view(v) ?: return false
        val drawable = GradientDrawable()
        drawable.shape = GradientDrawable.OVAL
        drawable.setColor(color)
        vw.background = drawable
        return true
    }

    fun clearViewBackground(v: Any?): Boolean {
        val vw = view(v) ?: return false
        vw.background = null
        return true
    }

    // ===== 动画 =====

    fun animateViewAlpha(v: Any?, toAlpha: Double, durationMs: Long): Boolean {
        val vw = view(v) ?: return false
        runCatching {
            vw.animate().alpha(toAlpha.toFloat()).setDuration(durationMs).start()
        }
        return true
    }

    fun animateViewTranslation(v: Any?, toX: Double, toY: Double, durationMs: Long): Boolean {
        val vw = view(v) ?: return false
        runCatching {
            vw.animate().translationX(toX.toFloat()).translationY(toY.toFloat())
                .setDuration(durationMs).start()
        }
        return true
    }

    fun animateViewScale(v: Any?, toScaleX: Double, toScaleY: Double, durationMs: Long): Boolean {
        val vw = view(v) ?: return false
        runCatching {
            vw.animate().scaleX(toScaleX.toFloat()).scaleY(toScaleY.toFloat())
                .setDuration(durationMs).start()
        }
        return true
    }

    fun animateViewRotation(v: Any?, toDegrees: Double, durationMs: Long): Boolean {
        val vw = view(v) ?: return false
        runCatching {
            vw.animate().rotation(toDegrees.toFloat()).setDuration(durationMs).start()
        }
        return true
    }

    fun cancelViewAnimation(v: Any?): Boolean {
        val vw = view(v) ?: return false
        runCatching { vw.animate().cancel() }
        return true
    }

    // ===== 滚动 =====

    fun getViewScrollX(v: Any?): Int = view(v)?.scrollX ?: 0
    fun getViewScrollY(v: Any?): Int = view(v)?.scrollY ?: 0

    fun scrollViewTo(v: Any?, x: Int, y: Int): Boolean {
        val vw = view(v) ?: return false
        vw.scrollTo(x, y)
        return true
    }

    fun smoothScrollViewTo(v: Any?, x: Int, y: Int): Boolean {
        val sv = v as? ScrollView ?: return false
        sv.smoothScrollTo(x, y)
        return true
    }

    fun scrollViewToTop(v: Any?): Boolean {
        val sv = v as? ScrollView ?: return false
        sv.fullScroll(View.FOCUS_UP)
        return true
    }

    fun scrollViewToBottom(v: Any?): Boolean {
        val sv = v as? ScrollView ?: return false
        sv.fullScroll(View.FOCUS_DOWN)
        return true
    }

    // ===== 反射型通用控件(CompoundButton / ProgressBar) =====

    fun isViewChecked(v: Any?): Boolean {
        val vw = view(v) ?: return false
        return runCatching {
            val m = Reflect.allMethods(vw.javaClass).firstOrNull {
                it.name == "isChecked" && it.parameterCount == 0
            } ?: return false
            m.invoke(vw) as? Boolean ?: false
        }.getOrDefault(false)
    }

    fun setViewChecked(v: Any?, checked: Boolean): Boolean {
        val vw = view(v) ?: return false
        return runCatching {
            val m = Reflect.allMethods(vw.javaClass).firstOrNull {
                it.name == "setChecked" && it.parameterCount == 1 &&
                    (it.parameterTypes[0] == Boolean::class.javaPrimitiveType ||
                        it.parameterTypes[0] == Boolean::class.java)
            } ?: return false
            m.invoke(vw, checked)
            true
        }.getOrDefault(false)
    }

    fun getViewProgress(v: Any?): Int {
        val vw = view(v) ?: return -1
        return runCatching {
            val m = Reflect.allMethods(vw.javaClass).firstOrNull {
                it.name == "getProgress" && it.parameterCount == 0
            } ?: return -1
            (m.invoke(vw) as? Number)?.toInt() ?: -1
        }.getOrDefault(-1)
    }

    fun setViewProgress(v: Any?, progress: Int): Boolean {
        val vw = view(v) ?: return false
        return runCatching {
            val m = Reflect.allMethods(vw.javaClass).firstOrNull {
                it.name == "setProgress" && it.parameterCount == 1 &&
                    it.parameterTypes[0] == Int::class.javaPrimitiveType
            } ?: return false
            m.invoke(vw, progress)
            true
        }.getOrDefault(false)
    }

    fun getViewMaxProgress(v: Any?): Int {
        val vw = view(v) ?: return -1
        return runCatching {
            val m = Reflect.allMethods(vw.javaClass).firstOrNull {
                it.name == "getMax" && it.parameterCount == 0
            } ?: return -1
            (m.invoke(vw) as? Number)?.toInt() ?: -1
        }.getOrDefault(-1)
    }

    // ===== 截图 =====

    /** 把一个 View 画到位图存 PNG;View 没尺寸时先量一次。成功返 true。 */
    fun viewToImageFile(v: Any?, path: String): Boolean {
        val vw = view(v) ?: return false
        // bitmap 提到外层:draw/写盘抛异常时也要回收,不能只在成功路径 recycle
        var bitmap: Bitmap? = null
        val ok = runCatching {
            var w = vw.width
            var h = vw.height
            if (w <= 0 || h <= 0) {
                vw.measure(
                    View.MeasureSpec.makeMeasureSpec(0, View.MeasureSpec.UNSPECIFIED),
                    View.MeasureSpec.makeMeasureSpec(0, View.MeasureSpec.UNSPECIFIED)
                )
                w = vw.measuredWidth
                h = vw.measuredHeight
                if (w <= 0 || h <= 0) return false
                vw.layout(0, 0, w, h)
            }
            val bmp = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
            bitmap = bmp
            val canvas = Canvas(bmp)
            vw.draw(canvas)
            val file = File(path)
            file.parentFile?.mkdirs()
            FileOutputStream(file).use { out ->
                bmp.compress(Bitmap.CompressFormat.PNG, 100, out)
            }
            true
        }.getOrElse {
            Logger.w("WeChatUiTools: viewToImageFile 失败: $it")
            false
        }
        bitmap?.recycle()
        return ok
    }

    fun activityToImageFile(activity: Any?, path: String): Boolean {
        val act = activity as? Activity ?: return false
        val decor = runCatching { act.window?.decorView }.getOrNull() ?: return false
        return viewToImageFile(decor, path)
    }

    // ===== 屏幕 / 窗口 =====

    fun getStatusBarHeightPx(v: Any?): Int {
        val res = view(v)?.resources
            ?: runCatching { DexResolver.hostApp()?.resources }.getOrNull()
            ?: return 0
        val id = res.getIdentifier("status_bar_height", "dimen", "android")
        return if (id > 0) runCatching { res.getDimensionPixelSize(id) }.getOrDefault(0) else 0
    }

    fun getNavigationBarHeightPx(v: Any?): Int {
        val res = view(v)?.resources
            ?: runCatching { DexResolver.hostApp()?.resources }.getOrNull()
            ?: return 0
        val id = res.getIdentifier("navigation_bar_height", "dimen", "android")
        return if (id > 0) runCatching { res.getDimensionPixelSize(id) }.getOrDefault(0) else 0
    }

    fun getScreenWidthDp(v: Any?): Int {
        val cfg = view(v)?.resources?.configuration
            ?: runCatching { DexResolver.hostApp()?.resources?.configuration }.getOrNull()
        return cfg?.screenWidthDp ?: 0
    }

    fun getScreenHeightDp(v: Any?): Int {
        val cfg = view(v)?.resources?.configuration
            ?: runCatching { DexResolver.hostApp()?.resources?.configuration }.getOrNull()
        return cfg?.screenHeightDp ?: 0
    }

    fun getScreenOrientationName(v: Any?): String {
        val cfg = view(v)?.resources?.configuration
            ?: runCatching { DexResolver.hostApp()?.resources?.configuration }.getOrNull()
        return when (cfg?.orientation) {
            android.content.res.Configuration.ORIENTATION_PORTRAIT -> "portrait"
            android.content.res.Configuration.ORIENTATION_LANDSCAPE -> "landscape"
            else -> "undefined"
        }
    }

    private fun activityOf(a: Any?): Activity? = a as? Activity

    fun getWindowBrightnessValue(activity: Any?): Float {
        val act = activityOf(activity) ?: return -1f
        return runCatching { act.window.attributes.screenBrightness }.getOrDefault(-1f)
    }

    fun setWindowBrightnessValue(activity: Any?, brightness: Double): Boolean {
        val act = activityOf(activity) ?: return false
        return runCatching {
            val attrs = act.window.attributes
            attrs.screenBrightness = brightness.toFloat().coerceIn(0f, 1f)
            act.window.attributes = attrs
            true
        }.getOrDefault(false)
    }

    fun setKeepScreenOn(activity: Any?, on: Boolean): Boolean {
        val act = activityOf(activity) ?: return false
        return runCatching {
            if (on) {
                act.window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
            } else {
                act.window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
            }
            true
        }.getOrDefault(false)
    }

    fun setStatusBarColorValue(activity: Any?, color: Int): Boolean {
        val act = activityOf(activity) ?: return false
        return runCatching {
            act.window.statusBarColor = color
            true
        }.getOrDefault(false)
    }

    fun setNavigationBarColorValue(activity: Any?, color: Int): Boolean {
        val act = activityOf(activity) ?: return false
        return runCatching {
            act.window.navigationBarColor = color
            true
        }.getOrDefault(false)
    }

    fun setActivityTitleText(activity: Any?, title: String): Boolean {
        val act = activityOf(activity) ?: return false
        act.title = title
        return true
    }

    fun finishActivity(activity: Any?): Boolean {
        val act = activityOf(activity) ?: return false
        return runCatching {
            act.finish()
            true
        }.getOrDefault(false)
    }

    fun isKeyboardVisible(activity: Any?): Boolean {
        val act = activityOf(activity) ?: return false
        val decor = runCatching { act.window.decorView }.getOrNull() ?: return false
        val rect = Rect()
        val visible = runCatching { decor.getGlobalVisibleRect(rect, null) }
            .getOrDefault(false)
        if (!visible || decor.height <= 0) return false
        return rect.height() < decor.height * 0.85
    }

    fun getFocusedView(activity: Any?): View? =
        activityOf(activity)?.let { runCatching { it.currentFocus }.getOrNull() }

    fun getFocusedViewText(activity: Any?): String =
        (getFocusedView(activity) as? TextView)?.text?.toString() ?: ""

    fun getFocusedViewClassName(activity: Any?): String =
        getFocusedView(activity)?.javaClass?.name ?: ""

    fun getRealScreenSize(): List<Int> {
        val wm = runCatching {
            DexResolver.hostApp()
                ?.getSystemService(android.content.Context.WINDOW_SERVICE)
                as? android.view.WindowManager
        }.getOrNull() ?: return listOf(0, 0)
        val display = runCatching { wm.defaultDisplay }.getOrNull() ?: return listOf(0, 0)
        val point = Point()
        runCatching { display.getRealSize(point) }
        return listOf(point.x, point.y)
    }

    fun getScreenRefreshRate(): Float {
        val wm = runCatching {
            DexResolver.hostApp()
                ?.getSystemService(android.content.Context.WINDOW_SERVICE)
                as? android.view.WindowManager
        }.getOrNull() ?: return 0f
        val display = runCatching { wm.defaultDisplay }.getOrNull() ?: return 0f
        return runCatching { display.refreshRate }.getOrDefault(0f)
    }

    // ===== 第十四批:属性读写补缺(getter/setter 成对) =====

    fun getViewRight(v: Any?): Int = view(v)?.right ?: 0

    fun getViewBottom(v: Any?): Int = view(v)?.bottom ?: 0

    fun getViewPivotX(v: Any?): Float = view(v)?.pivotX ?: 0f

    fun getViewPivotY(v: Any?): Float = view(v)?.pivotY ?: 0f

    fun setViewPivot(v: Any?, x: Float, y: Float): Boolean {
        val vw = view(v) ?: return false
        return runCatching { vw.pivotX = x; vw.pivotY = y; true }.getOrDefault(false)
    }

    fun getViewTranslationX(v: Any?): Float = view(v)?.translationX ?: 0f

    fun getViewTranslationY(v: Any?): Float = view(v)?.translationY ?: 0f

    fun getViewScaleX(v: Any?): Float = view(v)?.scaleX ?: 1f

    fun getViewScaleY(v: Any?): Float = view(v)?.scaleY ?: 1f

    fun getViewRotationXValue(v: Any?): Float = view(v)?.rotationX ?: 0f

    fun setViewRotationXValue(v: Any?, deg: Float): Boolean {
        val vw = view(v) ?: return false
        return runCatching { vw.rotationX = deg; true }.getOrDefault(false)
    }

    fun getViewRotationYValue(v: Any?): Float = view(v)?.rotationY ?: 0f

    fun setViewRotationYValue(v: Any?, deg: Float): Boolean {
        val vw = view(v) ?: return false
        return runCatching { vw.rotationY = deg; true }.getOrDefault(false)
    }

    fun getViewElevationPx(v: Any?): Float = view(v)?.elevation ?: 0f

    fun isViewClickable(v: Any?): Boolean = view(v)?.isClickable ?: false

    fun isViewLongClickable(v: Any?): Boolean = view(v)?.isLongClickable ?: false

    fun setViewLongClickable(v: Any?, value: Boolean): Boolean {
        val vw = view(v) ?: return false
        return runCatching { vw.isLongClickable = value; true }.getOrDefault(false)
    }

    fun getHintTextColor(v: Any?): Int = textView(v)?.currentHintTextColor ?: 0

    fun setHintTextColor(v: Any?, color: Int): Boolean {
        val tv = textView(v) ?: return false
        return runCatching { tv.setHintTextColor(color); true }.getOrDefault(false)
    }

    private fun progressBar(v: Any?): android.widget.ProgressBar? =
        v as? android.widget.ProgressBar

    fun setProgressIndeterminate(v: Any?, value: Boolean): Boolean {
        val pb = progressBar(v) ?: return false
        return runCatching { pb.isIndeterminate = value; true }.getOrDefault(false)
    }

    fun isProgressIndeterminate(v: Any?): Boolean = progressBar(v)?.isIndeterminate ?: false

    fun setProgressMaxValue(v: Any?, max: Int): Boolean {
        val pb = progressBar(v) ?: return false
        return runCatching { pb.max = max; true }.getOrDefault(false)
    }

    fun getSecondaryProgress(v: Any?): Int = progressBar(v)?.secondaryProgress ?: 0

    fun setSecondaryProgress(v: Any?, value: Int): Boolean {
        val pb = progressBar(v) ?: return false
        return runCatching { pb.secondaryProgress = value; true }.getOrDefault(false)
    }

    fun getImageAlphaValue(v: Any?): Int = (v as? ImageView)?.imageAlpha ?: -1

    fun setImageAlphaValue(v: Any?, alpha: Int): Boolean {
        val iv = v as? ImageView ?: return false
        return runCatching { iv.imageAlpha = alpha; true }.getOrDefault(false)
    }

    /** 直接子 View 列表(只读遍历用)。 */
    fun getChildViews(v: Any?): List<View> {
        val g = group(v) ?: return emptyList()
        val out = ArrayList<View>()
        for (i in 0 until g.childCount) g.getChildAt(i)?.let { out.add(it) }
        return out
    }

    /** 子树里文本等于 text 的全部 TextView(复数版 findViewByText)。 */
    fun findViewsByText(root: Any?, text: String): List<View> {
        val start = view(root) ?: return emptyList()
        val out = ArrayList<View>()
        fun walk(vw: View) {
            if (vw is TextView && vw.text?.toString() == text) out.add(vw)
            if (vw is ViewGroup) {
                for (i in 0 until vw.childCount) vw.getChildAt(i)?.let { walk(it) }
            }
        }
        walk(start)
        return out
    }

    fun getActivityTitleText(activity: Any?): String =
        activityOf(activity)?.title?.toString() ?: ""

    fun isActivityFinishingState(activity: Any?): Boolean =
        activityOf(activity)?.isFinishing ?: false

    fun isActivityDestroyedState(activity: Any?): Boolean =
        activityOf(activity)?.isDestroyed ?: false

    fun getTextScaleXValue(v: Any?): Float = textView(v)?.textScaleX ?: 1f

    fun setTextScaleXValue(v: Any?, scale: Float): Boolean {
        val tv = textView(v) ?: return false
        return runCatching { tv.textScaleX = scale; true }.getOrDefault(false)
    }

    fun getTextLineSpacingMult(v: Any?): Float = textView(v)?.lineSpacingMultiplier ?: 1f

    fun getEditImeOptions(v: Any?): Int = (v as? EditText)?.imeOptions ?: 0

    fun setEditImeOptions(v: Any?, options: Int): Boolean {
        val et = v as? EditText ?: return false
        return runCatching { et.imeOptions = options; true }.getOrDefault(false)
    }
}
