package simple.hook.webox.core

import android.app.Activity
import android.content.Context
import android.content.DialogInterface
import android.view.View
import java.lang.reflect.Constructor
import java.lang.reflect.Field
import java.lang.reflect.Method
import java.lang.reflect.Modifier
import org.luckypray.dexkit.result.FieldUsingType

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
 * `[WeBox] Targets:` 各行确认命中情况(见 README「兼容性与验证」)。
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

    // 撤回消息
    var revokeMsgClass: Class<*>? = null
        private set
    var revokeMsgCtor: Constructor<*>? = null
        private set

    // 发视频(ImportMultiVideo 线程类)
    var importMultiVideoClass: Class<*>? = null
        private set

    // 发图片(ImgUpload 特性服务路线,同 WeKit WeMessageApi.sendImage)
    var mvvmBaseClass: Class<*>? = null
        private set
    var imageTaskClass: Class<*>? = null
        private set
    var imageServiceImplClass: Class<*>? = null
        private set
    var imageSendMethod: Method? = null
        private set

    // AppMsg 信封发送(引用消息用,同 WeKit WeAppMsgApi.sendAppMsgObject)
    var appMessageClass: Class<*>? = null
        private set
    var appMsgSendMethod: Method? = null
        private set

    // 引用消息发送(原生引用,同 WeKit WeMessageApi.sendNativeQuote 的目标组)
    var quoteMsgItemClass: Class<*>? = null
        private set
    var quoteRelationClass: Class<*>? = null
        private set
    var quoteRelationInsertMethod: Method? = null
        private set
    var quoteNormalizeTypeMethod: Method? = null
        private set
    var quoteMsgSourceMethod: Method? = null
        private set
    var quoteStorageGetterMethod: Method? = null
        private set
    var quoteAppTitleField: Field? = null
        private set
    var quoteAppTypeField: Field? = null
        private set
    var quoteAppItemField: Field? = null
        private set

    // 登录信息(MMKernel 链)
    var mmKernelClass: Class<*>? = null
        private set
    var coreStorageClass: Class<*>? = null
        private set
    var configStorageClass: Class<*>? = null
        private set

    // 主库句柄(WeKit WeDatabaseApi 同款链路:MMKernel.getStorage() → CoreStorage
    // → SqliteDB wrapper 字段 → wrapper 无参方法返回正规 SQLiteDatabase)
    /** MMKernel 的静态无参 getStorage 方法(返回 CoreStorage)。 */
    var mmKernelGetStorageMethod: Method? = null
        private set
    /** SqliteDB wrapper 类(CoreStorage 里持有它的字段)。 */
    var sqliteDbWrapperClass: Class<*>? = null
        private set

    // 发表情(EmojiMgrImpl 路线,同 WeKit WeServiceApi + WeMessageApi.sendEmoji)
    var emojiMgrImplClass: Class<*>? = null
        private set
    var emojiInfoStorageClass: Class<*>? = null
        private set
    var emojiStorageMgrClass: Class<*>? = null
        private set
    var emojiFeatureServiceClass: Class<*>? = null
        private set
    /** EmojiInfo 类:未混淆固定名 com.tencent.mm.storage.emotion.EmojiInfo。 */
    var emojiInfoClass: Class<*>? = null
        private set
    /** EmojiInfo 上构造/更新表情信息的方法(save emoji thumb error 所在)。 */
    var emojiSaveThumbMethod: Method? = null
        private set

    // 发语音(VoiceLogic + SceneVoiceService 路线,同 WeKit WeMessageApi.sendVoice)
    var voiceLogicClass: Class<*>? = null
        private set
    var sceneVoiceServiceClass: Class<*>? = null
        private set
    var voiceGetAmrFullPathMethod: Method? = null
        private set
    var voiceStartRecvAndSendMethod: Method? = null
        private set
    var voiceRunMethod: Method? = null
        private set
    /** VFS 文件操作类(语音文件拷贝优先走它,失败退回普通文件 IO)。 */
    var vfsClass: Class<*>? = null
        private set
    /** 路径拼装工具类(语音目标路径生成,结构定位,见 resolveAll 注释)。 */
    var voicePathUtilClass: Class<*>? = null
        private set

    // 拍一拍(PatMsgExtension 服务 + NetSceneSendPat,同 WeKit WeMessageApi.sendPat)
    var patMsgExtensionClass: Class<*>? = null
        private set
    var netSceneSendPatCtor: Constructor<*>? = null
        private set

    // 媒体消息/分享(sendMediaMsg 与 share* 家族共用的静态发送方法,
    // 同 WeKit WeMessageApi.methodShareFile:纯参数签名定位,无特征串)
    var shareFileMethod: Method? = null
        private set

    // 通过好友申请(NetSceneVerifyUser,同 WeKit WeContactApi.verifyUser)
    var verifyUserCtor: Constructor<*>? = null
        private set

    // 群成员管理(同 WeKit WeGroupApi:加人/删人/邀请三个 NetScene 构造器)
    var addChatroomMemberCtor: Constructor<*>? = null
        private set
    var delChatroomMemberCtor: Constructor<*>? = null
        private set
    var inviteChatroomMemberCtor: Constructor<*>? = null
        private set

    // 修改好友标签(NetSceneModifyContactLabelList + 标签 protobuf 对象,
    // 同 WeKit WeContactLabelApi.modifyLabel)
    var modifyContactLabelListCtor: Constructor<*>? = null
        private set
    var contactLabelPbClass: Class<*>? = null
        private set

    // AppMsg XML 解析方法(密文/接龙/小程序等 XML 信封组装,同 WeKit
    // WeAppMsgApi.methodParseXml:AppMessage 内容类自身的静态解析方法)
    var appMsgParseXmlMethod: Method? = null
        private set

    // 朋友圈上传(UploadPackHelper 路线,同 WeKit WeMomentsApi 的
    // classUploadPackHelper 一组目标:postText / postTextAndImages2 用)
    var snsUploadPackHelperClass: Class<*>? = null
        private set
    var snsUploadPackHelperCtor: Constructor<*>? = null
        private set
    var snsSetContentDesMethod: Method? = null
        private set
    var snsSetSdkIdMethod: Method? = null
        private set
    var snsSetSdkAppNameMethod: Method? = null
        private set
    var snsSetUploadListMethod: Method? = null
        private set
    var snsCommitMethod: Method? = null
        private set
    /** setUploadList 的列表元素类(postTextAndImages2 按 (路径, 2) 构造)。 */
    var snsMediaObjClass: Class<*>? = null
        private set

    // 朋友圈存储层删除感知(依据:WXEntry 开源内核源码实证 —— 8.0.80
    // 删帖不走 WCDB SQLiteDatabase,走 SnsInfoStorage.delete(long) 与其
    // 父类链上的 SnsSqliteDB 包装层;WXEntry 记的 storage 类名/实例入口
    // 都是混淆名、会漂移,只作日志对照,定位一律签名+结构,见 resolveAll
    // 末尾「朋友圈存储层」定位块)
    /** SnsInfoStorage 类(声明 delete(long)->boolean 的那个)。 */
    var snsInfoStorageClass: Class<*>? = null
        private set
    /** SnsInfoStorage 的删帖入口:delete(long snsId)->boolean。 */
    var snsInfoStorageDeleteMethod: Method? = null
        private set
    /** SnsSqliteDB 包装层的声明类(在 storage 父类链上,指纹校验命中处)。 */
    var snsDbWrapperClass: Class<*>? = null
        private set
    /** 包装层 delete(String,String,String[])->int(签名与 WCDB 版不同)。 */
    var snsDbWrapperDeleteMethod: Method? = null
        private set
    /** 包装层 execSQL(String,String)->boolean 与 execSQL(String,String,Object[])->boolean。 */
    var snsDbWrapperExecSqlMethods: List<Method> = emptyList()
        private set

    // 收款消息分发方法(onRecvPayMsg,同 WeKit JavaScriptingHook.methodPayMsg)
    var payMsgMethod: Method? = null
        private set

    // 菜单注入(第五批 UI 家族,定位全部移植 WeKit features/api/ui 三个 Api;
    // 挂载与分发在 WeChatUiHooks,注册收集在 PluginHost/ApiBridge)
    /** 聊天消息长按菜单构建方法(ChattingItem 建菜单,args[0]=菜单对象,args[1]=条目 View)。 */
    var chatMenuCreateMethod: Method? = null
        private set
    /** 聊天消息长按菜单选中方法(args[0]=android.view.MenuItem)。 */
    var chatMenuSelectMethod: Method? = null
        private set
    /** 主页加号菜单构建方法(PlusSubMenuHelper 组装菜单项列表)。 */
    var homeMenuAddMethod: Method? = null
        private set
    /** 主页加号菜单点击处理方法(args[2]=点击位置)。 */
    var homeMenuClickMethod: Method? = null
        private set
    /** 主页菜单项数据类(字段 String,int,int,int,String 共 5 个)。 */
    var homeMenuItemDataClass: Class<*>? = null
        private set
    /** 主页菜单项包装类(字段 boolean + 数据类)。 */
    var homeMenuItemWrapperClass: Class<*>? = null
        private set
    /** 会话列表长按菜单构建方法(ConversationLongClickListener.onCreateContextMenu)。 */
    var conversationMenuCreateMethod: Method? = null
        private set
    /** 会话列表长按菜单选中方法(args[0]=android.view.MenuItem)。 */
    var conversationMenuSelectMethod: Method? = null
        private set

    // 会话 UI 状态 + 微信对话框(第六批 UI 家族扩容,定位移植 WeKit
    // WeConversationApi / WeAlertDialogApi;实例与调用在
    // WeChatConversationState,MMAlert 调用在 WeChatUiExt)
    /** 会话存储类(ConversationStorage,持有 rconversation 的置顶/已读方法)。 */
    var conversationStorageClass: Class<*>? = null
        private set
    /** 清除某会话未读方法(updateUnreadByTalker,实例方法,参数 (String))。 */
    var convUpdateUnreadMethod: Method? = null
        private set
    /** 查询会话是否置顶方法(isPlacedTop,实例方法,参数 (String) 返回 boolean)。 */
    var convIsPlacedTopMethod: Method? = null
        private set
    /** 置顶会话方法(setPlacedTop,实例方法,参数 (String))。 */
    var convSetPlacedTopMethod: Method? = null
        private set
    /** 取消置顶方法(unSetPlacedTop,实例方法,参数 (String))。 */
    var convUnSetPlacedTopMethod: Method? = null
        private set
    /** 删除会话方法(delChatContact,实例方法,参数 (String) 返回 void;第八批)。 */
    var convDeleteMethod: Method? = null
        private set
    /** 联系人免打扰开启方法(ContactStorageLogic 静态方法,参数 (联系人桩, boolean))。 */
    var convSetDndMethod: Method? = null
        private set
    /** 联系人免打扰关闭方法(同上,另一特征串)。 */
    var convSetNoDndMethod: Method? = null
        private set
    /** 微信自带对话框类 MMAlert(判据见 [mmAlertMatchLevel],方法与类同批定位)。 */
    var mmAlertClass: Class<*>? = null
        private set
    /** MMAlert 的静态弹窗方法(与 [mmAlertClass] 同批定位,调用侧 WeChatUiExt 直接用)。 */
    var mmAlertMethod: Method? = null
        private set

    // 聊天条目绑定(第七批聊天界面家族,定位移植 WeKit
    // WeChatMessageViewApi / WeMessageApi;挂载与分发在
    // WeChatChatItemHooks,回调分发在 PluginHost.dispatchBindChatItem)
    /** 聊天条目绑定方法(MvvmChattingItem 的 onBindView,hookAfter 取 args[0]=holder、args[2]=位置)。 */
    var chatItemBindMethod: Method? = null
        private set
    /** 聊天数据适配器类(ChattingDataAdapterV3;绑定方法 thisObject 上按此类型取字段,调其 getItem(位置) 得 MsgInfo 实例)。 */
    var chattingDataAdapterClass: Class<*>? = null
        private set

    // 会话列表条目绑定(第九批 G,定位移植 WeKit
    // WeConversationListViewApi;挂载与分发在
    // WeChatConversationItemHooks,回调分发在
    // PluginHost.dispatchBindConversationItem)
    /** 会话列表绑定方法(ListView 路径:MvvmConversationAdapter 的 getView(int, View, ViewGroup),旧 ConversationWithCacheAdapter 兜底;hookAfter 取 result=条目根 View、args[0]=位置)。 */
    var conversationGetViewMethod: Method? = null
        private set
    /** 会话列表绑定方法(RecyclerView 路径:ConversationRecyclerAdapter 的绑定方法,参数 (holder, ?, int, int, boolean, List);hookAfter 取 args[0]=holder、args[2]=位置)。 */
    var conversationRecyclerBindMethod: Method? = null
        private set

    // 红包领取页(第八批红包面,定位移植 WeKit AutoOpenRedPackets 的
    // classLuckyMoneyNotHookReceiveUI:usingEqStrings
    // ("LuckyMoneyNotHookReceiveUI") 圈类;打开方式见 WeChatRedPacket)
    /** 红包领取页 Activity 类(宿主 LuckyMoneyNotHookReceiveUI)。 */
    var luckyMoneyReceiveUiClass: Class<*>? = null
        private set

    @Volatile
    var resolved = false
        private set

    /** MMAlert 定位命中项(类 + 方法 + 命中级别,见 [mmAlertMatchLevel])。 */
    private class MmAlertHit(val cls: Class<*>, val method: Method, val level: Int)

    /**
     * MMAlert 静态弹窗方法的命中级别(定位与调用侧 WeChatUiExt 共用
     * 同一套判据,只认静态方法):
     * - 1 = (a) WeKit WeAlertDialogApi 原形态:(Context, String,
     *   String, String, String, OnClickListener, OnClickListener)。
     *   WeKit 源码逐字核对:它以 reflekt firstMethod 按
     *   (Context::class, BString, BString, BString, BString,
     *   OnClickListener, OnClickListener) 挑方法,BString 经核即
     *   String::class.java(WeKit utils/reflection/Classes.kt:37),
     *   不是 CharSequence 别名;实参序为 (ctx, content, title,
     *   okText, cancelText, okListener, cancelListener)。
     * - 2 = (b) 等价放宽:7 参、首参 Context、末两参 OnClickListener,
     *   中间 4 个文本参为 String/CharSequence 混排。
     * - 3 = (c) 宽松形态:6–8 参、首参为 Context 或其子类(如
     *   Activity)、含至少 2 个 OnClickListener,其余参数只允许
     *   String/CharSequence/int/boolean。
     * 0 = 不命中。方法集合经 [Reflect.allMethods] 沿父类链收集:
     * 声明在父类上或非 public 的静态方法同样参与(reflekt 亦穿透
     * 查找);二修只查本类 declaredMethods 且要求 public + 精确
     * String 签名,真机 8.0.80 候选类 1 个却 0 命中,故本轮三修。
     */
    fun mmAlertMatchLevel(m: Method): Int {
        if (!Modifier.isStatic(m.modifiers)) return 0
        val p = m.parameterTypes
        val listener = DialogInterface.OnClickListener::class.java
        val ctx = Context::class.java
        val str = String::class.java
        val cs = CharSequence::class.java
        if (p.size == 7 && p[0] == ctx && p[5] == listener && p[6] == listener) {
            if ((1..4).all { p[it] == str }) return 1
            if ((1..4).all { p[it] == str || p[it] == cs }) return 2
        }
        if (p.size in 6..8 && ctx.isAssignableFrom(p[0]) &&
            p.count { it == listener } >= 2 &&
            p.drop(1).all {
                it == str || it == cs || it == listener ||
                    it == Integer.TYPE || it == Integer::class.java ||
                    it == java.lang.Boolean.TYPE || it == java.lang.Boolean::class.java
            }
        ) return 3
        return 0
    }

    /**
     * 在 [cls](含父类链)里按 [mmAlertMatchLevel] 挑 MMAlert 弹窗
     * 方法:级别低者优先,同级取参数个数最接近 7 的。定位与调用
     * 共用,不要另写一份判据。
     */
    fun pickMmAlertMethod(cls: Class<*>): Method? =
        Reflect.allMethods(cls)
            .mapNotNull { m -> mmAlertMatchLevel(m).takeIf { it > 0 }?.let { lv -> m to lv } }
            .minWithOrNull(
                compareBy({ it.second }, { kotlin.math.abs(it.first.parameterCount - 7) })
            )?.first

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

        // ---- 主库句柄链(DbCapture 取正规 SQLiteDatabase 用) ----
        // getStorage 依据:WeKit WeDatabaseApi.methodGetStorage ——
        //   declaredClass(MMKernel) + PUBLIC/STATIC + paramCount=0
        //   + usingStrings("mCoreStorage not initialized!")(包含匹配)。
        // SqliteDB wrapper 依据:WeKit WeDatabaseApi.classSqliteDbWrapper ——
        //   usingEqStrings("MicroMsg.SqliteDB", "sql is null ")(第二串末尾带空格)。
        runCatching {
            val kernelName = mmKernelClass?.name
            val coreName = coreStorageClass?.name
            if (kernelName != null) {
                mmKernelGetStorageMethod = resolver.findMethods(
                    loader,
                    strings = setOf("mCoreStorage not initialized!"),
                    declaredClassName = kernelName
                ).firstOrNull { m ->
                    Modifier.isStatic(m.modifiers) && m.parameterCount == 0 &&
                        (coreName == null || m.returnType.name == coreName)
                } ?: resolver.findMethods(
                    loader,
                    strings = emptySet(),
                    declaredClassName = kernelName
                ).firstOrNull { m ->
                    // 兜底:特征串失配时纯结构挑(静态无参、返回 CoreStorage 类)
                    Modifier.isStatic(m.modifiers) && m.parameterCount == 0 &&
                        coreName != null && m.returnType.name == coreName
                }
            }
            Logger.i("Targets: MMKernel getStorage=$mmKernelGetStorageMethod")
        }.onFailure { Logger.w("Targets: MMKernel getStorage 定位失败: $it") }

        runCatching {
            val name = resolver.findClassName(
                strings = emptySet(),
                eqStrings = setOf("MicroMsg.SqliteDB", "sql is null ")
            )
            if (name != null) sqliteDbWrapperClass = loader.loadClass(name)
            Logger.i("Targets: SqliteDB wrapper 类=$name")
        }.onFailure { Logger.w("Targets: SqliteDB wrapper 类定位失败: $it") }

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

        // ---- NetSceneRevokeMsg 类 + 构造器(撤回消息) ----
        // 类依据:WeKit WeMessageApi.ctorNetSceneRevokeMsg ——
        //   searchPackages(com.tencent.mm.modelsimple)
        //   + usingEqStrings("MicroMsg.NetSceneRevokeMsg")。
        // 构造器改纯结构挑:参数 (MsgInfo, String 提示串, String)。旧实现要求
        // 构造器自身带 "MicroMsg.NetSceneRevokeMsg" 等值串,8.0.80 真机实证
        // 类命中(com.tencent.mm.modelsimple.a1)但构造器=null——该串在类内
        // 其它方法上,不在 <init> 里,故不再对构造器加字符串条件;发送时
        // 提示串传 "你撤回了一条消息"(同 WeKit revokeMsg)。使用时
        // WeChatMediaSender 还有一层反射枚举兜底。
        runCatching {
            val name = resolver.findClassName(
                strings = emptySet(),
                eqStrings = setOf("MicroMsg.NetSceneRevokeMsg"),
                onlyPackages = listOf("com.tencent.mm.modelsimple")
            )
            if (name != null) {
                revokeMsgClass = loader.loadClass(name)
                val infoName = msgInfoClass?.name
                val ctors = revokeMsgClass!!.declaredConstructors
                    .filter { it.parameterCount == 3 }
                revokeMsgCtor = ctors.firstOrNull { c ->
                    infoName != null && c.parameterTypes[0].name == infoName &&
                        c.parameterTypes[1] == String::class.java &&
                        c.parameterTypes[2] == String::class.java
                } ?: ctors.firstOrNull { c ->
                    c.parameterTypes[1] == String::class.java &&
                        c.parameterTypes[2] == String::class.java
                } ?: ctors.firstOrNull()
                revokeMsgCtor?.isAccessible = true
                // 8.0.80 上该类有多个 3 参重载(经典形与 d1 形并存),
                // 定位时把全部重载打出来:发送侧按形态自适应,真机日志
                // 才能看到到底是哪一形被挑中(2026-11-29 实证:只打
                // 挑中的那一个,出问题时根本不知道还有别的重载)。
                val all3 = revokeMsgClass!!.declaredConstructors
                    .filter { it.parameterCount == 3 }
                    .joinToString { c ->
                        c.parameterTypes.joinToString(prefix = "(", postfix = ")") { it.name }
                    }
                Logger.i("Targets: NetSceneRevokeMsg 全部 3 参构造器: $all3")
            }
            Logger.i("Targets: NetSceneRevokeMsg 类=$name 构造器=$revokeMsgCtor")
        }.onFailure { Logger.w("Targets: NetSceneRevokeMsg 定位失败: $it") }

        // ---- ImportMultiVideo 类(发视频) ----
        // 主依据:WeKit WeMessageApi.classImportMultiVideo ——
        //   usingEqStrings("MicroMsg.GetVideoMetadata", "get video file name, dataString ")
        //   (第二串末尾带空格,与 WeKit 原文一致)。该类是 Thread 子类,构造后 start()
        //   即走微信自己的视频导入+发送流程。
        // 8.0.80 真机实证等值串全灭(类=null),补两级兜底:
        //   备 1:只用 "get video file name" 单串包含匹配(TAG 串可能改版/被裁);
        //   备 2:纯结构 —— 枚举全部 7 参构造器,按 WeKit 的实例化形态
        //     (Application, List, null, String, int, null, Boolean) 过滤参数表,
        //     再反射校验声明类确为 Thread 子类且构造器可实例化出 Thread。
        runCatching {
            var name = resolver.findClassName(
                strings = emptySet(),
                eqStrings = setOf("MicroMsg.GetVideoMetadata", "get video file name, dataString ")
            )
            if (name == null) {
                name = resolver.findClassName(strings = setOf("get video file name"))
                if (name != null) Logger.i("Targets: ImportMultiVideo 单串包含匹配命中=$name")
            }
            if (name == null) {
                val candidates = resolver.findInitMethodData(paramCount = 7).filter { md ->
                    val p = md.paramTypeNames
                    p.size == 7 &&
                        (p[0] == "android.app.Application" || p[0] == "android.content.Context") &&
                        (p[1] == "java.util.List" || p[1] == "java.util.ArrayList" ||
                            p[1] == "java.util.Collection") &&
                        p[3] == "java.lang.String" &&
                        (p[4] == "int" || p[4] == "java.lang.Integer") &&
                        (p[6] == "java.lang.Boolean" || p[6] == "boolean")
                }
                Logger.i("Targets: ImportMultiVideo 结构候选=${candidates.map { it.declaredClassName }}")
                for (md in candidates) {
                    val cls = runCatching { loader.loadClass(md.declaredClassName) }.getOrNull()
                        ?: continue
                    if (!Thread::class.java.isAssignableFrom(cls)) continue
                    val ctorOk = cls.declaredConstructors.any { c ->
                        c.parameterCount == 7 &&
                            java.util.List::class.java.isAssignableFrom(c.parameterTypes[1]) &&
                            c.parameterTypes[3] == String::class.java
                    }
                    if (ctorOk) {
                        name = md.declaredClassName
                        break
                    }
                }
                if (name != null) Logger.i("Targets: ImportMultiVideo 结构定位命中=$name")
            }
            if (name != null) importMultiVideoClass = loader.loadClass(name)
            Logger.i("Targets: ImportMultiVideo 类=$name")
        }.onFailure { Logger.w("Targets: ImportMultiVideo 定位失败: $it") }

        // ---- 发图片组件(ImgUpload 特性服务) ----
        // 依据:WeKit WeMessageApi 的图片发送组件组 ——
        //   classMvvmBase:usingStrings("MicroMsg.Mvvm.MvvmPlugin", "onAccountInitialized start")
        //   classImageTask:usingStrings("msg_raw_img_send")
        //   classImageServiceImpl:usingStrings("MicroMsg.ImgUpload.MsgImgFeatureService")
        //     + superClass 为 MvvmPlugin 基类;服务接口取其第一个非内置接口,
        //     发送方法为 impl 上「单参、参数类型=任务类、返回类型名含 flow」的方法,
        //     任务对象最后一个 String 字段要置为 "media_generate_send_img"(均见
        //     WeChatMediaSender.sendImage 的注释)。
        runCatching {
            val mvvmName = resolver.findClassName(
                strings = setOf("MicroMsg.Mvvm.MvvmPlugin", "onAccountInitialized start")
            )
            if (mvvmName != null) mvvmBaseClass = loader.loadClass(mvvmName)
            val taskName = resolver.findClassName(strings = setOf("msg_raw_img_send"))
            if (taskName != null) imageTaskClass = loader.loadClass(taskName)
            val implNames = resolver.findClassNames(
                strings = setOf("MicroMsg.ImgUpload.MsgImgFeatureService")
            )
            val impls = implNames.mapNotNull {
                runCatching { loader.loadClass(it) }.getOrNull()
            }
            imageServiceImplClass = impls.firstOrNull { c ->
                generateSequence(c.superclass) { s -> s.superclass }
                    .any { it.name == mvvmName }
            } ?: impls.firstOrNull()
            val taskCls = imageTaskClass
            val impl = imageServiceImplClass
            if (taskCls != null && impl != null) {
                imageSendMethod = impl.declaredMethods.firstOrNull { m ->
                    m.parameterCount == 1 && m.parameterTypes[0] == taskCls &&
                        m.returnType.name.contains("flow", ignoreCase = true)
                }?.apply { isAccessible = true }
            }
            Logger.i(
                "Targets: 图片发送 mvvm=$mvvmName task=$taskName " +
                    "impl=${imageServiceImplClass?.name} send=$imageSendMethod"
            )
        }.onFailure { Logger.w("Targets: 图片发送组件定位失败: $it") }

        // ---- AppMessage 类 + AppMsgLogic 发送方法(引用消息的信封通道) ----
        // 依据:WeKit WeMessageApi.classAppMessage ——
        //   usingEqStrings("MicroMsg.AppMessage", "parse amessage xml failed")
        // WeKit WeAppMsgApi.methodSendAppMsg —— declaredClass 为 AppMsgLogic
        //   (usingStrings("MicroMsg.AppMsgLogic", "summerbig sendAppMsg attachFilePath")
        //   定位类)、静态、paramCount=6、首参为 AppMessage 内容类、次参 String;
        //   调用形如 invoke(null, contentObj, appId, title, toUser, url, thumbData),
        //   返回 Pair<状态码, 本地 msgId>(见 WeChatMediaSender.sendQuoteMsg)。
        runCatching {
            val appMsgName = resolver.findClassName(
                strings = emptySet(),
                eqStrings = setOf("MicroMsg.AppMessage", "parse amessage xml failed")
            )
            if (appMsgName != null) appMessageClass = loader.loadClass(appMsgName)
            val logicName = resolver.findClassName(
                strings = setOf("MicroMsg.AppMsgLogic", "summerbig sendAppMsg attachFilePath")
            )
            if (logicName != null && appMsgName != null) {
                val logicCls = loader.loadClass(logicName)
                appMsgSendMethod = Reflect.allMethods(logicCls).firstOrNull { m ->
                    Modifier.isStatic(m.modifiers) && m.parameterCount == 6 &&
                        m.parameterTypes[0].name == appMsgName &&
                        m.parameterTypes[1] == String::class.java
                }
            }
            Logger.i("Targets: AppMessage 类=$appMsgName 发送方法=$appMsgSendMethod")
        }.onFailure { Logger.w("Targets: AppMessage/发送方法定位失败: $it") }

        // ---- 引用消息发送目标组(原生引用) ----
        // 依据:WeKit WeMessageApi 的「原生引用文本发送」一组目标,全部由
        //   ChatFooter 里 PluginMsgQuote 的 compose 方法的结构推导得出:
        //   methodQuoteCompose —— declaredClass 为未混淆的
        //     com.tencent.mm.pluginsdk.ui.chat.ChatFooter、返回 boolean、
        //     usingEqStrings("MicroMsg.msgquote.PluginMsgQuote",
        //       "sendQuoteMsg result:%s msgId:%s result:%s", "msg is revoked!")
        //     + usingNumbers(57);
        //   classQuoteMsgItem —— 固定类名 com.tencent.mm.plugin.msgquote.model.MsgQuoteItem;
        //   classQuoteRelation —— usingStrings("MsgQute{field_msgId=", "field_quotedMsgTalker=");
        //   MsgQuoteStorage —— usingStrings("MicroMsg.msgquote.MsgQuoteStorage",
        //     "getMsgQuteByMsgId:%s"),其插入方法 = 参数为 relation 类、返回 boolean、
        //     且写 field_status 字段的那个;
        //   compose 的 usingFields(Write)落在 AppMessage 上的三个字段依次为
        //     标题(String)/类型(int)/引用条目(MsgQuoteItem 类型);
        //   compose 的 invokes 里:静态 (int)->int 为类型归一化方法、
        //     非静态 (MsgInfo)->String 为 msgSource 生成方法、
        //     非静态 ()->MsgQuoteStorage 为关系存储 getter。
        // 任一环缺失只让 sendQuoteMsg 不可用,不影响其他功能。
        runCatching {
            val infoName = msgInfoClass?.name
            val appMsgName = appMessageClass?.name
            val itemData = resolver.findClassDataList(
                classNameEq = "com.tencent.mm.plugin.msgquote.model.MsgQuoteItem"
            ).firstOrNull()
            if (itemData != null) quoteMsgItemClass = loader.loadClass(itemData.name)
            val relationData = resolver.findClassDataList(
                strings = setOf("MsgQute{field_msgId=", "field_quotedMsgTalker=")
            ).firstOrNull()
            if (relationData != null) quoteRelationClass = loader.loadClass(relationData.name)
            val storageData = resolver.findClassDataList(
                strings = setOf("MicroMsg.msgquote.MsgQuoteStorage", "getMsgQuteByMsgId:%s")
            ).firstOrNull()
            if (storageData != null && relationData != null) {
                quoteRelationInsertMethod = storageData.methods.firstOrNull { md ->
                    md.paramTypeNames == listOf(relationData.name) &&
                        md.returnTypeName == "boolean" &&
                        md.usingFields.any {
                            it.usingType == FieldUsingType.Write && it.field.name == "field_status"
                        }
                }?.let { runCatching { it.getMethodInstance(loader) }.getOrNull() }
            }
            val compose = resolver.findMethodDataList(
                declaredClassName = "com.tencent.mm.pluginsdk.ui.chat.ChatFooter",
                eqStrings = setOf(
                    "MicroMsg.msgquote.PluginMsgQuote",
                    "sendQuoteMsg result:%s msgId:%s result:%s",
                    "msg is revoked!"
                ),
                usingNumbers = setOf(57),
                returnTypeName = "boolean"
            ).firstOrNull()
            if (compose != null) {
                val itemName = quoteMsgItemClass?.name
                val writes = compose.usingFields
                    .filter { it.usingType == FieldUsingType.Write }
                    .map { it.field }
                    .distinctBy { it.descriptor }
                if (appMsgName != null) {
                    quoteAppTitleField = writes.firstOrNull {
                        it.className == appMsgName && it.typeName == "java.lang.String"
                    }?.let { runCatching { it.getFieldInstance(loader) }.getOrNull() }
                    quoteAppTypeField = writes.firstOrNull {
                        it.className == appMsgName && it.typeName == "int"
                    }?.let { runCatching { it.getFieldInstance(loader) }.getOrNull() }
                    if (itemName != null) {
                        quoteAppItemField = writes.firstOrNull {
                            it.className == appMsgName && it.typeName == itemName
                        }?.let { runCatching { it.getFieldInstance(loader) }.getOrNull() }
                    }
                }
                val invokes = compose.invokes.distinctBy { it.descriptor }
                quoteNormalizeTypeMethod = invokes.firstOrNull {
                    Modifier.isStatic(it.modifiers) &&
                        it.paramTypeNames == listOf("int") && it.returnTypeName == "int"
                }?.let { runCatching { it.getMethodInstance(loader) }.getOrNull() }
                if (infoName != null) {
                    quoteMsgSourceMethod = invokes.firstOrNull {
                        !Modifier.isStatic(it.modifiers) &&
                            it.paramTypeNames == listOf(infoName) &&
                            it.returnTypeName == "java.lang.String"
                    }?.let { runCatching { it.getMethodInstance(loader) }.getOrNull() }
                }
                val storageName = storageData?.name
                if (storageName != null) {
                    quoteStorageGetterMethod = invokes.firstOrNull {
                        !Modifier.isStatic(it.modifiers) && it.paramCount == 0 &&
                            it.returnTypeName == storageName
                    }?.let { runCatching { it.getMethodInstance(loader) }.getOrNull() }
                }
            }
            Logger.i(
                "Targets: 引用发送 item=${quoteMsgItemClass?.name} " +
                    "relation=${quoteRelationClass?.name} insert=$quoteRelationInsertMethod " +
                    "normalize=$quoteNormalizeTypeMethod srcGen=$quoteMsgSourceMethod " +
                    "storageGetter=$quoteStorageGetterMethod " +
                    "fields=${quoteAppTitleField?.name}/${quoteAppTypeField?.name}/${quoteAppItemField?.name}"
            )
        }.onFailure { Logger.w("Targets: 引用发送目标组定位失败: $it") }

        // ---- 发表情组件(EmojiMgrImpl 路线) ----
        // 依据:WeKit WeServiceApi ——
        //   classEmojiMgrImpl:usingEqStrings("MicroMsg.emoji.EmojiMgrImpl",
        //     "sendEmoji: context is null");
        //   classEmojiInfoStorage:usingEqStrings("MicroMsg.emoji.EmojiInfoStorage",
        //     "md5 is null or invalue. md5:%s");
        //   classEmojiStorageMgr:searchPackages(com.tencent.mm.storage)
        //     + usingEqStrings("MicroMsg.emoji.EmojiStorageMgr", "EmojiStorageMgr: %s");
        //   classEmojiFeatureService:searchPackages(com.tencent.mm.feature.emoji)
        //     + 类内方法 usingEqStrings("MicroMsg.EmojiFeatureService",
        //     "[onAccountInitialized]");
        //   methodSaveEmojiThumb:declaredClass 为未混淆的
        //     com.tencent.mm.storage.emotion.EmojiInfo
        //     + usingEqStrings("save emoji thumb error")。
        // 任一环缺失只让 sendEmoji 不可用,不影响其他功能。
        runCatching {
            val mgrName = resolver.findClassName(
                strings = emptySet(),
                eqStrings = setOf("MicroMsg.emoji.EmojiMgrImpl", "sendEmoji: context is null")
            )
            if (mgrName != null) emojiMgrImplClass = loader.loadClass(mgrName)
            val infoStorageName = resolver.findClassName(
                strings = emptySet(),
                eqStrings = setOf(
                    "MicroMsg.emoji.EmojiInfoStorage", "md5 is null or invalue. md5:%s"
                )
            )
            if (infoStorageName != null) emojiInfoStorageClass = loader.loadClass(infoStorageName)
            val storageMgrName = resolver.findClassName(
                strings = emptySet(),
                eqStrings = setOf("MicroMsg.emoji.EmojiStorageMgr", "EmojiStorageMgr: %s"),
                onlyPackages = listOf("com.tencent.mm.storage")
            )
            if (storageMgrName != null) emojiStorageMgrClass = loader.loadClass(storageMgrName)
            val featureName = resolver.findClassName(
                strings = emptySet(),
                onlyPackages = listOf("com.tencent.mm.feature.emoji"),
                methodEqStrings = setOf("MicroMsg.EmojiFeatureService", "[onAccountInitialized]")
            )
            if (featureName != null) emojiFeatureServiceClass = loader.loadClass(featureName)
            emojiInfoClass = runCatching {
                loader.loadClass("com.tencent.mm.storage.emotion.EmojiInfo")
            }.getOrNull()
            if (emojiInfoClass != null) {
                emojiSaveThumbMethod = resolver.findMethods(
                    loader,
                    strings = emptySet(),
                    eqStrings = setOf("save emoji thumb error"),
                    declaredClassName = "com.tencent.mm.storage.emotion.EmojiInfo"
                ).firstOrNull()
            }
            Logger.i(
                "Targets: 表情发送 mgr=$mgrName infoStorage=$infoStorageName " +
                    "storageMgr=$storageMgrName feature=$featureName " +
                    "info=${emojiInfoClass?.name} saveThumb=$emojiSaveThumbMethod"
            )
        }.onFailure { Logger.w("Targets: 表情发送组件定位失败: $it") }

        // ---- 发语音组件(VoiceLogic + SceneVoiceService 路线) ----
        // 依据:WeKit WeMessageApi ——
        //   classVoiceLogic:usingEqStrings("MicroMsg.VoiceLogic",
        //     "startRecord insert voicestg success");
        //   classSceneVoiceService:usingEqStrings("MicroMsg.SceneVoiceService",
        //     "//voicetrymore", "getVoiceService %s");
        //   methodGetAmrFullPath:usingEqStrings("getAmrFullPath cost: ");
        //   methodStartRecvAndSend:usingEqStrings("MicroMsg.SceneVoiceService",
        //     "Start Recv[%s] :%s", "Start Send :");
        //   methodRunVoiceService(allowFailure):paramCount=0
        //     + usingEqStrings("MicroMsg.SceneVoiceService", "run() %s");
        //   classVfs:usingStrings("MicroMsg.VFSFileOp",
        //     "Cannot resolve path or URI")(包含匹配)。
        // setVoice / 文件名生成 / 路径生成等细粒度方法不在此定位,改由
        // WeChatVoiceSender 在使用时按结构反射挑(同 revokeMsg 构造器的先例)。
        runCatching {
            val logicName = resolver.findClassName(
                strings = emptySet(),
                eqStrings = setOf("MicroMsg.VoiceLogic", "startRecord insert voicestg success")
            )
            if (logicName != null) voiceLogicClass = loader.loadClass(logicName)
            val svcName = resolver.findClassName(
                strings = emptySet(),
                eqStrings = setOf(
                    "MicroMsg.SceneVoiceService", "//voicetrymore", "getVoiceService %s"
                )
            )
            if (svcName != null) sceneVoiceServiceClass = loader.loadClass(svcName)
            voiceGetAmrFullPathMethod = resolver.findMethods(
                loader,
                strings = emptySet(),
                eqStrings = setOf("getAmrFullPath cost: ")
            ).firstOrNull()
            voiceStartRecvAndSendMethod = resolver.findMethods(
                loader,
                strings = emptySet(),
                eqStrings = setOf(
                    "MicroMsg.SceneVoiceService", "Start Recv[%s] :%s", "Start Send :"
                )
            ).firstOrNull()
            voiceRunMethod = resolver.findMethods(
                loader,
                strings = emptySet(),
                eqStrings = setOf("MicroMsg.SceneVoiceService", "run() %s"),
                paramCount = 0
            ).firstOrNull()
            val vfsName = resolver.findClassName(
                strings = setOf("MicroMsg.VFSFileOp", "Cannot resolve path or URI")
            )
            if (vfsName != null) vfsClass = loader.loadClass(vfsName)
            Logger.i(
                "Targets: 语音发送 logic=$logicName svc=$svcName " +
                    "amrPath=$voiceGetAmrFullPathMethod start=$voiceStartRecvAndSendMethod " +
                    "run=$voiceRunMethod vfs=$vfsName"
            )
        }.onFailure { Logger.w("Targets: 语音发送组件定位失败: $it") }

        // ---- 语音路径拼装工具类(结构定位) ----
        // 依据:WeKit WeMessageApi.classPathUtil ——
        //   searchPackages(com.tencent.mm.sdk.platformtools),类内存在
        //   public static (String, String, String, String, int) -> String 方法
        //   (WeKit pathGenMethod 的形态)。该类没有稳定特征串,只能结构定位;
        //   候选类的方法细节由 WeChatVoiceSender 使用时再按签名反射确认。
        runCatching {
            val name = resolver.findClassNameByMethodShape(
                onlyPackages = listOf("com.tencent.mm.sdk.platformtools"),
                paramTypeNames = listOf(
                    "java.lang.String", "java.lang.String", "java.lang.String",
                    "java.lang.String", "int"
                ),
                returnTypeName = "java.lang.String",
                staticRequired = true
            )
            if (name != null) voicePathUtilClass = loader.loadClass(name)
            Logger.i("Targets: 语音路径工具类=$name")
        }.onFailure { Logger.w("Targets: 语音路径工具类定位失败: $it") }

        // ---- 拍一拍组件(PatMsgExtension + NetSceneSendPat) ----
        // 依据:WeKit WeMessageApi ——
        //   classPatMsgExtension:usingEqStrings("MicroMsg.PatMsgExtension",
        //     "insert pat msg %d %s %s");
        //   ctorNetSceneSendPat:类内 usingEqStrings("MicroMsg.NetSceneSendPat")
        //     + paramCount(4);实例化形态 (Pair, talker, pattedUser, 0),
        //     构造器再按 (android.util.Pair, String, String, int) 精确过滤。
        // 任一环缺失只让 sendPat 不可用。
        runCatching {
            val extName = resolver.findClassName(
                strings = emptySet(),
                eqStrings = setOf("MicroMsg.PatMsgExtension", "insert pat msg %d %s %s")
            )
            if (extName != null) patMsgExtensionClass = loader.loadClass(extName)
            val patName = resolver.findClassName(
                strings = emptySet(),
                eqStrings = setOf("MicroMsg.NetSceneSendPat")
            )
            if (patName != null) {
                val cls = loader.loadClass(patName)
                val ctors = cls.declaredConstructors.filter { it.parameterCount == 4 }
                netSceneSendPatCtor = ctors.firstOrNull { c ->
                    c.parameterTypes.map { it.name } == listOf(
                        "android.util.Pair", "java.lang.String", "java.lang.String", "int"
                    )
                } ?: ctors.firstOrNull()
                netSceneSendPatCtor?.isAccessible = true
            }
            Logger.i(
                "Targets: 拍一拍 ext=$extName scene=$patName ctor=$netSceneSendPatCtor"
            )
        }.onFailure { Logger.w("Targets: 拍一拍组件定位失败: $it") }

        // ---- 媒体消息发送方法(methodShareFile) ----
        // 依据:WeKit WeMessageApi.methodShareFile —— 纯 paramTypes 匹配:
        //   (com.tencent.mm.opensdk.modelmsg.WXMediaMessage, String, String,
        //    String, int, String),静态方法,调用形如
        //   invoke(null, mediaMessage, appId, "", talker, 3, null)。
        // 无特征串可用,命中多个时优先静态的;细粒度真伪由
        // WeChatExtraSender 调用失败日志兜底。
        runCatching {
            val methods = resolver.findMethodsByParamTypes(
                loader,
                listOf(
                    "com.tencent.mm.opensdk.modelmsg.WXMediaMessage",
                    "java.lang.String", "java.lang.String", "java.lang.String",
                    "int", "java.lang.String"
                )
            )
            shareFileMethod = methods.firstOrNull { Modifier.isStatic(it.modifiers) }
                ?: methods.firstOrNull()
            Logger.i("Targets: 媒体发送方法=$shareFileMethod 候选数=${methods.size}")
        }.onFailure { Logger.w("Targets: 媒体发送方法定位失败: $it") }

        // ---- NetSceneVerifyUser 构造器(通过好友申请) ----
        // 依据:WeKit WeContactApi.ctorNetSceneVerifyUser ——
        //   searchPackages(com.tencent.mm.pluginsdk.model)
        //   + usingEqStrings("MicroMsg.NetSceneVerifyUser.dkverify",
        //     "getLabelIdList, %s")。
        // 实例化形态(WeKit verifyUser):newInstance(3, userId, ticket, scene,
        //   "", privacy, null, null) —— 8 参,按 (int, String, String, int,
        //   String, int, ?, ?) 结构过滤。
        runCatching {
            val name = resolver.findClassName(
                strings = emptySet(),
                eqStrings = setOf("MicroMsg.NetSceneVerifyUser.dkverify", "getLabelIdList, %s"),
                onlyPackages = listOf("com.tencent.mm.pluginsdk.model")
            )
            if (name != null) {
                val cls = loader.loadClass(name)
                verifyUserCtor = cls.declaredConstructors.firstOrNull { c ->
                    val p = c.parameterTypes
                    c.parameterCount == 8 &&
                        p[0] == Int::class.javaPrimitiveType &&
                        p[1] == String::class.java && p[2] == String::class.java &&
                        p[3] == Int::class.javaPrimitiveType &&
                        p[4] == String::class.java &&
                        p[5] == Int::class.javaPrimitiveType
                }
                verifyUserCtor?.isAccessible = true
            }
            Logger.i("Targets: NetSceneVerifyUser 类=$name 构造器=$verifyUserCtor")
        }.onFailure { Logger.w("Targets: NetSceneVerifyUser 定位失败: $it") }

        // ---- 群成员管理三个 NetScene 构造器 ----
        // 依据:WeKit WeGroupApi ——
        //   ctorAddMember:类内 usingEqStrings("MicroMsg.NetSceneAddChatRoomMember")
        //     + 构造器 (String, List, String, Object),实例化 (roomId, members, 备注, null);
        //   ctorDelMember:类内 usingEqStrings("/cgi-bin/micromsg-bin/delchatroommember")
        //     + 构造器 (String, List, int),实例化 (roomId, members, 0);
        //   ctorInviteMember:类内 usingEqStrings("MicroMsg.NetSceneInviteChatRoomMember")
        //     + 构造器 (String, List, int, Object),实例化 (roomId, members, 0, null)。
        runCatching {
            val addName = resolver.findClassName(
                strings = emptySet(),
                eqStrings = setOf("MicroMsg.NetSceneAddChatRoomMember")
            )
            if (addName != null) {
                val cls = loader.loadClass(addName)
                addChatroomMemberCtor = cls.declaredConstructors.firstOrNull { c ->
                    c.parameterTypes.map { it.name } == listOf(
                        "java.lang.String", "java.util.List", "java.lang.String", "java.lang.Object"
                    )
                } ?: cls.declaredConstructors.firstOrNull { it.parameterCount == 4 }
                addChatroomMemberCtor?.isAccessible = true
            }
            val delName = resolver.findClassName(
                strings = emptySet(),
                eqStrings = setOf("/cgi-bin/micromsg-bin/delchatroommember")
            )
            if (delName != null) {
                val cls = loader.loadClass(delName)
                delChatroomMemberCtor = cls.declaredConstructors.firstOrNull { c ->
                    c.parameterTypes.map { it.name } == listOf(
                        "java.lang.String", "java.util.List", "int"
                    )
                } ?: cls.declaredConstructors.firstOrNull { it.parameterCount == 3 }
                delChatroomMemberCtor?.isAccessible = true
            }
            val inviteName = resolver.findClassName(
                strings = emptySet(),
                eqStrings = setOf("MicroMsg.NetSceneInviteChatRoomMember")
            )
            if (inviteName != null) {
                val cls = loader.loadClass(inviteName)
                inviteChatroomMemberCtor = cls.declaredConstructors.firstOrNull { c ->
                    c.parameterTypes.map { it.name } == listOf(
                        "java.lang.String", "java.util.List", "int", "java.lang.Object"
                    )
                } ?: cls.declaredConstructors.firstOrNull { it.parameterCount == 4 }
                inviteChatroomMemberCtor?.isAccessible = true
            }
            Logger.i(
                "Targets: 群成员管理 add=$addName/$addChatroomMemberCtor " +
                    "del=$delName/$delChatroomMemberCtor invite=$inviteName/$inviteChatroomMemberCtor"
            )
        }.onFailure { Logger.w("Targets: 群成员管理定位失败: $it") }

        // ---- 修改好友标签组件 ----
        // 依据:WeKit WeContactLabelApi ——
        //   classNetSceneModifyContactLabelList:类内
        //     usingEqStrings("/cgi-bin/micromsg-bin/modifycontactlabellist")
        //     + 构造器 (LinkedList),实例化时链表里放一个标签 protobuf 对象;
        //   classContactLabelPb:protobuf 类无法靠结构定位(~250 个同形类),
        //     WeKit 锚定唯一串 "UserLabelInfoList":用该串的方法会读标签 pb 的
        //     UserName String 字段 —— 在这些方法的 usingFields(Read) 里找
        //     String 类型字段,其声明类恰有 2 个字段且全为 String,即目标类。
        runCatching {
            val name = resolver.findClassName(
                strings = emptySet(),
                eqStrings = setOf("/cgi-bin/micromsg-bin/modifycontactlabellist")
            )
            if (name != null) {
                val cls = loader.loadClass(name)
                modifyContactLabelListCtor = cls.declaredConstructors.firstOrNull { c ->
                    c.parameterCount == 1 &&
                        c.parameterTypes[0].name == "java.util.LinkedList"
                } ?: cls.declaredConstructors.firstOrNull { it.parameterCount == 1 }
                modifyContactLabelListCtor?.isAccessible = true
            }
            Logger.i("Targets: NetSceneModifyContactLabelList 类=$name 构造器=$modifyContactLabelListCtor")
        }.onFailure { Logger.w("Targets: NetSceneModifyContactLabelList 定位失败: $it") }

        runCatching {
            val methods = resolver.findMethodDataList(
                eqStrings = setOf("UserLabelInfoList")
            )
            val candidateNames = methods.asSequence()
                .flatMap { it.usingFields.asSequence() }
                .filter { it.usingType == FieldUsingType.Read }
                .map { it.field }
                .filter { it.typeName == "java.lang.String" }
                .map { it.className }
                .distinct()
                .toList()
            var pbName: String? = null
            for (candidate in candidateNames) {
                val data = resolver.findClassDataList(classNameEq = candidate).firstOrNull()
                    ?: continue
                val fields = data.fields
                if (fields.size == 2 && fields.all { it.typeName == "java.lang.String" }) {
                    pbName = candidate
                    break
                }
            }
            if (pbName != null) contactLabelPbClass = loader.loadClass(pbName)
            Logger.i("Targets: ContactLabelPb 类=$pbName 候选=${candidateNames.size}")
        }.onFailure { Logger.w("Targets: ContactLabelPb 定位失败: $it") }

        // ---- AppMsg XML 解析方法 ----
        // 依据:WeKit WeAppMsgApi.methodParseXml —— 声明类为 AppMessage 内容
        //   类本身、PUBLIC STATIC、(String)->同类、usingStrings
        //   ("parse msg failed")。与 appMsgSendMethod 配套:先 parse 出
        //   内容对象,再经 AppMsgLogic 的静态方法发出(见 WeChatXmlMsgSender)。
        runCatching {
            val appMsgName = appMessageClass?.name
            if (appMsgName != null) {
                appMsgParseXmlMethod = resolver.findMethods(
                    loader,
                    strings = emptySet(),
                    declaredClassName = appMsgName,
                    paramCount = 1,
                    paramTypeNames = listOf("java.lang.String"),
                    returnTypeName = appMsgName,
                    eqStrings = setOf("parse msg failed")
                ).firstOrNull { m ->
                    Modifier.isStatic(m.modifiers) && Modifier.isPublic(m.modifiers)
                }
            }
            Logger.i("Targets: AppMsg XML 解析方法=$appMsgParseXmlMethod")
        }.onFailure { Logger.w("Targets: AppMsg XML 解析方法定位失败: $it") }

        // ---- 朋友圈上传组件(UploadPackHelper) ----
        // 依据:WeKit WeMomentsApi ——
        //   classUploadPackHelper:searchPackages
        //     (com.tencent.mm.plugin.sns.model) + usingEqStrings
        //     ("MicroMsg.UploadPackHelper",
        //      "commit sns info ret %d, typeFlag %d sightMd5 %s");
        //   ctorUploadPackHelper:该类 2 参构造,实例化 (typeFlag, null),
        //     纯文字 typeFlag=2、图文 typeFlag=1;
        //   methodCommit / methodSetContentDes / methodSetSdkId /
        //     methodSetSdkAppName / methodSetUploadList:声明类为 helper 类,
        //     各自 usingEqStrings(方法名日志串,
        //       "com.tencent.mm.plugin.sns.model.UploadPackHelper"),
        //     再按参数/返回结构收窄(commit 为 ()->int,set* 为单参);
        //   classSnsMediaObj:usingEqStrings("MicroMsg.snsMediaStorage",
        //     "convertImg2WxamWithoutZip origPath:%s OutOfMemoryError! rollback"),
        //     setUploadList 的元素按 (String 路径, int 2) 构造。
        runCatching {
            val helperName = resolver.findClassName(
                strings = emptySet(),
                eqStrings = setOf(
                    "MicroMsg.UploadPackHelper",
                    "commit sns info ret %d, typeFlag %d sightMd5 %s"
                ),
                onlyPackages = listOf("com.tencent.mm.plugin.sns.model")
            )
            if (helperName != null) {
                snsUploadPackHelperClass = loader.loadClass(helperName)
                snsUploadPackHelperCtor = resolver.findConstructors(
                    loader, helperName, emptySet(), paramCount = 2
                ).firstOrNull()
                val helperFqn = "com.tencent.mm.plugin.sns.model.UploadPackHelper"
                fun snsMethod(
                    tag: String,
                    paramCount: Int?,
                    paramTypeNames: List<String>?,
                    returnTypeName: String?
                ): Method? = resolver.findMethods(
                    loader,
                    strings = emptySet(),
                    declaredClassName = helperName,
                    paramCount = paramCount,
                    paramTypeNames = paramTypeNames,
                    returnTypeName = returnTypeName,
                    eqStrings = setOf(tag, helperFqn)
                ).firstOrNull()
                snsCommitMethod = snsMethod("commit", 0, null, "int")
                snsSetContentDesMethod =
                    snsMethod("setContentDes", 1, listOf("java.lang.String"), null)
                snsSetSdkIdMethod =
                    snsMethod("setSdkId", 1, listOf("java.lang.String"), null)
                snsSetSdkAppNameMethod =
                    snsMethod("setSdkAppName", 1, listOf("java.lang.String"), null)
                snsSetUploadListMethod = resolver.findMethods(
                    loader,
                    strings = emptySet(),
                    declaredClassName = helperName,
                    paramCount = 1,
                    eqStrings = setOf("setUploadList", helperFqn)
                ).firstOrNull { m ->
                    m.parameterTypes[0].isAssignableFrom(java.util.ArrayList::class.java)
                }
            }
            val mediaName = resolver.findClassName(
                strings = emptySet(),
                eqStrings = setOf(
                    "MicroMsg.snsMediaStorage",
                    "convertImg2WxamWithoutZip origPath:%s OutOfMemoryError! rollback"
                )
            )
            if (mediaName != null) snsMediaObjClass = loader.loadClass(mediaName)
            Logger.i(
                "Targets: 朋友圈 helper=$helperName 构造=$snsUploadPackHelperCtor " +
                    "commit=$snsCommitMethod 内容=$snsSetContentDesMethod " +
                    "列表=$snsSetUploadListMethod mediaObj=$mediaName"
            )
        }.onFailure { Logger.w("Targets: 朋友圈上传组件定位失败: $it") }

        // ---- 收款消息分发方法(onRecvPayMsg) ----
        // 依据:WeKit JavaScriptingHook.methodPayMsg —— usingEqStrings
        //   ("[onRecv PayerMsg]，newMsg.msgType：%s")(逗号/冒号均为全角标点),
        //   hookBefore 取 args[0](收款信息对象)反射成 PayMsgBean 分发。
        runCatching {
            payMsgMethod = resolver.findMethods(
                loader,
                strings = emptySet(),
                eqStrings = setOf("[onRecv PayerMsg]，newMsg.msgType：%s")
            ).firstOrNull { it.parameterCount >= 1 }
            Logger.i("Targets: 收款消息方法=$payMsgMethod")
        }.onFailure { Logger.w("Targets: 收款消息方法定位失败: $it") }

        // ---- 聊天消息长按菜单(构建 + 选中) ----
        // 依据:WeKit WeChatMessageContextMenuApi ——
        //   methodCreateMenu:searchPackages(com.tencent.mm.ui.chatting.viewitems)
        //     + usingEqStrings("MicroMsg.ChattingItem", "msg is null!");
        //   methodSelectMenuItem:同包
        //     + usingEqStrings("MicroMsg.ChattingItem",
        //       "context item select failed, null dataTag")。
        runCatching {
            chatMenuCreateMethod = resolver.findMethods(
                loader,
                strings = emptySet(),
                eqStrings = setOf("MicroMsg.ChattingItem", "msg is null!"),
                onlyPackages = listOf("com.tencent.mm.ui.chatting.viewitems")
            ).firstOrNull()
            Logger.i("Targets: 聊天菜单构建方法=$chatMenuCreateMethod")
        }.onFailure { Logger.w("Targets: 聊天菜单构建方法定位失败: $it") }

        runCatching {
            chatMenuSelectMethod = resolver.findMethods(
                loader,
                strings = emptySet(),
                eqStrings = setOf("MicroMsg.ChattingItem", "context item select failed, null dataTag"),
                onlyPackages = listOf("com.tencent.mm.ui.chatting.viewitems")
            ).firstOrNull()
            Logger.i("Targets: 聊天菜单选中方法=$chatMenuSelectMethod")
        }.onFailure { Logger.w("Targets: 聊天菜单选中方法定位失败: $it") }

        // ---- 主页加号菜单(构建 + 点击 + 菜单项数据/包装类) ----
        // 依据:WeKit WeHomeScreenPopupMenuApi ——
        //   methodAddItem:searchPackages(com.tencent.mm.ui)
        //     + usingEqStrings("MicroMsg.PlusSubMenuHelper",
        //       "dyna plus config is null, we use default one");
        //   methodHandleItemClick:同包
        //     + usingEqStrings("MicroMsg.PlusSubMenuHelper", "processOnItemClick");
        //   classMenuItemData:同包,字段类型依次含
        //     (String, int, int, int, String)、fieldCount=5,且有方法
        //     usingEqStrings("");
        //   classMenuItemWrapper:同包,字段含 (boolean, 数据类)。
        runCatching {
            homeMenuAddMethod = resolver.findMethods(
                loader,
                strings = emptySet(),
                eqStrings = setOf("MicroMsg.PlusSubMenuHelper", "dyna plus config is null, we use default one"),
                onlyPackages = listOf("com.tencent.mm.ui")
            ).firstOrNull()
            Logger.i("Targets: 主页菜单构建方法=$homeMenuAddMethod")
        }.onFailure { Logger.w("Targets: 主页菜单构建方法定位失败: $it") }

        runCatching {
            homeMenuClickMethod = resolver.findMethods(
                loader,
                strings = emptySet(),
                eqStrings = setOf("MicroMsg.PlusSubMenuHelper", "processOnItemClick"),
                onlyPackages = listOf("com.tencent.mm.ui")
            ).firstOrNull()
            Logger.i("Targets: 主页菜单点击方法=$homeMenuClickMethod")
        }.onFailure { Logger.w("Targets: 主页菜单点击方法定位失败: $it") }

        runCatching {
            val dataName = resolver.findClassNamesByFieldTypes(
                onlyPackages = listOf("com.tencent.mm.ui"),
                fieldTypeNames = listOf("java.lang.String", "int", "int", "int", "java.lang.String"),
                fieldCount = 5,
                methodEqStrings = setOf("")
            ).firstOrNull()
            if (dataName != null) {
                homeMenuItemDataClass = loader.loadClass(dataName)
                val wrapperName = resolver.findClassNamesByFieldTypes(
                    onlyPackages = listOf("com.tencent.mm.ui"),
                    fieldTypeNames = listOf("boolean", dataName)
                ).firstOrNull { it != dataName }
                if (wrapperName != null) homeMenuItemWrapperClass = loader.loadClass(wrapperName)
                Logger.i("Targets: 主页菜单数据类=$dataName 包装类=$wrapperName")
            } else {
                Logger.i("Targets: 主页菜单数据类=null 包装类=null")
            }
        }.onFailure { Logger.w("Targets: 主页菜单数据/包装类定位失败: $it") }

        // ---- 会话列表长按菜单(构建 + 选中) ----
        // 依据:WeKit WeConversationContextMenuApi ——
        //   methodOnCreateMenu:searchPackages(com.tencent.mm.ui.conversation)
        //     + usingStrings("MicroMsg.ConversationLongClickListener",
        //       "onCreateContextMenu, contact is null")(包含匹配,非等值);
        //   methodOnItemSelected:同包
        //     + usingStrings("yuanbao_set_top", "yuanbao_set_read",
        //       "yuanbao_set_no_display")。
        runCatching {
            conversationMenuCreateMethod = resolver.findMethods(
                loader,
                strings = setOf("MicroMsg.ConversationLongClickListener", "onCreateContextMenu, contact is null"),
                onlyPackages = listOf("com.tencent.mm.ui.conversation")
            ).firstOrNull()
            Logger.i("Targets: 会话菜单构建方法=$conversationMenuCreateMethod")
        }.onFailure { Logger.w("Targets: 会话菜单构建方法定位失败: $it") }

        runCatching {
            conversationMenuSelectMethod = resolver.findMethods(
                loader,
                strings = setOf("yuanbao_set_top", "yuanbao_set_read", "yuanbao_set_no_display"),
                onlyPackages = listOf("com.tencent.mm.ui.conversation")
            ).firstOrNull()
            Logger.i("Targets: 会话菜单选中方法=$conversationMenuSelectMethod")
        }.onFailure { Logger.w("Targets: 会话菜单选中方法定位失败: $it") }

        // ---- 会话存储类 + 置顶/已读方法(第六批) ----
        // 依据:WeKit WeConversationApi ——
        //   classConversationStorage:searchPackages(com.tencent.mm.storage)
        //     + 类内方法 usingEqStrings("rconversation",
        //       "PRAGMA table_info( rconversation)");
        //   methodUpdateUnreadByTalker:同类方法
        //     usingEqStrings("MicroMsg.ConversationStorage",
        //       "updateUnreadByTalker %s");
        //   置顶三方法:同类方法 usingStrings("MicroMsg.ConversationStorage",
        //     "isPlacedTop failed" / "setPlacedTop conversation failed" /
        //     "unSetPlacedTop conversation failed")(包含匹配)。
        // 置信度:高(WeKit 同串同包;方法再按声明类 + 参数个数过滤)。
        runCatching {
            val storageName = resolver.findClassName(
                strings = emptySet(),
                onlyPackages = listOf("com.tencent.mm.storage"),
                methodEqStrings = setOf("rconversation", "PRAGMA table_info( rconversation)")
            )
            if (storageName != null) {
                conversationStorageClass = loader.loadClass(storageName)
                convUpdateUnreadMethod = resolver.findMethods(
                    loader,
                    strings = emptySet(),
                    eqStrings = setOf("MicroMsg.ConversationStorage", "updateUnreadByTalker %s"),
                    declaredClassName = storageName
                ).firstOrNull { it.parameterCount == 1 }
                convIsPlacedTopMethod = resolver.findMethods(
                    loader,
                    strings = setOf("MicroMsg.ConversationStorage", "isPlacedTop failed"),
                    declaredClassName = storageName
                ).firstOrNull { it.parameterCount == 1 && it.returnType == Boolean::class.javaPrimitiveType }
                convSetPlacedTopMethod = resolver.findMethods(
                    loader,
                    strings = setOf("MicroMsg.ConversationStorage", "setPlacedTop conversation failed"),
                    declaredClassName = storageName
                ).firstOrNull { it.parameterCount == 1 }
                convUnSetPlacedTopMethod = resolver.findMethods(
                    loader,
                    strings = setOf("MicroMsg.ConversationStorage", "unSetPlacedTop conversation failed"),
                    declaredClassName = storageName
                ).firstOrNull { it.parameterCount == 1 }
                // 删除会话(第八批):WeKit WeConversationApi.
                //   methodDelChatContact 原文 —— declaredClass =
                //   ConversationStorage,usingStrings(
                //   "MicroMsg.ConversationStorage",
                //   "delChatContact username:"),paramCount = 1,
                //   paramTypes(String),returnType void;即微信原生
                //   「不显示该聊天」的存储层实现(删 rconversation 行
                //   并通知列表观察者,不删聊天记录)。
                convDeleteMethod = resolver.findMethods(
                    loader,
                    strings = setOf("MicroMsg.ConversationStorage", "delChatContact username:"),
                    declaredClassName = storageName
                ).firstOrNull {
                    it.parameterCount == 1 &&
                        it.parameterTypes[0] == String::class.java &&
                        it.returnType == Void.TYPE
                }
            }
            Logger.i(
                "Targets: 会话存储=$storageName 清未读=$convUpdateUnreadMethod " +
                    "isTop=$convIsPlacedTopMethod setTop=$convSetPlacedTopMethod " +
                    "unTop=$convUnSetPlacedTopMethod 删会话=$convDeleteMethod"
            )
        }.onFailure { Logger.w("Targets: 会话存储/置顶方法定位失败: $it") }

        // ---- 联系人免打扰开关方法(第六批,第七批回修锚串) ----
        // 依据:WeKit WeConversationApi.methodSetDnd / methodSetNoDnd 原文 ——
        //   usingEqStrings("MicroMsg.OpenImOpLogLogic",
        //     "OpenImOpLogLogic OpenIMModContactMuteOplog username:%s switch add"
        //     / "... switch cancel")。
        //   第六批首版把日志串抄漏了 "OpenImOpLogLogic " 前缀,eqStrings 是
        //   等值匹配,真机 8.0.80 必然落空(日志:免打扰开=null 关=null),
        //   本次按 WeKit 原文改正。备路线:仅完整日志串单串查(防个别版本
        //   里标签串与日志串不在同一方法内)。
        //   WeKit 对全部非群会话都走这对静态方法(参数为按 wxid 构造的联系人
        //   桩对象 + boolean),群聊走 OpModChatRoomNotify oplog,不在本批。
        // 置信度:中高(WeKit 原文等值串 + 「静态 + 2 参 + 第二参 boolean」
        //   结构过滤;WeKit dex-test 门只到 8.0.78,8.0.80 待真机复核)。
        runCatching {
            val dndShape: (Method) -> Boolean = {
                Modifier.isStatic(it.modifiers) && it.parameterCount == 2 &&
                    it.parameterTypes[1] == Boolean::class.javaPrimitiveType
            }
            fun findDnd(logStr: String): Method? =
                resolver.findMethods(
                    loader,
                    strings = emptySet(),
                    eqStrings = setOf("MicroMsg.OpenImOpLogLogic", logStr)
                ).firstOrNull(dndShape)
                    ?: resolver.findMethods(
                        loader,
                        strings = emptySet(),
                        eqStrings = setOf(logStr)
                    ).firstOrNull(dndShape)
            convSetDndMethod =
                findDnd("OpenImOpLogLogic OpenIMModContactMuteOplog username:%s switch add")
            convSetNoDndMethod =
                findDnd("OpenImOpLogLogic OpenIMModContactMuteOplog username:%s switch cancel")
            Logger.i("Targets: 免打扰开=$convSetDndMethod 关=$convSetNoDndMethod")
        }.onFailure { Logger.w("Targets: 免打扰方法定位失败: $it") }

        // ---- 微信对话框类 MMAlert(第六批首版误中充值页,加精确签名
        // 过滤后真机 8.0.80 候选仅 1 个但签名命中 0,本轮三修) ----
        // 依据:WeKit WeAlertDialogApi —— dexClass usingEqStrings
        //   ("MicroMsg.MMAlert") 圈候选类,再 reflekt firstMethod 按
        //   (Context, BString×4, OnClickListener×2) 挑静态方法;判据
        //   细节与实参序见 mmAlertMatchLevel 的文档。三修定位:枚举
        //   全部候选,逐个用共享挑法 pickMmAlertMethod 找方法,按
        //   「级别低优先 → 非 Activity 工具类优先 → 类名含 MMAlert
        //   优先」择优,类与方法一并落 mmAlertClass/mmAlertMethod。
        // 全灭时把每个候选类的全部 public static 方法签名逐行打
        //   日志(诊断行),下轮按图索骥。
        runCatching {
            val alertCandidates = resolver.findClassNames(
                strings = emptySet(),
                eqStrings = setOf("MicroMsg.MMAlert")
            )
            val alertHits = alertCandidates.mapNotNull { name ->
                runCatching {
                    val cls = loader.loadClass(name)
                    pickMmAlertMethod(cls)?.let { m ->
                        MmAlertHit(cls, m, mmAlertMatchLevel(m))
                    }
                }.getOrNull()
            }
            val alertBest = alertHits.sortedWith(
                compareBy<MmAlertHit>(
                    { it.level },
                    { if (Activity::class.java.isAssignableFrom(it.cls)) 1 else 0 },
                    { if (it.cls.simpleName.contains("MMAlert")) 0 else 1 }
                )
            ).firstOrNull()
            mmAlertClass = alertBest?.cls
            mmAlertMethod = alertBest?.method
            if (alertBest != null) {
                Logger.i(
                    "Targets: MMAlert 类=${alertBest.cls.name} 方法=${alertBest.method}" +
                        "(候选 ${alertCandidates.size} 个,级别 ${"abc"[alertBest.level - 1]} 命中)"
                )
            } else {
                Logger.i(
                    "Targets: MMAlert 类=null(候选 ${alertCandidates.size} 个,签名命中 0 个)"
                )
                alertCandidates.forEach { name ->
                    runCatching {
                        val cls = loader.loadClass(name)
                        val statics = cls.methods.filter { Modifier.isStatic(it.modifiers) }
                        if (statics.isEmpty()) {
                            Logger.i("Targets: MMAlert 候选 $name 无 public static 方法")
                        }
                        statics.forEach { m ->
                            Logger.i("Targets: MMAlert 候选 $name 静态方法: $m")
                        }
                    }.onFailure { Logger.w("Targets: MMAlert 候选 $name 诊断失败: $it") }
                }
            }
        }.onFailure { Logger.w("Targets: MMAlert 类定位失败: $it") }

        // ---- 聊天条目绑定方法 + 数据适配器类(第七批) ----
        // 依据:WeKit WeChatMessageViewApi.methodChatItemOnBindView ——
        //   matcher usingStrings("MicroMsg.MvvmChattingItem",
        //   "[onBindView]")(包含匹配,非等值);挂钩点为 Mvvm 聊天条目
        //   的 onBindView:args[0] 为 ViewHolder(其父类链上有 View 类型
        //   字段即条目根 View),args[2] 为条目位置(int)。
        //   消息对象取法(WeKit getMsgInfoFromParam):绑定方法
        //   thisObject 上按类型取 ChattingDataAdapter 字段,调其
        //   getItem(位置) 得 MsgInfo 实例;适配器类依据 WeKit
        //   WeMessageApi.classChattingDataAdapter —— usingEqStrings
        //   ("MicroMsg.ChattingDataAdapterV3",
        //   "[handleMsgChange] isLockNotify:")。
        // 置信度:中高(WeKit 同串同形态;结构过滤「3 参 + 末参 int」
        //   与 WeKit 挂钩点的实参形态一致;WeKit dex-test 门只到
        //   8.0.78,8.0.80 的 Mvvm 条目体系待真机复核)。
        runCatching {
            val adapterName = resolver.findClassName(
                strings = emptySet(),
                eqStrings = setOf("MicroMsg.ChattingDataAdapterV3", "[handleMsgChange] isLockNotify:")
            )
            if (adapterName != null) {
                chattingDataAdapterClass = runCatching { loader.loadClass(adapterName) }.getOrNull()
            }
            Logger.i("Targets: 聊天数据适配器类=$adapterName")
        }.onFailure { Logger.w("Targets: 聊天数据适配器类定位失败: $it") }

        runCatching {
            val candidates = resolver.findMethods(
                loader,
                strings = setOf("MicroMsg.MvvmChattingItem", "[onBindView]")
            )
            chatItemBindMethod = candidates.firstOrNull { m ->
                m.parameterCount == 3 &&
                    (m.parameterTypes[2] == Int::class.javaPrimitiveType ||
                        m.parameterTypes[2] == Int::class.java)
            } ?: candidates.firstOrNull { it.parameterCount >= 3 }
            Logger.i(
                "Targets: 聊天条目绑定方法=$chatItemBindMethod" +
                    "(候选 ${candidates.size} 个)"
            )
        }.onFailure { Logger.w("Targets: 聊天条目绑定方法定位失败: $it") }

        // ---- 会话列表条目绑定方法(第九批 G) ----
        // 依据:WeKit WeConversationListViewApi ——
        //   MVVM 路径(现行):methodMvvmGetView,声明类以等值串
        //   ("MicroMsg.ConversationAdapter.MvvmConversationAdapter",
        //   "Get Item duplicated: positionMaps: %s username [%s, %d] Map: %s datas: %d")
        //   圈定,方法为 getView(int, View, ViewGroup): View;
        //   hookAfter:row=result、conversation=adapter.getItem(args[0])。
        //   旧路径(WeKit 侧 allowFailure):ConversationWithCacheAdapter
        //   同串(包限 com.tencent.mm.ui.conversation)同形态,作兜底。
        //   RecyclerView 路径(8.0.78 起可选架构):适配器类等值串
        //   ("MicroMsg.ConversationRecyclerAdapter", "loadFirstPage size:"),
        //   绑定方法参数 (holder, ?, int, int, boolean, List)、返回 void、
        //   等值串 "GROUP_KEY_TOP"(WeKit methodRecyclerConversationBind)。
        // 置信度:中高(WeKit 同串同形态;其 dex-test 门只到 8.0.78,
        //   8.0.80 待真机复核;两条路径任一命中即可用,全灭时
        //   onBindConversationItem 静默不可用并打日志)。
        runCatching {
            val duplicated =
                "Get Item duplicated: positionMaps: %s username [%s, %d] Map: %s datas: %d"
            fun getViewOf(className: String?): Method? {
                if (className == null) return null
                val cls = runCatching { loader.loadClass(className) }.getOrNull() ?: return null
                return Reflect.allMethods(cls).firstOrNull { m ->
                    m.name == "getView" && m.parameterCount == 3 &&
                        (m.parameterTypes[0] == Int::class.javaPrimitiveType ||
                            m.parameterTypes[0] == Int::class.java) &&
                        View::class.java.isAssignableFrom(m.parameterTypes[1]) &&
                        m.parameterTypes[2].name == "android.view.ViewGroup" &&
                        View::class.java.isAssignableFrom(m.returnType)
                }
            }
            val mvvmName = resolver.findClassName(
                strings = emptySet(),
                eqStrings = setOf(
                    "MicroMsg.ConversationAdapter.MvvmConversationAdapter", duplicated
                )
            )
            conversationGetViewMethod = getViewOf(mvvmName)
            if (conversationGetViewMethod == null) {
                val legacyName = resolver.findClassName(
                    strings = emptySet(),
                    onlyPackages = listOf("com.tencent.mm.ui.conversation"),
                    eqStrings = setOf("MicroMsg.ConversationWithCacheAdapter", duplicated)
                )
                conversationGetViewMethod = getViewOf(legacyName)
                Logger.i("Targets: 会话列表旧适配器类=$legacyName")
            }
            Logger.i(
                "Targets: 会话列表绑定方法(ListView)=$conversationGetViewMethod" +
                    "(MVVM 类=$mvvmName)"
            )
        }.onFailure { Logger.w("Targets: 会话列表绑定方法(ListView)定位失败: $it") }

        runCatching {
            val recyclerName = resolver.findClassName(
                strings = emptySet(),
                eqStrings = setOf("MicroMsg.ConversationRecyclerAdapter", "loadFirstPage size:")
            )
            val candidates = resolver.findMethods(
                loader,
                strings = emptySet(),
                paramCount = 6,
                returnTypeName = "void",
                eqStrings = setOf("GROUP_KEY_TOP")
            ).filter { m ->
                val p = m.parameterTypes
                p.size == 6 &&
                    (p[2] == Int::class.javaPrimitiveType || p[2] == Int::class.java) &&
                    (p[3] == Int::class.javaPrimitiveType || p[3] == Int::class.java) &&
                    (p[4] == Boolean::class.javaPrimitiveType ||
                        p[4] == Boolean::class.java) &&
                    p[5].name == "java.util.List"
            }
            conversationRecyclerBindMethod =
                candidates.firstOrNull { it.declaringClass.name == recyclerName }
                    ?: candidates.firstOrNull()
            Logger.i(
                "Targets: 会话列表绑定方法(RecyclerView)=$conversationRecyclerBindMethod" +
                    "(适配器类=$recyclerName,候选 ${candidates.size} 个)"
            )
        }.onFailure { Logger.w("Targets: 会话列表绑定方法(RecyclerView)定位失败: $it") }

        // ---- 红包领取页类(第八批) ----
        // 依据:WeKit AutoOpenRedPackets.classLuckyMoneyNotHookReceiveUI
        //   —— dexClass usingEqStrings("LuckyMoneyNotHookReceiveUI")。
        //   WeKit 的「点击领取」模式即以 Intent 打开该页并传
        //   key_native_url / key_username / key_way 等 extra(见
        //   WeChatRedPacket.openRedPacketUi)。置信度:中高(WeKit
        //   同串;类名本身即日志标签,8.0.80 待真机复核)。
        runCatching {
            val name = resolver.findClassName(
                strings = emptySet(),
                eqStrings = setOf("LuckyMoneyNotHookReceiveUI")
            )
            if (name != null) {
                luckyMoneyReceiveUiClass = runCatching { loader.loadClass(name) }.getOrNull()
            }
            Logger.i("Targets: 红包领取页类=$name")
        }.onFailure { Logger.w("Targets: 红包领取页类定位失败: $it") }

        // ---- 朋友圈存储层(SnsInfoStorage + SnsSqliteDB 包装层) ----
        // 依据:WXEntry 开源内核源码实证(专攻 8.0.80)——删自己的帖
        //   不走 WCDB SQLiteDatabase 的 delete/execSQL/compileStatement
        //   (真机诊断 LSPosed_37 三路全零触发),走存储层:
        //   SnsInfoStorage.delete(long snsId)->boolean;其父类链上的
        //   SnsSqliteDB 包装层声明 delete(String,String,String[])->int、
        //   execSQL(String,String)->boolean、
        //   execSQL(String,String,Object[])->boolean(签名与 WCDB 版不同)。
        //   WXEntry 记的 storage 类名与实例入口都是混淆名、会漂移,
        //   绝不写死,只在日志里作对照;定位走签名+结构:
        //   ① DexKit 枚举 com.tencent.mm.plugin.sns.storage 包全部类,
        //      按「声明 (long)->boolean 方法」筛候选(MethodData 形状);
        //   ② 候选逐个 loadClass 反射复核,并沿父类链验包装层指纹
        //      (同一祖先类同时声明包装 delete 与包装 execSQL)——
        //      带指纹者优先,全无指纹取第一个候选;
        //   ③ ① 无候选时回退:包内类名全集逐个 loadClass 做同样的
        //      反射形状判定(数据源不同,判据不变)。
        //   全灭只打 W 降级:WeChatSnsGuard 少挂存储层这条腿,
        //   对账兜底仍在,不影响其余功能。
        runCatching {
            val pkg = "com.tencent.mm.plugin.sns.storage"
            val longBoolShape = { pt: List<String>, rt: String ->
                pt == listOf("long") && rt == "boolean"
            }
            // 候选类名 → delete(long) 方法名(MethodData 路)
            val shapeCandidates = LinkedHashMap<String, String>()
            resolver.findClassDataList(onlyPackages = listOf(pkg)).forEach { cd ->
                cd.methods.firstOrNull { md ->
                    longBoolShape(md.paramTypeNames, md.returnTypeName)
                }?.let { shapeCandidates[cd.name] = it.name }
            }
            if (shapeCandidates.isEmpty()) {
                // 回退:类名全集 + 反射形状判定
                resolver.findClassNames(strings = emptySet(), onlyPackages = listOf(pkg))
                    .forEach { name ->
                        val cls = runCatching { loader.loadClass(name) }.getOrNull()
                            ?: return@forEach
                        cls.declaredMethods.firstOrNull { m ->
                            m.parameterTypes.map { it.name } == listOf("long") &&
                                m.returnType.name == "boolean"
                        }?.let { shapeCandidates[name] = it.name }
                    }
            }

            val strArr = Array<String>::class.java
            val objArr = Array<Any>::class.java
            fun isWrapperDelete(m: Method): Boolean {
                val p = m.parameterTypes
                return p.size == 3 && p[0] == String::class.java &&
                    p[1] == String::class.java && p[2] == strArr &&
                    m.returnType == Int::class.javaPrimitiveType
            }
            fun isWrapperExecSql(m: Method): Boolean {
                val p = m.parameterTypes
                if (m.returnType != Boolean::class.javaPrimitiveType) return false
                return (p.size == 2 && p[0] == String::class.java &&
                    p[1] == String::class.java) ||
                    (p.size == 3 && p[0] == String::class.java &&
                        p[1] == String::class.java && p[2] == objArr)
            }

            var pickedFingerprint = false
            for ((clsName, _) in shapeCandidates) {
                val cls = runCatching { loader.loadClass(clsName) }.getOrNull()
                    ?: continue
                val del = cls.declaredMethods.firstOrNull { m ->
                    m.parameterTypes.size == 1 &&
                        m.parameterTypes[0] == Long::class.javaPrimitiveType &&
                        m.returnType == Boolean::class.javaPrimitiveType
                } ?: continue
                // 沿父类链找包装层:同一祖先类同时声明包装 delete 与
                // 包装 execSQL = 指纹命中;否则记下途中先遇到的散件
                var wrapperCls: Class<*>? = null
                var wrapperDel: Method? = null
                var wrapperSql: List<Method> = emptyList()
                var fingerprinted = false
                var c: Class<*>? = cls
                while (c != null && c != Any::class.java) {
                    val cur: Class<*> = c
                    val dms = runCatching { cur.declaredMethods.toList() }
                        .getOrDefault(emptyList())
                    val d = dms.firstOrNull { isWrapperDelete(it) }
                    val es = dms.filter { isWrapperExecSql(it) }
                    if (d != null && es.isNotEmpty()) {
                        wrapperCls = cur; wrapperDel = d; wrapperSql = es
                        fingerprinted = true
                        break
                    }
                    if (wrapperDel == null && d != null) {
                        wrapperDel = d; wrapperCls = cur
                    }
                    if (wrapperSql.isEmpty() && es.isNotEmpty()) {
                        wrapperSql = es; if (wrapperCls == null) wrapperCls = cur
                    }
                    c = runCatching { cur.superclass }.getOrNull()
                }
                val better = snsInfoStorageClass == null ||
                    (fingerprinted && !pickedFingerprint)
                if (better) {
                    snsInfoStorageClass = cls
                    snsInfoStorageDeleteMethod = del.apply { isAccessible = true }
                    snsDbWrapperClass = wrapperCls
                    snsDbWrapperDeleteMethod = wrapperDel?.apply { isAccessible = true }
                    snsDbWrapperExecSqlMethods = wrapperSql.onEach { it.isAccessible = true }
                    pickedFingerprint = fingerprinted
                }
                if (fingerprinted) break
            }
            Logger.i(
                "Targets: SnsInfoStorage 类=${snsInfoStorageClass?.name} " +
                    "delete(long)=$snsInfoStorageDeleteMethod " +
                    "包装层=${snsDbWrapperClass?.name} delete=$snsDbWrapperDeleteMethod " +
                    "execSQL=$snsDbWrapperExecSqlMethods " +
                    "指纹=$pickedFingerprint 候选=${shapeCandidates.size}"
            )
            // 实例入口对照(WXEntry 记 model 包某类有静态无参方法返回
            // storage 实例):只验证「存在返回本 storage 类的静态无参
            // 方法」,类名/方法名随版本漂移,打出来与 WXEntry 记法对照
            if (snsInfoStorageClass != null) {
                val accessor = runCatching {
                    resolver.findClassDataList(
                        onlyPackages = listOf("com.tencent.mm.plugin.sns.model")
                    ).firstNotNullOfOrNull { cd ->
                        cd.methods.firstOrNull { md ->
                            Modifier.isStatic(md.modifiers) &&
                                md.paramTypeNames.isEmpty() &&
                                md.returnTypeName == snsInfoStorageClass?.name
                        }?.let { cd.name + "." + it.name }
                    }
                }.getOrNull()
                Logger.i("Targets: SnsInfoStorage 实例入口对照=$accessor")
            }
        }.onFailure { Logger.w("Targets: SnsInfoStorage 定位失败(存储层删除感知降级): $it") }
    }
}
