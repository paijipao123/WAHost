package simple.hook.webox.plugin

import bsh.Interpreter
import de.robv.android.xposed.XC_MethodHook
import de.robv.android.xposed.XposedBridge
import me.hd.wauxv.data.bean.ConversationBean
import me.hd.wauxv.data.bean.MsgInfoBean
import me.hd.wauxv.data.bean.PayMsgBean
import me.hd.wauxv.data.bean.RedPacketBean
import org.json.JSONObject
import simple.hook.webox.core.DbCapture
import simple.hook.webox.core.DexResolver
import simple.hook.webox.core.Logger
import simple.hook.webox.core.MsgInfoModel
import simple.hook.webox.core.Reflect
import simple.hook.webox.core.SelfInfo
import simple.hook.webox.core.Targets
import simple.hook.webox.core.WeChatEventExt
import simple.hook.webox.core.WeChatRedPacket
import simple.hook.webox.core.WeChatSnsGuard
import java.io.File
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicReference

/**
 * 生态插件宿主:扫描插件目录 → 为每个插件建独立 BeanShell 解释器 →
 * 注入全局变量与 API prelude → 执行 main.java → 分发生命周期与消息回调。
 *
 * 目录与启停约定与 生态一致:
 * - 主插件根目录在微信私有目录 files/WeBox/plugins/<插件目录>/(沿用既有生态的放法,
 *   不受存储重定向隔离影响);/storage/emulated/0/WeBox/plugins 为备用根目录,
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
        val bridge: ApiBridge,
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

        /**
         * 该插件是否声明了 onBindChatItem(第七批):首次分发时按
         * 命名空间探测并缓存(插件方法表在加载后即固定,运行时再
         * eval 新增方法的极端情况不刷新此标记)。
         */
        @Volatile
        var bindChatItemDeclared: Boolean? = null

        /** 该插件是否声明了 onBindConversationItem(第九批 G,探测/缓存同上)。 */
        @Volatile
        var bindConversationItemDeclared: Boolean? = null

        /** 该插件是否声明了 onProfilePage(第九批 G,探测/缓存同上)。 */
        @Volatile
        var profilePageDeclared: Boolean? = null
    }

    private val plugins = ConcurrentHashMap<String, LoadedPlugin>()

    // ---- 宿主 UI 锚点(插件面板该开在哪个窗口) ----
    // 平板微信是双栏布局,插件用 getTopActivity() 自己找顶层
    // Activity 会找错栏(面板开到左栏去)。插件管理弹窗显示时
    // 由 SettingsInjector 把宿主 Activity 记进来,ApiBridge
    // .getTopActivity() 优先返回它;Activity 已销毁自动失效。
    @Volatile
    private var uiHostActivityRef: java.lang.ref.WeakReference<android.app.Activity>? = null

    fun setUiHostActivity(activity: android.app.Activity?) {
        uiHostActivityRef = activity?.let { java.lang.ref.WeakReference(it) }
    }

    fun uiHostActivity(): android.app.Activity? {
        val activity = uiHostActivityRef?.get() ?: return null
        return if (activity.isFinishing || activity.isDestroyed) null else activity
    }

    /**
     * 当前最上层 Activity:宿主 UI 锚点优先,没有锚点时回退
     * ActivityThread 扫描(与 ApiBridge.getTopActivity 同语义)。
     * 锚点会被管理弹窗的 dismiss 清掉,而导入后重开管理弹窗的
     * 时序里旧弹窗的 dismiss 可能晚到、把新锚点误清——只认锚点
     * 的调用方(openMyPage)就会静默失败,故必须带回退。
     */
    fun resolveTopActivity(): android.app.Activity? {
        uiHostActivity()?.let { return it }
        return runCatching {
            val at = Class.forName("android.app.ActivityThread")
                .getMethod("currentActivityThread").invoke(null) ?: return null
            @Suppress("UNCHECKED_CAST")
            val activities = Reflect.getField(at, "mActivities") as? Map<Any, Any>
                ?: return null
            for (record in activities.values) {
                val paused = Reflect.getField(record, "paused") as? Boolean ?: true
                if (!paused) {
                    return Reflect.getField(record, "activity") as? android.app.Activity
                }
            }
            null
        }.getOrNull()
    }

    // ---- 插件整页打开通道(双模式:小面板 / 整页) ----
    // 整页的宿主 UI 在 SettingsInjector 里,它挂载时把打开函数注册
    // 进来;插件侧经 ApiBridge.openMyPage() 调到这里,实现"面板里
    // 点按钮跳整页"(插件自己决定何时升级到整页)。
    @Volatile
    var pageOpener: ((String) -> Boolean)? = null

    /** 打开指定插件的整页界面;宿主 UI 未就绪/插件没整页返回 false。 */
    fun openPluginPage(id: String): Boolean =
        runCatching { pageOpener?.invoke(id) ?: false }.getOrDefault(false)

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
        Thread(r, "WeBox-PluginLoader").also {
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
        // 系统事件监听(第十批:剪贴板/屏幕/网络/电量 → 插件回调);
        // hostApp 未就绪时内部会延迟重试,不会硬崩
        WeChatEventExt.install()
        // 朋友圈删除分发(第十一批):WeChatSnsGuard 在删除瞬间抓的
        // 快照经这里转成插件回调 onSnsDelete / onSnsCommentDelete
        WeChatSnsGuard.snsDeleteListener = { id, snap -> dispatchSnsDelete(id, snap) }
        WeChatSnsGuard.snsCommentDeleteListener = { id, snap ->
            dispatchSnsCommentDelete(id, snap)
        }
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
        val bridge = ApiBridge(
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
        // main.java 先过 脚本方言预处理器(lambda/${} 插值),失败自动回退原始源码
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

    /**
     * 供 ApiBridge 的 Java 侧监听器回调插件方法(插件 UI 的点击等事件):
     * 走与 openSettings 相同的健康路径(method.invoke 带真 interpreter)。
     * 脚本对象转接口((X) this)在 Android 上经 java.lang.reflect.Proxy 分发时
     * interpreter 为 null,方法内一赋值就 NPE 闪退(2026-11-29 真机实证),
     * 故点击一律经此入口,不要在插件里用 (Listener) this。
     */
    fun invokePluginMethod(
        pluginId: String,
        name: String,
        args: Array<Any?>,
        types: Array<Class<*>>
    ): Boolean {
        val loaded = plugins[pluginId] ?: return false
        return invokeCallback(loaded, name, args, types)
    }

    private fun initNameSpace(interpreter: Interpreter, entry: PluginEntry, bridge: ApiBridge) {
        val app = DexResolver.hostApp()
        val cacheDir = File(app?.cacheDir, "webox_plugins/${entry.id}").apply { mkdirs() }
        with(interpreter) {
            set("__webox", bridge)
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
        // 第八批:红包消息额外分发 onRecvRedPacket(类型判定与解析
        // 在 WeChatRedPacket,口径同 WeKit MessageType.isRedPacket)
        if (bean.isRedBag()) {
            runCatching { WeChatRedPacket.beanFrom(model) }
                .getOrNull()?.let { dispatchRecvRedPacket(it) }
        }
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

    /** 分发红包消息回调:onRecvRedPacket(redPacketBean)(第八批)。 */
    fun dispatchRecvRedPacket(bean: RedPacketBean) {
        if (plugins.isEmpty()) return
        plugins.values.forEach { loaded ->
            if (!invokeCallback(
                    loaded, "onRecvRedPacket",
                    arrayOf(bean), arrayOf<Class<*>>(Any::class.java)
                )
            ) {
                invokeCallback(
                    loaded, "onRecvRedPacket",
                    arrayOf(bean), arrayOf(RedPacketBean::class.java)
                )
            }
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

    // ---- 第十批:全局共享 KV / 插件间广播 / 系统事件分发 / 跨插件调用 ----

    /**
     * 全局共享 KV:所有插件共用一张表(进程内 ConcurrentHashMap),
     * 给插件间传状态用;插件私有配置仍走各自的 PluginConfig。
     * value 为 null 的 set 等价 remove(ConcurrentHashMap 不存 null)。
     */
    private val sharedKv = ConcurrentHashMap<String, Any>()

    fun setSharedValue(key: String, value: Any?) {
        if (value == null) sharedKv.remove(key) else sharedKv[key] = value
    }

    fun getSharedValue(key: String): Any? = sharedKv[key]

    fun removeSharedValue(key: String): Any? = sharedKv.remove(key)

    fun sharedKeys(): Set<String> = sharedKv.keys.toSet()

    fun clearSharedValues() {
        sharedKv.clear()
    }

    /** 插件间广播入口:除发送方外,所有已加载插件都会收到 onPluginBroadcast。 */
    fun broadcastToPlugins(fromId: String, action: String, data: Any?) {
        dispatchPluginBroadcast(fromId, action, data)
    }

    /** 分发 onPluginBroadcast(fromId, action, data);发送方不收自己的广播。 */
    fun dispatchPluginBroadcast(fromId: String, action: String, data: Any?) {
        if (plugins.isEmpty()) return
        plugins.values.forEach { loaded ->
            if (loaded.entry.id == fromId) return@forEach
            invokeCallback(
                loaded, "onPluginBroadcast",
                arrayOf(fromId, action, data),
                arrayOf(String::class.java, String::class.java, Any::class.java)
            )
        }
    }

    /** 分发 onClipboardChange(text):剪贴板主剪辑变化(WeChatEventExt 触发)。 */
    fun dispatchClipboardChange(text: String) {
        if (plugins.isEmpty()) return
        plugins.values.forEach { loaded ->
            invokeCallback(
                loaded, "onClipboardChange",
                arrayOf(text), arrayOf<Class<*>>(String::class.java)
            )
        }
    }

    /** 分发 onScreenOn():屏幕点亮。 */
    fun dispatchScreenOn() {
        if (plugins.isEmpty()) return
        plugins.values.forEach { loaded ->
            invokeCallback(loaded, "onScreenOn", emptyArray(), emptyArray())
        }
    }

    /** 分发 onScreenOff():屏幕熄灭。 */
    fun dispatchScreenOff() {
        if (plugins.isEmpty()) return
        plugins.values.forEach { loaded ->
            invokeCallback(loaded, "onScreenOff", emptyArray(), emptyArray())
        }
    }

    /** 分发 onNetworkChange(type):网络类型变化(wifi/mobile/none/other)。 */
    fun dispatchNetworkChange(type: String) {
        if (plugins.isEmpty()) return
        plugins.values.forEach { loaded ->
            invokeCallback(
                loaded, "onNetworkChange",
                arrayOf(type), arrayOf<Class<*>>(String::class.java)
            )
        }
    }

    /** 分发 onSnsDelete(snsId, snapshot):一条朋友圈被删除(第十一批,快照为删除瞬间的整行 Map)。 */
    fun dispatchSnsDelete(snsId: Long, snapshot: Map<String, Any?>) {
        if (plugins.isEmpty()) return
        plugins.values.forEach { loaded ->
            if (!invokeCallback(
                    loaded, "onSnsDelete",
                    arrayOf(snsId, snapshot),
                    arrayOf<Class<*>>(java.lang.Long.TYPE, Any::class.java)
                )
            ) {
                invokeCallback(
                    loaded, "onSnsDelete",
                    arrayOf(snsId, snapshot),
                    arrayOf<Class<*>>(Any::class.java, Any::class.java)
                )
            }
        }
    }

    /** 分发 onSnsCommentDelete(snsId, snapshot):一条朋友圈评论被删除(第十一批,快照含 contentText)。 */
    fun dispatchSnsCommentDelete(snsId: Long, snapshot: Map<String, Any?>) {
        if (plugins.isEmpty()) return
        plugins.values.forEach { loaded ->
            if (!invokeCallback(
                    loaded, "onSnsCommentDelete",
                    arrayOf(snsId, snapshot),
                    arrayOf<Class<*>>(java.lang.Long.TYPE, Any::class.java)
                )
            ) {
                invokeCallback(
                    loaded, "onSnsCommentDelete",
                    arrayOf(snsId, snapshot),
                    arrayOf<Class<*>>(Any::class.java, Any::class.java)
                )
            }
        }
    }

    /** 分发 onBatteryChange(level, isCharging):电量百分比/充电态变化。 */
    fun dispatchBatteryChange(level: Int, charging: Boolean) {
        if (plugins.isEmpty()) return
        plugins.values.forEach { loaded ->
            invokeCallback(
                loaded, "onBatteryChange",
                arrayOf(level, charging),
                arrayOf(Integer.TYPE, java.lang.Boolean.TYPE)
            )
        }
    }

    /**
     * 跨插件方法调用:在目标插件解释器里调用其全局方法并回传结果。
     * 签名匹配先按全 Object 试(脚本无类型参数最常见),未命中再按
     * 实参运行时类型试;目标未加载/方法不存在/执行失败返回 null
     * (失败细节在 rawInvokeCallback 里已打日志)。走目标插件的
     * dispatchLock,与它的事件分发串行。
     */
    fun callPluginMethod(pluginId: String, method: String, args: Array<Any?>): Any? {
        val loaded = plugins[pluginId] ?: return null
        val anyTypes: Array<Class<*>> = Array(args.size) { Any::class.java }
        val first = invokeCallbackInternal(loaded, method, args, anyTypes)
        if (first !== NOT_FOUND) return first
        val realTypes: Array<Class<*>> =
            args.map { it?.javaClass ?: Any::class.java }.toTypedArray()
        if (realTypes.contentEquals(anyTypes)) return null
        val second = invokeCallbackInternal(loaded, method, args, realTypes)
        return if (second === NOT_FOUND) null else second
    }

    // ---- 聊天条目绑定回调分发(第七批聊天界面家族) ----
    /*
     * onBindChatItem(view, msgInfoBean):聊天页每条消息的 item
     * view 绑定完成时由 WeChatChatItemHooks 分发。与其他事件回调
     * 的两点关键差异:
     * - **不走 dispatchLock**:绑定发生在列表滚动的主线程高频路径
     *   上,持锁串行会把慢插件的耗时摊到滚动帧里;且回调契约只许
     *   轻量 view 操作。代价:同一解释器可能与另一线程上的事件
     *   回调并发执行(BeanShell 每次 invoke 有独立调用帧,风险限于
     *   插件自有全局变量的竞态),插件文档已注明不要在此回调里
     *   依赖跨回调共享状态、不要做查库/网络/同步发送等重活。
     * - **先探测后分发**:hasBindChatItemListeners 供挂载层做快速
     *   路径判断——没有任何插件声明该回调时,挂载层连 View/消息
     *   对象的反射解出都不做。探测结果按插件缓存(bindChatItem
     *   Declared),签名形态与 dispatchHandleMsg 同序:先
     *   (Object, Object) 再 (View, MsgInfoBean)。
     */

    private val bindFailCounts = ConcurrentHashMap<String, java.util.concurrent.atomic.AtomicLong>()

    /** 插件是否声明了 onBindChatItem(结果缓存进 LoadedPlugin)。 */
    private fun declaresBindChatItem(loaded: LoadedPlugin): Boolean {
        loaded.bindChatItemDeclared?.let { return it }
        val declared = runCatching {
            val ns = loaded.interpreter.nameSpace
            ns.getMethod(
                "onBindChatItem",
                arrayOf<Class<*>>(Any::class.java, Any::class.java)
            ) != null || ns.getMethod(
                "onBindChatItem",
                arrayOf<Class<*>>(android.view.View::class.java, MsgInfoBean::class.java)
            ) != null
        }.getOrDefault(false)
        loaded.bindChatItemDeclared = declared
        return declared
    }

    /** 是否有任一已加载插件声明了 onBindChatItem(挂载层快速路径)。 */
    fun hasBindChatItemListeners(): Boolean {
        if (plugins.isEmpty()) return false
        return plugins.values.any { declaresBindChatItem(it) }
    }

    /** 分发 onBindChatItem:只发给声明了该回调的插件,不持 dispatchLock,异常吞掉并按插件节流打日志。 */
    fun dispatchBindChatItem(view: android.view.View, bean: MsgInfoBean) {
        if (plugins.isEmpty()) return
        plugins.values.forEach { loaded ->
            if (!declaresBindChatItem(loaded)) return@forEach
            runCatching {
                val ns = loaded.interpreter.nameSpace
                val method = ns.getMethod(
                    "onBindChatItem",
                    arrayOf<Class<*>>(Any::class.java, Any::class.java)
                ) ?: ns.getMethod(
                    "onBindChatItem",
                    arrayOf<Class<*>>(android.view.View::class.java, MsgInfoBean::class.java)
                ) ?: return@forEach
                method.invoke(arrayOf(view, bean), loaded.interpreter)
            }.onFailure {
                val counter = bindFailCounts.getOrPut(loaded.entry.id) {
                    java.util.concurrent.atomic.AtomicLong(0)
                }
                val n = counter.incrementAndGet()
                if (n == 1L || n % 100L == 0L) {
                    Logger.e(
                        "PluginHost: 插件 ${loaded.entry.id} 回调 onBindChatItem 执行失败(第 $n 次)",
                        it
                    )
                }
            }
        }
    }

    // ---- 界面美化回调分发(第九批 G:onBindConversationItem / onProfilePage) ----
    /*
     * 与 onBindChatItem 同模型:先探测后分发(挂载层快速路径)、
     * 不走 dispatchLock、异常按插件节流打日志。签名形态与
     * dispatchHandleMsg 同序:先 (Object, ...) 再具体类型。
     * onBindSnsItem(朋友圈条目绑定)未实现:SNS 时间线适配器的
     * 绑定方法在 WeKit/WeChatKit 里均无定位证据(WeKit 的朋友圈
     * 条目处理都从其他 hook 拿到的 View 里反解 SnsInfo,从不挂
     * 适配器绑定点),不硬凑。
     */

    /** 命名空间里是否声明了指定签名组中的任一形态(绑定回调探测共用)。 */
    private fun declaresAny(
        loaded: LoadedPlugin,
        name: String,
        signatures: List<Array<Class<*>>>
    ): Boolean = runCatching {
        val ns = loaded.interpreter.nameSpace
        signatures.any { ns.getMethod(name, it) != null }
    }.getOrDefault(false)

    /** 绑定类回调的实际分发:找到首个命中的签名 invoke,失败节流打日志。 */
    private fun dispatchBindCallback(
        loaded: LoadedPlugin,
        name: String,
        signatures: List<Array<Class<*>>>,
        args: Array<Any?>
    ) {
        runCatching {
            val ns = loaded.interpreter.nameSpace
            val method = signatures.firstNotNullOfOrNull { ns.getMethod(name, it) }
                ?: return
            method.invoke(args, loaded.interpreter)
        }.onFailure {
            val counter = bindFailCounts.getOrPut(loaded.entry.id) {
                java.util.concurrent.atomic.AtomicLong(0)
            }
            val n = counter.incrementAndGet()
            if (n == 1L || n % 100L == 0L) {
                Logger.e("PluginHost: 插件 ${loaded.entry.id} 回调 $name 执行失败(第 $n 次)", it)
            }
        }
    }

    private val bindConversationSignatures: List<Array<Class<*>>> = listOf(
        arrayOf<Class<*>>(Any::class.java, Any::class.java),
        arrayOf<Class<*>>(android.view.View::class.java, ConversationBean::class.java)
    )

    private fun declaresBindConversationItem(loaded: LoadedPlugin): Boolean {
        loaded.bindConversationItemDeclared?.let { return it }
        val declared = declaresAny(loaded, "onBindConversationItem", bindConversationSignatures)
        loaded.bindConversationItemDeclared = declared
        return declared
    }

    /** 是否有任一已加载插件声明了 onBindConversationItem(挂载层快速路径)。 */
    fun hasBindConversationItemListeners(): Boolean {
        if (plugins.isEmpty()) return false
        return plugins.values.any { declaresBindConversationItem(it) }
    }

    /** 分发 onBindConversationItem(view, conversationBean):只发给声明了的插件。 */
    fun dispatchBindConversationItem(view: android.view.View, bean: ConversationBean) {
        if (plugins.isEmpty()) return
        plugins.values.forEach { loaded ->
            if (!declaresBindConversationItem(loaded)) return@forEach
            dispatchBindCallback(
                loaded, "onBindConversationItem", bindConversationSignatures, arrayOf(view, bean)
            )
        }
    }

    private val profilePageSignatures: List<Array<Class<*>>> = listOf(
        arrayOf<Class<*>>(Any::class.java),
        arrayOf<Class<*>>(android.view.View::class.java)
    )

    private fun declaresProfilePage(loaded: LoadedPlugin): Boolean {
        loaded.profilePageDeclared?.let { return it }
        val declared = declaresAny(loaded, "onProfilePage", profilePageSignatures)
        loaded.profilePageDeclared = declared
        return declared
    }

    /** 是否有任一已加载插件声明了 onProfilePage(挂载层快速路径)。 */
    fun hasProfilePageListeners(): Boolean {
        if (plugins.isEmpty()) return false
        return plugins.values.any { declaresProfilePage(it) }
    }

    /** 分发 onProfilePage(view):只发给声明了的插件。 */
    fun dispatchProfilePage(view: android.view.View) {
        if (plugins.isEmpty()) return
        plugins.values.forEach { loaded ->
            if (!declaresProfilePage(loaded)) return@forEach
            dispatchBindCallback(loaded, "onProfilePage", profilePageSignatures, arrayOf(view))
        }
    }

    // ---- 插件整页界面托管(第九批 H) ----
    /*
     * 插件约定(二选一,onCreatePage 优先):
     * - onCreatePage():插件自建整页 View 返回,宿主把它嵌入页面容器;
     * - buildPage(container):宿主给一个空容器,插件往里加视图
     *   (若方法本身返回 View 且容器仍为空,则用其返回值)。
     * 调用走 dispatchLock(invokeCallbackWithResult,与 openSettings
     * 同路径同线程——由设置页主线程调用,插件建 View 的线程正确)。
     * 页面内容(调参/存 config)全归插件,宿主只提供容器与标题栏。
     */

    /** 插件是否声明了整页界面方法(onCreatePage / buildPage 任一)。 */
    fun pluginHasPage(id: String): Boolean {
        val loaded = plugins[id] ?: return false
        return declaresAny(loaded, "onCreatePage", listOf(emptyArray<Class<*>>())) ||
            declaresAny(
                loaded, "buildPage",
                listOf(
                    arrayOf<Class<*>>(android.view.ViewGroup::class.java),
                    arrayOf<Class<*>>(Any::class.java)
                )
            )
    }

    /**
     * 请插件构建整页界面并嵌入 [container]:成功返回要展示的 View
     * (onCreatePage 的返回值 / buildPage 的返回值 / 被插件填充的
     * container 本身),失败/未声明/返回空时返回 null,调用方回退
     * openSettings 路径。
     */
    fun createPluginPage(id: String, container: android.view.ViewGroup): android.view.View? {
        val loaded = plugins[id] ?: run {
            Logger.i("PluginHost: createPluginPage $id 插件未加载")
            return null
        }
        val created = invokeCallbackWithResult(
            loaded, "onCreatePage", emptyArray(), emptyArray()
        )
        Logger.i(
            "PluginHost: createPluginPage $id onCreatePage 返回 " +
                (created?.javaClass?.name ?: "null")
        )
        if (created is android.view.View) return created
        // buildPage 只许调一次:先探测它声明的是哪种签名再 invoke,
        // 两种签名都试一遍会在 void 形态下把页面建两遍(子视图翻倍)。
        val pageSignatures = listOf(
            arrayOf<Class<*>>(android.view.ViewGroup::class.java),
            arrayOf<Class<*>>(Any::class.java)
        )
        val sig = pageSignatures.firstOrNull {
            declaresAny(loaded, "buildPage", listOf(it))
        } ?: return if (container.childCount > 0) container else null
        val built = invokeCallbackWithResult(loaded, "buildPage", arrayOf(container), sig)
        if (built is android.view.View) return built
        return if (container.childCount > 0) container else null
    }

    // ---- 菜单回调分发(第五批 UI 家族) ----
    /*
     * 生态菜单语义:菜单构建时宿主逐插件分发 onCreate* 回调,插件在回调内
     * 同步调 add*MenuItem 登记菜单项(仅登记,不做业务);宿主把收集到的
     * 菜单项注入微信真实菜单(WeChatUiHooks),点击时才回调登记的 action。
     *
     * 收集机制:分发前给该插件的 bridge 挂一个 MenuCollectSession,
     * ApiBridge.add*MenuItem 只在会话存在且种类对上时把菜单项写进
     * 会话(空标题忽略、同插件同次构建同名只留第一项,均按 生态文档);
     * 分发结束立即摘除会话,回调外调用 add* 一律忽略并打日志。
     * onCreate* 走 dispatchLock(invokeCallback),与消息分发同锁模型;
     * 构建发生在用户长按触发的 UI 线程,回调按 生态约定只做登记,轻量。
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
     * ConversationBean,经 ScriptAdapters 归一成 Consumer 调用);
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
                    val consumer = ScriptAdapters.asConsumer(action)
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
                val consumer = ScriptAdapters.asConsumer(action)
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
                // (同 ScriptAdapters 对脚本对象的适配路数)
                val asRunnable = runCatching {
                    val m = action.javaClass.getMethod("getInterface", Class::class.java)
                    m.invoke(action, Runnable::class.java) as? Runnable
                }.getOrNull()
                if (asRunnable != null) {
                    asRunnable.run()
                    return
                }
                val consumer = ScriptAdapters.asConsumer(action)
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
     * - 生命周期(onLoad/onUnload)只在专用单线程 WeBox-PluginLoader 上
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
     * 生态全局 API 的 prelude:在每个插件解释器里先于 main.java 执行,
     * 把 生态文档中的全局函数定义为对桥对象 __webox 的转发。
     * 只用原版 BeanShell 支持的语法(无 lambda / 无字符串插值)。
     */
    private val PRELUDE = """
        log(m) { __webox.log(m); }
        toast(t) { __webox.toast(t); }
        notify(a, b) { __webox.notify(a, b); }
        delay(ms, r) { __webox.delay(ms, r); }
        eval(code) { return __webox.eval(code); }
        loadJava(p) { __webox.loadJava(p); }
        loadJar(p) { __webox.loadJar(p); }
        loadDex(p) { __webox.loadDex(p); }
        reloadPlugin() { return __webox.reloadPlugin(); }
        getTopActivity() { return __webox.getTopActivity(); }
        setClick(v, m) { v.setOnClickListener(__webox.clickListener(m)); }
        getString(k, d) { return __webox.getString(k, d); }
        putString(k, v) { __webox.putString(k, v); }
        getStringSet(k, d) { return __webox.getStringSet(k, d); }
        putStringSet(k, v) { __webox.putStringSet(k, v); }
        getBoolean(k, d) { return __webox.getBoolean(k, d); }
        putBoolean(k, v) { __webox.putBoolean(k, v); }
        getInt(k, d) { return __webox.getInt(k, d); }
        putInt(k, v) { __webox.putInt(k, v); }
        getFloat(k, d) { return __webox.getFloat(k, d); }
        putFloat(k, v) { __webox.putFloat(k, v); }
        getLong(k, d) { return __webox.getLong(k, d); }
        putLong(k, v) { __webox.putLong(k, v); }
        sendText(t, c) { return __webox.sendText(t, c); }
        sendImage(t, p) { return __webox.sendImage(t, p); }
        sendImage(t, p, x) {
            if (x instanceof Number) { return __webox.sendImage(t, p, x.longValue()); }
            return __webox.sendImageWithAppId(t, p, String.valueOf(x));
        }
        sendVideo(t, p) { return __webox.sendVideo(t, p); }
        sendQuoteMsg(t, c, m) { return __webox.sendQuoteMsg(t, c, m); }
        revokeMsg(m) { return __webox.revokeMsg(m); }
        insertSystemMsg(t, c, tm) { return __webox.insertSystemMsg(t, c, tm); }
        getFriendList() { return __webox.getFriendList(); }
        getGroupList() { return __webox.getGroupList(); }
        getGroupMemberList(g) { return __webox.getGroupMemberList(g); }
        getDisplayName(w) { return __webox.getDisplayName(w); }
        getDisplayName(w, r) { return __webox.getDisplayName(w, r); }
        getFriendName(w) { return __webox.getFriendName(w); }
        getFriendName(w, r) { return __webox.getFriendName(w, r); }
        getFriendDisplayName(w) { return __webox.getFriendDisplayName(w); }
        getFriendDisplayName(w, r) { return __webox.getFriendDisplayName(w, r); }
        getFriendNickName(w) { return __webox.getFriendNickName(w); }
        getFriendRemarkName(w) { return __webox.getFriendRemarkName(w); }
        getGroupMemberCount(g) { return __webox.getGroupMemberCount(g); }
        getAvatarUrl(u) { return __webox.getAvatarUrl(u); }
        getAvatarUrl(u, b) { return __webox.getAvatarUrl(u, b); }
        getOfficialList() { return __webox.getOfficialList(); }
        getContactLabelList() { return __webox.getContactLabelList(); }
        getContactByLabelId(i) { return __webox.getContactByLabelId(i); }
        getContactByLabelName(n) { return __webox.getContactByLabelName(n); }
        getImgFlagRaw(u) { return __webox.getImgFlagRaw(u); }
        queryHistoryMsg(t, st, asc, c) { return __webox.queryHistoryMsg(t, st, asc, c); }
        verifyUser(w, tk, s) { __webox.verifyUser(w, tk, s); }
        verifyUser(w, tk, s, p) { __webox.verifyUser(w, tk, s, p); }
        addChatroomMember(r, m) { if (m instanceof java.util.List) { __webox.addChatroomMemberList(r, m, null); } else { __webox.addChatroomMemberOne(r, String.valueOf(m), null); } }
        addChatroomMember(r, m, reason) { if (m instanceof java.util.List) { __webox.addChatroomMemberList(r, m, reason); } else { __webox.addChatroomMemberOne(r, String.valueOf(m), reason); } }
        inviteChatroomMember(r, m) { if (m instanceof java.util.List) { __webox.inviteChatroomMemberList(r, m, null); } else { __webox.inviteChatroomMemberOne(r, String.valueOf(m), null); } }
        inviteChatroomMember(r, m, reason) { if (m instanceof java.util.List) { __webox.inviteChatroomMemberList(r, m, reason); } else { __webox.inviteChatroomMemberOne(r, String.valueOf(m), reason); } }
        delChatroomMember(r, m) { if (m instanceof java.util.List) { __webox.delChatroomMemberList(r, m); } else { __webox.delChatroomMemberOne(r, String.valueOf(m)); } }
        modifyContactLabelList(u, l) { if (l instanceof java.util.List) { __webox.modifyContactLabelListNames(u, l); } else { __webox.modifyContactLabelList(u, String.valueOf(l)); } }
        get(u, h, cb) { __webox.httpGet(u, h, cb); }
        get(u, h, t, cb) { __webox.httpGet(u, h, t, cb); }
        post(u, p, h, cb) { __webox.httpPost(u, p, h, cb); }
        post(u, p, h, t, cb) { __webox.httpPost(u, p, h, t, cb); }
        getDuration(p) { return __webox.getDuration(p); }
        mp3ToSilk(a, b) { return __webox.mp3ToSilk(a, b); }
        mp3ToSilk(a, b, hz) { return __webox.mp3ToSilk(a, b, hz); }
        silkToMp3(a, b) { return __webox.silkToMp3(a, b); }
        silkToMp3(a, b, hz) { return __webox.silkToMp3(a, b, hz); }
        uploadDeviceStep(s) { __webox.uploadDeviceStep(s); }
        downloadImg(a, b, c, d) { __webox.downloadImg(a, b, c, d); }
        downloadImg(img, p) { __webox.downloadImgBean(img, p); }
        sendEmoji(t, p) { return __webox.sendEmoji(t, p); }
        sendEmoji(t, p, m) { return __webox.sendEmoji(t, p, m.longValue()); }
        sendVoice(t, p) { return __webox.sendVoice(t, p); }
        sendVoice(t, p, d) { return __webox.sendVoice(t, p, d.intValue()); }
        sendLocation(t, j) { return __webox.sendLocationJson(t, j); }
        sendLocation(t, a, b, c, d, e) { return __webox.sendLocation(t, a, b, c, d, e); }
        sendShareCard(t, w) { return __webox.sendShareCard(t, w); }
        sendPat(t, w) { return __webox.sendPat(t, w); }
        sendMediaMsg(t, m, a) { return __webox.sendMediaMsg(t, m, a); }
        shareFile(t, ti, p, a) { return __webox.shareFile(t, ti, p, a); }
        shareWebpage(t, ti, d, u, th, a) { return __webox.shareWebpage(t, ti, d, u, th, a); }
        shareVideo(t, ti, d, u, th, a) { return __webox.shareVideo(t, ti, d, u, th, a); }
        shareText(t, tx, a) { return __webox.shareText(t, tx, a); }
        shareMusic(t, ti, d, u, du, th, a) { return __webox.shareMusic(t, ti, d, u, du, th, a); }
        shareMusicVideo(t, ti, d, u, du, s, dur, l, th, a) { return __webox.shareMusicVideo(t, ti, d, u, du, s, dur, l, th, a); }
        shareMiniProgram(t, ti, d, un, p, th, a) { return __webox.shareMiniProgram(t, ti, d, un, p, th, a); }
        download(u, p, h, cb) { __webox.download(u, p, h, cb); }
        download(u, p, h, t, cb) { __webox.download(u, p, h, t, cb); }
        getTargetTalker() { return __webox.getTargetTalker(); }
        getLoginWxid() { return __webox.getLoginWxid(); }
        getLoginAlias() { return __webox.getLoginAlias(); }
        findClassList(s) { return __webox.findClassList(s); }
        findMemberList(s) { return __webox.findMemberList(s); }
        hookBefore(m, cb) { return __webox.hookBefore(m, cb); }
        hookAfter(m, cb) { return __webox.hookAfter(m, cb); }
        hookReplace(m, f) { return __webox.hookReplace(m, f); }
        unhook(h) { __webox.unhook(h); }
        firstMethod(o, n) { return __webox.firstMethod(o, n); }
        firstMethod(o, n, pc) { return __webox.firstMethod(o, n, pc); }
        firstConstructor(o, pc) { return __webox.firstConstructor(o, pc); }
        firstField(o, n) { return __webox.firstField(o, n); }
        invokeMethod(o, n) { return __webox.invokeMethod(o, n); }
        invokeMethod(o, n, a) {
            if (a instanceof Number) { return __webox.invokeMethod(o, n, a.intValue()); }
            return __webox.invokeMethod(o, n, a);
        }
        invokeMethod(o, n, pc, ps) { return __webox.invokeMethod(o, n, pc, ps); }
        createInstance(o, pc) { return __webox.createInstance(o, pc); }
        createInstance(o, pc, ps) { return __webox.createInstance(o, pc, ps); }
        getField(o, n) { return __webox.getField(o, n); }
        setField(o, n, v) { __webox.setField(o, n, v); }
        // 第四批:朋友圈 / appmsg XML 变体 / sendText 回调形态 / 快照(桩) /
        // 菜单(第五批已转正,见 collectMenuItems) / NetScene 直送。
        // uploadText 单参按 JSONObject 分流
        // (bsh 函数只按参数个数重载,与 sendImage 三参同款处理);
        // evalSnapshot 按 String / InputStream 分流。
        sendText(t, c, cb) { return __webox.sendTextCb(t, c, cb); }
        sendXmlMsg(t, x) { return __webox.sendXmlMsg(t, x); }
        sendCipherMsg(t, ti, c) { return __webox.sendCipherMsg(t, ti, c); }
        sendNoteMsg(t, c) { return __webox.sendNoteMsg(t, c); }
        sendAppBrandMsg(t, ti, p, g) { return __webox.sendAppBrandMsg(t, ti, p, g); }
        uploadText(x) {
            if (x instanceof org.json.JSONObject) { return __webox.uploadTextJson(x); }
            return __webox.uploadText(x);
        }
        uploadText(c, s, n) { return __webox.uploadText(c, s, n); }
        uploadTextAndPicList(j) { return __webox.uploadTextAndPicListJson(j); }
        uploadTextAndPicList(c, p) { return __webox.uploadTextAndPicList(c, p, null, null); }
        uploadTextAndPicList(c, p, s, n) { return __webox.uploadTextAndPicList(c, p, s, n); }
        compileSnapshot(p) { __webox.compileSnapshot(p); }
        evalSnapshot(p) {
            if (p instanceof java.io.InputStream) { __webox.evalSnapshotStream(p); }
            else { __webox.evalSnapshot(p); }
        }
        addChatItemMenuItem(t, i, a) { __webox.addChatItemMenuItem(t, i, a); }
        addHomePopMenuItem(t, i, a) { __webox.addHomePopMenuItem(t, i, a); }
        addConversationItemMenuItem(t, a) { __webox.addConversationItemMenuItem(t, a); }
        sendNetScene(s) { __webox.sendNetScene(s); }
        addToQueue(s) { __webox.sendNetScene(s); }
        // 第五批:UI 辅助(输入框读写;当前会话的 生态名是 getTargetTalker,
        // getCurrentTalker 为同义别名)
        getInputText() { return __webox.getInputText(); }
        setInputText(t) { return __webox.setInputText(t); }
        getCurrentTalker() { return __webox.getCurrentTalker(); }
        // 第六批:UI 家族扩容 —— 页面打开(微信内部显式组件,类名/extra
        // 移植 WeKit WeApi 与 FAB 预设)/ 当前界面查询 / 对话框(回调经
        // PluginHost 分发)/ 会话 UI 状态(置顶/免打扰/清未读/未读数;
        // getUnreadCount/getTotalUnreadCount/getChatInfo 为宿主自创)
        openChat(t) { return __webox.openChat(t); }
        openContactInfo(w) { return __webox.openContactInfo(w); }
        openContactSettings(w) { return __webox.openContactSettings(w); }
        openUserMoments(w) { return __webox.openUserMoments(w); }
        openMoments() { return __webox.openMoments(); }
        openScan() { return __webox.openScan(); }
        openWeChatSettings() { return __webox.openWeChatSettings(); }
        openFavorites() { return __webox.openFavorites(); }
        openFinder() { return __webox.openFinder(); }
        openAddFriends() { return __webox.openAddFriends(); }
        openActivity(c) { return __webox.openActivity(c, null); }
        openActivity(c, e) { return __webox.openActivity(c, e); }
        getCurrentActivity() { return __webox.getCurrentActivityName(); }
        isInChat() { return __webox.isInChat(); }
        getCurrentPage() { return __webox.getCurrentPage(); }
        isForeground() { return __webox.isForeground(); }
        showDialog(t, c, ok, cancel) { return __webox.showDialog(t, c, ok, cancel); }
        showConfirmDialog(t, c, cb) { return __webox.showConfirmDialog(t, c, cb); }
        showInputDialog(t, h, cb) { return __webox.showInputDialog(t, h, cb); }
        setConversationTop(t, top) { return __webox.setConversationTop(t, top); }
        isConversationTop(t) { return __webox.isConversationTop(t); }
        setConversationDnd(t, d) { return __webox.setConversationDnd(t, d); }
        isConversationDnd(t) { return __webox.isConversationDnd(t); }
        markConversationRead(t) { return __webox.markConversationRead(t); }
        markAllConversationsRead() { return __webox.markAllConversationsRead(); }
        getUnreadCount(t) { return __webox.getUnreadCount(t); }
        getTotalUnreadCount() { return __webox.getTotalUnreadCount(); }
        getChatInfo(t) { return __webox.getChatInfo(t); }
        // 第七批:聊天界面家族补项 —— 群信息页 / 发朋友圈编辑页 /
        // 当前聊天信息打包 / 键盘弹收(onBindChatItem 为回调,无转发)
        openChatroomInfo(t) { return __webox.openChatroomInfo(t); }
        openSnsPost() { return __webox.openSnsPost(); }
        getCurrentChatInfo() { return __webox.getCurrentChatInfo(); }
        showKeyboard() { return __webox.showKeyboard(); }
        hideKeyboard() { return __webox.hideKeyboard(); }
        // 第八批:批发扩容 —— 会话列表 / 聊天界面 / 个人 / 通讯录 /
        // 发现 / 系统工具 / 朋友圈消息 / 红包(onRecvRedPacket 为回调,
        // 无转发)。switchToTab 按参数类型分流(数字走序号、字符串走名)。
        getConversationList() { return __webox.getConversationList(); }
        getTopConversations() { return __webox.getTopConversations(); }
        searchConversation(k) { return __webox.searchConversation(k); }
        deleteConversation(t) { return __webox.deleteConversation(t); }
        switchToTab(x) {
            s = String.valueOf(x);
            if (s.matches("-?[0-9]+")) { return __webox.switchToTabIndex(Integer.parseInt(s)); }
            return __webox.switchToTab(s);
        }
        clickSendButton() { return __webox.clickSendButton(); }
        sendInputContent() { return __webox.sendInputContent(); }
        getChatTitle() { return __webox.getChatTitle(); }
        openAddressBook() { return __webox.openAddressBook(); }
        getSelfInfo() { return __webox.getSelfInfo(); }
        openSelfInfo() { return __webox.openSelfInfo(); }
        openMyQrCode() { return __webox.openMyQrCode(); }
        openShopping() { return __webox.openShopping(); }
        openMomentsMsg() { return __webox.openMomentsMsg(); }
        searchContact(k) { return __webox.searchContact(k); }
        getFriendInfo(w) { return __webox.getFriendInfo(w); }
        getContactCount() { return __webox.getContactCount(); }
        getBlackList() { return __webox.getBlackList(); }
        getNewFriendList() { return __webox.getNewFriendList(); }
        getMessageById(m) { return __webox.getMessageById(Long.parseLong(String.valueOf(m))); }
        getMessageBySvrId(m) { return __webox.getMessageBySvrId(Long.parseLong(String.valueOf(m))); }
        getRedPacketInfo(m) { return __webox.getRedPacketInfo(Long.parseLong(String.valueOf(m))); }
        openRedPacket(m) { return __webox.openRedPacket(Long.parseLong(String.valueOf(m))); }
        showToast(t) { return __webox.showToast(t); }
        getClipboardText() { return __webox.getClipboardText(); }
        setClipboardText(t) { return __webox.setClipboardText(t); }
        vibrate(ms) { return __webox.vibrate(Long.parseLong(String.valueOf(ms))); }
        saveImageToGallery(p) { return __webox.saveImageToGallery(p); }
        getDeviceModel() { return __webox.getDeviceModel(); }
        getAndroidVersion() { return __webox.getAndroidVersion(); }
        getWeChatVersionName() { return __webox.getWeChatVersionName(); }
        openUrl(u) { return __webox.openUrl(u); }
        // 第九批:系统/设备扩展 / 联系人全字段 / 群详情 / 朋友圈本地
        // 查询(SnsInfo 独立库,连接靠 DbCapture 写事件截获)/ 插件
        // 目录文件(限自己目录内,宿主做越界校验)
        getBatteryLevel() { return __webox.getBatteryLevel(); }
        isCharging() { return __webox.isCharging(); }
        getNetworkType() { return __webox.getNetworkType(); }
        isScreenOn() { return __webox.isScreenOn(); }
        restartWeChat() { return __webox.restartWeChat(); }
        openAppDetailSettings() { return __webox.openAppDetailSettings(); }
        getContactInfo(w) { return __webox.getContactInfo(w); }
        getChatroomInfo(g) { return __webox.getChatroomInfo(g); }
        getSnsList(n) { return __webox.getSnsList(n.intValue()); }
        getSnsById(m) { return __webox.getSnsById(Long.parseLong(String.valueOf(m))); }
        openMyPage() { return __webox.openMyPage(); }
        getPluginDir() { return __webox.getPluginDir(); }
        readPluginFile(n) { return __webox.readPluginFile(n); }
        writePluginFile(n, t) { return __webox.writePluginFile(n, t); }
        isNightMode() { return __webox.isNightMode(); }
        // 第十批:开放 SQL(只读逃生舱)/ 联系人扩展 / 消息只读查询 /
        // 朋友圈扩展 / 会话状态 / 系统进程扩展 / Intent 逃生舱 /
        // 纯工具箱 / 宿主协作(共享 KV、广播、跨插件调用)。
        // 新回调(无转发,插件按需定义):onPluginBroadcast(fromId,
        // action, data) / onClipboardChange(text) / onScreenOn() /
        // onScreenOff() / onNetworkChange(type) /
        // onBatteryChange(level, isCharging)。
        querySql(s) { return __webox.querySql(s); }
        querySql(s, a) { return __webox.querySql(s, a); }
        querySnsSql(s) { return __webox.querySnsSql(s); }
        querySnsSql(s, a) { return __webox.querySnsSql(s, a); }
        contactExists(w) { return __webox.contactExists(w); }
        getContactType(w) { return __webox.getContactType(w); }
        isFriend(w) { return __webox.isFriend(w); }
        isBlacklisted(w) { return __webox.isBlacklisted(w); }
        getAlias(w) { return __webox.getAlias(w); }
        getWxidByAlias(a) { return __webox.getWxidByAlias(a); }
        getWxidByNickname(n) { return __webox.getWxidByNickname(n); }
        getContactLabelNames(w) { return __webox.getContactLabelNames(w); }
        getLabelMemberCount(i) { return __webox.getLabelMemberCount(i); }
        getGroupCount() { return __webox.getGroupCount(); }
        getOfficialCount() { return __webox.getOfficialCount(); }
        getGroupOwner(r) { return __webox.getGroupOwner(r); }
        isGroupOwner(r, w) { return __webox.isGroupOwner(r, w); }
        getGroupsOfMember(w) { return __webox.getGroupsOfMember(w); }
        getCommonGroups(w) { return __webox.getCommonGroups(w); }
        getGroupMemberDisplayNames(r) { return __webox.getGroupMemberDisplayNames(r); }
        searchGroups(k) { return __webox.searchGroups(k); }
        getFriendRequestCount() { return __webox.getFriendRequestCount(); }
        countMessages(t) { return __webox.countMessages(t); }
        countAllMessages() { return __webox.countAllMessages(); }
        countMessagesByType(t, ty) { return __webox.countMessagesByType(t, ty.intValue()); }
        countMessagesToday() { return __webox.countMessagesToday(); }
        searchMessages(k, n) { return __webox.searchMessages(k, n.intValue()); }
        searchMessagesInTalker(t, k, n) { return __webox.searchMessagesInTalker(t, k, n.intValue()); }
        getMessagesByType(t, ty, n) { return __webox.getMessagesByType(t, ty.intValue(), n.intValue()); }
        getMessagesBetween(t, s, e, n) { return __webox.getMessagesBetween(t, s.longValue(), e.longValue(), n.intValue()); }
        getLatestMessage(t) { return __webox.getLatestMessage(t); }
        getMessagesAfter(t, m, n) { return __webox.getMessagesAfter(t, Long.parseLong(String.valueOf(m)), n.intValue()); }
        getImageMessages(t, n) { return __webox.getImageMessages(t, n.intValue()); }
        getVideoMessages(t, n) { return __webox.getVideoMessages(t, n.intValue()); }
        getVoiceMessages(t, n) { return __webox.getVoiceMessages(t, n.intValue()); }
        getSystemMessages(t, n) { return __webox.getSystemMessages(t, n.intValue()); }
        getMsgImgPath(m) { return __webox.getMsgImgPath(Long.parseLong(String.valueOf(m))); }
        getSnsListByUser(u, n) { return __webox.getSnsListByUser(u, n.intValue()); }
        getSnsCount() { return __webox.getSnsCount(); }
        getSnsCountByUser(u) { return __webox.getSnsCountByUser(u); }
        getSnsCommentCount(m) { return __webox.getSnsCommentCount(Long.parseLong(String.valueOf(m))); }
        getSnsComments(m, n) { return __webox.getSnsComments(Long.parseLong(String.valueOf(m)), n.intValue()); }
        getSnsAuthorList(n) { return __webox.getSnsAuthorList(n.intValue()); }
        getSnsSince(s, n) { return __webox.getSnsSince(s.longValue(), n.intValue()); }
        // 第十一批:朋友圈防删除归档 + 媒体解析(宿主 WeChatSnsGuard /
        // WeChatSnsMedia)。新回调(无转发,插件按需定义):
        // onSnsDelete(snsId, snapshot) / onSnsCommentDelete(snsId, snapshot)。
        getDeletedSnsList(n) { return __webox.getDeletedSnsList(n.intValue()); }
        getDeletedSnsById(m) { return __webox.getDeletedSnsById(Long.parseLong(String.valueOf(m))); }
        getDeletedSnsComments(m) { return __webox.getDeletedSnsComments(Long.parseLong(String.valueOf(m))); }
        clearDeletedSns() { return __webox.clearDeletedSns(); }
        getSnsMediaList(m) { return __webox.getSnsMediaList(Long.parseLong(String.valueOf(m))); }
        getSnsDetail(m) { return __webox.getSnsDetail(Long.parseLong(String.valueOf(m))); }
        setSnsArchiveEnabled(b) { __webox.setSnsArchiveEnabled(b); }
        isSnsArchiveEnabled() { return __webox.isSnsArchiveEnabled(); }
        getMuteUnreadTotal() { return __webox.getMuteUnreadTotal(); }
        getUnreadConversationCount() { return __webox.getUnreadConversationCount(); }
        getTotalConversationCount() { return __webox.getTotalConversationCount(); }
        getAtMeConversationList() { return __webox.getAtMeConversationList(); }
        getConversationLastTime(t) { return __webox.getConversationLastTime(t); }
        getDndConversationList() { return __webox.getDndConversationList(); }
        getScreenWidthPx() { return __webox.getScreenWidthPx(); }
        getScreenHeightPx() { return __webox.getScreenHeightPx(); }
        getScreenDensity() { return __webox.getScreenDensity(); }
        getScreenDpi() { return __webox.getScreenDpi(); }
        getLocaleLanguage() { return __webox.getLocaleLanguage(); }
        getTimeZoneId() { return __webox.getTimeZoneId(); }
        isPackageInstalled(p) { return __webox.isPackageInstalled(p); }
        getWeChatVersionCode() { return __webox.getWeChatVersionCode(); }
        getTotalMemoryBytes() { return __webox.getTotalMemoryBytes(); }
        getAvailableMemoryBytes() { return __webox.getAvailableMemoryBytes(); }
        getStorageTotalBytes() { return __webox.getStorageTotalBytes(); }
        getStorageFreeBytes() { return __webox.getStorageFreeBytes(); }
        getBatteryTemperature() { return __webox.getBatteryTemperature(); }
        getBatteryVoltage() { return __webox.getBatteryVoltage(); }
        getUptimeMillis() { return __webox.getUptimeMillis(); }
        getProcessName() { return __webox.getProcessName(); }
        isMainProcess() { return __webox.isMainProcess(); }
        getMyPid() { return __webox.getMyPid(); }
        startActivity(c) { return __webox.startActivity(c, null); }
        startActivity(c, e) { return __webox.startActivity(c, e); }
        sendIntent(a) { return __webox.sendIntent(a, null, null); }
        sendIntent(a, d) { return __webox.sendIntent(a, d, null); }
        sendIntent(a, d, e) { return __webox.sendIntent(a, d, e); }
        openScheme(u) { return __webox.openScheme(u); }
        fileMd5(p) { return __webox.fileMd5(p); }
        fileSha1(p) { return __webox.fileSha1(p); }
        fileSha256(p) { return __webox.fileSha256(p); }
        textMd5(t) { return __webox.textMd5(t); }
        textSha1(t) { return __webox.textSha1(t); }
        textSha256(t) { return __webox.textSha256(t); }
        base64Encode(t) { return __webox.base64Encode(t); }
        base64Decode(t) { return __webox.base64Decode(t); }
        base64EncodeFile(p) { return __webox.base64EncodeFile(p); }
        urlEncode(t) { return __webox.urlEncode(t); }
        urlDecode(t) { return __webox.urlDecode(t); }
        zipFiles(l, p) { return __webox.zipFiles(l, p); }
        unzipFile(z, d) { return __webox.unzipFile(z, d); }
        getImageSize(p) { return __webox.getImageSize(p); }
        compressImage(s, d, q) { return __webox.compressImage(s, d, q.intValue()); }
        readTextFile(p) { return __webox.readTextFile(p); }
        writeTextFile(p, t) { return __webox.writeTextFile(p, t); }
        appendTextFile(p, t) { return __webox.appendTextFile(p, t); }
        fileExists(p) { return __webox.fileExists(p); }
        isFile(p) { return __webox.isFile(p); }
        isDirectory(p) { return __webox.isDirectory(p); }
        getFileSize(p) { return __webox.getFileSize(p); }
        getFileLastModified(p) { return __webox.getFileLastModified(p); }
        deleteFile(p) { return __webox.deleteFile(p); }
        listDir(p) { return __webox.listDir(p); }
        copyFile(s, d) { return __webox.copyFile(s, d); }
        moveFile(s, d) { return __webox.moveFile(s, d); }
        createDirs(p) { return __webox.createDirs(p); }
        getFileName(p) { return __webox.getFileName(p); }
        getFileExtension(p) { return __webox.getFileExtension(p); }
        parseJson(t) { return __webox.parseJson(t); }
        toJson(v) { return __webox.toJson(v); }
        formatTime(ms) { return __webox.formatTime(Long.parseLong(String.valueOf(ms))); }
        formatTime(ms, p) { return __webox.formatTime(Long.parseLong(String.valueOf(ms)), p); }
        randomUUID() { return __webox.randomUUID(); }
        getCurrentTimeMillis() { return __webox.getCurrentTimeMillis(); }
        setSharedValue(k, v) { __webox.setSharedValue(k, v); }
        getSharedValue(k) { return __webox.getSharedValue(k); }
        removeSharedValue(k) { return __webox.removeSharedValue(k); }
        getSharedKeys() { return __webox.getSharedKeys(); }
        clearSharedValues() { __webox.clearSharedValues(); }
        broadcastToPlugins(a, d) { __webox.broadcastToPlugins(a, d); }
        callPluginMethod(i, m, a) { return __webox.callPluginMethod(i, m, a); }
        unloadSelf() { return __webox.unloadSelf(); }
        openPluginSettings() { return __webox.openPluginSettings(); }
        getModuleVersion() { return __webox.getModuleVersion(); }
        isChatroom(w) { return __webox.isChatroom(w); }
        isOfficialAccount(w) { return __webox.isOfficialAccount(w); }
        isSelfWxid(w) { return __webox.isSelfWxid(w); }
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
 * ApiBridge 上,add*MenuItem 只在会话内登记;分发结束即摘除。
 * items 只在分发线程(持 dispatchLock)内读写,无需并发容器。
 */
class MenuCollectSession(val kind: Int) {
    val items: MutableList<CollectedMenuItem> = ArrayList()
}
