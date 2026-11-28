package simple.hook.webox.core

import de.robv.android.xposed.XposedBridge

/** 统一日志:输出到 LSPosed 日志,前缀 [WeBox]。 */
object Logger {
    const val TAG = "WeBox"

    @JvmStatic
    fun i(msg: String) {
        XposedBridge.log("[$TAG] [I] $msg")
    }

    @JvmStatic
    fun w(msg: String) {
        XposedBridge.log("[$TAG] [W] $msg")
    }

    @JvmStatic
    fun e(msg: String, t: Throwable? = null) {
        XposedBridge.log("[$TAG] [E] $msg" + (t?.let { " | $it" } ?: ""))
    }
}
