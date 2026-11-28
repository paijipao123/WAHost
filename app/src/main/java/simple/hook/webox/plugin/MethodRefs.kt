package simple.hook.webox.plugin

import java.lang.reflect.Method
import java.lang.reflect.Modifier

/**
 * 脚本方言方法引用 `::` 的运行时支撑。
 *
 * DialectPreprocessor 把方法引用改写成本类的工厂调用:
 * - `String::valueOf` / `String::length` 等类名形态 →
 *   [MethodRefs.forClass]`("java.lang.String", "valueOf")`;
 * - `someObj::toString` 等对象形态 →
 *   [MethodRefs.forObject]`(someObj, "toString")`。
 *
 * 工厂返回的 [MethodRefAdapter] 同时实现宿主/脚本常用的函数接口
 * (Runnable/Supplier/Consumer/BiConsumer/Function 与
 * [ScriptConsumer3]/[ScriptConsumer4]/[ScriptFn3]/[ScriptFn4]),被以任一接口调用时按
 * 「参数个数 + 静态优先」反射分发到目标方法。未含 BiFunction:
 * 它与 Function 的默认方法 `andThen` 在 JVM 上签名冲突,无法同类实现;
 * 2 参数带返回值的方法引用可改用等价 lambda(会转成 BiFunction)。
 * - forClass:先找参数个数相同的静态方法;找不到再把第一个实参当接收者
 *   找实例方法(对应 `Class::instanceMethod` 的未绑定接收者语义);
 * - forObject:在目标对象类上找参数个数相同的实例方法。
 *
 * 局限:参数只做个数匹配 + 反射调用时的精确类型校验,不做数值拓宽
 * (如 Integer 实参配 long 形参会失败);重载同名同参数个数时取第一个能
 * 调用成功的。失败抛 IllegalStateException,信息里带目标方法名便于排查。
 */
object MethodRefs {

    @JvmStatic
    fun forClass(className: String, methodName: String): MethodRefAdapter {
        val cls = loadClass(className)
            ?: throw IllegalStateException("方法引用:类 $className 加载失败")
        return MethodRefAdapter(cls, null, methodName)
    }

    @JvmStatic
    fun forObject(target: Any?, methodName: String): MethodRefAdapter {
        return MethodRefAdapter(null, target, methodName)
    }

    private fun loadClass(name: String): Class<*>? {
        // 单段类名(String/Thread 等)按 java.lang 补全重试
        val candidates = if (name.contains('.')) listOf(name)
            else listOf(name, "java.lang.$name")
        val loaders = listOfNotNull(
            MethodRefs::class.java.classLoader,
            Thread.currentThread().contextClassLoader
        )
        for (candidate in candidates) {
            for (loader in loaders) {
                runCatching { return Class.forName(candidate, false, loader) }
            }
            runCatching { return Class.forName(candidate) }
        }
        return null
    }
}

class MethodRefAdapter internal constructor(
    private val targetClass: Class<*>?,
    private val target: Any?,
    private val methodName: String
) : Runnable,
    java.util.function.Supplier<Any?>,
    java.util.function.Consumer<Any?>,
    java.util.function.BiConsumer<Any?, Any?>,
    java.util.function.Function<Any?, Any?>,
    ScriptConsumer3, ScriptConsumer4, ScriptFn3, ScriptFn4 {

    override fun run() {
        invoke(emptyArray())
    }

    override fun get(): Any? = invoke(emptyArray())

    override fun accept(a: Any?) {
        invoke(arrayOf(a))
    }

    override fun accept(a: Any?, b: Any?) {
        invoke(arrayOf(a, b))
    }

    override fun apply(a: Any?): Any? = invoke(arrayOf(a))

    override fun accept(a: Any?, b: Any?, c: Any?) {
        invoke(arrayOf(a, b, c))
    }

    override fun accept(a: Any?, b: Any?, c: Any?, d: Any?) {
        invoke(arrayOf(a, b, c, d))
    }

    override fun call(a: Any?, b: Any?, c: Any?): Any? = invoke(arrayOf(a, b, c))

    override fun call(a: Any?, b: Any?, c: Any?, d: Any?): Any? = invoke(arrayOf(a, b, c, d))

    override fun toString(): String =
        "MethodRef(${targetClass?.name ?: target?.javaClass?.name}::$methodName)"

    private fun invoke(args: Array<Any?>): Any? {
        val attempts = ArrayList<Pair<Any?, Method>>()
        val cls = targetClass ?: target?.javaClass
        if (cls != null) {
            val methods = allMethods(cls).filter { it.name == methodName }
            if (targetClass != null) {
                // 静态方法:参数个数相同
                methods.filter { Modifier.isStatic(it.modifiers) && it.parameterCount == args.size }
                    .forEach { attempts += (null to it) }
                // 未绑定实例方法:第一个实参作接收者
                if (args.isNotEmpty()) {
                    methods.filter {
                        !Modifier.isStatic(it.modifiers) && it.parameterCount == args.size - 1 &&
                            args[0] != null && it.declaringClass.isAssignableFrom(args[0]!!.javaClass)
                    }.forEach { attempts += (args[0] to it) }
                }
            } else {
                methods.filter { !Modifier.isStatic(it.modifiers) && it.parameterCount == args.size }
                    .forEach { attempts += (target to it) }
            }
        }
        var lastError: Throwable? = null
        for ((receiver, method) in attempts) {
            try {
                method.isAccessible = true
                val callArgs = if (targetClass != null && receiver != null && receiver === args.getOrNull(0)) {
                    args.copyOfRange(1, args.size)
                } else {
                    args
                }
                return method.invoke(receiver, *callArgs)
            } catch (e: Throwable) {
                lastError = e
            }
        }
        throw IllegalStateException(
            "方法引用调用失败: ${cls?.name}::$methodName,实参 ${args.size} 个" +
                (lastError?.let { ",最后一次错误: $it" } ?: ",没有候选方法"),
            lastError
        )
    }

    private fun allMethods(cls: Class<*>): List<Method> {
        val out = ArrayList<Method>()
        var c: Class<*>? = cls
        while (c != null) {
            out += c.declaredMethods
            c = c.superclass
        }
        out += cls.methods // 接口/继承的公开方法兜底
        return out.distinct()
    }
}
