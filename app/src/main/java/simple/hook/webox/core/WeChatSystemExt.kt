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

    // ===== 第十批:屏幕/内存/存储/进程/语言 + 任意 Intent 逃生舱 =====

    /** 屏幕宽度(像素,当前窗口度量)。失败返回 0。 */
    fun getScreenWidthPx(): Int = screenMetrics { it.widthPixels } ?: 0

    /** 屏幕高度(像素,当前窗口度量)。失败返回 0。 */
    fun getScreenHeightPx(): Int = screenMetrics { it.heightPixels } ?: 0

    /** 屏幕密度(density,如 2.625)。失败返回 0f。 */
    fun getScreenDensity(): Float = screenMetrics { it.density } ?: 0f

    /** 屏幕 dpi(densityDpi,如 420)。失败返回 0。 */
    fun getScreenDpi(): Int = screenMetrics { it.densityDpi } ?: 0

    private fun <T> screenMetrics(pick: (android.util.DisplayMetrics) -> T): T? {
        val ctx = app() ?: return null
        return runCatching { pick(ctx.resources.displayMetrics) }.getOrElse {
            Logger.w("WeChatSystemExt: 读屏幕度量失败: $it")
            null
        }
    }

    /** 系统语言标签(Locale.getDefault().toLanguageTag,如 zh-CN)。 */
    fun getLocaleLanguage(): String =
        runCatching { java.util.Locale.getDefault().toLanguageTag() }.getOrDefault("")

    /** 系统时区 ID(如 Asia/Shanghai)。 */
    fun getTimeZoneId(): String =
        runCatching { java.util.TimeZone.getDefault().id }.getOrDefault("")

    /** 某包名应用是否已安装(PackageManager 查包,免 QUERY_ALL_PACKAGES 的同进程直查)。 */
    fun isPackageInstalled(pkg: String): Boolean {
        if (pkg.isBlank()) return false
        val ctx = app() ?: return false
        return runCatching {
            ctx.packageManager.getPackageInfo(pkg, 0)
            true
        }.getOrDefault(false)
    }

    /** 微信版本码(PackageInfo.versionCode,长整型转 Int);失败返回 -1。 */
    fun getWeChatVersionCode(): Int {
        val ctx = app() ?: return -1
        return runCatching {
            ctx.packageManager.getPackageInfo(ctx.packageName, 0).versionCode.toInt()
        }.getOrElse {
            Logger.w("WeChatSystemExt: getWeChatVersionCode 失败: $it")
            -1
        }
    }

    /** 设备总内存字节(ActivityManager.MemoryInfo.totalMem);失败返回 -1。 */
    fun getTotalMemoryBytes(): Long = memoryInfo { it.totalMem }

    /** 当前可用内存字节(MemoryInfo.availMem);失败返回 -1。 */
    fun getAvailableMemoryBytes(): Long = memoryInfo { it.availMem }

    private fun memoryInfo(pick: (android.app.ActivityManager.MemoryInfo) -> Long): Long {
        val ctx = app() ?: return -1
        return runCatching {
            val am = ctx.getSystemService(Context.ACTIVITY_SERVICE)
                as? android.app.ActivityManager ?: return -1
            val info = android.app.ActivityManager.MemoryInfo()
            am.getMemoryInfo(info)
            pick(info)
        }.getOrElse {
            Logger.w("WeChatSystemExt: 读内存信息失败: $it")
            -1
        }
    }

    /** 内部存储总字节(微信 data 分区 StatFs);失败返回 -1。 */
    fun getStorageTotalBytes(): Long = storageStat { it.totalBytes }

    /** 内部存储可用字节(StatFs.availableBytes);失败返回 -1。 */
    fun getStorageFreeBytes(): Long = storageStat { it.availableBytes }

    private fun storageStat(pick: (android.os.StatFs) -> Long): Long {
        val ctx = app() ?: return -1
        return runCatching {
            pick(android.os.StatFs(ctx.filesDir.absolutePath))
        }.getOrElse {
            Logger.w("WeChatSystemExt: 读存储信息失败: $it")
            -1
        }
    }

    /** 电池温度(℃,粘性广播 EXTRA_TEMPERATURE 是 0.1℃ 单位);失败返回 -1f。 */
    fun getBatteryTemperature(): Float {
        val ctx = app() ?: return -1f
        return runCatching {
            val intent = ctx.registerReceiver(null, IntentFilter(Intent.ACTION_BATTERY_CHANGED))
                ?: return -1f
            val raw = intent.getIntExtra(BatteryManager.EXTRA_TEMPERATURE, Int.MIN_VALUE)
            if (raw == Int.MIN_VALUE) -1f else raw / 10f
        }.getOrElse {
            Logger.w("WeChatSystemExt: getBatteryTemperature 失败: $it")
            -1f
        }
    }

    /** 电池电压(mV,粘性广播 EXTRA_VOLTAGE);失败返回 -1。 */
    fun getBatteryVoltage(): Int {
        val ctx = app() ?: return -1
        return runCatching {
            val intent = ctx.registerReceiver(null, IntentFilter(Intent.ACTION_BATTERY_CHANGED))
                ?: return -1
            intent.getIntExtra(BatteryManager.EXTRA_VOLTAGE, -1)
        }.getOrElse {
            Logger.w("WeChatSystemExt: getBatteryVoltage 失败: $it")
            -1
        }
    }

    /** 开机至今的毫秒数(SystemClock.elapsedRealtime,含深度睡眠)。 */
    fun getUptimeMillis(): Long =
        runCatching { android.os.SystemClock.elapsedRealtime() }.getOrDefault(0L)

    /** 当前进程名(Application.getProcessName,API 28+;低版本退 /proc/self/cmdline)。 */
    fun getProcessName(): String {
        return runCatching {
            if (Build.VERSION.SDK_INT >= 28) {
                android.app.Application.getProcessName() ?: ""
            } else {
                java.io.File("/proc/self/cmdline").readBytes()
                    .takeWhile { it != 0.toByte() }
                    .toByteArray().toString(Charsets.UTF_8)
            }
        }.getOrDefault("")
    }

    /** 是否微信主进程(进程名恰为宿主包名,无 ":子进程" 后缀)。 */
    fun isMainProcess(): Boolean {
        val ctx = app() ?: return false
        val name = getProcessName()
        return name.isNotEmpty() && name == ctx.packageName
    }

    /** 当前进程 pid。 */
    fun getMyPid(): Int = Process.myPid()

    /** extras 统一灌入 Intent:String/Number/Boolean 三型,其余 toString。 */
    private fun applyExtras(intent: Intent, extras: Map<*, *>?) {
        extras?.forEach { (k, v) ->
            if (k == null || v == null) return@forEach
            val key = k.toString()
            when (v) {
                is String -> intent.putExtra(key, v)
                is Boolean -> intent.putExtra(key, v)
                is Int -> intent.putExtra(key, v)
                is Long -> intent.putExtra(key, v)
                is Double -> intent.putExtra(key, v)
                is Float -> intent.putExtra(key, v.toDouble())
                else -> intent.putExtra(key, v.toString())
            }
        }
    }

    /** 从当前 Activity 拉起 Intent(无 Activity 时用 Application + NEW_TASK);主线程执行。 */
    private fun launchIntent(intent: Intent): Boolean {
        return onMainSync {
            runCatching {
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
                Logger.w("WeChatSystemExt: 拉起 Intent 失败: $it")
                false
            }
        } ?: false
    }

    /**
     * 在微信内启动任意 Activity(逃生舱):类名全名(同包内可只写
     * 相对名由调用方自理,这里按全名 setClassName 到宿主包)。
     * extras 可带 String/Number/Boolean。目标不存在/被拒返回 false。
     */
    fun startActivity(className: String, extras: Map<*, *>?): Boolean {
        if (className.isBlank()) return false
        val ctx = app() ?: return false
        val intent = Intent().setClassName(ctx.packageName, className)
        applyExtras(intent, extras)
        return launchIntent(intent)
    }

    /** 发任意 Intent(逃生舱):action + 可选 data URI + extras,ACTION_VIEW 语义之外也放行。 */
    fun sendIntent(action: String, data: String?, extras: Map<*, *>?): Boolean {
        if (action.isBlank()) return false
        val intent = Intent(action)
        if (!data.isNullOrEmpty()) {
            intent.setData(Uri.parse(data))
        }
        applyExtras(intent, extras)
        return launchIntent(intent)
    }

    /** 打开任意 scheme 的链接(逃生舱版 openUrl:weixin://、tel:、geo: 等都放行)。 */
    fun openScheme(uri: String): Boolean {
        val u = uri.trim()
        if (u.isEmpty() || !u.contains(":")) {
            Logger.w("WeChatSystemExt: openScheme 不是合法 URI: $uri")
            return false
        }
        return launchIntent(Intent(Intent.ACTION_VIEW, Uri.parse(u)))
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
