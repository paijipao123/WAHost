package simple.hook.wahost.core

import java.lang.reflect.Modifier

/**
 * 当前登录账号信息(尽力而为)。
 *
 * 取 wxid 的链路参考 Ujhhgtg/WeKit 的 WeDatabaseApi:
 * MMKernel 静态 getter → CoreStorage → ConfigStorage → get(2, null)
 * (微信 ConfigStorage 键 2 历史上为当前登录用户名)。任一环失败返回空串,不抛异常。
 */
object SelfInfo {

    @Volatile
    private var cachedWxId: String? = null

    val wxId: String
        get() {
            cachedWxId?.let { return it }
            val v = resolveWxId()
            cachedWxId = v
            return v
        }

    private fun resolveWxId(): String {
        return runCatching {
            val kernelCls = Targets.mmKernelClass ?: return ""
            val coreCls = Targets.coreStorageClass ?: return ""
            val configCls = Targets.configStorageClass ?: return ""

            // MMKernel 静态无参方法,返回 CoreStorage
            val getCore = Reflect.allMethods(kernelCls).firstOrNull { m ->
                Modifier.isStatic(m.modifiers) && m.parameterCount == 0 && m.returnType == coreCls
            } ?: return ""
            val core = getCore.invoke(null) ?: return ""

            // CoreStorage 无参方法,返回 ConfigStorage
            val getConfig = Reflect.allMethods(core.javaClass).firstOrNull { m ->
                m.parameterCount == 0 && m.returnType == configCls
            } ?: return ""
            val config = getConfig.invoke(core) ?: return ""

            // ConfigStorage get(int, Object):键 2 = 登录用户名
            val get = Reflect.allMethods(config.javaClass).firstOrNull { m ->
                m.parameterCount == 2 &&
                    m.parameterTypes[0] == Int::class.javaPrimitiveType &&
                    m.returnType == Any::class.java
            } ?: return ""
            (get.invoke(config, 2, null) as? String) ?: ""
        }.getOrElse {
            Logger.w("SelfInfo: 解析登录 wxid 失败: $it")
            ""
        }
    }
}
