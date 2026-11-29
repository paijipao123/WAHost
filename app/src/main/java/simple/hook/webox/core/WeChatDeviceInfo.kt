package simple.hook.webox.core

import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.os.BatteryManager
import android.os.Build
import java.io.File
import java.util.Locale

/**
 * 设备基础信息(第十三批,用户面子集):品牌/型号/系统版本、屏幕、
 * 电池状态文字、网络类型、微信与应用的版本与安装时间、宿主应用
 * 目录。只给用户能直接看懂用得上的读数,不碰指纹/主板/传感器
 * 这类底层项。全部标准 Android API,上下文取微信 Application。
 */
object WeChatDeviceInfo {

    private fun ctx(): Context? = DexResolver.hostApp()

    // ===== 机型 / 系统(设置页能看到的那几项) =====

    fun buildBrand(): String = Build.BRAND ?: ""
    fun buildManufacturer(): String = Build.MANUFACTURER ?: ""
    fun buildProduct(): String = Build.PRODUCT ?: ""
    fun buildDevice(): String = Build.DEVICE ?: ""
    fun buildDisplay(): String = Build.DISPLAY ?: ""
    fun buildId(): String = Build.ID ?: ""
    fun buildTime(): Long = Build.TIME

    fun androidRelease(): String = Build.VERSION.RELEASE ?: ""
    fun androidSdkInt(): Int = Build.VERSION.SDK_INT
    fun androidCodename(): String = Build.VERSION.CODENAME ?: ""
    fun androidSecurityPatch(): String = Build.VERSION.SECURITY_PATCH ?: ""

    /** 系统里给这台设备起的名字(Settings.Global device_name,如"我的平板")。 */
    fun deviceName(): String {
        val c = ctx() ?: return ""
        return runCatching {
            android.provider.Settings.Global.getString(c.contentResolver, "device_name")
        }.getOrNull() ?: ""
    }

    // ===== 屏幕 =====

    /** 屏幕对角线英寸(由物理 dpi 与像素尺寸算;取不到返 -1)。 */
    fun screenInches(): Double {
        val dm = ctx()?.resources?.displayMetrics ?: return -1.0
        if (dm.xdpi <= 0 || dm.ydpi <= 0) return -1.0
        val wIn = dm.widthPixels / dm.xdpi.toDouble()
        val hIn = dm.heightPixels / dm.ydpi.toDouble()
        return Math.sqrt(wIn * wIn + hIn * hIn)
    }

    fun screenResolutionText(): String {
        val dm = ctx()?.resources?.displayMetrics ?: return ""
        return "${dm.widthPixels}x${dm.heightPixels}"
    }

    /** 屏幕宽高比(约分后的 "16:10" 之类;取不到返空串)。 */
    fun screenAspectRatio(): String {
        val dm = ctx()?.resources?.displayMetrics ?: return ""
        val w = dm.widthPixels
        val h = dm.heightPixels
        if (w <= 0 || h <= 0) return ""
        val g = gcd(w, h)
        return "${w / g}:${h / g}"
    }

    private fun gcd(a: Int, b: Int): Int = if (b == 0) a else gcd(b, a % b)

    // ===== 电池状态文字 =====

    private fun batteryIntent(): Intent? {
        val c = ctx() ?: return null
        return runCatching {
            c.registerReceiver(null, IntentFilter(Intent.ACTION_BATTERY_CHANGED))
        }.getOrNull()
    }

    fun batteryStatusText(): String {
        val intent = batteryIntent() ?: return ""
        return when (intent.getIntExtra(BatteryManager.EXTRA_STATUS, -1)) {
            BatteryManager.BATTERY_STATUS_CHARGING -> "充电中"
            BatteryManager.BATTERY_STATUS_DISCHARGING -> "放电中"
            BatteryManager.BATTERY_STATUS_FULL -> "已充满"
            BatteryManager.BATTERY_STATUS_NOT_CHARGING -> "未充电"
            else -> "未知"
        }
    }

    fun batteryHealthText(): String {
        val intent = batteryIntent() ?: return ""
        return when (intent.getIntExtra(BatteryManager.EXTRA_HEALTH, -1)) {
            BatteryManager.BATTERY_HEALTH_GOOD -> "良好"
            BatteryManager.BATTERY_HEALTH_OVERHEAT -> "过热"
            BatteryManager.BATTERY_HEALTH_DEAD -> "损坏"
            BatteryManager.BATTERY_HEALTH_OVER_VOLTAGE -> "电压过高"
            BatteryManager.BATTERY_HEALTH_COLD -> "过冷"
            BatteryManager.BATTERY_HEALTH_UNSPECIFIED_FAILURE -> "异常"
            else -> "未知"
        }
    }

    fun batteryPluggedText(): String {
        val intent = batteryIntent() ?: return ""
        return when (intent.getIntExtra(BatteryManager.EXTRA_PLUGGED, -1)) {
            BatteryManager.BATTERY_PLUGGED_AC -> "交流电源"
            BatteryManager.BATTERY_PLUGGED_USB -> "USB"
            BatteryManager.BATTERY_PLUGGED_WIRELESS -> "无线充电"
            0 -> "电池供电"
            else -> "未知"
        }
    }

    fun isBatteryPresent(): Boolean {
        val intent = batteryIntent() ?: return false
        return intent.getBooleanExtra(BatteryManager.EXTRA_PRESENT, false)
    }

    fun batteryTechnology(): String {
        val intent = batteryIntent() ?: return ""
        return intent.getStringExtra(BatteryManager.EXTRA_TECHNOLOGY) ?: ""
    }

    // ===== 网络类型 =====

    private fun connectivity(): ConnectivityManager? = runCatching {
        ctx()?.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager
    }.getOrNull()

    private fun capabilities(): NetworkCapabilities? {
        val cm = connectivity() ?: return null
        val network = runCatching { cm.activeNetwork }.getOrNull() ?: return null
        return runCatching { cm.getNetworkCapabilities(network) }.getOrNull()
    }

    fun isWifiConnected(): Boolean =
        capabilities()?.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) ?: false

    fun isMobileConnected(): Boolean =
        capabilities()?.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR) ?: false

    fun isVpnActive(): Boolean =
        capabilities()?.hasTransport(NetworkCapabilities.TRANSPORT_VPN) ?: false

    fun isEthernetConnected(): Boolean =
        capabilities()?.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET) ?: false

    fun hasInternet(): Boolean =
        capabilities()?.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET) ?: false

    fun isNetworkMetered(): Boolean =
        runCatching { connectivity()?.isActiveNetworkMetered }.getOrNull() ?: false

    fun isNetworkRoaming(): Boolean =
        capabilities()?.let {
            !it.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_ROAMING)
        } ?: false

    /** 当前网络类型名(WiFi / 移动网络 / 以太网 / VPN / 无)。 */
    fun activeNetworkTypeName(): String {
        val caps = capabilities() ?: return "无"
        return when {
            caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) -> "WiFi"
            caps.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR) -> "移动网络"
            caps.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET) -> "以太网"
            caps.hasTransport(NetworkCapabilities.TRANSPORT_VPN) -> "VPN"
            else -> "其他"
        }
    }

    fun downstreamBandwidthKbps(): Int =
        capabilities()?.linkDownstreamBandwidthKbps ?: -1

    fun upstreamBandwidthKbps(): Int =
        capabilities()?.linkUpstreamBandwidthKbps ?: -1

    // ===== 微信 / 应用信息 =====

    fun wechatInstallTime(): Long = appInstallTime("com.tencent.mm")
    fun wechatUpdateTime(): Long = appUpdateTime("com.tencent.mm")

    fun appInstallTime(packageName: String): Long {
        val c = ctx() ?: return 0L
        return runCatching {
            c.packageManager.getPackageInfo(packageName, 0).firstInstallTime
        }.getOrDefault(0L)
    }

    fun appUpdateTime(packageName: String): Long {
        val c = ctx() ?: return 0L
        return runCatching {
            c.packageManager.getPackageInfo(packageName, 0).lastUpdateTime
        }.getOrDefault(0L)
    }

    fun appVersionNameOf(packageName: String): String {
        val c = ctx() ?: return ""
        return runCatching {
            c.packageManager.getPackageInfo(packageName, 0).versionName
        }.getOrNull() ?: ""
    }

    fun appVersionCodeOf(packageName: String): Long {
        val c = ctx() ?: return 0L
        return runCatching {
            c.packageManager.getPackageInfo(packageName, 0).longVersionCode
        }.getOrDefault(0L)
    }

    fun appLabelOf(packageName: String): String {
        val c = ctx() ?: return ""
        return runCatching {
            val info = c.packageManager.getApplicationInfo(packageName, 0)
            c.packageManager.getApplicationLabel(info).toString()
        }.getOrDefault("")
    }

    fun isSystemApp(packageName: String): Boolean {
        val c = ctx() ?: return false
        return runCatching {
            val flags = c.packageManager.getApplicationInfo(packageName, 0).flags
            (flags and android.content.pm.ApplicationInfo.FLAG_SYSTEM) != 0
        }.getOrDefault(false)
    }

    fun installedAppCount(): Int {
        val c = ctx() ?: return -1
        return runCatching {
            c.packageManager.getInstalledApplications(0).size
        }.getOrDefault(-1)
    }

    fun hostPackageName(): String = ctx()?.packageName ?: ""

    fun hostTargetSdk(): Int {
        val c = ctx() ?: return -1
        return runCatching { c.applicationInfo.targetSdkVersion }.getOrDefault(-1)
    }

    fun hostAppName(): String {
        val pkg = hostPackageName()
        return if (pkg.isEmpty()) "" else appLabelOf(pkg)
    }

    // ===== 宿主目录 / 路径 =====

    fun hostDataDirPath(): String =
        runCatching { ctx()?.dataDir?.absolutePath }.getOrNull() ?: ""

    fun hostFilesDirPath(): String =
        runCatching { ctx()?.filesDir?.absolutePath }.getOrNull() ?: ""

    fun hostCacheDirPath(): String =
        runCatching { ctx()?.cacheDir?.absolutePath }.getOrNull() ?: ""

    fun hostExternalFilesPath(): String =
        runCatching { ctx()?.getExternalFilesDir(null)?.absolutePath }.getOrNull() ?: ""

    fun sdcardPath(): String =
        runCatching { android.os.Environment.getExternalStorageDirectory()?.absolutePath }
            .getOrNull() ?: ""

    fun isSdcardMounted(): Boolean =
        runCatching { android.os.Environment.getExternalStorageState() }
            .getOrNull() == android.os.Environment.MEDIA_MOUNTED

    fun diskFreeForPath(path: String): Long {
        if (path.isEmpty()) return -1L
        return runCatching {
            val f = File(path)
            val target = if (f.exists()) f else f.parentFile ?: f
            android.os.StatFs(target.absolutePath).availableBytes
        }.getOrDefault(-1L)
    }

    fun diskTotalForPath(path: String): Long {
        if (path.isEmpty()) return -1L
        return runCatching {
            val f = File(path)
            val target = if (f.exists()) f else f.parentFile ?: f
            android.os.StatFs(target.absolutePath).totalBytes
        }.getOrDefault(-1L)
    }

    // ===== 区域 / 时间 =====

    fun systemCountry(): String = Locale.getDefault().country ?: ""

    fun systemLocaleTag(): String = Locale.getDefault().toLanguageTag() ?: ""

    fun is24HourFormat(): Boolean {
        val c = ctx() ?: return true
        return runCatching {
            android.text.format.DateFormat.is24HourFormat(c)
        }.getOrDefault(true)
    }

    /** 开机时刻(当前时间 - 开机时长)。 */
    fun bootTimeMillis(): Long =
        System.currentTimeMillis() - android.os.SystemClock.elapsedRealtime()

    fun currentTimeSeconds(): Long = System.currentTimeMillis() / 1000

    fun timeZoneOffsetHours(): Double {
        val tz = java.util.TimeZone.getDefault()
        return tz.getOffset(System.currentTimeMillis()) / 3600000.0
    }
}
