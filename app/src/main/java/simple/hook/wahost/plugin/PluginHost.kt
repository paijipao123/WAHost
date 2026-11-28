package simple.hook.wahost.plugin

import bsh.Interpreter
import me.hd.wauxv.data.bean.MsgInfoBean
import org.json.JSONObject
import simple.hook.wahost.core.DbCapture
import simple.hook.wahost.core.DexResolver
import simple.hook.wahost.core.Logger
import simple.hook.wahost.core.MsgInfoModel
import simple.hook.wahost.core.SelfInfo
import java.io.File
import java.util.concurrent.ConcurrentHashMap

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
        /** 解释器非线程安全,回调串行化。 */
        val lock = Any()
    }

    private val plugins = ConcurrentHashMap<String, LoadedPlugin>()

    fun init(classLoader: ClassLoader, dexResolver: DexResolver?) {
        hostLoader = classLoader
        resolver = dexResolver
        // 注册 dex 桥:让补丁版 bsh 在 ART 上能定义脚本类(见 DexClassBridge)
        DexClassBridge.register()
    }

    fun isLoaded(id: String): Boolean = plugins.containsKey(id)
    fun loadedIds(): Set<String> = plugins.keys.toSet()

    // ---- 加载 / 卸载 ----

    fun loadAll() {
        val entries = PluginScanner.scan()
        Logger.i("PluginHost: 扫描到 ${entries.size} 个插件")
        entries.filter { it.enabled }.forEach { entry ->
            runCatching { loadPlugin(entry) }
                .onFailure { Logger.e("PluginHost: 加载插件 ${entry.id} 失败", it) }
        }
    }

    fun loadPlugin(entry: PluginEntry) {
        val loader = hostLoader ?: run {
            Logger.w("PluginHost: 宿主未初始化,跳过 ${entry.id}")
            return
        }
        if (plugins.containsKey(entry.id)) unloadPlugin(entry.id)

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

        plugins[entry.id] = loaded
        invokeCallback(loaded, "onLoad", emptyArray(), emptyArray())
        Logger.i("PluginHost: 插件已加载 ${entry.id} (${entry.info.name})")
    }

    fun unloadPlugin(id: String) {
        val loaded = plugins.remove(id) ?: return
        runCatching { invokeCallback(loaded, "onUnload", emptyArray(), emptyArray()) }
        // 兜底:插件自己没卸干净的 hook 由宿主强制卸载
        loaded.handles.forEach { it.unhook() }
        loaded.handles.clear()
        Logger.i("PluginHost: 插件已卸载 $id")
    }

    fun reloadPlugin(id: String): Boolean {
        unloadPlugin(id)
        val entry = PluginScanner.scan().firstOrNull { it.id == id } ?: return false
        if (!entry.enabled) return false
        loadPlugin(entry)
        return true
    }

    /** 启停(设置页调用):写 disabled.flag 并立即加载/卸载。 */
    fun setEnabled(id: String, enabled: Boolean) {
        val entry = PluginScanner.scan().firstOrNull { it.id == id } ?: return
        PluginScanner.setEnabled(entry.dir, enabled)
        if (enabled) {
            if (hostLoader != null && !isLoaded(id)) {
                runCatching { loadPlugin(entry.copy(enabled = true)) }
            }
        } else {
            unloadPlugin(id)
        }
    }

    /** 调用插件的 openSettings(设置页「插件设置」按钮)。返回是否成功触发。 */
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

    private fun invokeCallbackInternal(
        loaded: LoadedPlugin,
        name: String,
        args: Array<Any?>,
        types: Array<Class<*>>
    ): Any? {
        return synchronized(loaded.lock) {
            runCatching {
                val method = loaded.interpreter.nameSpace.getMethod(name, types)
                    ?: return NOT_FOUND
                method.invoke(args, loaded.interpreter)
            }.getOrElse {
                Logger.e("PluginHost: 插件 ${loaded.entry.id} 回调 $name 执行失败", it)
                NOT_FOUND
            }
        }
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
    """.trimIndent()
}
