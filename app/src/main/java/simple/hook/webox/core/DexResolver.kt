package simple.hook.webox.core

import org.luckypray.dexkit.DexKitBridge
import org.luckypray.dexkit.query.matchers.ClassMatcher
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
 * - 解析结果全部经 [DexCache] 缓存到宿主自己的 SharedPreferences:键是
 *   「查询种类 + 定位签名」(签名含该查询的全部参数,参数一变自动失效),
 *   全局再有一道宿主指纹门(versionName+versionCode+APK 路径/大小/mtime+
 *   lastUpdateTime),宿主升级或同版本换包后整表失效、重新全量定位——
 *   即 WeKit DexCacheManager 的版本门 + method-hash 模型在 WeBox 的等价
 *   实现,细节见 DexCache 类注释。命中缓存时类名直接返回、方法/构造器
 *   反射重建、MethodData/ClassData 按描述符经 bridge 重取,不再全量扫描。
 */
class DexResolver private constructor(private val bridge: DexKitBridge) {

    companion object {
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
         * 框架在 zygote 阶段直给的模块 APK 路径,由 HookEntry.initZygote
         * 写入(移植 WeKit Xp51HookEntry 的 modulePath 静态字段做法)。
         * 这是唯一不经推断的权威来源,作 [moduleApkPath] 的第一级。
         */
        @Volatile
        @JvmStatic
        var frameworkModulePath: String? = null

        /**
         * 取模块 APK 路径(在宿主进程内调用,不能只依赖 PackageManager):
         *
         * 历史教训:v12 为隐藏桌面图标删掉 MainActivity 唯一的 intent-filter
         * 后,包可见性规则下模块包对微信进程不可见,getApplicationInfo(模块
         * 包名)抛 NameNotFoundException。v14 第一轮四级兜底真机全灭:
         * codeSource 两级为 null(LSPosed 内存加载不设 codeSource)、PM 仍
         * NameNotFoundException(MAIN+DEFAULT 不足以恢复可见性,v11 时代靠
         * 的是 MAIN+LAUNCHER)、classLoader.toString 解析无果。
         *
         * 第二轮五级兜底(按可靠性排序):
         * 1. **框架直给**:HookEntry.initZygote 存下的 StartupParam.modulePath
         *    (WeKit 同款路线,它据此 System.load 已安装目录的 libdexkit.so,
         *    在同类 LSPosed 环境真机可用);
         * 2. **「/data/app」文件系统直扫**:安装布局固定为
         *    /data/app/<pkg>-<rand>/base.apk 或
         *    /data/app/~~<rand>/<pkg>-<rand>/base.apk,目录名含模块包名即
         *    命中;微信进程对 /data/app 通常可读,不依赖任何框架 API;
         * 3. **pathList 反射**:BaseDexClassLoader.pathList → dexElements →
         *    Element 的 file(旧)/path(新)字段,挑含模块包名者,次选以
         *    .apk 结尾且存在者(模块 classLoader 的条目只可能是模块 APK;
         *    内存加载时字段为 null,本级落空属正常);
         * 4. **codeSource 两级**(DexResolver 自身类 + HookEntry 类):其他
         *    框架/环境下可能有效,保留;
         * 5. **PackageManager** 垫底(NameNotFoundException 吃掉)。
         * 每级未命中打 W 日志,命中打 I 日志注明来源。
         */
        @JvmStatic
        fun moduleApkPath(): String? {
            frameworkModulePath?.takeIf { File(it).isFile }?.let {
                Logger.i("DexResolver: 模块 APK 路径来源=framework(initZygote): $it")
                return it
            }
            Logger.w("DexResolver: 模块 APK 路径第 1 级(框架直给 modulePath)未命中")

            scanDataApp()?.let {
                Logger.i("DexResolver: 模块 APK 路径来源=/data/app 直扫: $it")
                return it
            }
            Logger.w("DexResolver: 模块 APK 路径第 2 级(/data/app 直扫)未命中")

            pathListApkPath()?.let {
                Logger.i("DexResolver: 模块 APK 路径来源=pathList 反射: $it")
                return it
            }
            Logger.w("DexResolver: 模块 APK 路径第 3 级(pathList 反射)未命中")

            codeSourcePath(DexResolver::class.java)?.let {
                Logger.i("DexResolver: 模块 APK 路径来源=codeSource(DexResolver): $it")
                return it
            }
            runCatching { Class.forName("simple.hook.webox.HookEntry") }
                .getOrNull()
                ?.let { codeSourcePath(it) }
                ?.let {
                    Logger.i("DexResolver: 模块 APK 路径来源=codeSource(HookEntry): $it")
                    return it
                }
            Logger.w("DexResolver: 模块 APK 路径第 4 级(codeSource)未命中")

            val pmPath = runCatching {
                hostApp()?.packageManager
                    ?.getApplicationInfo(Prefs.MODULE_PKG, 0)?.sourceDir
            }.onFailure {
                Logger.w("DexResolver: 模块 APK 路径第 5 级(PackageManager)失败: $it")
            }.getOrNull()?.takeIf { File(it).isFile }
            if (pmPath != null) {
                Logger.i("DexResolver: 模块 APK 路径来源=PackageManager: $pmPath")
                return pmPath
            }
            Logger.w("DexResolver: 模块 APK 路径五级兜底全部未命中")
            return null
        }

        /**
         * /data/app 直扫:递归两层找目录名含模块包名的安装目录,取其
         * base.apk(须存在且可读)。命中即返回绝对路径。
         */
        private fun scanDataApp(): String? = runCatching {
            val top = File("/data/app").listFiles()?.filter { it.isDirectory }
                ?: return@runCatching null
            var hit: String? = null
            // 布局一:/data/app/<pkg>-<rand>/base.apk
            for (dir in top) {
                if (dir.name.contains(Prefs.MODULE_PKG)) {
                    val apk = File(dir, "base.apk")
                    if (apk.isFile && apk.canRead()) {
                        hit = apk.absolutePath
                        break
                    }
                }
            }
            // 布局二:/data/app/~~<rand>/<pkg>-<rand>/base.apk
            if (hit == null) {
                for (dir in top) {
                    val subs = dir.listFiles()?.filter { it.isDirectory } ?: continue
                    for (sub in subs) {
                        if (sub.name.contains(Prefs.MODULE_PKG)) {
                            val apk = File(sub, "base.apk")
                            if (apk.isFile && apk.canRead()) {
                                hit = apk.absolutePath
                                break
                            }
                        }
                    }
                    if (hit != null) break
                }
            }
            hit
        }.getOrNull()

        /** 沿类层次找字段(含父类),找不到返回 null。 */
        private fun findFieldUp(cls: Class<*>, name: String): java.lang.reflect.Field? {
            var c: Class<*>? = cls
            while (true) {
                val cur = c ?: break
                runCatching { return cur.getDeclaredField(name) }
                c = cur.superclass
            }
            return null
        }

        /** 读一个 classLoader 的 pathList 字段值(无此字段/读失败返回 null)。 */
        private fun readPathList(loader: ClassLoader): Any? = runCatching {
            val f = findFieldUp(loader.javaClass, "pathList") ?: return@runCatching null
            f.isAccessible = true
            f.get(loader)
        }.getOrNull()

        /**
         * pathList 反射取模块 APK:从模块 classLoader 沿父链找 pathList
         * 字段,读 dexElements 数组,逐个取 Element 的 file(旧版)或
         * path(Android 13+)字段。替代旧的 classLoader.toString 正则解析。
         */
        private fun pathListApkPath(): String? = runCatching {
            var cl: ClassLoader? = DexResolver::class.java.classLoader
                ?: return@runCatching null
            var pathList: Any? = null
            while (cl != null && pathList == null) {
                val curCl: ClassLoader = cl
                pathList = readPathList(curCl)
                if (pathList == null) cl = curCl.parent
            }
            val pl = pathList ?: return@runCatching null
            val elementsField = findFieldUp(pl.javaClass, "dexElements")
                ?: return@runCatching null
            elementsField.isAccessible = true
            val elements = elementsField.get(pl) as? Array<*> ?: return@runCatching null
            val paths = elements.mapNotNull { el ->
                if (el == null) return@mapNotNull null
                val f = findFieldUp(el.javaClass, "file")
                    ?: findFieldUp(el.javaClass, "path")
                    ?: return@mapNotNull null
                f.isAccessible = true
                (f.get(el) as? File)?.absolutePath
            }
            paths.firstOrNull { it.contains(Prefs.MODULE_PKG) && File(it).isFile }
                ?: paths.firstOrNull { it.endsWith(".apk") && File(it).isFile }
        }.getOrNull()

        /** 类的 codeSource 位置路径(要求是已存在的文件,否则视为未命中)。 */
        private fun codeSourcePath(cls: Class<*>): String? = runCatching {
            val loc = cls.protectionDomain?.codeSource?.location ?: return null
            val path = runCatching { File(loc.toURI()).absolutePath }
                .getOrElse { loc.path.orEmpty() }
            path.takeIf { it.isNotEmpty() && File(it).isFile }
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

        // ---- 结果缓存:统一走 DexCache(宿主指纹门 + 定位签名键) ----

        fun cacheGet(kind: String, signature: String): String? =
            DexCache.get(kind, signature)

        fun cachePut(kind: String, signature: String, value: String) =
            DexCache.put(kind, signature, value)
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
        // 签名含全部查询参数(含包范围):任一参数不同就是另一条定位,
        // 不能共用缓存条目(旧版签名漏了 onlyPackages,有串扰风险)。
        val signature = "cls3|" + (onlyPackages?.joinToString(",") ?: "") + "|" +
            strings.sorted().joinToString(",") + "|" +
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
     * 自定义 ClassMatcher 定位:结构条件超出 [findClassNames] 参数面
     * (父类特征串 / 接口名前缀 / 类内构造器形态)的目标用 —— 现代设置
     * 框架的 SettingItemClassesProvider / BaseSettingItem 即属此类,
     * matcher 块按 WeKit WeSettingsInjector 的 dexClass 查询原文写
     * (见 core/ModernSettingsEntry)。[signature] 由调用方给唯一串,
     * 走与 findClassNames 相同的宿主 prefs 缓存(命中直接返回类名表)。
     */
    fun findClassNamesCustom(
        signature: String,
        matcherBlock: ClassMatcher.() -> Unit
    ): List<String> {
        cacheGet("cls", signature)?.let {
            return it.split("\n").filter { s -> s.isNotEmpty() }
        }
        val result = runCatching {
            bridge.findClass { matcher(matcherBlock) }
                .mapNotNull { runCatching { it.name }.getOrNull() }
        }.getOrElse { emptyList() }
        if (result.isNotEmpty()) cachePut("cls", signature, result.joinToString("\n"))
        return result
    }

    /**
     * 按「字段类型组合」找类(WeKit WeHomeScreenPopupMenuApi 的 classMenuItemData /
     * classMenuItemWrapper 定位方式):目标类须为 [fieldTypeNames] 中每个类型各
     * 至少声明一个字段(类型名用描述符名,如 "java.lang.String" / "int" /
     * "boolean");[fieldCount] 非空时再限定字段总数;[methodEqStrings] 非空时
     * 要求类内某方法使用这些等值串。ClassMatcher.addFieldForType / fieldCount
     * 已按 DexKit 2.2.0 AAR 的 javap 输出核对存在。
     */
    fun findClassNamesByFieldTypes(
        onlyPackages: List<String>? = null,
        fieldTypeNames: List<String>,
        fieldCount: Int? = null,
        methodEqStrings: Set<String>? = null
    ): List<String> {
        val signature = "clsf|" + (onlyPackages?.joinToString(",") ?: "") + "|" +
            fieldTypeNames.joinToString(",") + "|" + (fieldCount ?: "") + "|" +
            (methodEqStrings?.sorted()?.joinToString(",") ?: "")
        cacheGet("cls", signature)?.let { return it.split("\n").filter { s -> s.isNotEmpty() } }
        val result = runCatching {
            bridge.findClass {
                if (onlyPackages != null) searchPackages(onlyPackages)
                matcher {
                    fieldTypeNames.forEach { addFieldForType(it) }
                    if (fieldCount != null) fieldCount(fieldCount)
                    if (!methodEqStrings.isNullOrEmpty()) {
                        methods {
                            add {
                                usingEqStrings(methodEqStrings)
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
        // 签名含全部 matcher 参数与反射过滤参数:旧版只含特征串,同串不同
        // 过滤(name/paramCount/参数类型/返回类型/包范围)的两次调用会串扰
        // 到同一条缓存(第二条会拿到第一条过滤后的首个方法),一并修正。
        val signature = "mtd3|" + (declaredClassName ?: "*") + "|" +
            (onlyPackages?.joinToString(",") ?: "") + "|" +
            strings.sorted().joinToString(",") +
            "|" + (eqStrings?.sorted()?.joinToString(",") ?: "") +
            "|" + (usingNumbers?.sorted()?.joinToString(",") ?: "") +
            "|" + (name ?: "") + "|" + (paramCount ?: "") +
            "|" + (paramTypeNames?.joinToString(",") ?: "") +
            "|" + (returnTypeName ?: "")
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
     * 走结果缓存:存 MethodData.descriptor 列表,命中后经
     * bridge.getMethodData(描述符) 逐条重取(索引查询,非全量扫描);
     * 任一条重取失败整条作废、回退扫描。
     */
    fun findMethodDataList(
        strings: Set<String> = emptySet(),
        onlyPackages: List<String>? = null,
        declaredClassName: String? = null,
        eqStrings: Set<String>? = null,
        usingNumbers: Set<Int>? = null,
        returnTypeName: String? = null
    ): List<MethodData> {
        val signature = "mdata1|" + (declaredClassName ?: "*") + "|" +
            (onlyPackages?.joinToString(",") ?: "") + "|" +
            strings.sorted().joinToString(",") +
            "|" + (eqStrings?.sorted()?.joinToString(",") ?: "") +
            "|" + (usingNumbers?.sorted()?.joinToString(",") ?: "") +
            "|" + (returnTypeName ?: "")
        cacheGet("mdata", signature)?.let { cached ->
            val descriptors = cached.split("\n").filter { s -> s.isNotEmpty() }
            if (descriptors.isNotEmpty()) {
                val rebuilt = descriptors.map { desc ->
                    runCatching { bridge.getMethodData(desc) }.getOrNull()
                }
                if (rebuilt.all { it != null }) {
                    return rebuilt.filterNotNull()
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
            }
        }.getOrElse { emptyList() }
        val filtered = found.filter { md ->
            returnTypeName == null || md.returnTypeName == returnTypeName
        }
        if (filtered.isNotEmpty()) {
            cachePut("mdata", signature, filtered.joinToString("\n") { it.descriptor })
        }
        return filtered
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
        // 走结果缓存:存类名列表,命中后经 bridge.getClassData(类名) 逐条
        // 重取(索引查询,非全量扫描);任一条重取失败整条作废、回退扫描。
        val signature = "cdata1|" + (classNameEq ?: "") + "|" +
            (onlyPackages?.joinToString(",") ?: "") + "|" +
            strings.sorted().joinToString(",") +
            "|" + (eqStrings?.sorted()?.joinToString(",") ?: "")
        cacheGet("cdata", signature)?.let { cached ->
            val names = cached.split("\n").filter { s -> s.isNotEmpty() }
            if (names.isNotEmpty()) {
                val rebuilt = names.map { name ->
                    runCatching { bridge.getClassData(name) }.getOrNull()
                }
                if (rebuilt.all { it != null }) {
                    return rebuilt.filterNotNull()
                }
            }
        }
        val result = runCatching {
            bridge.findClass {
                if (onlyPackages != null) searchPackages(onlyPackages)
                matcher {
                    if (classNameEq != null) className = classNameEq
                    if (strings.isNotEmpty()) usingStrings(strings)
                    if (!eqStrings.isNullOrEmpty()) usingEqStrings(eqStrings)
                }
            }
        }.getOrElse { emptyList() }
        if (result.isNotEmpty()) {
            cachePut("cdata", signature, result.joinToString("\n") { it.name })
        }
        return result
    }

    /**
     * 按参数个数找全部构造器(`<init>`)的 [MethodData](不实例化):供只有结构
     * 特征、没有可用特征串的目标做候选枚举 —— 如 ImportMultiVideo 在新版里
     * 特征串失配时,按 (Context, List, ?, String, int, ?, Boolean) 的构造器
     * 形态在候选里挑(见 Targets)。调用方用 MethodData 的 paramTypeNames /
     * declaredClassName 自行过滤。走结果缓存(同 findMethodDataList 的
     * 描述符重取路线)。
     */
    fun findInitMethodData(paramCount: Int): List<MethodData> {
        val signature = "init1|$paramCount"
        cacheGet("mdata", signature)?.let { cached ->
            val descriptors = cached.split("\n").filter { s -> s.isNotEmpty() }
            if (descriptors.isNotEmpty()) {
                val rebuilt = descriptors.map { desc ->
                    runCatching { bridge.getMethodData(desc) }.getOrNull()
                }
                if (rebuilt.all { it != null }) {
                    return rebuilt.filterNotNull()
                }
            }
        }
        val result = runCatching {
            bridge.findMethod {
                matcher {
                    name("<init>")
                    paramCount(paramCount)
                }
            }
        }.getOrElse { emptyList() }
        if (result.isNotEmpty()) {
            cachePut("mdata", signature, result.joinToString("\n") { it.descriptor })
        }
        return result
    }

    /**
     * 按「类内存在指定签名的方法」找类(纯结构定位,无可用特征串时使用):
     * 目标类在 [onlyPackages] 内,且存在一个方法满足参数类型表 / 返回类型
     * (及可选的 public static 要求)。供 WeKit classPathUtil 这类只有方法
     * 形态特征、没有稳定特征串的目标使用。新 DSL 用法(MethodMatcher 的
     * paramTypes(Collection) / returnType(String) / modifiers(int))已用
     * javap 对真 DexKit 2.2.0 AAR 的 classes.jar 核过签名。候选可能不止
     * 一个,取第一个返回,调用方在日志里留痕;结果(单个类名)走结果缓存。
     */
    fun findClassNameByMethodShape(
        onlyPackages: List<String>,
        paramTypeNames: List<String>,
        returnTypeName: String,
        staticRequired: Boolean = false
    ): String? {
        val signature = "clss1|" + onlyPackages.joinToString(",") + "|" +
            paramTypeNames.joinToString(",") + "|" + returnTypeName + "|" + staticRequired
        cacheGet("cls", signature)?.let { return it }
        val result = runCatching {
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
        if (result != null) cachePut("cls", signature, result)
        return result
    }

    /**
     * 纯按参数类型表找方法(无特征串可用时):供 WeKit methodShareFile 这类
     * 「只有签名、没有稳定字符串锚点」的目标使用 —— WeKit 的 dexMethod 匹配器
     * 也只有 paramTypes 一项。DexKit 2.2.0 的 MethodMatcher.paramTypes(
     * Collection<String>) 已用 javap 对真 AAR 核过签名。命中可能不止一个,
     * 调用方按静态/声明类等结构条件再挑。走结果缓存:存过滤后的方法表
     * (声明类|方法名|参数类型,同 findMethods 的值格式),命中后逐条反射
     * 重建,条数对不上整条作废、回退扫描。
     */
    fun findMethodsByParamTypes(
        classLoader: ClassLoader,
        paramTypeNames: List<String>,
        returnTypeName: String? = null
    ): List<Method> {
        val signature = "mtdp1|" + paramTypeNames.joinToString(",") +
            "|" + (returnTypeName ?: "")
        cacheGet("mtd", signature)?.let { cached ->
            val lines = cached.split("\n").filter { s -> s.isNotEmpty() }
            if (lines.isNotEmpty()) {
                val rebuilt = lines.map { line ->
                    val parts = line.split("|")
                    if (parts.size < 3) null else runCatching {
                        val cls = classLoader.loadClass(parts[0])
                        cls.declaredMethods.firstOrNull {
                            it.name == parts[1] &&
                                it.parameterTypes.joinToString(",") { t -> t.name } == parts[2]
                        }
                    }.getOrNull()
                }
                if (rebuilt.all { it != null }) {
                    return rebuilt.filterNotNull().onEach { it.isAccessible = true }
                }
            }
        }
        val found = runCatching {
            bridge.findMethod {
                matcher {
                    paramTypes(paramTypeNames)
                }
            }.mapNotNull { md -> runCatching { md.getMethodInstance(classLoader) }.getOrNull() }
        }.getOrElse { emptyList() }
        val filtered = found.filter { m ->
            returnTypeName == null || m.returnType.name == returnTypeName
        }
        if (filtered.isNotEmpty()) {
            cachePut(
                "mtd", signature,
                filtered.joinToString("\n") { m ->
                    m.declaringClass.name + "|" + m.name + "|" +
                        m.parameterTypes.joinToString(",") { it.name }
                }
            )
        }
        return filtered.onEach { it.isAccessible = true }
    }

    /**
     * 按特征字符串找构造器并实例化,再用反射过滤参数签名。
     * 走结果缓存:存过滤后的构造器表(声明类|参数类型),命中后按参数
     * 类型在声明类里逐条反射重建(同类构造器靠参数类型唯一区分);
     * 一条都重建不出来才回退扫描。
     */
    fun findConstructors(
        classLoader: ClassLoader,
        declaredClassName: String,
        strings: Set<String>,
        paramCount: Int? = null,
        paramTypeNames: List<String>? = null,
        eqStrings: Set<String>? = null
    ): List<Constructor<*>> {
        val signature = "ctor1|" + declaredClassName + "|" +
            strings.sorted().joinToString(",") +
            "|" + (eqStrings?.sorted()?.joinToString(",") ?: "") +
            "|" + (paramCount ?: "") +
            "|" + (paramTypeNames?.joinToString(",") ?: "")
        cacheGet("ctor", signature)?.let { cached ->
            val lines = cached.split("\n").filter { s -> s.isNotEmpty() }
            val rebuilt = lines.mapNotNull { line ->
                val parts = line.split("|")
                if (parts.size < 2) null else runCatching {
                    val cls = classLoader.loadClass(parts[0])
                    cls.declaredConstructors.firstOrNull {
                        it.parameterTypes.joinToString(",") { t -> t.name } == parts[1]
                    }
                }.getOrNull()
            }
            if (rebuilt.isNotEmpty()) {
                return rebuilt.onEach { it.isAccessible = true }
            }
        }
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
        val filtered = found.filter { c ->
            (paramCount == null || c.parameterCount == paramCount) &&
                (paramTypeNames == null || c.parameterTypes.map { it.name } == paramTypeNames)
        }
        if (filtered.isNotEmpty()) {
            cachePut(
                "ctor", signature,
                filtered.joinToString("\n") { c ->
                    c.declaringClass.name + "|" +
                        c.parameterTypes.joinToString(",") { it.name }
                }
            )
        }
        return filtered.onEach { it.isAccessible = true }
    }
}
