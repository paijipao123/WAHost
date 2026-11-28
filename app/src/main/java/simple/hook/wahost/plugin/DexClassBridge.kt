package simple.hook.wahost.plugin

import bsh.classpath.DexBridge
import com.android.dx.cf.direct.DirectClassFile
import com.android.dx.cf.direct.StdAttributeFactory
import com.android.dx.command.dexer.DxContext
import com.android.dx.dex.DexOptions
import com.android.dx.dex.cf.CfOptions
import com.android.dx.dex.cf.CfTranslator
import com.android.dx.dex.file.DexFile
import dalvik.system.InMemoryDexClassLoader
import simple.hook.wahost.core.Logger
import java.nio.ByteBuffer
import java.util.WeakHashMap
import java.util.concurrent.ConcurrentHashMap

/**
 * dex 桥:让 BeanShell 2.0b6 在 ART 上能真正定义脚本类(WA 同款效果的核心)。
 *
 * 背景:stock bsh 生成类最后一步是把 JVM 字节码喂给 ClassLoader.defineClass,
 * ART 拒绝 JVM 字节码(真机报 can't load this type of class file)。
 * 本工程随包带了一份打过补丁的 bsh(app/libs/bsh-dexbridge.jar,补丁点只有
 * bsh.classpath.ClassManagerImpl.defineClass 一处,见 tools/bsh-dexbridge/):
 * 定义类时若 [DexBridge] 注册了 handler,就把字节码交给 handler。
 *
 * 本对象就是那个 handler:用 dalvik-dx 把单个 class 的字节转成 dex
 * (引用按符号记录、不要求可解析,即库引用语义),再用
 * [InMemoryDexClassLoader](API 26+)在内存里定义。加载器拓扑:
 *
 * - 每个插件的 CompositeClassLoader 一个 [GeneratedClassesLoader] 聚合器,
 *   作为组合加载器的委托被查询,只答生成类名字、其余抛 ClassNotFoundException
 *   (组合加载器据此继续问别的委托,无委托环);
 * - 每个生成类独占一个 InMemoryDexClassLoader,其 parent = 组合加载器,
 *   故生成类能看到宿主(微信)类、模块类,也能经聚合器看到其它生成类
 *   (脚本类互相引用/继承、后定义的类都可达),且每个类只在一处定义、
 *   类标识稳定。
 *
 * 未注册 handler 时补丁 bsh 与 stock 行为完全一致(桌面测试台即如此)。
 */
object DexClassBridge {

    /** 只答生成类名字的聚合加载器,按插件的组合加载器一对一。 */
    class GeneratedClassesLoader(parent: ClassLoader) : ClassLoader(parent) {
        val byName = ConcurrentHashMap<String, ClassLoader>()

        override fun loadClass(name: String, resolve: Boolean): Class<*> {
            val loader = byName[name] ?: throw ClassNotFoundException(name)
            val c = loader.loadClass(name)
            if (resolve) resolveClass(c)
            return c
        }
    }

    private val aggregators = WeakHashMap<ClassLoader, GeneratedClassesLoader>()

    @Volatile
    private var registered = false

    /** 注册桥 handler(幂等)。PluginHost.init 调用。 */
    fun register() {
        if (registered) return
        synchronized(this) {
            if (registered) return
            DexBridge.setHandler { name, code, parent -> define(name, code, parent) }
            registered = true
            Logger.i("DexClassBridge: dex 桥已注册")
        }
    }

    /**
     * 取(或建)某插件组合加载器对应的聚合器;若传入的是 [CompositeClassLoader],
     * 同时把聚合器挂为它的委托,使 bsh 之后按名查生成类能命中。
     */
    fun aggregatorFor(loader: ClassLoader): GeneratedClassesLoader {
        synchronized(aggregators) {
            aggregators[loader]?.let { return it }
            val agg = GeneratedClassesLoader(
                loader.parent ?: DexClassBridge::class.java.classLoader
            )
            aggregators[loader] = agg
            if (loader is CompositeClassLoader) loader.add(agg)
            return agg
        }
    }

    private fun define(name: String, code: ByteArray, parent: ClassLoader?): Class<*> {
        val base = parent ?: DexClassBridge::class.java.classLoader
            ?: ClassLoader.getSystemClassLoader()
        val agg = aggregatorFor(base)
        agg.byName[name]?.let { return it.loadClass(name) }
        synchronized(agg) {
            agg.byName[name]?.let { return it.loadClass(name) }
            val dex = try {
                classToDex(name, code)
            } catch (t: Throwable) {
                Logger.e("DexClassBridge: dx 转换失败 $name", t)
                throw t
            }
            val loader = InMemoryDexClassLoader(ByteBuffer.wrap(dex), base)
            val c = try {
                loader.loadClass(name)
            } catch (le: LinkageError) {
                // 同名类已被定义(bsh 重复定义同一类时):返回已有类,不算失败
                Logger.w("DexClassBridge: $name 已定义,返回已有类")
                return agg.byName[name]?.loadClass(name) ?: throw le
            } catch (t: Throwable) {
                Logger.e("DexClassBridge: dex 加载失败 $name", t)
                throw t
            }
            agg.byName[name] = loader
            Logger.i("DexClassBridge: 已定义生成类 $name (dex ${dex.size}B)")
            return c
        }
    }

    /** 单个 class 的 JVM 字节 -> dex 字节。引用只按符号记录,不做解析。 */
    private fun classToDex(className: String, code: ByteArray): ByteArray {
        val dexOptions = DexOptions()
        dexOptions.minSdkVersion = 26
        val dexFile = DexFile(dexOptions)
        val cfOptions = CfOptions()
        val cf = DirectClassFile(code, className.replace('.', '/') + ".class", false)
        cf.setAttributeFactory(StdAttributeFactory.THE_ONE)
        dexFile.add(
            CfTranslator.translate(DxContext(), cf, code, cfOptions, dexOptions, dexFile)
        )
        return dexFile.toDex(null, false)
    }
}
