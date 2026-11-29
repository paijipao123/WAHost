package simple.hook.webox.core

import android.app.AlarmManager
import android.app.PendingIntent
import android.content.ClipData
import android.content.ClipboardManager
import android.content.ContentValues
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.net.Uri
import android.os.BatteryManager
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.PowerManager
import android.os.Process
import android.os.VibrationEffect
import android.os.Vibrator
import android.provider.MediaStore
import android.provider.Settings
import android.widget.Toast
import java.io.File
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/**
 * 系统工具家族(第八批第六面):宿主层能力,不依赖微信内部类,
 * 全部走标准 Android API(证据即 Android SDK 本身)。
 *
 * 上下文取微信 Application(DexResolver.hostApp);Toast / 剪贴板
 * 读 / 外部浏览器拉起切主线程。剪贴板读在 Android 10+ 对非焦点
 * 应用有限制,本进程即微信自身进程,聊天界面在前台时可读。
 */
object WeChatSystemExt {

    private val mainHandler = Handler(Looper.getMainLooper())

    private fun app(): Context? = DexResolver.hostApp()

    /** 在微信进程内弹 Toast(主线程,无插件前缀,区别于 ApiBridge.toast)。 */
    fun showToast(text: String): Boolean {
        if (text.isEmpty()) return false
        val ctx = app() ?: return false
        mainHandler.post {
            runCatching { Toast.makeText(ctx, text, Toast.LENGTH_SHORT).show() }
                .onFailure { Logger.w("WeChatSystemExt: showToast 失败: $it") }
        }
        return true
    }

    /** 读系统剪贴板纯文本(主线程同步取;无内容返回空串)。 */
    fun getClipboardText(): String {
        val ctx = app() ?: return ""
        return onMainSync {
            runCatching {
                val cm = ctx.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager
                    ?: return@onMainSync ""
                val clip = cm.primaryClip ?: return@onMainSync ""
                if (clip.itemCount == 0) return@onMainSync ""
                clip.getItemAt(0)?.coerceToText(ctx)?.toString() ?: ""
            }.getOrElse {
                Logger.w("WeChatSystemExt: getClipboardText 失败: $it")
                ""
            }
        } ?: ""
    }

    /** 写系统剪贴板纯文本(主线程)。 */
    fun setClipboardText(text: String): Boolean {
        val ctx = app() ?: return false
        return onMainSync {
            runCatching {
                val cm = ctx.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager
                    ?: return@onMainSync false
                cm.setPrimaryClip(ClipData.newPlainText("WeBox", text))
                true
            }.getOrElse {
                Logger.w("WeChatSystemExt: setClipboardText 失败: $it")
                false
            }
        } ?: false
    }

    /** 震动指定毫秒(VibrationEffect 一次性震动,minSdk 26 起可用)。 */
    fun vibrate(ms: Long): Boolean {
        if (ms <= 0) return false
        val ctx = app() ?: return false
        return runCatching {
            val vibrator = ctx.getSystemService(Context.VIBRATOR_SERVICE) as? Vibrator
                ?: return false
            vibrator.vibrate(VibrationEffect.createOneShot(ms, VibrationEffect.DEFAULT_AMPLITUDE))
            true
        }.getOrElse {
            Logger.w("WeChatSystemExt: vibrate 失败: $it")
            false
        }
    }

    /**
     * 把本地图片存进系统相册(第八批):MediaStore 插入 Pictures/WeBox
     * 并拷贝字节(Q+ 的 RELATIVE_PATH + IS_PENDING 两段式)。低于
     * Android 10 无免权限写相册的标准路子,返回 false 并打日志。
     * 同步做文件 IO,插件应在后台线程调用。
     */
    fun saveImageToGallery(path: String): Boolean {
        val file = File(path)
        if (!file.isFile) {
            Logger.w("WeChatSystemExt: saveImageToGallery 文件不存在: $path")
            return false
        }
        if (Build.VERSION.SDK_INT < 29) {
            Logger.w("WeChatSystemExt: saveImageToGallery 需要 Android 10+,当前 API=${Build.VERSION.SDK_INT}")
            return false
        }
        val ctx = app() ?: return false
        val mime = when (file.extension.lowercase()) {
            "png" -> "image/png"
            "gif" -> "image/gif"
            "webp" -> "image/webp"
            else -> "image/jpeg"
        }
        return runCatching {
            val resolver = ctx.contentResolver
            val values = ContentValues().apply {
                put(MediaStore.Images.Media.DISPLAY_NAME, file.name)
                put(MediaStore.Images.Media.MIME_TYPE, mime)
                put(MediaStore.Images.Media.RELATIVE_PATH, "Pictures/WeBox")
                put(MediaStore.Images.Media.IS_PENDING, 1)
            }
            val uri = resolver.insert(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, values)
                ?: throw IllegalStateException("MediaStore insert 返回 null")
            try {
                val out = resolver.openOutputStream(uri)
                    ?: throw IllegalStateException("MediaStore openOutputStream 返回 null")
                out.use { o -> file.inputStream().use { it.copyTo(o) } }
                values.clear()
                values.put(MediaStore.Images.Media.IS_PENDING, 0)
                resolver.update(uri, values, null, null)
            } catch (e: Throwable) {
                runCatching { resolver.delete(uri, null, null) }
                throw e
            }
            true
        }.getOrElse {
            Logger.w("WeChatSystemExt: saveImageToGallery 失败: ${DbCapture.describe(it)}")
            false
        }
    }

    /** 设备型号(Build.MANUFACTURER + Build.MODEL 直读)。 */
    fun getDeviceModel(): String =
        listOf(Build.MANUFACTURER, Build.MODEL).filter { it.isNotBlank() }.joinToString(" ")

    /** 系统版本串("Android 14 (API 34)" 形态,Build.VERSION 直读)。 */
    fun getAndroidVersion(): String =
        "Android ${Build.VERSION.RELEASE} (API ${Build.VERSION.SDK_INT})"

    /**
     * 用系统浏览器打开链接(ACTION_VIEW):优先从当前微信 Activity
     * 拉起,无 Activity 时用 Application + NEW_TASK。仅接受
     * http/https 链接。
     */
    fun openUrl(url: String): Boolean {
        val u = url.trim()
        if (!u.startsWith("http://") && !u.startsWith("https://")) {
            Logger.w("WeChatSystemExt: openUrl 仅支持 http/https: $url")
            return false
        }
        return onMainSync {
            runCatching {
                val intent = Intent(Intent.ACTION_VIEW, Uri.parse(u))
                val act = WeChatUiExt.currentActivity()
                if (act != null) {
                    act.startActivity(intent)
                } else {
                    val ctx = app() ?: return@onMainSync false
                    intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                    ctx.startActivity(intent)
                }
                true
            }.getOrElse {
                Logger.w("WeChatSystemExt: openUrl 失败: $it")
                false
            }
        } ?: false
    }

    // ===== 第九批:设备状态 / 重启 / 应用详情页(仍是标准 Android API) =====

    /** restartWeChat 拉起用的 PendingIntent requestCode(任意固定值)。 */
    private const val REQ_RESTART_WECHAT = 0x5742

    /** 电量百分比(0..100):粘性广播 ACTION_BATTERY_CHANGED 直读,免权限;失败返回 -1。 */
    fun getBatteryLevel(): Int {
        val ctx = app() ?: return -1
        return runCatching {
            val intent = ctx.registerReceiver(null, IntentFilter(Intent.ACTION_BATTERY_CHANGED))
                ?: return -1
            val level = intent.getIntExtra(BatteryManager.EXTRA_LEVEL, -1)
            val scale = intent.getIntExtra(BatteryManager.EXTRA_SCALE, -1)
            if (level < 0 || scale <= 0) -1 else level * 100 / scale
        }.getOrElse {
            Logger.w("WeChatSystemExt: getBatteryLevel 失败: $it")
            -1
        }
    }

    /** 是否正在充电:粘性广播 status 为 CHARGING / FULL 时为 true。 */
    fun isCharging(): Boolean {
        val ctx = app() ?: return false
        return runCatching {
            val intent = ctx.registerReceiver(null, IntentFilter(Intent.ACTION_BATTERY_CHANGED))
                ?: return false
            val status = intent.getIntExtra(BatteryManager.EXTRA_STATUS, -1)
            status == BatteryManager.BATTERY_STATUS_CHARGING ||
                status == BatteryManager.BATTERY_STATUS_FULL
        }.getOrElse {
            Logger.w("WeChatSystemExt: isCharging 失败: $it")
            false
        }
    }

    /** 当前网络类型:"wifi" / "mobile" / "none",以太网等其他传输返回 "other"。 */
    fun getNetworkType(): String {
        val ctx = app() ?: return "none"
        return runCatching {
            val cm = ctx.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager
                ?: return "none"
            val network = cm.activeNetwork ?: return "none"
            val caps = cm.getNetworkCapabilities(network) ?: return "none"
            when {
                caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) -> "wifi"
                caps.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR) -> "mobile"
                else -> "other"
            }
        }.getOrElse {
            Logger.w("WeChatSystemExt: getNetworkType 失败: $it")
            "none"
        }
    }

    /** 屏幕是否点亮(PowerManager.isInteractive)。 */
    fun isScreenOn(): Boolean {
        val ctx = app() ?: return false
        return runCatching {
            val pm = ctx.getSystemService(Context.POWER_SERVICE) as? PowerManager
                ?: return false
            pm.isInteractive
        }.getOrElse {
            Logger.w("WeChatSystemExt: isScreenOn 失败: $it")
            false
        }
    }

    /**
     * 重启微信:先用 AlarmManager 挂一个 600ms 后拉起宿主的
     * PendingIntent(宿主包名的 launch intent),再延迟 300ms 杀本
     * 进程。本进程即被 hook 的微信进程,杀的就是微信自己;拉起走
     * 非精确 set(RTC),不需要精确闹钟权限。子进程里调用只会杀子
     * 进程、无拉起意义,脚本应只在主进程调。
     */
    fun restartWeChat(): Boolean {
        val ctx = app() ?: return false
        return runCatching {
            val launch = ctx.packageManager.getLaunchIntentForPackage(ctx.packageName)
                ?: throw IllegalStateException("拿不到宿主 launch intent")
            launch.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TASK)
            val mutability =
                if (Build.VERSION.SDK_INT >= 31) PendingIntent.FLAG_IMMUTABLE else 0
            val pi = PendingIntent.getActivity(
                ctx, REQ_RESTART_WECHAT, launch, PendingIntent.FLAG_CANCEL_CURRENT or mutability
            ) ?: throw IllegalStateException("PendingIntent 创建失败")
            val am = ctx.getSystemService(Context.ALARM_SERVICE) as? AlarmManager
                ?: throw IllegalStateException("AlarmManager 不可用")
            am.set(AlarmManager.RTC, System.currentTimeMillis() + 600, pi)
            mainHandler.postDelayed({ Process.killProcess(Process.myPid()) }, 300)
            true
        }.getOrElse {
            Logger.w("WeChatSystemExt: restartWeChat 失败: ${DbCapture.describe(it)}")
            false
        }
    }

    /** 打开宿主应用(微信)在系统设置里的应用详情页(主线程拉起)。 */
    fun openAppDetailSettings(): Boolean {
        val ctx = app() ?: return false
        return onMainSync {
            runCatching {
                val intent = Intent(
                    Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
                    Uri.parse("package:" + ctx.packageName)
                )
                val act = WeChatUiExt.currentActivity()
                if (act != null) {
                    act.startActivity(intent)
                } else {
                    intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                    ctx.startActivity(intent)
                }
                true
            }.getOrElse {
                Logger.w("WeChatSystemExt: openAppDetailSettings 失败: $it")
                false
            }
        } ?: false
    }

    /** 切主线程同步执行并回传结果(已在主线程则直接跑;5 秒超时)。 */
    private fun <T> onMainSync(block: () -> T): T? {
        if (Looper.myLooper() == Looper.getMainLooper()) {
            return runCatching(block).getOrNull()
        }
        val latch = CountDownLatch(1)
        var result: T? = null
        mainHandler.post {
            result = runCatching(block).getOrNull()
            latch.countDown()
        }
        if (!latch.await(5, TimeUnit.SECONDS)) {
            Logger.w("WeChatSystemExt: 等主线程执行超时")
            return null
        }
        return result
    }
}
