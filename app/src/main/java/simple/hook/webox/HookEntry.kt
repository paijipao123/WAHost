package simple.hook.webox

import de.robv.android.xposed.IXposedHookLoadPackage
import de.robv.android.xposed.IXposedHookZygoteInit
import de.robv.android.xposed.XC_MethodHook
import de.robv.android.xposed.XposedBridge
import de.robv.android.xposed.callbacks.XC_LoadPackage
import simple.hook.webox.core.CurrentConversation
import simple.hook.webox.core.DbCapture
import simple.hook.webox.core.DexResolver
import simple.hook.webox.core.Logger
import simple.hook.webox.core.ModernSettingsEntry
import simple.hook.webox.core.MsgInfoModel
import simple.hook.webox.core.Prefs
import simple.hook.webox.core.SettingsInjector
import simple.hook.webox.core.Targets
import simple.hook.webox.core.WeChatChatItemHooks
import simple.hook.webox.core.WeChatConversationItemHooks
import simple.hook.webox.core.WeChatDockProbe
import simple.hook.webox.core.WeChatProfilePageHooks
import simple.hook.webox.core.WeChatSender
import simple.hook.webox.core.WeChatSnsGuard
import simple.hook.webox.core.WeChatUiExt
import simple.hook.webox.core.WeChatUiHooks
import simple.hook.webox.plugin.PluginHost
import java.lang.reflect.Method
import java.util.Collections
import java.util.concurrent.atomic.AtomicBoolean

/**
 * WeBox 入口 —— 纯插件宿主,本体不带任何面向用户的功能。
 *
 * 宿主只做四件事:
 * 1. 在微信主进程就绪后定位宿主能力所需的微信内部目标(Targets);
 * 2. 把微信消息事件分发给插件(onHandleMsg / onClickSendBtn / 成员变动 / 好友申请);
 * 3. 加载/管理插件(PluginHost);
 * 4. 在微信设置页注入插件管理入口(SettingsInjector)。
 *
 * 时序:微信用 Tinker 热修复,类必须等 Application.onCreate 后用真实
 * classLoader(补丁版)定位与 hook,故 handleLoadPackage 只挂 onCreate 延迟初始化。
 * 所有初始化只在微信主进程进行。
 */
class HookEntry : IXposedHookLoadPackage, IXposedHookZygoteInit {

    companion object {
        private const val PKG_WECHAT = "com.tencent.mm"
        private val initialized = AtomicBoolean(false)
    }

    // 主/备两个入库方法可能先后命中同一条消息,按 msgId 做近时去重,避免 onHandleMsg 分发两次。
    private val recentDispatchedMsgIds =
        Collections.synchronizedSet(object : LinkedHashSet<Long>() {
            override fun add(element: Long): Boolean {
                val added = super.add(element)
                if (size > 512) {
                    val it = iterator()
                    if (it.hasNext()) {
                        it.next()
                        it.remove()
                    }
                }
                return added
            }
        })

    /** @return true 表示这条消息还没分发过(已登记),false 表示重复,应跳过。 */
    private fun markDispatched(msgId: Long): Boolean =
        msgId <= 0 || recentDispatchedMsgIds.add(msgId)

    private val realInsertArgsLogged = AtomicBoolean(false)

    /**
     * boolean 实证日志:主入库方法(8.0.80 为 (MsgInfo, boolean, boolean))尾部
     * 两个 boolean 目前由 WeChatSender 按推断一律传 true;这里在第一条真实消息
     * 入库时把微信自己传的实际取值打出来,下一轮真机日志即可实证该传什么。
     * 只打一次,不影响分发行为。
     */
    private fun logRealInsertArgsOnce(method: Method, args: Array<*>) {
        if (method !== Targets.msgInsertMethod) return
        if (args.size <= 1) return
        if (!realInsertArgsLogged.compareAndSet(false, true)) return
        Logger.i(
            "HookEntry: 真实入库参数实证 method=$method 尾部参数=" +
                args.drop(1).joinToString(prefix = "[", postfix = "]") { "$it" }
        )
    }

    /**
     * 框架在 zygote 阶段直给的模块 APK 路径(StartupParam.modulePath)是唯一
     * 不经 PackageManager / codeSource / classLoader 推断的权威来源 —— 移植
     * WeKit 的 Xp51HookEntry 做法(其 initZygote 把 modulePath 存静态字段,
     * 后续 NativeLoader 据此 System.load 已安装目录的 libdexkit.so)。
     * v14 真机实证:LSPosed 内存加载下 codeSource 为 null、包不可见 PM 抛
     * NameNotFoundException,旧四级兜底全灭,故本轮以此为第一级(见 DexResolver)。
     * initZygote 在每个进程 fork 前的 zygote 内执行,只做赋值,不做其他事。
     */
    override fun initZygote(startupParam: IXposedHookZygoteInit.StartupParam?) {
        val path = startupParam?.modulePath
        if (!path.isNullOrEmpty()) {
            DexResolver.frameworkModulePath = path
        }
    }

    override fun handleLoadPackage(lpparam: XC_LoadPackage.LoadPackageParam) {
        if (lpparam.packageName != PKG_WECHAT) return
        if (lpparam.processName != PKG_WECHAT) return // 只在主进程做宿主

        runCatching {
            XposedBridge.hookAllMethods(
                android.app.Application::class.java, "onCreate",
                object : XC_MethodHook() {
                    override fun afterHookedMethod(param: MethodHookParam) {
                        initHost(lpparam)
                    }
                }
            )
        }.onFailure {
            Logger.e("HookEntry: 挂载 Application.onCreate 失败", it)
            initHost(lpparam)
        }
    }

    private fun initHost(lpparam: XC_LoadPackage.LoadPackageParam) {
        if (!initialized.compareAndSet(false, true)) return

        // Tinker 补丁应用后要用 Application 的真实 classLoader
        val realLoader = runCatching {
            val app = DexResolver.hostApp()
            app?.classLoader ?: lpparam.classLoader
        }.getOrDefault(lpparam.classLoader)

        runCatching { Prefs.reload() }

        // 宿主版本信息(插件全局变量 hostVerName/hostVerCode)
        runCatching {
            val app = DexResolver.hostApp()
            val info = app?.packageManager?.getPackageInfo(PKG_WECHAT, 0)
            PluginHost.hostVerName = info?.versionName ?: ""
            @Suppress("DEPRECATION")
            PluginHost.hostVerCode = info?.versionCode ?: 0
        }

        Logger.i("WeBox 宿主初始化:微信 ${PluginHost.hostVerName} (${PluginHost.hostVerCode})")

        // DexKit 定位宿主目标(后台线程,避免阻塞微信启动)
        Thread {
            runCatching {
                val resolver = DexResolver.create()
                if (resolver != null) {
                    Targets.resolveAll(realLoader, resolver)
                } else {
                    Logger.w("HookEntry: DexResolver 创建失败,宿主能力降级")
                }
                startHostServices(realLoader, resolver)
            }.onFailure { Logger.e("HookEntry: 宿主初始化失败", it) }
        }.start()
    }

    private fun startHostServices(realLoader: ClassLoader, resolver: DexResolver?) {
        WeChatSender.init(realLoader)

        // 数据库捕获(供 insertSystemMsg / 成员变动 / 好友申请 / 兜底分发)
        runCatching { DbCapture.hook(realLoader) }
            .onFailure { Logger.e("HookEntry: DbCapture 挂载失败", it) }

        // 朋友圈删除感知(第十一批:hook WCDB delete/execSQL/update,
        // 删除瞬间抓快照 → 宿主归档 + onSnsDelete/onSnsCommentDelete)
        runCatching { WeChatSnsGuard.hook(realLoader) }
            .onFailure { Logger.e("HookEntry: WeChatSnsGuard 挂载失败", it) }

        // 当前会话 + 发送按钮拦截
        runCatching { CurrentConversation.hook(realLoader) }
            .onFailure { Logger.e("HookEntry: CurrentConversation 挂载失败", it) }
        CurrentConversation.sendIntercept = { text -> PluginHost.dispatchClickSendBtn(text) }

        // UI 家族:三组菜单注入 + 聊天输入框读写(第五批,Targets 已定位完成)
        runCatching { WeChatUiHooks.hook(realLoader) }
            .onFailure { Logger.e("HookEntry: WeChatUiHooks 挂载失败", it) }

        // UI 家族扩容:当前 Activity 跟踪(第六批,供当前界面查询/页面打开/对话框)
        runCatching { WeChatUiExt.hook() }
            .onFailure { Logger.e("HookEntry: WeChatUiExt 挂载失败", it) }

        // 聊天界面家族:条目绑定分发 onBindChatItem(第七批,Targets 已定位完成;
        // 无插件声明该回调时挂载层走快速路径,零额外开销)
        runCatching { WeChatChatItemHooks.hook() }
            .onFailure { Logger.e("HookEntry: WeChatChatItemHooks 挂载失败", it) }

        // 界面美化回调(第九批 G):会话列表条目绑定 onBindConversationItem
        // (Targets 已定位;快速路径同上)+ 个人页 onProfilePage
        runCatching { WeChatConversationItemHooks.hook() }
            .onFailure { Logger.e("HookEntry: WeChatConversationItemHooks 挂载失败", it) }
        runCatching { WeChatProfilePageHooks.hook(realLoader) }
            .onFailure { Logger.e("HookEntry: WeChatProfilePageHooks 挂载失败", it) }

        // 消息分发:MsgInfoStorage 入库方法(主/备两条候选,分发点参考 WeKit WeMessageApi)
        val insertMethods = listOfNotNull(Targets.msgInsertMethod, Targets.msgStorageInsertMethod)
        if (insertMethods.isNotEmpty()) {
            insertMethods.forEach { method ->
                runCatching {
                    XposedBridge.hookMethod(method, object : XC_MethodHook() {
                        override fun afterHookedMethod(param: MethodHookParam) {
                            // 路 A:截获 MsgInfoStorage 实例回填给 WeChatSender
                            // (幂等、无副作用),供 insertSystemMsg 走存储层入库;
                            // 分发逻辑本身不变。
                            WeChatSender.noteMsgInfoStorage(param.thisObject)
                            logRealInsertArgsOnce(method, param.args)
                            val msgObj = param.args.getOrNull(0) ?: return
                            runCatching {
                                val model = MsgInfoModel.fromInstance(msgObj)
                                if (!markDispatched(model.msgId)) return
                                PluginHost.dispatchHandleMsg(model)
                            }.onFailure { Logger.w("HookEntry: 消息分发异常: $it") }
                        }
                    })
                    Logger.i("HookEntry: 消息分发已挂载($method)")
                }.onFailure { Logger.e("HookEntry: 消息分发挂载失败", it) }
            }
        } else {
            // 兜底:用 message 表 insert 事件分发
            Logger.w("HookEntry: 入库方法未定位,启用数据库兜底分发")
            DbCapture.fallbackDispatch = true
            DbCapture.fallbackMsgListener = { values ->
                runCatching {
                    PluginHost.dispatchHandleMsg(MsgInfoModel.fromContentValues(values))
                }.onFailure { Logger.w("HookEntry: 兜底消息分发异常: $it") }
            }
        }

        // 数据库事件 → 插件回调
        DbCapture.newFriendListener = { wxid, ticket, scene, raw ->
            PluginHost.dispatchNewFriend(wxid, ticket, scene, raw)
        }
        DbCapture.memberChangeListener = { type, group, user ->
            PluginHost.dispatchMemberChange(type, group, user)
        }

        // 设置页注入(插件管理入口)
        runCatching { SettingsInjector.hook(realLoader) }
            .onFailure { Logger.e("HookEntry: 设置页注入失败", it) }

        // 现代设置入口(WeKit 注册制路线,本方法在后台初始化线程内):
        // 定位 + 安装成功后 SettingsInjector.injectSettingsEntry 自动让路,
        // 入口由微信框架原生渲染在搜索行下方;失败则保持旧兜底路线。
        runCatching { ModernSettingsEntry.install(realLoader, resolver) }
            .onFailure { Logger.e("HookEntry: 现代设置入口安装失败", it) }

        // DuoDock P0 一次性诊断探针(临时文件 core/WeChatDockProbe.kt,
        // 真机验证完即删):只记日志不改任何微信行为,跑一次自关。
        runCatching { WeChatDockProbe.install(realLoader, resolver) }
            .onFailure { Logger.e("HookEntry: DuoDock 探针安装失败", it) }

        // 加载插件:模块被 LSPosed 加载即全开,不设总开关门控(用户拍板:
        // 不想用的人会在 LSPosed 里停用模块,不会跑来点关闭)。
        PluginHost.init(realLoader, resolver)
        runCatching { PluginHost.loadAll() }
            .onFailure { Logger.e("HookEntry: 插件加载失败", it) }
    }
}
