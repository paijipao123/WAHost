package simple.hook.webox.core

import android.view.View
import android.view.ViewGroup
import android.widget.EditText
import de.robv.android.xposed.XC_MethodHook
import de.robv.android.xposed.XposedBridge
import de.robv.android.xposed.XposedHelpers

/**
 * 当前会话追踪 + 发送按钮拦截。
 *
 * - getTargetTalker 的数据源:hook ChatFooter.setUserName
 *   (参考 Ujhhgtg/WeKit 的 WeCurrentConversationApi,同法独立实现;
 *   ChatFooter 类名 com.tencent.mm.pluginsdk.ui.chat.ChatFooter 不混淆,可直接定位);
 * - onClickSendBtn:hook ChatFooter 发送监听的 onClick
 *   (Targets.chatFooterSendMethod,定位串来自 WeKit WeChatInputBarMenuApi),
 *   执行前从 ChatFooter 的输入框读出文本,交给插件分发;任一插件返回 true 则拦截。
 */
object CurrentConversation {

    private const val CLS_CHAT_FOOTER = "com.tencent.mm.pluginsdk.ui.chat.ChatFooter"

    @Volatile
    var targetTalker: String = ""

    /** 发送拦截回调:返回 true 表示拦截本次发送。由 PluginHost 注册。 */
    var sendIntercept: ((String) -> Boolean)? = null

    // ===== 第十四批:会话切换 / 输入文本变化监听(同一 hook 点) =====

    /** 当前会话变化回调(进入新会话时触发,参数为新 talker)。 */
    var talkerListener: ((String) -> Unit)? = null

    /** 输入框文本变化回调(300ms 去抖后触发,参数为当前全文)。 */
    var inputTextListener: ((String) -> Unit)? = null

    private val inputHandler = android.os.Handler(android.os.Looper.getMainLooper())

    @Volatile
    private var watchedFooter: View? = null

    private val inputChangedRunnable = Runnable {
        val footer = watchedFooter ?: return@Runnable
        val text = runCatching { readInputText(footer) }.getOrNull() ?: return@Runnable
        runCatching { inputTextListener?.invoke(text) }
            .onFailure { Logger.w("CurrentConversation: 输入变化回调异常: $it") }
    }

    fun hook(classLoader: ClassLoader) {
        hookChatFooter(classLoader)
        hookSendButton()
    }

    private fun hookChatFooter(classLoader: ClassLoader) {
        runCatching {
            val clazz = XposedHelpers.findClass(CLS_CHAT_FOOTER, classLoader)
            XposedBridge.hookAllMethods(clazz, "setUserName", object : XC_MethodHook() {
                override fun afterHookedMethod(param: MethodHookParam) {
                    val v = param.args.getOrNull(0) as? String
                    if (!v.isNullOrEmpty()) {
                        val changed = v != targetTalker
                        targetTalker = v
                        if (changed) {
                            runCatching { talkerListener?.invoke(v) }
                                .onFailure {
                                    Logger.w("CurrentConversation: 会话切换回调异常: $it")
                                }
                        }
                        (param.thisObject as? View)?.let { attachInputWatcher(it) }
                    }
                }
            })
            Logger.i("CurrentConversation: ChatFooter.setUserName 已 hook")
        }.onFailure { Logger.w("CurrentConversation: ChatFooter hook 失败: $it") }
    }

    /** 给 ChatFooter 的输入框挂文本监听(同一 footer 只挂一次)。 */
    private fun attachInputWatcher(footer: View) {
        if (watchedFooter === footer) return
        val edit = findEditText(footer) ?: return
        watchedFooter = footer
        runCatching {
            edit.addTextChangedListener(object : android.text.TextWatcher {
                override fun beforeTextChanged(
                    s: CharSequence?, start: Int, count: Int, after: Int
                ) {
                }

                override fun onTextChanged(
                    s: CharSequence?, start: Int, before: Int, count: Int
                ) {
                }

                override fun afterTextChanged(s: android.text.Editable?) {
                    inputHandler.removeCallbacks(inputChangedRunnable)
                    inputHandler.postDelayed(inputChangedRunnable, 300)
                }
            })
        }.onFailure { Logger.w("CurrentConversation: 输入监听挂载失败: $it") }
    }

    private fun findEditText(root: View): EditText? {
        if (root is EditText) return root
        if (root is ViewGroup) {
            for (i in 0 until root.childCount) {
                val e = findEditText(root.getChildAt(i))
                if (e != null) return e
            }
        }
        return null
    }

    private fun hookSendButton() {
        val method = Targets.chatFooterSendMethod ?: run {
            Logger.w("CurrentConversation: 发送方法未定位,onClickSendBtn 不可用")
            return
        }
        runCatching {
            XposedBridge.hookMethod(method, object : XC_MethodHook() {
                override fun beforeHookedMethod(param: MethodHookParam) {
                    val intercept = sendIntercept ?: return
                    val footer = Reflect.findFieldByType(
                        param.thisObject,
                        method.declaringClass.classLoader?.let { loader ->
                            runCatching { XposedHelpers.findClass(CLS_CHAT_FOOTER, loader) }.getOrNull()
                        } ?: return
                    ) as? View ?: return
                    val text = readInputText(footer) ?: return
                    if (runCatching { intercept(text) }.getOrDefault(false)) {
                        param.result = null
                        Logger.i("CurrentConversation: 发送已被插件拦截")
                    }
                }
            })
            Logger.i("CurrentConversation: 发送按钮已 hook")
        }.onFailure { Logger.w("CurrentConversation: 发送按钮 hook 失败: $it") }
    }

    /** 在 ChatFooter 视图树里找输入框并读文本。 */
    private fun readInputText(root: View): String? {
        if (root is EditText) return root.text?.toString()
        if (root is ViewGroup) {
            for (i in 0 until root.childCount) {
                val t = readInputText(root.getChildAt(i))
                if (t != null) return t
            }
        }
        return null
    }
}
