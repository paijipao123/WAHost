package simple.hook.wahost.core

import java.lang.reflect.Field
import java.lang.reflect.Method

/**
 * 轻量反射工具:沿父类链查找字段/方法。
 * 微信的 MsgInfo 等类把 field_* 字段声明在存储基类上,必须递归父类才能取到。
 */
object Reflect {

    private val fieldCache = HashMap<Class<*>, List<Field>>()
    private val methodCache = HashMap<Class<*>, List<Method>>()

    fun allFields(clazz: Class<*>): List<Field> {
        fieldCache[clazz]?.let { return it }
        val list = ArrayList<Field>()
        var c: Class<*>? = clazz
        while (c != null && c != Any::class.java) {
            try {
                c.declaredFields.forEach { f ->
                    try { f.isAccessible = true } catch (_: Throwable) {}
                    list.add(f)
                }
            } catch (_: Throwable) {}
            c = c.superclass
        }
        fieldCache[clazz] = list
        return list
    }

    fun allMethods(clazz: Class<*>): List<Method> {
        methodCache[clazz]?.let { return it }
        val list = ArrayList<Method>()
        var c: Class<*>? = clazz
        while (c != null && c != Any::class.java) {
            try {
                c.declaredMethods.forEach { m ->
                    try { m.isAccessible = true } catch (_: Throwable) {}
                    list.add(m)
                }
            } catch (_: Throwable) {}
            c = c.superclass
        }
        methodCache[clazz] = list
        return list
    }

    /** 按字段名取值(递归父类)。 */
    fun getField(root: Any, name: String): Any? {
        val f = allFields(root.javaClass).firstOrNull { it.name == name } ?: return null
        return try { f.get(root) } catch (_: Throwable) { null }
    }

    /** 按字段名设值(递归父类)。 */
    fun setField(root: Any, name: String, value: Any?): Boolean {
        val f = allFields(root.javaClass).firstOrNull { it.name == name } ?: return false
        return try { f.set(root, value); true } catch (_: Throwable) { false }
    }

    /** 找第一个类型可赋给 [type] 的字段值。 */
    fun findFieldByType(root: Any, type: Class<*>): Any? {
        allFields(root.javaClass).forEach { f ->
            try {
                val v = f.get(root) ?: return@forEach
                if (type.isAssignableFrom(v.javaClass)) return v
            } catch (_: Throwable) {}
        }
        return null
    }

    /** 找第一个返回类型可赋给 [type] 的无参方法并调用。 */
    fun callFirstMethodReturning(root: Any, type: Class<*>): Any? {
        allMethods(root.javaClass).firstOrNull { m ->
            m.parameterCount == 0 && type.isAssignableFrom(m.returnType)
        }?.let { m ->
            return try { m.invoke(root) } catch (_: Throwable) { null }
        }
        return null
    }
}
