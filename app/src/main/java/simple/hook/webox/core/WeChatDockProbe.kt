package simple.hook.webox.core

import android.app.Activity
import android.os.Handler
import android.os.Looper
import android.view.View
import android.view.ViewGroup
import de.robv.android.xposed.XC_MethodHook
import de.robv.android.xposed.XposedBridge
import java.lang.reflect.Method
import java.util.concurrent.atomic.AtomicBoolean

/**
 * DuoDock P0 一次性诊断探针（临时文件，真机验证完即删，不进正式构建）。
 *
 * 依据 recon.md §4 / design.md §7 的 P0 定义，只做三件事（全部 log-only，
 * 不改任何微信行为、不隐藏原栏、不拦截任何调用）：
 * - 探针 B：DexKit 定位命中日志（MainTabUI / TabsAdapter / 底部栏 /
 *   4 个角标方法 / changeTab / FrostedContentView），后台线程跑；
 * - 探针 A：主界面底部栏结构 dump（MainTabUI 字段、pager 父容器 child、
 *   TabIconView 计数与祖先 tag、decor 根到 pager 的完整路径）；
 * - 探针 C：log-only hook（onTabClick / setCurrentItem / onPageSelected /
 *   onPageScrolled / 4 个角标方法），各只记首次触发，随即自解钩。
 *
 * 自关规矩（沿用设置入口战役）：
 * - 进程级一次性：B 只跑一次，A 只 dump 一次，C 各方法只记一次；
 * - 日志统一前缀 `DuoDockProbe:`，LSPosed 日志里 grep 即得；
 * - 全程 runCatching fail-soft，任何一步失败只记日志，不影响微信与宿主。
 *
 * 注意：doOnCreate 的 hook 装得晚可能赶不上首次主界面创建（冷启动竞态），
 * 因此 install() 同步先装一个 Activity.onResume 兜底：LauncherUI 恢复后
 * 10 秒仍未 dump 成功时走 decor 树反查 pager 做部分 dump。DexKit 结果
 * 走宿主 prefs 缓存，第二次启动定位瞬间完成，hook 能赶上创建流程。
 */
object WeChatDockProbe {

    private const val TAG = "DuoDockProbe"

    private const val CLS_MAIN_TAB_UI = "com.tencent.mm.ui.MainTabUI"
    private const val CLS_TABS_ADAPTER = "com.tencent.mm.ui.MainTabUI\$TabsAdapter"
    private const val CLS_BOTTOM_TAB_VIEW = "com.tencent.mm.ui.LauncherUIBottomTabView"
    private const val CLS_WX_VIEW_PAGER = "com.tencent.mm.ui.mogic.WxViewPager"
    private const val CLS_TAB_ICON_VIEW = "com.tencent.mm.ui.TabIconView"
    private const val CLS_FROSTED = "com.tencent.mm.ui.FrostedContentView"
    private const val CLS_LAUNCHER_UI = "com.tencent.mm.ui.LauncherUI"

    private val probeDone = AtomicBoolean(false)
    private val dumpDone = AtomicBoolean(false)

    private fun log(msg: String) = Logger.i("$TAG: $msg")

    /** 宿主装配点：HookEntry.startHostServices 内 runCatching 调用。 */
    fun install(classLoader: ClassLoader, resolver: DexResolver?) {
        if (!probeDone.compareAndSet(false, true)) {
            log("already ran this process, skip")
            return
        }
        log("install start (P0 one-shot probe, self-off after dump)")
        // 兜底先装：同步、便宜，不等 DexKit 扫描。
        runCatching { installResumeFallback() }
            .onFailure { log("resume fallback install failed: $it") }
        Thread({
            runCatching { runProbe(classLoader, resolver) }
                .onFailure { log("probe failed: $it") }
        }, "WeBox-DuoDockProbe").start()
    }

    // ---------------------------------------------------------------- 探针 B

    private class ProbeBResult {
        var doOnCreate: Method? = null
        var tabsAdapterClass: Class<*>? = null
        var bottomTabViewClass: Class<*>? = null
        var wxViewPagerClass: Class<*>? = null
        var frostedClass: Class<*>? = null
        var frostedBoolIntMethod: Method? = null
        var onTabClick: Method? = null
        var onPageSelected: Method? = null
        var onPageScrolled: Method? = null
        var setCurrentItem: Method? = null
        var changeTab: Method? = null
        val badgeMethods = LinkedHashMap<String, Method?>()
    }

    private fun runProbe(loader: ClassLoader, resolver: DexResolver?) {
        val r = ProbeBResult()
        log("B resolve start (resolver=${if (resolver == null) "NULL" else "ok"})")

        // --- 类直取（不依赖 DexKit，类名未混淆，WeKit 直用） ---
        r.tabsAdapterClass = loadClass(loader, CLS_TABS_ADAPTER, "B TabsAdapter class")
        r.bottomTabViewClass = loadClass(loader, CLS_BOTTOM_TAB_VIEW, "B BottomTabView class")
        r.wxViewPagerClass = loadClass(loader, CLS_WX_VIEW_PAGER, "B WxViewPager class")
        r.frostedClass = loadClass(loader, CLS_FROSTED, "B FrostedContentView class")
        val mainTabUiClass = loadClass(loader, CLS_MAIN_TAB_UI, "B MainTabUI class")

        // FrostedContentView 的 (boolean, int) 方法（U8）
        r.frostedClass?.let { cls ->
            r.frostedBoolIntMethod = cls.declaredMethods.firstOrNull { m ->
                m.parameterCount == 2 &&
                    m.parameterTypes[0] == Boolean::class.javaPrimitiveType &&
                    m.parameterTypes[1] == Int::class.javaPrimitiveType
            }
            log("B FrostedContentView (boolean,int) method=${r.frostedBoolIntMethod ?: "MISS"}")
        }

        if (resolver == null) {
            log("B DexKit resolver NULL, method scan skipped (class-load only)")
            logSummaryB(r, dexKit = false)
            return
        }

        // --- doOnCreate（U1） ---
        r.doOnCreate = resolver.findMethods(
            loader,
            strings = emptySet(),
            declaredClassName = CLS_MAIN_TAB_UI,
            eqStrings = setOf("MicroMsg.LauncherUI.MainTabUI", "doOnCreate")
        ).firstOrNull()
        log("B doOnCreate hits=${if (r.doOnCreate != null) 1 else 0} method=${r.doOnCreate ?: "MISS"}")

        // --- 角标四方法（U5；contact/friend 各试 recon 与 design 两种串形） ---
        r.badgeMethods["updateMainTabUnread"] = resolver.findMethods(
            loader,
            strings = emptySet(),
            declaredClassName = CLS_BOTTOM_TAB_VIEW,
            paramCount = 1,
            eqStrings = setOf("MicroMsg.LauncherUITabView", "updateMainTabUnread %d")
        ).firstOrNull().also {
            log("B updateMainTabUnread hits=${if (it != null) 1 else 0} method=${it ?: "MISS"}")
        }
        r.badgeMethods["updateContactTabUnread"] = findBadgeVariant(
            resolver, loader, "updateContactTabUnread",
            "[updateContactTabUnread] unread : ",
            "[updateContactTabUnread] unread: "
        )
        r.badgeMethods["updateFriendTabUnread"] = findBadgeVariant(
            resolver, loader, "updateFriendTabUnread",
            "[updateFriendTabUnread] unread : ",
            "[updateFriendTabUnread] unread: "
        )
        r.badgeMethods["showFriendPoint"] = findBadgeVariant(
            resolver, loader, "showFriendPoint",
            "[showFriendPoint] show : ",
            "[showFriendPoint] show: "
        )

        // --- changeTab（U7，非 P0 必需） ---
        r.changeTab = resolver.findMethods(
            loader,
            strings = emptySet(),
            declaredClassName = CLS_MAIN_TAB_UI,
            eqStrings = setOf("change tab to %d, cur tab %d, has init tab %B, tab cache size %d")
        ).firstOrNull()
        log("B changeTab hits=${if (r.changeTab != null) 1 else 0} method=${r.changeTab ?: "MISS"}")

        // --- TabsAdapter 形状兜底（U6：直取失败时才扫） ---
        if (r.tabsAdapterClass == null) {
            val shapeHit = resolver.findClassNameByMethodShape(
                onlyPackages = listOf("com.tencent.mm.ui"),
                paramTypeNames = listOf("int"),
                returnTypeName = "void"
            )
            log("B TabsAdapter shape-scan candidate=$shapeHit")
        }

        // --- TabsAdapter 内方法（U6/U12 的交互入口） ---
        val adapterName = r.tabsAdapterClass?.name ?: CLS_TABS_ADAPTER
        r.onTabClick = resolver.findMethods(
            loader, strings = emptySet(), declaredClassName = adapterName,
            name = "onTabClick", paramCount = 1
        ).firstOrNull()
        log("B onTabClick hits=${if (r.onTabClick != null) 1 else 0} method=${r.onTabClick ?: "MISS"}")
        r.onPageSelected = resolver.findMethods(
            loader, strings = emptySet(), declaredClassName = adapterName,
            name = "onPageSelected", paramCount = 1
        ).firstOrNull()
        log("B onPageSelected hits=${if (r.onPageSelected != null) 1 else 0} method=${r.onPageSelected ?: "MISS"}")
        r.onPageScrolled = resolver.findMethods(
            loader, strings = emptySet(), declaredClassName = adapterName,
            name = "onPageScrolled", paramCount = 3
        ).firstOrNull()
        log("B onPageScrolled hits=${if (r.onPageScrolled != null) 1 else 0} method=${r.onPageScrolled ?: "MISS"}")

        // --- WxViewPager.setCurrentItem（U12，兜底切页） ---
        r.setCurrentItem = resolver.findMethods(
            loader, strings = emptySet(), declaredClassName = CLS_WX_VIEW_PAGER,
            name = "setCurrentItem", paramCount = 2
        ).firstOrNull()
        log("B setCurrentItem hits=${if (r.setCurrentItem != null) 1 else 0} method=${r.setCurrentItem ?: "MISS"}")

        // MainTabUI 类本身只是 U1 的佐证，记一笔避免未使用警告。
        if (mainTabUiClass == null) log("B MainTabUI class MISS (doOnCreate already logged)")

        logSummaryB(r, dexKit = true)

        // --- 探针 C：log-only hook，各记首次后自解钩 ---
        installLogOnceHooks(r)

        // --- 探针 A：doOnCreate after hook ---
        if (r.doOnCreate != null) {
            runCatching {
                XposedBridge.hookMethod(r.doOnCreate, object : XC_MethodHook() {
                    override fun afterHookedMethod(param: MethodHookParam) {
                        runCatching { dumpMainTab(param.thisObject) }
                            .onFailure { log("A dumpMainTab failed: $it") }
                    }
                })
                log("A hooked MainTabUI.doOnCreate (after)")
            }.onFailure { log("A hook doOnCreate failed: $it") }
        } else {
            log("A doOnCreate MISS, structure dump relies on resume fallback")
        }
    }

    private fun loadClass(loader: ClassLoader, name: String, label: String): Class<*>? {
        return runCatching { loader.loadClass(name) }
            .onSuccess { log("$label OK class=$name") }
            .onFailure { log("$label MISS class=$name") }
            .getOrNull()
    }

    private fun findBadgeVariant(
        resolver: DexResolver, loader: ClassLoader, label: String, vararg eqVariants: String
    ): Method? {
        for (eq in eqVariants) {
            val hit = resolver.findMethods(
                loader,
                strings = emptySet(),
                declaredClassName = CLS_BOTTOM_TAB_VIEW,
                paramCount = 1,
                eqStrings = setOf(eq)
            ).firstOrNull()
            if (hit != null) {
                log("B $label hits=1 via eq=[$eq] method=$hit")
                return hit
            }
        }
        log("B $label MISS (tried ${eqVariants.size} eq variants)")
        return null
    }

    private fun logSummaryB(r: ProbeBResult, dexKit: Boolean) {
        val badges = r.badgeMethods.entries.joinToString(",") { (k, v) ->
            "$k=${if (v != null) "OK" else "MISS"}"
        }
        log(
            "SUMMARY B dexKit=$dexKit " +
                "U1_doOnCreate=${ok(r.doOnCreate)} " +
                "U6_tabsAdapter=${ok(r.tabsAdapterClass)} onTabClick=${ok(r.onTabClick)} " +
                "U5_badges[$badges] " +
                "U7_changeTab=${ok(r.changeTab)} " +
                "U8_frosted=${ok(r.frostedClass)}/${ok(r.frostedBoolIntMethod)} " +
                "U12_setCurrentItem=${ok(r.setCurrentItem)} " +
                "onPageSelected=${ok(r.onPageSelected)} onPageScrolled=${ok(r.onPageScrolled)}"
        )
    }

    private fun ok(v: Any?): String = if (v != null) "OK" else "MISS"

    // ---------------------------------------------------------------- 探针 C

    private fun installLogOnceHooks(r: ProbeBResult) {
        val targets = listOfNotNull(
            r.onTabClick?.let { "onTabClick" to it },
            r.onPageSelected?.let { "onPageSelected" to it },
            r.onPageScrolled?.let { "onPageScrolled" to it },
            r.setCurrentItem?.let { "setCurrentItem" to it }
        ) + r.badgeMethods.mapNotNull { (name, m) -> name to m }
        for ((label, method) in targets) {
            runCatching {
                var unhook: XC_MethodHook.Unhook? = null
                unhook = XposedBridge.hookMethod(method, object : XC_MethodHook() {
                    override fun beforeHookedMethod(param: MethodHookParam) {
                        // log-only：只读参数，不改 result，不拦截。
                        log("C $label args=${param.args?.contentToString() ?: "null"}")
                        runCatching { unhook?.unhook() }
                    }
                })
                log("C log-once hook installed: $label")
            }.onFailure { log("C hook install failed for $label: $it") }
        }
        if (targets.isEmpty()) log("C no methods located, no interaction hooks")
    }

    // ---------------------------------------------------------------- 探针 A

    /** onResume 兜底：LauncherUI 恢复后 10 秒仍未 dump 成功时走 decor 树反查。 */
    private fun installResumeFallback() {
        XposedBridge.hookAllMethods(Activity::class.java, "onResume", object : XC_MethodHook() {
            override fun afterHookedMethod(param: MethodHookParam) {
                val act = param.thisObject as? Activity ?: return
                if (act.javaClass.name != CLS_LAUNCHER_UI) return
                if (dumpDone.get()) return
                Handler(Looper.getMainLooper()).postDelayed({
                    if (dumpDone.get()) return@postDelayed
                    runCatching { dumpFromActivity(act) }
                        .onFailure { log("A dumpFromActivity failed: $it") }
                }, 10_000)
            }
        })
        log("A resume fallback installed (LauncherUI onResume +10s)")
    }

    /** 完整 dump：doOnCreate 拿到 MainTabUI 实例后。 */
    private fun dumpMainTab(mainTabUi: Any?) {
        if (mainTabUi == null) {
            log("A dumpMainTab: thisObject NULL")
            return
        }
        if (!dumpDone.compareAndSet(false, true)) return
        log("A === structure dump start (via doOnCreate) ===")
        log("A MainTabUI class=${mainTabUi.javaClass.name}")
        // U2：全部声明字段（名 : 类型）
        mainTabUi.javaClass.declaredFields.forEach { f ->
            log("A field ${f.name} : ${f.type.name}")
        }
        val pager = Reflect.getField(mainTabUi, "mViewPager") as? View
            ?: findFieldByTypeSuffix(mainTabUi, "WxViewPager") as? View
        log("A U2 mViewPager=${pager?.javaClass?.name ?: "NULL"}")
        val adapter = Reflect.getField(mainTabUi, "mTabsAdapter")
            ?: findFieldByTypeSuffix(mainTabUi, "TabsAdapter")
        log("A U2 mTabsAdapter=${adapter?.javaClass?.name ?: "NULL"}")
        if (pager != null) {
            dumpPagerArea(pager)
        } else {
            log("A pager NULL, pager-area dump skipped")
        }
        logSummaryA(pager != null, full = true)
        log("A === structure dump end ===")
    }

    /** 部分 dump：decor 树反查 WxViewPager（无 MainTabUI 实例时）。 */
    private fun dumpFromActivity(activity: Activity) {
        if (!dumpDone.compareAndSet(false, true)) return
        log("A === structure dump start (via LauncherUI onResume fallback) ===")
        val decor = runCatching { activity.window.decorView }.getOrNull()
            ?: runCatching { activity.findViewById<View>(android.R.id.content) }.getOrNull()
        if (decor == null) {
            log("A decor/content NULL, dump aborted")
            return
        }
        val pager = findViewByClassName(decor, CLS_WX_VIEW_PAGER)
        log("A U2 mViewPager=${pager?.javaClass?.name ?: "NULL"} (fallback: no MainTabUI instance, U2 field names pending)")
        if (pager != null) {
            dumpPagerArea(pager)
        } else {
            log("A pager not found in decor tree")
        }
        logSummaryA(pager != null, full = false)
        log("A === structure dump end ===")
    }

    /** pager 父容器 + 底部栏候选 + TabIconView + decor 路径（U3/U4/U10/U11）。 */
    private fun dumpPagerArea(pager: View) {
        val parent = pager.parent as? ViewGroup
        if (parent == null) {
            log("A pager.parent is not ViewGroup: ${pager.parent?.javaClass?.name}")
            return
        }
        log("A pager class=${pager.javaClass.name} parent=${parent.javaClass.name} childCount=${parent.childCount}")
        for (i in 0 until parent.childCount) {
            val child = parent.getChildAt(i) ?: continue
            log(
                "A U3 parentChild[$i] class=${child.javaClass.name} " +
                    "id=0x${child.id.toString(16)} vis=${visName(child.visibility)} " +
                    "size=${child.width}x${child.height}"
            )
        }
        // U3：child[1] 认亲——子树里 TabIconView 应为 4 个。
        val bottom = if (parent.childCount > 1) parent.getChildAt(1) as? ViewGroup else null
        if (bottom == null) {
            log("A U3 bottom candidate (child[1]) NULL or not ViewGroup")
            return
        }
        log("A U3 bottom candidate class=${bottom.javaClass.name} childCount=${bottom.childCount}")
        // U10：容器上 OnClickListener 类型字段。
        bottom.javaClass.declaredFields.forEach { f ->
            log("A bottomField ${f.name} : ${f.type.name}")
            if (f.type.name == "android.view.View\$OnClickListener") {
                log("A U10 OnClickListener field found: ${f.name}")
            }
        }
        // U4：TabIconView 与祖先 tag。
        val icons = ArrayList<View>()
        collectViewsByClassName(bottom, CLS_TAB_ICON_VIEW, icons)
        log("A U3/U4 TabIconView count=${icons.size} (expect 4)")
        icons.forEachIndexed { idx, icon ->
            var ancestor: Any? = icon.parent
            var tagFound: String? = null
            var depth = 0
            while (ancestor != null && depth < 12) {
                val v = ancestor as? View
                val tag = v?.tag
                if (tag is Int) {
                    tagFound = "tag=$tag via ${v.javaClass.name}"
                    break
                }
                ancestor = (ancestor as? View)?.parent
                depth++
            }
            log("A U4 tabIcon[$idx] class=${icon.javaClass.name} ancestorTag=${tagFound ?: "NONE"}")
        }
        // U11：decor 根 → pager 完整路径。
        val path = ArrayList<String>()
        var node: Any? = pager
        while (node != null) {
            val v = node as? View ?: break
            path.add(v.javaClass.name)
            node = v.parent
        }
        log("A U11 decorPath: ${path.reversed().joinToString(" > ")}")
    }

    private fun logSummaryA(pagerFound: Boolean, full: Boolean) {
        log(
            "SUMMARY A full=$full pagerFound=$pagerFound " +
                "U2/U3/U4/U10/U11=see dump lines above " +
                "U9=SKIP(probe D not in P0)"
        )
    }

    // ---------------------------------------------------------------- 小工具

    private fun findFieldByTypeSuffix(root: Any, suffix: String): Any? {
        return Reflect.allFields(root.javaClass).firstOrNull { f ->
            f.type.name.endsWith(suffix)
        }?.let { f ->
            runCatching { f.get(root) }.getOrNull()
        }
    }

    private fun findViewByClassName(root: View, className: String): View? {
        if (root.javaClass.name == className) return root
        if (root is ViewGroup) {
            for (i in 0 until root.childCount) {
                val child = root.getChildAt(i) ?: continue
                findViewByClassName(child, className)?.let { return it }
            }
        }
        return null
    }

    private fun collectViewsByClassName(root: View, className: String, out: MutableList<View>) {
        if (root.javaClass.name == className) out.add(root)
        if (root is ViewGroup) {
            for (i in 0 until root.childCount) {
                val child = root.getChildAt(i) ?: continue
                collectViewsByClassName(child, className, out)
            }
        }
    }

    private fun visName(v: Int): String = when (v) {
        View.VISIBLE -> "VISIBLE"
        View.GONE -> "GONE"
        View.INVISIBLE -> "INVISIBLE"
        else -> "vis=$v"
    }
}
