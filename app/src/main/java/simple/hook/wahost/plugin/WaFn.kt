package simple.hook.wahost.plugin

import java.util.function.Consumer
import java.util.function.Function

/**
 * java.util.function 0–2 参数函数接口的 Wa* 镜像(无默认方法版)。
 *
 * 原版 BeanShell 2.0b6 在 Android 上的类生成器处理不了带 default 方法的
 * 接口:脚本里 `class X implements java.util.function.Consumer` 会在类
 * 加载时报 "can't load this type of class file"(真机实测,附带插件
 * AntiRecall 的 RecallCallback 即中招)。java.util.function 的接口几乎
 * 都带默认方法(andThen/compose 等),故 DialectPreprocessor 把脚本类声明
 * 里 implements 的这些接口改写成下面这组镜像接口 —— 方法签名与原接口
 * 的擦除签名一致,但**没有任何默认方法**,bsh 生成类可正常加载。
 * 桥接层(WaApiBridge)经 [WaAdapters] 把 Wa* 实例包装回真正的
 * Consumer/Function 再往下分发,脚本侧无感知。
 */
interface WaConsumer {
    fun accept(a: Any?)
}

interface WaBiConsumer {
    fun accept(a: Any?, b: Any?)
}

interface WaSupplier {
    fun get(): Any?
}

interface WaFunction {
    fun apply(a: Any?): Any?
}

interface WaBiFunction {
    fun apply(a: Any?, b: Any?): Any?
}

interface WaPredicate {
    fun test(a: Any?): Boolean
}

interface WaBiPredicate {
    fun test(a: Any?, b: Any?): Boolean
}

/**
 * Wa* 函数接口实例 ⇄ java.util.function 的适配(桥接层分发回调用)。
 * 已是真接口的实例(含方法引用适配器 [MethodRefAdapter]、lambda 在
 * JVM 形态下生成的类)原样返回;Wa* 镜像实例包装一层;其余返回 null。
 */
object WaAdapters {

    @Suppress("UNCHECKED_CAST")
    fun asConsumer(o: Any?): Consumer<Any?>? = when (o) {
        is Consumer<*> -> o as Consumer<Any?>
        is WaConsumer -> Consumer { a -> o.accept(a) }
        else -> null
    }

    @Suppress("UNCHECKED_CAST")
    fun asFunction(o: Any?): Function<Any?, Any?>? = when (o) {
        is Function<*, *> -> o as Function<Any?, Any?>
        is WaFunction -> Function { a -> o.apply(a) }
        else -> null
    }
}

/**
 * WA 方言 3/4 参数 lambda 的目标函数接口。
 *
 * java.util.function 的函数接口最多只到 2 个参数(BiFunction/BiConsumer),
 * WA 魔改 BeanShell 却允许任意参数的 lambda(如 MediaPlayer 错误监听的
 * `(pp, w, e) -> {...}`)。DialectPreprocessor 把 3/4 参数 lambda 转成实现
 * 本文件接口的脚本类:有返回值(块体带 return / 表达式体按 SAM 规则)用
 * [WaFn3]/[WaFn4],无返回值用 [WaConsumer3]/[WaConsumer4]。
 *
 * 注意:这类 lambda 传给 Android 的具体 SAM 接口(如 OnErrorListener)时,
 * 预处理器会优先按监听器表生成实现该 SAM 接口的脚本类(参数类型精确匹配),
 * 本接口只兜底 WA/宿主侧的通用回调场景。
 */
interface WaConsumer3 {
    fun accept(a: Any?, b: Any?, c: Any?)
}

interface WaConsumer4 {
    fun accept(a: Any?, b: Any?, c: Any?, d: Any?)
}

interface WaFn3 {
    fun call(a: Any?, b: Any?, c: Any?): Any?
}

interface WaFn4 {
    fun call(a: Any?, b: Any?, c: Any?, d: Any?): Any?
}
