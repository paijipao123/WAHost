package simple.hook.webox.plugin

import simple.hook.webox.core.Logger
import java.lang.reflect.InvocationTargetException
import java.util.function.Consumer
import java.util.function.Function

/**
 * java.util.function 0–2 参数函数接口的 Script* 镜像(无默认方法版)。
 *
 * 最初的判断是:原版 BeanShell 2.0b6 在 Android 上处理不了带 default 方法
 * 的接口,脚本里 `class X implements java.util.function.Consumer` 会在类
 * 加载时报 "can't load this type of class file"。DialectPreprocessor 因此
 * 把脚本类声明里 implements 的这些接口改写成下面这组镜像接口(方法签名
 * 与原接口的擦除签名一致、无默认方法),桥接层再经 [ScriptAdapters] 包装回
 * 真正的 Consumer/Function。
 *
 * **但真机复测推翻了这个判断**:改写成无默认方法的 ScriptConsumer 后,同一
 * 位置仍报 "can't load this type of class file" —— 与接口无关,**stock
 * bsh 2.0b6 在 ART 上生成不了任何脚本定义类**(它生成的是 JVM 字节码,
 * ART 加载不了;桌面 JVM 上一切正常,所以本地测不出来)。凡是靠 bsh 生成
 * 类的形态(脚本 class、lambda/方法引用/SAM 的类生成转换)在真机上都
 * 不可靠。脚本回调的可靠形态是 **bsh 脚本对象**:脚本里用
 * `makeCallback() { accept(p) {...} return this; }` 造出的 bsh.This,
 * 经其 `getInterface(Class)` 拿到 java.lang.reflect.Proxy 实现 ——
 * Proxy 是 Android 平台原生机制,不需要 bsh 生成类。[ScriptAdapters] 已
 * 把这种形态作为一等公民适配(见 asConsumer/asFunction 的脚本对象分支)。
 * 上面的 implements 改写暂时保留(桌面/其他运行时无害),但不要再指望它
 * 让脚本类在真机上活过来。
 */
interface ScriptConsumer {
    fun accept(a: Any?)
}

interface ScriptBiConsumer {
    fun accept(a: Any?, b: Any?)
}

interface ScriptSupplier {
    fun get(): Any?
}

interface ScriptFunction {
    fun apply(a: Any?): Any?
}

interface ScriptBiFunction {
    fun apply(a: Any?, b: Any?): Any?
}

interface ScriptPredicate {
    fun test(a: Any?): Boolean
}

interface ScriptBiPredicate {
    fun test(a: Any?, b: Any?): Boolean
}

/**
 * 回调对象 ⇄ java.util.function 的适配(桥接层分发回调用)。识别顺序:
 * 1. 已是真接口的实例(含方法引用适配器 [MethodRefAdapter])原样返回;
 * 2. Script* 镜像实例包装一层;
 * 3. **bsh 脚本对象**(bsh.This):反射其 `getInterface(Class)` 拿
 *    java.lang.reflect.Proxy 实现 —— 这是真机上唯一可靠的脚本回调
 *    形态(见文件头说明),附带插件 AntiRecall 的回调即走此路;
 * 4. 其余返回 null,由调用方打警告日志。
 */
object ScriptAdapters {

    @Suppress("UNCHECKED_CAST")
    fun asConsumer(o: Any?): Consumer<Any?>? = when (o) {
        is Consumer<*> -> o as Consumer<Any?>
        is ScriptConsumer -> Consumer { a -> o.accept(a) }
        else -> bshInterface(o, Consumer::class.java) as? Consumer<Any?>
    }

    @Suppress("UNCHECKED_CAST")
    fun asFunction(o: Any?): Function<Any?, Any?>? = when (o) {
        is Function<*, *> -> o as Function<Any?, Any?>
        is ScriptFunction -> Function { a -> o.apply(a) }
        else -> bshInterface(o, Function::class.java) as? Function<Any?, Any?>
    }

    /**
     * 把 bsh 脚本对象转成目标接口的 Proxy 实现;不是脚本对象返回 null。
     * 判定:类本身或任一父类是 bsh.This(脚本对象的实际运行时类通常是
     * 其子类 bsh.XThis),或对象具备 getInterface 方法。优先单 Class
     * 签名 `getInterface(Class)`,没有再退回 `getInterface(Class[])`。
     * Proxy 由 bsh.This 内部用其自身类加载器创建,目标接口是
     * java.util.function 这类引导类加载器可见的接口时无可见性问题;
     * 适配失败(方法缺失/脚本侧抛错)打明确日志,不静默吞。
     */
    private fun bshInterface(o: Any?, iface: Class<*>): Any? {
        if (o == null) return null
        val cls = o.javaClass
        val single = runCatching {
            cls.getMethod("getInterface", Class::class.java)
        }.getOrNull()
        val multi = if (single == null) runCatching {
            @Suppress("UNCHECKED_CAST")
            val arrayType = arrayOf<Class<*>>().javaClass as Class<Array<Class<*>>>
            cls.getMethod("getInterface", arrayType)
        }.getOrNull() else null
        var isBshThis = false
        var c: Class<*>? = cls
        while (c != null) {
            if (c.name == "bsh.This") {
                isBshThis = true
                break
            }
            c = c.superclass
        }
        if (!isBshThis && single == null && multi == null) return null
        return try {
            val proxy = when {
                single != null -> single.invoke(o, iface)
                multi != null -> multi.invoke(o, arrayOf(iface))
                else -> null
            }
            if (proxy == null) {
                Logger.e("ScriptAdapters: bsh 脚本对象 ${cls.name} 转 ${iface.name} 得到空结果")
            }
            proxy
        } catch (t: Throwable) {
            val cause = (t as? InvocationTargetException)?.targetException ?: t
            Logger.e("ScriptAdapters: bsh 脚本对象 ${cls.name} 转 ${iface.name} 失败", cause)
            null
        }
    }
}

/**
 * 脚本方言 3/4 参数 lambda 的目标函数接口。
 *
 * java.util.function 的函数接口最多只到 2 个参数(BiFunction/BiConsumer),
 * 生态魔改 BeanShell 却允许任意参数的 lambda(如 MediaPlayer 错误监听的
 * `(pp, w, e) -> {...}`)。DialectPreprocessor 把 3/4 参数 lambda 转成实现
 * 本文件接口的脚本类:有返回值(块体带 return / 表达式体按 SAM 规则)用
 * [ScriptFn3]/[ScriptFn4],无返回值用 [ScriptConsumer3]/[ScriptConsumer4]。
 *
 * 注意:这类 lambda 传给 Android 的具体 SAM 接口(如 OnErrorListener)时,
 * 预处理器会优先按监听器表生成实现该 SAM 接口的脚本类(参数类型精确匹配),
 * 本接口只兜底生态/宿主侧的通用回调场景。
 */
interface ScriptConsumer3 {
    fun accept(a: Any?, b: Any?, c: Any?)
}

interface ScriptConsumer4 {
    fun accept(a: Any?, b: Any?, c: Any?, d: Any?)
}

interface ScriptFn3 {
    fun call(a: Any?, b: Any?, c: Any?): Any?
}

interface ScriptFn4 {
    fun call(a: Any?, b: Any?, c: Any?, d: Any?): Any?
}
