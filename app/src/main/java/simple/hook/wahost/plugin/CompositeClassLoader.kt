package simple.hook.wahost.plugin

import java.util.concurrent.CopyOnWriteArrayList

/**
 * 组合类加载器。BeanShell 2.0b6 的 BshClassManager 只有 setClassLoader
 * (单个外部加载器),没有 WA 方言里的 addClassLoader,故用它顶上:
 * 先依次问已添加的委托加载器(宿主微信类、插件 loadJar/loadDex 的包),
 * 都没有再走父加载器(模块自身类)。
 */
class CompositeClassLoader(parent: ClassLoader) : ClassLoader(parent) {

    private val delegates = CopyOnWriteArrayList<ClassLoader>()
    private val lock = Any()

    fun add(loader: ClassLoader) {
        if (loader !== this && !delegates.contains(loader)) delegates.add(loader)
    }

    override fun loadClass(name: String, resolve: Boolean): Class<*> {
        synchronized(lock) {
            findLoadedClass(name)?.let { c ->
                if (resolve) resolveClass(c)
                return c
            }
            for (d in delegates) {
                try {
                    val c = d.loadClass(name)
                    if (resolve) resolveClass(c)
                    return c
                } catch (_: ClassNotFoundException) {
                    // 继续问下一个委托
                }
            }
            return super.loadClass(name, resolve)
        }
    }
}
