package simple.hook.wahost.core

import java.lang.reflect.Constructor
import java.lang.reflect.Method
import java.lang.reflect.Modifier

/**
 * 全部 DexKit 定位目标集中声明。多版本策略(目标:微信 8.0.76–8.0.80,主测 8.0.80):
 *
 * - 不写死任何单一版本的混淆类名/方法名;每个目标 = WeKit 的等值特征串 + 结构特征
 *   (软件包范围 / 声明类 / 参数个数 / 参数签名 / 返回类型 / 数字常量)组合定位;
 * - 同一目标尽量给多条候选路径(主 + 备),任一命中即用,全灭才降级(见各目标注释);
 * - 定位串与结构条件逐项注明出处(WeKit 文件 + 字段名),WeKit 改版时按图索骥更新。
 *
 * 版本可信度:WeKit 的 dex-test 兼容门只覆盖微信 8.0.65–8.0.78(WeKit AGENTS.md
 * 「Desktop DexKit Validation」),8.0.79/8.0.80 不在其验证范围内。以下定位串取自
 * WeKit 最新代码,对 8.0.80 属外推,未经真机验证;首次运行请看 LSPosed 日志里
 * `[WAHost] Targets:` 各行确认命中情况(见 README「兼容性与验证」)。
 *
 * 本类只负责「定位」,不做 hook;各功能拿到目标后自行挂钩。
 */
object Targets {

    // 消息模型/存储
    var msgInfoClass: Class<*>? = null
        private set
    var msgInfoStorageClass: Class<*>? = null
        private set
    /** 消息入库分发方法(参数[0] 为 MsgInfo 实例)——onHandleMsg 的主分发点。 */
    var msgInsertMethod: Method? = null
        private set
    /** 备选入库方法(processAddMsg 路径),主分发点未命中时由 HookEntry 一并挂钩。 */
    var msgStorageInsertMethod: Method? = null
        private set

    // 发文本
    var sendMsgClass: Class<*>? = null
        private set
    var sendMsgCtor: Constructor<*>? = null
        private set
    var netSceneQueueClass: Class<*>? = null
        private set
    var queuePostMethod: Method? = null
        private set

    // 发送按钮(ChatFooter 的发送监听)
    var chatFooterSendMethod: Method? = null
        private set

    // 服务链(WeChatSender 取 MsgInfoStorage 的路 B,同 WeKit WeServiceApi)
    /** 存储特性服务类:getService 的入参键,其实例上有无参方法返回 MsgInfoStorage。 */
    var storageFeatureServiceClass: Class<*>? = null
        private set
    /** MMKernel 服务管理的静态 getService(Class) 方法。 */
    var serviceManagerGetServiceMethod: Method? = null
        private set

    // 登录信息(MMKernel 链)
    var mmKernelClass: Class<*>? = null
        private set
    var coreStorageClass: Class<*>? = null
        private set
    var configStorageClass: Class<*>? = null
        private set

    @Volatile
    var resolved = false
        private set

    /** 在候选方法里挑「首参为 MsgInfo」的方法:入库方法的结构特征,跨版本稳定。 */
    private fun pickInsertMethod(
        candidates: List<Method>,
        infoName: String?,
        storageName: String?
    ): Method? =
        candidates.firstOrNull { m ->
            m.parameterCount >= 1 && infoName != null && m.parameterTypes[0].name == infoName
        } ?: candidates.firstOrNull { m ->
            m.parameterCount >= 1 && storageName != null && m.declaringClass.name == storageName
        } ?: candidates.firstOrNull()

    fun resolveAll(loader: ClassLoader, resolver: DexResolver) {
        if (resolved) return
        resolved = true

        // ---- MsgInfo 类 ----
        // 依据:WeKit WeMessageApi.classMsgInfo —— searchPackages(com.tencent.mm.storage)
        // + usingEqStrings("MicroMsg.MsgInfo", "[parseNewXmlSysMsg]")
        runCatching {
            val name = resolver.findClassName(
                strings = emptySet(),
                eqStrings = setOf("MicroMsg.MsgInfo", "[parseNewXmlSysMsg]"),
                onlyPackages = listOf("com.tencent.mm.storage")
            )
            if (name != null) msgInfoClass = loader.loadClass(name)
            Logger.i("Targets: MsgInfo 类=$name")
        }.onFailure { Logger.w("Targets: MsgInfo 类定位失败: $it") }

        // ---- MsgInfoStorage 类 ----
        // 依据:WeKit WeMessageApi.classMsgInfoStorage —— searchPackages(com.tencent.mm.storage)
        // + usingEqStrings("MicroMsg.MsgInfoStorage", "deleted dirty msg ,count is %d")
        runCatching {
            val name = resolver.findClassName(
                strings = emptySet(),
                eqStrings = setOf("MicroMsg.MsgInfoStorage", "deleted dirty msg ,count is %d"),
                onlyPackages = listOf("com.tencent.mm.storage")
            )
            if (name != null) msgInfoStorageClass = loader.loadClass(name)
            Logger.i("Targets: MsgInfoStorage 类=$name")
        }.onFailure { Logger.w("Targets: MsgInfoStorage 类定位失败: $it") }

        // ---- 消息入库方法(主 + 备两条候选) ----
        // 主:WeKit WeMessageApi.methodMsgInfoHandleApiInsertMessage ——
        //   searchPackages(com.tencent.mm.storage)
        //   + usingEqStrings("MicroMsg.MsgInfoStorage", "protect:c2c msg should not here")
        // 备:WeKit WeMessageApi.methodMsgInfoStorageInsertMessage ——
        //   declaredClass(MsgInfoStorage) + usingEqStrings("MsgInfo processAddMsg insert db error")
        // 两条都是「把 MsgInfo 写进存储」的入口,参数[0] 均为 MsgInfo;主备都挂钩,
        // 同一条消息可能先后经过两条路径,HookEntry 按 msgId 去重,只分发一次。
        runCatching {
            val infoName = msgInfoClass?.name
            val storageName = msgInfoStorageClass?.name
            val primary = resolver.findMethods(
                loader,
                strings = emptySet(),
                eqStrings = setOf("MicroMsg.MsgInfoStorage", "protect:c2c msg should not here"),
                onlyPackages = listOf("com.tencent.mm.storage")
            )
            msgInsertMethod = pickInsertMethod(primary, infoName, storageName)
            Logger.i("Targets: 消息入库方法(主)=$msgInsertMethod")
        }.onFailure { Logger.w("Targets: 消息入库方法(主)定位失败: $it") }

        runCatching {
            val infoName = msgInfoClass?.name
            val storageName = msgInfoStorageClass?.name
            val secondary = if (storageName != null) resolver.findMethods(
                loader,
                strings = emptySet(),
                eqStrings = setOf("MsgInfo processAddMsg insert db error"),
                declaredClassName = storageName
            ) else emptyList()
            msgStorageInsertMethod = pickInsertMethod(secondary, infoName, storageName)
                ?.takeIf { it != msgInsertMethod }
            Logger.i("Targets: 消息入库方法(备)=$msgStorageInsertMethod")
        }.onFailure { Logger.w("Targets: 消息入库方法(备)定位失败: $it") }

        // ---- NetSceneSendMsg 类 + 构造器 ----
        // 类依据:WeKit WeMessageApi.classNetSceneSendMsg —— 类内存在 paramCount=1 且
        //   usingStrings("MicroMsg.NetSceneSendMsg", "markMsgFailed for id:%d") 的方法
        // 构造器依据:WeKit WeMessageApi.ctorNetSceneSendMsg —— declaredClass(同上)
        //   + usingEqStrings("MicroMsg.NetSceneSendMsg", "[mergeMsgSource] rawSource:%s args is null:%s flag:%s")
        //   + addAnyOf 两组参数:(String,String,int,int,Object) / (String,String,int,int,Object,String)
        // 风险:8.0.80 若 mergeMsgSource 日志文案或构造器参数再变,此类与构造器会同时失配,
        // sendText 整体失效(不影响消息分发与插件加载)。
        runCatching {
            val name = resolver.findClassName(
                strings = emptySet(),
                methodStrings = setOf("MicroMsg.NetSceneSendMsg", "markMsgFailed for id:%d"),
                methodParamCount = 1
            )
            if (name != null) {
                sendMsgClass = loader.loadClass(name)
                val ctors = resolver.findConstructors(
                    loader,
                    declaredClassName = name,
                    strings = emptySet(),
                    eqStrings = setOf("MicroMsg.NetSceneSendMsg", "[mergeMsgSource] rawSource:%s args is null:%s flag:%s")
                )
                sendMsgCtor = ctors.firstOrNull { c ->
                    c.parameterTypes.map { it.name } ==
                        listOf("java.lang.String", "java.lang.String", "int", "int", "java.lang.Object")
                } ?: ctors.firstOrNull { c ->
                    c.parameterTypes.map { it.name } ==
                        listOf("java.lang.String", "java.lang.String", "int", "int", "java.lang.Object", "java.lang.String")
                } ?: ctors.firstOrNull()
            }
            Logger.i("Targets: NetSceneSendMsg 类=$name 构造器=$sendMsgCtor")
        }.onFailure { Logger.w("Targets: NetSceneSendMsg 定位失败: $it") }

        // ---- NetSceneQueue 类 + 入队方法 ----
        // 基类依据:WeKit WeMessageApi.classNetSceneBase ——
        //   usingEqStrings("scene security verification not passed, type=")
        // 队列类依据:WeKit WeMessageApi.classNetSceneQueue ——
        //   searchPackages(com.tencent.mm.modelbase) + 类内 paramCount=2 且
        //   usingStrings("worker thread has not been se", "MicroMsg.NetSceneQueue") 的方法
        //   (第一条是截断串,只能包含匹配,不能用等值)
        // 入队方法依据:WeKit WeMessageApi.methodPostToQueue —— declaredClass(队列类)
        //   + paramTypes(NetSceneBase) + returnType boolean + usingNumbers(0);
        //   数字常量是 WeKit 用来区分同签名方法的结构特征,命中不到时退回纯签名匹配。
        runCatching {
            val baseName = resolver.findClassName(
                strings = emptySet(),
                eqStrings = setOf("scene security verification not passed, type=")
            )
            val queueName = resolver.findClassName(
                strings = emptySet(),
                onlyPackages = listOf("com.tencent.mm.modelbase"),
                methodStrings = setOf("worker thread has not been se", "MicroMsg.NetSceneQueue"),
                methodParamCount = 2
            )
            if (queueName != null) {
                netSceneQueueClass = loader.loadClass(queueName)
                if (baseName != null) {
                    queuePostMethod = resolver.findMethods(
                        loader,
                        strings = emptySet(),
                        declaredClassName = queueName,
                        paramTypeNames = listOf(baseName),
                        returnTypeName = "boolean",
                        usingNumbers = setOf(0)
                    ).firstOrNull() ?: resolver.findMethods(
                        loader,
                        strings = emptySet(),
                        declaredClassName = queueName,
                        paramTypeNames = listOf(baseName),
                        returnTypeName = "boolean"
                    ).firstOrNull()
                }
            }
            Logger.i("Targets: NetSceneQueue 类=$queueName post=$queuePostMethod base=$baseName")
        }.onFailure { Logger.w("Targets: NetSceneQueue 定位失败: $it") }

        // ---- ChatFooter 发送方法(onClickSendBtn 分发点) ----
        // 依据:WeKit WeChatInputBarMenuApi.methodSendMessage ——
        //   searchPackages(com.tencent.mm.pluginsdk.ui.chat)
        //   + usingEqStrings("MicroMsg.ChatFooter", "send msg onClick")
        // 风险:发送按钮的点击处理在新版里最容易被 Mvvm 化重构,是 8.0.80 上的高风险点之一;
        // 失配只影响 onClickSendBtn 回调,当前会话识别走 CurrentConversation 的 setUserName
        // 反射(不依赖本目标)。
        runCatching {
            chatFooterSendMethod = resolver.findMethods(
                loader,
                strings = emptySet(),
                eqStrings = setOf("MicroMsg.ChatFooter", "send msg onClick"),
                onlyPackages = listOf("com.tencent.mm.pluginsdk.ui.chat")
            ).firstOrNull()
            Logger.i("Targets: ChatFooter 发送方法=$chatFooterSendMethod")
        }.onFailure { Logger.w("Targets: ChatFooter 发送方法定位失败: $it") }

        // ---- MMKernel 链(getLoginWxid 用,尽力而为) ----
        // 依据:WeKit WeDatabaseApi —— classMmKernel:
        //   usingEqStrings("MicroMsg.MMKernel", "Kernel not null, has initialized.")
        // classCoreStorage:usingEqStrings("MMKernel.CoreStorage",
        //   "CheckData path[%s] blocksize:%s blockcount:%s availcount:%s")
        // classConfigStorage:searchPackages(com.tencent.mm.storage)
        //   + usingEqStrings("MicroMsg.ConfigStorage", "shouldProcessEvent db is close :%s")
        // 实际取存储实例走 SelfInfo 里的结构反射(按返回类型找方法),不依赖混淆方法名。
        runCatching {
            val kernel = resolver.findClassName(
                strings = emptySet(),
                eqStrings = setOf("MicroMsg.MMKernel", "Kernel not null, has initialized.")
            )
            if (kernel != null) mmKernelClass = loader.loadClass(kernel)
            val core = resolver.findClassName(
                strings = emptySet(),
                eqStrings = setOf("MMKernel.CoreStorage", "CheckData path[%s] blocksize:%s blockcount:%s availcount:%s")
            )
            if (core != null) coreStorageClass = loader.loadClass(core)
            val config = resolver.findClassName(
                strings = emptySet(),
                eqStrings = setOf("MicroMsg.ConfigStorage", "shouldProcessEvent db is close :%s"),
                onlyPackages = listOf("com.tencent.mm.storage")
            )
            if (config != null) configStorageClass = loader.loadClass(config)
            Logger.i("Targets: MMKernel=$kernel CoreStorage=$core ConfigStorage=$config")
        }.onFailure { Logger.w("Targets: MMKernel 链定位失败: $it") }

        // ---- 服务链(路 B:WeChatSender 取 MsgInfoStorage 的兜底链) ----
        // getService 依据:WeKit WeServiceApi.methodServiceManagerGetService ——
        //   静态、单参 Class、usingEqStrings("calling getService(...)")。
        // StorageFeatureService 类依据:WeKit WeServiceApi.classStorageFeatureService ——
        //   searchPackages(com.tencent.mm.plugin.messenger.foundation),类内分别有方法
        //   返回「使用 ("MicroMsg.MsgInfoStorage", "deleted dirty msg ,count is %d")
        //   的类」与「使用 ("PRAGMA table_info( rconversation)") 的类」,即该服务能
        //   交出 MsgInfoStorage 与会话存储;WeKit 还要求第三个返回 contact_ext 存储
        //   的方法,这里只取与本用途直接相关的两组,避免多一组条件多一份失配风险。
        runCatching {
            val found = resolver.findMethods(
                loader,
                strings = emptySet(),
                eqStrings = setOf("calling getService(...)"),
                paramTypeNames = listOf("java.lang.Class")
            )
            serviceManagerGetServiceMethod =
                found.firstOrNull { Modifier.isStatic(it.modifiers) && it.parameterCount == 1 }
                    ?: found.firstOrNull()
            Logger.i("Targets: 服务管理 getService=$serviceManagerGetServiceMethod")
        }.onFailure { Logger.w("Targets: 服务管理 getService 定位失败: $it") }

        runCatching {
            val names = resolver.findClassNamesByMethodReturnTypeStrings(
                onlyPackages = listOf("com.tencent.mm.plugin.messenger.foundation"),
                methodReturnEqStrings = listOf(
                    setOf("MicroMsg.MsgInfoStorage", "deleted dirty msg ,count is %d"),
                    setOf("PRAGMA table_info( rconversation)")
                )
            )
            val name = names.firstOrNull()
            if (name != null) storageFeatureServiceClass = loader.loadClass(name)
            Logger.i("Targets: StorageFeatureService 类=$name 候选数=${names.size}")
        }.onFailure { Logger.w("Targets: StorageFeatureService 类定位失败: $it") }
    }
}
