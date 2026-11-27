package simple.hook.wahost.plugin

import de.robv.android.xposed.XC_MethodHook

/**
 * WA PluginHookMethod 的 HookHandle 对应物:
 * 由宿主 hookBefore/hookAfter/hookReplace 返回,插件保存它并在 onUnload 里 unhook。
 */
class HookHandle internal constructor(
    private val unhookRef: XC_MethodHook.Unhook?
) {
    @Volatile
    var isActive: Boolean = unhookRef != null
        private set

    fun unhook() {
        if (!isActive) return
        isActive = false
        runCatching { unhookRef?.unhook() }
    }
}
