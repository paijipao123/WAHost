package simple.hook.wahost.plugin

import bsh.Interpreter
import de.robv.android.xposed.XC_MethodHook
import de.robv.android.xposed.XposedBridge
import me.hd.wauxv.data.bean.ConversationBean
import me.hd.wauxv.data.bean.MsgInfoBean
import me.hd.wauxv.data.bean.PayMsgBean
import org.json.JSONObject
import simple.hook.wahost.core.DbCapture
import simple.hook.wahost.core.DexResolver
import simple.hook.wahost.core.Logger
import simple.hook.wahost.core.MsgInfoModel
import simple.hook.wahost.core.SelfInfo
import simple.hook.wahost.core.Targets
import java.io.File
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicReference

/**
 * WA 插件宿主:扫描插件目录 → 为每个插件建独立 BeanShell 解释器 →
 * 注入全局变量与 API prelude → 执行 main.java → 分发生命周期与消息回调。
 *
 * 目录与启停约定与 WA 一致:
 * - 主插件根目录在微信私有目录 files/WAHost/plugins/<插件目录>/(学 WA 的放法,
 *   不受存储重定向隔离影响);/storage/emulated/0/WAHost/plugins 为备用根目录,
 *   两处合并扫描,同名插件以私有目录为准(见 PluginScanner);
 * - 每插件含 info.prop + main.java;目录里存在 disabled.flag 表示禁用;
 * - 插件配置落在各自目录的 config.prop。
 *
 * 回调调用方式参考 Ujhhgtg/WeKit 的 JavaEngine(nameSpace.getMethod + invoke)。
 */
object PluginHost {

    /** 宿主(微信)版本信息,由 HookEntry 在初始化时填入,供全局变量 hostVerName/hostVerCode。 */
    @Volatile var hostVerName: String = ""
    @Volatile var hostVerCode: Int = 0

    private var hostLoader: ClassLoader? = null
    private var resolver: DexResolver? = null

    class LoadedPlugin(
        val entry: PluginEntry,
        val interpreter: Interpreter,
        val bridge: WaApiBridge,
        val config: PluginConfig
    ) {
        /** 该插件注册的全部 hook,onUnload 后由宿主兜底卸载。 */
        val handles: MutableSet<HookHandle> = ConcurrentHashMap.newKeySet()
        /**
         * 事件分发回调的串行锁(解释器非线程安全):onHandleMsg /
         * onClickSendBtn / onMemberChange / onNewFriend / openSettings
         * 共用它串行。生命周期回调(onLoad/onUnload)**不**用这把锁——
         * 锁模型见 invokeCallbackInternal 上方的说明。
         */
        val dispatchLock = Any()
    }

    private val plugins = ConcurrentHashMap<String, LoadedPlugin>()

    // ---- 插件加载线程 ----
    /**
     * 插件加载/卸载专用单线程:eval + onLoad/onUnload 全部在这里串行执行。
     * 背景:触发加载的入口分散在主线程(设置页开关/导入后重载)、消息回调
     * 线程(插件自调 reloadPlugin)与宿主启动线程上;在主线程同步 eval 大
     * 插件+跑联系人查询这类重活会直接 ANR(真机已实证),故所有加载动作
     * 收口到这条线程,调用方只提交不等完成。单线程串行也保证同一插件的
     * 加载/卸载/重载不会并发交错。回调分发(onHandleMsg 等)不在此列,
     * 仍在各自的触发线程上执行,只按 per-plugin 的 dispatchLock 串行
     * (与生命周期回调分开的锁,模型见 invokeCallbackInternal 上方)。
     */
    private val loaderThreadRef = AtomicReference<Thread?>()
    private val loaderExecutor: ExecutorService = Executors.newSingleThreadExecutor { r ->
        Thread(r, "WAHost-PluginLoader").also {
            it.isDaemon = true
            loaderThreadRef.set(it)
        }
    }

    private fun isLoaderThread(): Boolean = Thread.currentThread() === loaderThreadRef.get()

    /** 在加载线程上执行 [block];已在加载线程时直接内联(避免自提交死等)。 */
    private fun runOnLoader(block: () -> Unit) {
        if (isLoaderThread()) {
            block()
        } else {
            loaderExecutor.execute {
                runCatching { block() }
                    .onFailure { Logger.e("PluginHost: 加载线程任务失败", it) }
            }
        }
    }

    fun init(classLoader: ClassLoader, dexResolver: DexResolver?) {
        hostLoader = classLoader
        resolver = dexResolver
        // 注册 dex 桥:让补丁版 bsh 在 ART 上能定义脚本类(见 DexClassBridge)
        DexClassBridge.register()
        // 收款消息分发(onRecvPayMsg):init 在 Targets 定位完成后才被
        // HookEntry 调用,此时 payMsgMethod 已就绪(挂载点同 WeKit
        // JavaScriptingHook:分发方法的 beforeHook)
        hookPayMsg()
    }

    @Volatile
    private var payMsgHooked = false

    /** 挂载收款消息分发:取分发方法 args[0] 反射成 PayMsgBean 后分发给插件。 */
    private fun hookPayMsg() {
        if (payMsgHooked) return
        val method = Targets.payMsgMethod ?: run {
            Logger.i("PluginHost: 收款消息方法未定位,onRecvPayMsg 不可用")
            return
        }
        runCatching {
            XposedBridge.hookMethod(method, object : XC_MethodHook() {
                override fun beforeHookedMethod(param: MethodHookParam) {
                    val origin = param.args.getOrNull(0) ?: return
                    runCatching { dispatchRecvPayMsg(PayMsgBean(origin)) }
                        .onFailure { Logger.w("PluginHost: onRecvPayMsg 分发异常: $it") }
                }
            })
            payMsgHooked = true
            Logger.i("PluginHost: 收款消息分发已挂载($method)")
        }.onFailure { Logger.e("PluginHost: 收款消息挂载失败", it) }
    }

    fun isLoaded(id: String): Boolean = plugins.containsKey(id)
    fun loadedIds(): Set<String> = plugins.keys.toSet()

    // ---- 加载 / 卸载(公开入口只提交到加载线程,实际干活在 do* 里) ----

    fun loadAll() {
        runOnLoader { doLoadAll() }
    }

    private fun doLoadAll() {
        val entries = PluginScanner.scan()
        Logger.i("PluginHost: 扫描到 ${entries.size} 个插件")
        entries.filter { it.enabled }.forEach { entry ->
            runCatching { doLoadPlugin(entry) }
                .onFailure { Logger.e("PluginHost: 加载插件 ${entry.id} 失败", it) }
        }
    }

    fun loadPlugin(entry: PluginEntry) {
        runOnLoader { doLoadPlugin(entry) }
    }

    private fun doLoadPlugin(entry: PluginEntry) {
        val loader = hostLoader ?: run {
            Logger.w("PluginHost: 宿主未初始化,跳过 ${entry.id}")
            return
        }
        if (plugins.containsKey(entry.id)) doUnloadPlugin(entry.id)

        val mainFile = File(entry.dir, "main.java")
        val content = mainFile.readText()
        val config = PluginConfig(entry.dir)
        val interpreter = Interpreter()
        // bsh 2.0b6 没有 addClassLoader:用组合加载器(父=模块自身,委托含宿主)
        // 顶替,让脚本既能加载模块类、宿主(微信)类,也能加载 loadJar/loadDex 的包
        val compositeLoader = CompositeClassLoader(javaClass.classLoader ?: loader)
        compositeLoader.add(loader)
        // dex 桥聚合器挂为委托:bsh 生成的脚本类经它按名可查(见 DexClassBridge)
        DexClassBridge.register()
        DexClassBridge.aggregatorFor(compositeLoader)
        runCatching { interpreter.setClassLoader(compositeLoader) }
        val loadedRef = arrayOfNulls<LoadedPlugin>(1)
        val bridge = WaApiBridge(
            pluginId = entry.id,
            pluginDir = entry.dir,
            config = config,
            hostLoader = loader,
            resolver = resolver,
            interpreterProvider = { loadedRef[0]?.interpreter },
            onHookRegistered = { h -> loadedRef[0]?.handles?.add(h) },
            onAddClassLoader = { cl -> compositeLoader.add(cl) }
        )
        val loaded = LoadedPlugin(entry, interpreter, bridge, config)
        loadedRef[0] = loaded

        initNameSpace(interpreter, entry, bridge)
        interpreter.eval(PRELUDE)
        // main.java 先过 WA 方言预处理器(lambda/${} 插值),失败自动回退原始源码
        DialectPreprocessor.evalCompat(interpreter, content, "${entry.id}/main.java")

        // 先执行 onLoad 再注册进 plugins 表:onLoad 完成前插件对分发
        // 不可见,保证 onLoad(加载线程、无锁)与分发回调(dispatchLock)
        // 永不并发触碰同一解释器(锁模型见 invokeCallbackInternal 上方)。
        invokeLifecycleCallback(loaded, "onLoad", emptyArray(), emptyArray())
        plugins[entry.id] = loaded
        Logger.i("PluginHost: 插件已加载 ${entry.id} (${entry.info.name})")
    }

    fun unloadPlugin(id: String) {
        runOnLoader { doUnloadPlugin(id) }
    }

    private fun doUnloadPlugin(id: String) {
        val loaded = plugins.remove(id) ?: return
        // 已从 plugins 表摘除,不会再有新分发进来;拿 dispatchLock 等
        // 在途分发排空后再执行 onUnload,保证不与分发并发触碰解释器。
        synchronized(loaded.dispatchLock) {
            rawInvokeCallback(loaded, "onUnload", emptyArray(), emptyArray())
        }
        // 兜底:插件自己没卸干净的 hook 由宿主强制卸载
        loaded.handles.forEach { it.unhook() }
        loaded.handles.clear()
        Logger.i("PluginHost: 插件已卸载 $id")
    }

    /**
     * 重载:在加载线程上串行执行卸载+加载。
     * @return true 表示插件存在且已启用、重载已安排(不等加载完成);
     * 插件不存在或被禁用返回 false。旧实现是同步执行完才返回,调用方
     * (设置页主线程/插件回调线程)会被 eval 堵住,故改异步语义。
     */
    fun reloadPlugin(id: String): Boolean {
        val entry = PluginScanner.scan().firstOrNull { it.id == id } ?: return false
        if (!entry.enabled) return false
        runOnLoader {
            doUnloadPlugin(id)
            runCatching { doLoadPlugin(entry) }
                .onFailure { Logger.e("PluginHost: 重载插件 $id 失败", it) }
        }
        return true
    }

    /** 启停(设置页调用):写 disabled.flag(轻量,调用线程同步做),加载/卸载提交到加载线程。 */
    fun setEnabled(id: String, enabled: Boolean) {
        val entry = PluginScanner.scan().firstOrNull { it.id == id } ?: return
        PluginScanner.setEnabled(entry.dir, enabled)
        if (enabled) {
            if (hostLoader != null && !isLoaded(id)) {
                loadPlugin(entry.copy(enabled = true))
            }
        } else {
            unloadPlugin(id)
        }
    }

    /**
     * 调用插件的 openSettings(设置页「插件设置」按钮)。返回是否成功触发。
     * 注意:此入口特意**不**走加载线程——它由设置页在主线程调用,插件的
     * 设置 UI 预期在主线程弹,保持既有行为。回调本身走 dispatchLock 与
     * 消息分发串行(同一解释器不能并发执行)。
     */
    fun openSettings(id: String): Boolean {
        val loaded = plugins[id] ?: return false
        return invokeCallback(loaded, "openSettings", emptyArray(), emptyArray())
    }

    private fun initNameSpace(interpreter: Interpreter, entry: PluginEntry, bridge: WaApiBridge) {
        val app = DexResolver.hostApp()
        val cacheDir = File(app?.cacheDir, "wahost_plugins/${entry.id}").apply { mkdirs() }
        with(interpreter) {
            set("__wahost", bridge)
            set("hostContext", app)
            set("hostVerName", hostVerName)
            set("hostVerCode", hostVerCode)
            set("hostVerClient", "")
            set("moduleVer", 1)
            set("cacheDir", cacheDir.absolutePath)
            set("pluginDir", entry.dir.absolutePath)
            set("pluginId", entry.id)
            set("pluginName", entry.info.name)
            set("pluginAuthor", entry.info.author ?: "")
            set("pluginVersion", entry.info.version ?: "")
            set("pluginUpdateTime", entry.info.updateTime ?: "")
            set("myWxId", runCatching { SelfInfo.wxId }.getOrDefault(""))
        }
    }

    // ---- 回调分发 ----

    fun dispatchHandleMsg(model: MsgInfoModel) {
        if (plugins.isEmpty()) return
        val bean = MsgInfoBean(model)
        plugins.values.forEach { loaded ->
            val ok = invokeCallback(
                loaded, "onHandleMsg",
                arrayOf(bean),
                arrayOf<Class<*>>(Any::class.java)
            ) || invokeCallback(
                loaded, "onHandleMsg",
                arrayOf(bean),
                arrayOf<Class<*>>(MsgInfoBean::class.java)
            )
            if (!ok) {
                // 插件没定义 onHandleMsg 是常态,不打日志
            }
        }
    }

    /** @return 任一插件要求拦截本次发送时为 true。 */
    fun dispatchClickSendBtn(text: String): Boolean {
        var intercept = false
        plugins.values.forEach { loaded ->
            val result = invokeCallbackWithResult(
                loaded, "onClickSendBtn",
                arrayOf(text),
                arrayOf<Class<*>>(String::class.java)
            )
            if (result == true) intercept = true
        }
        return intercept
    }

    fun dispatchMemberChange(type: String, groupWxid: String, userWxid: String) {
        val userName = displayName(userWxid)
        plugins.values.forEach { loaded ->
            invokeCallback(
                loaded, "onMemberChange",
                arrayOf(type, groupWxid, userWxid, userName),
                arrayOf(String::class.java, String::class.java, String::class.java, String::class.java)
            )
        }
    }

    fun dispatchNewFriend(wxid: String, ticket: String, scene: Int, rawContent: String) {
        val info = JSONObject()
        fun attr(name: String): String {
            Regex("$name\\s*=\\s*\"([^\"]*)\"").find(rawContent)?.let { return it.groupValues[1] }
            Regex("<$name>(?:<!\\[CDATA\\[)?(.*?)(?:]]>)?</$name>").find(rawContent)?.let { return it.groupValues[1] }
            return ""
        }
        listOf("fromnickname", "content", "country", "province", "city", "sign", "sex", "alias")
            .forEach { k ->
                val v = attr(if (k == "fromnickname") "fromnickname" else k)
                if (v.isNotEmpty()) info.put(if (k == "fromnickname") "fromNickname" else k, v)
            }
        plugins.values.forEach { loaded ->
            invokeCallback(
                loaded, "onNewFriend",
                arrayOf(wxid, ticket, scene, info),
                arrayOf(String::class.java, String::class.java, Integer.TYPE, JSONObject::class.java)
            )
        }
    }

    /** 分发收款消息回调:onRecvPayMsg(payMsgBean)。 */
    fun dispatchRecvPayMsg(bean: PayMsgBean) {
        if (plugins.isEmpty()) return
        plugins.values.forEach { loaded ->
            if (!invokeCallback(
                    loaded, "onRecvPayMsg",
                    arrayOf(bean), arrayOf<Class<*>>(Any::class.java)
                )
            ) {
                invokeCallback(
                    loaded, "onRecvPayMsg",
                    arrayOf(bean), arrayOf(PayMsgBean::class.java)
                )
            }
        }
    }

    // ---- 菜单回调分发(第五批 UI 家族) ----
    /*
     * WA 菜单语义:菜单构建时宿主逐插件分发 onCreate* 回调,插件在回调内
     * 同步调 add*MenuItem 登记菜单项(仅登记,不做业务);宿主把收集到的
     * 菜单项注入微信真实菜单(WeChatUiHooks),点击时才回调登记的 action。
     *
     * 收集机制:分发前给该插件的 bridge 挂一个 MenuCollectSession,
     * WaApiBridge.add*MenuItem 只在会话存在且种类对上时把菜单项写进
     * 会话(空标题忽略、同插件同次构建同名只留第一项,均按 WA 文档);
     * 分发结束立即摘除会话,回调外调用 add* 一律忽略并打日志。
     * onCreate* 走 dispatchLock(invokeCallback),与消息分发同锁模型;
     * 构建发生在用户长按触发的 UI 线程,回调按 WA 约定只做登记,轻量。
     */

    /** 分发 onCreateChatItemMenu,收集全部插件登记的聊天菜单项。 */
    fun collectChatMenuItems(bean: MsgInfoBean): List<CollectedMenuItem> =
        collectMenuItems(MENU_KIND_CHAT) { loaded ->
            invokeCallback(
                loaded, "onCreateChatItemMenu",
                arrayOf(bean), arrayOf<Class<*>>(Any::class.java)
            )
        }

    /** 分发 onCreateHomePopMenu,收集全部插件登记的主页菜单项。 */
    fun collectHomeMenuItems(): List<CollectedMenuItem> =
        collectMenuItems(MENU_KIND_HOME) { loaded ->
            invokeCallback(
                loaded, "onCreateHomePopMenu",
                emptyArray(), emptyArray()
            )
        }

    /** 分发 onCreateConversationItemMenu,收集全部插件登记的会话菜单项。 */
    fun collectConversationMenuItems(bean: ConversationBean): List<CollectedMenuItem> =
        collectMenuItems(MENU_KIND_CONVERSATION) { loaded ->
            invokeCallback(
                loaded, "onCreateConversationItemMenu",
                arrayOf(bean), arrayOf<Class<*>>(Any::class.java)
            )
        }

    private fun collectMenuItems(
        kind: Int,
        fire: (LoadedPlugin) -> Unit
    ): List<CollectedMenuItem> {
        if (plugins.isEmpty()) return emptyList()
        val out = ArrayList<CollectedMenuItem>()
        plugins.values.forEach { loaded ->
            val session = MenuCollectSession(kind)
            loaded.bridge.menuSession = session
            try {
                fire(loaded)
            } finally {
                loaded.bridge.menuSession = null
            }
            out.addAll(session.items)
        }
        return out
    }

    /**
     * 菜单项点击回调:在插件的 dispatchLock 内执行登记的 action。
     * [arg] 非空 = 带参形态(聊天菜单传 MsgInfoBean、会话菜单传
     * ConversationBean,经 WaAdapters 归一成 Consumer 调用);
     * [arg] 为空 = 主页菜单的无参形态(action 应为 Runnable;
     * 退化形态再试 Consumer.accept(null) 与 bsh 脚本对象的
     * getInterface(Runnable))。
     */
    fun dispatchMenuClick(pluginId: String, action: Any?, arg: Any?) {
        val loaded = plugins[pluginId] ?: run {
            Logger.w("PluginHost: 菜单点击时插件 $pluginId 已不在,忽略")
            return
        }
        synchronized(loaded.dispatchLock) {
            runCatching {
                if (arg != null) {
                    val consumer = WaAdapters.asConsumer(action)
                    if (consumer != null) {
                        consumer.accept(arg)
                    } else {
                        Logger.w("PluginHost: 插件 $pluginId 的菜单 action 无法适配为 Consumer: ${action?.javaClass?.name}")
                    }
                } else {
                    runHomeMenuAction(pluginId, action)
                }
            }.onFailure { Logger.e("PluginHost: 插件 $pluginId 菜单点击回调执行失败", it) }
        }
    }

    /**
     * 无参回调分发(第六批 showDialog 的确定/取消动作用):在插件的
     * dispatchLock 内执行 [action],形态与主页菜单点击同路
     * (Runnable 优先,退化 Consumer.accept(null))。
     */
    fun dispatchCallbackAction(pluginId: String, action: Any?, what: String) {
        val loaded = plugins[pluginId] ?: run {
            Logger.w("PluginHost: $what 回调时插件 $pluginId 已不在,忽略")
            return
        }
        synchronized(loaded.dispatchLock) {
            runCatching { runHomeMenuAction(pluginId, action) }
                .onFailure { Logger.e("PluginHost: 插件 $pluginId $what 回调执行失败", it) }
        }
    }

    /**
     * 带参回调分发(第六批确认框/输入框回调用):在插件的 dispatchLock
     * 内把 [action] 归一为 Consumer 后 accept([arg]);[arg] 可为 null
     * (输入框取消时回传 null),与无参形态严格区分,不走 Runnable 退化。
     */
    fun dispatchConsumerCallback(pluginId: String, action: Any?, arg: Any?, what: String) {
        val loaded = plugins[pluginId] ?: run {
            Logger.w("PluginHost: $what 回调时插件 $pluginId 已不在,忽略")
            return
        }
        synchronized(loaded.dispatchLock) {
            runCatching {
                val consumer = WaAdapters.asConsumer(action)
                if (consumer != null) {
                    consumer.accept(arg)
                } else {
                    Logger.w("PluginHost: 插件 $pluginId 的 $what 回调无法适配为 Consumer: ${action?.javaClass?.name}")
                }
            }.onFailure { Logger.e("PluginHost: 插件 $pluginId $what 回调执行失败", it) }
        }
    }

    private fun runHomeMenuAction(pluginId: String, action: Any?) {
        when {
            action == null ->
                Logger.w("PluginHost: 插件 $pluginId 的主页菜单 action 为空")
            action is Runnable -> action.run()
            else -> {
                // bsh 脚本对象:反射其 getInterface(Runnable) 拿 Proxy 实现
                // (同 WaAdapters 对脚本对象的适配路数)
                val asRunnable = runCatching {
                    val m = action.javaClass.getMethod("getInterface", Class::class.java)
                    m.invoke(action, Runnable::class.java) as? Runnable
                }.getOrNull()
                if (asRunnable != null) {
                    asRunnable.run()
                    return
                }
                val consumer = WaAdapters.asConsumer(action)
                if (consumer != null) {
                    consumer.accept(null)
                } else {
                    Logger.w("PluginHost: 插件 $pluginId 的主页菜单 action 无法适配为 Runnable: ${action.javaClass.name}")
                }
            }
        }
    }

    /** 联系人显示名(尽力而为:查 rcontact 昵称,失败回退 wxid 本身)。 */
    private fun displayName(wxid: String): String {
        return runCatching {
            val cursor = DbCapture.rawQuery(
                "SELECT nickname FROM rcontact WHERE username = ?", arrayOf(wxid)
            ) ?: return wxid
            cursor.use { c ->
                if (c.moveToFirst()) c.getString(0) ?: wxid else wxid
            }
        }.getOrDefault(wxid)
    }

    // ---- 回调调用底层 ----

    private fun invokeCallback(
        loaded: LoadedPlugin,
        name: String,
        args: Array<Any?>,
        types: Array<Class<*>>
    ): Boolean {
        return invokeCallbackInternal(loaded, name, args, types) != NOT_FOUND
    }

    private fun invokeCallbackWithResult(
        loaded: LoadedPlugin,
        name: String,
        args: Array<Any?>,
        types: Array<Class<*>>
    ): Any? {
        val r = invokeCallbackInternal(loaded, name, args, types)
        return if (r === NOT_FOUND) null else r
    }

    private val NOT_FOUND = Any()

    /*
     * 回调锁模型(v11 修订,真机 ANR 实证驱动):
     *
     * - 生命周期(onLoad/onUnload)只在专用单线程 WAHost-PluginLoader 上
     *   执行,加载/卸载/重载天然串行,生命周期之间不需要锁;
     * - onLoad 在插件注册进 plugins 表**之前**执行(exec 顺序见
     *   doLoadPlugin),此时分发线程看不见这个插件,onLoad 不持任何锁——
     *   它里面就算做同步重活(查库/发送),也只堵加载线程自己;
     * - 事件分发(onHandleMsg/onClickSendBtn/onMemberChange/onNewFriend)
     *   与 openSettings 共用 per-plugin 的 dispatchLock 串行(解释器非
     *   线程安全);分发回调本身仍在触发线程同步执行——防撤回靠
     *   onHandleMsg 同步改消息内容,这条语义不能动;
     * - onUnload 先从 plugins 表摘除(不再有新分发),再拿 dispatchLock
     *   等在途分发排空后执行,保证不与分发并发触碰解释器。
     *
     * 旧模型是 onLoad 与分发共用一把插件锁:onLoad 里同步调 sendText
     * (构造 NetScene 时同步写库)卡在连接池上时,等同一把锁的消息分发
     * 线程被一起拖死(v10 ANR)。发送 API 已同步改为异步提交(见
     * WeChatSender.sendExecutor),锁拆分是第二道保险:加载期代码无论
     * 做什么,都不再占用分发要等的锁。
     */

    /** 不加锁的回调调用本体:调用方负责保证该解释器不会被并发触碰。 */
    private fun rawInvokeCallback(
        loaded: LoadedPlugin,
        name: String,
        args: Array<Any?>,
        types: Array<Class<*>>
    ): Any? {
        return runCatching {
            val method = loaded.interpreter.nameSpace.getMethod(name, types)
                ?: return NOT_FOUND
            method.invoke(args, loaded.interpreter)
        }.getOrElse {
            Logger.e("PluginHost: 插件 ${loaded.entry.id} 回调 $name 执行失败", it)
            NOT_FOUND
        }
    }

    /** 事件分发/openSettings 的回调调用:dispatchLock 串行。 */
    private fun invokeCallbackInternal(
        loaded: LoadedPlugin,
        name: String,
        args: Array<Any?>,
        types: Array<Class<*>>
    ): Any? {
        return synchronized(loaded.dispatchLock) {
            rawInvokeCallback(loaded, name, args, types)
        }
    }

    /**
     * 生命周期回调(onLoad):在加载线程上执行,且插件尚未注册进 plugins
     * 表,分发不可能与之并发,故不走 dispatchLock(见上方锁模型)。
     */
    private fun invokeLifecycleCallback(
        loaded: LoadedPlugin,
        name: String,
        args: Array<Any?>,
        types: Array<Class<*>>
    ): Boolean {
        return rawInvokeCallback(loaded, name, args, types) != NOT_FOUND
    }

    /**
     * WA 全局 API 的 prelude:在每个插件解释器里先于 main.java 执行,
     * 把 WA 文档中的全局函数定义为对桥对象 __wahost 的转发。
     * 只用原版 BeanShell 支持的语法(无 lambda / 无字符串插值)。
     */
    private val PRELUDE = """
        log(m) { __wahost.log(m); }
        toast(t) { __wahost.toast(t); }
        notify(a, b) { __wahost.notify(a, b); }
        delay(ms, r) { __wahost.delay(ms, r); }
        eval(code) { return __wahost.eval(code); }
        loadJava(p) { __wahost.loadJava(p); }
        loadJar(p) { __wahost.loadJar(p); }
        loadDex(p) { __wahost.loadDex(p); }
        reloadPlugin() { return __wahost.reloadPlugin(); }
        getTopActivity() { return __wahost.getTopActivity(); }
        getString(k, d) { return __wahost.getString(k, d); }
        putString(k, v) { __wahost.putString(k, v); }
        getStringSet(k, d) { return __wahost.getStringSet(k, d); }
        putStringSet(k, v) { __wahost.putStringSet(k, v); }
        getBoolean(k, d) { return __wahost.getBoolean(k, d); }
        putBoolean(k, v) { __wahost.putBoolean(k, v); }
        getInt(k, d) { return __wahost.getInt(k, d); }
        putInt(k, v) { __wahost.putInt(k, v); }
        getFloat(k, d) { return __wahost.getFloat(k, d); }
        putFloat(k, v) { __wahost.putFloat(k, v); }
        getLong(k, d) { return __wahost.getLong(k, d); }
        putLong(k, v) { __wahost.putLong(k, v); }
        sendText(t, c) { return __wahost.sendText(t, c); }
        sendImage(t, p) { return __wahost.sendImage(t, p); }
        sendImage(t, p, x) {
            if (x instanceof Number) { return __wahost.sendImage(t, p, x.longValue()); }
            return __wahost.sendImageWithAppId(t, p, String.valueOf(x));
        }
        sendVideo(t, p) { return __wahost.sendVideo(t, p); }
        sendQuoteMsg(t, c, m) { return __wahost.sendQuoteMsg(t, c, m); }
        revokeMsg(m) { return __wahost.revokeMsg(m); }
        insertSystemMsg(t, c, tm) { return __wahost.insertSystemMsg(t, c, tm); }
        getFriendList() { return __wahost.getFriendList(); }
        getGroupList() { return __wahost.getGroupList(); }
        getGroupMemberList(g) { return __wahost.getGroupMemberList(g); }
        getDisplayName(w) { return __wahost.getDisplayName(w); }
        getDisplayName(w, r) { return __wahost.getDisplayName(w, r); }
        getFriendName(w) { return __wahost.getFriendName(w); }
        getFriendName(w, r) { return __wahost.getFriendName(w, r); }
        getFriendDisplayName(w) { return __wahost.getFriendDisplayName(w); }
        getFriendDisplayName(w, r) { return __wahost.getFriendDisplayName(w, r); }
        getFriendNickName(w) { return __wahost.getFriendNickName(w); }
        getFriendRemarkName(w) { return __wahost.getFriendRemarkName(w); }
        getGroupMemberCount(g) { return __wahost.getGroupMemberCount(g); }
        getAvatarUrl(u) { return __wahost.getAvatarUrl(u); }
        getAvatarUrl(u, b) { return __wahost.getAvatarUrl(u, b); }
        getOfficialList() { return __wahost.getOfficialList(); }
        getContactLabelList() { return __wahost.getContactLabelList(); }
        getContactByLabelId(i) { return __wahost.getContactByLabelId(i); }
        getContactByLabelName(n) { return __wahost.getContactByLabelName(n); }
        getImgFlagRaw(u) { return __wahost.getImgFlagRaw(u); }
        queryHistoryMsg(t, st, asc, c) { return __wahost.queryHistoryMsg(t, st, asc, c); }
        verifyUser(w, tk, s) { __wahost.verifyUser(w, tk, s); }
        verifyUser(w, tk, s, p) { __wahost.verifyUser(w, tk, s, p); }
        addChatroomMember(r, m) { if (m instanceof java.util.List) { __wahost.addChatroomMemberList(r, m, null); } else { __wahost.addChatroomMemberOne(r, String.valueOf(m), null); } }
        addChatroomMember(r, m, reason) { if (m instanceof java.util.List) { __wahost.addChatroomMemberList(r, m, reason); } else { __wahost.addChatroomMemberOne(r, String.valueOf(m), reason); } }
        inviteChatroomMember(r, m) { if (m instanceof java.util.List) { __wahost.inviteChatroomMemberList(r, m, null); } else { __wahost.inviteChatroomMemberOne(r, String.valueOf(m), null); } }
        inviteChatroomMember(r, m, reason) { if (m instanceof java.util.List) { __wahost.inviteChatroomMemberList(r, m, reason); } else { __wahost.inviteChatroomMemberOne(r, String.valueOf(m), reason); } }
        delChatroomMember(r, m) { if (m instanceof java.util.List) { __wahost.delChatroomMemberList(r, m); } else { __wahost.delChatroomMemberOne(r, String.valueOf(m)); } }
        modifyContactLabelList(u, l) { if (l instanceof java.util.List) { __wahost.modifyContactLabelListNames(u, l); } else { __wahost.modifyContactLabelList(u, String.valueOf(l)); } }
        get(u, h, cb) { __wahost.httpGet(u, h, cb); }
        get(u, h, t, cb) { __wahost.httpGet(u, h, t, cb); }
        post(u, p, h, cb) { __wahost.httpPost(u, p, h, cb); }
        post(u, p, h, t, cb) { __wahost.httpPost(u, p, h, t, cb); }
        getDuration(p) { return __wahost.getDuration(p); }
        mp3ToSilk(a, b) { return __wahost.mp3ToSilk(a, b); }
        mp3ToSilk(a, b, hz) { return __wahost.mp3ToSilk(a, b, hz); }
        silkToMp3(a, b) { return __wahost.silkToMp3(a, b); }
        silkToMp3(a, b, hz) { return __wahost.silkToMp3(a, b, hz); }
        uploadDeviceStep(s) { __wahost.uploadDeviceStep(s); }
        downloadImg(a, b, c, d) { __wahost.downloadImg(a, b, c, d); }
        downloadImg(img, p) { __wahost.downloadImgBean(img, p); }
        sendEmoji(t, p) { return __wahost.sendEmoji(t, p); }
        sendEmoji(t, p, m) { return __wahost.sendEmoji(t, p, m.longValue()); }
        sendVoice(t, p) { return __wahost.sendVoice(t, p); }
        sendVoice(t, p, d) { return __wahost.sendVoice(t, p, d.intValue()); }
        sendLocation(t, j) { return __wahost.sendLocationJson(t, j); }
        sendLocation(t, a, b, c, d, e) { return __wahost.sendLocation(t, a, b, c, d, e); }
        sendShareCard(t, w) { return __wahost.sendShareCard(t, w); }
        sendPat(t, w) { return __wahost.sendPat(t, w); }
        sendMediaMsg(t, m, a) { return __wahost.sendMediaMsg(t, m, a); }
        shareFile(t, ti, p, a) { return __wahost.shareFile(t, ti, p, a); }
        shareWebpage(t, ti, d, u, th, a) { return __wahost.shareWebpage(t, ti, d, u, th, a); }
        shareVideo(t, ti, d, u, th, a) { return __wahost.shareVideo(t, ti, d, u, th, a); }
        shareText(t, tx, a) { return __wahost.shareText(t, tx, a); }
        shareMusic(t, ti, d, u, du, th, a) { return __wahost.shareMusic(t, ti, d, u, du, th, a); }
        shareMusicVideo(t, ti, d, u, du, s, dur, l, th, a) { return __wahost.shareMusicVideo(t, ti, d, u, du, s, dur, l, th, a); }
        shareMiniProgram(t, ti, d, un, p, th, a) { return __wahost.shareMiniProgram(t, ti, d, un, p, th, a); }
        download(u, p, h, cb) { __wahost.download(u, p, h, cb); }
        download(u, p, h, t, cb) { __wahost.download(u, p, h, t, cb); }
        getTargetTalker() { return __wahost.getTargetTalker(); }
        getLoginWxid() { return __wahost.getLoginWxid(); }
        getLoginAlias() { return __wahost.getLoginAlias(); }
        findClassList(s) { return __wahost.findClassList(s); }
        findMemberList(s) { return __wahost.findMemberList(s); }
        hookBefore(m, cb) { return __wahost.hookBefore(m, cb); }
        hookAfter(m, cb) { return __wahost.hookAfter(m, cb); }
        hookReplace(m, f) { return __wahost.hookReplace(m, f); }
        unhook(h) { __wahost.unhook(h); }
        firstMethod(o, n) { return __wahost.firstMethod(o, n); }
        firstMethod(o, n, pc) { return __wahost.firstMethod(o, n, pc); }
        firstConstructor(o, pc) { return __wahost.firstConstructor(o, pc); }
        firstField(o, n) { return __wahost.firstField(o, n); }
        invokeMethod(o, n) { return __wahost.invokeMethod(o, n); }
        invokeMethod(o, n, a) {
            if (a instanceof Number) { return __wahost.invokeMethod(o, n, a.intValue()); }
            return __wahost.invokeMethod(o, n, a);
        }
        invokeMethod(o, n, pc, ps) { return __wahost.invokeMethod(o, n, pc, ps); }
        createInstance(o, pc) { return __wahost.createInstance(o, pc); }
        createInstance(o, pc, ps) { return __wahost.createInstance(o, pc, ps); }
        getField(o, n) { return __wahost.getField(o, n); }
        setField(o, n, v) { __wahost.setField(o, n, v); }
        // 第四批:朋友圈 / appmsg XML 变体 / sendText 回调形态 / 快照(桩) /
        // 菜单(第五批已转正,见 collectMenuItems) / NetScene 直送。
        // uploadText 单参按 JSONObject 分流
        // (bsh 函数只按参数个数重载,与 sendImage 三参同款处理);
        // evalSnapshot 按 String / InputStream 分流。
        sendText(t, c, cb) { return __wahost.sendTextCb(t, c, cb); }
        sendXmlMsg(t, x) { return __wahost.sendXmlMsg(t, x); }
        sendCipherMsg(t, ti, c) { return __wahost.sendCipherMsg(t, ti, c); }
        sendNoteMsg(t, c) { return __wahost.sendNoteMsg(t, c); }
        sendAppBrandMsg(t, ti, p, g) { return __wahost.sendAppBrandMsg(t, ti, p, g); }
        uploadText(x) {
            if (x instanceof org.json.JSONObject) { return __wahost.uploadTextJson(x); }
            return __wahost.uploadText(x);
        }
        uploadText(c, s, n) { return __wahost.uploadText(c, s, n); }
        uploadTextAndPicList(j) { return __wahost.uploadTextAndPicListJson(j); }
        uploadTextAndPicList(c, p) { return __wahost.uploadTextAndPicList(c, p, null, null); }
        uploadTextAndPicList(c, p, s, n) { return __wahost.uploadTextAndPicList(c, p, s, n); }
        compileSnapshot(p) { __wahost.compileSnapshot(p); }
        evalSnapshot(p) {
            if (p instanceof java.io.InputStream) { __wahost.evalSnapshotStream(p); }
            else { __wahost.evalSnapshot(p); }
        }
        addChatItemMenuItem(t, i, a) { __wahost.addChatItemMenuItem(t, i, a); }
        addHomePopMenuItem(t, i, a) { __wahost.addHomePopMenuItem(t, i, a); }
        addConversationItemMenuItem(t, a) { __wahost.addConversationItemMenuItem(t, a); }
        sendNetScene(s) { __wahost.sendNetScene(s); }
        addToQueue(s) { __wahost.sendNetScene(s); }
        // 第五批:UI 辅助(输入框读写;当前会话的 WA 名是 getTargetTalker,
        // getCurrentTalker 为同义别名)
        getInputText() { return __wahost.getInputText(); }
        setInputText(t) { return __wahost.setInputText(t); }
        getCurrentTalker() { return __wahost.getCurrentTalker(); }
        // 第六批:UI 家族扩容 —— 页面打开(微信内部显式组件,类名/extra
        // 移植 WeKit WeApi 与 FAB 预设)/ 当前界面查询 / 对话框(回调经
        // PluginHost 分发)/ 会话 UI 状态(置顶/免打扰/清未读/未读数;
        // getUnreadCount/getTotalUnreadCount/getChatInfo 为宿主自创)
        openChat(t) { return __wahost.openChat(t); }
        openContactInfo(w) { return __wahost.openContactInfo(w); }
        openContactSettings(w) { return __wahost.openContactSettings(w); }
        openUserMoments(w) { return __wahost.openUserMoments(w); }
        openMoments() { return __wahost.openMoments(); }
        openScan() { return __wahost.openScan(); }
        openWeChatSettings() { return __wahost.openWeChatSettings(); }
        openFavorites() { return __wahost.openFavorites(); }
        openFinder() { return __wahost.openFinder(); }
        openAddFriends() { return __wahost.openAddFriends(); }
        openActivity(c) { return __wahost.openActivity(c, null); }
        openActivity(c, e) { return __wahost.openActivity(c, e); }
        getCurrentActivity() { return __wahost.getCurrentActivityName(); }
        isInChat() { return __wahost.isInChat(); }
        getCurrentPage() { return __wahost.getCurrentPage(); }
        isForeground() { return __wahost.isForeground(); }
        showDialog(t, c, ok, cancel) { return __wahost.showDialog(t, c, ok, cancel); }
        showConfirmDialog(t, c, cb) { return __wahost.showConfirmDialog(t, c, cb); }
        showInputDialog(t, h, cb) { return __wahost.showInputDialog(t, h, cb); }
        setConversationTop(t, top) { return __wahost.setConversationTop(t, top); }
        isConversationTop(t) { return __wahost.isConversationTop(t); }
        setConversationDnd(t, d) { return __wahost.setConversationDnd(t, d); }
        isConversationDnd(t) { return __wahost.isConversationDnd(t); }
        markConversationRead(t) { return __wahost.markConversationRead(t); }
        markAllConversationsRead() { return __wahost.markAllConversationsRead(); }
        getUnreadCount(t) { return __wahost.getUnreadCount(t); }
        getTotalUnreadCount() { return __wahost.getTotalUnreadCount(); }
        getChatInfo(t) { return __wahost.getChatInfo(t); }
    """.trimIndent()
}

/** 菜单种类标识(菜单收集会话与 add* 登记的对应关系)。 */
const val MENU_KIND_CHAT = 1
const val MENU_KIND_HOME = 2
const val MENU_KIND_CONVERSATION = 3

/** 一次菜单构建中,某插件经 add*MenuItem 登记的一个菜单项(action 为脚本回调对象,点击时才经 PluginHost.dispatchMenuClick 调用)。 */
class CollectedMenuItem(
    val pluginId: String,
    val title: String,
    val icon: String?,
    val action: Any?
)

/**
 * 菜单收集会话:PluginHost 分发 onCreate* 回调期间挂在该插件的
 * WaApiBridge 上,add*MenuItem 只在会话内登记;分发结束即摘除。
 * items 只在分发线程(持 dispatchLock)内读写,无需并发容器。
 */
class MenuCollectSession(val kind: Int) {
    val items: MutableList<CollectedMenuItem> = ArrayList()
}
