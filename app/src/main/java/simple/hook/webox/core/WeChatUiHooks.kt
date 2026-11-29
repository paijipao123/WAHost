package simple.hook.webox.core

import android.app.Activity
import android.content.Context
import android.graphics.drawable.Drawable
import android.os.Handler
import android.os.Looper
import android.util.SparseArray
import android.view.ContextMenu
import android.view.MenuItem
import android.view.View
import android.view.ViewGroup
import android.view.inputmethod.InputMethodManager
import android.widget.AdapterView
import android.widget.BaseAdapter
import android.widget.EditText
import android.widget.TextView
import de.robv.android.xposed.XC_MethodHook
import de.robv.android.xposed.XposedBridge
import de.robv.android.xposed.XposedHelpers
import me.hd.wauxv.data.bean.ConversationBean
import me.hd.wauxv.data.bean.MsgInfoBean
import simple.hook.webox.plugin.PluginHost
import java.lang.ref.WeakReference
import java.lang.reflect.Modifier
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicInteger

/**
 * 微信 UI 界面家族的挂载层(第五批):三组菜单注入 + 聊天输入框读写。
 *
 * 挂载点全部移植 Ujhhgtg/WeKit 的 features/api/ui 三个 Api(定位串见
 * Targets 对应目标),语义按 生态文档实现:
 * - 菜单构建时:逐插件分发 onCreate* 回调收集登记项(PluginHost.
 *   collect*MenuItems,回调内只登记),宿主把登记项注入微信真实菜单;
 * - 菜单点击时:按注入时分配的 itemId 查待分发表,回调登记的 action
 *   (PluginHost.dispatchMenuClick,走插件 dispatchLock)。
 *
 * 待分发表按菜单种类各一份:新一次构建开始时先清空同种类的旧表
 * (同一时刻只可能有一个同类菜单处于展示中),避免旧 action 泄漏。
 * itemId 按种类分段 + 自增序号分配,与微信原生 id 段错开。
 *
 * 图标:生态文档明确 icon 参数当前不生效(宿主统一默认图标),故注入时
 * 一律用系统默认信息图标(android.R.drawable.ic_menu_info_details,
 * 框架资源 id 在任意 Context 下可解析),不做 WeKit 那套 fakeResId
 * 拦截替换。
 */
object WeChatUiHooks {

    private const val CLS_CHAT_FOOTER = "com.tencent.mm.pluginsdk.ui.chat.ChatFooter"

    private const val ID_BASE_CHAT = 19000000
    private const val ID_BASE_HOME = 19100000
    private const val ID_BASE_CONVERSATION = 19200000
    private const val ID_SPAN = 100000

    /** 待分发的菜单动作:arg 为点击时传给 action 的 bean(主页菜单为 null)。 */
    private class Pending(val pluginId: String, val action: Any?, val arg: Any?)

    private val chatPending = ConcurrentHashMap<Int, Pending>()
    private val homePending = ConcurrentHashMap<Int, Pending>()
    private val conversationPending = ConcurrentHashMap<Int, Pending>()
    private val idSeq = AtomicInteger(0)

    private fun nextId(base: Int): Int = base + (idSeq.incrementAndGet() % ID_SPAN)

    private val mainHandler = Handler(Looper.getMainLooper())

    fun hook(classLoader: ClassLoader) {
        hookChatMenu()
        hookHomeMenu()
        hookConversationMenu()
        hookChatFooterCapture(classLoader)
    }

    private fun defaultIcon(context: Context?): Drawable? = runCatching {
        context?.getDrawable(android.R.drawable.ic_menu_info_details)
    }.getOrNull()

    // ================= 聊天消息长按菜单 =================
    // 移植 WeKit WeChatMessageContextMenuApi:
    // - 构建:hookBefore 构建方法,args[0] 为菜单对象(其上有
    //   add(int, CharSequence, Drawable) -> MenuItem 的方法),
    //   args[1] 为被长按的条目 View,消息对象从 View.tag 里取;
    // - 选中:hookBefore 选中方法,args[0] 为 android.view.MenuItem,
    //   命中自有 id 后执行 action 并做菜单收尾,再把结果置空消费掉。

    private fun hookChatMenu() {
        val create = Targets.chatMenuCreateMethod ?: run {
            Logger.w("WeChatUiHooks: 聊天菜单构建方法未定位,聊天菜单注入不可用")
            return
        }
        runCatching {
            XposedBridge.hookMethod(create, object : XC_MethodHook() {
                override fun beforeHookedMethod(param: MethodHookParam) {
                    runCatching { injectChatMenu(param) }
                        .onFailure { Logger.w("WeChatUiHooks: 聊天菜单注入异常: $it") }
                }
            })
            Logger.i("WeChatUiHooks: 聊天菜单构建已 hook")
        }.onFailure { Logger.e("WeChatUiHooks: 聊天菜单构建挂载失败", it) }

        val select = Targets.chatMenuSelectMethod ?: run {
            Logger.w("WeChatUiHooks: 聊天菜单选中方法未定位,聊天菜单点击不可用")
            return
        }
        runCatching {
            XposedBridge.hookMethod(select, object : XC_MethodHook() {
                override fun beforeHookedMethod(param: MethodHookParam) {
                    runCatching { handleChatMenuSelect(param) }
                        .onFailure { Logger.w("WeChatUiHooks: 聊天菜单点击处理异常: $it") }
                }
            })
            Logger.i("WeChatUiHooks: 聊天菜单选中已 hook")
        }.onFailure { Logger.e("WeChatUiHooks: 聊天菜单选中挂载失败", it) }
    }

    private fun injectChatMenu(param: XC_MethodHook.MethodHookParam) {
        val menu = param.args.getOrNull(0) ?: return
        val view = param.args.getOrNull(1) as? View ?: return
        val rawMsg = msgInfoFromTag(view.tag) ?: run {
            Logger.w("WeChatUiHooks: 聊天菜单构建时未能从 tag 取到消息对象")
            return
        }
        val bean = MsgInfoBean(MsgInfoModel.fromInstance(rawMsg))
        val items = PluginHost.collectChatMenuItems(bean)
        if (items.isEmpty()) return

        // 菜单对象上的 add(int, CharSequence, Drawable) 方法(同 WeKit 的挑法)
        val addMethod = Reflect.allMethods(menu.javaClass).firstOrNull { m ->
            m.parameterCount == 3 &&
                (m.parameterTypes[0] == Int::class.javaPrimitiveType || m.parameterTypes[0] == Int::class.java) &&
                m.parameterTypes[1] == CharSequence::class.java &&
                m.parameterTypes[2] == Drawable::class.java &&
                MenuItem::class.java.isAssignableFrom(m.returnType)
        } ?: run {
            Logger.w("WeChatUiHooks: 聊天菜单对象未找到 add(int, CharSequence, Drawable) 方法")
            return
        }

        chatPending.clear()
        val icon = defaultIcon(view.context)
        items.forEach { item ->
            val id = nextId(ID_BASE_CHAT)
            runCatching {
                addMethod.invoke(menu, id, item.title, icon)
                chatPending[id] = Pending(item.pluginId, item.action, bean)
            }.onFailure { Logger.w("WeChatUiHooks: 聊天菜单项注入失败: $it") }
        }
    }

    private fun handleChatMenuSelect(param: XC_MethodHook.MethodHookParam) {
        val menuItem = param.args.getOrNull(0) as? MenuItem ?: return
        val pending = chatPending.remove(menuItem.itemId) ?: return
        PluginHost.dispatchMenuClick(pending.pluginId, pending.action, pending.arg)
        // 命中自有菜单项:按 WeKit 同款做菜单收尾(触发长按监听器上的两个
        // 无参收尾回调,让弹窗/状态正常关闭),再消费掉本次选中。
        runCatching { finishChatMenuSelection(param.thisObject) }
            .onFailure { Logger.w("WeChatUiHooks: 聊天菜单收尾失败: $it") }
        param.result = null
    }

    /**
     * 从条目 View 的 tag(DataTag)里取 MsgInfo 实例(同 WeKit
     * WeMessageApi.getMsgInfoFromTag):先找 tag 上返回 MsgInfo 的无参
     * 方法(可声明在父类),没有再找 MsgInfo 类型的字段。
     */
    private fun msgInfoFromTag(tag: Any?): Any? {
        if (tag == null) return null
        val infoClass = Targets.msgInfoClass ?: return null
        Reflect.callFirstMethodReturning(tag, infoClass)?.let { return it }
        return Reflect.findFieldByType(tag, infoClass)
    }

    /**
     * 聊天菜单选中后的收尾(移植 WeKit finishMenuSelection):选中处理
     * 对象上持有长按监听器,监听器上有两个「抽象类、恰有一个无参 void
     * 抽象方法」类型的回调字段,逐个触发其实现方法。数量不符时只打日志
     * 跳过(不像 WeKit 那样抛错断掉整个选中处理)。
     */
    private fun finishChatMenuSelection(selectHandler: Any?) {
        if (selectHandler == null) return
        val listener = Reflect.allFields(selectHandler.javaClass).firstOrNull { f ->
            View.OnLongClickListener::class.java.isAssignableFrom(f.type)
        }?.let { f -> runCatching { f.get(selectHandler) }.getOrNull() } ?: return
        val cleanupFields = Reflect.allFields(listener.javaClass).filter { f ->
            val t = f.type
            !t.isInterface && Modifier.isAbstract(t.modifiers) &&
                t.declaredMethods.count { Modifier.isAbstract(it.modifiers) } == 1 &&
                t.declaredMethods.single { Modifier.isAbstract(it.modifiers) }.let {
                    it.parameterCount == 0 && it.returnType == Void.TYPE
                }
        }
        if (cleanupFields.size != 2) {
            Logger.w("WeChatUiHooks: 聊天菜单收尾回调数量=${cleanupFields.size}(期望 2),跳过收尾")
            return
        }
        cleanupFields.forEach { f ->
            val callback = runCatching { f.get(listener) }.getOrNull() ?: return@forEach
            Reflect.allMethods(callback.javaClass).firstOrNull { m ->
                m.parameterCount == 0 && m.returnType == Void.TYPE
            }?.let { m -> runCatching { m.invoke(callback) } }
        }
    }

    // ================= 主页加号菜单 =================
    // 移植 WeKit WeHomeScreenPopupMenuApi:
    // - 构建:hookAfter 组装方法,宿主对象(PlusSubMenuHelper;8.0.70+ 该
    //   方法在 HomeUI 上触发,thisObject 为 HomeUI 时先取其内部的
    //   helper 字段)持有 SparseArray<菜单项包装> 与 BaseAdapter;
    //   把数据类实例 (id, 标题, "", 图标资源, 0) 包进包装类后追加到
    //   SparseArray 末尾并 notifyDataSetChanged;
    // - 点击:hookBefore 点击处理方法,args[2] 为位置,从 SparseArray
    //   取回包装 → 数据 → 第二个 int 字段即注入时的 id。
    // 与 WeKit 的差异:图标不用 fakeResId 拦截替换,直接给数据类填
    // 系统默认图标的框架资源 id;点击命中后不拦截原方法(同 WeKit)。

    private fun hookHomeMenu() {
        val add = Targets.homeMenuAddMethod ?: run {
            Logger.w("WeChatUiHooks: 主页菜单构建方法未定位,主页菜单注入不可用")
            return
        }
        runCatching {
            XposedBridge.hookMethod(add, object : XC_MethodHook() {
                override fun afterHookedMethod(param: MethodHookParam) {
                    runCatching { injectHomeMenu(param) }
                        .onFailure { Logger.w("WeChatUiHooks: 主页菜单注入异常: $it") }
                }
            })
            Logger.i("WeChatUiHooks: 主页菜单构建已 hook")
        }.onFailure { Logger.e("WeChatUiHooks: 主页菜单构建挂载失败", it) }

        val click = Targets.homeMenuClickMethod ?: run {
            Logger.w("WeChatUiHooks: 主页菜单点击方法未定位,主页菜单点击不可用")
            return
        }
        runCatching {
            XposedBridge.hookMethod(click, object : XC_MethodHook() {
                override fun beforeHookedMethod(param: MethodHookParam) {
                    runCatching { handleHomeMenuClick(param) }
                        .onFailure { Logger.w("WeChatUiHooks: 主页菜单点击处理异常: $it") }
                }
            })
            Logger.i("WeChatUiHooks: 主页菜单点击已 hook")
        }.onFailure { Logger.e("WeChatUiHooks: 主页菜单点击挂载失败", it) }
    }

    /** 从菜单宿主对象(thisObject)里取菜单项 SparseArray(字段值)。 */
    @Suppress("UNCHECKED_CAST")
    private fun homeMenuItemsArray(holder: Any): SparseArray<Any?>? =
        Reflect.findFieldByType(holder, SparseArray::class.java) as? SparseArray<Any?>

    private fun injectHomeMenu(param: XC_MethodHook.MethodHookParam) {
        var holder = param.thisObject ?: return
        // 8.0.70+ 构建方法在 HomeUI 上:helper 是它内部的一个字段
        if (holder.javaClass.simpleName == "HomeUI") {
            val clickDecl = Targets.homeMenuClickMethod?.declaringClass ?: return
            holder = Reflect.findFieldByType(holder, clickDecl) ?: run {
                Logger.w("WeChatUiHooks: HomeUI 内未找到主页菜单 helper 字段")
                return
            }
        }
        val items = PluginHost.collectHomeMenuItems()
        if (items.isEmpty()) return
        val dataClass = Targets.homeMenuItemDataClass ?: run {
            Logger.w("WeChatUiHooks: 主页菜单数据类未定位,跳过注入")
            return
        }
        val wrapperClass = Targets.homeMenuItemWrapperClass ?: run {
            Logger.w("WeChatUiHooks: 主页菜单包装类未定位,跳过注入")
            return
        }
        val sparse = homeMenuItemsArray(holder) ?: run {
            Logger.w("WeChatUiHooks: 主页菜单宿主未找到 SparseArray 字段")
            return
        }
        val adapter = Reflect.findFieldByType(holder, BaseAdapter::class.java) as? BaseAdapter
        val dataCtor = dataClass.declaredConstructors.firstOrNull { c ->
            c.parameterTypes.contentEquals(
                arrayOf(
                    Int::class.javaPrimitiveType, String::class.java, String::class.java,
                    Int::class.javaPrimitiveType, Int::class.javaPrimitiveType
                )
            )
        } ?: dataClass.declaredConstructors.firstOrNull { it.parameterCount == 5 } ?: run {
            Logger.w("WeChatUiHooks: 主页菜单数据类未找到 5 参构造器")
            return
        }
        dataCtor.isAccessible = true
        val wrapperCtor = wrapperClass.declaredConstructors.firstOrNull { it.parameterCount == 1 }
            ?: run {
                Logger.w("WeChatUiHooks: 主页菜单包装类未找到 1 参构造器")
                return
            }
        wrapperCtor.isAccessible = true

        homePending.clear()
        items.forEach { item ->
            val id = nextId(ID_BASE_HOME)
            runCatching {
                val data = dataCtor.newInstance(
                    id, item.title, "", android.R.drawable.ic_menu_info_details, 0
                )
                val wrapper = wrapperCtor.newInstance(data)
                sparse.put(sparse.size(), wrapper)
                homePending[id] = Pending(item.pluginId, item.action, null)
            }.onFailure { Logger.w("WeChatUiHooks: 主页菜单项注入失败: $it") }
        }
        if (adapter != null) {
            mainHandler.post { runCatching { adapter.notifyDataSetChanged() } }
        }
    }

    private fun handleHomeMenuClick(param: XC_MethodHook.MethodHookParam) {
        val holder = param.thisObject ?: return
        val sparse = homeMenuItemsArray(holder) ?: return
        val position = param.args.getOrNull(2) as? Int ?: return
        val wrapper = runCatching { sparse.get(position) }.getOrNull() ?: return
        val dataClass = Targets.homeMenuItemDataClass ?: return
        val data = Reflect.findFieldByType(wrapper, dataClass) ?: return
        // 数据类的第二个 int 字段为菜单项 id(同 WeKit 的读法)
        val intFields = Reflect.allFields(data.javaClass).filter { f ->
            f.type == Int::class.javaPrimitiveType || f.type == Int::class.java
        }
        val id = intFields.getOrNull(1)?.let { f ->
            runCatching { f.getInt(data) }.getOrNull()
        } ?: return
        val pending = homePending[id] ?: return
        PluginHost.dispatchMenuClick(pending.pluginId, pending.action, null)
        // 不消费原方法(同 WeKit):宿主按自有 id 表处理,命中不到即无动作
    }

    // ================= 会话列表长按菜单 =================
    // 移植 WeKit WeConversationContextMenuApi:
    // - 构建:hookAfter onCreateContextMenu,args[0] 为 android 的
    //   ContextMenu(真 android.view.Menu,可直接 add),args[2] 为
    //   AdapterContextMenuInfo;会话上下文从长按监听器(thisObject)
    //   的字段里解出(Activity / 非 final 的 String 即 talker /
    //   com.tencent.mm.storage.* 类型的会话实体);
    // - 选中:hookAfter 选中方法,args[0] 为 MenuItem,按 itemId 查
    //   待分发表。点击时传构建时快照的 ConversationBean(WeKit 是在
    //   点击时重新解上下文,语义等价:同一会话的实体快照)。

    private fun hookConversationMenu() {
        val create = Targets.conversationMenuCreateMethod ?: run {
            Logger.w("WeChatUiHooks: 会话菜单构建方法未定位,会话菜单注入不可用")
            return
        }
        runCatching {
            XposedBridge.hookMethod(create, object : XC_MethodHook() {
                override fun afterHookedMethod(param: MethodHookParam) {
                    runCatching { injectConversationMenu(param) }
                        .onFailure { Logger.w("WeChatUiHooks: 会话菜单注入异常: $it") }
                }
            })
            Logger.i("WeChatUiHooks: 会话菜单构建已 hook")
        }.onFailure { Logger.e("WeChatUiHooks: 会话菜单构建挂载失败", it) }

        val select = Targets.conversationMenuSelectMethod ?: run {
            Logger.w("WeChatUiHooks: 会话菜单选中方法未定位,会话菜单点击不可用")
            return
        }
        runCatching {
            XposedBridge.hookMethod(select, object : XC_MethodHook() {
                override fun afterHookedMethod(param: MethodHookParam) {
                    runCatching { handleConversationMenuSelect(param) }
                        .onFailure { Logger.w("WeChatUiHooks: 会话菜单点击处理异常: $it") }
                }
            })
            Logger.i("WeChatUiHooks: 会话菜单选中已 hook")
        }.onFailure { Logger.e("WeChatUiHooks: 会话菜单选中挂载失败", it) }
    }

    private class ConversationCtx(
        val activity: Activity,
        val talker: String,
        val conversation: Any?
    )

    /** 从会话长按监听器实例里解出上下文(同 WeKit resolveContext 的字段挑法)。 */
    private fun resolveConversationContext(listener: Any): ConversationCtx? {
        val fields = Reflect.allFields(listener.javaClass)
        val activity = fields.firstOrNull { it.type == Activity::class.java }
            ?.let { f -> runCatching { f.get(listener) }.getOrNull() } as? Activity
            ?: return null
        val talker = fields.firstOrNull { f ->
            f.type == String::class.java && !Modifier.isFinal(f.modifiers)
        }?.let { f -> runCatching { f.get(listener) }.getOrNull() } as? String ?: ""
        val conversation = fields.firstOrNull { f ->
            f.type.name.startsWith("com.tencent.mm.storage")
        }?.let { f -> runCatching { f.get(listener) }.getOrNull() }
        return ConversationCtx(activity, talker, conversation)
    }

    private fun injectConversationMenu(param: XC_MethodHook.MethodHookParam) {
        val menu = param.args.getOrNull(0) as? ContextMenu ?: return
        val info = param.args.getOrNull(2) as? AdapterView.AdapterContextMenuInfo
        val groupId = info?.position ?: 0
        val listener = param.thisObject ?: return
        val ctx = resolveConversationContext(listener) ?: run {
            Logger.w("WeChatUiHooks: 会话菜单构建时未能解出会话上下文")
            return
        }
        val conversation = ctx.conversation ?: run {
            Logger.w("WeChatUiHooks: 会话菜单构建时会话实体为空(talker=${ctx.talker}),跳过注入")
            return
        }
        val bean = ConversationBean(conversation)
        val items = PluginHost.collectConversationMenuItems(bean)
        if (items.isEmpty()) return

        conversationPending.clear()
        val icon = defaultIcon(ctx.activity)
        items.forEach { item ->
            val id = nextId(ID_BASE_CONVERSATION)
            runCatching {
                val menuItem = menu.add(groupId, id, 0, item.title)
                if (icon != null) menuItem.icon = icon
                conversationPending[id] = Pending(item.pluginId, item.action, bean)
            }.onFailure { Logger.w("WeChatUiHooks: 会话菜单项注入失败: $it") }
        }
    }

    private fun handleConversationMenuSelect(param: XC_MethodHook.MethodHookParam) {
        val menuItem = param.args.getOrNull(0) as? MenuItem ?: return
        val pending = conversationPending.remove(menuItem.itemId) ?: return
        PluginHost.dispatchMenuClick(pending.pluginId, pending.action, pending.arg)
    }

    // ================= 聊天输入框读写 =================
    // ChatFooter 类名不混淆(同 CurrentConversation 的数据源):在其
    // setUserName 被调时顺带捕获实例(弱引用,聊天页销毁后自动失效),
    // 输入框读写沿用 CurrentConversation 已验证的视图树遍历找 EditText。

    @Volatile
    private var chatFooterRef: WeakReference<View>? = null

    private fun hookChatFooterCapture(classLoader: ClassLoader) {
        runCatching {
            val clazz = XposedHelpers.findClass(CLS_CHAT_FOOTER, classLoader)
            XposedBridge.hookAllMethods(clazz, "setUserName", object : XC_MethodHook() {
                override fun afterHookedMethod(param: MethodHookParam) {
                    (param.thisObject as? View)?.let { chatFooterRef = WeakReference(it) }
                }
            })
            Logger.i("WeChatUiHooks: ChatFooter 实例捕获已 hook(输入框读写)")
        }.onFailure { Logger.w("WeChatUiHooks: ChatFooter 实例捕获失败: $it") }
    }

    private fun findEditText(root: View): EditText? {
        if (root is EditText) return root
        if (root is ViewGroup) {
            for (i in 0 until root.childCount) {
                val t = findEditText(root.getChildAt(i))
                if (t != null) return t
            }
        }
        return null
    }

    /** 读当前聊天输入框文本;不在聊天页/实例已失效时返回空串。 */
    fun getInputText(): String {
        val footer = chatFooterRef?.get() ?: return ""
        return runCatching { findEditText(footer)?.text?.toString() ?: "" }.getOrDefault("")
    }

    /** 写当前聊天输入框文本(切主线程执行,setText 会连带触发发送按钮状态刷新);成功返回 true。 */
    fun setInputText(text: String): Boolean {
        val footer = chatFooterRef?.get() ?: return false
        val edit = runCatching { findEditText(footer) }.getOrNull() ?: return false
        mainHandler.post {
            runCatching {
                edit.setText(text)
                edit.setSelection(edit.text?.length ?: 0)
            }.onFailure { Logger.w("WeChatUiHooks: setInputText 执行失败: $it") }
        }
        return true
    }

    // ---- 软键盘弹收(第七批) ----
    // 基于已捕获的 ChatFooter 输入框 + 系统 InputMethodManager:
    // 弹出前先让输入框拿焦点(微信聊天页的常规弹键盘路径),收起用
    // 输入框的 windowToken。均切主线程执行;不在聊天页返回 false。

    /** 弹出软键盘(聚焦当前聊天输入框);不在聊天页/实例已失效返回 false。 */
    fun showKeyboard(): Boolean {
        val footer = chatFooterRef?.get() ?: return false
        val edit = runCatching { findEditText(footer) }.getOrNull() ?: return false
        mainHandler.post {
            runCatching {
                edit.requestFocus()
                val imm = edit.context.getSystemService(Context.INPUT_METHOD_SERVICE)
                    as? InputMethodManager
                imm?.showSoftInput(edit, InputMethodManager.SHOW_IMPLICIT)
            }.onFailure { Logger.w("WeChatUiHooks: showKeyboard 执行失败: $it") }
        }
        return true
    }

    /** 收起软键盘;不在聊天页/实例已失效返回 false。 */
    fun hideKeyboard(): Boolean {
        val footer = chatFooterRef?.get() ?: return false
        val edit = runCatching { findEditText(footer) }.getOrNull() ?: return false
        mainHandler.post {
            runCatching {
                val imm = edit.context.getSystemService(Context.INPUT_METHOD_SERVICE)
                    as? InputMethodManager
                imm?.hideSoftInputFromWindow(edit.windowToken, 0)
            }.onFailure { Logger.w("WeChatUiHooks: hideKeyboard 执行失败: $it") }
        }
        return true
    }

    // ---- 发送按钮点击 / 发送输入框内容(第八批) ----

    /** 在视图树里找文本恰为「发送」的 TextView(微信发送按钮形态)。 */
    private fun findSendButton(root: View): View? {
        if (root is android.widget.TextView && root !is EditText) {
            if (root.text?.toString() == "发送") return root
        }
        if (root is ViewGroup) {
            for (i in 0 until root.childCount) {
                val hit = findSendButton(root.getChildAt(i))
                if (hit != null) return hit
            }
        }
        return null
    }

    /**
     * 点击聊天页发送按钮(第八批):在已捕获的 ChatFooter 视图树里找
     * 「发送」按钮并 performClick(走微信原生发送监听,插件的
     * onClickSendBtn 拦截同样生效)。输入为空时发送按钮不出现,
     * 找不到返回 false。置信度:中(按钮靠文本识别,无定位实证)。
     */
    fun clickSendButton(): Boolean {
        val footer = chatFooterRef?.get() ?: return false
        val button = runCatching { findSendButton(footer) }.getOrNull() ?: run {
            Logger.w("WeChatUiHooks: clickSendButton 未找到发送按钮(输入为空?)")
            return false
        }
        mainHandler.post {
            runCatching { button.performClick() }
                .onFailure { Logger.w("WeChatUiHooks: clickSendButton 点击失败: $it") }
        }
        return true
    }

    /**
     * 把当前输入框内容直接发出(第八批):读输入框 → 经宿主既有
     * WeChatSender.sendText 异步发送到当前会话 → 清空输入框。
     * 不在聊天页 / 输入为空返回 false。
     */
    fun sendInputContent(): Boolean {
        val talker = CurrentConversation.targetTalker
        if (talker.isEmpty()) return false
        val text = getInputText()
        if (text.isEmpty()) {
            Logger.w("WeChatUiHooks: sendInputContent 输入为空")
            return false
        }
        val submitted = WeChatSender.sendText(talker, text)
        if (submitted) setInputText("")
        return submitted
    }
}
