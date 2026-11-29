package simple.hook.webox.core

import android.content.BroadcastReceiver
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.os.BatteryManager
import android.os.Handler
import android.os.Looper
import simple.hook.webox.plugin.PluginHost

/**
 * 系统事件监听(第十批):剪贴板变化 / 屏幕亮灭 / 网络变化 /
 * 电量变化,统一转 PluginHost 分发给插件回调
 * (onClipboardChange / onScreenOn / onScreenOff /
 * onNetworkChange / onBatteryChange)。
 *
 * 安装时机:PluginHost.init 调用 [install];宿主 Application
 * 还没就绪(hostApp 为 null)或注册抛错时不硬崩,挂主线程延迟
 * 重试(最多 20 次,每次 3 秒),装上为止或放弃并打日志。
 * 网络/电量做去重:值没变不重复分发,防广播风暴刷爆回调。
 */
object WeChatEventExt {

    // ===== 第十四批:剪贴板历史(宿主侧留存,最近 50 条,连续重复去重) =====

    private const val CLIPBOARD_HISTORY_CAP = 50
    private val clipboardHistoryDeque = java.util.ArrayDeque<String>()

    private fun recordClipboard(text: String) {
        if (text.isEmpty()) return
        synchronized(clipboardHistoryDeque) {
            if (clipboardHistoryDeque.peekLast() == text) return
            clipboardHistoryDeque.addLast(text)
            while (clipboardHistoryDeque.size > CLIPBOARD_HISTORY_CAP) {
                clipboardHistoryDeque.removeFirst()
            }
        }
    }

    /** 剪贴板历史(新→旧)。 */
    fun clipboardHistory(limit: Int): List<String> {
        val n = limit.coerceIn(1, CLIPBOARD_HISTORY_CAP)
        synchronized(clipboardHistoryDeque) {
            return clipboardHistoryDeque.toList().reversed().take(n)
        }
    }

    fun clearClipboardHistory() {
        synchronized(clipboardHistoryDeque) { clipboardHistoryDeque.clear() }
    }

    @Volatile
    private var installed = false

    @Volatile
    private var retryCount = 0

    private val mainHandler = Handler(Looper.getMainLooper())

    @Volatile
    private var lastNetworkType: String? = null

    @Volatile
    private var lastBatteryLevel = -1

    @Volatile
    private var lastCharging: Boolean? = null

    fun install() {
        if (installed) return
        val app = DexResolver.hostApp()
        if (app == null) {
            scheduleRetry("hostApp 未就绪")
            return
        }
        synchronized(this) {
            if (installed) return
            val ok = runCatching { installInternal(app) }
                .onFailure { Logger.w("WeChatEventExt: 安装失败: $it") }
                .isSuccess
            if (ok) {
                installed = true
                Logger.i("WeChatEventExt: 系统事件监听已安装")
            } else {
                scheduleRetry("注册异常")
            }
        }
    }

    private fun scheduleRetry(reason: String) {
        if (installed) return
        if (retryCount >= 20) {
            Logger.w("WeChatEventExt: 重试耗尽,放弃安装($reason)")
            return
        }
        retryCount++
        Logger.i("WeChatEventExt: 延迟重试安装($reason,第 $retryCount 次)")
        mainHandler.postDelayed({ install() }, 3000)
    }

    private fun installInternal(app: Context) {
        // 剪贴板变化:监听器回调里读当前文本再分发(Android 10+ 对
        // 后台读剪贴板有限制,但本进程就是前台应用宿主自身,可读)
        runCatching {
            val cm = app.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager
            if (cm == null) {
                Logger.w("WeChatEventExt: ClipboardManager 不可用,跳过剪贴板监听")
            } else {
                cm.addPrimaryClipChangedListener {
                    runCatching {
                        val text = WeChatSystemExt.getClipboardText()
                        recordClipboard(text)
                        PluginHost.dispatchClipboardChange(text)
                    }.onFailure { Logger.w("WeChatEventExt: 剪贴板分发异常: $it") }
                }
            }
        }.onFailure { Logger.w("WeChatEventExt: 剪贴板监听注册失败: $it") }

        // 屏幕亮灭 + 电量:动态注册广播(SCREEN_ON/OFF 只能动态注册)
        runCatching {
            val filter = IntentFilter().apply {
                addAction(Intent.ACTION_SCREEN_ON)
                addAction(Intent.ACTION_SCREEN_OFF)
                addAction(Intent.ACTION_BATTERY_CHANGED)
            }
            app.registerReceiver(object : BroadcastReceiver() {
                override fun onReceive(context: Context?, intent: Intent?) {
                    runCatching { handleBroadcast(intent) }
                        .onFailure { Logger.w("WeChatEventExt: 广播处理异常: $it") }
                }
            }, filter)
        }.onFailure { Logger.w("WeChatEventExt: 广播注册失败: $it") }

        // 网络变化:默认网络回调,类型口径复用 WeChatSystemExt
        runCatching {
            val cm = app.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager
            if (cm == null) {
                Logger.w("WeChatEventExt: ConnectivityManager 不可用,跳过网络监听")
            } else {
                cm.registerDefaultNetworkCallback(object : ConnectivityManager.NetworkCallback() {
                    override fun onAvailable(network: Network) = pushNetworkType()
                    override fun onLost(network: Network) = pushNetworkType()
                    override fun onCapabilitiesChanged(
                        network: Network,
                        networkCapabilities: NetworkCapabilities
                    ) = pushNetworkType()

                    override fun onUnavailable() = pushNetworkType()
                })
                pushNetworkType()
            }
        }.onFailure { Logger.w("WeChatEventExt: 网络回调注册失败: $it") }
    }

    private fun handleBroadcast(intent: Intent?) {
        intent ?: return
        when (intent.action) {
            Intent.ACTION_SCREEN_ON -> PluginHost.dispatchScreenOn()
            Intent.ACTION_SCREEN_OFF -> PluginHost.dispatchScreenOff()
            Intent.ACTION_BATTERY_CHANGED -> {
                val level = intent.getIntExtra(BatteryManager.EXTRA_LEVEL, -1)
                val scale = intent.getIntExtra(BatteryManager.EXTRA_SCALE, -1)
                val percent = if (level >= 0 && scale > 0) level * 100 / scale else -1
                val status = intent.getIntExtra(BatteryManager.EXTRA_STATUS, -1)
                val charging = status == BatteryManager.BATTERY_STATUS_CHARGING ||
                    status == BatteryManager.BATTERY_STATUS_FULL
                if (percent != lastBatteryLevel || charging != lastCharging) {
                    lastBatteryLevel = percent
                    lastCharging = charging
                    PluginHost.dispatchBatteryChange(percent, charging)
                }
            }
        }
    }

    private fun pushNetworkType() {
        runCatching {
            val type = WeChatSystemExt.getNetworkType()
            if (type != lastNetworkType) {
                lastNetworkType = type
                PluginHost.dispatchNetworkChange(type)
            }
        }.onFailure { Logger.w("WeChatEventExt: 网络类型分发异常: $it") }
    }
}
