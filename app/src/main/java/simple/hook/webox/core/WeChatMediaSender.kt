package simple.hook.webox.core

import android.content.ContentValues
import android.database.Cursor
import android.os.Parcel
import java.io.File
import java.lang.reflect.Modifier

/**
 * 图片/视频/引用消息发送与消息撤回(生态插件 API 的媒体类接口后端)。
 *
 * 实现路线全部对照 Ujhhgtg/WeKit 的 WeMessageApi / WeAppMsgApi(独立移植):
 * - sendImage:ImgUpload 特性服务 —— 构造图片任务对象(路径, 0, 本人 wxid,
 *   对方, crossParams{首个 int 字段=4}),任务最后一个 String 字段置
 *   "media_generate_send_img",调服务 impl 上返回 Flow 的单参方法提交;
 * - sendVideo:ImportMultiVideo 线程类(微信自己的视频导入发送流程),
 *   构造 (Application, listOf(路径), null, talker, 2, null, true) 后 start();
 * - revokeMsg:NetSceneRevokeMsg 按构造器形态自适应构造后经 NetSceneQueue
 *   入队(同 sendText 的队列):经典形 (MsgInfo, String, String);8.0.80
 *   形 (d1, String, MsgInfo) 时首参反射拼(见 buildRevokeArg1);
 * - sendQuoteMsg:原生引用 —— 按 MsgQuoteItem 的 Parcel 协议组装引用条目,
 *   塞进 type=57 的 AppMessage,经 AppMsgLogic 的静态发送方法发出,
 *   再补插 MsgQuote 关系记录(失败只打日志,消息本身已发)。
 *
 * 所有入口先校验参数(会话为空/文件不存在/目标未定位),失败返回 false
 * 并打带原因的日志,绝不把微信内部对象抛给脚本层。
 *
 * 线程模型(与 WeChatSender.sendText 一致):同步段只做廉价校验(参数、
 * 文件存在、定位字段非空),校验通过后把「查库组装/取服务/构造场景/提交」
 * 整体提交到宿主发送线程 WeBox-Sender 异步执行,返回 true 仅表示
 * **已提交**,实际成败看日志。原因:这些准备工作都可能同步碰 DB
 * (如引用/撤回先查 message 表、NetScene 构造写库),在调用线程(常是
 * 插件加载线程或消息分发线程)上等连接池会重演 v10 的 ANR。
 */
object WeChatMediaSender {

    // ===== 图片 =====

    fun sendImage(talker: String, imgPath: String): Boolean {
        if (talker.isEmpty()) {
            Logger.w("WeChatMediaSender: sendImage talker 为空")
            return false
        }
        val file = File(imgPath)
        if (!file.isFile) {
            Logger.w("WeChatMediaSender: sendImage 文件不存在: $imgPath")
            return false
        }
        val impl = Targets.imageServiceImplClass ?: run {
            Logger.w("WeChatMediaSender: sendImage 图片服务 impl 未定位")
            return false
        }
        val taskCls = Targets.imageTaskClass ?: run {
            Logger.w("WeChatMediaSender: sendImage 图片任务类未定位")
            return false
        }
        val sendMethod = Targets.imageSendMethod ?: run {
            Logger.w("WeChatMediaSender: sendImage 图片发送方法未定位")
            return false
        }
        WeChatSender.runAsync("sendImage") {
            sendImageBlocking(talker, imgPath, impl, taskCls, sendMethod)
        }
        return true
    }

    /** sendImage 的实际工作(取服务实例 + 构造任务 + 提交),只在 WeBox-Sender 线程执行。 */
    private fun sendImageBlocking(
        talker: String,
        imgPath: String,
        impl: Class<*>,
        taskCls: Class<*>,
        sendMethod: java.lang.reflect.Method
    ): Boolean {
        return runCatching {
            // 服务接口 = impl 的第一个非内置接口(同 WeKit imageServiceApiClass)
            val apiCls = impl.interfaces.firstOrNull {
                !it.name.startsWith("java.") && !it.name.startsWith("kotlin.") &&
                    !it.name.startsWith("android.")
            } ?: impl
            val service = serviceInstanceFor(apiCls) ?: run {
                Logger.w("WeChatMediaSender: sendImage 取图片服务实例失败(api=${apiCls.name})")
                return false
            }
            val taskCtor = taskCls.declaredConstructors.firstOrNull { c ->
                c.parameterCount == 5 &&
                    c.parameterTypes[0] == String::class.java &&
                    c.parameterTypes[3] == String::class.java
            } ?: taskCls.declaredConstructors.firstOrNull { it.parameterCount == 5 }
            ?: run {
                Logger.w("WeChatMediaSender: sendImage 任务类无 5 参构造器")
                return false
            }
            taskCtor.isAccessible = true
            val crossCls = taskCtor.parameterTypes[4]
            val crossCtor = crossCls.getDeclaredConstructor().apply { isAccessible = true }
            val cross = crossCtor.newInstance()
            // crossParams 首个 int 字段 = 4(同 WeKit sendImage)
            val crossIntField = crossCls.declaredFields.firstOrNull {
                it.type == Int::class.javaPrimitiveType
            } ?: Reflect.allFields(crossCls).firstOrNull {
                it.type == Int::class.javaPrimitiveType
            }
            crossIntField?.let {
                it.isAccessible = true
                it.setInt(cross, 4)
            }
            val task = taskCtor.newInstance(imgPath, 0, SelfInfo.wxId, talker, cross)
            // 任务对象最后一个 String 字段置场景标记(同 WeKit sendImage)
            val sceneField = taskCls.declaredFields.lastOrNull {
                it.type == String::class.java
            } ?: Reflect.allFields(taskCls).lastOrNull { it.type == String::class.java }
            sceneField?.let {
                it.isAccessible = true
                it.set(task, "media_generate_send_img")
            }
            sendMethod.invoke(service, task)
            Logger.i("WeChatMediaSender: sendImage 已提交 talker=$talker path=$imgPath")
            true
        }.getOrElse {
            Logger.e("WeChatMediaSender: sendImage 失败", it)
            false
        }
    }

    // ===== 视频 =====

    fun sendVideo(talker: String, videoPath: String): Boolean {
        if (talker.isEmpty()) {
            Logger.w("WeChatMediaSender: sendVideo talker 为空")
            return false
        }
        val file = File(videoPath)
        if (!file.isFile) {
            Logger.w("WeChatMediaSender: sendVideo 文件不存在: $videoPath")
            return false
        }
        val cls = Targets.importMultiVideoClass ?: run {
            Logger.w("WeChatMediaSender: ImportMultiVideo 未定位,sendVideo 不可用")
            return false
        }
        WeChatSender.runAsync("sendVideo") { sendVideoBlocking(talker, videoPath, cls) }
        return true
    }

    /** sendVideo 的实际工作(挑构造器 + 构造导入线程 + start),只在 WeBox-Sender 线程执行。 */
    private fun sendVideoBlocking(talker: String, videoPath: String, cls: Class<*>): Boolean {
        return runCatching {
            val ctor = cls.declaredConstructors.firstOrNull { c ->
                c.parameterCount == 7 &&
                    java.util.List::class.java.isAssignableFrom(c.parameterTypes[1]) &&
                    c.parameterTypes[3] == String::class.java &&
                    (c.parameterTypes[4] == Int::class.javaPrimitiveType ||
                        c.parameterTypes[4] == Int::class.java)
            } ?: run {
                Logger.w("WeChatMediaSender: sendVideo 无符合结构的 7 参构造器: ${cls.name}")
                return false
            }
            ctor.isAccessible = true
            val app = DexResolver.hostApp() ?: run {
                Logger.w("WeChatMediaSender: sendVideo 取不到宿主 Application")
                return false
            }
            val thread = ctor.newInstance(
                app, listOf(videoPath), null, talker, 2, null, java.lang.Boolean.TRUE
            ) as? Thread ?: run {
                Logger.w("WeChatMediaSender: sendVideo 构造结果不是 Thread: ${cls.name}")
                return false
            }
            thread.start()
            Logger.i("WeChatMediaSender: sendVideo 已启动导入线程 talker=$talker path=$videoPath")
            true
        }.getOrElse {
            Logger.e("WeChatMediaSender: sendVideo 失败", it)
            false
        }
    }

    // ===== 撤回 =====

    /**
     * 按本地 msgId 撤回(生态语义:msgId 即 MsgInfoBean.getMsgId() 的本地 ID)。
     * 同步段只做参数校验与构造器定位(纯反射,不碰 DB);查消息行 + 构造
     * 场景 + 入队提交到 WeBox-Sender 异步执行,返回 true 仅表示已提交。
     */
    fun revokeMsg(msgId: Long): Boolean {
        if (msgId <= 0) {
            Logger.w("WeChatMediaSender: revokeMsg msgId 非法: $msgId")
            return false
        }
        val ctor = Targets.revokeMsgCtor ?: resolveRevokeCtor() ?: run {
            Logger.w(
                "WeChatMediaSender: revokeMsg 拿不到 NetSceneRevokeMsg 构造器" +
                    "(类=${Targets.revokeMsgClass}),撤回不可用"
            )
            return false
        }
        WeChatSender.runAsync("revokeMsg") { revokeMsgBlocking(msgId, ctor) }
        return true
    }

    /** revokeMsg 的实际工作(查消息 + 构造场景 + 入队),只在 WeBox-Sender 线程执行。 */
    private fun revokeMsgBlocking(
        msgId: Long,
        ctor: java.lang.reflect.Constructor<*>
    ): Boolean {
        val (model, instance) = queryMsg(msgId) ?: run {
            Logger.w("WeChatMediaSender: revokeMsg 未查到消息 msgId=$msgId")
            return false
        }
        return runCatching {
            val scene = buildRevokeScene(ctor, model, instance) ?: return false
            val ok = WeChatSender.enqueueScene(scene)
            if (!ok) Logger.w("WeChatMediaSender: revokeMsg 入队被拒 msgId=$msgId")
            ok
        }.getOrElse {
            Logger.e("WeChatMediaSender: revokeMsg 失败 msgId=$msgId", it)
            false
        }
    }

    /**
     * 按构造器形态构造 NetSceneRevokeMsg(8.0.80 真机实证驱动):
     * - 经典形 (MsgInfo, String, String):WeKit 同款,直接调;
     * - 8.0.80 形 (X, String, MsgInfo):首参是 d1 类的请求包装,
     *   需先用 buildRevokeArg1 反射拼出来,拼不出则打日志放弃,
     *   绝不拿错类型的参数硬调(之前就是这么抛 IllegalArgumentException)。
     * 构造失败返回 null,调用方只打日志,不入队、不崩微信。
     */
    private fun buildRevokeScene(
        ctor: java.lang.reflect.Constructor<*>,
        model: MsgInfoModel,
        instance: Any
    ): Any? {
        val types = ctor.parameterTypes
        if (types.size != 3) {
            Logger.w("WeChatMediaSender: revokeMsg 构造器非 3 参: $ctor")
            return null
        }
        return runCatching {
            when {
                types[0].isInstance(instance) &&
                    types[1] == String::class.java &&
                    types[2] == String::class.java ->
                    ctor.newInstance(instance, "你撤回了一条消息", "")
                types[1] == String::class.java && types[2].isInstance(instance) -> {
                    val arg1 = buildRevokeArg1(types[0], model, instance)
                    if (arg1 == null) {
                        Logger.w(
                            "WeChatMediaSender: revokeMsg 拼不出首参 ${types[0].name}," +
                                "构造器=$ctor"
                        )
                        null
                    } else {
                        ctor.newInstance(arg1, "你撤回了一条消息", instance)
                    }
                }
                else -> {
                    Logger.w("WeChatMediaSender: revokeMsg 未知构造器形态: $ctor")
                    null
                }
            }
        }.getOrElse {
            Logger.e("WeChatMediaSender: revokeMsg 构造场景失败 构造器=$ctor", it)
            null
        }
    }

    /**
     * 拼 8.0.80 形构造器的首参(d1 类请求包装):依次尝试
     * (MsgInfo)/(long svrId)/(long, String)/(String, long) 构造器,
     * 再试无参构造 + 按名填 long/String 字段(svrId/msgSvrId/newMsgId/
     * msgId 填 msgSvrId;talker/toUserName 填 talker)。全部失败时把
     * 该类的构造器与字段全打出来,供下一轮真机诊断——d1 的真实形态
     * 只能靠这份日志定,不要猜。
     */
    private fun buildRevokeArg1(
        argClass: Class<*>,
        model: MsgInfoModel,
        instance: Any
    ): Any? {
        val attempts = listOf<Array<Any?>>(
            arrayOf(instance),
            arrayOf(model.msgSvrId),
            arrayOf(model.msgSvrId, model.talker),
            arrayOf(model.talker, model.msgSvrId)
        )
        for (args in attempts) {
            // 按个数 + 可赋值性枚举构造器:直接 getDeclaredConstructor
            // 会卡在 long/Long 装箱不匹配上,枚举才靠谱。
            val built = runCatching {
                val c = argClass.declaredConstructors.firstOrNull { ctor ->
                    ctor.parameterCount == args.size && ctor.parameterTypes
                        .indices.all { i ->
                            val t = ctor.parameterTypes[i]
                            val v = args[i]
                            v != null && (t.isInstance(v) ||
                                (t == Long::class.javaPrimitiveType && v is Long) ||
                                (t == Int::class.javaPrimitiveType && v is Int))
                        }
                } ?: return@runCatching null
                c.isAccessible = true
                c.newInstance(*args)
            }.getOrNull()
            if (built != null) return built
        }
        // 无参构造 + 字段填充
        val filled = runCatching {
            val c = argClass.getDeclaredConstructor()
            c.isAccessible = true
            val obj = c.newInstance()
            var ok = false
            for (name in listOf("svrId", "msgSvrId", "newMsgId", "msgId")) {
                if (Reflect.setField(obj, name, model.msgSvrId)) ok = true
            }
            for (name in listOf("talker", "toUserName", "username")) {
                if (Reflect.setField(obj, name, model.talker)) ok = true
            }
            if (ok) obj else null
        }.getOrNull()
        if (filled != null) return filled
        Logger.w(
            "WeChatMediaSender: revokeMsg 首参 ${argClass.name} 拼法穷尽," +
                "构造器=" + argClass.declaredConstructors.joinToString { c ->
                    c.parameterTypes.joinToString(prefix = "(", postfix = ")") { it.name }
                } + ",字段=" + argClass.declaredFields.joinToString { f ->
                    "${f.type.simpleName} ${f.name}"
                }
        )
        return null
    }

    /**
     * 使用时兜底:Targets 没挑出构造器时,反射枚举 NetSceneRevokeMsg 类的
     * 全部构造器,按参数类型挑 (MsgInfo 类, String, String) 那个
     * (8.0.80 真机曾出现类命中但构造器定位为 null 的情况)。
     */
    private fun resolveRevokeCtor(): java.lang.reflect.Constructor<*>? {
        val cls = Targets.revokeMsgClass ?: return null
        val infoName = Targets.msgInfoClass?.name
        val ctors = cls.declaredConstructors.filter { it.parameterCount == 3 }
        val picked = ctors.firstOrNull { c ->
            infoName != null && c.parameterTypes[0].name == infoName &&
                c.parameterTypes[1] == String::class.java &&
                c.parameterTypes[2] == String::class.java
        } ?: ctors.firstOrNull { c ->
            c.parameterTypes[1] == String::class.java &&
                c.parameterTypes[2] == String::class.java
        } ?: ctors.firstOrNull()
        if (picked == null) {
            Logger.w(
                "WeChatMediaSender: ${cls.name} 无 3 参构造器,现有构造器: " +
                    cls.declaredConstructors.joinToString { c ->
                        c.parameterTypes.joinToString(prefix = "(", postfix = ")") { it.name }
                    }
            )
            return null
        }
        picked.isAccessible = true
        Logger.i("WeChatMediaSender: revokeMsg 构造器反射枚举命中: $picked")
        return picked
    }

    // ===== 引用 =====

    /**
     * 发送引用文本(生态签名 sendQuoteMsg(talker, content, msgId),msgId 为被引用
     * 消息的本地 ID)。组装过程同 WeKit sendNativeQuote,见类头注释。
     * 同步段只做参数校验与定位检查;查被引用消息 + 组装 + 发送提交到
     * WeBox-Sender 异步执行,返回 true 仅表示已提交,实际成败看日志。
     */
    fun sendQuoteMsg(talker: String, content: String, msgId: Long): Boolean {
        if (talker.isEmpty() || content.isEmpty()) {
            Logger.w("WeChatMediaSender: sendQuoteMsg talker/content 为空")
            return false
        }
        if (msgId <= 0) {
            Logger.w("WeChatMediaSender: sendQuoteMsg msgId 非法: $msgId")
            return false
        }
        val appMsgCls = Targets.appMessageClass ?: run {
            Logger.w("WeChatMediaSender: sendQuoteMsg AppMessage 类未定位")
            return false
        }
        val sendMethod = Targets.appMsgSendMethod ?: run {
            Logger.w("WeChatMediaSender: sendQuoteMsg AppMsg 发送方法未定位")
            return false
        }
        val itemCls = Targets.quoteMsgItemClass ?: run {
            Logger.w("WeChatMediaSender: sendQuoteMsg MsgQuoteItem 类未定位")
            return false
        }
        val titleField = Targets.quoteAppTitleField
        val typeField = Targets.quoteAppTypeField
        val itemField = Targets.quoteAppItemField
        if (titleField == null || typeField == null || itemField == null) {
            Logger.w(
                "WeChatMediaSender: sendQuoteMsg AppMessage 引用字段未齐 " +
                    "title=$titleField type=$typeField item=$itemField"
            )
            return false
        }
        WeChatSender.runAsync("sendQuoteMsg") {
            sendQuoteMsgBlocking(
                talker, content, msgId, appMsgCls, sendMethod, itemCls,
                titleField, typeField, itemField
            )
        }
        return true
    }

    /** sendQuoteMsg 的实际工作(查被引用消息 + 组装引用条目 + 发送 + 补插关系),只在 WeBox-Sender 线程执行。 */
    private fun sendQuoteMsgBlocking(
        talker: String,
        content: String,
        msgId: Long,
        appMsgCls: Class<*>,
        sendMethod: java.lang.reflect.Method,
        itemCls: Class<*>,
        titleField: java.lang.reflect.Field,
        typeField: java.lang.reflect.Field,
        itemField: java.lang.reflect.Field
    ): Boolean {
        val (model, instance) = queryMsg(msgId) ?: run {
            Logger.w("WeChatMediaSender: sendQuoteMsg 未查到被引用消息 msgId=$msgId")
            return false
        }
        return runCatching {
            val quoteItem = createQuoteItem(model, instance, itemCls) ?: run {
                Logger.w("WeChatMediaSender: sendQuoteMsg 引用条目组装失败 msgId=$msgId")
                return false
            }
            val appMsg = appMsgCls.getDeclaredConstructor()
                .apply { isAccessible = true }.newInstance()
            runCatching { titleField.isAccessible = true }
            runCatching { typeField.isAccessible = true }
            runCatching { itemField.isAccessible = true }
            titleField.set(appMsg, content)
            typeField.setInt(appMsg, 57)
            itemField.set(appMsg, quoteItem)

            val result = sendMethod.invoke(null, appMsg, "", "", talker, "", null)
            val (statusCode, localMsgId) = parseSendResult(result)
            val accepted = statusCode == 0 && (localMsgId == null || localMsgId > 0)
            if (!accepted) {
                Logger.w(
                    "WeChatMediaSender: sendQuoteMsg 被拒 talker=$talker msgId=$msgId " +
                        "statusCode=$statusCode localMsgId=$localMsgId"
                )
                return false
            }
            Logger.i(
                "WeChatMediaSender: sendQuoteMsg 已发送 talker=$talker msgId=$msgId " +
                    "localMsgId=$localMsgId"
            )
            // 引用关系记录补插(同 WeKit:失败只影响关系索引,不影响消息已发)
            if (localMsgId != null) {
                runCatching { insertQuoteRelation(localMsgId, model) }
                    .onFailure { Logger.w("WeChatMediaSender: 引用关系补插失败: $it") }
            }
            true
        }.getOrElse {
            Logger.e("WeChatMediaSender: sendQuoteMsg 失败 msgId=$msgId", it)
            false
        }
    }

    /** 按 WeKit createNativeQuoteItem 的 Parcel 字段顺序组装 MsgQuoteItem。 */
    private fun createQuoteItem(
        model: MsgInfoModel,
        instance: Any,
        itemCls: Class<*>
    ): Any? {
        val normalize = Targets.quoteNormalizeTypeMethod ?: run {
            Logger.w("WeChatMediaSender: 引用类型归一化方法未定位")
            return null
        }
        val normalizedType = runCatching {
            normalize.invoke(null, model.type) as? Int
        }.getOrNull() ?: return null

        // msgSource 生成:接收者为生成方法声明类的服务实例(同 WeKit)
        var generated = ""
        val genMethod = Targets.quoteMsgSourceMethod
        if (genMethod != null) {
            val receiver = serviceInstanceFor(genMethod.declaringClass)
                ?: genMethod.declaringClass.interfaces.firstNotNullOfOrNull {
                    serviceInstanceFor(it)
                }
            if (receiver != null) {
                generated = runCatching {
                    genMethod.invoke(receiver, instance) as? String
                }.getOrNull() ?: ""
            } else {
                Logger.w("WeChatMediaSender: msgSource 生成服务实例获取失败,生成串留空")
            }
        }
        val displayName = if (model.isGroupChat) {
            WeChatContacts.getDisplayName(model.sender, model.talker)
        } else {
            WeChatContacts.getDisplayName(model.sender)
        }
        val itemCtor = itemCls.declaredConstructors.firstOrNull { c ->
            c.parameterCount == 1 && c.parameterTypes[0] == Parcel::class.java
        } ?: run {
            Logger.w("WeChatMediaSender: MsgQuoteItem 无 Parcel 构造器")
            return null
        }
        itemCtor.isAccessible = true
        val parcel = Parcel.obtain()
        return try {
            parcel.writeInt(normalizedType)
            parcel.writeLong(model.msgSvrId)
            parcel.writeString(model.talker)
            parcel.writeString(model.sender)
            parcel.writeString(displayName)
            parcel.writeString(model.msgSource)
            parcel.writeString(quoteSourceContent(model))
            parcel.writeString(generated)
            parcel.writeInt(0)
            parcel.writeString(extractXmlTag(model.msgSource, "strid"))
            parcel.writeLong(model.createTime / 1000)
            parcel.writeString(null)
            parcel.setDataPosition(0)
            itemCtor.newInstance(parcel)
        } finally {
            parcel.recycle()
        }
    }

    /** 被引用消息正文的清洗(同 WeKit quoteSourceContent 的口径)。 */
    private fun quoteSourceContent(model: MsgInfoModel): String {
        var value = model.actualContent
        val textLikeTypes = setOf(1, 11, 21, 31, 36, 301989937, 1107296305)
        if (model.type !in textLikeTypes) {
            val xmlStart = value.indexOf('<')
            if (xmlStart > 0) value = value.substring(xmlStart)
        }
        if (model.type == TYPE_QUOTE) {
            return try {
                value.substring(0, value.indexOf("<refermsg>")) +
                    "<refermsg>" + value.substring(value.lastIndexOf("</refermsg>"))
            } catch (e: Exception) {
                value
            }
        }
        return try {
            val recordStart = value.indexOf("<recorditem>")
            val recordEnd = value.lastIndexOf("</recorditem>")
            buildString {
                append(value.substring(0, recordStart.coerceAtLeast(0)))
                if (recordStart > 0) append("<recorditem>")
                append(value.substring(recordEnd.coerceAtLeast(0)))
            }
        } catch (e: Exception) {
            value
        }
    }

    /** 补插 MsgQuote 关系记录(同 WeKit insertQuoteRelation)。 */
    private fun insertQuoteRelation(localMsgId: Long, model: MsgInfoModel): Boolean {
        val relationCls = Targets.quoteRelationClass ?: return false
        val insert = Targets.quoteRelationInsertMethod ?: return false
        val getter = Targets.quoteStorageGetterMethod ?: return false
        val relation = relationCls.getDeclaredConstructor()
            .apply { isAccessible = true }.newInstance()
        Reflect.setField(relation, "field_msgId", localMsgId)
        Reflect.setField(relation, "field_quotedMsgId", model.msgId)
        Reflect.setField(relation, "field_quotedMsgSvrId", model.msgSvrId)
        Reflect.setField(relation, "field_quotedMsgTalker", model.talker)
        // getter 的接收者:其声明类的接口即插件服务键(同 WeKit)
        val pluginInterface = getter.declaringClass.interfaces.firstOrNull()
        val plugin = (pluginInterface?.let { serviceInstanceFor(it) })
            ?: serviceInstanceFor(getter.declaringClass)
            ?: return false
        val storage = getter.invoke(plugin) ?: return false
        return insert.invoke(storage, relation) as? Boolean ?: false
    }

    /** AppMsgLogic 发送方法的返回 Pair<状态码, 本地 msgId> 解析(反射读 kotlin.Pair)。 */
    private fun parseSendResult(result: Any?): Pair<Int, Long?> {
        if (result == null) return -1 to null
        val first = runCatching {
            result.javaClass.getMethod("getFirst").invoke(result)
        }.getOrNull()
        val second = runCatching {
            result.javaClass.getMethod("getSecond").invoke(result)
        }.getOrNull()
        val code = (first as? Number)?.toInt() ?: run {
            Logger.w("WeChatMediaSender: AppMsg 返回无法解析: ${result.javaClass.name}")
            return -1 to null
        }
        return code to (second as? Number)?.toLong()
    }

    // ===== 共用 =====

    /** 经 MMKernel 服务管理静态 getService(Class) 取服务实例(同 WeKit getServiceByClass)。 */
    private fun serviceInstanceFor(cls: Class<*>): Any? {
        val getService = Targets.serviceManagerGetServiceMethod ?: run {
            Logger.w("WeChatMediaSender: getService 方法未定位")
            return null
        }
        return runCatching { getService.invoke(null, cls) }.getOrElse {
            Logger.w("WeChatMediaSender: getService(${cls.name}) 调用失败: $it")
            null
        }
    }

    /**
     * 按本地 msgId 从 message 表取一行,组装 (模型, MsgInfo 实例)。
     * 行数据经 cursor → ContentValues → MsgInfoModel.createMsgInfoInstance
     * (与 insertSystemMsg 同一条 convertFrom 通道)。
     */
    private fun queryMsg(msgId: Long): Pair<MsgInfoModel, Any>? {
        val cursor = try {
            DbCapture.rawQueryOrThrow(
                "SELECT * FROM message WHERE msgId = ?",
                arrayOf(msgId.toString())
            )
        } catch (e: Throwable) {
            Logger.w("WeChatMediaSender: queryMsg 查询失败 msgId=$msgId: ${DbCapture.describe(e)}")
            return null
        }
        cursor.use { c ->
            if (!c.moveToFirst()) return null
            val values = ContentValues()
            for (i in 0 until c.columnCount) {
                val name = c.getColumnName(i) ?: continue
                when (c.getType(i)) {
                    Cursor.FIELD_TYPE_INTEGER -> values.put(name, c.getLong(i))
                    Cursor.FIELD_TYPE_FLOAT -> values.put(name, c.getDouble(i))
                    Cursor.FIELD_TYPE_BLOB -> values.put(name, c.getBlob(i))
                    Cursor.FIELD_TYPE_STRING -> values.put(name, c.getString(i))
                    else -> Unit
                }
            }
            // convertFrom 的键名口径与宿主 insertSystemMsg 一致,补一份小写键兜底
            if (values.getAsLong("msgid") == null) values.put("msgid", msgId)
            val instance = MsgInfoModel.createMsgInfoInstance(values) ?: return null
            return MsgInfoModel.fromContentValues(values) to instance
        }
    }

    private fun extractXmlTag(xml: String, name: String): String {
        if (xml.isEmpty()) return ""
        Regex("<$name>(?:<!\\[CDATA\\[)?(.*?)(?:]]>)?</$name>").find(xml)
            ?.let { return it.groupValues[1] }
        Regex("$name\\s*=\\s*\"([^\"]*)\"").find(xml)
            ?.let { return it.groupValues[1] }
        return ""
    }

    /** 引用消息类型码(同 MsgInfoBean 注释:822083633=引用)。 */
    private const val TYPE_QUOTE = 822083633
}
