package simple.hook.webox.core

import android.view.View
import de.robv.android.xposed.XC_MethodHook
import de.robv.android.xposed.XposedBridge
import me.hd.wauxv.data.bean.ConversationBean
import simple.hook.webox.plugin.PluginHost
import java.lang.reflect.Method
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicLong

/**
 * 会话列表条目绑定分发(第九批 G):给插件开
 * onBindConversationItem(view, conversationBean) 回调 —— 微信主
 * 界面会话列表每行绑定完成时触发,插件可对行视图做轻量装饰。
 *
 * 挂载点移植 Ujhhgtg/WeKit 的 WeConversationListViewApi(定位见
 * Targets 的 conversationGetViewMethod /
 * conversationRecyclerBindMethod):
 * - ListView 路径:hookAfter 适配器 getView(int, View, ViewGroup),
 *   条目根 View = result,位置 = args[0],会话实体 =
 *   adapter.getItem(位置)(WeKit hookListBinding 同法);
 * - RecyclerView 路径:hookAfter 适配器绑定方法,holder = args[0]
 *   (根 View 经 WeChatChatItemHooks.rootViewOf 取 itemView),
 *   位置 = args[2],会话实体 = thisObject(适配器).getItem(位置)。
 * 会话实体经 ConversationBean(按 field_* 反射抓取,与长按菜单
 * 回调的 bean 同款)包装。
 *
 * 性能与安全约束同 WeChatChatItemHooks:无插件声明该回调时
 * (PluginHost.hasBindConversationItemListeners 为 false)hook 内
 * 立即返回;分发在主线程、不走 dispatchLock,异常吞掉并节流打
 * 日志;回调只许轻量 view 操作。
 */
object WeChatConversationItemHooks {

    /** 适配器类 → getItem(单参) 方法(只缓存命中)。 */
    private val getItemCache = ConcurrentHashMap<Class<*>, Method>()

    /** 分发失败节流计数:第 1 次与每满 100 次打一行。 */
    private val failCount = AtomicLong(0)

    fun hook() {
        var hookedAny = false
        val getView = Targets.conversationGetViewMethod
        if (getView != null) {
            runCatching {
                XposedBridge.hookMethod(getView, object : XC_MethodHook() {
                    override fun afterHookedMethod(param: MethodHookParam) {
                        if (!PluginHost.hasBindConversationItemListeners()) return
                        runCatching { dispatchListView(param) }
                            .onFailure { onDispatchFailure(it) }
                    }
                })
                hookedAny = true
                Logger.i("WeChatConversationItemHooks: 会话列表绑定已 hook(ListView getView)")
            }.onFailure { Logger.e("WeChatConversationItemHooks: ListView 路径挂载失败", it) }
        }
        val bind = Targets.conversationRecyclerBindMethod
        if (bind != null) {
            runCatching {
                XposedBridge.hookMethod(bind, object : XC_MethodHook() {
                    override fun afterHookedMethod(param: MethodHookParam) {
                        if (!PluginHost.hasBindConversationItemListeners()) return
                        runCatching { dispatchRecycler(param) }
                            .onFailure { onDispatchFailure(it) }
                    }
                })
                hookedAny = true
                Logger.i("WeChatConversationItemHooks: 会话列表绑定已 hook(RecyclerView)")
            }.onFailure { Logger.e("WeChatConversationItemHooks: RecyclerView 路径挂载失败", it) }
        }
        if (!hookedAny) {
            Logger.w("WeChatConversationItemHooks: 两条绑定路径均未定位,onBindConversationItem 不可用")
        }
    }

    private fun onDispatchFailure(t: Throwable) {
        val n = failCount.incrementAndGet()
        if (n == 1L || n % 100L == 0L) {
            Logger.w("WeChatConversationItemHooks: 条目绑定分发异常(第 $n 次): $t")
        }
    }

    private fun dispatchListView(param: XC_MethodHook.MethodHookParam) {
        val row = param.result as? View ?: return
        val adapter = param.thisObject ?: return
        val position = (param.args.getOrNull(0) as? Number)?.toInt() ?: return
        val conversation = invokeGetItem(adapter, position) ?: return
        PluginHost.dispatchBindConversationItem(row, ConversationBean(conversation))
    }

    private fun dispatchRecycler(param: XC_MethodHook.MethodHookParam) {
        val holder = param.args.getOrNull(0) ?: return
        val row = WeChatChatItemHooks.rootViewOf(holder) ?: return
        val adapter = param.thisObject ?: return
        val position = (param.args.getOrNull(2) as? Number)?.toInt() ?: return
        val conversation = invokeGetItem(adapter, position) ?: return
        PluginHost.dispatchBindConversationItem(row, ConversationBean(conversation))
    }

    /**
     * 适配器 getItem(位置):两条路径的适配器都实现同一公共接口
     * (WeKit classConversationAdapter 的推导:getCount()/getItem(int)),
     * 按名 + 单参反射取用,结果按类缓存(同 WeChatChatItemHooks)。
     */
    private fun invokeGetItem(adapter: Any, position: Int): Any? {
        val getItem = getItemCache[adapter.javaClass]
            ?: Reflect.allMethods(adapter.javaClass).firstOrNull { m ->
                m.name == "getItem" && m.parameterCount == 1
            }?.also { getItemCache[adapter.javaClass] = it }
            ?: return null
        return runCatching { getItem.invoke(adapter, position) }.getOrNull()
    }
}
