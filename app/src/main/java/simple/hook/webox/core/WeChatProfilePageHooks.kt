package simple.hook.webox.core

import android.view.View
import de.robv.android.xposed.XC_MethodHook
import de.robv.android.xposed.XposedBridge
import de.robv.android.xposed.XposedHelpers
import simple.hook.webox.plugin.PluginHost
import java.util.concurrent.atomic.AtomicLong

/**
 * 个人页(「我」页)视图创建分发(第九批 G):给插件开
 * onProfilePage(view) 回调 —— 「我」页根视图创建完成时触发,
 * 插件可对整页做轻量装饰。
 *
 * 挂载点依据:WeKit HideMeTabPageItems.methodOnViewCreated ——
 * declaredClass "com.tencent.mm.ui.MoreTabUI"、name "onViewCreated",
 * hookAfter 取 args[0] 为页面根 ViewGroup。MoreTabUI 与
 * MainSettingsUI / MMActivity 同属不混淆类名(本工程 SettingsInjector
 * 已以字面类名挂载设置页),故这里同样按字面类名 findClass;类在
 * 当前版本找不到时打日志跳过,不硬凑其他挂载点。
 *
 * 约束同其他绑定回调:无插件声明时 hook 内立即返回;主线程轻量
 * 分发、不走 dispatchLock;异常吞掉并节流打日志。
 */
object WeChatProfilePageHooks {

    private const val CLS_MORE_TAB_UI = "com.tencent.mm.ui.MoreTabUI"

    private val failCount = AtomicLong(0)
    private val hooked = java.util.concurrent.atomic.AtomicBoolean(false)

    fun hook(classLoader: ClassLoader) {
        if (!hooked.compareAndSet(false, true)) return
        val cls = runCatching { XposedHelpers.findClass(CLS_MORE_TAB_UI, classLoader) }
            .getOrElse {
                Logger.w("WeChatProfilePageHooks: $CLS_MORE_TAB_UI 未找到,onProfilePage 不可用: $it")
                return
            }
        runCatching {
            XposedBridge.hookAllMethods(cls, "onViewCreated", object : XC_MethodHook() {
                override fun afterHookedMethod(param: MethodHookParam) {
                    if (!PluginHost.hasProfilePageListeners()) return
                    runCatching {
                        val root = param.args.getOrNull(0) as? View ?: return
                        PluginHost.dispatchProfilePage(root)
                    }.onFailure { t ->
                        val n = failCount.incrementAndGet()
                        if (n == 1L || n % 100L == 0L) {
                            Logger.w("WeChatProfilePageHooks: 个人页分发异常(第 $n 次): $t")
                        }
                    }
                }
            })
            Logger.i("WeChatProfilePageHooks: 个人页视图创建已 hook(onProfilePage)")
        }.onFailure { Logger.e("WeChatProfilePageHooks: 挂载失败", it) }
    }
}
