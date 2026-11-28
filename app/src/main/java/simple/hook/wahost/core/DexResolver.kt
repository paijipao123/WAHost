package simple.hook.wahost.core

import org.luckypray.dexkit.DexKitBridge
import org.luckypray.dexkit.result.ClassData
import org.luckypray.dexkit.result.MethodData
import java.io.File
import java.lang.reflect.Constructor
import java.lang.reflect.Method
import java.lang.reflect.Modifier
import java.util.concurrent.atomic.AtomicBoolean
import java.util.zip.ZipFile

/**
 * DexKit 定位服务(参考 Ujhhgtg/WeKit 的 IResolveDex / DexCacheManager 思路,独立实现):
 *
 * 多版本策略(目标:微信 8.0.76–8.0.80,主测 8.0.80):
 * - 不硬编码微信混淆类名,全部目标用「特征字符串 + 结构特征」在宿主 dex 中检索:
 *   特征串取 WeKit 使用的等值串(usingEqStrings,日志 TAG、协议串等跨小版本稳定),
 *   再叠加软件包范围、参数个数/参数类型/返回类型等结构条件收窄,避免单一字符串
 *   在新版里多命中或被改名后整体失效;
 * - 同一目标给多条候选路径(见 Targets),任一命中即用,全灭才降级;
 * - 定位串来源以 WeKit 最新代码为准。注意 WeKit 自己的 dex-test 兼容门只到
 *   8.0.65–8.0.78(见 WeKit AGENTS.md「Desktop DexKit Validation」),8.0.79/8.0.80
 *   超出其验证范围,本项目的 8.0.80 定位属按其最新实现外推,未经真机验证;
 * - 用宿主 APK 的 sourceDir 建桥(只用 classLoader 建桥会漏扫主 APK dex);
 * - 解析结果按「宿主 versionName+versionCode + 查询签名」缓存到宿主自己的
 *   SharedPreferences,下次启动直接命中缓存,不再全量扫描(同 WeKit 的
 *   method-hash 缓存理念,简化为字符串键);宿主升级后缓存自动失效、重新全量定位。
 */
class DexResolver private constructor(private val bridge: DexKitBridge) {

    companion object {
        private const val CACHE_PREFS = "wahost_dex_cache"
        private val nativeLoaded = AtomicBoolean(false)

        /** 加载 libdexkit.so:先试系统路径,失败则从模块 APK 提取到宿主 cacheDir。 */
        @JvmStatic
        fun loadNativeLibrary(): Boolean {
            if (nativeLoaded.get()) return true
            try {
                System.loadLibrary("dexkit")
                nativeLoaded.set(true)
                return true
            } catch (_: Throwable) {
            }
            return runCatching {
                val app = hostApp() ?: return false
                val apkPath = moduleApkPath() ?: return false
                val abi = android.os.Build.SUPPORTED_ABIS.firstOrNull() ?: return false
                val outFile = File(app.cacheDir, "libdexkit.so")
                ZipFile(apkPath).use { zip ->
                    val entry = zip.getEntry("lib/$abi/libdexkit.so") ?: return false
                    zip.getInputStream(entry).use { input ->
                        outFile.outputStream().use { output -> input.copyTo(output) }
                    }
                }
                outFile.setExecutable(true)
                System.load(outFile.absolutePath)
                nativeLoaded.set(true)
                Logger.i("DexResolver: 已从模块 APK 提取并加载 libdexkit.so")
                true
            }.getOrElse {
                Logger.w("DexResolver: 加载 libdexkit.so 失败: $it")
                false
            }
        }

        /**
         * 取模块 APK 路径(在宿主进程内调用,不能只依赖 PackageManager):
         *
         * v12 为隐藏桌面图标删掉 MainActivity 唯一的 intent-filter 后,
         * Android 11+ 包可见性规则下模块包对微信进程不可见,
         * getApplicationInfo(模块包名) 抛 NameNotFoundException,曾导致
         * libdexkit.so 加载失败、DexKit 定位全灭(v12/v13 真机实锤)。
         * 清单已加回 MAIN+DEFAULT intent-filter 恢复可见性(PM 路线复活),
         * 这里再做四级兜底,前两级完全不经 PM:
         * 1. 模块自身类(DexResolver)的 codeSource —— 模块类由 Xposed 的
         *    模块 classLoader 从模块 APK 加载,其 codeSource 位置即 APK;
         * 2. Xposed 入口类(HookEntry)的 codeSource(按类名反射取,避免
         *    core 反向 import 入口类成环;与 1 同源不同类,防单个为 null);
         * 3. 原 PackageManager 路线(NameNotFoundException 吃掉继续走);
         * 4. 模块 classLoader 的 DexPathList 描述里挑含模块包名的条目。
         * 每级未命中打 W 日志,命中打 I 日志注明来源。
         */
        @JvmStatic
        fun moduleApkPath(): String? {
            codeSourcePath(DexResolver::class.java)?.let {
                Logger.i("DexResolver: 模块 APK 路径来源=codeSource(DexResolver): $it")
                return it
            }
            Logger.w("DexResolver: 模块 APK 路径第 1 级(DexResolver codeSource)未命中")

            runCatching { Class.forName("simple.hook.wahost.HookEntry") }
                .getOrNull()
                ?.let { codeSourcePath(it) }
                ?.let {
                    Logger.i("DexResolver: 模块 APK 路径来源=codeSource(HookEntry): $it")
                    return it
                }
            Logger.w("DexResolver: 模块 APK 路径第 2 级(HookEntry codeSource)未命中")

            val pmPath = runCatching {
                hostApp()?.packageManager
                    ?.getApplicationInfo(Prefs.MODULE_PKG, 0)?.sourceDir
            }.onFailure {
                Logger.w("DexResolver: 模块 APK 路径第 3 级(PackageManager)失败: $it")
            }.getOrNull()?.takeIf { File(it).isFile }
            if (pmPath != null) {
                Logger.i("DexResolver: 模块 APK 路径来源=PackageManager: $pmPath")
                return pmPath
            }
            Logger.w("DexResolver: 模块 APK 路径第 3 级(PackageManager)未命中")

            classLoaderDexPath()?.let {
                Logger.i("DexResolver: 模块 APK 路径来源=classLoader(dexPath): $it")
                return it
            }
            Logger.w("DexResolver: 模块 APK 路径四级兜底全部未命中")
            return null
        }

        /** 类的 codeSource 位置路径(要求是已存在的文件,否则视为未命中)。 */
        private fun codeSourcePath(cls: Class<*>): String? = runCatching {
            val loc = cls.protectionDomain?.codeSource?.location ?: return null
            val path = runCatching { File(loc.toURI()).absolutePath }
                .getOrElse { loc.path.orEmpty() }
            path.takeIf { it.isNotEmpty() && File(it).isFile }
        }.getOrNull()

        /**
         * 从模块 classLoader 的描述里挑模块 APK:BaseDexClassLoader.toString
         * 含 DexPathList 全部条目,形如 zip file "/data/app/~~xx/
         * simple.hook.wahost-yy==/base.apk",取引号内含模块包名且存在者。
         */
        private fun classLoaderDexPath(): String? = runCatching {
            val desc = DexResolver::class.java.classLoader?.toString() ?: return null
            Regex("\"([^\"]+)\"").findAll(desc)
                .map { it.groupValues[1] }
                .firstOrNull { it.contains(Prefs.MODULE_PKG) && File(it).isFile }
        }.getOrNull()

        fun hostApp(): android.app.Application? = runCatching {
            Class.forName("android.app.ActivityThread")
                .getMethod("currentApplication").invoke(null) as? android.app.Application
        }.getOrNull()

        /** 创建解析器(主进程、Application 就绪后调用)。失败返回 null,调用方应降级。 */
        @JvmStatic
        fun create(): DexResolver? {
            if (!loadNativeLibrary()) return null
            val hostApk = runCatching { hostApp()?.applicationInfo?.sourceDir }.getOrNull()
            return runCatching {
                if (hostApk != null) DexResolver(DexKitBridge.create(hostApk))
                else DexResolver(DexKitBridge.create(hostApp()!!.classLoader, true))
            }.getOrElse {
                Logger.w("DexResolver: 创建 DexKitBridge 失败: $it")
                null
            }
        }

        // ---- 结果缓存(宿主 prefs) ----

        private fun cacheKey(kind: String, signature: String): String {
            // 按宿主版本隔离缓存:versionName(如 8.0.80)+ versionCode 双键,
            // 同一 versionCode 的灰度包若改了代码也不会误用旧定位结果。
            val ver = runCatching {
                val app = hostApp()
                val pi = app?.packageManager?.getPackageInfo("com.tencent.mm", 0)
                "${pi?.versionName ?: "?"}#${pi?.versionCode ?: 0}"
            }.getOrNull() ?: "?"
            return "$kind:$ver:$signature"
        }

        fun cacheGet(kind: String, signature: String): String? = runCatching {
            hostApp()?.getSharedPreferences(CACHE_PREFS, android.content.Context.MODE_PRIVATE)
                ?.getString(cacheKey(kind, signature), null)
        }.getOrNull()

        fun cachePut(kind: String, signature: String, value: String) {
            runCatching {
                hostApp()?.getSharedPreferences(CACHE_PREFS, android.content.Context.MODE_PRIVATE)
                    ?.edit()?.putString(cacheKey(kind, signature), value)?.apply()
            }
        }
    }

    fun close() {
        runCatching { bridge.close() }
    }

    // ---- 查询 ----

    /**
     * 按特征字符串找类。
     * @param strings 类内任意位置使用的字符串(包含匹配,全部命中)
     * @param eqStrings 等值匹配的字符串(WeKit 定位串多为等值串,精度更高,优先用它)
     * @param methodStrings 若非空,要求类内某方法使用这些字符串(包含匹配)
     * @param methodEqStrings 若非空,要求类内某方法使用这些等值字符串
     * @param methodParamCount 配合 methodStrings/methodEqStrings 限定该方法参数个数
     */
    fun findClassNames(
        strings: Set<String>,
        onlyPackages: List<String>? = null,
        eqStrings: Set<String>? = null,
        methodStrings: Set<String>? = null,
        methodEqStrings: Set<String>? = null,
        methodParamCount: Int? = null
    ): List<String> {
        val signature = "cls2|" + strings.sorted().joinToString(",") + "|" +
            (eqStrings?.sorted()?.joinToString(",") ?: "") + "|" +
            (methodStrings?.sorted()?.joinToString(",") ?: "") + "|" +
            (methodEqStrings?.sorted()?.joinToString(",") ?: "") + "|" + (methodParamCount ?: "")
        cacheGet("cls", signature)?.let { return it.split("\n").filter { s -> s.isNotEmpty() } }
        val result = runCatching {
            bridge.findClass {
                if (onlyPackages != null) searchPackages(onlyPackages)
                matcher {
                    if (strings.isNotEmpty()) usingStrings(strings)
                    if (!eqStrings.isNullOrEmpty()) usingEqStrings(eqStrings)
                    if (methodStrings != null || methodEqStrings != null) {
                        methods {
                            add {
                                if (methodStrings != null) usingStrings(methodStrings)
                                if (!methodEqStrings.isNullOrEmpty()) usingEqStrings(methodEqStrings)
                                if (methodParamCount != null) paramCount(methodParamCount)
                            }
                        }
                    }
                }
            }.mapNotNull { runCatching { it.name }.getOrNull() }
        }.getOrElse { emptyList() }
        if (result.isNotEmpty()) cachePut("cls", signature, result.joinToString("\n"))
        return result
    }

    fun findClassName(
        strings: Set<String>,
        onlyPackages: List<String>? = null,
        eqStrings: Set<String>? = null,
        methodStrings: Set<String>? = null,
        methodEqStrings: Set<String>? = null,
        methodParamCount: Int? = null
    ): String? = findClassNames(strings, onlyPackages, eqStrings, methodStrings, methodEqStrings, methodParamCount).firstOrNull()

    /**
     * 按「方法返回类型类的特征串」找类(WeKit WeServiceApi.classStorageFeatureService
     * 的定位方式):目标类在 [onlyPackages] 内,且对 [methodReturnEqStrings] 的每一组
     * 等值串,都存在一个方法,其返回类型(类)使用了该组全部等值串。DexKit 的
     * ClassMatcher.addMethod + MethodMatcher.returnType(ClassMatcher) 原生支持
     * 这种嵌套匹配(DexKit 2.2.0 已核对)。
     */
    fun findClassNamesByMethodReturnTypeStrings(
        onlyPackages: List<String>,
        methodReturnEqStrings: List<Set<String>>
    ): List<String> {
        val signature = "clsrt|" + onlyPackages.joinToString(",") + "|" +
            methodReturnEqStrings.joinToString(";") { it.sorted().joinToString(",") }
        cacheGet("cls", signature)?.let { return it.split("\n").filter { s -> s.isNotEmpty() } }
        val result = runCatching {
            bridge.findClass {
                searchPackages(onlyPackages)
                matcher {
                    methodReturnEqStrings.forEach { eq ->
                        addMethod {
                            returnType {
                                usingEqStrings(eq)
                            }
                        }
                    }
                }
            }.mapNotNull { runCatching { it.name }.getOrNull() }
        }.getOrElse { emptyList() }
        if (result.isNotEmpty()) cachePut("cls", signature, result.joinToString("\n"))
        return result
    }

    /**
     * 按特征字符串找方法并实例化,再用反射做精确过滤(name / paramCount / 参数类型名)。
     * matcher 层用 DexKit 2.2 的 usingStrings / usingEqStrings / usingNumbers + declaredClass;
     * 新版微信里同一特征串可能多命中,必须再靠结构条件(声明类、参数签名、返回类型)收窄,
     * 不要只凭字符串取第一个。
     * @param eqStrings 等值匹配字符串(WeKit 定位串多为等值串)
     * @param usingNumbers 方法内使用的数字常量(WeKit 用它区分同签名的入队方法,如 post 用 0)
     */
    fun findMethods(
        classLoader: ClassLoader,
        strings: Set<String>,
        onlyPackages: List<String>? = null,
        declaredClassName: String? = null,
        name: String? = null,
        paramCount: Int? = null,
        paramTypeNames: List<String>? = null,
        returnTypeName: String? = null,
        eqStrings: Set<String>? = null,
        usingNumbers: Set<Int>? = null
    ): List<Method> {
        val signature = "mtd2|" + (declaredClassName ?: "*") + "|" + strings.sorted().joinToString(",") +
            "|" + (eqStrings?.sorted()?.joinToString(",") ?: "") +
            "|" + (usingNumbers?.sorted()?.joinToString(",") ?: "")
        // 缓存:类名|方法名|参数类型(逗号分隔),命中后直接反射重建
        cacheGet("mtd", signature)?.let { cached ->
            val parts = cached.split("|")
            if (parts.size >= 3) {
                runCatching {
                    val cls = classLoader.loadClass(parts[0])
                    cls.declaredMethods.firstOrNull {
                        it.name == parts[1] &&
                            it.parameterTypes.joinToString(",") { t -> t.name } == parts[2]
                    }?.let { return listOf(it.apply { isAccessible = true }) }
                }
            }
        }
        val found = runCatching {
            bridge.findMethod {
                if (onlyPackages != null) searchPackages(onlyPackages)
                matcher {
                    if (declaredClassName != null) declaredClass(declaredClassName)
                    if (strings.isNotEmpty()) usingStrings(strings)
                    if (!eqStrings.isNullOrEmpty()) usingEqStrings(eqStrings)
                    if (!usingNumbers.isNullOrEmpty()) {
                        usingNumbers(*usingNumbers.map { it as Number }.toTypedArray())
                    }
                }
            }.mapNotNull { md -> runCatching { md.getMethodInstance(classLoader) }.getOrNull() }
        }.getOrElse { emptyList() }
        val filtered = found.filter { m ->
            (name == null || m.name == name) &&
                (paramCount == null || m.parameterCount == paramCount) &&
                (paramTypeNames == null ||
                    m.parameterTypes.map { it.name } == paramTypeNames) &&
                (returnTypeName == null || m.returnType.name == returnTypeName)
        }
        filtered.firstOrNull()?.let { m ->
            cachePut(
                "mtd", signature,
                m.declaringClass.name + "|" + m.name + "|" +
                    m.parameterTypes.joinToString(",") { it.name }
            )
        }
        return filtered.onEach { it.isAccessible = true }
    }

    /**
     * 找方法但返回 DexKit 的 [MethodData](不实例化反射方法):供需要方法元数据
     * (invokes / usingFields)的结构推导场景使用 —— 引用消息发送的 compose
     * 方法分析(见 Targets 的引用发送目标组)。结构过滤在 MethodData 字段上做
     * (returnTypeName / paramTypeNames / modifiers),与 findMethods 的口径一致。
     * 这类查询只在 resolveAll 里跑一次,不走结果缓存。
     */
    fun findMethodDataList(
        strings: Set<String> = emptySet(),
        onlyPackages: List<String>? = null,
        declaredClassName: String? = null,
        eqStrings: Set<String>? = null,
        usingNumbers: Set<Int>? = null,
        returnTypeName: String? = null
    ): List<MethodData> {
        val found = runCatching {
            bridge.findMethod {
                if (onlyPackages != null) searchPackages(onlyPackages)
                matcher {
                    if (declaredClassName != null) declaredClass(declaredClassName)
                    if (strings.isNotEmpty()) usingStrings(strings)
                    if (!eqStrings.isNullOrEmpty()) usingEqStrings(eqStrings)
                    if (!usingNumbers.isNullOrEmpty()) {
                        usingNumbers(*usingNumbers.map { it as Number }.toTypedArray())
                    }
                }
            }
        }.getOrElse { emptyList() }
        return found.filter { md ->
            returnTypeName == null || md.returnTypeName == returnTypeName
        }
    }

    /**
     * 找类但返回 DexKit 的 [ClassData]:供需要类元数据(方法表/字段表)的场景
     * 使用 —— 如在引用关系存储类的方法表里按签名+字段使用特征挑插入方法。
     * @param classNameEq 类全名精确匹配(未混淆的固定类名,如 msgquote 模型类)
     */
    fun findClassDataList(
        strings: Set<String> = emptySet(),
        onlyPackages: List<String>? = null,
        eqStrings: Set<String>? = null,
        classNameEq: String? = null
    ): List<ClassData> {
        return runCatching {
            bridge.findClass {
                if (onlyPackages != null) searchPackages(onlyPackages)
                matcher {
                    if (classNameEq != null) className = classNameEq
                    if (strings.isNotEmpty()) usingStrings(strings)
                    if (!eqStrings.isNullOrEmpty()) usingEqStrings(eqStrings)
                }
            }
        }.getOrElse { emptyList() }
    }

    /**
     * 按参数个数找全部构造器(`<init>`)的 [MethodData](不实例化):供只有结构
     * 特征、没有可用特征串的目标做候选枚举 —— 如 ImportMultiVideo 在新版里
     * 特征串失配时,按 (Context, List, ?, String, int, ?, Boolean) 的构造器
     * 形态在候选里挑(见 Targets)。调用方用 MethodData 的 paramTypeNames /
     * declaredClassName 自行过滤。这类查询不走结果缓存。
     */
    fun findInitMethodData(paramCount: Int): List<MethodData> {
        return runCatching {
            bridge.findMethod {
                matcher {
                    name("<init>")
                    paramCount(paramCount)
                }
            }
        }.getOrElse { emptyList() }
    }

    /**
     * 按「类内存在指定签名的方法」找类(纯结构定位,无可用特征串时使用):
     * 目标类在 [onlyPackages] 内,且存在一个方法满足参数类型表 / 返回类型
     * (及可选的 public static 要求)。供 WeKit classPathUtil 这类只有方法
     * 形态特征、没有稳定特征串的目标使用。新 DSL 用法(MethodMatcher 的
     * paramTypes(Collection) / returnType(String) / modifiers(int))已用
     * javap 对真 DexKit 2.2.0 AAR 的 classes.jar 核过签名。这类查询候选
     * 可能不止一个,不走结果缓存,取第一个返回,调用方在日志里留痕。
     */
    fun findClassNameByMethodShape(
        onlyPackages: List<String>,
        paramTypeNames: List<String>,
        returnTypeName: String,
        staticRequired: Boolean = false
    ): String? {
        return runCatching {
            bridge.findClass {
                searchPackages(onlyPackages)
                matcher {
                    methods {
                        add {
                            if (staticRequired) {
                                modifiers(Modifier.PUBLIC or Modifier.STATIC)
                            }
                            returnType(returnTypeName)
                            paramTypes(paramTypeNames)
                        }
                    }
                }
            }.firstOrNull()?.name
        }.getOrNull()
    }

    /**
     * 纯按参数类型表找方法(无特征串可用时):供 WeKit methodShareFile 这类
     * 「只有签名、没有稳定字符串锚点」的目标使用 —— WeKit 的 dexMethod 匹配器
     * 也只有 paramTypes 一项。DexKit 2.2.0 的 MethodMatcher.paramTypes(
     * Collection<String>) 已用 javap 对真 AAR 核过签名。命中可能不止一个,
     * 调用方按静态/声明类等结构条件再挑;不走结果缓存。
     */
    fun findMethodsByParamTypes(
        classLoader: ClassLoader,
        paramTypeNames: List<String>,
        returnTypeName: String? = null
    ): List<Method> {
        val found = runCatching {
            bridge.findMethod {
                matcher {
                    paramTypes(paramTypeNames)
                }
            }.mapNotNull { md -> runCatching { md.getMethodInstance(classLoader) }.getOrNull() }
        }.getOrElse { emptyList() }
        return found.filter { m ->
            returnTypeName == null || m.returnType.name == returnTypeName
        }.onEach { it.isAccessible = true }
    }

    /** 按特征字符串找构造器并实例化,再用反射过滤参数签名。 */
    fun findConstructors(
        classLoader: ClassLoader,
        declaredClassName: String,
        strings: Set<String>,
        paramCount: Int? = null,
        paramTypeNames: List<String>? = null,
        eqStrings: Set<String>? = null
    ): List<Constructor<*>> {
        // DexKit 2.2 没有 findConstructor:构造器就是名为 <init> 的 MethodData
        val found = runCatching {
            bridge.findMethod {
                matcher {
                    declaredClass(declaredClassName)
                    name("<init>")
                    if (strings.isNotEmpty()) usingStrings(strings)
                    if (!eqStrings.isNullOrEmpty()) usingEqStrings(eqStrings)
                    if (paramCount != null) paramCount(paramCount)
                }
            }.mapNotNull { md -> runCatching { md.getConstructorInstance(classLoader) }.getOrNull() }
        }.getOrElse { emptyList() }
        return found.filter { c ->
            (paramCount == null || c.parameterCount == paramCount) &&
                (paramTypeNames == null || c.parameterTypes.map { it.name } == paramTypeNames)
        }.onEach { it.isAccessible = true }
    }
}
