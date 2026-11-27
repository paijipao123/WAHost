package simple.hook.wahost.core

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
                    if (!v.isNullOrEmpty()) targetTalker = v
                }
            })
            Logger.i("CurrentConversation: ChatFooter.setUserName 已 hook")
        }.onFailure { Logger.w("CurrentConversation: ChatFooter hook 失败: $it") }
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
