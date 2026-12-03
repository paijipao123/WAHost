package simple.hook.webox.core

import android.app.Activity
import android.app.AlertDialog
import android.app.Dialog
import android.content.Context
import android.content.Intent
import android.content.res.ColorStateList
import android.content.res.Configuration
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.ColorFilter
import android.graphics.Paint
import android.graphics.PixelFormat
import android.graphics.Typeface
import android.graphics.drawable.ColorDrawable
import android.graphics.drawable.Drawable
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.StateListDrawable
import android.net.Uri
import android.os.Handler
import android.os.Looper
import android.provider.OpenableColumns
import android.text.TextUtils
import android.util.TypedValue
import android.view.Gravity
import android.view.Menu
import android.view.MenuItem
import android.view.View
import android.view.ViewGroup
import android.widget.AbsListView
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.ListView
import android.widget.ScrollView
import android.widget.Switch
import android.widget.TextView
import android.widget.Toast
import de.robv.android.xposed.XC_MethodHook
import de.robv.android.xposed.XposedBridge
import de.robv.android.xposed.XposedHelpers
import simple.hook.webox.plugin.PluginEntry
import simple.hook.webox.plugin.PluginHost
import simple.hook.webox.plugin.PluginInfo
import simple.hook.webox.plugin.PluginScanner
import java.io.File
import java.util.UUID
import java.util.zip.ZipInputStream

/**
 * 微信设置页注入:在新版设置页(MainSettingsUI)标题栏菜单加「WeBox 插件管理」,
 * 打开宿主的插件管理弹窗(与微信同进程,启停立即生效,可直接触发插件 openSettings)。
 *
 * 类名 com.tencent.mm.plugin.setting.ui.setting_new.MainSettingsUI /
 * com.tencent.mm.ui.MMActivity 在 8.0.76 已核实不混淆。
 */
object SettingsInjector {

    private const val MENU_ID = 0x5A5A21
    private const val REQUEST_IMPORT_PLUGIN = 0x5A5A22
    private const val TITLE = "WeBox 插件管理"
    private const val CLS_MAIN_SETTINGS_UI =
        "com.tencent.mm.plugin.setting.ui.setting_new.MainSettingsUI"
    private const val CLS_MM_ACTIVITY = "com.tencent.mm.ui.MMActivity"

    private val bound = java.util.concurrent.atomic.AtomicBoolean(false)

    fun hook(classLoader: ClassLoader) {
        if (!bound.compareAndSet(false, true)) return
        // 插件整页打开通道:插件经 openMyPage() 跳自己的整页时,
        // PluginHost 转到这里(需要 Activity 锚点 + 扫描条目)。
        PluginHost.pageOpener = { id ->
            val activity = PluginHost.resolveTopActivity()
            if (activity == null) {
                Logger.w("SettingsInjector: openMyPage 无可用 Activity id=$id")
                false
            } else {
                val target = PluginScanner.scan()
                    .firstOrNull { it.id == id && it.hasPageMethod }
                if (target == null) {
                    Logger.w("SettingsInjector: openMyPage 未找到整页插件 id=$id")
                    false
                } else {
                    showPluginPage(activity, target)
                }
            }
        }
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
            // 兜底入口:部分机型/微信构建里设置页标题栏不渲染选项菜单的「⋯」,
            // 菜单项加了也看不见。改把入口做成设置列表里的一行(原生样式),
            // 点开即管理弹窗。菜单钩子保留,两边谁能用谁用。
            XposedBridge.hookAllMethods(clsMMActivity, "onResume", object : XC_MethodHook() {
                override fun afterHookedMethod(param: MethodHookParam) {
                    try {
                        val activity = param.thisObject as? Activity ?: return
                        if (activity.javaClass.name != CLS_MAIN_SETTINGS_UI) return
                        val decor = activity.window?.decorView ?: return
                        decor.post { injectSettingsEntry(activity) }
                        decor.postDelayed({ injectSettingsEntry(activity) }, 600)
                    } catch (_: Throwable) {}
                }
            })

            Logger.i("SettingsInjector: 已挂载")
        }.onFailure { Logger.w("SettingsInjector: 挂载失败: $it") }
    }

    private const val ENTRY_TAG = "webox_settings_entry"

    /**
     * 入口做成设置页原生列表里的一行(跟「个人资料」同款:行底色、左标题、右 ›):
     * 先找设置页的 ListView,找到就 addFooterView 拼进列表末尾,跟列表一起滚;
     * 找不到(如 RecyclerView)退回内容区底部固定一条同款式的行。重复调用只保留一条。
     */
    private fun injectSettingsEntry(activity: Activity) {
        runCatching {
            val content = activity.findViewById<ViewGroup>(android.R.id.content) ?: return
            // RecyclerView 路线优先:先前版本先查 tag,兜底条一旦先挂上,
            // 第二次调用就被 tag 挡住,永远轮不到 RV 路线。
            val rvFirst = findRecyclerView(content)
            if (rvFirst != null && wrapRecyclerEntry(activity, rvFirst)) {
                content.findViewWithTag<View>(ENTRY_TAG)?.let { v ->
                    if (v.parent == content) content.removeView(v)
                }
                return
            }
            val list = findListView(content)
            if (list != null) {
                if (list.findViewWithTag<View>(ENTRY_TAG) != null) return
                val row = buildEntryRow(activity)
                row.layoutParams = AbsListView.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, dp(activity, 56))
                list.addFooterView(row)
                Logger.i("SettingsInjector: 入口行已拼入设置列表(footer)")
                return
            }
            if (content.findViewWithTag<View>(ENTRY_TAG) != null) return
            val night = isNightMode(activity)
            val bar = LinearLayout(activity).apply {
                tag = ENTRY_TAG
                orientation = LinearLayout.VERTICAL
                setBackgroundColor(if (night) Color.rgb(25, 25, 25) else Color.WHITE)
                val divider = View(activity).apply {
                    setBackgroundColor(if (night) Color.rgb(45, 45, 45) else Color.rgb(230, 230, 230))
                }
                addView(divider, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 1))
                addView(buildEntryRow(activity), LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, dp(activity, 55)))
            }
            val lp = FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT,
                Gravity.BOTTOM)
            content.addView(bar, lp)
            Logger.i("SettingsInjector: 入口行已注入(底部固定,${findViewTypes(content)})")
        }.onFailure { Logger.w("SettingsInjector: 入口行注入失败: $it") }
    }

    /** 原生设置项样式的一行:行底色、左 16sp 标题、右侧灰色 ›,点击打开管理弹窗。 */
    private fun buildEntryRow(activity: Activity): LinearLayout {
        val ctx = activity
        val night = isNightMode(ctx)
        return LinearLayout(ctx).apply {
            tag = ENTRY_TAG
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setBackgroundColor(if (night) Color.rgb(25, 25, 25) else Color.WHITE)
            setPadding(dp(ctx, 16), 0, dp(ctx, 16), 0)
            val label = TextView(ctx).apply {
                text = TITLE
                textSize = 16f
                // 文字必须自己垂直居中:TextView 高 MATCH_PARENT 时默认靠上
                // 绘制,看着就跟原生行错位(用户实测吐槽"不是居中的很突兀")
                gravity = Gravity.CENTER_VERTICAL
                setTextColor(if (night) Color.rgb(235, 235, 235) else Color.rgb(25, 25, 25))
            }
            addView(label, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.MATCH_PARENT, 1f))
            // 箭头自己画:文字字符「›」的字形跟微信原生箭头对不上,是违和感的大头
            val arrow = object : View(ctx) {
                override fun onDraw(canvas: android.graphics.Canvas) {
                    val paint = android.graphics.Paint(
                        android.graphics.Paint.ANTI_ALIAS_FLAG).apply {
                        color = if (night) Color.rgb(110, 110, 110)
                            else Color.rgb(185, 185, 185)
                        style = android.graphics.Paint.Style.STROKE
                        strokeWidth = dp(ctx, 2).toFloat()
                        strokeCap = android.graphics.Paint.Cap.ROUND
                    }
                    val w = width.toFloat()
                    val h = height.toFloat()
                    val path = android.graphics.Path().apply {
                        moveTo(w * 0.32f, h * 0.30f)
                        lineTo(w * 0.64f, h * 0.50f)
                        lineTo(w * 0.32f, h * 0.70f)
                    }
                    canvas.drawPath(path, paint)
                }
            }
            addView(arrow, LinearLayout.LayoutParams(dp(ctx, 12), dp(ctx, 20)))
            setOnClickListener { showPluginManager(activity) }
        }
    }

    private fun findListView(root: View): ListView? {
        if (root is ListView) return root
        if (root is ViewGroup) {
            for (i in 0 until root.childCount) {
                findListView(root.getChildAt(i))?.let { return it }
            }
        }
        return null
    }

    /** 按类名/父类名找 RecyclerView(不直接引用类,免得跟微信自带的那份撞类)。 */
    private fun findRecyclerView(root: View): View? {
        var cls: Class<*>? = root.javaClass
        while (cls != null) {
            if (cls.name == "androidx.recyclerview.widget.RecyclerView") return root
            cls = cls.superclass
        }
        if (root is ViewGroup) {
            for (i in 0 until root.childCount) {
                findRecyclerView(root.getChildAt(i))?.let { return it }
            }
        }
        return null
    }

    // ---- RecyclerView 设置页:hook 适配器计数/建行,把入口塞成真正的最后一行 ----
    // 不能用类型化包装适配器:模块与微信各有一份 androidx 类,强转必崩
    // (2026-12-03 真机日志 ClassCastException: pa4.g cannot be cast to Adapter)。
    // 改走全反射 hook:只认被标记的那个适配器实例,其余实例原样放行。

    private const val ENTRY_VIEW_TYPE = 0x5A5A21

    /** 入口在数据列表里的位置:第 0 项是搜索框,入口紧贴它下面(用户定的)。 */
    private const val ENTRY_POS = 1

    private val wrappedRvAdapters: MutableSet<Any> =
        java.util.Collections.newSetFromMap(java.util.WeakHashMap())

    /** 已见过真实数据的适配器:数据没到(raw=0)时不 +1,否则入口行会
     * 顶掉第 0 行的位置,借 holder 时借到入口类型自己,无限递归爆栈
     * (v29 真机 StackOverflow 实锤)。 */
    private val armedRvAdapters: MutableSet<Any> =
        java.util.Collections.newSetFromMap(java.util.WeakHashMap())

    /** 借建 holder 期间的重入闸:闸内 onCreateViewHolder 一律放行原实现。 */
    private val buildingFakeHolder = ThreadLocal<Boolean>()

    /** 数据模式(v38):占位项已插进设置数据的共享存储。v33-v37 教训:
     * getData() 背后是全进程共享的一份数据,每个设置页适配器都从它取数,
     * 所以占位项只需插一次(靠"第 1 项与第 0 项全字段相同"认克隆),
     * 绝不能逐适配器/逐计数反复补插,更不能用 notifyItemInserted——
     * 异步绑定适配器撞上结构通知会绑出重复行甚至整表空白。 */
    @Volatile
    private var dataModeActive = false

    /** 已挂钩但数据还没到(首次 getData 为空)的适配器:等计数变正时再插。 */
    private val pendingDataAdapters: MutableSet<Any> =
        java.util.Collections.newSetFromMap(java.util.WeakHashMap())

    @Volatile
    private var rvHookedClass: Class<*>? = null

    @Volatile
    private var settingsActivityRef: java.lang.ref.WeakReference<Activity>? = null

    @Volatile
    private var settingsRvRef: java.lang.ref.WeakReference<View>? = null

    /** 标记设置页 RecyclerView 的适配器并给它装计数/建行钩子。已标记则直接返回 true。 */
    private fun wrapRecyclerEntry(activity: Activity, rv: View): Boolean {
        val adapter = runCatching {
            rv.javaClass.getMethod("getAdapter").invoke(rv)
        }.getOrNull() ?: return false
        settingsActivityRef = java.lang.ref.WeakReference(activity)
        settingsRvRef = java.lang.ref.WeakReference(rv)
        if (!wrappedRvAdapters.add(adapter)) return true
        // 诊断:把设置页整棵视图树和适配器继承链打出来,别再靠猜结构。
        runCatching {
            val chain = StringBuilder()
            var cc: Class<*>? = adapter.javaClass
            while (cc != null && chain.length < 300) {
                if (chain.isNotEmpty()) chain.append(" <- ")
                chain.append(cc.name)
                cc = cc.superclass
            }
            Logger.i("SettingsInjector: 适配器继承链 $chain")
            val tree = StringBuilder()
            val root = activity.findViewById<ViewGroup>(android.R.id.content)
            if (root != null) dumpViewTree(root, 0, tree, intArrayOf(0))
            Logger.i("SettingsInjector: 设置页视图树\n$tree")
        }
        installRvAdapterHooks(adapter.javaClass)
        runCatching { dumpAdapterProbe(adapter) }
            .onFailure { Logger.w("SettingsInjector: 探针 dump 失败: $it") }
        // v33/v34 数据模式:探针实锤 WxRecyclerAdapter 有 getData()——把
        // 占位项直接插进数据列表第 0 位,入口就是真正的第一行;数据还没到
        // 就登记待插(计数变正时补),列表不可写才退尾插。
        val wasActive = dataModeActive
        val data = runCatching { callGetData(adapter) }.getOrNull()
        when {
            data is MutableList<*> && data.isEmpty() -> {
                pendingDataAdapters.add(adapter)
                Logger.i("SettingsInjector: 数据模式待插(数据未到)")
            }
            data is MutableList<*> -> {
                val ok = runCatching { ensureStoreDummy(adapter) }.getOrDefault(false)
                Logger.i("SettingsInjector: 数据模式顶插=${if (ok) "已启用" else "不可用,退尾插"}")
            }
            else -> Logger.i("SettingsInjector: 数据模式不可用(getData 非可写列表),退尾插")
        }
        if (!dataModeActive) {
            // 尾插模式:计数 +1 靠整表刷新生效(v30 已验证)
            runCatching { adapter.javaClass.getMethod("notifyDataSetChanged").invoke(adapter) }
        } else if (!wasActive && (rv as? ViewGroup)?.childCount ?: 0 > 0) {
            // 占位项刚插进已画出的页面:整表刷新一次让它显形
            notifySettingsChanged(adapter)
        }
        Logger.i("SettingsInjector: 入口行已挂入设置列表(RecyclerView 钩子 ${adapter.javaClass.name})")
        return true
    }

    /**
     * 数据模式插入占位项后整表刷新一次(投递到 RV 队列,避开布局计算中
     * 调用 notify)。只在列表已经画出来时才需要;还没布局的页面第一次
     * 读到的就是带占位项的数据,不用通知也不会乱序。
     */
    private fun notifySettingsChanged(adapter: Any) {
        val rv = settingsRvRef?.get()
        val task = Runnable {
            runCatching { adapter.javaClass.getMethod("notifyDataSetChanged").invoke(adapter) }
        }
        if (rv != null) rv.post(task) else task.run()
    }

    /**
     * 全量探针(用户提的"进去一次性获取"):把设置适配器的继承链方法表、
     * 数据列表(字段名/大小/每项的类与浅层字段)一次 dump 全。顶插翻车后
     * 靠它摸清 bind 到底按什么取数据,不再逐版猜。
     */
    private fun dumpAdapterProbe(adapter: Any) {
        val sb = StringBuilder("SettingsInjector: 探针-适配器结构\n")
        var cls: Class<*>? = adapter.javaClass
        while (cls != null && cls.name != "java.lang.Object") {
            val c: Class<*> = cls
            val methods = c.declaredMethods.joinToString(",") { it.name }
            sb.append("类 ").append(c.name).append(" 方法: ")
                .append(methods.take(600)).append("\n")
            cls = c.superclass
        }
        Logger.i(sb.toString())
        dumpListFields(adapter, "适配器", 0)
    }

    private fun dumpListFields(obj: Any, label: String, depth: Int) {
        var cls: Class<*>? = obj.javaClass
        while (cls != null && cls.name != "java.lang.Object") {
            val c: Class<*> = cls
            for (f in c.declaredFields) {
                val v = runCatching {
                    f.isAccessible = true
                    f.get(obj)
                }.getOrNull() ?: continue
                if (v is List<*> && v.size in 1..300) {
                    Logger.i("SettingsInjector: 探针-$label 数据字段 ${c.simpleName}.${f.name} size=${v.size}")
                    v.take(30).forEachIndexed { idx, item ->
                        if (item == null) {
                            Logger.i("SettingsInjector: 探针-数据[$idx] null")
                        } else {
                            Logger.i("SettingsInjector: 探针-数据[$idx] ${item.javaClass.name} ${shallowFields(item)}")
                        }
                    }
                } else if (depth == 0 && v !== obj &&
                    (v.javaClass.name.contains("dapter") || v.javaClass.name.contains("ecycler"))) {
                    Logger.i("SettingsInjector: 探针-$label 内嵌对象 ${c.simpleName}.${f.name} = ${v.javaClass.name}")
                    dumpListFields(v, "内嵌", 1)
                }
            }
            cls = c.superclass
        }
    }

    /** 浅层字段摘要:只打 String/数值/布尔,字符串截 40 字。 */
    private fun shallowFields(item: Any): String {
        val parts = ArrayList<String>()
        var cls: Class<*>? = item.javaClass
        var budget = 14
        while (cls != null && cls.name != "java.lang.Object" && budget > 0) {
            val c: Class<*> = cls
            for (f in c.declaredFields) {
                if (budget <= 0) break
                val v = runCatching {
                    f.isAccessible = true
                    f.get(item)
                }.getOrNull() ?: continue
                when (v) {
                    is String -> if (v.isNotEmpty()) {
                        parts.add("${f.name}=${v.take(40)}"); budget--
                    }
                    is Number, is Boolean -> {
                        parts.add("${f.name}=$v"); budget--
                    }
                }
            }
            cls = c.superclass
        }
        return parts.joinToString(" ")
    }

    /** 诊断:每个钩子名在被标记实例上首次命中时打一行,之后闭嘴。 */
    private val diagFired: MutableSet<String> =
        java.util.Collections.synchronizedSet(HashSet())

    private fun diagFire(name: String, detail: String) {
        if (diagFired.add(name)) Logger.i("SettingsInjector: 钩子命中 $name $detail")
    }

    private fun installRvAdapterHooks(adapterClass: Class<*>) {
        if (rvHookedClass == adapterClass) return
        rvHookedClass = adapterClass
        val cb = object : XC_MethodHook() {
            override fun beforeHookedMethod(param: MethodHookParam) {
                runCatching {
                    val self = param.thisObject ?: return
                    if (!wrappedRvAdapters.contains(self)) return
                    when (param.method.name) {
                        "getItemViewType" -> {
                            val pos = param.args[0] as Int
                            if (dataModeActive) {
                                // 数据模式:第 0 位是占位项,给它入口类型;
                                // 其余位置原样放行——数据本身已对齐,不改参数。
                                if (pos == ENTRY_POS) param.result = ENTRY_VIEW_TYPE
                            } else {
                                val hookedCount =
                                    XposedHelpers.callMethod(self, "getItemCount") as Int
                                diagFire("getItemViewType", "pos=$pos count=$hookedCount")
                                if (pos == hookedCount - 1) param.result = ENTRY_VIEW_TYPE
                            }
                        }
                        "getItemId" -> {
                            if (dataModeActive &&
                                (param.args[0] as Int) == ENTRY_POS) {
                                param.result = -0x5A5A21L
                            }
                        }
                        "onCreateViewHolder" -> {
                            diagFire("onCreateViewHolder", "type=${param.args[1]}")
                            if (param.args[1] as Int == ENTRY_VIEW_TYPE &&
                                buildingFakeHolder.get() != true) {
                                param.result = buildFakeHolder(param)
                            }
                        }
                        "onBindViewHolder" -> {
                            val pos = param.args[1] as Int
                            if (dataModeActive) {
                                if (pos == ENTRY_POS) param.result = null
                            } else {
                                val hookedCount =
                                    XposedHelpers.callMethod(self, "getItemCount") as Int
                                diagFire("onBindViewHolder", "pos=$pos count=$hookedCount")
                                if (pos == hookedCount - 1) param.result = null
                            }
                        }
                    }
                }
            }
            override fun afterHookedMethod(param: MethodHookParam) {
                runCatching {
                    val self = param.thisObject ?: return
                    if (!wrappedRvAdapters.contains(self)) return
                    if (param.method.name == "getItemCount") {
                        val raw = param.result as Int
                        diagFire("getItemCount", "raw=$raw")
                        if (dataModeActive) {
                            // 数据模式:计数已含占位项,不 +1,不做任何维护
                            // (反复补插/结构通知就是 v33/v37 乱掉的根源)。
                            Unit
                        } else if (pendingDataAdapters.contains(self) && raw > 0) {
                            // 数据到了:此刻补插顶插;成功就转数据模式,
                            // 本次计数先按原样(下一轮布局自然含占位项)。
                            pendingDataAdapters.remove(self)
                            val ok = runCatching { ensureStoreDummy(self) }.getOrDefault(false)
                            Logger.i("SettingsInjector: 待插适配器补插=${if (ok) "成功" else "失败,退尾插"}")
                            if (ok) {
                                notifySettingsChanged(self)
                            } else {
                                armedRvAdapters.add(self)
                                param.result = raw + 1
                            }
                        } else {
                            if (raw > 0) armedRvAdapters.add(self)
                            if (armedRvAdapters.contains(self)) param.result = raw + 1
                        }
                    }
                }
            }
        }
        // hookAllMethods 只挂本类声明的方法;微信的适配器常把 getItemCount 等
        // 放在基类里,本类挂不到就是静默 0 个(v28 真机就是这么哑火的)。
        // 沿继承链往上找声明类再挂,命中数打进日志,不再靠猜。
        for (name in listOf("getItemCount", "getItemViewType", "getItemId", "onCreateViewHolder", "onBindViewHolder")) {
            var hooked = 0
            var cls: Class<*>? = adapterClass
            while (cls != null && hooked == 0) {
                val c: Class<*> = cls
                hooked = runCatching { XposedBridge.hookAllMethods(c, name, cb).size }
                    .getOrDefault(0)
                if (hooked > 0) {
                    Logger.i("SettingsInjector: 钩子 $name 挂在 ${c.name} x$hooked")
                }
                cls = c.superclass
            }
            if (hooked == 0) {
                Logger.w("SettingsInjector: 钩子 $name 在 ${adapterClass.name} 继承链上没找到声明")
            }
        }
    }

    /** 反射调适配器的 getData()(WxRecyclerAdapter 声明,探针实锤)。 */
    private fun callGetData(adapter: Any): Any? {
        runCatching { return XposedHelpers.callMethod(adapter, "getData") }
        var cls: Class<*>? = adapter.javaClass
        while (cls != null) {
            val c: Class<*> = cls
            val m = runCatching { c.getDeclaredMethod("getData") }.getOrNull()
            if (m != null) {
                return runCatching {
                    m.isAccessible = true
                    m.invoke(adapter)
                }.getOrNull()
            }
            cls = c.superclass
        }
        return null
    }

    /** 无构造克隆一个数据项(Unsafe 分配 + 全字段浅拷贝),当占位项用。 */
    private fun cloneItem(item: Any): Any? = runCatching {
        val unsafeClass = Class.forName("sun.misc.Unsafe")
        val f = unsafeClass.getDeclaredField("theUnsafe")
        f.isAccessible = true
        val unsafe = f.get(null)
        val copy = unsafeClass.getMethod("allocateInstance", Class::class.java)
            .invoke(unsafe, item.javaClass)
        var cls: Class<*>? = item.javaClass
        while (cls != null && cls.name != "java.lang.Object") {
            val c: Class<*> = cls
            for (field in c.declaredFields) {
                if (java.lang.reflect.Modifier.isStatic(field.modifiers)) continue
                field.isAccessible = true
                field.set(copy, field.get(item))
            }
            cls = c.superclass
        }
        copy
    }.getOrNull()

    /** 两个数据项是否全字段相同(克隆的占位项与原件全等,天然项不会)。 */
    private fun fieldsEqual(a: Any, b: Any): Boolean {
        if (a.javaClass != b.javaClass) return false
        var cls: Class<*>? = a.javaClass
        while (cls != null && cls.name != "java.lang.Object") {
            val c: Class<*> = cls
            for (f in c.declaredFields) {
                if (java.lang.reflect.Modifier.isStatic(f.modifiers)) continue
                val va = runCatching { f.isAccessible = true; f.get(a) }.getOrNull()
                val vb = runCatching { f.isAccessible = true; f.get(b) }.getOrNull()
                if (va != vb) return false
            }
            cls = c.superclass
        }
        return true
    }

    /**
     * 数据模式顶插(v38):设置数据是全进程共享的一份,占位项只插一次。
     * 第 ENTRY_POS 项若已与第 0 项全字段相同,说明占位项还在(克隆特征),
     * 直接启用;不在才克隆第 0 项插进去。插完不发结构通知——页面若已
     * 画出,外层只补一次整表刷新;没画出的页面生来就带着占位项绑。
     */
    private fun ensureStoreDummy(adapter: Any): Boolean {
        val data = callGetData(adapter) ?: run {
            Logger.w("SettingsInjector: getData() 拿不到")
            return false
        }
        if (data !is MutableList<*>) {
            Logger.w("SettingsInjector: getData() 不是可写列表: ${data.javaClass.name}")
            return false
        }
        if (data.isEmpty()) {
            Logger.w("SettingsInjector: getData() 是空的")
            return false
        }
        if (data.size > ENTRY_POS) {
            val first = data[0]
            val atPos = data[ENTRY_POS]
            if (first != null && atPos != null && fieldsEqual(first, atPos)) {
                dataModeActive = true
                Logger.i("SettingsInjector: 数据模式占位项已在(共享存储) size=${data.size}")
                scheduleRenderDump(adapter)
                return true
            }
        }
        val dummy = cloneItem(data[0]!!) ?: run {
            Logger.w("SettingsInjector: 占位项克隆失败")
            return false
        }
        @Suppress("UNCHECKED_CAST")
        (data as MutableList<Any?>).add(ENTRY_POS, dummy)
        dataModeActive = true
        Logger.i("SettingsInjector: 数据模式占位项已插入 size=${data.size}")
        scheduleRenderDump(adapter)
        return true
    }

    @Volatile
    private var renderDumpDone = false

    /**
     * 一次性渲染对账(v40 诊断):数据模式激活 3 秒后,把 getData() 的
     * 每一项(类名+浅层字段)与 RecyclerView 实际渲染出的每一行文字
     * 并排打进日志,定位"数据里有、界面上没渲染"的那一行是谁。
     */
    private fun scheduleRenderDump(adapter: Any) {
        if (renderDumpDone) return
        renderDumpDone = true
        Handler(Looper.getMainLooper()).postDelayed({
            runCatching { dumpRenderedRows(adapter) }
                .onFailure { Logger.w("SettingsInjector: 渲染对账失败 $it") }
        }, 3000)
    }

    private fun dumpRenderedRows(adapter: Any) {
        val data = callGetData(adapter) as? List<*>
        if (data == null) {
            Logger.i("SettingsInjector: 渲染对账 getData 拿不到")
            return
        }
        Logger.i("SettingsInjector: 渲染对账 数据共 ${data.size} 项")
        data.forEachIndexed { idx, item ->
            if (item == null) {
                Logger.i("SettingsInjector: 渲染对账 数据[$idx] null")
            } else {
                Logger.i(
                    "SettingsInjector: 渲染对账 数据[$idx] " +
                        "${item.javaClass.name} ${shallowFields(item)}"
                )
            }
        }
        val rv = settingsRvRef?.get() as? ViewGroup
        if (rv == null) {
            Logger.i("SettingsInjector: 渲染对账 RV 拿不到")
            return
        }
        for (i in 0 until rv.childCount) {
            val child = rv.getChildAt(i) ?: continue
            val texts = ArrayList<String>()
            collectTexts(child, texts, 0)
            Logger.i("SettingsInjector: 渲染对账 渲染行[$i] ${texts.joinToString(" | ")}")
        }
    }

    private fun collectTexts(v: View, out: ArrayList<String>, depth: Int) {
        if (depth > 8) return
        if (v is android.widget.TextView) {
            val t = v.text?.toString()?.trim().orEmpty()
            if (t.isNotEmpty()) out.add(t)
        }
        if (v is ViewGroup) {
            for (i in 0 until v.childCount) {
                v.getChildAt(i)?.let { collectTexts(it, out, depth + 1) }
            }
        }
    }

    /**
     * 给入口行造一个 ViewHolder:借原适配器按第 0 行的类型真建一个,
     * 再把它的 itemView 换成我们的入口行(绑定被跳过,原行子视图引用用不上)。
     */
    private fun buildFakeHolder(param: XC_MethodHook.MethodHookParam): Any? {
        buildingFakeHolder.set(true)
        try {
            return buildFakeHolderInner(param)
        } finally {
            buildingFakeHolder.set(false)
        }
    }

    private fun buildFakeHolderInner(param: XC_MethodHook.MethodHookParam): Any? {
        val self = param.thisObject ?: return null
        val parent = param.args[0] as ViewGroup
        // 数据模式下第 0 位的类型已被我们劫持成入口类型,借类型要问第 1 位
        val borrowPos = 0
        val normalType = XposedHelpers.callMethod(self, "getItemViewType", borrowPos) as Int
        val holder = XposedHelpers.callMethod(self, "onCreateViewHolder", parent, normalType)
        if (holder == null) {
            Logger.w("SettingsInjector: 假行 holder 借建失败(原适配器返回 null)")
            return null
        }
        val ctx = settingsActivityRef?.get() ?: (parent.context as? Activity)
        if (ctx == null) {
            Logger.w("SettingsInjector: 假行 holder 没拿到 Activity 上下文")
            return null
        }
        val row = buildEntryRow(ctx)
        row.layoutParams = ViewGroup.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, dp(ctx, 56))
        var cls: Class<*>? = holder.javaClass
        var field: java.lang.reflect.Field? = null
        while (cls != null && field == null) {
            val c: Class<*> = cls
            field = runCatching { c.getDeclaredField("itemView") }.getOrNull()
            if (field == null) cls = c.superclass
        }
        val f = field
        if (f == null) {
            Logger.w("SettingsInjector: 假行 holder 在 ${holder.javaClass.name} 继承链上没找到 itemView 字段")
            return null
        }
        f.isAccessible = true
        f.set(holder, row)
        diagFire("buildFakeHolder", "ok holder=${holder.javaClass.name}")
        return holder
    }

    /** 诊断:递归打视图树(类名+子数,限深 6、限 220 个节点)。 */
    private fun dumpViewTree(v: View, depth: Int, sb: StringBuilder, counter: IntArray) {
        if (counter[0]++ > 220 || depth > 6) return
        repeat(depth) { sb.append("  ") }
        sb.append(v.javaClass.name)
        if (v is ViewGroup) sb.append(" [").append(v.childCount).append("]")
        sb.append("\n")
        if (v is ViewGroup) {
            for (i in 0 until v.childCount) dumpViewTree(v.getChildAt(i), depth + 1, sb, counter)
        }
    }

    /** 诊断用:粗数页面里各有几个 ListView / RecyclerView,日志里看结构。 */
    private fun findViewTypes(root: View): String {
        var listViews = 0
        var recyclers = 0
        fun walk(v: View) {
            if (v is ListView) listViews++
            if (v.javaClass.name.contains("RecyclerView")) recyclers++
            if (v is ViewGroup) for (i in 0 until v.childCount) walk(v.getChildAt(i))
        }
        walk(root)
        return "ListView=$listViews RecyclerView=$recyclers"
    }

    /**
     * 插件管理弹窗(模块唯一管理入口,独立设置页已砍):插件列表启停、
     * 插件设置、导入插件。宿主不设总开关:模块加载即开启,不想用在
     * LSPosed 里关模块;脚本方言兼容常开,不在 UI 露出(用户拍板)。
     */
    /** 当前打开的插件管理整页(同一时刻至多一个)。 */
    @Volatile
    private var managerPageRoot: View? = null

    /** 收起插件管理整页(无动画,即时移除;插件整页打开前用)。 */
    private fun closeManagerPage() {
        val root = managerPageRoot ?: return
        managerPageRoot = null
        (root.parent as? ViewGroup)?.removeView(root)
        PluginHost.setUiHostActivity(null)
    }

    private fun showPluginManager(activity: Activity) {
        if (managerPageRoot != null) return // 整页已开着,不叠开
        val ctx = activity
        // 把管理弹窗所在的 Activity 记为插件 UI 锚点:插件的设置
        // 面板经 getTopActivity() 取到的就是它,不会开错栏(平板双栏)。
        PluginHost.setUiHostActivity(activity)
        fun dp(v: Int): Int = (v * ctx.resources.displayMetrics.density).toInt()
        val pal = UiPalette(isNightMode(ctx))
        var closePage: (() -> Unit)? = null

        // 全自定义布局:不再用 AlertDialog 的标题/按钮区 —— 系统灰带与自定义内容
        // 三截颜色对不上、外壳直角内卡圆角,真机看着割裂。整窗一个圆角 14dp 底,
        // 标题、内容、底部按钮全部放进同一块布局,同底色一气呵成。
        // 整页版(v39):内容根就是页面底(微信设置页同款灰),标题交给
        // 外层标题栏,不再有弹窗的品牌条/内标题/底部关闭行。
        val root = LinearLayout(ctx).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(pal.bg)
        }
        // 一行简短说明(目录路径不在页里显示)
        root.addView(TextView(ctx).apply {
            text = "启停立即生效;「设置」打开插件自己的设置面板,「卸载」删除插件。"
            textSize = 13f
            setTextColor(pal.textSecondary)
            setPadding(dp(20), dp(14), dp(20), dp(14))
        })

        // 中部可滚动区:导入行 + 插件列表卡片,左右边距统一 16dp
        val content = LinearLayout(ctx).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(20), 0, dp(20), dp(18))
        }
        // 导入入口:与插件列表同款的卡片行 —— 左侧圆角方块加号徽标
        // (与插件头像块同款形态)、文字用微信绿,不再整块亮绿填充
        // (点击行为与旧按钮完全一致)
        val importRow = LinearLayout(ctx).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            background = glassDrawable(ctx, pal.cardInner, 22, pal.glassStroke)
            elevation = dp(4).toFloat()
            foreground = rippleDrawable(ctx)
            isClickable = true
            isFocusable = true
            setPadding(dp(16), dp(14), dp(16), dp(14))
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { bottomMargin = dp(12) }
            setOnClickListener {
                closePage?.invoke()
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
        }
        importRow.addView(View(ctx).apply {
            background = PlusBadgeDrawable(BADGE_GREEN, dp(10).toFloat())
            layoutParams = LinearLayout.LayoutParams(dp(44), dp(44)).apply {
                marginEnd = dp(12)
            }
        })
        importRow.addView(TextView(ctx).apply {
            text = "导入插件(zip)"
            textSize = 16f
            setTextColor(GREEN)
            layoutParams = LinearLayout.LayoutParams(
                0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f
            )
        })
        importRow.addView(TextView(ctx).apply {
            text = "›"
            textSize = 18f
            setTextColor(pal.textSecondary)
        })
        content.addView(importRow)

        val pluginsCard = cardLayout(ctx, pal)
        val entries = PluginScanner.scan()
        if (entries.isEmpty()) {
            pluginsCard.addView(TextView(ctx).apply {
                text = "还没有插件。把插件文件夹(内含 info.prop + main.java)放进微信目录 WeBox/plugins 下,重启微信即可。\n仓库附带了一个防撤回示例插件。"
                textSize = 14f
                setTextColor(pal.textSecondary)
                gravity = Gravity.CENTER
                setPadding(0, dp(16), 0, dp(16))
            })
        }
        entries.forEachIndexed { index, entry ->
            if (index > 0) pluginsCard.addView(rowDivider(ctx, pal, insetDp = 60, color = pal.dividerInner))
            val row = LinearLayout(ctx).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                setPadding(0, dp(14), 0, dp(14))
            }
            row.addView(avatarView(ctx, entry.info.name))
            val col = LinearLayout(ctx).apply { orientation = LinearLayout.VERTICAL }
            col.addView(TextView(ctx).apply {
                text = entry.info.name
                textSize = 17f
                typeface = Typeface.DEFAULT_BOLD
                setTextColor(pal.textPrimary)
                maxLines = 1
                ellipsize = TextUtils.TruncateAt.END
            })
            col.addView(TextView(ctx).apply {
                val parts = listOfNotNull(
                    entry.id,
                    entry.info.version?.let { "v$it" },
                    entry.info.author?.let { "@$it" },
                    if (PluginHost.isLoaded(entry.id)) "已加载" else null
                )
                text = parts.joinToString(" · ")
                textSize = 13f
                setTextColor(pal.textSecondary)
                setPadding(0, dp(3), 0, 0)
                // 副标题单行省略,不许折行把行高撑乱
                maxLines = 1
                ellipsize = TextUtils.TruncateAt.END
            })
            row.addView(col, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))

            // 「设置」只给真有设置面板的插件显示:扫描期源码解析的结论
            // (entry.hasSettingsPanel),没面板的插件不给按钮,省得点了
            // 只弹一句废话提示(他的反馈与设计)。
            if (entry.hasSettingsPanel) {
                val settingsBtn = TextView(ctx).apply {
                    text = "设置"
                    textSize = 13f
                    setTextColor(pal.chipText)
                    gravity = Gravity.CENTER
                    isClickable = true
                    isFocusable = true
                    background = chipDrawable(ctx, pal)
                    setPadding(dp(16), dp(8), dp(16), dp(8))
                    layoutParams = LinearLayout.LayoutParams(
                        ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT
                    ).apply { marginEnd = dp(10) }
                    setOnClickListener {
                        // 双模式分流:插件写了 openSettings 就先开小面板
                        // (小插件的归宿;面板里可调 openMyPage() 跳整页);
                        // 只写了 onCreatePage/buildPage 的直接开整页
                        // (大插件的归宿)。任一路失败自动落到另一路,
                        // 两路都失败才提示。
                        Logger.i(
                            "SettingsInjector: 设置点击 ${entry.id} " +
                                "hasPage=${entry.hasPageMethod} " +
                                "hasOpenSettings=${entry.hasOpenSettings}"
                        )
                        val opened = if (entry.hasOpenSettings) {
                            PluginHost.openSettings(entry.id) ||
                                (entry.hasPageMethod && showPluginPage(ctx, entry))
                        } else if (entry.hasPageMethod) {
                            showPluginPage(ctx, entry) ||
                                PluginHost.openSettings(entry.id)
                        } else {
                            PluginHost.openSettings(entry.id)
                        }
                        if (!opened) {
                            Toast.makeText(ctx, "设置面板打开失败", Toast.LENGTH_SHORT).show()
                        }
                    }
                }
                row.addView(settingsBtn)
            }

            // 「卸载」:确认后先让宿主卸载(加载线程跑完 onUnload),
            // 再删插件目录并刷新列表。内置插件同样可卸(可重新导入)。
            val uninstallBtn = TextView(ctx).apply {
                text = "卸载"
                textSize = 13f
                setTextColor(Color.rgb(0xD9, 0x4F, 0x3D))
                gravity = Gravity.CENTER
                isClickable = true
                isFocusable = true
                background = chipDrawable(ctx, pal)
                setPadding(dp(16), dp(8), dp(16), dp(8))
                layoutParams = LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT
                ).apply { marginEnd = dp(10) }
                setOnClickListener {
                    AlertDialog.Builder(ctx)
                        .setTitle("卸载「${entry.info.name}」?")
                        .setMessage("将删除该插件的全部文件(含配置),不可恢复。")
                        .setNegativeButton("取消", null)
                        .setPositiveButton("卸载") { _, _ ->
                            PluginHost.unloadPlugin(entry.id)
                            // 稍等加载线程把 onUnload 跑完再删目录,避免插件收尾写配置与删除打架
                            Handler(Looper.getMainLooper()).postDelayed({
                                val deleted = runCatching { entry.dir.deleteRecursively() }
                                if (deleted.isSuccess && !entry.dir.exists()) {
                                    Toast.makeText(ctx, "已卸载 ${entry.info.name}", Toast.LENGTH_SHORT).show()
                                } else {
                                    Toast.makeText(ctx, "卸载未完成,请重启微信后重试", Toast.LENGTH_SHORT).show()
                                }
                                closePage?.invoke()
                                showPluginManager(ctx)
                            }, 700)
                        }
                        .show()
                }
            }
            row.addView(uninstallBtn)

            val sw = Switch(ctx).apply {
                isChecked = entry.enabled
                styleSwitch(this, pal)
                setOnCheckedChangeListener { _, checked ->
                    PluginHost.setEnabled(entry.id, checked)
                }
            }
            row.addView(sw)
            pluginsCard.addView(row)
        }
        content.addView(pluginsCard)
        root.addView(ScrollView(ctx).apply { addView(content) })

        // 整页呈现(v39,用户要求):挂到 Activity 内容根全屏覆盖,
        // 标题栏(返回 + 标题)、右侧滑入、返回键关闭,与插件整页同款行为。
        val shell = LinearLayout(ctx).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(pal.bg)
            isClickable = true
            isFocusable = true
            isFocusableInTouchMode = true
        }
        val titleBar = LinearLayout(ctx).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(8), dp(10), dp(18), dp(10))
        }
        val backBtn = TextView(ctx).apply {
            text = "←"
            setTextColor(pal.textPrimary)
            textSize = 20f
            gravity = Gravity.CENTER
            isClickable = true
            isFocusable = true
            layoutParams = LinearLayout.LayoutParams(dp(48), dp(48))
        }
        titleBar.addView(backBtn)
        titleBar.addView(TextView(ctx).apply {
            text = TITLE
            textSize = 18f
            typeface = Typeface.DEFAULT_BOLD
            setTextColor(pal.textPrimary)
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
            layoutParams = LinearLayout.LayoutParams(
                0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f
            )
        })
        shell.addView(titleBar)
        shell.addView(
            root,
            LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f
            )
        )
        val contentRoot = ctx.findViewById<ViewGroup>(android.R.id.content) ?: return
        contentRoot.addView(
            shell,
            ViewGroup.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT
            )
        )
        managerPageRoot = shell

        fun close() {
            if (managerPageRoot !== shell) return
            managerPageRoot = null
            shell.animate()
                .translationX(shell.width.toFloat())
                .setDuration(180)
                .withEndAction {
                    (shell.parent as? ViewGroup)?.removeView(shell)
                    PluginHost.setUiHostActivity(null)
                }
                .start()
        }
        closePage = { close() }
        backBtn.setOnClickListener { close() }
        shell.setOnKeyListener { _, keyCode, event ->
            if (keyCode == android.view.KeyEvent.KEYCODE_BACK &&
                event.action == android.view.KeyEvent.ACTION_UP
            ) {
                close()
                true
            } else {
                false
            }
        }
        shell.translationX = ctx.resources.displayMetrics.widthPixels.toFloat()
        shell.animate().translationX(0f).setDuration(200).start()
        shell.requestFocus()
        Logger.i("SettingsInjector: 插件管理整页已打开")
    }

    /** 当前打开的插件整页(同一时刻至多一个)。 */
    @Volatile
    private var pluginPageRoot: View? = null

    /**
     * 插件整页界面(第九批 H,v14 改真页面):不再是 Dialog——
     * 整页根视图直接挂到当前 Activity 的内容根上,全屏覆盖,
     * 带标题栏(返回箭头 + 插件名)、右侧滑入动画与返回键拦截,
     * 观感与行为都是一个新页面("框架里装软件"该有的样子)。
     * 内容由插件 onCreatePage/buildPage 构建(见
     * PluginHost.createPluginPage),包一层 ScrollView 防溢出。
     * 先请插件构建、成功才挂载;失败/返回空返回 false,调用方
     * 回退 openSettings 小面板。
     */
    private fun showPluginPage(activity: Activity, entry: PluginEntry): Boolean {
        if (pluginPageRoot != null) return true // 已有整页开着,不叠开
        val ctx = activity
        fun dp(v: Int): Int = (v * ctx.resources.displayMetrics.density).toInt()
        val pal = UiPalette(isNightMode(ctx))

        val container = FrameLayout(ctx)
        val page = PluginHost.createPluginPage(entry.id, container) ?: return false
        (page.parent as? ViewGroup)?.removeView(page)

        // 管理弹窗是独立 Window,层级在 Activity 内容之上:整页挂
        // Activity 内容根会被它盖住。先收起管理弹窗(页面关闭时再
        // 重开),锚点被它的 dismiss 清掉后立刻补回,页面期间插件
        // getTopActivity() 仍指向本 Activity。
        closeManagerPage()
        PluginHost.setUiHostActivity(activity)

        val root = LinearLayout(ctx).apply {
            orientation = LinearLayout.VERTICAL
            // 近不透明的深色玻璃面:整页要"实",不能透出底下页面
            background = ColorDrawable(Color.argb(246, 26, 26, 31))
            isClickable = true
            isFocusable = true
            isFocusableInTouchMode = true
        }
        val titleBar = LinearLayout(ctx).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(8), dp(10), dp(18), dp(10))
        }
        val backBtn = TextView(ctx).apply {
            text = "←"
            setTextColor(pal.textPrimary)
            textSize = 20f
            gravity = Gravity.CENTER
            isClickable = true
            isFocusable = true
            layoutParams = LinearLayout.LayoutParams(dp(48), dp(48))
        }
        titleBar.addView(backBtn)
        titleBar.addView(TextView(ctx).apply {
            text = entry.info.name
            textSize = 18f
            typeface = Typeface.DEFAULT_BOLD
            setTextColor(pal.textPrimary)
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
            layoutParams = LinearLayout.LayoutParams(
                0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f
            )
        })
        root.addView(titleBar)
        root.addView(View(ctx).apply {
            setBackgroundColor(pal.divider)
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, 1
            )
        })
        val scroll = ScrollView(ctx).apply {
            isFillViewport = true
            addView(
                page,
                ViewGroup.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT
                )
            )
        }
        root.addView(
            scroll,
            LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f
            )
        )

        val contentRoot = activity.findViewById<ViewGroup>(android.R.id.content)
            ?: return false
        contentRoot.addView(
            root,
            ViewGroup.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT
            )
        )
        pluginPageRoot = root
        // 第十四批:整页生命周期回调(仅该插件)
        PluginHost.dispatchPluginPageShow(entry.id)

        fun closePage() {
            if (pluginPageRoot !== root) return
            pluginPageRoot = null
            PluginHost.dispatchPluginPageHide(entry.id)
            root.animate()
                .translationX(root.width.toFloat())
                .setDuration(180)
                .withEndAction {
                    (root.parent as? ViewGroup)?.removeView(root)
                    // 回到插件管理(打开整页时收起的那个弹窗)
                    if (!activity.isFinishing && !activity.isDestroyed) {
                        runCatching { showPluginManager(activity) }
                    }
                }
                .start()
        }
        backBtn.setOnClickListener { closePage() }
        root.setOnKeyListener { _, keyCode, event ->
            if (keyCode == android.view.KeyEvent.KEYCODE_BACK &&
                event.action == android.view.KeyEvent.ACTION_UP
            ) {
                closePage()
                true
            } else {
                false
            }
        }
        // 滑入动画:从右侧推入,像打开一个新页面
        root.translationX = ctx.resources.displayMetrics.widthPixels.toFloat()
        root.animate().translationX(0f).setDuration(200).start()
        root.requestFocus()
        Logger.i("SettingsInjector: 插件整页已打开 ${entry.id}")
        return true
    }

    // ---- 管理弹窗视觉辅助(对标微信设置页:浅灰底 + 圆角卡片,跟随夜间模式) ----
    // 本类运行在微信进程内,拿不到模块自身的资源,故颜色全部代码内按 uiMode 取值,
    // 不引用 R。

    private val GREEN: Int = 0xFF07C160.toInt()
    private val GREEN_TRACK: Int = 0x8007C160.toInt()
    // 导入徽标底色:与头像色板同族的明快绿,圆角方块形态与头像块统一
    private val BADGE_GREEN: Int = 0xFF3DB56B.toInt()
    // 头像底色:6 个明快但不刺眼的色(微信联系人头像色系的活力版),
    // 按名 FNV-1a 散列选(见 avatarColorIndex)
    private val AVATAR_COLORS = intArrayOf(
        0xFFE8684A.toInt(), 0xFFF2B33D.toInt(), 0xFF4A90D9.toInt(),
        0xFF7C5CD6.toInt(), 0xFF3DB56B.toInt(), 0xFFD95F8E.toInt()
    )

    private class UiPalette(night: Boolean) {
        val bg: Int = if (night) 0xFF181818.toInt() else 0xFFEDEDED.toInt()
        val card: Int = if (night) 0xFF2C2C2C.toInt() else 0xFFFFFFFF.toInt()
        // 弹窗本体底色与窗内卡片底色拉开一档层次:深色窗 #242424 / 卡 #333333,
        // 浅色窗 #F7F7F7 / 卡 #FFFFFF,卡片浮在窗底上而不是糊成一片
        // 液态玻璃:窗体与卡片都半透明,靠窗口背后的高斯模糊透出底下内容,
        // 再加一圈高光描边模拟玻璃边缘折射
        val dialogBg: Int = if (night) 0xD826262B.toInt() else 0xE6F7F7F7.toInt()
        val cardInner: Int = if (night) 0x40FFFFFF.toInt() else 0xB3FFFFFF.toInt()
        val glassStroke: Int = if (night) 0x59FFFFFF.toInt() else 0x2E000000.toInt()
        val dividerInner: Int = if (night) 0x33FFFFFF.toInt() else 0x1F000000.toInt()
        val textPrimary: Int = if (night) 0xFFECECEC.toInt() else 0xFF191919.toInt()
        val textSecondary: Int = if (night) 0xFF9A9A9A.toInt() else 0xFF888888.toInt()
        val divider: Int = if (night) 0xFF3A3A3A.toInt() else 0xFFE6E6E6.toInt()
        val switchThumbOff: Int = if (night) 0xFF8E8E8E.toInt() else 0xFFF2F2F2.toInt()
        val switchTrackOff: Int = if (night) 0xFF4A4A4A.toInt() else 0xFFD9D9D9.toInt()
        // 「设置」药丸:半透明玻璃填充 + 高光描边
        val chipBg: Int = if (night) 0x38FFFFFF.toInt() else 0x1A000000.toInt()
        val chipBgPressed: Int = if (night) 0x55FFFFFF.toInt() else 0x2E000000.toInt()
        val chipText: Int = if (night) 0xFFE8E8E8.toInt() else 0xFF4A4A4A.toInt()
    }

    private fun isNightMode(ctx: Context): Boolean =
        (ctx.resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK) ==
            Configuration.UI_MODE_NIGHT_YES

    private fun dp(ctx: Context, v: Int): Int = (v * ctx.resources.displayMetrics.density).toInt()

    private fun roundedDrawable(color: Int, radiusPx: Float): GradientDrawable =
        GradientDrawable().apply {
            shape = GradientDrawable.RECTANGLE
            cornerRadius = radiusPx
            setColor(color)
        }

    /** 液态玻璃面:半透明填充 + 1dp 高光描边(玻璃边缘的那圈亮线)。 */
    private fun glassDrawable(ctx: Context, color: Int, radiusDp: Int, stroke: Int): GradientDrawable =
        GradientDrawable().apply {
            shape = GradientDrawable.RECTANGLE
            cornerRadius = dp(ctx, radiusDp).toFloat()
            setColor(color)
            setStroke(dp(ctx, 1), stroke)
        }

    /** 「设置」小按钮:实心深灰药丸 + 浅字,按压时略提亮,不描边。 */
    private fun chipDrawable(ctx: Context, pal: UiPalette): StateListDrawable {
        fun shape(fill: Int) = GradientDrawable().apply {
            shape = GradientDrawable.RECTANGLE
            cornerRadius = dp(ctx, 20).toFloat()
            setColor(fill)
            setStroke(dp(ctx, 1), pal.glassStroke)
        }
        return StateListDrawable().apply {
            addState(intArrayOf(android.R.attr.state_pressed), shape(pal.chipBgPressed))
            addState(intArrayOf(), shape(pal.chipBg))
        }
    }

    /** 弹窗内卡片:底色用 cardInner(与弹窗本体底分出一档层次),圆角 20dp + 轻投影,显得"肥美"。 */
    private fun cardLayout(ctx: Context, pal: UiPalette): LinearLayout = LinearLayout(ctx).apply {
        orientation = LinearLayout.VERTICAL
        background = glassDrawable(ctx, pal.cardInner, 22, pal.glassStroke)
        setPadding(dp(ctx, 18), dp(ctx, 10), dp(ctx, 18), dp(ctx, 10))
        elevation = dp(ctx, 4).toFloat()
    }

    /**
     * 头像配色下标:对插件名做 FNV-1a 散列再取模。旧实现用 String.hashCode
     * 对 3 取模,内置三个插件(消息防撤回 / API扩容冒烟自测 / Dex桥自测)
     * 恰好全撞在同一格上;FNV-1a 分布均匀得多,三者分别落 0 / 3 / 2
     * (橙红 / 紫 / 蓝),互不相同。
     */
    private fun avatarColorIndex(name: String): Int {
        var h = 2166136261L
        for (c in name) {
            h = (h xor c.code.toLong()) * 16777619L and 0xFFFFFFFFL
        }
        return (h % AVATAR_COLORS.size).toInt()
    }

    /** 圆角方形首字母头像块(微信头像同款形态):44dp、圆角 8dp,底色按插件名散列在明快色板里选,同名同色。 */
    private fun avatarView(ctx: Context, name: String): TextView {
        val initial = name.trim().firstOrNull()?.toString() ?: "?"
        val color = AVATAR_COLORS[avatarColorIndex(name)]
        return TextView(ctx).apply {
            text = initial
            textSize = 19f
            typeface = Typeface.DEFAULT_BOLD
            setTextColor(Color.WHITE)
            gravity = Gravity.CENTER
            background = GradientDrawable().apply {
                shape = GradientDrawable.RECTANGLE
                cornerRadius = dp(ctx, 13).toFloat()
                setColor(color)
            }
            layoutParams = LinearLayout.LayoutParams(dp(ctx, 48), dp(ctx, 48)).apply {
                marginEnd = dp(ctx, 12)
            }
        }
    }

    /** 卡内分割线:1px 细线,左缩进与文字起点对齐。 */
    private fun rowDivider(ctx: Context, pal: UiPalette, insetDp: Int, color: Int = pal.divider): View =
        View(ctx).apply {
            setBackgroundColor(color)
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, 1
            ).apply { marginStart = dp(ctx, insetDp) }
        }

    /** 主题水波纹(前景叠加用,不替换已有的圆角背景)。 */
    private fun rippleDrawable(ctx: Context): Drawable? {
        val tv = TypedValue()
        if (!ctx.theme.resolveAttribute(android.R.attr.selectableItemBackground, tv, true)) {
            return null
        }
        if (tv.resourceId == 0) return null
        return runCatching { ctx.getDrawable(tv.resourceId) }.getOrNull()
    }

    /** 给纯文字按钮套主题水波纹背景。 */
    private fun View.applyRippleBackground(ctx: Context) {
        val tv = TypedValue()
        if (ctx.theme.resolveAttribute(android.R.attr.selectableItemBackground, tv, true) &&
            tv.resourceId != 0
        ) {
            setBackgroundResource(tv.resourceId)
        }
    }

    /** 圆角方块加号徽标(导入行左侧,与插件头像块同款形态):纯代码绘制,不依赖任何图片资源。 */
    private class PlusBadgeDrawable(
        private val bgColor: Int,
        private val cornerRadius: Float
    ) : Drawable() {
        private val paint = Paint(Paint.ANTI_ALIAS_FLAG)

        override fun draw(canvas: Canvas) {
            val b = bounds
            val cx = b.exactCenterX()
            val cy = b.exactCenterY()
            val r = minOf(b.width(), b.height()) / 2f
            paint.style = Paint.Style.FILL
            paint.color = bgColor
            canvas.drawRoundRect(
                b.left.toFloat(), b.top.toFloat(), b.right.toFloat(), b.bottom.toFloat(),
                cornerRadius, cornerRadius, paint
            )
            paint.style = Paint.Style.STROKE
            paint.color = Color.WHITE
            paint.strokeWidth = r * 0.24f
            paint.strokeCap = Paint.Cap.ROUND
            val arm = r * 0.4f
            canvas.drawLine(cx - arm, cy, cx + arm, cy, paint)
            canvas.drawLine(cx, cy - arm, cx, cy + arm, paint)
        }

        override fun setAlpha(alpha: Int) {
            paint.alpha = alpha
        }

        override fun setColorFilter(colorFilter: ColorFilter?) {
            paint.colorFilter = colorFilter
        }

        @Deprecated("Deprecated in Java")
        override fun getOpacity(): Int = PixelFormat.TRANSLUCENT
    }

    /** 微信绿开关配色(原生 Switch 着色):开 = 绿钮 + 半透明绿轨,关 = 灰钮 + 灰轨。 */
    private fun styleSwitch(sw: Switch, pal: UiPalette) {
        val states = arrayOf(intArrayOf(android.R.attr.state_checked), intArrayOf())
        sw.thumbTintList = ColorStateList(states, intArrayOf(GREEN, pal.switchThumbOff))
        sw.trackTintList = ColorStateList(states, intArrayOf(GREEN_TRACK, pal.switchTrackOff))
    }

    // ---- 导入插件(zip → 微信私有插件目录) ----

    @Volatile
    private var importing = false

    private fun handleImportResult(activity: Activity, uri: Uri) {
        // 防并发导入:结果回调重入/连点会起两个线程同时删目录解压,
        // 互相打架(真机日志里出现过同秒两次导入同一插件)。
        if (importing) return
        importing = true
        Thread {
            val result = runCatching { importPluginZip(activity, uri) }
            activity.runOnUiThread {
                result.onSuccess { folder ->
                    // 立即加载(已加载时 reloadPlugin 内部会自行处理)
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
                importing = false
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
        // 临时目录建在插件根的父目录(files/WeBox)下。旧实现在这里真机偶发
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
            // 保留用户配置:整目录删了重装会把 config.prop 一起扬了,
            // 插件设置一重启/重导入就回默认(2026-11-29 真机反馈)。
            // 删前把旧 config.prop 抠出来,装完再盖回去。
            val savedConfig = runCatching {
                val cf = File(target, "config.prop")
                if (cf.isFile) cf.readBytes() else null
            }.getOrNull()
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
            if (savedConfig != null) {
                runCatching { File(target, "config.prop").writeBytes(savedConfig) }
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
