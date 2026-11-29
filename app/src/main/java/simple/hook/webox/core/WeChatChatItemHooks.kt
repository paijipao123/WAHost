package simple.hook.webox.core

import android.view.View
import android.view.ViewParent
import de.robv.android.xposed.XC_MethodHook
import de.robv.android.xposed.XposedBridge
import me.hd.wauxv.data.bean.MsgInfoBean
import simple.hook.webox.plugin.PluginHost
import java.lang.reflect.Field
import java.lang.reflect.Method
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicLong

/**
 * 聊天条目视图绑定分发(第七批聊天界面家族,核心新机制):
 * 给插件开 onBindChatItem(view, msgInfoBean) 回调 —— 聊天页每条
 * 消息的 item view 完成绑定时触发,插件可在回调里对条目视图做
 * 轻量装饰(内置示范见 plugins/ChatTimeTag:头像下挂时间文本)。
 *
 * 挂载点移植 Ujhhgtg/WeKit 的 WeChatMessageViewApi(定位见
 * Targets 的 chatItemBindMethod / chattingDataAdapterClass):
 * hookAfter MvvmChattingItem 的 onBindView ——
 * - 条目根 View:args[0](ViewHolder)父类链上的 View 类型字段
 *   (WeKit 同法:firstField type=View superclass());多候选时取
 *   「包含其余候选者」(即根 View,子视图字段不会反过来包含根);
 * - 消息对象:thisObject 上按类型取 ChattingDataAdapter 字段
 *   (thisObject 本身即适配器时直接用),调其 getItem(args[2] 位置)
 *   得 MsgInfo 实例(WeKit getMsgInfoFromParam 同法),再经
 *   MsgInfoModel.fromInstance + MsgInfoBean 包装,与 onHandleMsg
 *   的 bean 构造路线一致。
 *
 * 性能与安全约束(滚动高频路径):
 * - 无插件声明该回调时(PluginHost.hasBindChatItemListeners 为
 *   false)hook 内立即返回,连反射取 View/消息都不做;
 * - 分发只在主线程发生(onBindView 本就在主线程),不走
 *   PluginHost 的 dispatchLock(滚动时持锁跑插件会卡列表),
 *   异常一律在分发内吞掉并节流打日志,绝不影响微信自身绑定;
 * - 回调契约(文档同述):只许做轻量 view 操作(改文本/显隐/
 *   挂子 View),不许查库/网络/同步发送等重活。
 */
object WeChatChatItemHooks {

    /** holder 类 → 其 View 类型字段表(反射结果缓存,避免每条消息重扫类层次)。 */
    private val viewFieldsCache = ConcurrentHashMap<Class<*>, List<Field>>()

    /** 适配器类 → getItem(单参) 方法(只缓存命中;未命中时每次重扫,Reflect.allMethods 本身有缓存,开销可控)。 */
    private val getItemCache = ConcurrentHashMap<Class<*>, Method>()

    /** 分发失败节流计数:第 1 次与每满 100 次打一行,防坏插件刷屏。 */
    private val failCount = AtomicLong(0)

    fun hook() {
        val method = Targets.chatItemBindMethod ?: run {
            Logger.w("WeChatChatItemHooks: 聊天条目绑定方法未定位,onBindChatItem 不可用")
            return
        }
        runCatching {
            XposedBridge.hookMethod(method, object : XC_MethodHook() {
                override fun afterHookedMethod(param: MethodHookParam) {
                    // 快速路径:没有插件声明该回调时零开销返回
                    if (!PluginHost.hasBindChatItemListeners()) return
                    runCatching { dispatch(param) }
                        .onFailure { onDispatchFailure(it) }
                }
            })
            Logger.i("WeChatChatItemHooks: 聊天条目绑定已 hook(onBindChatItem)")
        }.onFailure { Logger.e("WeChatChatItemHooks: 聊天条目绑定挂载失败", it) }
    }

    private fun onDispatchFailure(t: Throwable) {
        val n = failCount.incrementAndGet()
        if (n == 1L || n % 100L == 0L) {
            Logger.w("WeChatChatItemHooks: 条目绑定分发异常(第 $n 次): $t")
        }
    }

    private fun dispatch(param: XC_MethodHook.MethodHookParam) {
        val holder = param.args.getOrNull(0) ?: return
        val view = rootViewOf(holder) ?: return
        val rawMsg = resolveMsg(param) ?: return
        val bean = MsgInfoBean(MsgInfoModel.fromInstance(rawMsg))
        PluginHost.dispatchBindChatItem(view, bean)
    }

    /**
     * 从 ViewHolder 里取条目根 View(会话列表 RecyclerView 路径的
     * WeChatConversationItemHooks 复用同一取法)。首选 RecyclerView.ViewHolder
     * 的标准字段 itemView(父类链上按名取)—— 真机实证(2026-11-29
     * LSPosed_21):holder 上还有指向列表本体(ScrollControlRecyclerView)
     * 的 View 字段,旧版「取包含其余候选者」的启发式恰好选中列表
     * 本体(条目本就是它的子视图),onBindChatItem 拿到的 root
     * 全是 RecyclerView,插件无从下手。兜底路径:滤掉列表容器型
     * View 后,再在剩余候选里取包含其余者的那个(条目根)。
     * 字段表按 holder 类缓存。
     */
    fun rootViewOf(holder: Any): View? {
        val fields = viewFieldsCache.computeIfAbsent(holder.javaClass) { cls ->
            Reflect.allFields(cls).filter { f ->
                View::class.java.isAssignableFrom(f.type)
            }
        }
        fields.firstOrNull { it.name == "itemView" }?.let { f ->
            (runCatching { f.get(holder) }.getOrNull() as? View)?.let { return it }
        }
        val views = fields.mapNotNull { f ->
            runCatching { f.get(holder) }.getOrNull() as? View
        }.distinct().filterNot { isListContainer(it) }
        if (views.isEmpty()) return null
        if (views.size == 1) return views[0]
        return views.firstOrNull { candidate ->
            views.all { it === candidate || isDescendantOf(it, candidate) }
        } ?: views[0]
    }

    /** 是否列表容器本体(RecyclerView/AbsListView):条目根永远不是它。 */
    private fun isListContainer(view: View): Boolean {
        if (view is android.widget.AbsListView) return true
        var cls: Class<*>? = view.javaClass
        while (cls != null) {
            if (cls.name == "androidx.recyclerview.widget.RecyclerView") return true
            cls = cls.superclass
        }
        return false
    }

    /** [view] 是否是 [ancestor] 的后代(沿 parent 链上溯)。 */
    private fun isDescendantOf(view: View, ancestor: View): Boolean {
        // 用 getParent() 方法形态:View 同时实现 ViewParent,.parent
        // 合成属性在真 SDK 下有重载歧义(本地桩测不出,CI 才炸)。
        var p: ViewParent? = view.getParent()
        while (p is View) {
            if (p === ancestor) return true
            p = p.getParent()
        }
        return false
    }

    /**
     * 解出本次绑定的 MsgInfo 实例(WeKit getMsgInfoFromParam 同法):
     * thisObject 上按 ChattingDataAdapter 类型取字段(thisObject
     * 本身即适配器时直接用),以 args[2] 的位置调 getItem。
     */
    private fun resolveMsg(param: XC_MethodHook.MethodHookParam): Any? {
        val adapterClass = Targets.chattingDataAdapterClass ?: return null
        val host = param.thisObject ?: return null
        val adapter = if (adapterClass.isInstance(host)) {
            host
        } else {
            Reflect.findFieldByType(host, adapterClass) ?: return null
        }
        val position = (param.args.getOrNull(2) as? Number)?.toInt() ?: return null
        val getItem = getItemCache[adapter.javaClass]
            ?: Reflect.allMethods(adapter.javaClass).firstOrNull { m ->
                m.name == "getItem" && m.parameterCount == 1
            }?.also { getItemCache[adapter.javaClass] = it }
            ?: return null
        return runCatching { getItem.invoke(adapter, position) }.getOrNull()
    }
}
