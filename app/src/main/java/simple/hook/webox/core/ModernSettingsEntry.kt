package simple.hook.webox.core

import android.app.Activity
import android.content.Context
import android.os.Looper
import com.android.dx.stock.ProxyBuilder
import de.robv.android.xposed.XC_MethodHook
import de.robv.android.xposed.XposedBridge
import org.luckypray.dexkit.query.enums.StringMatchType
import java.io.File
import java.lang.reflect.InvocationHandler
import java.lang.reflect.Method
import java.util.Collections
import java.util.HashSet
import java.util.LinkedHashMap
import java.util.LinkedHashSet
import java.util.WeakHashMap
import java.util.concurrent.atomic.AtomicBoolean

/**
 * 现代设置页入口(WeKit 官方注册制路线,移植自 Ujhhgtg/WeKit 的
 * WeSettingsInjector.injectModern + WeChatSettingsManager,适配本工程的
 * XposedBridge / DexResolver 基础设施):
 *
 * 微信新版设置页(com.tencent.mm.plugin.setting.ui.setting_new.MainSettingsUI)
 * 是组件框架:设置项 = BaseSettingItem 的子类,由两处注册 ——
 * (a) SettingItemClassesProvider 的方法返回 Map<页面组类, Collection<项类>>;
 * (b) BaseSettingPrefUI.superImportUIComponents(HashSet<Class>) 收到组件集。
 * 项的位置是链表:SettingLocation(parentGroup, frontItem)。本模块的项
 * location = (SettingGroupMain, SettingAdditionHeaderSearch),即挂在搜索
 * header 之后;再把 SettingGroupPersonalInfo 的 getSettingLocation 改写为
 * (SettingGroupMain, 本项类),让个人资料组接在本项后面 —— 入口最终渲染在
 * 搜索行正下方、个人资料上方,全程由微信框架原生渲染,不再碰 RecyclerView
 * 适配器(取代 v30–v42 的适配器路线)。
 *
 * 项类用 dexmaker ProxyBuilder 运行时生成(BaseSettingItem 子类 +
 * InvocationHandler 按运行时解析出的混淆方法名分发)。标题走伪造 resId
 * (-2101) + getString 钩子回填:钩子只在设置页存活期间存在(第一个支持的
 * 设置页进入时装、最后一个销毁时卸,同 WeChatSettingsManager 的生命周期)。
 *
 * 全部定位失败一律降级:install 失败只打日志,安装状态机落 FAILED,
 * SettingsInjector 据 [installState] 决策:ACTIVE 让路、安装中等待重试、
 * FAILED 才走 ListView footer / 底部条兜底,绝不让微信崩。
 */
object ModernSettingsEntry {

    // ---- 未混淆的固定类名(WeKit 直接 import 的同一批) ----
    private const val CLS_SETTING_GROUP_MAIN =
        "com.tencent.mm.plugin.setting.ui.setting_new.settings.SettingGroupMain"
    private const val CLS_SETTING_GROUP_ACCOUNT_INFO =
        "com.tencent.mm.plugin.setting.ui.setting_new.settings.SettingGroupAccountInfo"
    private const val CLS_SETTING_GROUP_PERSONAL_INFO =
        "com.tencent.mm.plugin.setting.ui.setting_new.settings.SettingGroupPersonalInfo"
    private const val CLS_SETTING_ADDITION_HEADER_SEARCH =
        "com.tencent.mm.plugin.setting.ui.setting_new.settings.SettingAdditionHeaderSearch"
    private const val CLS_BASE_SETTING_PREF_UI =
        "com.tencent.mm.plugin.setting.ui.setting_new.base.BaseSettingPrefUI"
    private const val CLS_BASE_SETTING_UI =
        "com.tencent.mm.plugin.setting.ui.setting_new.base.BaseSettingUI"
    private const val CLS_APP_COMPAT_ACTIVITY = "androidx.appcompat.app.AppCompatActivity"

    private const val ENTRY_KEY = "SettingGroup_Main_WeBox"
    private const val ENTRY_TITLE = "WeBox 插件管理"

    /** 伪造 resId:getNameResId 返回它,getString 钩子据此回填标题。 */
    private const val ENTRY_RES_ID = -2101

    private val installOnce = AtomicBoolean(false)

    @Volatile
    private var active = false

    /** 现代入口是否已安装生效;SettingsInjector 据此决定是否让路。 */
    fun isActive(): Boolean = active

    /**
     * 安装状态机:冷启动时 install 在后台线程跑 DexKit 扫描(实测约 1.4s),
     * 这段时间里 isActive=false 与「安装失败」长得一模一样——v44 真机就栽在
     * 这:用户秒开设置页,SettingsInjector 以为现代入口死了,抢先注入底部
     * 固定兜底行,现代入口装好后位置又恢复,入口翻来覆去。故用四态区分:
     * NOT_STARTED/INSTALLING = 还没出结果(等),ACTIVE = 装好,FAILED = 真失败。
     */
    enum class InstallState { NOT_STARTED, INSTALLING, ACTIVE, FAILED }

    @Volatile
    private var currentInstallState: InstallState = InstallState.NOT_STARTED

    /** 当前安装状态(见 [InstallState])。 */
    fun installState(): InstallState = currentInstallState

    // ---- 运行时解析出的混淆方法名(resolveMethodNames 填充) ----
    private lateinit var mGetPageGroupItemClass: String
    private lateinit var mGetLevel: String
    private lateinit var mOnClick: String
    private lateinit var mGetKey: String
    private lateinit var mGetSettingLocation: String
    private lateinit var mGetNameResId: String
    private lateinit var mGetGroupNameResId: String

    // ---- 安装后留存的状态 ----
    private var itemClass: Class<*>? = null
    private var classSettingLocation: Class<*>? = null
    private var classSettingGroupMain: Class<*>? = null
    private var resourceHelperGetStringMethod: Method? = null

    // ---- getString 钩子的生命周期(同 WeChatSettingsManager) ----
    // 设置页可嵌套(设置 → 通用),superImportUIComponents 会多次触发;
    // 弱引用集合记录存活页面,第一个进入时挂钩、最后一个销毁时解钩,
    // 避免把全局 getString 钩子永久留在微信进程里。
    private val activeSettingsUis: MutableSet<Any> =
        Collections.newSetFromMap(WeakHashMap<Any, Boolean>())
    private val settingsUiLock = Any()
    private var getStringUnhooks: List<XC_MethodHook.Unhook> = emptyList()

    // ProxyBuilder 生成类靠 marker 接口隔离缓存(WeKit 同款做法);
    // 本模块只生成一个项类,M0 足够,其余备用。
    interface M0
    interface M1
    interface M2
    interface M3

    private val markers = arrayOf(
        M0::class.java, M1::class.java, M2::class.java, M3::class.java
    )
    private var markerIndex = 0

    /**
     * 安装入口(幂等,只跑一次)。DexKit 全量扫描耗时,必须在后台线程调用
     * (HookEntry 的初始化线程即是);若被主线程调用,自动转后台。
     * 状态机:进入置 INSTALLING,成功置 ACTIVE,任何一步失败置 FAILED。
     */
    fun install(classLoader: ClassLoader, resolver: DexResolver?) {
        if (!installOnce.compareAndSet(false, true)) return
        currentInstallState = InstallState.INSTALLING
        if (Looper.myLooper() == Looper.getMainLooper()) {
            Thread { doInstall(classLoader, resolver) }.start()
            return
        }
        doInstall(classLoader, resolver)
    }

    private fun doInstall(classLoader: ClassLoader, resolverIn: DexResolver?) {
        try {
            doInstallImpl(classLoader, resolverIn)
        } finally {
            // doInstallImpl 里有十来个失败 early return,逐个置位必漏;
            // 统一在出口收口:没走到成功置位(active=true)的,一律落 FAILED,
            // 让 SettingsInjector 停止等待重试、走兜底。
            if (!active) currentInstallState = InstallState.FAILED
        }
    }

    private fun doInstallImpl(classLoader: ClassLoader, resolverIn: DexResolver?) {
        runCatching {
            val resolver = resolverIn ?: DexResolver.create() ?: run {
                Logger.w("ModernSettingsEntry: DexResolver 不可用,现代入口未安装")
                return
            }

            // 1) 未混淆的框架类,直接按名加载
            val clsGroupMain = loadClass(classLoader, CLS_SETTING_GROUP_MAIN) ?: return
            val clsGroupAccountInfo = loadClass(classLoader, CLS_SETTING_GROUP_ACCOUNT_INFO) ?: return
            val clsGroupPersonalInfo = loadClass(classLoader, CLS_SETTING_GROUP_PERSONAL_INFO) ?: return
            val clsAdditionSearch = loadClass(classLoader, CLS_SETTING_ADDITION_HEADER_SEARCH) ?: return
            val clsBasePrefUI = loadClass(classLoader, CLS_BASE_SETTING_PREF_UI) ?: return
            val clsBaseUI = loadClass(classLoader, CLS_BASE_SETTING_UI) ?: return

            // 2) 混淆类 DexKit 定位(查询原文同 WeKit WeSettingsInjector)
            val providerName = resolver.findClassNamesCustom("msi|provider|Repairer_Setting") {
                usingEqStrings("Repairer_Setting")
                superClass { usingEqStrings("type") }
            }.firstOrNull() ?: run {
                Logger.w("ModernSettingsEntry: SettingItemClassesProvider 未定位,现代入口未安装")
                return
            }
            val baseItemName = resolver.findClassNamesCustom("msi|baseitem|activity,context,intent") {
                usingEqStrings("", "activity", "context", "intent")
                addMethod {
                    name("<init>")
                    paramTypes(CLS_APP_COMPAT_ACTIVITY)
                }
                addInterface {
                    className("com.tencent.mm.plugin.newtips.model", StringMatchType.StartsWith)
                }
            }.firstOrNull() ?: run {
                Logger.w("ModernSettingsEntry: BaseSettingItem 未定位,现代入口未安装")
                return
            }
            val locationName = resolver.findClassNamesCustom("msi|location|SettingLocation(") {
                usingEqStrings("SettingLocation(parentGroup=", ", frontItem=")
            }.firstOrNull() ?: run {
                Logger.w("ModernSettingsEntry: SettingLocation 未定位,现代入口未安装")
                return
            }
            Logger.i(
                "ModernSettingsEntry: 定位 provider=$providerName baseItem=$baseItemName location=$locationName"
            )
            val clsProvider = loadClass(classLoader, providerName) ?: return
            val clsBaseItem = loadClass(classLoader, baseItemName) ?: return
            val clsLocation = loadClass(classLoader, locationName) ?: return

            // 3) 混淆方法 DexKit 定位(同 WeKit)
            val resHelperMethod = resolver.findMethods(
                classLoader, strings = emptySet(),
                eqStrings = setOf(
                    "MicroMsg.ResourceHelper",
                    "get string, resId %d, but context is null"
                )
            ).firstOrNull() ?: run {
                Logger.w("ModernSettingsEntry: ResourceHelper.getStringById 未定位,现代入口未安装")
                return
            }
            val getStringIdMethod = resolver.findMethods(
                classLoader, strings = emptySet(),
                declaredClassName = CLS_SETTING_GROUP_ACCOUNT_INFO,
                eqStrings = setOf("SettingGroup_Main_AccountInfo"),
                returnTypeName = "java.lang.String"
            ).firstOrNull() ?: run {
                Logger.w("ModernSettingsEntry: AccountInfo.getStringId 未定位,现代入口未安装")
                return
            }
            val returns1Method = resolver.findMethods(
                classLoader, strings = emptySet(),
                declaredClassName = CLS_SETTING_GROUP_ACCOUNT_INFO,
                usingNumbers = setOf(1),
                returnTypeName = "int"
            ).firstOrNull() ?: run {
                Logger.w("ModernSettingsEntry: AccountInfo.returns1 未定位,现代入口未安装")
                return
            }
            val personalInfoIntMethod = resolver.findMethods(
                classLoader, strings = emptySet(),
                declaredClassName = CLS_SETTING_GROUP_PERSONAL_INFO,
                returnTypeName = "java.lang.Integer"
            ).firstOrNull() ?: run {
                Logger.w("ModernSettingsEntry: PersonalInfo.getGroupNameResId 未定位,现代入口未安装")
                return
            }

            // 4) 运行时解析混淆方法名(同 WeKit resolveMethodNames)
            resolveMethodNames(
                clsGroupAccountInfo, clsLocation,
                getStringIdMethod, returns1Method, personalInfoIntMethod
            )

            classSettingLocation = clsLocation
            classSettingGroupMain = clsGroupMain
            resourceHelperGetStringMethod = resHelperMethod

            // 5) 生成项类 + 个人资料组的位置链改写
            val proxyClass = createItemClass(
                classLoader, clsBaseItem, clsGroupMain, clsAdditionSearch
            ) ?: run {
                Logger.w("ModernSettingsEntry: 项类生成失败,现代入口未安装")
                return
            }
            itemClass = proxyClass
            hookPersonalInfoChain(clsGroupPersonalInfo, clsLocation, clsGroupMain, proxyClass)

            // 6) 注册钩子:provider map + superImportUIComponents + onDestroy 生命周期
            hookProvider(clsProvider, clsGroupMain, proxyClass)
            hookSuperImport(clsBasePrefUI)
            hookBaseUiDestroy(clsBaseUI)

            active = true
            currentInstallState = InstallState.ACTIVE
            Logger.i("ModernSettingsEntry: 现代设置入口已安装 itemClass=${proxyClass.name}")
        }.onFailure {
            Logger.w("ModernSettingsEntry: 安装失败,回退旧入口: $it")
        }
    }

    private fun loadClass(loader: ClassLoader, name: String): Class<*>? =
        runCatching { loader.loadClass(name) }
            .onFailure { Logger.w("ModernSettingsEntry: 类加载失败 $name: $it") }
            .getOrNull()

    /**
     * 混淆方法名解析(同 WeKit resolveMethodNames,仅普通项需要的 7 个):
     * 全部从 SettingGroupAccountInfo 的 declaredMethods 结构特征推导,
     * 三个 DexKit 方法只借它们的 name。
     */
    private fun resolveMethodNames(
        clsAccountInfo: Class<*>,
        clsLocation: Class<*>,
        getStringIdMethod: Method,
        returns1Method: Method,
        personalInfoIntMethod: Method
    ) {
        val methods = clsAccountInfo.declaredMethods
        mGetPageGroupItemClass = methods.first { it.returnType == Class::class.java }.name
        mGetLevel = returns1Method.name
        mOnClick = methods.first { it.parameterCount == 3 }.name
        mGetKey = getStringIdMethod.name
        mGetSettingLocation = methods.last { it.returnType == clsLocation }.name
        mGetNameResId = methods.last {
            it.returnType == java.lang.Integer.TYPE && it.name != returns1Method.name
        }.name
        mGetGroupNameResId = personalInfoIntMethod.name
        Logger.i(
            "ModernSettingsEntry: 方法名解析 pageGroup=$mGetPageGroupItemClass " +
                "level=$mGetLevel onClick=$mOnClick key=$mGetKey location=$mGetSettingLocation " +
                "nameRes=$mGetNameResId groupNameRes=$mGetGroupNameResId"
        )
    }

    /** SettingLocation(parentGroup, frontItem) 反射构造((Class, Class) 构造器)。 */
    private fun newSettingLocation(parentGroup: Class<*>, frontItem: Class<*>): Any {
        val cls = classSettingLocation
            ?: throw IllegalStateException("SettingLocation 类未就绪")
        val ctor = cls.getDeclaredConstructor(Class::class.java, Class::class.java)
        ctor.isAccessible = true
        return ctor.newInstance(parentGroup, frontItem)
    }

    /**
     * 用 ProxyBuilder 生成 BaseSettingItem 子类(同 WeKit createItem 的普通项分支):
     * InvocationHandler 按解析出的方法名分发,其余方法一律 callSuper 走基类实现。
     * 框架是反射实例化项类的,实例不会自动带 handler —— 生成后给全部构造器
     * 挂 after 钩子补 setInvocationHandler(同 WeKit buildClass 的做法)。
     */
    private fun createItemClass(
        hostLoader: ClassLoader,
        clsBaseItem: Class<*>,
        clsGroupMain: Class<*>,
        clsAdditionSearch: Class<*>
    ): Class<*>? = runCatching {
        val appCompatActivity = hostLoader.loadClass(CLS_APP_COMPAT_ACTIVITY)

        val handler = InvocationHandler { proxy, method, args ->
            val a: Array<Any?> = args ?: emptyArray()
            try {
                when (method.name) {
                    mGetPageGroupItemClass -> clsGroupMain
                    mGetLevel -> 1
                    mOnClick -> {
                        val activity = a.getOrNull(0) as? Activity
                        if (activity != null) {
                            SettingsInjector.openPluginManager(activity)
                            null
                        } else {
                            ProxyBuilder.callSuper(proxy, method, *a)
                        }
                    }
                    mGetKey -> ENTRY_KEY
                    mGetSettingLocation -> newSettingLocation(clsGroupMain, clsAdditionSearch)
                    mGetNameResId -> ENTRY_RES_ID
                    // 本项不带自己的组标题(挂在 Main 组内,排在搜索 header 之后)
                    mGetGroupNameResId -> null
                    else -> ProxyBuilder.callSuper(proxy, method, *a)
                }
            } catch (t: Throwable) {
                Logger.w("ModernSettingsEntry: 项方法分发异常 ${method.name}: $t")
                ProxyBuilder.callSuper(proxy, method, *a)
            }
        }

        // 混合类加载器:父级看宿主(BaseSettingItem 等),兜底看模块(marker 接口),
        // 同 WeKit ParcelableFixer.hybridClassLoader 的结构。
        val moduleLoader = ModernSettingsEntry::class.java.classLoader
            ?: return@runCatching null
        val hybridLoader = object : ClassLoader(hostLoader) {
            override fun findClass(name: String): Class<*> = moduleLoader.loadClass(name)
        }
        val cacheDir = DexResolver.hostApp()?.cacheDir
            ?.let { File(it, "webox_proxy_classes") }
            ?: return@runCatching null
        cacheDir.mkdirs()

        val marker = markers.getOrNull(markerIndex) ?: java.io.Serializable::class.java
        markerIndex++

        val proxyClass = ProxyBuilder.forClass(clsBaseItem)
            .dexCache(cacheDir)
            .parentClassLoader(hybridLoader)
            .constructorArgTypes(appCompatActivity)
            .implementing(marker)
            .handler(handler)
            .buildProxyClass()

        XposedBridge.hookAllConstructors(proxyClass, object : XC_MethodHook() {
            override fun afterHookedMethod(param: MethodHookParam) {
                runCatching {
                    ProxyBuilder.setInvocationHandler(param.thisObject, handler)
                }
            }
        })
        Logger.i("ModernSettingsEntry: 项类已生成 ${proxyClass.name}")
        proxyClass
    }.getOrElse {
        Logger.w("ModernSettingsEntry: 项类生成失败: $it")
        null
    }

    /**
     * 个人资料组接在本项之后:改写 SettingGroupPersonalInfo 首个返回
     * SettingLocation 的方法,结果固定为 (SettingGroupMain, 本项类)
     * (同 WeKit createItem 里对 childClass 的 hookBefore)。
     */
    private fun hookPersonalInfoChain(
        clsPersonalInfo: Class<*>,
        clsLocation: Class<*>,
        clsGroupMain: Class<*>,
        proxyClass: Class<*>
    ) {
        val m = Reflect.allMethods(clsPersonalInfo)
            .firstOrNull { it.returnType == clsLocation }
            ?: throw IllegalStateException("PersonalInfo 上未找到返回 SettingLocation 的方法")
        m.isAccessible = true
        XposedBridge.hookMethod(m, object : XC_MethodHook() {
            override fun beforeHookedMethod(param: MethodHookParam) {
                runCatching {
                    param.result = newSettingLocation(clsGroupMain, proxyClass)
                }.onFailure {
                    Logger.w("ModernSettingsEntry: PersonalInfo 位置改写失败: $it")
                }
            }
        })
        Logger.i("ModernSettingsEntry: PersonalInfo 位置链已改写($m)")
    }

    /**
     * 注册路线 (a):hook provider 返回 Map 的方法,after 里把本项类并入
     * SettingGroupMain 对应的集合(拷贝新 Map 回填 result,不动原 Map;
     * 同 WeChatSettingsManager.install 的 provider 钩子)。
     */
    private fun hookProvider(
        clsProvider: Class<*>,
        clsGroupMain: Class<*>,
        proxyClass: Class<*>
    ) {
        val mapMethod = Reflect.allMethods(clsProvider)
            .filter { java.util.Map::class.java.isAssignableFrom(it.returnType) }
            .minByOrNull { it.parameterCount }
            ?: throw IllegalStateException("Provider 上未找到返回 Map 的方法")
        mapMethod.isAccessible = true
        XposedBridge.hookMethod(mapMethod, object : XC_MethodHook() {
            override fun afterHookedMethod(param: MethodHookParam) {
                runCatching {
                    @Suppress("UNCHECKED_CAST")
                    val original = param.result as? Map<Any, Any> ?: return
                    val copy = LinkedHashMap(original)
                    val existing = copy[clsGroupMain] as? Collection<*>
                    val merged = LinkedHashSet<Any>()
                    if (existing != null) merged.addAll(existing.filterNotNull())
                    merged.add(proxyClass)
                    copy[clsGroupMain] = merged
                    param.result = copy
                }.onFailure {
                    Logger.w("ModernSettingsEntry: provider Map 注入失败: $it")
                }
            }
        })
        Logger.i("ModernSettingsEntry: provider 钩子已装($mapMethod)")
    }

    /**
     * 注册路线 (b):BaseSettingPrefUI.superImportUIComponents 的 HashSet
     * 参数里加入本项类;同时它是对支持的设置页的「进入」信号,驱动
     * getString 钩子生命周期(同 WeChatSettingsManager.install)。
     */
    private fun hookSuperImport(clsBasePrefUI: Class<*>) {
        XposedBridge.hookAllMethods(
            clsBasePrefUI, "superImportUIComponents",
            object : XC_MethodHook() {
                override fun afterHookedMethod(param: MethodHookParam) {
                    runCatching {
                        val ui = param.thisObject ?: return
                        if (!isSupportedSettingsUi(ui)) return
                        @Suppress("UNCHECKED_CAST")
                        val componentSet = param.args.getOrNull(0) as? HashSet<Class<*>>
                            ?: return
                        itemClass?.let { componentSet.add(it) }
                        onSettingsUiEntered(ui)
                    }.onFailure {
                        Logger.w("ModernSettingsEntry: superImportUIComponents 处理失败: $it")
                    }
                }
            }
        )
    }

    /** BaseSettingUI.onDestroy:支持的设置页销毁 → 生命周期「离开」。 */
    private fun hookBaseUiDestroy(clsBaseUI: Class<*>) {
        XposedBridge.hookAllMethods(
            clsBaseUI, "onDestroy",
            object : XC_MethodHook() {
                override fun afterHookedMethod(param: MethodHookParam) {
                    runCatching {
                        val ui = param.thisObject ?: return
                        if (!isSupportedSettingsUi(ui)) return
                        onSettingsUiDestroyed(ui)
                    }
                }
            }
        )
    }

    private fun isSupportedSettingsUi(ui: Any): Boolean {
        val name = ui.javaClass.name
        return name.endsWith("MainSettingsUI") || name.endsWith("CommonSettingsUI")
    }

    /** 第一个设置页进入时装 getString 钩子(Context + ResourceHelper 两路)。 */
    private fun onSettingsUiEntered(ui: Any) {
        synchronized(settingsUiLock) {
            if (!activeSettingsUis.add(ui)) return
            if (activeSettingsUis.size != 1) return
            if (getStringUnhooks.isNotEmpty()) return
            runCatching {
                val hooks = mutableListOf<XC_MethodHook.Unhook>()
                XposedBridge.hookAllMethods(
                    Context::class.java, "getString",
                    object : XC_MethodHook() {
                        override fun beforeHookedMethod(param: MethodHookParam) {
                            if (param.args.size == 1 &&
                                (param.args[0] as? Int) == ENTRY_RES_ID
                            ) {
                                param.result = ENTRY_TITLE
                            }
                        }
                    }
                ).forEach { hooks.add(it) }
                resourceHelperGetStringMethod?.let { m ->
                    hooks.add(XposedBridge.hookMethod(m, object : XC_MethodHook() {
                        override fun beforeHookedMethod(param: MethodHookParam) {
                            // WeKit 口径:resId 在 args[1](首参为 Context)
                            if ((param.args.getOrNull(1) as? Int) == ENTRY_RES_ID) {
                                param.result = ENTRY_TITLE
                            }
                        }
                    }))
                }
                getStringUnhooks = hooks
                Logger.i("ModernSettingsEntry: getString 钩子已装(首个设置页进入)")
            }.onFailure {
                Logger.w("ModernSettingsEntry: getString 钩子安装失败: $it")
            }
        }
    }

    /** 最后一个设置页销毁时卸 getString 钩子。 */
    private fun onSettingsUiDestroyed(ui: Any) {
        synchronized(settingsUiLock) {
            activeSettingsUis.remove(ui)
            if (activeSettingsUis.isNotEmpty()) return
            getStringUnhooks.forEach { runCatching { it.unhook() } }
            getStringUnhooks = emptyList()
            Logger.i("ModernSettingsEntry: getString 钩子已卸(设置页全部销毁)")
        }
    }
}
