package simple.hook.wahost.core

import java.lang.reflect.Modifier

/**
 * 当前登录账号信息(尽力而为)。
 *
 * 取数链路参考 Ujhhgtg/WeKit 的 WeDatabaseApi:
 * MMKernel 静态 getter → CoreStorage → ConfigStorage → get(键, null)。
 * ConfigStorage 键 2 = 当前登录用户名(wxid);键 42 = 自定义微信号
 * (alias,同 WeKit SelfProfileField.CUSTOM_WXID)。任一环失败返回空串,不抛异常。
 */
object SelfInfo {

    @Volatile
    private var cachedWxId: String? = null

    @Volatile
    private var cachedAlias: String? = null

    val wxId: String
        get() {
            cachedWxId?.let { return it }
            val v = configGet(2) ?: ""
            cachedWxId = v
            return v
        }

    /** 自定义微信号(未设置微信号的账号返回空串,由调用方回退 wxid)。 */
    val alias: String
        get() {
            cachedAlias?.let { return it }
            val v = configGet(42) ?: ""
            cachedAlias = v
            return v
        }

    private fun configGet(key: Int): String? {
        return runCatching {
            val config = resolveConfigStorage() ?: return null
            // ConfigStorage get(int, Object)
            val get = Reflect.allMethods(config.javaClass).firstOrNull { m ->
                m.parameterCount == 2 &&
                    m.parameterTypes[0] == Int::class.javaPrimitiveType &&
                    m.returnType == Any::class.java
            } ?: return null
            (get.invoke(config, key, null) as? String)
        }.getOrElse {
            Logger.w("SelfInfo: ConfigStorage 取键 $key 失败: $it")
            null
        }
    }

    private fun resolveConfigStorage(): Any? {
        return runCatching {
            val kernelCls = Targets.mmKernelClass ?: return null
            val coreCls = Targets.coreStorageClass ?: return null
            val configCls = Targets.configStorageClass ?: return null

            // MMKernel 静态无参方法,返回 CoreStorage
            val getCore = Reflect.allMethods(kernelCls).firstOrNull { m ->
                Modifier.isStatic(m.modifiers) && m.parameterCount == 0 && m.returnType == coreCls
            } ?: return null
            val core = getCore.invoke(null) ?: return null

            // CoreStorage 无参方法,返回 ConfigStorage
            val getConfig = Reflect.allMethods(core.javaClass).firstOrNull { m ->
                m.parameterCount == 0 && m.returnType == configCls
            } ?: return null
            getConfig.invoke(core)
        }.getOrElse {
            Logger.w("SelfInfo: 解析 ConfigStorage 失败: $it")
            null
        }
    }
}
