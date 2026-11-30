package simple.hook.webox.core

import android.util.Base64
import org.json.JSONArray
import org.json.JSONObject
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.net.URLConnection
import java.security.MessageDigest
import java.text.DecimalFormat
import java.text.SimpleDateFormat
import java.util.Calendar
import java.util.Date
import java.util.Locale
import java.util.zip.CRC32
import java.util.zip.GZIPInputStream
import java.util.zip.GZIPOutputStream
import java.util.zip.ZipFile
import javax.crypto.Cipher
import javax.crypto.Mac
import javax.crypto.spec.IvParameterSpec
import javax.crypto.spec.SecretKeySpec

/**
 * 实用工具库(第十三批):字符串 / 数字格式化 / 日期 / 集合 /
 * JSON / 文件 / 颜色 / 常用编码与校验和。定位是插件日常真用得上
 * 的那批,不堆冷门算法。全部纯计算或本地文件操作,不碰微信数据;
 * 出错一律返默认值(空串/0/-1/false),不抛异常打断插件。
 *
 * 与 WeChatToolExt(第八/十批)的分工:那边是文件哈希/加解密原料/
 * zip/图片;这边是文本与数据处理。重名函数一个不加。
 */
object WeChatToolExt2 {

    // ===== 字符串 =====

    fun strLength(s: String): Int = s.length
    fun strIsEmpty(s: String): Boolean = s.isEmpty()
    fun strIsBlank(s: String): Boolean = s.isBlank()
    fun strTrim(s: String): String = s.trim()
    fun strUpper(s: String): String = s.uppercase()
    fun strLower(s: String): String = s.lowercase()
    fun strCapitalize(s: String): String =
        s.replaceFirstChar { if (it.isLowerCase()) it.titlecase() else it.toString() }
    private fun cpArray(s: String): IntArray = s.codePoints().toArray()

    private fun cpTake(s: String, n: Int): String {
        if (n <= 0) return ""
        val cps = cpArray(s)
        return if (cps.size <= n) s else String(cps, 0, n)
    }

    private fun cpTakeLast(s: String, n: Int): String {
        if (n <= 0) return ""
        val cps = cpArray(s)
        return if (cps.size <= n) s else String(cps, cps.size - n, n)
    }

    fun strReverse(s: String): String {
        // 按 code point 反转:Char 级反转会把 emoji 的代理对拆开互换成坏字符串
        val cps = cpArray(s)
        return String(cps.reversedArray(), 0, cps.size)
    }
    fun strRepeat(s: String, count: Int): String =
        if (count <= 0) "" else s.repeat(count.coerceAtMost(10000))
    fun strReplace(s: String, old: String, new: String): String = s.replace(old, new)
    fun strReplaceRegex(s: String, regex: String, new: String): String =
        runCatching { s.replace(Regex(regex), new) }.getOrDefault(s)
    fun strContains(s: String, sub: String): Boolean = s.contains(sub)
    fun strContainsIgnoreCase(s: String, sub: String): Boolean =
        s.contains(sub, ignoreCase = true)
    fun strStartsWith(s: String, prefix: String): Boolean = s.startsWith(prefix)
    fun strEndsWith(s: String, suffix: String): Boolean = s.endsWith(suffix)
    fun strIndexOf(s: String, sub: String): Int = s.indexOf(sub)
    fun strLastIndexOf(s: String, sub: String): Int = s.lastIndexOf(sub)

    /** 安全子串:下标越界自动夹紧,不抛异常。 */
    fun strSubstring(s: String, start: Int, end: Int): String {
        val a = start.coerceIn(0, s.length)
        val b = end.coerceIn(a, s.length)
        return s.substring(a, b)
    }

    fun strSubstringAfter(s: String, sep: String): String = s.substringAfter(sep, s)
    fun strSubstringBefore(s: String, sep: String): String = s.substringBefore(sep, s)
    fun strSubstringAfterLast(s: String, sep: String): String = s.substringAfterLast(sep, s)
    fun strSubstringBeforeLast(s: String, sep: String): String = s.substringBeforeLast(sep, s)

    fun strSplit(s: String, sep: String): List<String> =
        if (sep.isEmpty()) listOf(s) else s.split(sep)
    fun strSplitLines(s: String): List<String> = s.lines()
    fun strJoin(list: List<Any?>, sep: String): String =
        list.joinToString(sep) { it?.toString() ?: "" }
    fun strPadStart(s: String, length: Int, pad: String): String {
        val p = pad.firstOrNull() ?: ' '
        return s.padStart(length.coerceIn(0, 100000), p)
    }
    fun strPadEnd(s: String, length: Int, pad: String): String {
        val p = pad.firstOrNull() ?: ' '
        return s.padEnd(length.coerceIn(0, 100000), p)
    }
    fun strCountMatches(s: String, sub: String): Int {
        if (sub.isEmpty()) return 0
        var count = 0
        var idx = 0
        while (true) {
            val found = s.indexOf(sub, idx)
            if (found < 0) break
            count++
            idx = found + sub.length
        }
        return count
    }
    fun strRemovePrefix(s: String, prefix: String): String = s.removePrefix(prefix)
    fun strRemoveSuffix(s: String, suffix: String): String = s.removeSuffix(suffix)
    fun strMatchesRegex(s: String, regex: String): Boolean =
        runCatching { Regex(regex).matches(s) }.getOrDefault(false)
    fun strFindFirst(s: String, regex: String): String =
        runCatching { Regex(regex).find(s)?.value }.getOrNull() ?: ""
    fun strFindAll(s: String, regex: String): List<String> =
        runCatching { Regex(regex).findAll(s).map { it.value }.toList() }
            .getOrDefault(emptyList())
    fun strFindAllGroups(s: String, regex: String): List<String> =
        runCatching {
            Regex(regex).find(s)?.groupValues?.drop(1)
        }.getOrNull() ?: emptyList()

    /** 超长截断并加省略号(总长不超过 maxLen,长度按 code point 计,不会切半 emoji)。 */
    fun strTruncate(s: String, maxLen: Int, ellipsis: String): String {
        if (maxLen <= 0) return ""
        if (s.codePointCount(0, s.length) <= maxLen) return s
        val eLen = ellipsis.codePointCount(0, ellipsis.length)
        if (maxLen <= eLen) return cpTake(ellipsis, maxLen)
        return cpTake(s, maxLen - eLen) + ellipsis
    }

    /** 中间省略(保头保尾,适合长 id/路径;按 code point 计长)。 */
    fun strMiddleEllipsis(s: String, maxLen: Int): String {
        if (maxLen <= 3) return cpTake(s, maxLen)
        if (s.codePointCount(0, s.length) <= maxLen) return s
        val keep = maxLen - 3
        val head = (keep + 1) / 2
        val tail = keep / 2
        return cpTake(s, head) + "..." + cpTakeLast(s, tail)
    }

    fun strWordCount(s: String): Int =
        s.trim().split(Regex("\\s+")).count { it.isNotEmpty() }
    fun strLineCount(s: String): Int = if (s.isEmpty()) 0 else s.lines().size
    fun strByteLength(s: String): Int = s.toByteArray(Charsets.UTF_8).size
    fun strCharAt(s: String, index: Int): String =
        if (index in s.indices) s[index].toString() else ""
    fun strFirstChars(s: String, n: Int): String = s.take(n.coerceAtLeast(0))
    fun strLastChars(s: String, n: Int): String = s.takeLast(n.coerceAtLeast(0))
    fun strKeepDigits(s: String): String = s.filter { it.isDigit() }
    fun strKeepLetters(s: String): String = s.filter { it.isLetter() }
    fun strRemoveAllRegex(s: String, regex: String): String =
        runCatching { s.replace(Regex(regex), "") }.getOrDefault(s)
    fun strIsNumeric(s: String): Boolean = s.isNotEmpty() && s.toDoubleOrNull() != null
    fun strIsDigits(s: String): Boolean = s.isNotEmpty() && s.all { it.isDigit() }
    fun strIsLetters(s: String): Boolean = s.isNotEmpty() && s.all { it.isLetter() }
    fun strContainsChinese(s: String): Boolean =
        s.any { it.code in 0x4E00..0x9FFF }
    fun strCountChinese(s: String): Int = s.count { it.code in 0x4E00..0x9FFF }

    fun strIsEmail(s: String): Boolean =
        Regex("^[A-Za-z0-9._%+-]+@[A-Za-z0-9.-]+\\.[A-Za-z]{2,}$").matches(s.trim())
    fun strIsPhoneCn(s: String): Boolean =
        Regex("^1[3-9]\\d{9}$").matches(s.trim())
    fun strIsUrl(s: String): Boolean {
        val t = s.trim()
        return (t.startsWith("http://") || t.startsWith("https://")) && t.contains(".")
    }

    /** 中间打码:保留头 head 个、尾 tail 个字符,中间以 * 代替。 */
    fun strMaskMiddle(s: String, head: Int, tail: Int): String {
        // 负参数不夹紧会让 take(-1) 直接抛异常,违反本文件"不抛异常"约定
        val h = head.coerceAtLeast(0)
        val t = tail.coerceAtLeast(0)
        if (s.length <= h + t) return s
        return s.take(h) + "*".repeat(s.length - h - t) + s.takeLast(t)
    }

    fun strCamelToSnake(s: String): String {
        val sb = StringBuilder()
        for (ch in s) {
            if (ch.isUpperCase()) {
                // 首字母大写不加前导下划线("HelloWorld" -> "hello_world")
                if (sb.isNotEmpty()) sb.append('_')
                sb.append(ch.lowercaseChar())
            } else {
                sb.append(ch)
            }
        }
        return sb.toString()
    }

    fun strSnakeToCamel(s: String): String {
        val parts = s.split("_")
        if (parts.isEmpty()) return s
        val sb = StringBuilder(parts[0])
        for (i in 1 until parts.size) {
            sb.append(parts[i].replaceFirstChar { it.uppercaseChar() })
        }
        return sb.toString()
    }

    fun strStripHtml(s: String): String =
        s.replace(Regex("<[^>]+>"), "").replace("&nbsp;", " ").trim()
    fun strEscapeHtml(s: String): String = s
        .replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;")
        .replace("\"", "&quot;").replace("'", "&#39;")
    fun strUnescapeHtml(s: String): String = s
        .replace("&lt;", "<").replace("&gt;", ">").replace("&quot;", "\"")
        .replace("&#39;", "'").replace("&nbsp;", " ").replace("&amp;", "&")

    /** "1,2,3" → [1,2,3](非法项跳过)。 */
    fun strToIntList(s: String, sep: String): List<Int> =
        s.split(sep).mapNotNull { it.trim().toIntOrNull() }

    fun strDomainOfUrl(url: String): String {
        val m = Regex("^[a-zA-Z][a-zA-Z0-9+.-]*://([^/ :?#]+)").find(url.trim())
        return m?.groupValues?.get(1) ?: ""
    }

    fun strFileNameOfUrl(url: String): String {
        val noQuery = url.substringBefore("?").substringBefore("#")
        return noQuery.substringAfterLast("/", "")
    }

    /** 编辑距离(相似度计算的原料)。 */
    fun strLevenshtein(a: String, b: String): Int {
        if (a == b) return 0
        if (a.isEmpty()) return b.length
        if (b.isEmpty()) return a.length
        var prev = IntArray(b.length + 1) { it }
        var curr = IntArray(b.length + 1)
        for (i in 1..a.length) {
            curr[0] = i
            for (j in 1..b.length) {
                val cost = if (a[i - 1] == b[j - 1]) 0 else 1
                curr[j] = minOf(curr[j - 1] + 1, prev[j] + 1, prev[j - 1] + cost)
            }
            val tmp = prev; prev = curr; curr = tmp
        }
        return prev[b.length]
    }

    /** 相似度 0..1(1 = 完全相同)。 */
    fun strSimilarity(a: String, b: String): Double {
        val maxLen = maxOf(a.length, b.length)
        if (maxLen == 0) return 1.0
        return 1.0 - strLevenshtein(a, b).toDouble() / maxLen
    }

    /** 格式化拼串(String.format 的插件友好版,出错返原文)。 */
    fun strFormat(format: String, args: List<Any?>): String =
        runCatching { String.format(format, *args.toTypedArray()) }.getOrDefault(format)

    // ===== 数字 =====

    // 上下界传反时 coerceIn 会抛 IllegalArgumentException:先归一化,兑现"不抛异常"约定
    fun numClampInt(value: Int, min: Int, max: Int): Int =
        value.coerceIn(minOf(min, max), maxOf(min, max))
    fun numClampLong(value: Long, min: Long, max: Long): Long =
        value.coerceIn(minOf(min, max), maxOf(min, max))
    fun numClampDouble(value: Double, min: Double, max: Double): Double =
        value.coerceIn(minOf(min, max), maxOf(min, max))
    fun numAbsInt(value: Int): Int = Math.abs(value)
    fun numAbsLong(value: Long): Long = Math.abs(value)
    fun numAbsDouble(value: Double): Double = Math.abs(value)
    fun numMaxInt(a: Int, b: Int): Int = maxOf(a, b)
    fun numMinInt(a: Int, b: Int): Int = minOf(a, b)
    fun numPow(base: Double, exp: Double): Double = Math.pow(base, exp)
    fun numSqrt(value: Double): Double = if (value < 0) Double.NaN else Math.sqrt(value)
    fun numRound(value: Double, digits: Int): Double {
        val factor = Math.pow(10.0, digits.coerceIn(0, 10).toDouble())
        return Math.round(value * factor) / factor
    }
    fun numFloor(value: Double): Long = Math.floor(value).toLong()
    fun numCeil(value: Double): Long = Math.ceil(value).toLong()
    fun numPercent(part: Double, total: Double): Double =
        if (total == 0.0) 0.0 else part / total * 100.0
    fun numPercentText(part: Double, total: Double, digits: Int): String =
        numFormatDecimal(numPercent(part, total), digits) + "%"
    fun numFormatDecimal(value: Double, digits: Int): String {
        val pattern = if (digits <= 0) "0" else "0." + "0".repeat(digits.coerceAtMost(10))
        return runCatching { DecimalFormat(pattern).format(value) }.getOrDefault(value.toString())
    }
    fun numFormatThousands(value: Long): String =
        runCatching { DecimalFormat("#,##0").format(value) }.getOrDefault(value.toString())
    fun numFormatMoney(value: Double): String =
        "¥" + runCatching { DecimalFormat("#,##0.00").format(value) }
            .getOrDefault(String.format("%.2f", value))

    /** 中文计数:12345 → "1.2万",234567890 → "2.3亿"。 */
    fun numFormatCountCn(value: Long): String {
        val abs = Math.abs(value)
        return when {
            abs < 10000 -> value.toString()
            // 99999999 这类按万保留 1 位会四舍五入成 "10000万",应进位到亿
            abs < 100000000 && Math.abs(numRound(value / 10000.0, 1)) < 10000.0 ->
                trimZero(value / 10000.0) + "万"
            else -> trimZero(value / 100000000.0) + "亿"
        }
    }

    private fun trimZero(v: Double): String {
        val r = numRound(v, 1)
        return if (r == Math.floor(r)) r.toLong().toString() else r.toString()
    }

    /** 字节数人类可读:1536 → "1.50 KB"。 */
    fun numFormatBytes(bytes: Long): String {
        if (bytes < 0) return "0 B"
        val units = arrayOf("B", "KB", "MB", "GB", "TB", "PB")
        var value = bytes.toDouble()
        var unit = 0
        while (value >= 1024 && unit < units.lastIndex) {
            value /= 1024
            unit++
        }
        return if (unit == 0) "$bytes B" else String.format("%.2f %s", value, units[unit])
    }

    /** 毫秒时长人类可读:90000 → "1分30秒",90000000 → "1天1小时"。 */
    fun numFormatDuration(ms: Long): String {
        if (ms < 0) return "0秒"
        var rest = ms / 1000
        val days = rest / 86400; rest %= 86400
        val hours = rest / 3600; rest %= 3600
        val minutes = rest / 60
        val seconds = rest % 60
        val sb = StringBuilder()
        if (days > 0) sb.append(days).append("天")
        if (hours > 0) sb.append(hours).append("小时")
        if (minutes > 0) sb.append(minutes).append("分")
        if (seconds > 0 || sb.isEmpty()) sb.append(seconds).append("秒")
        return sb.toString()
    }

    /** 米 → 距离文本:888 → "888米",1234 → "1.23公里"。 */
    fun numFormatDistance(meters: Double): String = when {
        meters < 0 -> "0米"
        meters < 1000 -> String.format("%d米", meters.toInt())
        else -> String.format("%.2f公里", meters / 1000)
    }

    fun numToHex(value: Long): String = java.lang.Long.toHexString(value)
    fun numFromHex(hex: String): Long =
        runCatching { java.lang.Long.parseLong(hex.trim(), 16) }.getOrDefault(0L)
    fun numToBinary(value: Long): String = java.lang.Long.toBinaryString(value)
    fun numToOctal(value: Long): String = java.lang.Long.toOctalString(value)
    fun numRandomInt(min: Int, max: Int): Int {
        if (max <= min) return min
        // 跨度在 Long 空间算:max-min+1 用 Int 算,大区间会溢出成负数、结果出界
        val span = max.toLong() - min.toLong() + 1
        return (min + (Math.random() * span).toLong().coerceAtMost(span - 1)).toInt()
    }
    fun numRandomLong(min: Long, max: Long): Long {
        if (max <= min) return min
        // 同上:用 ThreadLocalRandom 的有界生成,绕开 max+1 / max-min+1 的溢出点
        val tlr = java.util.concurrent.ThreadLocalRandom.current()
        return when {
            max < Long.MAX_VALUE -> tlr.nextLong(min, max + 1)
            min > Long.MIN_VALUE -> tlr.nextLong(min - 1, max) + 1
            else -> tlr.nextLong()
        }
    }
    fun numRandomDouble(): Double = Math.random()
    fun numIsPrime(n: Long): Boolean {
        if (n < 2) return false
        if (n % 2L == 0L) return n == 2L
        var i = 3L
        while (i * i <= n) {
            if (n % i == 0L) return false
            i += 2
        }
        return true
    }
    fun numGcd(a: Long, b: Long): Long {
        var x = Math.abs(a)
        var y = Math.abs(b)
        while (y != 0L) {
            val t = x % y; x = y; y = t
        }
        return x
    }
    fun numLcm(a: Long, b: Long): Long {
        if (a == 0L || b == 0L) return 0L
        return Math.abs(a / numGcd(a, b) * b)
    }
    fun numFactorial(n: Int): Long {
        // 21! 起溢出 Long:按本文件约定返 -1。此前静默钳到 20,调用方
        // 会拿到一个看似合法的错数(25 的阶乘返 20!)
        if (n < 0 || n > 20) return -1L
        var result = 1L
        for (i in 2..n) result *= i
        return result
    }
    fun numDigitSum(n: Long): Int {
        var rest = Math.abs(n)
        var sum = 0
        while (rest > 0) {
            sum += (rest % 10).toInt()
            rest /= 10
        }
        return sum
    }
    fun numIsEven(n: Long): Boolean = n % 2L == 0L
    fun numIsOdd(n: Long): Boolean = n % 2L != 0L
    fun numParseInt(s: String, def: Int): Int = s.trim().toIntOrNull() ?: def
    fun numParseLong(s: String, def: Long): Long = s.trim().toLongOrNull() ?: def
    fun numParseDouble(s: String, def: Double): Double = s.trim().toDoubleOrNull() ?: def

    private fun numbersOf(list: List<Any?>): List<Double> =
        list.mapNotNull { (it as? Number)?.toDouble() }

    fun numSumList(list: List<Any?>): Double = numbersOf(list).sum()
    fun numAvgList(list: List<Any?>): Double {
        val nums = numbersOf(list)
        return if (nums.isEmpty()) 0.0 else nums.sum() / nums.size
    }
    fun numMaxInList(list: List<Any?>): Double = numbersOf(list).maxOrNull() ?: 0.0
    fun numMinInList(list: List<Any?>): Double = numbersOf(list).minOrNull() ?: 0.0
    fun numMedianInList(list: List<Any?>): Double {
        val nums = numbersOf(list).sorted()
        if (nums.isEmpty()) return 0.0
        val mid = nums.size / 2
        return if (nums.size % 2 == 1) nums[mid] else (nums[mid - 1] + nums[mid]) / 2
    }

    // ===== 日期 =====

    fun dateNowSeconds(): Long = System.currentTimeMillis() / 1000

    fun dateParse(text: String, pattern: String): Long {
        // 格式串构造本身也会抛(未闭合引号等),必须一并包进 runCatching
        return runCatching {
            val fmt = SimpleDateFormat(pattern, Locale.getDefault())
            fmt.isLenient = false
            fmt.parse(text.trim())?.time
        }.getOrNull() ?: -1L
    }

    private fun addField(ms: Long, field: Int, amount: Int): Long {
        val cal = Calendar.getInstance()
        cal.timeInMillis = ms
        cal.add(field, amount)
        return cal.timeInMillis
    }

    fun dateAddDays(ms: Long, days: Int): Long = addField(ms, Calendar.DAY_OF_YEAR, days)
    fun dateAddHours(ms: Long, hours: Int): Long = addField(ms, Calendar.HOUR_OF_DAY, hours)
    fun dateAddMinutes(ms: Long, minutes: Int): Long = addField(ms, Calendar.MINUTE, minutes)
    fun dateAddSeconds(ms: Long, seconds: Int): Long = addField(ms, Calendar.SECOND, seconds)
    fun dateAddWeeks(ms: Long, weeks: Int): Long = addField(ms, Calendar.WEEK_OF_YEAR, weeks)
    fun dateAddMonths(ms: Long, months: Int): Long = addField(ms, Calendar.MONTH, months)
    fun dateAddYears(ms: Long, years: Int): Long = addField(ms, Calendar.YEAR, years)

    fun dateDiffDays(a: Long, b: Long): Long = (startOfDay(a) - startOfDay(b)) / 86400000L
    fun dateDiffHours(a: Long, b: Long): Long = (a - b) / 3600000L
    fun dateDiffMinutes(a: Long, b: Long): Long = (a - b) / 60000L
    fun dateDiffSeconds(a: Long, b: Long): Long = (a - b) / 1000L
    fun dateDiffYears(a: Long, b: Long): Int {
        val ca = Calendar.getInstance().apply { timeInMillis = a }
        val cb = Calendar.getInstance().apply { timeInMillis = b }
        var years = ca.get(Calendar.YEAR) - cb.get(Calendar.YEAR)
        // 是否已过周年按 (月, 日) 比:DAY_OF_YEAR 在闰年与非闰年同月日
        // 差 1,闰年 3 月后出生的人在非闰年过了生日还会整年少算 1 岁
        val ma = ca.get(Calendar.MONTH)
        val mb = cb.get(Calendar.MONTH)
        if (ma < mb || (ma == mb &&
                ca.get(Calendar.DAY_OF_MONTH) < cb.get(Calendar.DAY_OF_MONTH))
        ) years--
        return years
    }

    private fun startOfDay(ms: Long): Long {
        val cal = Calendar.getInstance()
        cal.timeInMillis = ms
        cal.set(Calendar.HOUR_OF_DAY, 0)
        cal.set(Calendar.MINUTE, 0)
        cal.set(Calendar.SECOND, 0)
        cal.set(Calendar.MILLISECOND, 0)
        return cal.timeInMillis
    }

    fun dateStartOfDay(ms: Long): Long = startOfDay(ms)
    fun dateEndOfDay(ms: Long): Long = startOfDay(ms) + 86400000L - 1
    fun dateStartOfMonth(ms: Long): Long {
        val cal = Calendar.getInstance()
        cal.timeInMillis = ms
        cal.set(Calendar.DAY_OF_MONTH, 1)
        cal.set(Calendar.HOUR_OF_DAY, 0)
        cal.set(Calendar.MINUTE, 0)
        cal.set(Calendar.SECOND, 0)
        cal.set(Calendar.MILLISECOND, 0)
        return cal.timeInMillis
    }
    fun dateEndOfMonth(ms: Long): Long {
        val cal = Calendar.getInstance()
        cal.timeInMillis = ms
        cal.set(Calendar.DAY_OF_MONTH, cal.getActualMaximum(Calendar.DAY_OF_MONTH))
        cal.set(Calendar.HOUR_OF_DAY, 23)
        cal.set(Calendar.MINUTE, 59)
        cal.set(Calendar.SECOND, 59)
        cal.set(Calendar.MILLISECOND, 999)
        return cal.timeInMillis
    }
    fun dateStartOfWeek(ms: Long): Long {
        val cal = Calendar.getInstance()
        cal.timeInMillis = ms
        cal.firstDayOfWeek = Calendar.MONDAY
        cal.set(Calendar.DAY_OF_WEEK, Calendar.MONDAY)
        cal.set(Calendar.HOUR_OF_DAY, 0)
        cal.set(Calendar.MINUTE, 0)
        cal.set(Calendar.SECOND, 0)
        cal.set(Calendar.MILLISECOND, 0)
        return cal.timeInMillis
    }
    fun dateEndOfWeek(ms: Long): Long = dateStartOfWeek(ms) + 7L * 86400000 - 1
    fun dateStartOfYear(ms: Long): Long {
        val cal = Calendar.getInstance()
        cal.timeInMillis = ms
        cal.set(Calendar.DAY_OF_YEAR, 1)
        cal.set(Calendar.HOUR_OF_DAY, 0)
        cal.set(Calendar.MINUTE, 0)
        cal.set(Calendar.SECOND, 0)
        cal.set(Calendar.MILLISECOND, 0)
        return cal.timeInMillis
    }

    private fun fieldOf(ms: Long, field: Int): Int {
        val cal = Calendar.getInstance()
        cal.timeInMillis = ms
        return cal.get(field)
    }

    fun dateYearOf(ms: Long): Int = fieldOf(ms, Calendar.YEAR)
    fun dateMonthOf(ms: Long): Int = fieldOf(ms, Calendar.MONTH) + 1
    fun dateDayOf(ms: Long): Int = fieldOf(ms, Calendar.DAY_OF_MONTH)
    fun dateHourOf(ms: Long): Int = fieldOf(ms, Calendar.HOUR_OF_DAY)
    fun dateMinuteOf(ms: Long): Int = fieldOf(ms, Calendar.MINUTE)
    fun dateSecondOf(ms: Long): Int = fieldOf(ms, Calendar.SECOND)
    /** 星期:1 = 周一 … 7 = 周日。 */
    fun dateWeekdayOf(ms: Long): Int {
        val dow = fieldOf(ms, Calendar.DAY_OF_WEEK)
        return if (dow == Calendar.SUNDAY) 7 else dow - 1
    }
    fun dateWeekdayTextCn(ms: Long): String =
        arrayOf("", "周一", "周二", "周三", "周四", "周五", "周六", "周日")[dateWeekdayOf(ms)]
    fun dateDayOfYearOf(ms: Long): Int = fieldOf(ms, Calendar.DAY_OF_YEAR)
    fun dateWeekOfYearOf(ms: Long): Int {
        val cal = Calendar.getInstance()
        cal.timeInMillis = ms
        cal.firstDayOfWeek = Calendar.MONDAY
        return cal.get(Calendar.WEEK_OF_YEAR)
    }
    fun dateQuarterOf(ms: Long): Int = (dateMonthOf(ms) - 1) / 3 + 1
    fun dateIsLeapYear(year: Int): Boolean =
        (year % 4 == 0 && year % 100 != 0) || year % 400 == 0
    fun dateDaysInMonth(year: Int, month: Int): Int {
        if (month !in 1..12) return -1
        val cal = Calendar.getInstance()
        cal.set(year, month - 1, 1)
        return cal.getActualMaximum(Calendar.DAY_OF_MONTH)
    }
    fun dateIsToday(ms: Long): Boolean = startOfDay(ms) == startOfDay(System.currentTimeMillis())
    fun dateIsYesterday(ms: Long): Boolean =
        startOfDay(ms) == startOfDay(System.currentTimeMillis()) - 86400000L
    fun dateIsTomorrow(ms: Long): Boolean =
        startOfDay(ms) == startOfDay(System.currentTimeMillis()) + 86400000L
    fun dateIsThisWeek(ms: Long): Boolean {
        val start = dateStartOfWeek(System.currentTimeMillis())
        return ms in start..(start + 7L * 86400000 - 1)
    }
    fun dateIsThisMonth(ms: Long): Boolean {
        val now = System.currentTimeMillis()
        return dateYearOf(ms) == dateYearOf(now) && dateMonthOf(ms) == dateMonthOf(now)
    }
    fun dateIsWeekend(ms: Long): Boolean = dateWeekdayOf(ms) >= 6
    fun dateIsSameDay(a: Long, b: Long): Boolean = startOfDay(a) == startOfDay(b)

    fun dateFromYmd(year: Int, month: Int, day: Int): Long {
        val cal = Calendar.getInstance()
        cal.set(year, month - 1, day, 0, 0, 0)
        cal.set(Calendar.MILLISECOND, 0)
        return cal.timeInMillis
    }

    fun dateFromYmdHms(
        year: Int, month: Int, day: Int, hour: Int, minute: Int, second: Int
    ): Long {
        val cal = Calendar.getInstance()
        cal.set(year, month - 1, day, hour, minute, second)
        cal.set(Calendar.MILLISECOND, 0)
        return cal.timeInMillis
    }

    /** 年龄(周岁,按生日过了没有算)。 */
    fun dateAgeYears(birthMs: Long): Int {
        if (birthMs <= 0) return -1
        return dateDiffYears(System.currentTimeMillis(), birthMs)
    }

    /** 相对时间文本:刚刚 / N分钟前 / N小时前 / 昨天 / N天前 / yyyy-MM-dd。 */
    fun dateTimeAgoText(ms: Long): String {
        val now = System.currentTimeMillis()
        val diff = now - ms
        if (diff < 0) return SimpleDateFormat("yyyy-MM-dd HH:mm", Locale.getDefault())
            .format(Date(ms))
        return when {
            diff < 60000L -> "刚刚"
            diff < 3600000L -> "${diff / 60000}分钟前"
            diff < 86400000L && dateIsToday(ms) -> "${diff / 3600000}小时前"
            dateIsYesterday(ms) -> "昨天"
            diff < 30L * 86400000 -> "${dateDiffDays(now, ms)}天前"
            else -> SimpleDateFormat("yyyy-MM-dd", Locale.getDefault()).format(Date(ms))
        }
    }

    fun dateFormatCn(ms: Long): String =
        SimpleDateFormat("yyyy年M月d日", Locale.getDefault()).format(Date(ms))

    fun dateTodayText(pattern: String): String =
        runCatching {
            SimpleDateFormat(pattern, Locale.getDefault()).format(Date())
        }.getOrDefault("")

    // ===== 集合 =====

    fun listSizeOf(list: List<Any?>): Int = list.size
    fun listIsEmptyOf(list: List<Any?>): Boolean = list.isEmpty()
    fun listGetAt(list: List<Any?>, index: Int): Any? =
        if (index in list.indices) list[index] else null
    fun listGetStringAt(list: List<Any?>, index: Int, def: String): String =
        (listGetAt(list, index) as? String) ?: def
    fun listFirstOf(list: List<Any?>): Any? = list.firstOrNull()
    fun listLastOf(list: List<Any?>): Any? = list.lastOrNull()
    fun listContainsValue(list: List<Any?>, value: Any?): Boolean = list.contains(value)
    fun listIndexOfValue(list: List<Any?>, value: Any?): Int = list.indexOf(value)
    fun listReversedOf(list: List<Any?>): List<Any?> = list.reversed()
    fun listSortedStrings(list: List<Any?>): List<String> =
        list.mapNotNull { it as? String }.sorted()
    fun listSortedNumbers(list: List<Any?>): List<Double> = numbersOf(list).sorted()
    fun listDistinctValues(list: List<Any?>): List<Any?> = list.distinct()
    fun listTakeOf(list: List<Any?>, n: Int): List<Any?> = list.take(n.coerceAtLeast(0))
    fun listDropOf(list: List<Any?>, n: Int): List<Any?> = list.drop(n.coerceAtLeast(0))
    fun listChunkedOf(list: List<Any?>, size: Int): List<List<Any?>> =
        if (size <= 0) emptyList() else list.chunked(size)
    fun listFilterContains(list: List<Any?>, keyword: String): List<String> =
        list.mapNotNull { it as? String }.filter { it.contains(keyword, ignoreCase = true) }
    fun listRandomItem(list: List<Any?>): Any? =
        if (list.isEmpty()) null else list[(Math.random() * list.size).toInt().coerceAtMost(list.size - 1)]
    fun listShuffledOf(list: List<Any?>): List<Any?> = list.shuffled()
    fun listCountValue(list: List<Any?>, value: Any?): Int = list.count { it == value }

    /** 从 Map 列表里抽一列(聊天统计/查询结果的常用处理)。 */
    fun listColumnOf(maps: List<Map<String, Any?>>, key: String): List<Any?> =
        maps.map { it[key] }

    fun listSortMapsByKey(
        maps: List<Map<String, Any?>>, key: String, desc: Boolean
    ): List<Map<String, Any?>> {
        val sorted = maps.sortedWith(Comparator { a, b ->
            val va = a[key]
            val vb = b[key]
            when {
                va is Number && vb is Number -> va.toDouble().compareTo(vb.toDouble())
                else -> (va?.toString() ?: "").compareTo(vb?.toString() ?: "")
            }
        })
        return if (desc) sorted.reversed() else sorted
    }

    fun listFilterMaps(
        maps: List<Map<String, Any?>>, key: String, value: String
    ): List<Map<String, Any?>> =
        maps.filter { (it[key]?.toString() ?: "") == value }

    // ===== Map 取值 =====

    fun mapGetString(map: Map<String, Any?>, key: String, def: String): String =
        (map[key] as? String) ?: map[key]?.toString() ?: def
    fun mapGetInt(map: Map<String, Any?>, key: String, def: Int): Int =
        (map[key] as? Number)?.toInt() ?: def
    fun mapGetLong(map: Map<String, Any?>, key: String, def: Long): Long =
        (map[key] as? Number)?.toLong() ?: def
    fun mapGetDouble(map: Map<String, Any?>, key: String, def: Double): Double =
        (map[key] as? Number)?.toDouble() ?: def
    fun mapGetBoolean(map: Map<String, Any?>, key: String, def: Boolean): Boolean =
        (map[key] as? Boolean) ?: def
    fun mapHasKey(map: Map<String, Any?>, key: String): Boolean = map.containsKey(key)
    fun mapKeysOf(map: Map<String, Any?>): List<String> = map.keys.toList()
    fun mapSizeOf(map: Map<String, Any?>): Int = map.size

    // ===== JSON =====

    private fun jsonObj(text: String): JSONObject? =
        runCatching { JSONObject(text) }.getOrNull()

    fun jsonGetStr(text: String, key: String, def: String): String {
        val obj = jsonObj(text) ?: return def
        return if (obj.has(key) && !obj.isNull(key)) obj.optString(key, def) else def
    }
    fun jsonGetIntValue(text: String, key: String, def: Int): Int {
        val obj = jsonObj(text) ?: return def
        return obj.optInt(key, def)
    }
    fun jsonGetLongValue(text: String, key: String, def: Long): Long {
        val obj = jsonObj(text) ?: return def
        return obj.optLong(key, def)
    }
    fun jsonGetDoubleValue(text: String, key: String, def: Double): Double {
        val obj = jsonObj(text) ?: return def
        return obj.optDouble(key, def)
    }
    fun jsonGetBoolValue(text: String, key: String, def: Boolean): Boolean {
        val obj = jsonObj(text) ?: return def
        return obj.optBoolean(key, def)
    }
    fun jsonGetObjText(text: String, key: String): String {
        val obj = jsonObj(text) ?: return ""
        return obj.optJSONObject(key)?.toString() ?: ""
    }
    fun jsonGetArrText(text: String, key: String): String {
        val obj = jsonObj(text) ?: return ""
        return obj.optJSONArray(key)?.toString() ?: ""
    }
    fun jsonArrLength(arrText: String): Int =
        runCatching { JSONArray(arrText).length() }.getOrDefault(-1)
    fun jsonArrItemText(arrText: String, index: Int): String {
        val arr = runCatching { JSONArray(arrText) }.getOrNull() ?: return ""
        if (index !in 0 until arr.length()) return ""
        val v = arr.opt(index) ?: return ""
        return if (v is JSONObject || v is JSONArray) v.toString() else v.toString()
    }
    fun jsonArrToStrList(arrText: String): List<String> {
        val arr = runCatching { JSONArray(arrText) }.getOrNull() ?: return emptyList()
        val out = ArrayList<String>()
        for (i in 0 until arr.length()) out.add(arr.optString(i, ""))
        return out
    }
    fun jsonKeysOf(text: String): List<String> {
        val obj = jsonObj(text) ?: return emptyList()
        val out = ArrayList<String>()
        val keys = obj.keys()
        while (keys.hasNext()) out.add(keys.next())
        return out
    }
    fun jsonHasKey(text: String, key: String): Boolean = jsonObj(text)?.has(key) ?: false
    fun jsonIsValid(text: String): Boolean =
        runCatching { JSONObject(text); true }.getOrDefault(false) ||
            runCatching { JSONArray(text); true }.getOrDefault(false)
    fun jsonPretty(text: String): String {
        runCatching { return JSONObject(text).toString(2) }
        runCatching { return JSONArray(text).toString(2) }
        return text
    }

    /** 点路径取值:"a.b.0.c"(数字段 = 数组下标),取不到返空串。 */
    fun jsonGetPath(text: String, path: String): String {
        var current: Any = runCatching { JSONObject(text) as Any }.getOrNull()
            ?: runCatching { JSONArray(text) as Any }.getOrNull()
            ?: return ""
        for (part in path.split(".")) {
            current = when (val cur = current) {
                is JSONObject -> cur.opt(part) ?: return ""
                is JSONArray -> {
                    val idx = part.toIntOrNull() ?: return ""
                    if (idx !in 0 until cur.length()) return ""
                    cur.opt(idx) ?: return ""
                }
                else -> return ""
            }
        }
        return if (current is JSONObject || current is JSONArray) current.toString()
        else current.toString()
    }

    fun jsonRemoveKey(text: String, key: String): String {
        val obj = jsonObj(text) ?: return text
        obj.remove(key)
        return obj.toString()
    }

    fun jsonPutValue(text: String, key: String, value: String): String {
        val obj = jsonObj(text) ?: JSONObject()
        obj.put(key, value)
        return obj.toString()
    }

    fun jsonMerge(a: String, b: String): String {
        val left = jsonObj(a) ?: return b
        val right = jsonObj(b) ?: return a
        val keys = right.keys()
        while (keys.hasNext()) {
            val k = keys.next()
            left.put(k, right.opt(k))
        }
        return left.toString()
    }

    /** 顶层拍平:值为对象的转 JSON 串,其余转字符串。 */
    fun jsonFlatten(text: String): Map<String, String> {
        val obj = jsonObj(text) ?: return emptyMap()
        val out = LinkedHashMap<String, String>()
        val keys = obj.keys()
        while (keys.hasNext()) {
            val k = keys.next()
            val v = obj.opt(k)
            out[k] = when (v) {
                null, JSONObject.NULL -> ""
                is JSONObject, is JSONArray -> v.toString()
                else -> v.toString()
            }
        }
        return out
    }

    // ===== 文件(文本/目录向) =====

    fun fileLineCount(path: String): Int {
        val f = File(path)
        if (!f.isFile) return -1
        return runCatching { f.readLines().size }.getOrDefault(-1)
    }

    fun fileReadLines(path: String): List<String> {
        val f = File(path)
        if (!f.isFile) return emptyList()
        return runCatching { f.readLines() }.getOrDefault(emptyList())
    }

    fun fileReadFirstLines(path: String, n: Int): List<String> =
        fileReadLines(path).take(n.coerceAtLeast(0))

    fun fileReadLastLines(path: String, n: Int): List<String> =
        fileReadLines(path).takeLast(n.coerceAtLeast(0))

    /** 文件/目录递归总大小(字节);不存在返 -1。 */
    fun fileTreeSize(path: String): Long {
        val f = File(path)
        if (!f.exists()) return -1L
        return runCatching {
            if (f.isFile) f.length() else f.walkTopDown().filter { it.isFile }.sumOf { it.length() }
        }.getOrDefault(-1L)
    }

    fun fileCountInTree(path: String, recursive: Boolean): Int {
        val f = File(path)
        if (!f.isDirectory) return -1
        return runCatching {
            if (recursive) {
                f.walkTopDown().count { it.isFile }
            } else {
                f.listFiles()?.count { it.isFile } ?: 0
            }
        }.getOrDefault(-1)
    }

    fun fileListByExt(dir: String, ext: String): List<String> {
        val d = File(dir)
        if (!d.isDirectory) return emptyList()
        val e = ext.removePrefix(".").lowercase()
        return runCatching {
            d.listFiles()?.filter {
                it.isFile && it.extension.lowercase() == e
            }?.map { it.absolutePath }?.sorted() ?: emptyList()
        }.getOrDefault(emptyList())
    }

    fun fileListSortedByTime(dir: String, newestFirst: Boolean): List<String> {
        val d = File(dir)
        if (!d.isDirectory) return emptyList()
        return runCatching {
            val files = d.listFiles()?.filter { it.isFile } ?: emptyList()
            val sorted = if (newestFirst) {
                files.sortedByDescending { it.lastModified() }
            } else {
                files.sortedBy { it.lastModified() }
            }
            sorted.map { it.absolutePath }
        }.getOrDefault(emptyList())
    }

    fun fileNewestInDir(dir: String): String =
        fileListSortedByTime(dir, true).firstOrNull() ?: ""

    fun fileOldestInDir(dir: String): String =
        fileListSortedByTime(dir, false).firstOrNull() ?: ""

    fun fileFindByName(dir: String, namePart: String, recursive: Boolean): List<String> {
        val d = File(dir)
        if (!d.isDirectory || namePart.isEmpty()) return emptyList()
        return runCatching {
            val seq = if (recursive) d.walkTopDown() else d.listFiles()?.asSequence()
                ?: emptySequence()
            seq.filter { it.isFile && it.name.contains(namePart, ignoreCase = true) }
                .map { it.absolutePath }.take(500).toList()
        }.getOrDefault(emptyList())
    }

    fun fileMimeType(path: String): String {
        val byName = runCatching {
            URLConnection.guessContentTypeFromName(path)
        }.getOrNull()
        if (!byName.isNullOrEmpty()) return byName
        return when (File(path).extension.lowercase()) {
            "jpg", "jpeg" -> "image/jpeg"
            "png" -> "image/png"
            "gif" -> "image/gif"
            "webp" -> "image/webp"
            "mp4" -> "video/mp4"
            "mp3" -> "audio/mpeg"
            "silk" -> "audio/silk"
            "amr" -> "audio/amr"
            "txt", "log" -> "text/plain"
            "json" -> "application/json"
            "xml" -> "text/xml"
            "html", "htm" -> "text/html"
            "pdf" -> "application/pdf"
            "zip" -> "application/zip"
            "apk" -> "application/vnd.android.package-archive"
            else -> "application/octet-stream"
        }
    }

    fun fileIsEmptyFile(path: String): Boolean {
        val f = File(path)
        return f.isFile && f.length() == 0L
    }

    fun fileParentPath(path: String): String = File(path).parent ?: ""

    fun fileNameNoExt(path: String): String = File(path).nameWithoutExtension

    fun fileToBase64(path: String): String {
        val f = File(path)
        if (!f.isFile) return ""
        return runCatching {
            Base64.encodeToString(f.readBytes(), Base64.NO_WRAP)
        }.getOrDefault("")
    }

    fun fileWriteBase64(path: String, base64: String): Boolean {
        return runCatching {
            val bytes = Base64.decode(base64, Base64.DEFAULT)
            val f = File(path)
            f.parentFile?.mkdirs()
            f.writeBytes(bytes)
            true
        }.getOrDefault(false)
    }

    fun fileAppendLine(path: String, line: String): Boolean {
        return runCatching {
            val f = File(path)
            f.parentFile?.mkdirs()
            f.appendText(line + "\n", Charsets.UTF_8)
            true
        }.getOrDefault(false)
    }

    fun fileCopyDir(src: String, dst: String): Boolean {
        val s = File(src)
        if (!s.isDirectory) return false
        return runCatching {
            s.copyRecursively(File(dst), overwrite = false)
            true
        }.getOrDefault(false)
    }

    fun fileHumanSize(path: String): String {
        val f = File(path)
        if (!f.exists()) return ""
        return numFormatBytes(f.length())
    }

    fun fileTouch(path: String): Boolean {
        return runCatching {
            val f = File(path)
            f.parentFile?.mkdirs()
            if (!f.exists()) f.createNewFile()
            f.setLastModified(System.currentTimeMillis())
        }.getOrDefault(false)
    }

    fun fileSetModified(path: String, ms: Long): Boolean =
        runCatching { File(path).setLastModified(ms) }.getOrDefault(false)

    fun zipEntryList(zipPath: String): List<String> {
        val f = File(zipPath)
        if (!f.isFile) return emptyList()
        return runCatching {
            ZipFile(f).use { zip ->
                val out = ArrayList<String>()
                val entries = zip.entries()
                while (entries.hasMoreElements()) out.add(entries.nextElement().name)
                out
            }
        }.getOrDefault(emptyList())
    }

    fun zipEntryCount(zipPath: String): Int = zipEntryList(zipPath).size

    // ===== 颜色 =====

    fun colorParse(hex: String): Int =
        runCatching { android.graphics.Color.parseColor(hex.trim()) }.getOrDefault(0)

    fun colorToHex(color: Int): String = String.format("#%08X", color)

    fun colorRedOf(color: Int): Int = android.graphics.Color.red(color)
    fun colorGreenOf(color: Int): Int = android.graphics.Color.green(color)
    fun colorBlueOf(color: Int): Int = android.graphics.Color.blue(color)
    fun colorAlphaOf(color: Int): Int = android.graphics.Color.alpha(color)
    fun colorArgbOf(a: Int, r: Int, g: Int, b: Int): Int =
        android.graphics.Color.argb(a, r, g, b)
    fun colorRgbOf(r: Int, g: Int, b: Int): Int = android.graphics.Color.rgb(r, g, b)

    fun colorBlend(c1: Int, c2: Int, ratio: Double): Int {
        val r = ratio.coerceIn(0.0, 1.0)
        fun mix(a: Int, b: Int): Int = (a + (b - a) * r).toInt().coerceIn(0, 255)
        return android.graphics.Color.argb(
            mix(android.graphics.Color.alpha(c1), android.graphics.Color.alpha(c2)),
            mix(android.graphics.Color.red(c1), android.graphics.Color.red(c2)),
            mix(android.graphics.Color.green(c1), android.graphics.Color.green(c2)),
            mix(android.graphics.Color.blue(c1), android.graphics.Color.blue(c2))
        )
    }

    fun colorDarken(color: Int, factor: Double): Int {
        val f = factor.coerceIn(0.0, 1.0)
        fun scale(v: Int): Int = (v * (1 - f)).toInt().coerceIn(0, 255)
        return android.graphics.Color.argb(
            android.graphics.Color.alpha(color),
            scale(android.graphics.Color.red(color)),
            scale(android.graphics.Color.green(color)),
            scale(android.graphics.Color.blue(color))
        )
    }

    fun colorLighten(color: Int, factor: Double): Int {
        val f = factor.coerceIn(0.0, 1.0)
        fun scale(v: Int): Int = (v + (255 - v) * f).toInt().coerceIn(0, 255)
        return android.graphics.Color.argb(
            android.graphics.Color.alpha(color),
            scale(android.graphics.Color.red(color)),
            scale(android.graphics.Color.green(color)),
            scale(android.graphics.Color.blue(color))
        )
    }

    fun colorWithAlpha(color: Int, alpha: Int): Int = android.graphics.Color.argb(
        alpha.coerceIn(0, 255),
        android.graphics.Color.red(color),
        android.graphics.Color.green(color),
        android.graphics.Color.blue(color)
    )

    /** 按相对亮度判断深浅(深色返 true),给美化配字色用。 */
    fun colorIsDark(color: Int): Boolean {
        val luminance = 0.299 * android.graphics.Color.red(color) +
            0.587 * android.graphics.Color.green(color) +
            0.114 * android.graphics.Color.blue(color)
        return luminance < 128
    }

    // ===== 常用编码 / 校验和 / 对称加密 =====

    private fun digestHex(algorithm: String, bytes: ByteArray): String {
        return runCatching {
            val digest = MessageDigest.getInstance(algorithm).digest(bytes)
            digest.joinToString("") { "%02x".format(it) }
        }.getOrDefault("")
    }

    fun textSha512(text: String): String =
        digestHex("SHA-512", text.toByteArray(Charsets.UTF_8))

    fun fileSha512(path: String): String {
        val f = File(path)
        if (!f.isFile) return ""
        return runCatching {
            val md = MessageDigest.getInstance("SHA-512")
            f.inputStream().use { input ->
                val buf = ByteArray(8192)
                while (true) {
                    val n = input.read(buf)
                    if (n <= 0) break
                    md.update(buf, 0, n)
                }
            }
            md.digest().joinToString("") { "%02x".format(it) }
        }.getOrDefault("")
    }

    fun textHmacSha256(text: String, key: String): String {
        return runCatching {
            val mac = Mac.getInstance("HmacSHA256")
            mac.init(SecretKeySpec(key.toByteArray(Charsets.UTF_8), "HmacSHA256"))
            mac.doFinal(text.toByteArray(Charsets.UTF_8))
                .joinToString("") { "%02x".format(it) }
        }.getOrDefault("")
    }

    fun textCrc32(text: String): Long {
        val crc = CRC32()
        crc.update(text.toByteArray(Charsets.UTF_8))
        return crc.value
    }

    fun fileCrc32(path: String): Long {
        val f = File(path)
        if (!f.isFile) return -1L
        return runCatching {
            val crc = CRC32()
            f.inputStream().use { input ->
                val buf = ByteArray(8192)
                while (true) {
                    val n = input.read(buf)
                    if (n <= 0) break
                    crc.update(buf, 0, n)
                }
            }
            crc.value
        }.getOrDefault(-1L)
    }

    fun textHexEncode(text: String): String =
        text.toByteArray(Charsets.UTF_8).joinToString("") { "%02x".format(it) }

    fun textHexDecode(hex: String): String {
        val clean = hex.trim().replace(" ", "")
        if (clean.length % 2 != 0) return ""
        return runCatching {
            val bytes = ByteArray(clean.length / 2)
            for (i in bytes.indices) {
                bytes[i] = clean.substring(i * 2, i * 2 + 2).toInt(16).toByte()
            }
            String(bytes, Charsets.UTF_8)
        }.getOrDefault("")
    }

    /** gzip 压缩文本 → Base64(存大文本配置/日志打包用)。 */
    fun textGzipBase64(text: String): String {
        return runCatching {
            val baos = ByteArrayOutputStream()
            GZIPOutputStream(baos).use { it.write(text.toByteArray(Charsets.UTF_8)) }
            Base64.encodeToString(baos.toByteArray(), Base64.NO_WRAP)
        }.getOrDefault("")
    }

    fun textUngzipBase64(base64: String): String {
        return runCatching {
            val bytes = Base64.decode(base64, Base64.DEFAULT)
            GZIPInputStream(ByteArrayInputStream(bytes)).use {
                String(it.readBytes(), Charsets.UTF_8)
            }
        }.getOrDefault("")
    }

    /**
     * AES 对称加密(存插件自己的敏感配置用):AES/CBC/PKCS5Padding,
     * 密钥 = SHA-256(口令),IV = 密钥前 16 字节;输出 Base64。
     * 这是本地混淆级别的保护,不是密钥托管,文档里如实标注。
     */
    fun textAesEncrypt(text: String, password: String): String {
        return runCatching {
            val keyBytes = MessageDigest.getInstance("SHA-256")
                .digest(password.toByteArray(Charsets.UTF_8))
            val cipher = Cipher.getInstance("AES/CBC/PKCS5Padding")
            cipher.init(
                Cipher.ENCRYPT_MODE,
                SecretKeySpec(keyBytes, "AES"),
                IvParameterSpec(keyBytes.copyOf(16))
            )
            Base64.encodeToString(
                cipher.doFinal(text.toByteArray(Charsets.UTF_8)), Base64.NO_WRAP
            )
        }.getOrDefault("")
    }

    fun textAesDecrypt(base64: String, password: String): String {
        return runCatching {
            val keyBytes = MessageDigest.getInstance("SHA-256")
                .digest(password.toByteArray(Charsets.UTF_8))
            val cipher = Cipher.getInstance("AES/CBC/PKCS5Padding")
            cipher.init(
                Cipher.DECRYPT_MODE,
                SecretKeySpec(keyBytes, "AES"),
                IvParameterSpec(keyBytes.copyOf(16))
            )
            String(
                cipher.doFinal(Base64.decode(base64, Base64.DEFAULT)), Charsets.UTF_8
            )
        }.getOrDefault("")
    }

    // ===== 图片文件(尺寸/缩放/旋转,BitmapFactory + Bitmap) =====

    fun imageWidthOf(path: String): Int = imageSizeOf(path).first
    fun imageHeightOf(path: String): Int = imageSizeOf(path).second
    fun imageMimeOf(path: String): String = imageSizeOf(path).third

    private fun imageSizeOf(path: String): Triple<Int, Int, String> {
        val f = File(path)
        if (!f.isFile) return Triple(0, 0, "")
        val opts = android.graphics.BitmapFactory.Options()
        opts.inJustDecodeBounds = true
        runCatching { android.graphics.BitmapFactory.decodeFile(path, opts) }
        return Triple(opts.outWidth, opts.outHeight, opts.outMimeType ?: "")
    }

    /** 等比缩放图片到最大边 maxSize,另存为 JPEG;成功返 true。 */
    fun imageScaleToFile(src: String, dst: String, maxSize: Int, quality: Int): Boolean {
        if (maxSize <= 0) return false
        return runCatching {
            val bmp = android.graphics.BitmapFactory.decodeFile(src) ?: return false
            val scale = maxSize.toDouble() / maxOf(bmp.width, bmp.height)
            val scaled = if (scale < 1.0) {
                android.graphics.Bitmap.createScaledBitmap(
                    bmp, (bmp.width * scale).toInt().coerceAtLeast(1),
                    (bmp.height * scale).toInt().coerceAtLeast(1), true
                )
            } else {
                bmp
            }
            val out = File(dst)
            out.parentFile?.mkdirs()
            val ok = java.io.FileOutputStream(out).use { stream ->
                scaled.compress(
                    android.graphics.Bitmap.CompressFormat.JPEG,
                    quality.coerceIn(1, 100), stream
                )
            }
            if (scaled !== bmp) scaled.recycle()
            bmp.recycle()
            ok
        }.getOrElse {
            Logger.w("WeChatToolExt2: imageScaleToFile 失败: $it")
            false
        }
    }

    /** 旋转图片(90/180/270)另存为 JPEG。 */
    fun imageRotateToFile(src: String, dst: String, degrees: Int, quality: Int): Boolean {
        val normalized = ((degrees % 360) + 360) % 360
        if (normalized % 90 != 0) return false
        if (normalized == 0) return imageScaleToFile(src, dst, Int.MAX_VALUE, quality)
        return runCatching {
            val bmp = android.graphics.BitmapFactory.decodeFile(src) ?: return false
            val matrix = android.graphics.Matrix()
            matrix.postRotate(normalized.toFloat())
            val rotated = android.graphics.Bitmap.createBitmap(
                bmp, 0, 0, bmp.width, bmp.height, matrix, true
            )
            val out = File(dst)
            out.parentFile?.mkdirs()
            val ok = java.io.FileOutputStream(out).use { stream ->
                rotated.compress(
                    android.graphics.Bitmap.CompressFormat.JPEG,
                    quality.coerceIn(1, 100), stream
                )
            }
            rotated.recycle()
            bmp.recycle()
            ok
        }.getOrElse {
            Logger.w("WeChatToolExt2: imageRotateToFile 失败: $it")
            false
        }
    }
}
