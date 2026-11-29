package simple.hook.webox.core

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.net.URLDecoder
import java.net.URLEncoder
import java.security.MessageDigest
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.UUID
import java.util.zip.ZipEntry
import java.util.zip.ZipInputStream
import java.util.zip.ZipOutputStream

/**
 * 纯工具箱(第十批):哈希 / 编解码 / 压缩包 / 图片 / 文件 IO /
 * JSON / 时间格式化。全部与微信业务无关的本地工具,不碰网络、
 * 不碰数据库、不执行任何命令;失败一律返回空值/默认值并打日志,
 * 不向脚本抛异常。
 */
object WeChatToolExt {

    // ---- 哈希 ----

    private fun digestFile(path: String, algorithm: String): String {
        val f = File(path)
        if (!f.isFile) return ""
        return try {
            val md = MessageDigest.getInstance(algorithm)
            FileInputStream(f).use { input ->
                val buf = ByteArray(64 * 1024)
                while (true) {
                    val n = input.read(buf)
                    if (n < 0) break
                    md.update(buf, 0, n)
                }
            }
            md.digest().joinToString("") { "%02x".format(it) }
        } catch (e: Throwable) {
            Logger.w("WeChatToolExt: $algorithm 文件哈希失败 $path: $e")
            ""
        }
    }

    private fun digestText(text: String, algorithm: String): String {
        return try {
            val md = MessageDigest.getInstance(algorithm)
            md.digest(text.toByteArray(Charsets.UTF_8))
                .joinToString("") { "%02x".format(it) }
        } catch (e: Throwable) {
            Logger.w("WeChatToolExt: $algorithm 文本哈希失败: $e")
            ""
        }
    }

    fun fileMd5(path: String): String = digestFile(path, "MD5")
    fun fileSha1(path: String): String = digestFile(path, "SHA-1")
    fun fileSha256(path: String): String = digestFile(path, "SHA-256")
    fun textMd5(text: String): String = digestText(text, "MD5")
    fun textSha1(text: String): String = digestText(text, "SHA-1")
    fun textSha256(text: String): String = digestText(text, "SHA-256")

    // ---- 编解码 ----

    /** 文本 → Base64(UTF-8,无换行)。 */
    fun base64Encode(text: String): String = try {
        java.util.Base64.getEncoder().encodeToString(text.toByteArray(Charsets.UTF_8))
    } catch (e: Throwable) {
        Logger.w("WeChatToolExt: base64Encode 失败: $e")
        ""
    }

    /** Base64 → 文本(UTF-8;容忍带换行的 MIME 形态);非法输入返回空串。 */
    fun base64Decode(text: String): String = try {
        val bytes = try {
            java.util.Base64.getDecoder().decode(text)
        } catch (e: IllegalArgumentException) {
            java.util.Base64.getMimeDecoder().decode(text)
        }
        String(bytes, Charsets.UTF_8)
    } catch (e: Throwable) {
        Logger.w("WeChatToolExt: base64Decode 失败: $e")
        ""
    }

    /** 文件 → Base64(整文件读入内存,>32MB 直接拒绝防 OOM)。 */
    fun base64EncodeFile(path: String): String {
        val f = File(path)
        if (!f.isFile) return ""
        if (f.length() > 32L * 1024 * 1024) {
            Logger.w("WeChatToolExt: base64EncodeFile 文件过大(${f.length()}): $path")
            return ""
        }
        return try {
            java.util.Base64.getEncoder().encodeToString(f.readBytes())
        } catch (e: Throwable) {
            Logger.w("WeChatToolExt: base64EncodeFile 失败 $path: $e")
            ""
        }
    }

    fun urlEncode(text: String): String = try {
        URLEncoder.encode(text, "UTF-8")
    } catch (e: Throwable) {
        Logger.w("WeChatToolExt: urlEncode 失败: $e")
        ""
    }

    fun urlDecode(text: String): String = try {
        URLDecoder.decode(text, "UTF-8")
    } catch (e: Throwable) {
        Logger.w("WeChatToolExt: urlDecode 失败: $e")
        ""
    }

    // ---- 压缩包 ----

    /**
     * 把若干文件打成 zip(条目名只取文件名,重名后者覆盖前者语义
     * 由 ZipOutputStream 抛错拦截→整体失败)。源文件不存在返回 false。
     */
    fun zipFiles(paths: List<String>, zipPath: String): Boolean {
        if (paths.isEmpty()) return false
        val out = File(zipPath)
        return try {
            out.parentFile?.mkdirs()
            ZipOutputStream(FileOutputStream(out)).use { zos ->
                val buf = ByteArray(64 * 1024)
                for (p in paths) {
                    val f = File(p)
                    if (!f.isFile) {
                        Logger.w("WeChatToolExt: zipFiles 源文件不存在: $p")
                        return false
                    }
                    zos.putNextEntry(ZipEntry(f.name))
                    FileInputStream(f).use { input ->
                        while (true) {
                            val n = input.read(buf)
                            if (n < 0) break
                            zos.write(buf, 0, n)
                        }
                    }
                    zos.closeEntry()
                }
            }
            true
        } catch (e: Throwable) {
            Logger.w("WeChatToolExt: zipFiles 失败: $e")
            false
        }
    }

    /**
     * 解压 zip 到目标目录。zip-slip 防护:每个条目的目标路径
     * canonical 后必须落在目标目录内,越界条目直接判整体失败。
     */
    fun unzipFile(zipPath: String, destDir: String): Boolean {
        val src = File(zipPath)
        if (!src.isFile) return false
        val dest = File(destDir)
        return try {
            dest.mkdirs()
            val destCanonical = dest.canonicalPath
            ZipInputStream(FileInputStream(src)).use { zis ->
                val buf = ByteArray(64 * 1024)
                while (true) {
                    val entry = zis.nextEntry ?: break
                    val target = File(dest, entry.name)
                    if (!target.canonicalPath.startsWith(destCanonical + File.separator) &&
                        target.canonicalPath != destCanonical
                    ) {
                        Logger.w("WeChatToolExt: unzipFile 条目越界,拒绝: ${entry.name}")
                        return false
                    }
                    if (entry.isDirectory) {
                        target.mkdirs()
                    } else {
                        target.parentFile?.mkdirs()
                        FileOutputStream(target).use { fos ->
                            while (true) {
                                val n = zis.read(buf)
                                if (n < 0) break
                                fos.write(buf, 0, n)
                            }
                        }
                    }
                    zis.closeEntry()
                }
            }
            true
        } catch (e: Throwable) {
            Logger.w("WeChatToolExt: unzipFile 失败: $e")
            false
        }
    }

    // ---- 图片 ----

    /** 图片尺寸:{"width": w, "height": h};读不到返回空 Map。只解码边界,不加载全图。 */
    fun getImageSize(path: String): Map<String, Any?> {
        return try {
            val opts = BitmapFactory.Options().apply { inJustDecodeBounds = true }
            BitmapFactory.decodeFile(path, opts)
            if (opts.outWidth <= 0 || opts.outHeight <= 0) {
                emptyMap()
            } else {
                linkedMapOf<String, Any?>("width" to opts.outWidth, "height" to opts.outHeight)
            }
        } catch (e: Throwable) {
            Logger.w("WeChatToolExt: getImageSize 失败 $path: $e")
            emptyMap()
        }
    }

    /** 图片转码压缩:解码后以 JPEG 写出(quality 1-100)。 */
    fun compressImage(srcPath: String, dstPath: String, quality: Int): Boolean {
        val src = File(srcPath)
        if (!src.isFile) return false
        return try {
            val bmp = BitmapFactory.decodeFile(srcPath) ?: return false
            val dst = File(dstPath)
            dst.parentFile?.mkdirs()
            val ok = FileOutputStream(dst).use { fos ->
                bmp.compress(Bitmap.CompressFormat.JPEG, quality.coerceIn(1, 100), fos)
            }
            bmp.recycle()
            ok
        } catch (e: Throwable) {
            Logger.w("WeChatToolExt: compressImage 失败 $srcPath: $e")
            false
        }
    }

    // ---- 文件 IO ----

    fun readTextFile(path: String): String = try {
        val f = File(path)
        if (f.isFile) f.readText(Charsets.UTF_8) else ""
    } catch (e: Throwable) {
        Logger.w("WeChatToolExt: readTextFile 失败 $path: $e")
        ""
    }

    fun writeTextFile(path: String, text: String): Boolean = try {
        val f = File(path)
        f.parentFile?.mkdirs()
        f.writeText(text, Charsets.UTF_8)
        true
    } catch (e: Throwable) {
        Logger.w("WeChatToolExt: writeTextFile 失败 $path: $e")
        false
    }

    fun appendTextFile(path: String, text: String): Boolean = try {
        val f = File(path)
        f.parentFile?.mkdirs()
        f.appendText(text, Charsets.UTF_8)
        true
    } catch (e: Throwable) {
        Logger.w("WeChatToolExt: appendTextFile 失败 $path: $e")
        false
    }

    fun fileExists(path: String): Boolean = File(path).exists()
    fun isFile(path: String): Boolean = File(path).isFile
    fun isDirectory(path: String): Boolean = File(path).isDirectory

    /** 文件字节数;不存在/目录返回 -1。 */
    fun getFileSize(path: String): Long {
        val f = File(path)
        return if (f.isFile) f.length() else -1L
    }

    /** 最后修改时间(毫秒);不存在返回 0。 */
    fun getFileLastModified(path: String): Long = File(path).lastModified()

    fun deleteFile(path: String): Boolean = try {
        val f = File(path)
        if (!f.exists()) false else f.delete()
    } catch (e: Throwable) {
        Logger.w("WeChatToolExt: deleteFile 失败 $path: $e")
        false
    }

    /** 目录下的条目名列表(不递归);非目录返回空列表。 */
    fun listDir(path: String): List<String> {
        val f = File(path)
        if (!f.isDirectory) return emptyList()
        return try {
            f.list()?.toList() ?: emptyList()
        } catch (e: Throwable) {
            Logger.w("WeChatToolExt: listDir 失败 $path: $e")
            emptyList()
        }
    }

    fun copyFile(srcPath: String, dstPath: String): Boolean {
        val src = File(srcPath)
        if (!src.isFile) return false
        return try {
            val dst = File(dstPath)
            dst.parentFile?.mkdirs()
            src.copyTo(dst, overwrite = true)
            true
        } catch (e: Throwable) {
            Logger.w("WeChatToolExt: copyFile 失败 $srcPath -> $dstPath: $e")
            false
        }
    }

    fun moveFile(srcPath: String, dstPath: String): Boolean {
        val src = File(srcPath)
        if (!src.exists()) return false
        return try {
            val dst = File(dstPath)
            dst.parentFile?.mkdirs()
            if (src.renameTo(dst)) {
                true
            } else {
                // 跨文件系统 rename 失败时退化为拷贝+删除
                src.copyTo(dst, overwrite = true)
                src.delete()
                true
            }
        } catch (e: Throwable) {
            Logger.w("WeChatToolExt: moveFile 失败 $srcPath -> $dstPath: $e")
            false
        }
    }

    /** 递归建目录(已存在也算成功)。 */
    fun createDirs(path: String): Boolean = try {
        val f = File(path)
        f.isDirectory || f.mkdirs()
    } catch (e: Throwable) {
        Logger.w("WeChatToolExt: createDirs 失败 $path: $e")
        false
    }

    /** 路径里的文件名部分(最后一个 / 之后)。 */
    fun getFileName(path: String): String = File(path).name

    /** 文件扩展名(不带点,小写);无扩展名返回空串。 */
    fun getFileExtension(path: String): String =
        File(path).extension.lowercase()

    // ---- JSON ----

    /** JSON 对象文本 → Map(嵌套对象转 Map、数组转 List);解析失败返回空 Map。 */
    fun parseJson(text: String): Map<String, Any?> {
        if (text.isBlank()) return emptyMap()
        return try {
            jsonObjectToMap(JSONObject(text))
        } catch (e: Throwable) {
            Logger.w("WeChatToolExt: parseJson 失败: $e")
            emptyMap()
        }
    }

    private fun jsonObjectToMap(obj: JSONObject): Map<String, Any?> {
        val out = LinkedHashMap<String, Any?>()
        val keys = obj.keys()
        while (keys.hasNext()) {
            val k = keys.next()
            out[k] = jsonValueToAny(obj.get(k))
        }
        return out
    }

    private fun jsonValueToAny(v: Any?): Any? = when (v) {
        null, JSONObject.NULL -> null
        is JSONObject -> jsonObjectToMap(v)
        is JSONArray -> {
            val list = ArrayList<Any?>()
            for (i in 0 until v.length()) list.add(jsonValueToAny(v.get(i)))
            list
        }
        else -> v
    }

    /** 任意 Map/List/标量 → JSON 文本;不可序列化时返回空串。 */
    fun toJsonText(value: Any?): String {
        return try {
            when (value) {
                null -> "null"
                is Map<*, *> -> anyToJsonObject(value).toString()
                is List<*> -> anyToJsonArray(value).toString()
                is String -> JSONObject.quote(value)
                else -> value.toString()
            }
        } catch (e: Throwable) {
            Logger.w("WeChatToolExt: toJsonText 失败: $e")
            ""
        }
    }

    private fun anyToJsonObject(map: Map<*, *>): JSONObject {
        val obj = JSONObject()
        for ((k, v) in map) {
            if (k == null) continue
            obj.put(k.toString(), anyToJsonValue(v))
        }
        return obj
    }

    private fun anyToJsonArray(list: List<*>): JSONArray {
        val arr = JSONArray()
        for (v in list) arr.put(anyToJsonValue(v))
        return arr
    }

    private fun anyToJsonValue(v: Any?): Any = when (v) {
        null -> JSONObject.NULL
        is Map<*, *> -> anyToJsonObject(v)
        is List<*> -> anyToJsonArray(v)
        is Number, is Boolean, is String -> v
        else -> v.toString()
    }

    // ---- 时间 / 杂项 ----

    /** 毫秒时间戳按 pattern(SimpleDateFormat)格式化;pattern 非法时退默认格式。 */
    fun formatTime(millis: Long, pattern: String): String {
        return try {
            SimpleDateFormat(pattern, Locale.getDefault()).format(Date(millis))
        } catch (e: Throwable) {
            try {
                SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.getDefault()).format(Date(millis))
            } catch (e2: Throwable) {
                Logger.w("WeChatToolExt: formatTime 失败: $e2")
                ""
            }
        }
    }

    fun randomUUID(): String = UUID.randomUUID().toString()

    fun currentTimeMillis(): Long = System.currentTimeMillis()
}
