package simple.hook.wahost.plugin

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
