package simple.hook.webox.core

import de.robv.android.xposed.XposedBridge

/** 统一日志:输出到 LSPosed 日志,前缀 [WeBox]。 */
object Logger {
    const val TAG = "WeBox"

    // 第十四批:内存滚动缓冲(最近 300 条),供插件经 getRecentHostLogs 直读
    // 宿主日志做自诊断。纯追加,不改变既有输出行为。
    private const val BUFFER_CAP = 300
    private val buffer = java.util.ArrayDeque<String>()

    private fun push(line: String) {
        val stamped = "${System.currentTimeMillis()} $line"
        synchronized(buffer) {
            buffer.addLast(stamped)
            while (buffer.size > BUFFER_CAP) buffer.removeFirst()
        }
    }

    /** 最近 count 条日志(旧→新,含级别与时间戳)。 */
    fun recent(count: Int): List<String> {
        val n = count.coerceIn(1, BUFFER_CAP)
        synchronized(buffer) {
            val all = buffer.toList()
            return if (all.size <= n) all else all.subList(all.size - n, all.size)
        }
    }

    fun bufferedCount(): Int = synchronized(buffer) { buffer.size }

    @JvmStatic
    fun i(msg: String) {
        push("[I] $msg")
        XposedBridge.log("[$TAG] [I] $msg")
    }

    @JvmStatic
    fun w(msg: String) {
        push("[W] $msg")
        XposedBridge.log("[$TAG] [W] $msg")
    }

    @JvmStatic
    fun e(msg: String, t: Throwable? = null) {
        push("[E] $msg" + (t?.let { " | $it" } ?: ""))
        XposedBridge.log("[$TAG] [E] $msg" + (t?.let { " | $it" } ?: ""))
    }
}
