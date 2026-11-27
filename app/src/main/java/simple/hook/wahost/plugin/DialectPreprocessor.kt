package simple.hook.wahost.plugin

import bsh.Interpreter
import simple.hook.wahost.core.Logger
import simple.hook.wahost.core.Prefs

/**
 * WA 魔改 BeanShell 方言 → 原版 BeanShell 2.0b6 源码预处理器。
 *
 * WA 官方运行时支持 Java lambda、`${}` 字符串插值、`{...}` 集合字面量等语法糖,
 * 原版 bsh 2.0b6 解析不了。本类在插件源码(main.java / loadJava / eval)交给
 * BeanShell 执行前做一遍保守转换:
 *
 * 1. `${expr}` 字符串插值 → 字符串拼接:`"a" + (expr) + "b"`;
 *    `$` 后不是 `{` 时不动;`\$` 按 WA 语义还原为字面 `$`。
 * 2. 常见 lambda(0/1/2 参数、表达式体或块体、作为实参/赋值表达式出现)→
 *    生成脚本类 `class __WahostLambda_<tag>_N implements java.util.function.Xxx`,
 *    原 lambda 处替换为 `new __WahostLambda_<tag>_N()`。脚本类与脚本共享
 *    namespace,可调用脚本全局函数/变量(BeanShell 脚本类的标准行为)。
 *    接口按形态推断:无值返回 → Runnable/Consumer/BiConsumer;
 *    块体顶层有 `return <值>;` → Supplier/Function/BiFunction。
 * 3. `{...}` 集合字面量:List/Map/数组语义无法静态区分,风险高,**不转换**(见 README)。
 *
 * 安全原则:
 * - 源码里没有方言写法时,输出与输入逐字一致(changed=false),普通插件零影响;
 * - 转不了的 lambda 保持原样,只在日志里打出行号与原因,方便定位;
 * - 整体转换抛异常时回退原始源码;
 * - [evalCompat] 执行转换后源码失败时再回退原始源码重试一遍;
 * - 总开关 [Prefs.KEY_DIALECT_PREPROCESS](默认开),关掉后完全直通。
 */
object DialectPreprocessor {

    data class Result(
        val source: String,
        val changed: Boolean,
        val interpolations: Int,
        val lambdas: Int
    )

    fun process(source: String, tag: String): Result {
        if (!Prefs.getBoolean(Prefs.KEY_DIALECT_PREPROCESS, true)) {
            return Result(source, false, 0, 0)
        }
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
            // 1. 字符串插值(逐 token,与 lambda 嵌套无关)
            for (t in tokens) {
                if (t.kind == Kind.STRING) transformStringToken(t)
            }
            // 2. lambda(递归处理嵌套)
            val out = transformLambdas(tokens)
            var changed = interpolationCount > 0 || lambdaCount > 0
            var result = renderAll(out)
            if (classDefs.isNotEmpty()) {
                result = insertClassDefs(result)
                changed = true
            }
            warnings.forEach { Logger.w("DialectPreprocessor: $it") }
            if (changed) {
                Logger.i(
                    "DialectPreprocessor: [$tag] 已转换 插值×$interpolationCount lambda×$lambdaCount" +
                        if (warnings.isNotEmpty()) ",另有 ${warnings.size} 处未转换(见警告)" else ""
                )
            }
            return Result(result, changed, interpolationCount, lambdaCount)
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
                            lit.append('$')       // WA 的 \$ 转义 → 字面 $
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

        // ---------- lambda ----------

        private val KEYWORDS = setOf(
            "abstract", "boolean", "break", "byte", "case", "catch", "char", "class",
            "const", "continue", "default", "do", "double", "else", "enum", "extends",
            "final", "finally", "float", "for", "goto", "if", "implements", "import",
            "instanceof", "int", "interface", "long", "native", "new", "package",
            "private", "protected", "public", "return", "short", "static", "strictfp",
            "super", "switch", "synchronized", "this", "throw", "throws", "transient",
            "try", "void", "volatile", "while", "true", "false", "null", "var"
        )

        private fun transformLambdas(tokens: List<Token>): List<Token> {
            val out = ArrayList<Token>()
            var i = 0
            while (i < tokens.size) {
                val t = tokens[i]
                if (t.kind == Kind.SYMBOL && text(t) == "::") {
                    warnings += "[$tag] 第 ${t.line} 行:方法引用(::)不支持,保留原样"
                    out += t; i++; continue
                }
                if (t.kind != Kind.SYMBOL || text(t) != "->") {
                    out += t; i++; continue
                }
                // 尝试识别 lambda:失败则原样保留
                val attempt = tryConvertLambda(tokens, i, out)
                if (attempt == null) {
                    out += t; i++
                } else {
                    i = attempt
                }
            }
            return out
        }

        /**
         * tokens[arrowIdx] 是 `->`,其头部已在 out 尾部。转换成功返回 body 结束后的下标,
         * 失败返回 null(头部 token 已还原到 out)。
         */
        private fun tryConvertLambda(tokens: List<Token>, arrowIdx: Int, out: ArrayList<Token>): Int? {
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

            // ---- 体:块体或表达式体 ----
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

            // ---- 不可转换形态:保持原样 + 日志 ----
            fun bail(reason: String): Int? {
                warnings += "[$tag] 第 ${arrow.line} 行:lambda 未转换($reason),保留原样"
                return null
            }
            if (params.size > 2) return bail("参数 ${params.size} 个,超过内置函数接口上限 2")
            if (rawBody.any { it.kind == Kind.IDENT && (text(it) == "this" || text(it) == "super") }) {
                return bail("体内引用 this/super,生成类里语义会变")
            }

            // ---- 递归转换体内的嵌套 lambda ----
            val inner = if (isBlock) rawBody.subList(1, rawBody.size - 1) else rawBody
            val bodyTx = transformLambdas(inner)
            val hasValueReturn = isBlock && hasTopLevelValueReturn(bodyTx)
            val bodyText = renderAll(bodyTx).trim()
            val statements = if (isBlock) bodyText else if (bodyText.endsWith(";")) bodyText else "$bodyText;"

            // ---- 接口推断 ----
            val iface: String
            val method: String
            val retType: String
            when (params.size) {
                0 -> if (hasValueReturn) {
                    iface = "java.util.function.Supplier"; method = "get"; retType = "Object"
                } else {
                    iface = "java.util.function.Runnable"; method = "run"; retType = "void"
                }
                1 -> if (hasValueReturn) {
                    iface = "java.util.function.Function"; method = "apply"; retType = "Object"
                } else {
                    iface = "java.util.function.Consumer"; method = "accept"; retType = "void"
                }
                else -> if (hasValueReturn) {
                    iface = "java.util.function.BiFunction"; method = "apply"; retType = "Object"
                } else {
                    iface = "java.util.function.BiConsumer"; method = "accept"; retType = "void"
                }
            }

            val className = "__WahostLambda_${tag}_$lambdaCount"
            lambdaCount++
            val paramDecl = params.joinToString(", ") { "Object $it" }
            classDefs += "class $className implements $iface {\n" +
                "    public $retType $method($paramDecl) {\n" +
                statements.prependIndent("        ") + "\n" +
                "    }\n" +
                "}"

            // 头部 token 从 out 移除,替换为 new 表达式
            val headFirst = out[out.size - headSize]
            repeat(headSize) { out.removeAt(out.size - 1) }
            out += Token(
                Kind.SYNTHETIC, headFirst.start, tokens[bodyEnd].end, arrow.line,
                replacement = "new $className()"
            )
            return bodyEnd + 1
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
    }
}
