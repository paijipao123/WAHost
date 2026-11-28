package simple.hook.webox.plugin

import bsh.Interpreter
import simple.hook.webox.core.Logger
import simple.hook.webox.core.Prefs

/**
 * 生态魔改 BeanShell 方言 → 原版 BeanShell 2.0b6 源码预处理器。
 *
 * 既有生态的官方运行时支持 Java lambda、`${}` 字符串插值、`{...}` 集合字面量、
 * 方法引用 `::` 等语法糖,原版 bsh 2.0b6 解析不了。本类在插件源码
 * (main.java / loadJava / eval)交给 BeanShell 执行前做一遍保守转换:
 *
 * 1. `${expr}` 字符串插值 → 字符串拼接:`"a" + (expr) + "b"`;
 *    `$` 后不是 `{` 时不动;`\$` 按 生态语义还原为字面 `$`。
 * 2. lambda(0–4 参数、表达式体或块体、作为实参/赋值表达式出现)→
 *    生成脚本类 `class __WeboxLambda_<tag>_N implements <目标接口>`,
 *    原 lambda 处替换为 `new __WeboxLambda_<tag>_N(捕获实参...)`。
 *    目标接口按形态推断:
 *    - 若 lambda 是某个已知 Android 监听器 setter 的实参(setOnClickListener、
 *      setPositiveButton、setOnErrorListener 等,见 SAM_TABLE),生成实现该
 *      SAM 接口的脚本类 —— bsh 脚本类实现接口要求方法参数类型与接口
 *      **精确一致**(Object 参数只对泛型接口的擦除签名有效),故 SAM 形态
 *      按表里的精确签名生成;
 *    - 否则无值返回 → Runnable/Consumer/BiConsumer/ScriptConsumer3/ScriptConsumer4,
 *      块体顶层有 `return <值>;` → Supplier/Function/BiFunction/ScriptFn3/ScriptFn4
 *      (java.util.function 只到 2 参数,3/4 参数用宿主的 Script* 接口兜底)。
 *    捕获:lambda 体引用的**外层局部变量**(所在脚本方法的局部/参数)与
 *    `this` 会被静态分析出来,作为生成类的构造参数存入同名字段,体代码
 *    不变即可访问(按值捕获:体内改字段不会回写外层变量,与 Java 的
 *    effectively-final 限制同义);脚本全局变量/函数不捕获,仍走
 *    namespace 实时查找。
 * 3. 方法引用 `Type::name` / `obj::name` → 改写为
 *    [MethodRefs] 工厂调用,返回的适配器同时实现上述全部函数接口,
 *    调用时按参数个数反射分发(类名形态先静态方法、后未绑定实例方法)。
 * 4. `{...}` 集合字面量:只在能明确判断是表达式位置(实参、赋值右侧、
 *    return 后、括号内等)且内容不含语句时转换 —— 无顶层冒号 →
 *    `new ArrayList(Arrays.asList(new Object[]{...}))`(生态语义为 List);
 *    元素全是 `k: v` → [ScriptCollections.mapOf] 组装 LinkedHashMap。
 *    带类型数组初始化 `String[] a = {...}`、代码块、switch 块等不碰。
 * 5. 泛型擦除:`List<String>`、`new HashMap<>()` 等的 `<...>` 在保守
 *    条件下整体置空(左邻大写类型名、内容只含类型字符、其后是变量名或
 *    括号等),与 生态运行时的擦除语义一致。
 * 6. 参数位 `final`(形参/for-each 变量前)与 `val name = ...` 声明:
 *    bsh 在这两个位置不认,按 token 位置判据剥离(见 stripParamFinalAndVal)。
 * 7. 注解 `@Override` 等整体剥离:bsh 2.0b6 无注解语法,脚本里注解无语义。
 * 8. 脚本类声明 `implements java.util.function.*` 改写:bsh 2.0b6 在
 *    Android 上的类生成器处理不了带 default 方法的接口,生成类加载时报
 *    "can't load this type of class file"(真机实测 AntiRecall 的
 *    RecallCallback)。把 implements 列表里的函数式接口(全限定名,或经
 *    `import java.util.function.X` / 通配导入的短名)换成无默认方法的
 *    Script* 镜像接口(见 ScriptFn.kt),桥接层再经 ScriptAdapters 包装回真接口
 *    分发,脚本侧无感知。同时把被改写类的 SAM 实现方法提升为 public:
 *    脚本常省略 public,bsh 生成的包私有方法不构成接口实现(跨包分发
 *    IllegalAccessError、ART 加载失败)。变量声明类型、强转里的同名
 *    类型不改(语料零例)。
 * 9. varargs 展开调用改写:bsh 2.0b6 没有 varargs 调用语义,展开形态
 *    (`String.format("%d", 42)`、`m.invoke(obj, x)`、
 *    `Arrays.asList("a", "b")`)与空 varargs 调用(`m.invoke(obj)`、
 *    `cls.getMethod("x")`)都报 method not found,只有传数组的形态能调
 *    (本地探针实测)。把已知 varargs 方法(清单来自 生态语料普查)的
 *    尾部参数打包成数组字面量:`new Object[]{...}`,反射取方法族
 *    (getMethod 等)的参数类型是 Class[],用 `new Class[]{...}`;
 *    尾参为空时补 `new Object[0]`/`new Class[0]`。已是数组形态
 *    (数组创建表达式、已知数组类型变量)不动;单尾参形态拿不准
 *    (未知类型变量、普通方法调用返回值等)时跳过并计数。改写是
 *    token 插入式(原参数 token 全部保留),不影响 lambda 捕获分析。
 *
 * 安全原则:
 * - 源码里没有方言写法时,输出与输入逐字一致(changed=false),普通插件零影响;
 * - 转不了的形态保持原样,只在日志里打出行号与原因,方便定位;
 * - 整体转换抛异常时回退原始源码;
 * - [evalCompat] 执行转换后源码失败时再回退原始源码重试一遍;
 * - 总开关 [Prefs.KEY_DIALECT_PREPROCESS](默认开),关掉后完全直通。
 */
object DialectPreprocessor {

    data class Result(
        val source: String,
        val changed: Boolean,
        val interpolations: Int,
        val lambdas: Int,
        val methodRefs: Int = 0,
        val collections: Int = 0,
        val captures: Int = 0,
        val generics: Int = 0,
        val modifiers: Int = 0,
        val ifaceRewrites: Int = 0,
        val varargs: Int = 0,
        val varargsSkipped: Int = 0
    )

    fun process(source: String, tag: String): Result {
        // 脚本方言兼容常开(用户拍板:不设开关、UI 不露出),恒定预处理。
        return runCatching { Transformer(source, tag).run() }.getOrElse {
            Logger.w("DialectPreprocessor: [$tag] 预处理异常,回退原始源码: $it")
            Result(source, false, 0, 0)
        }
    }

    /**
     * 先执行预处理后的源码;失败(多为转换引入的解析问题)时回退原始源码重试。
     * 无方言源码 changed=false,只执行一次,不存在重复执行。
     */
    fun evalCompat(interp: Interpreter, source: String, tag: String): Any? {
        val result = process(source, tag)
        if (!result.changed) return interp.eval(source)
        return try {
            interp.eval(result.source)
        } catch (e: Throwable) {
            Logger.w("DialectPreprocessor: [$tag] 转换后源码执行失败,回退原始源码重试: $e")
            interp.eval(source)
        }
    }

    // ================= 分词 =================

    private enum class Kind { IDENT, NUMBER, STRING, CHAR, COMMENT, SYMBOL, SYNTHETIC }

    private class Token(
        val kind: Kind,
        val start: Int,
        val end: Int,
        val line: Int,
        var replacement: String? = null
    )

    private val MULTI_SYMBOLS = listOf(
        "->", "::", "...", ">>>", ">>=", "<<=",
        "==", "!=", "<=", ">=", "&&", "||", "++", "--",
        "+=", "-=", "*=", "/=", "%=", "&=", "|=", "^=", "<<", ">>"
    )

    private fun tokenize(src: String): List<Token> {
        val tokens = ArrayList<Token>()
        var i = 0
        var line = 1
        val n = src.length
        fun advanceTo(j: Int) {
            while (i < j) {
                if (src[i] == '\n') line++
                i++
            }
        }
        while (i < n) {
            val c = src[i]
            when {
                c == '\n' -> { line++; i++ }
                c.isWhitespace() -> i++
                c == '/' && i + 1 < n && src[i + 1] == '/' -> {
                    val start = i; val startLine = line
                    var j = i + 2
                    while (j < n && src[j] != '\n') j++
                    tokens += Token(Kind.COMMENT, start, j, startLine)
                    advanceTo(j)
                }
                c == '/' && i + 1 < n && src[i + 1] == '*' -> {
                    val start = i; val startLine = line
                    var j = i + 2
                    while (j + 1 < n && !(src[j] == '*' && src[j + 1] == '/')) j++
                    j = minOf(n, j + 2)
                    tokens += Token(Kind.COMMENT, start, j, startLine)
                    advanceTo(j)
                }
                c == '"' -> {
                    val start = i; val startLine = line
                    val triple = i + 2 < n && src[i + 1] == '"' && src[i + 2] == '"'
                    var j = if (triple) i + 3 else i + 1
                    if (triple) {
                        while (j + 2 < n && !(src[j] == '"' && src[j + 1] == '"' && src[j + 2] == '"')) j++
                        j = minOf(n, j + 3)
                    } else {
                        while (j < n) {
                            if (src[j] == '\\') { j += 2; continue }
                            if (src[j] == '"' || src[j] == '\n') { j++; break }
                            j++
                        }
                        j = minOf(n, j)
                    }
                    tokens += Token(Kind.STRING, start, j, startLine)
                    advanceTo(j)
                }
                c == '\'' -> {
                    val start = i; val startLine = line
                    var j = i + 1
                    while (j < n) {
                        if (src[j] == '\\') { j += 2; continue }
                        if (src[j] == '\'' || src[j] == '\n') { j++; break }
                        j++
                    }
                    j = minOf(n, j)
                    tokens += Token(Kind.CHAR, start, j, startLine)
                    advanceTo(j)
                }
                c.isDigit() -> {
                    val start = i; val startLine = line
                    var j = i + 1
                    while (j < n && (src[j].isLetterOrDigit() || src[j] == '.' || src[j] == '_')) {
                        if ((src[j] == 'e' || src[j] == 'E') && j + 1 < n &&
                            (src[j + 1] == '+' || src[j + 1] == '-')
                        ) j++
                        j++
                    }
                    tokens += Token(Kind.NUMBER, start, j, startLine)
                    advanceTo(j)
                }
                c.isLetter() || c == '_' || c == '$' -> {
                    val start = i; val startLine = line
                    var j = i + 1
                    while (j < n && (src[j].isLetterOrDigit() || src[j] == '_' || src[j] == '$')) j++
                    tokens += Token(Kind.IDENT, start, j, startLine)
                    advanceTo(j)
                }
                else -> {
                    val startLine = line
                    val matched = MULTI_SYMBOLS.firstOrNull { src.startsWith(it, i) }
                    val j = if (matched != null) i + matched.length else i + 1
                    tokens += Token(Kind.SYMBOL, i, j, startLine)
                    advanceTo(j)
                }
            }
        }
        return tokens
    }

    // ================= 转换器 =================

    private class Transformer(private val src: String, rawTag: String) {

        private val tag: String = rawTag.filter { it.isLetterOrDigit() || it == '_' }
            .ifEmpty { "plugin" }
        private var lambdaCount = 0
        private var interpolationCount = 0
        private var methodRefCount = 0
        private var collectionCount = 0
        private var captureCount = 0
        private var genericCount = 0
        private var modifierCount = 0
        private var ifaceRewriteCount = 0
        private var varargCount = 0
        private var varargsSkippedCount = 0
        private var varKinds: Map<String, Int> = emptyMap()
        private val classDefs = ArrayList<String>()
        private val warnings = ArrayList<String>()

        private fun text(t: Token): String = src.substring(t.start, t.end)
        private fun render(t: Token): String = t.replacement ?: text(t)

        /** 按 token 列表重建源码:token 间原文(含注释/空白)原样保留。 */
        private fun renderAll(tokens: List<Token>): String {
            if (tokens.isEmpty()) return ""
            val sb = StringBuilder()
            var prevEnd = tokens.first().start
            for (t in tokens) {
                if (t.start > prevEnd) sb.append(src, prevEnd, t.start)
                sb.append(render(t))
                prevEnd = maxOf(prevEnd, t.end)
            }
            return sb.toString()
        }

        fun run(): Result {
            val tokens = tokenize(src).toMutableList()
            // 1. 字符串插值(逐 token,与其他语法嵌套无关)
            for (t in tokens) {
                if (t.kind == Kind.STRING) transformStringToken(t)
            }
            // 1.5 泛型擦除(bsh 2.0b6 不支持泛型语法,生态运行时按擦除处理)
            stripGenerics(tokens)
            // 变量数组/标量类型普查(varargs 单尾参判读用;须在泛型擦除后,
            // 声明里的尖括号已被置空,类型链可直接读)
            varKinds = scanVarKinds(tokens)
            // 1.6 参数位 final 与 val 声明剥离(bsh 在这两个位置不认)
            stripParamFinalAndVal(tokens)
            // 1.7 注解剥离(bsh 2.0b6 不支持注解语法;脚本里注解无语义)
            stripAnnotations(tokens)
            // 1.8 函数式接口 implements 改写(java.util.function.* → Script* 镜像,
            //     须在泛型擦除之后:implements Consumer<String> 已无尖括号)
            rewriteFunctionalImplements(tokens)
            // 2. 方法引用 + lambda(递归处理嵌套,lambda 体内顺带处理集合字面量)
            val (lambdaOut, _) = transformLambdas(tokens, emptyList(), insideLambda = false)
            // 3. 集合字面量(lambda 体之外的部分)
            val out = transformCollections(lambdaOut)
            // 4. varargs 展开调用改写(lambda 体内的在 tryConvertLambda 里处理)
            val outFinal = rewriteVarargsCalls(out)
            var changed = interpolationCount > 0 || lambdaCount > 0 ||
                methodRefCount > 0 || collectionCount > 0 || genericCount > 0 ||
                modifierCount > 0 || ifaceRewriteCount > 0 || varargCount > 0
            if (varargsSkippedCount > 0) {
                warnings += "[$tag] varargs 展开调用有 $varargsSkippedCount 处" +
                    "单尾参形态拿不准,已跳过(保持原样)"
            }
            var result = renderAll(outFinal)
            if (classDefs.isNotEmpty()) {
                result = insertClassDefs(result)
                changed = true
            }
            warnings.forEach { Logger.w("DialectPreprocessor: $it") }
            if (changed) {
                Logger.i(
                    "DialectPreprocessor: [$tag] 已转换 插值×$interpolationCount " +
                        "lambda×$lambdaCount 方法引用×$methodRefCount " +
                        "集合字面量×$collectionCount 捕获变量×$captureCount " +
                        "泛型×$genericCount 修饰×$modifierCount 接口改写×$ifaceRewriteCount " +
                        "varargs×$varargCount" +
                        if (warnings.isNotEmpty()) ",另有 ${warnings.size} 处未转换(见警告)" else ""
                )
            }
            return Result(
                result, changed, interpolationCount, lambdaCount,
                methodRefCount, collectionCount, captureCount, genericCount,
                modifierCount, ifaceRewriteCount, varargCount, varargsSkippedCount
            )
        }

        /** 生成的脚本类定义插到源码最前;若开头是 package 语句则插到其后。 */
        private fun insertClassDefs(rendered: String): String {
            val defs = classDefs.joinToString("\n") + "\n"
            val trimmed = rendered.trimStart()
            if (trimmed.startsWith("package ")) {
                val semi = rendered.indexOf(';')
                if (semi >= 0) {
                    return rendered.substring(0, semi + 1) + "\n" + defs + rendered.substring(semi + 1)
                }
            }
            return defs + rendered
        }

        // ---------- 泛型擦除 ----------

        private val GENERIC_INNER_SYMBOLS = setOf(".", ",", "?", "[", "]", "&", "<", ">", ">>", ">>>")
        private val GENERIC_AFTER_SYMBOLS = setOf("(", ")", ",", "=", "[", "{", ".")

        /**
         * 泛型擦除:`List<String>`、`Map<String, List<Integer>>`、`new HashMap<>()`
         * 的 `<...>` 整体置空(bsh 2.0b6 无泛型语法,运行时本就按擦除处理)。
         * 保守条件(全满足才动手):`<` 左邻是首字母大写的类型名;尖括号内只含
         * 类型字符(标识符/./,/?/[]/&/嵌套尖括号/注释);`>` 之后是变量名或
         * `( ) , = [ { .` 之一。链式比较 `A < B > C`(大写变量)在真实生态
         * 插件语料中零出现;万一误判,转换后执行失败会自动回退原始源码。
         */
        private fun stripGenerics(tokens: MutableList<Token>) {
            var i = 0
            while (i < tokens.size) {
                val t = tokens[i]
                if (t.kind != Kind.IDENT || text(t).firstOrNull()?.isUpperCase() != true) {
                    i++; continue
                }
                val lt = tokens.getOrNull(i + 1)
                if (lt == null || lt.kind != Kind.SYMBOL || text(lt) != "<") {
                    i++; continue
                }
                var depth = 1
                var j = i + 2
                var ok = true
                while (j < tokens.size && depth > 0) {
                    val tk = tokens[j]
                    val s = text(tk)
                    when {
                        tk.kind == Kind.IDENT || tk.kind == Kind.COMMENT -> Unit
                        tk.kind == Kind.SYMBOL && s in GENERIC_INNER_SYMBOLS -> {
                            when (s) {
                                "<" -> depth++
                                ">" -> depth--
                                ">>" -> depth -= 2
                                ">>>" -> depth -= 3
                            }
                            if (depth < 0) { ok = false; break }
                        }
                        else -> { ok = false; break }
                    }
                    j++
                }
                if (!ok || depth != 0) { i++; continue }
                val closeIdx = j - 1
                val after = tokens.getOrNull(closeIdx + 1)
                val afterOk = after != null && (after.kind == Kind.IDENT ||
                    (after.kind == Kind.SYMBOL && text(after) in GENERIC_AFTER_SYMBOLS))
                if (!afterOk) { i++; continue }
                for (k in i + 1..closeIdx) tokens[k].replacement = ""
                genericCount++
                i = closeIdx + 1
            }
        }

        /**
         * 两处 bsh 2.0b6 不认、生态运行时却容忍的写法:
         * - 参数位 `final`:方法/lambda/catch 的形参、for/for-each 的循环变量
         *   前的 `final` —— bsh 只在局部变量声明处认 final。判据:`final` 的
         *   前一个有效 token 是 `(` 或 `,`(表达式位置不可能出现 final 关键字,
         *   零误伤),命中即置空。
         * - `val name = ...`(个别作者的 Kotlin 风格声明):bsh 无此关键字,
         *   去掉后即无类型声明赋值,bsh 宽松模式原生支持。判据:`val` 后依次是
         *   标识符与 `=`,且 `val` 前不是 `.`(防 obj.val 字段/方法名)。
         */
        private fun stripParamFinalAndVal(tokens: MutableList<Token>) {
            fun prevSig(idx: Int): Token? {
                var k = idx - 1
                while (k >= 0 && tokens[k].kind == Kind.COMMENT) k--
                return tokens.getOrNull(k)
            }
            fun nextSig(idx: Int): Token? {
                var k = idx + 1
                while (k < tokens.size && tokens[k].kind == Kind.COMMENT) k++
                return tokens.getOrNull(k)
            }
            for (i in tokens.indices) {
                val t = tokens[i]
                if (t.kind != Kind.IDENT) continue
                when (text(t)) {
                    "final" -> {
                        val prev = prevSig(i) ?: continue
                        if (prev.kind == Kind.SYMBOL && (text(prev) == "(" || text(prev) == ",")) {
                            t.replacement = ""
                            modifierCount++
                        }
                    }
                    "val" -> {
                        val prev = prevSig(i)
                        if (prev != null && prev.kind == Kind.SYMBOL && text(prev) == ".") continue
                        val name = nextSig(i) ?: continue
                        if (name.kind != Kind.IDENT) continue
                        val eqIdx = tokens.indexOf(name)
                        val eq = nextSig(eqIdx) ?: continue
                        if (eq.kind == Kind.SYMBOL && text(eq) == "=") {
                            t.replacement = ""
                            modifierCount++
                        }
                    }
                }
            }
        }

        /**
         * 注解剥离:`@Name`、`@a.b.Name`、可选的 `(...)` 参数整体置空。
         * token 层的 `@` 在脚本源码里只可能来自注解(字符串/注释是独立
         * token),剥离零误伤;计数并入 modifierCount。
         */
        private fun stripAnnotations(tokens: MutableList<Token>) {
            var i = 0
            while (i < tokens.size) {
                val t = tokens[i]
                if (t.kind != Kind.SYMBOL || text(t) != "@") { i++; continue }
                var j = i + 1
                // 注解名:IDENT(.IDENT)*
                if (j >= tokens.size || tokens[j].kind != Kind.IDENT) { i++; continue }
                j++
                while (j + 1 < tokens.size && text(tokens[j]) == "." &&
                    tokens[j + 1].kind == Kind.IDENT
                ) j += 2
                // 可选参数:(...) 按括号深度跳过
                if (j < tokens.size && text(tokens[j]) == "(") {
                    var depth = 0
                    var k = j
                    while (k < tokens.size) {
                        when (text(tokens[k])) {
                            "(", "[", "{" -> depth++
                            ")", "]", "}" -> { depth--; if (depth == 0) break }
                        }
                        k++
                    }
                    if (k < tokens.size) j = k + 1
                }
                for (m in i until j) tokens[m].replacement = ""
                modifierCount++
                i = j
            }
        }

        // ---------- 函数式接口 implements 改写 ----------

        /** java.util.function 函数式接口 → 无默认方法的 Script* 镜像(ScriptFn.kt)。 */
        private val FUNCTIONAL_IFACE_MAP = mapOf(
            "java.util.function.Consumer" to "simple.hook.webox.plugin.ScriptConsumer",
            "java.util.function.BiConsumer" to "simple.hook.webox.plugin.ScriptBiConsumer",
            "java.util.function.Supplier" to "simple.hook.webox.plugin.ScriptSupplier",
            "java.util.function.Function" to "simple.hook.webox.plugin.ScriptFunction",
            "java.util.function.BiFunction" to "simple.hook.webox.plugin.ScriptBiFunction",
            "java.util.function.Predicate" to "simple.hook.webox.plugin.ScriptPredicate",
            "java.util.function.BiPredicate" to "simple.hook.webox.plugin.ScriptBiPredicate",
            // UnaryOperator/BinaryOperator 的 SAM 与 Function/BiFunction 相同
            "java.util.function.UnaryOperator" to "simple.hook.webox.plugin.ScriptFunction",
            "java.util.function.BinaryOperator" to "simple.hook.webox.plugin.ScriptBiFunction"
        )

        private val FUNCTIONAL_SHORT_NAMES =
            FUNCTIONAL_IFACE_MAP.keys.map { it.substringAfterLast('.') }.toSet()

        /**
         * 把脚本类声明 implements 列表里的 java.util.function.* 接口换成
         * Script* 镜像:bsh 2.0b6 在 Android 上生成实现带 default 方法接口的
         * 脚本类会加载失败("can't load this type of class file")。
         * 识别三种写法:全限定名、`import java.util.function.X` 的短名、
         * `import java.util.function.*` 通配下的短名。短名无导入依据时
         * 不动(可能是脚本自有同名类),只打警告。混合 implements 只替换
         * 命中的那一段,其余接口原样保留。
         */
        private fun rewriteFunctionalImplements(tokens: MutableList<Token>) {
            // 1) 收集 java.util.function 的导入(短名→全名 / 通配标记)
            val imported = HashMap<String, String>()
            var wildcard = false
            var i = 0
            while (i < tokens.size) {
                val t = tokens[i]
                if (t.kind == Kind.IDENT && text(t) == "import") {
                    val segs = ArrayList<String>()
                    var star = false
                    var j = i + 1
                    while (j < tokens.size && text(tokens[j]) != ";") {
                        val tk = tokens[j]
                        if (tk.kind == Kind.IDENT) segs += text(tk)
                        if (text(tk) == "*") star = true
                        j++
                    }
                    if (star) {
                        if (segs.joinToString(".") == "java.util.function") wildcard = true
                    } else if (segs.size >= 4 &&
                        segs.subList(0, 3) == listOf("java", "util", "function")
                    ) {
                        imported[segs.last()] = segs.joinToString(".")
                    }
                    i = j
                }
                i++
            }
            // 2) 扫描 class 声明头部,定位 implements 列表逐段改写
            i = 0
            while (i < tokens.size) {
                val t = tokens[i]
                if (t.kind != Kind.IDENT || text(t) != "class") { i++; continue }
                var p = i - 1
                while (p >= 0 && tokens[p].kind == Kind.COMMENT) p--
                if (p >= 0 && text(tokens[p]) == ".") { i++; continue }   // Foo.class 字面量
                var implIdx = -1
                var braceIdx = -1
                var j = i + 1
                while (j < tokens.size) {
                    val s = text(tokens[j])
                    if (s == "{") { braceIdx = j; break }
                    if (s == ";") break
                    if (tokens[j].kind == Kind.IDENT && s == "implements") implIdx = j
                    j++
                }
                if (braceIdx < 0 || implIdx < 0) { i++; continue }
                var segStart = implIdx + 1
                var k = segStart
                val samNames = LinkedHashSet<String>()
                while (k <= braceIdx) {
                    if (k == braceIdx || text(tokens[k]) == ",") {
                        val wa = rewriteImplementsSegment(
                            tokens, segStart, k - 1, imported, wildcard
                        )
                        if (wa != null) WA_SAM_NAMES[wa]?.let { samNames += it }
                        segStart = k + 1
                    }
                    k++
                }
                if (samNames.isNotEmpty()) {
                    // 找到类体配对的 },把 SAM 实现方法提升为 public
                    var depth = 0
                    var closeIdx = -1
                    var m = braceIdx
                    while (m < tokens.size) {
                        when (text(tokens[m])) {
                            "{" -> depth++
                            "}" -> { depth--; if (depth == 0) { closeIdx = m; break } }
                        }
                        m++
                    }
                    if (closeIdx > braceIdx) {
                        promoteSamVisibility(tokens, braceIdx, closeIdx, samNames)
                    }
                }
                i = braceIdx
            }
        }

        /** Script* 镜像接口 → 其 SAM 方法名(可见性提升用)。 */
        private val WA_SAM_NAMES = mapOf(
            "simple.hook.webox.plugin.ScriptConsumer" to "accept",
            "simple.hook.webox.plugin.ScriptBiConsumer" to "accept",
            "simple.hook.webox.plugin.ScriptSupplier" to "get",
            "simple.hook.webox.plugin.ScriptFunction" to "apply",
            "simple.hook.webox.plugin.ScriptBiFunction" to "apply",
            "simple.hook.webox.plugin.ScriptPredicate" to "test",
            "simple.hook.webox.plugin.ScriptBiPredicate" to "test"
        )

        /**
         * 把类体内(仅直接成员层)SAM 实现方法的可见性提升为 public。
         * 脚本常写 `void accept(Object o) {...}` 不带 public,bsh 据此生成
         * 包私有方法 —— 它不构成对接口方法的实现:JVM 上跨包经接口分发
         * 抛 IllegalAccessError,ART 上类加载直接失败。已是 public 的
         * 不动;private/protected 替换为 public;无修饰符的在声明头前
         * 插入 public。判据:方法名后紧跟 `(`,且向左回溯修饰符/返回类型
         * 链后是成员边界({ } ;),排除字段初始化里的同名调用。
         */
        private fun promoteSamVisibility(
            tokens: MutableList<Token>,
            openBrace: Int,
            closeBrace: Int,
            samNames: Set<String>
        ) {
            val modifiers = setOf(
                "public", "private", "protected", "static", "final",
                "abstract", "synchronized", "native"
            )
            fun sigNext(idx: Int): Int {
                var j = idx + 1
                while (j < tokens.size &&
                    (tokens[j].kind == Kind.COMMENT || tokens[j].replacement == "")
                ) j++
                return j
            }
            var depth = 1
            var i = openBrace + 1
            while (i < closeBrace) {
                val t = tokens[i]
                val s = text(t)
                when {
                    s == "{" -> { depth++; i++; continue }
                    s == "}" -> { depth--; i++; continue }
                    depth != 1 || t.kind != Kind.IDENT || s !in samNames -> { i++; continue }
                }
                val paren = sigNext(i)
                if (paren >= tokens.size || text(tokens[paren]) != "(") { i++; continue }
                // 向左回溯:修饰符 + 返回类型链(IDENT/./[/]),跳过注释与置空 token
                var accessIdx = -1
                var declStart = -1
                var j = i - 1
                while (j > openBrace) {
                    val tk = tokens[j]
                    if (tk.kind == Kind.COMMENT || tk.replacement == "") { j--; continue }
                    val ts = text(tk)
                    if (tk.kind == Kind.IDENT || ts == "." || ts == "[" || ts == "]") {
                        if (ts == "public" || ts == "private" || ts == "protected") {
                            accessIdx = j
                        }
                        declStart = j
                        j--
                    } else break
                }
                if (declStart < 0) { i++; continue }
                val boundary = tokens[j]
                if (text(boundary) !in setOf("{", "}", ";")) { i++; continue }
                when {
                    accessIdx >= 0 && text(tokens[accessIdx]) == "public" -> Unit
                    accessIdx >= 0 -> {
                        tokens[accessIdx].replacement = "public"
                        modifierCount++
                    }
                    else -> {
                        tokens[declStart].replacement = "public " + render(tokens[declStart])
                        modifierCount++
                    }
                }
                i++
            }
        }

        /** 改写 implements 列表的一段(from..to 下标范围,一段 = 一个接口名)。改写成功返回 Script* 接口全名。 */
        private fun rewriteImplementsSegment(
            tokens: MutableList<Token>,
            from: Int,
            to: Int,
            imported: Map<String, String>,
            wildcard: Boolean
        ): String? {
            if (from > to) return null
            // 有效 token:去掉注释与已被前面 pass 置空的(泛型尖括号组)
            val sig = (from..to).filter {
                tokens[it].kind != Kind.COMMENT && tokens[it].replacement != ""
            }
            if (sig.isEmpty()) return null
            // 形态必须是 IDENT (. IDENT)*
            for (m in sig.indices) {
                val tk = tokens[sig[m]]
                val ok = if (m % 2 == 0) tk.kind == Kind.IDENT else text(tk) == "."
                if (!ok) return null
            }
            val idents = sig.filter { tokens[it].kind == Kind.IDENT }
            val name = idents.joinToString(".") { text(tokens[it]) }
            val fq = when {
                name.contains('.') -> name
                imported.containsKey(name) -> imported.getValue(name)
                wildcard -> "java.util.function.$name"
                else -> {
                    if (name in FUNCTIONAL_SHORT_NAMES) {
                        warnings += "[$tag] 第 ${tokens[sig.first()].line} 行:" +
                            "implements $name 无 java.util.function 导入依据,未改写"
                    }
                    return null
                }
            }
            val wa = FUNCTIONAL_IFACE_MAP[fq] ?: return null
            tokens[sig.first()].replacement = wa
            for (idx in sig.drop(1)) tokens[idx].replacement = ""
            ifaceRewriteCount++
            return wa
        }

        // ---------- 字符串插值 ----------

        private fun transformStringToken(t: Token) {
            val raw = text(t)
            if (raw.length < 2 || !raw.startsWith("\"") || !raw.endsWith("\"") ||
                raw.startsWith("\"\"\"")
            ) return
            val content = raw.substring(1, raw.length - 1)
            if (!content.contains('$') && !content.contains("\\$")) return

            val parts = ArrayList<String>()       // 交替出现的字面量段(已转义形态)与表达式
            val isExpr = ArrayList<Boolean>()
            val lit = StringBuilder()
            var i = 0
            var touched = false
            while (i < content.length) {
                val c = content[i]
                when {
                    c == '\\' && i + 1 < content.length -> {
                        if (content[i + 1] == '$') {
                            lit.append('$')       // 生态的 \$ 转义 → 字面 $
                            touched = true
                        } else {
                            lit.append(c); lit.append(content[i + 1])
                        }
                        i += 2
                    }
                    c == '$' && i + 1 < content.length && content[i + 1] == '{' -> {
                        val exprEnd = findInterpEnd(content, i + 2)
                        if (exprEnd < 0) return   // 找不到配对 },整串不动
                        val expr = content.substring(i + 2, exprEnd).trim()
                        if (expr.isEmpty()) return
                        parts += lit.toString(); isExpr += false
                        lit.setLength(0)
                        parts += expr; isExpr += true
                        touched = true
                        i = exprEnd + 1
                    }
                    else -> { lit.append(c); i++ }
                }
            }
            if (!touched) return
            parts += lit.toString(); isExpr += false

            val segs = ArrayList<String>()
            for (k in parts.indices) {
                if (isExpr[k]) segs += "(" + parts[k] + ")"
                else if (parts[k].isNotEmpty()) segs += "\"" + parts[k] + "\""
            }
            if (segs.isEmpty()) segs += "\"\""
            var replacement = segs.joinToString(" + ")
            if (isExpr[0]) replacement = "\"\" + " + replacement
            t.replacement = replacement
            interpolationCount++
        }

        /** 从 `${` 之后开始找配对的 `}`(深度计数,跳过其中的字符串/字符字面量)。 */
        private fun findInterpEnd(s: String, from: Int): Int {
            var depth = 1
            var i = from
            while (i < s.length) {
                when (s[i]) {
                    '{' -> depth++
                    '}' -> { depth--; if (depth == 0) return i }
                    '"', '\'' -> {
                        val q = s[i]
                        i++
                        while (i < s.length) {
                            if (s[i] == '\\') { i += 2; continue }
                            if (s[i] == q) break
                            i++
                        }
                    }
                }
                i++
            }
            return -1
        }

        // ---------- lambda / 方法引用 ----------

        private val KEYWORDS = setOf(
            "abstract", "boolean", "break", "byte", "case", "catch", "char", "class",
            "const", "continue", "default", "do", "double", "else", "enum", "extends",
            "final", "finally", "float", "for", "goto", "if", "implements", "import",
            "instanceof", "int", "interface", "long", "native", "new", "package",
            "private", "protected", "public", "return", "short", "static", "strictfp",
            "super", "switch", "synchronized", "this", "throw", "throws", "transient",
            "try", "void", "volatile", "while", "true", "false", "null", "var"
        )

        /** 已知 Android 监听器 setter → SAM 精确签名(参数类型必须与接口一致)。 */
        private data class SamSpec(
            val iface: String,
            val method: String,
            val paramTypes: List<String>,
            val returnsBoolean: Boolean
        )

        private val SAM_TABLE: Map<String, SamSpec> = run {
            val dialogClick = SamSpec(
                "android.content.DialogInterface.OnClickListener", "onClick",
                listOf("android.content.DialogInterface", "int"), false
            )
            mapOf(
                "setOnClickListener" to SamSpec(
                    "android.view.View.OnClickListener", "onClick",
                    listOf("android.view.View"), false
                ),
                "setPositiveButton" to dialogClick,
                "setNegativeButton" to dialogClick,
                "setNeutralButton" to dialogClick,
                "setOnItemClickListener" to SamSpec(
                    "android.widget.AdapterView.OnItemClickListener", "onItemClick",
                    listOf("android.widget.AdapterView", "android.view.View", "int", "long"), false
                ),
                "setOnCheckedChangeListener" to SamSpec(
                    "android.widget.CompoundButton.OnCheckedChangeListener", "onCheckedChanged",
                    listOf("android.widget.CompoundButton", "boolean"), false
                ),
                "setOnPreparedListener" to SamSpec(
                    "android.media.MediaPlayer.OnPreparedListener", "onPrepared",
                    listOf("android.media.MediaPlayer"), false
                ),
                "setOnCompletionListener" to SamSpec(
                    "android.media.MediaPlayer.OnCompletionListener", "onCompletion",
                    listOf("android.media.MediaPlayer"), false
                ),
                "setOnErrorListener" to SamSpec(
                    "android.media.MediaPlayer.OnErrorListener", "onError",
                    listOf("android.media.MediaPlayer", "int", "int"), true
                )
            )
        }

        /**
         * 转换一段 token 里的全部 lambda 与方法引用。
         * @param prefix 本段之前、外层作用域的 token(捕获分析的上下文)
         * @param insideLambda 本段是否位于某个待转换 lambda 的体内
         * @return 输出 token,以及本段转换出的 lambda 从外层作用域引用的名字
         *         (捕获的变量名;含 `__webox_this` 表示引用了外层 this)
         */
        private fun transformLambdas(
            tokens: List<Token>,
            prefix: List<Token>,
            insideLambda: Boolean
        ): Pair<List<Token>, Set<String>> {
            val out = ArrayList<Token>()
            val referenced = LinkedHashSet<String>()
            var i = 0
            while (i < tokens.size) {
                val t = tokens[i]
                if (t.kind == Kind.SYMBOL && text(t) == "::") {
                    val next = tryConvertMethodRef(tokens, i, out)
                    if (next != null) {
                        i = next
                    } else {
                        warnings += "[$tag] 第 ${t.line} 行:方法引用(::)形态不支持,保留原样"
                        out += t; i++
                    }
                    continue
                }
                if (t.kind != Kind.SYMBOL || text(t) != "->") {
                    out += t; i++; continue
                }
                val attempt = tryConvertLambda(tokens, i, out, prefix, insideLambda)
                if (attempt == null) {
                    out += t; i++
                } else {
                    i = attempt.first
                    referenced += attempt.second
                }
            }
            return out to referenced
        }

        /**
         * tokens[idx] 是 `::`,其左侧链已在 out 尾部。转换成功返回方法名之后的
         * 下标,失败返回 null(out 不动)。
         */
        private fun tryConvertMethodRef(tokens: List<Token>, idx: Int, out: ArrayList<Token>): Int? {
            val nameTok = tokens.getOrNull(idx + 1) ?: return null
            if (nameTok.kind != Kind.IDENT || text(nameTok) in KEYWORDS) return null
            // 向左收 dotted 链 IDENT(.IDENT)*
            val chain = ArrayList<Token>()
            var j = out.size - 1
            while (j >= 0) {
                val tk = out[j]
                if (tk.kind == Kind.IDENT) {
                    chain.add(0, tk); j--
                    if (j >= 1 && text(out[j]) == "." && out[j - 1].kind == Kind.IDENT) {
                        chain.add(0, out[j]); j--
                        continue
                    }
                    break
                }
                break
            }
            if (chain.isEmpty()) return null
            // 链之前还有 `.` 说明接收者是更复杂的表达式(如 foo().bar),不碰
            val beforeChain = out.getOrNull(j)
            if (beforeChain != null && text(beforeChain) == ".") return null
            val segments = chain.filter { it.kind == Kind.IDENT }.map { text(it) }
            if (segments.any { it in KEYWORDS && it != "this" }) return null
            if (segments.size == 1 && (segments[0] == "this" || segments[0] == "super")) return null
            val isClass = when {
                segments.size == 1 -> segments[0].first().isUpperCase()
                segments.last().first().isUpperCase() -> true
                segments.size >= 3 -> true
                else -> false
            }
            val chainStart = chain.first()
            repeat(chain.size) { out.removeAt(out.size - 1) }
            val replacement = if (isClass) {
                "simple.hook.webox.plugin.MethodRefs.forClass(" +
                    "\"${segments.joinToString(".")}\", \"${text(nameTok)}\")"
            } else {
                "simple.hook.webox.plugin.MethodRefs.forObject(" +
                    "${renderAll(chain)}, \"${text(nameTok)}\")"
            }
            out += Token(Kind.SYNTHETIC, chainStart.start, nameTok.end, nameTok.line, replacement)
            methodRefCount++
            return idx + 2
        }

        /**
         * tokens[arrowIdx] 是 `->`,其头部已在 out 尾部。转换成功返回
         * (body 结束后的下标, 本 lambda 从外层作用域引用的名字),失败返回
         * null(头部 token 已还原到 out)。
         */
        private fun tryConvertLambda(
            tokens: List<Token>,
            arrowIdx: Int,
            out: ArrayList<Token>,
            prefix: List<Token>,
            insideLambda: Boolean
        ): Pair<Int, Set<String>>? {
            val arrow = tokens[arrowIdx]
            // ---- 头部:参数名列表 ----
            val headSize: Int
            val params: List<String>
            val last = out.lastOrNull()
            when {
                last != null && last.kind == Kind.IDENT && text(last) !in KEYWORDS -> {
                    val before = out.getOrNull(out.size - 2)
                    if (before != null && (text(before) == "." || text(before) == "case")) return null
                    headSize = 1
                    params = listOf(text(last))
                }
                last != null && text(last) == ")" -> {
                    var depth = 0
                    var openIdx = -1
                    for (k in out.indices.reversed()) {
                        val tk = out[k]
                        if (text(tk) == ")") depth++
                        if (text(tk) == "(") { depth--; if (depth == 0) { openIdx = k; break } }
                    }
                    if (openIdx < 0) return null
                    val before = out.getOrNull(openIdx - 1)
                    if (before != null && text(before) == "case") return null
                    val group = out.subList(openIdx + 1, out.size - 1).toList()
                    params = parseParams(group) ?: run {
                        warnings += "[$tag] 第 ${arrow.line} 行:lambda 参数列表无法解析,保留原样"
                        return null
                    }
                    headSize = out.size - openIdx
                }
                else -> return null   // 数字等开头的 -> 多半是 switch 箭头,静默跳过
            }

            // ---- 体范围 ----
            val bodyStart = arrowIdx + 1
            if (bodyStart >= tokens.size) return null
            val isBlock = text(tokens[bodyStart]) == "{"
            val bodyEnd: Int
            if (isBlock) {
                var depth = 0
                var j = bodyStart
                while (j < tokens.size) {
                    val tk = text(tokens[j])
                    if (tk == "{") depth++
                    if (tk == "}") { depth--; if (depth == 0) break }
                    j++
                }
                if (j >= tokens.size) return null
                bodyEnd = j
            } else {
                var depth = 0
                var j = bodyStart
                while (j < tokens.size) {
                    val tk = text(tokens[j])
                    when (tk) {
                        "(", "[", "{" -> depth++
                        ")", "]" -> { if (depth == 0) break; depth-- }
                        "}" -> { if (depth == 0) break; depth-- }
                        ",", ";" -> { if (depth == 0) break }
                    }
                    j++
                }
                bodyEnd = j - 1
                if (bodyEnd < bodyStart) return null
            }
            val rawBody = tokens.subList(bodyStart, bodyEnd + 1)

            // ---- 不可转换形态(递归前判定,避免污染已生成类):保持原样 + 日志 ----
            fun bail(reason: String): Pair<Int, Set<String>>? {
                warnings += "[$tag] 第 ${arrow.line} 行:lambda 未转换($reason),保留原样"
                return null
            }
            // SAM 命中时参数个数由表决定;否则上限 4(java.util.function 2 + Script* 兜底 3/4)
            val sam = enclosingCallName(out.subList(0, out.size - headSize))?.let { SAM_TABLE[it] }
                ?.takeIf { it.paramTypes.size == params.size }
            if (sam == null && params.size > 4) {
                return bail("参数 ${params.size} 个,超过函数接口上限 4")
            }
            if (rawBody.any { it.kind == Kind.IDENT && text(it) == "super" }) {
                return bail("体内引用 super,生成类里语义会变")
            }
            val rawHasThis = rawBody.any { it.kind == Kind.IDENT && text(it) == "this" }
            val rawHasClassDef = rawBody.any {
                it.kind == Kind.IDENT && (text(it) == "class" || text(it) == "interface")
            }
            if (rawHasThis && rawHasClassDef) {
                return bail("体内既定义类又引用 this,this 捕获会串义")
            }

            // ---- 递归转换体内嵌套的 lambda / 方法引用,再处理体内的集合字面量 ----
            val inner = if (isBlock) rawBody.subList(1, rawBody.size - 1) else rawBody
            val innerPrefix = prefix + out.toList()
            val (innerTx, nestedReferenced) = transformLambdas(inner, innerPrefix, insideLambda = true)
            val bodyTx = rewriteVarargsCalls(transformCollections(innerTx))
            val hasValueReturn = isBlock && hasTopLevelValueReturn(bodyTx)

            // ---- 捕获分析:外层局部变量 + this ----
            val context = prefix + out
            val (ctxGlobals, ctxLocals) = scanDeclarations(context)
            val (bodyGlobals, bodyLocals) = scanDeclarations(bodyTx)
            val bodyDeclared = bodyGlobals + bodyLocals
            val bodyUsed = HashSet<String>()
            run {
                val sig = bodyTx.filter { it.kind != Kind.COMMENT }
                for (k in sig.indices) {
                    val tk = sig[k]
                    if (tk.kind != Kind.IDENT) continue
                    val prev = sig.getOrNull(k - 1)
                    if (prev != null && text(prev) == ".") continue   // 成员名,不是变量
                    bodyUsed += text(tk)
                }
            }
            val bodyHasThis = bodyTx.any { it.kind == Kind.IDENT && text(it) == "this" }
            val thisNeeded = bodyHasThis || "__webox_this" in nestedReferenced
            val used = (bodyUsed + nestedReferenced) - params.toSet() - bodyDeclared - KEYWORDS
            val captures = used.intersect(ctxLocals - ctxGlobals).sorted()
            if (thisNeeded && bodyHasThis) {
                for (tk in bodyTx) {
                    if (tk.kind == Kind.IDENT && text(tk) == "this") {
                        tk.replacement = "__webox_this"
                    }
                }
            }

            // ---- 接口与方法签名 ----
            val iface: String
            val method: String
            val retType: String
            val paramDecl: String
            val valueBody: Boolean   // 方法体是否需要产出返回值
            if (sam != null) {
                iface = sam.iface
                method = sam.method
                retType = if (sam.returnsBoolean) "boolean" else "void"
                paramDecl = params.zip(sam.paramTypes).joinToString(", ") { (n, t) -> "$t $n" }
                valueBody = sam.returnsBoolean
            } else {
                paramDecl = params.joinToString(", ") { "Object $it" }
                when (params.size) {
                    0 -> if (hasValueReturn) {
                        iface = "java.util.function.Supplier"; method = "get"; retType = "Object"
                    } else {
                        iface = "java.lang.Runnable"; method = "run"; retType = "void"
                    }
                    1 -> if (hasValueReturn) {
                        iface = "java.util.function.Function"; method = "apply"; retType = "Object"
                    } else {
                        iface = "java.util.function.Consumer"; method = "accept"; retType = "void"
                    }
                    2 -> if (hasValueReturn) {
                        iface = "java.util.function.BiFunction"; method = "apply"; retType = "Object"
                    } else {
                        iface = "java.util.function.BiConsumer"; method = "accept"; retType = "void"
                    }
                    3 -> if (hasValueReturn) {
                        iface = "simple.hook.webox.plugin.ScriptFn3"; method = "call"; retType = "Object"
                    } else {
                        iface = "simple.hook.webox.plugin.ScriptConsumer3"; method = "accept"; retType = "void"
                    }
                    else -> if (hasValueReturn) {
                        iface = "simple.hook.webox.plugin.ScriptFn4"; method = "call"; retType = "Object"
                    } else {
                        iface = "simple.hook.webox.plugin.ScriptConsumer4"; method = "accept"; retType = "void"
                    }
                }
                valueBody = retType == "Object"
            }

            // ---- 方法体文本 ----
            val bodyText = renderAll(bodyTx).trim()
            val statements = when {
                isBlock && valueBody && retType == "boolean" && !hasValueReturn ->
                    bodyText + "\nreturn false;"
                isBlock -> bodyText
                valueBody -> "return (" + bodyText.removeSuffix(";") + ");"
                bodyText.endsWith(";") -> bodyText
                else -> "$bodyText;"
            }

            // ---- 生成脚本类(捕获变量进同名字段) ----
            val className = "__WeboxLambda_${tag}_$lambdaCount"
            lambdaCount++
            val ctorFields = ArrayList<String>()   // 字段名
            val ctorArgs = ArrayList<String>()     // 实例化处的实参表达式
            for (name in captures) {
                ctorFields += name
                ctorArgs += name
            }
            if (thisNeeded) {
                ctorFields += "__webox_this"
                ctorArgs += if (insideLambda) "__webox_this" else "this"
            }
            captureCount += ctorFields.size
            val sb = StringBuilder()
            sb.append("class $className implements $iface {\n")
            for (f in ctorFields) sb.append("    Object $f;\n")
            if (ctorFields.isNotEmpty()) {
                sb.append("    $className(${ctorFields.joinToString(", ") { "Object $it" }}) {\n")
                for (f in ctorFields) sb.append("        this.$f = $f;\n")
                sb.append("    }\n")
            }
            sb.append("    public $retType $method($paramDecl) {\n")
            sb.append(statements.prependIndent("        ")).append("\n")
            sb.append("    }\n}")
            classDefs += sb.toString()

            // 头部 token 从 out 移除,替换为 new 表达式
            val headFirst = out[out.size - headSize]
            repeat(headSize) { out.removeAt(out.size - 1) }
            val newExpr = if (ctorArgs.isEmpty()) "new $className()"
                else "new $className(${ctorArgs.joinToString(", ")})"
            out += Token(Kind.SYNTHETIC, headFirst.start, tokens[bodyEnd].end, arrow.line, newExpr)
            val referenced = LinkedHashSet<String>()
            referenced += captures
            if (thisNeeded) referenced += "__webox_this"
            return (bodyEnd + 1) to referenced
        }

        /**
         * 在 out 里向左找包围当前 lambda 的方法调用名(用于 SAM 表匹配):
         * 找到未闭合的 `(` 后,取其前的标识符;构造器(new X(...))返回 null。
         */
        private fun enclosingCallName(out: List<Token>): String? {
            val sig = out.filter { it.kind != Kind.COMMENT }
            var depth = 0
            for (k in sig.indices.reversed()) {
                when (text(sig[k])) {
                    ")", "]" -> depth++
                    "(", "[" -> {
                        if (depth == 0) {
                            if (text(sig[k]) != "(") return null
                            val nameTok = sig.getOrNull(k - 1) ?: return null
                            if (nameTok.kind != Kind.IDENT) return null
                            val before = sig.getOrNull(k - 2)
                            if (before != null && text(before) == "new") return null
                            return text(nameTok)
                        }
                        depth--
                    }
                    ";", "{", "}" -> if (depth == 0) return null
                }
            }
            return null
        }

        /** 参数组校验:每段是 [final] [类型] 名字,类型只允许标识符/点/数组/变参。 */
        private fun parseParams(group: List<Token>): List<String>? {
            if (group.isEmpty()) return emptyList()
            val segments = ArrayList<List<Token>>()
            var depth = 0
            var cur = ArrayList<Token>()
            for (t in group) {
                val s = text(t)
                if (s == "(" || s == "[") depth++
                if (s == ")" || s == "]") depth--
                if (s == "," && depth == 0) {
                    segments += cur; cur = ArrayList()
                } else {
                    cur += t
                }
            }
            segments += cur
            val names = ArrayList<String>()
            for (seg in segments) {
                if (seg.isEmpty()) return null
                val nameTok = seg.last()
                if (nameTok.kind != Kind.IDENT || text(nameTok) in KEYWORDS) return null
                val ok = seg.dropLast(1).all { tk ->
                    tk.kind == Kind.IDENT || text(tk) in setOf(".", "[", "]", "...")
                }
                if (!ok) return null
                names += text(nameTok)
            }
            return names
        }

        /** 块体顶层(不含嵌套块)是否存在 `return <值>;`。 */
        private fun hasTopLevelValueReturn(body: List<Token>): Boolean {
            var depth = 0
            for (k in body.indices) {
                val s = text(body[k])
                when (s) {
                    "{" -> depth++
                    "}" -> depth--
                    "return" -> if (depth == 0) {
                        val next = body.getOrNull(k + 1)
                        if (next != null && text(next) != ";") return true
                    }
                }
            }
            return false
        }

        /**
         * 扫描一段 token 里的变量声明,返回 (全局名, 局部名):
         * - 深度 0 的声明算全局(脚本 namespace 变量,生成类可直接访问,不捕获);
         * - 深度 ≥1 的声明、脚本方法形参、lambda 形参算局部(候选捕获源)。
         * 识别三类:带类型声明 `Type name (=|;|,|:)`,语句位的裸赋值 `name =`,
         * 以及 `name(params) {` 的形参组、`->` 前的 lambda 形参组。
         */
        private fun scanDeclarations(tokens: List<Token>): Pair<Set<String>, Set<String>> {
            val sig = tokens.filter { it.kind != Kind.COMMENT }
            val globals = LinkedHashSet<String>()
            val locals = LinkedHashSet<String>()
            var depth = 0
            fun reg(name: String) {
                if (name in KEYWORDS) return
                if (depth >= 1) locals += name else globals += name
            }
            var i = 0
            while (i < sig.size) {
                val t = sig[i]
                val s = text(t)
                when {
                    s == "{" -> depth++
                    s == "}" -> depth--
                    s == "->" -> {
                        // lambda 形参:单标识符或括号组,都是局部
                        val prev = sig.getOrNull(i - 1)
                        if (prev != null && prev.kind == Kind.IDENT) {
                            locals += text(prev)
                        } else if (prev != null && text(prev) == ")") {
                            var d = 0
                            var open = -1
                            for (k in (i - 1) downTo 0) {
                                if (text(sig[k]) == ")") d++
                                if (text(sig[k]) == "(") { d--; if (d == 0) { open = k; break } }
                            }
                            if (open >= 0) {
                                parseParams(sig.subList(open + 1, i - 1))?.let { locals += it }
                            }
                        }
                    }
                    t.kind == Kind.IDENT -> {
                        // 方法/构造器声明:name ( params ) { → 形参是局部
                        if (s !in KEYWORDS && text(sig.getOrNull(i + 1) ?: t) == "(") {
                            var d = 0
                            var close = -1
                            for (k in i + 1 until sig.size) {
                                if (text(sig[k]) == "(") d++
                                if (text(sig[k]) == ")") { d--; if (d == 0) { close = k; break } }
                            }
                            if (close > 0 && text(sig.getOrNull(close + 1) ?: t) == "{") {
                                parseParams(sig.subList(i + 2, close))?.let { locals += it }
                            }
                        }
                        // 带类型声明:TypeChain name (=|;|,|:)
                        run {
                            var j = i
                            // 类型链:IDENT (. IDENT)* 然后可选 [] 对
                            if (text(sig.getOrNull(j) ?: t) == s) {
                                var typeOk = true
                                var lastTypeEnd = j
                                while (true) {
                                    val dot = sig.getOrNull(lastTypeEnd + 1)
                                    val nm = sig.getOrNull(lastTypeEnd + 2)
                                    if (dot != null && text(dot) == "." && nm != null &&
                                        nm.kind == Kind.IDENT
                                    ) {
                                        lastTypeEnd += 2
                                    } else break
                                }
                                var k = lastTypeEnd + 1
                                while (text(sig.getOrNull(k) ?: t) == "[" &&
                                    text(sig.getOrNull(k + 1) ?: t) == "]"
                                ) k += 2
                                val nameTok = sig.getOrNull(k)
                                val after = sig.getOrNull(k + 1)
                                val prevTok = sig.getOrNull(i - 1)
                                if (typeOk && nameTok != null && nameTok.kind == Kind.IDENT &&
                                    after != null && text(after) in setOf("=", ";", ",", ":") &&
                                    (prevTok == null || text(prevTok) != ".")
                                ) {
                                    reg(text(nameTok))
                                }
                            }
                        }
                        // 裸赋值:name = 且处于语句位
                        if (text(sig.getOrNull(i + 1) ?: t) == "=") {
                            val prev = sig.getOrNull(i - 1)
                            if (prev == null || text(prev) in setOf(";", "{", "}", "(", ",")) {
                                reg(s)
                            }
                        }
                    }
                }
                i++
            }
            return globals to locals
        }

        // ---------- 集合字面量 ----------

        /** 元素以这些词开头时多半是语句而非表达式元素,拒绝转换。 */
        private val STATEMENT_STARTERS = setOf(
            "if", "else", "for", "while", "do", "try", "catch", "finally", "switch",
            "synchronized", "return", "throw", "break", "continue", "class",
            "interface", "enum", "int", "long", "short", "byte", "char", "boolean",
            "float", "double", "void"
        )

        private fun transformCollections(tokens: List<Token>): List<Token> {
            val out = ArrayList<Token>()
            var i = 0
            while (i < tokens.size) {
                val t = tokens[i]
                if (t.kind == Kind.SYMBOL && text(t) == "{") {
                    val conv = tryConvertCollection(tokens, i, out)
                    if (conv != null) {
                        out += conv.first
                        i = conv.second
                        continue
                    }
                }
                out += t
                i++
            }
            return out
        }

        /**
         * tokens[braceIdx] 是 `{`。只在前一个有效 token 表明这里是表达式位置、
         * 且内容是纯表达式列表时才转换。成功返回 (合成 token, `}` 后下标)。
         */
        private fun tryConvertCollection(
            tokens: List<Token>,
            braceIdx: Int,
            out: List<Token>
        ): Pair<Token, Int>? {
            // prev 须跳过注释与已被置空的 token(泛型尖括号组/注解):它们的
            // 原文仍可读,如擦除后残留的 ">" 会被误判成比较符表达式位置,
            // 把 class Foo<T> {...} 的类体错当集合字面量
            val prev = out.lastOrNull { it.kind != Kind.COMMENT && it.replacement != "" }
                ?: return null
            val prevText = text(prev)
            val exprPosition = prevText in setOf(
                "(", ",", "=", "[", "?", ":", "&&", "||", "!",
                "==", "!=", "<", ">", "<=", ">=", "+", "-", "*", "/", "%"
            ) || (prev.kind == Kind.IDENT && prevText == "return")
            if (!exprPosition) return null
            // 带类型数组初始化(String[] a = {...} / foo(a[0], {...}) 等)不碰:
            // 本语句段里出现过 `[` 就保守跳过
            if (prevText == "=" || prevText == ",") {
                for (k in out.indices.reversed()) {
                    if (out[k].replacement == "") continue
                    val s = text(out[k])
                    if (s == ";" || s == "{" || s == "}") break
                    if (s == "[") return null
                }
            }
            // 找配对 }
            var depth = 0
            var j = braceIdx
            while (j < tokens.size) {
                val s = text(tokens[j])
                if (s == "{") depth++
                if (s == "}") { depth--; if (depth == 0) break }
                j++
            }
            if (j >= tokens.size) return null
            val inner = tokens.subList(braceIdx + 1, j)
            // 内容含顶层 `;` → 是语句块,不是字面量
            var d = 0
            for (tk in inner) {
                if (tk.kind == Kind.COMMENT) continue
                when (text(tk)) {
                    "(", "[", "{" -> d++
                    ")", "]", "}" -> d--
                    ";" -> if (d == 0) return null
                }
            }
            // 先递归转换嵌套字面量,再按顶层逗号切元素
            val innerTx = transformCollections(inner)
            var elements = splitTopLevel(innerTx)
            if (elements.size > 1 && elements.last().all { it.kind == Kind.COMMENT }) {
                elements = elements.dropLast(1)   // 容忍尾随逗号
            }
            val braceTok = tokens[braceIdx]
            if (elements.size == 1 && elements[0].all { it.kind == Kind.COMMENT }) {
                collectionCount++
                return Token(
                    Kind.SYNTHETIC, braceTok.start, tokens[j].end, braceTok.line,
                    "new java.util.ArrayList()"
                ) to (j + 1)
            }
            for (el in elements) {
                val first = el.firstOrNull { it.kind != Kind.COMMENT } ?: return null
                if (first.kind == Kind.IDENT && text(first) in STATEMENT_STARTERS) return null
            }
            val colonIdx = elements.map { findEntryColon(it) }
            val allEntries = colonIdx.all { it >= 0 }
            val noEntries = colonIdx.all { it < 0 }
            if (!allEntries && !noEntries) {
                warnings += "[$tag] 第 ${braceTok.line} 行:集合字面量元素形态不一致(有的带冒号有的不带),保留原样"
                return null
            }
            val replacement: String
            if (allEntries) {
                val pairs = ArrayList<String>()
                elements.forEachIndexed { idx, el ->
                    val c = colonIdx[idx]
                    pairs += renderAll(el.subList(0, c)).trim()
                    pairs += renderAll(el.subList(c + 1, el.size)).trim()
                }
                replacement = "simple.hook.webox.plugin.ScriptCollections.mapOf(new Object[]{" +
                    pairs.joinToString(", ") + "})"
            } else {
                val elems = elements.map { renderAll(it).trim() }
                replacement = "new java.util.ArrayList(java.util.Arrays.asList(new Object[]{" +
                    elems.joinToString(", ") + "}))"
            }
            collectionCount++
            return Token(
                Kind.SYNTHETIC, braceTok.start, tokens[j].end, braceTok.line, replacement
            ) to (j + 1)
        }

        /** 按顶层(括号深度 0)逗号切分 token 列表。 */
        private fun splitTopLevel(tokens: List<Token>): List<List<Token>> {
            val parts = ArrayList<List<Token>>()
            var cur = ArrayList<Token>()
            var depth = 0
            for (t in tokens) {
                val s = text(t)
                if (s == "(" || s == "[" || s == "{") depth++
                if (s == ")" || s == "]" || s == "}") depth--
                if (s == "," && depth == 0) {
                    parts += cur
                    cur = ArrayList()
                } else {
                    cur += t
                }
            }
            parts += cur
            return parts
        }

        // ---------- varargs 展开调用改写 ----------

        private val KIND_UNKNOWN = 0
        private val KIND_ARRAY = 1
        private val KIND_SCALAR = 2

        /** varargs 方法规格:fixed = varargs 之前的固定参数个数。 */
        private data class VarargSpec(
            val fixed: Int,
            val arrayType: String,
            val localeAware: Boolean = false
        )

        /** 任意接收者的 varargs 方法(反射惯用法,方法名本身足够 distinctive)。 */
        private val VARARG_ANY_RECEIVER = mapOf(
            "invoke" to VarargSpec(1, "Object"),
            "getMethod" to VarargSpec(1, "Class"),
            "getDeclaredMethod" to VarargSpec(1, "Class"),
            "getConstructor" to VarargSpec(1, "Class"),
            "getDeclaredConstructor" to VarargSpec(1, "Class")
        )

        /** 锚定接收者链的 varargs 方法,键为 "全链.方法名"。 */
        private val VARARG_ANCHORED = mapOf(
            "Arrays.asList" to VarargSpec(0, "Object"),
            "java.util.Arrays.asList" to VarargSpec(0, "Object"),
            "String.format" to VarargSpec(1, "Object", localeAware = true),
            "java.lang.String.format" to VarargSpec(1, "Object", localeAware = true),
            "Objects.hash" to VarargSpec(0, "Object"),
            "java.util.Objects.hash" to VarargSpec(0, "Object"),
            "XposedHelpers.callMethod" to VarargSpec(2, "Object"),
            "de.robv.android.xposed.XposedHelpers.callMethod" to VarargSpec(2, "Object"),
            "XposedHelpers.callStaticMethod" to VarargSpec(2, "Object"),
            "de.robv.android.xposed.XposedHelpers.callStaticMethod" to VarargSpec(2, "Object"),
            "XposedHelpers.newInstance" to VarargSpec(1, "Object"),
            "de.robv.android.xposed.XposedHelpers.newInstance" to VarargSpec(1, "Object"),
            "XposedHelpers.findAndHookMethod" to VarargSpec(2, "Object"),
            "de.robv.android.xposed.XposedHelpers.findAndHookMethod" to VarargSpec(2, "Object"),
            "XposedHelpers.findAndHookConstructor" to VarargSpec(2, "Object"),
            "de.robv.android.xposed.XposedHelpers.findAndHookConstructor" to VarargSpec(2, "Object")
        )

        private val VARARG_METHOD_NAMES =
            VARARG_ANY_RECEIVER.keys + VARARG_ANCHORED.keys.map { it.substringAfterLast('.') }

        /** 有效 token 导航:跳过注释与已被前面 pass 置空的 token。 */
        private fun sigPrevIdx(tokens: List<Token>, idx: Int): Int {
            var k = idx - 1
            while (k >= 0 && (tokens[k].kind == Kind.COMMENT || tokens[k].replacement == "")) k--
            return k
        }

        private fun sigNextIdx(tokens: List<Token>, idx: Int): Int {
            var k = idx + 1
            while (k < tokens.size &&
                (tokens[k].kind == Kind.COMMENT || tokens[k].replacement == "")
            ) k++
            return if (k < tokens.size) k else -1
        }

        private fun sigOf(group: List<Token>): List<Token> =
            group.filter { it.kind != Kind.COMMENT && it.replacement != "" }

        /** 括号深度增量:只认源码符号 token(字符串/合成 token 内部不计数)。 */
        private fun bracketDelta(t: Token): Int {
            if (t.kind != Kind.SYMBOL) return 0
            return when (text(t)) {
                "(", "[", "{" -> 1
                ")", "]", "}" -> -1
                else -> 0
            }
        }

        private fun findCloseParen(tokens: List<Token>, openIdx: Int): Int {
            var depth = 0
            var j = openIdx
            while (j < tokens.size) {
                depth += bracketDelta(tokens[j])
                if (depth == 0) return j
                j++
            }
            return -1
        }

        /** 把 (openIdx, closeIdx) 之间的 token 按顶层逗号切成参数组 + 分隔逗号。 */
        private fun splitCallArgs(
            tokens: List<Token>,
            openIdx: Int,
            closeIdx: Int
        ): Pair<List<List<Token>>, List<Token>> {
            val groups = ArrayList<List<Token>>()
            val seps = ArrayList<Token>()
            var cur = ArrayList<Token>()
            var depth = 0
            for (j in openIdx + 1 until closeIdx) {
                val t = tokens[j]
                val d = bracketDelta(t)
                if (d == 0 && t.kind == Kind.SYMBOL && text(t) == "," && depth == 0) {
                    groups += cur; seps += t; cur = ArrayList()
                } else {
                    depth += d; cur += t
                }
            }
            groups += cur
            return groups to seps
        }

        private fun rewriteVarargsCalls(tokens: List<Token>): List<Token> {
            val out = ArrayList<Token>()
            var i = 0
            while (i < tokens.size) {
                val t = tokens[i]
                val consumed = if (t.kind == Kind.IDENT && text(t) in VARARG_METHOD_NAMES) {
                    tryRewriteVarargsCall(tokens, i, out)
                } else null
                if (consumed != null) {
                    i = consumed
                } else {
                    out += t; i++
                }
            }
            return out
        }

        /**
         * tokens[nameIdx] 是候选 varargs 方法名。命中目标调用时把
         * (名 + 括号 + 处理后参数)写入 out 并返回 `)` 之后下标;
         * 不是目标调用返回 null(out 不动,调用方照常逐 token 输出)。
         * 接收者 token 在此之前已由主循环写入 out,本函数不碰。
         */
        private fun tryRewriteVarargsCall(
            tokens: List<Token>,
            nameIdx: Int,
            out: ArrayList<Token>
        ): Int? {
            val dotIdx = sigPrevIdx(tokens, nameIdx)
            if (dotIdx < 0 || text(tokens[dotIdx]) != ".") return null
            val openIdx = sigNextIdx(tokens, nameIdx)
            if (openIdx < 0 || text(tokens[openIdx]) != "(") return null
            val spec = resolveVarargSpec(tokens, dotIdx, text(tokens[nameIdx])) ?: return null
            val closeIdx = findCloseParen(tokens, openIdx)
            if (closeIdx < 0) return null
            val (rawGroups, seps) = splitCallArgs(tokens, openIdx, closeIdx)
            var groups = rawGroups
            if (groups.isNotEmpty() && sigOf(groups.last()).isEmpty()) {
                groups = groups.dropLast(1)   // 尾随逗号/空参组
            }
            if (groups.size == 1 && sigOf(groups[0]).isEmpty()) groups = emptyList()
            if (groups.size < spec.fixed) return null
            var effFixed = spec.fixed
            if (spec.localeAware && groups.size >= 3 &&
                isLocaleArg(groups[0]) &&
                sigOf(groups[1]).firstOrNull()?.kind == Kind.STRING
            ) {
                effFixed = 2   // String.format(Locale, fmt, ...) 形态
            }
            if (groups.size < effFixed) return null
            // 先递归处理每个参数内部的嵌套调用
            val procArgs = groups.map { rewriteVarargsCalls(it) }
            val tail = procArgs.drop(effFixed)
            var wrap = false
            var appendEmpty = false
            when {
                tail.isEmpty() -> appendEmpty = true
                tail.size >= 2 -> wrap = true
                else -> when (classifyArg(tail[0])) {
                    KIND_SCALAR -> wrap = true
                    KIND_UNKNOWN -> varargsSkippedCount++
                    else -> Unit   // 已是数组形态,不动
                }
            }
            out += tokens[nameIdx]
            out += tokens[openIdx]
            for (g in procArgs.indices) {
                if (g > 0) out += seps[g - 1]
                if (wrap && g == effFixed) {
                    val pos = sigOf(procArgs[g]).firstOrNull() ?: procArgs[g].first()
                    out += Token(
                        Kind.SYNTHETIC, pos.start, pos.start, pos.line,
                        "new ${spec.arrayType}[]{"
                    )
                }
                out += procArgs[g]
                if (wrap && g == procArgs.lastIndex) {
                    val pos = sigOf(procArgs[g]).lastOrNull() ?: procArgs[g].last()
                    out += Token(Kind.SYNTHETIC, pos.end, pos.end, pos.line, "}")
                }
            }
            if (appendEmpty) {
                val close = tokens[closeIdx]
                val txt = if (procArgs.isEmpty()) {
                    "new ${spec.arrayType}[0]"
                } else {
                    ", new ${spec.arrayType}[0]"
                }
                out += Token(Kind.SYNTHETIC, close.start, close.start, close.line, txt)
            }
            if (wrap || appendEmpty) varargCount++
            out += tokens[closeIdx]
            return closeIdx + 1
        }

        /** 定位方法规格:任意接收者表优先,其次按接收者链全名查锚定表。 */
        private fun resolveVarargSpec(
            tokens: List<Token>,
            dotIdx: Int,
            name: String
        ): VarargSpec? {
            VARARG_ANY_RECEIVER[name]?.let { return it }
            var j = sigPrevIdx(tokens, dotIdx)
            if (j < 0 || tokens[j].kind != Kind.IDENT) return null
            val segments = ArrayList<String>()
            while (true) {
                segments.add(0, text(tokens[j]))
                val d = sigPrevIdx(tokens, j)
                if (d < 0 || text(tokens[d]) != ".") break
                val prev = sigPrevIdx(tokens, d)
                if (prev < 0 || tokens[prev].kind != Kind.IDENT) break
                j = prev
            }
            val before = sigPrevIdx(tokens, j)
            if (before >= 0 && text(tokens[before]) == ".") return null   // 更长链,不锚定
            return VARARG_ANCHORED[segments.joinToString(".") + "." + name]
        }

        private fun isLocaleArg(group: List<Token>): Boolean =
            sigOf(group).any { it.kind == Kind.IDENT && text(it) == "Locale" }

        /**
         * 单尾参分类:它到底是「已打包的数组」(不动)、「一个标量值」
         * (展开形态,要打包)还是「拿不准」(跳过计数)。
         */
        private fun classifyArg(group: List<Token>): Int {
            val sig = sigOf(group)
            if (sig.isEmpty()) return KIND_UNKNOWN
            if (sig.size == 1) {
                val t = sig[0]
                return when {
                    t.kind == Kind.SYNTHETIC -> KIND_SCALAR
                    t.kind == Kind.STRING || t.kind == Kind.CHAR ||
                        t.kind == Kind.NUMBER -> KIND_SCALAR
                    t.kind == Kind.IDENT -> when (text(t)) {
                        "true", "false", "null" -> KIND_SCALAR
                        else -> varKinds[text(t)] ?: KIND_UNKNOWN
                    }
                    else -> KIND_UNKNOWN
                }
            }
            val first = sig[0]
            when {
                text(first) == "new" -> {
                    for (k in 1 until sig.size) {
                        val s = text(sig[k])
                        if (s == "[") return KIND_ARRAY
                        if (s == "(") return KIND_SCALAR
                        if (sig[k].kind != Kind.IDENT && s != ".") break
                    }
                    return KIND_UNKNOWN
                }
                text(first) == "(" -> {
                    var depth = 0
                    var close = -1
                    for (k in sig.indices) {
                        depth += bracketDelta(sig[k])
                        if (depth == 0) { close = k; break }
                    }
                    if (close < 0) return KIND_UNKNOWN
                    if (close == sig.lastIndex) return classifyArg(sig.subList(1, close))
                    val inside = sig.subList(1, close)
                    return if (inside.any { text(it) == "[" }) KIND_ARRAY else KIND_SCALAR
                }
            }
            // 尾部是方法调用:split/toArray 返回数组(已打包形态),其余调用
            // 返回单个值(语料实证:optDouble/snsIdKey 等尾参调用全是标量)
            if (text(sig.last()) == ")") {
                var depth = 0
                var open = -1
                for (k in sig.indices.reversed()) {
                    depth -= bracketDelta(sig[k])
                    if (depth == 0) { open = k; break }
                }
                if (open > 0) {
                    val nameTok = sig[open - 1]
                    if (nameTok.kind == Kind.IDENT) {
                        if (text(nameTok) == "split" || text(nameTok) == "toArray") {
                            return KIND_ARRAY
                        }
                    }
                }
                return KIND_SCALAR
            }
            if (first.kind == Kind.STRING || first.kind == Kind.CHAR ||
                first.kind == Kind.NUMBER
            ) return KIND_SCALAR
            // 纯点号链以 class/TYPE 结尾的是类字面量(标量);其余字段链拿不准
            if (sig.all { it.kind == Kind.IDENT || text(it) == "." }) {
                val last = text(sig.last())
                return if (last == "class" || last == "TYPE") KIND_SCALAR else KIND_UNKNOWN
            }
            // 复合表达式:顶层三元拿不准;顶层二元运算/下标取值是标量
            var depth = 0
            var hasBinary = false
            for (tk in sig) {
                if (tk.kind != Kind.SYMBOL) continue
                val s = text(tk)
                depth += bracketDelta(tk)
                if (depth == 0) {
                    if (s == "?") return KIND_UNKNOWN
                    if (s in BINARY_OPS) hasBinary = true
                }
            }
            if (hasBinary) return KIND_SCALAR
            if (text(sig.last()) == "]") return KIND_SCALAR
            return KIND_UNKNOWN
        }

        private val BINARY_OPS = setOf(
            "+", "-", "*", "/", "%", "&", "|", "^",
            "==", "!=", "<", ">", "<=", ">=", "&&", "||"
        )

        /**
         * 全文件变量类型普查(只记两类证据,冲突或无证据的不记 = 拿不准):
         * - 单段类型名声明 `Type name (=|;|,|:|))`、`Type[] name`、`Type name[]`
         *   (含方法形参、for-each 变量);
         * - 裸赋值 RHS 推断:`new X[...]`/`.split(...)` 结果是数组,
         *   `new X(...)`、字面量、集合字面量是标量。
         * 点号类型链声明(java.util.List x = ...)不收录,保持保守。
         */
        private fun scanVarKinds(tokens: List<Token>): Map<String, Int> {
            val sig = sigOf(tokens)
            val kinds = HashMap<String, Int>()
            val conflicts = HashSet<String>()
            fun put(name: String, kind: Int) {
                if (name in KEYWORDS || name in conflicts) return
                val old = kinds[name]
                if (old != null && old != kind) {
                    kinds.remove(name); conflicts += name
                } else {
                    kinds[name] = kind
                }
            }
            val boundary = setOf(";", "{", "}", "(", ",")
            val modifiers = setOf(
                "static", "final", "public", "private", "protected",
                "transient", "volatile"
            )
            val after = setOf("=", ";", ",", ")", ":")
            for (p in sig.indices) {
                val t = sig[p]
                if (t.kind != Kind.IDENT || text(t) in KEYWORDS) continue
                val prev = sig.getOrNull(p - 1)
                val prevTxt = prev?.let { text(it) }
                // (a) 单段类型声明
                val boundaryOk = prev == null ||
                    (prev.kind == Kind.SYMBOL && prevTxt in boundary) ||
                    (prev.kind == Kind.IDENT && prevTxt in modifiers)
                if (boundaryOk) {
                    var r = p + 1
                    var nb = 0
                    while (text(sig.getOrNull(r) ?: t) == "[" &&
                        text(sig.getOrNull(r + 1) ?: t) == "]"
                    ) { r += 2; nb++ }
                    val nameTok = sig.getOrNull(r)
                    if (nameTok != null && nameTok.kind == Kind.IDENT &&
                        text(nameTok) !in KEYWORDS
                    ) {
                        val afterTok = sig.getOrNull(r + 1)
                        val afterTxt = afterTok?.let { text(it) }
                        if (afterTxt == "[" &&
                            text(sig.getOrNull(r + 2) ?: t) == "]" &&
                            (sig.getOrNull(r + 3)?.let { text(it) } in after)
                        ) {
                            put(text(nameTok), KIND_ARRAY)
                        } else if (afterTxt in after) {
                            put(text(nameTok), if (nb > 0) KIND_ARRAY else KIND_SCALAR)
                        }
                    }
                }
                // (b) 裸赋值 RHS 推断
                if (text(sig.getOrNull(p + 1) ?: t) == "=") {
                    val assignBoundaryOk = prev == null ||
                        (prev.kind == Kind.SYMBOL && prevTxt in boundary)
                    if (!assignBoundaryOk) continue
                    val rhs = p + 2
                    val r0 = sig.getOrNull(rhs) ?: continue
                    when {
                        text(r0) == "new" -> {
                            var k = rhs + 1
                            while (k < sig.size) {
                                val s = text(sig[k])
                                if (s == "[") { put(text(t), KIND_ARRAY); break }
                                if (s == "(") { put(text(t), KIND_SCALAR); break }
                                if (sig[k].kind == Kind.IDENT || s == ".") { k++; continue }
                                break
                            }
                        }
                        text(r0) == "{" -> put(text(t), KIND_SCALAR)
                        r0.kind == Kind.STRING || r0.kind == Kind.NUMBER ||
                            r0.kind == Kind.CHAR -> put(text(t), KIND_SCALAR)
                        else -> {
                            var depth = 0
                            var k = rhs
                            while (k < sig.size) {
                                val tk = sig[k]
                                if (tk.kind == Kind.SYMBOL) {
                                    val s = text(tk)
                                    if (s == "." && depth == 0 &&
                                        text(sig.getOrNull(k + 1) ?: tk) == "split" &&
                                        text(sig.getOrNull(k + 2) ?: tk) == "("
                                    ) {
                                        put(text(t), KIND_ARRAY); break
                                    }
                                    val d = bracketDelta(tk)
                                    if (d < 0 && depth == 0) break
                                    depth += d
                                    if (depth == 0 && (s == ";" || s == ",")) break
                                }
                                k++
                            }
                        }
                    }
                }
            }
            return kinds
        }

        /**
         * 在一个元素里找作为 Map 键值分隔的顶层 `:` 下标:要求冒号前没有
         * 顶层 `?`(排除三元表达式)。找不到返回 -1。
         */
        private fun findEntryColon(element: List<Token>): Int {
            var depth = 0
            var seenQuestion = false
            for (k in element.indices) {
                val tk = element[k]
                if (tk.kind == Kind.COMMENT) continue
                when (text(tk)) {
                    "(", "[", "{" -> depth++
                    ")", "]", "}" -> depth--
                    "?" -> if (depth == 0) seenQuestion = true
                    ":" -> if (depth == 0 && !seenQuestion) return k
                }
            }
            return -1
        }
    }
}
