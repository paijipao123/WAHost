package simple.hook.wahost.core

import java.io.File
import java.util.LinkedList
import org.json.JSONObject

/**
 * 第三批发送类 API 的后端:位置 / 名片 / 拍一拍 / 媒体消息与分享家族 /
 * 好友申请 / 群成员管理 / 改好友标签。
 *
 * 路线全部移植自 Ujhhgtg/WeKit 的同名实现(独立重写):
 * - sendLocation / sendShareCard:WeKit WeMessageApi 的做法 —— 把一段
 *   约定 JSON 当作 content 走 NetSceneSendMsg 通道(与 sendText 同一条
 *   场景构造+入队路径),微信发送管线按 JSON 里的 msg 结构生成 type=48
 *   位置 / type=42 名片消息。故这里直接复用 [WeChatSender.sendText]。
 * - sendPat:PatMsgExtension 服务生成拍一拍数据(Pair)→ NetSceneSendPat
 *   入队(WeKit WeMessageApi.sendPat)。
 * - sendMediaMsg / share*:opensdk 的 WXMediaMessage 经 AppMsgLogic 的
 *   静态 shareFile 方法发送(WeKit WeMessageApi.methodShareFile)。宿主在
 *   编译期没有 opensdk 类,WXMediaMessage 及其媒体对象一律经宿主
 *   ClassLoader 反射构造(字段均为 opensdk 的公开字段)。
 * - verifyUser / 群成员管理:构造对应 NetScene 后经
 *   [WeChatSender.enqueueScene] 入队(WeKit WeContactApi / WeGroupApi)。
 * - modifyContactLabelList:标签名→ID 查库后组装 ContactLabelPb,
 *   装进 LinkedList 构造 NetSceneModifyContactLabelList 入队
 *   (WeKit WeContactLabelApi.modifyLabel)。
 *
 * 硬规矩(同前两批):公开方法在调用线程只做廉价校验(空参数/文件存在/
 * 类型名检查),查库组装与场景构造一律经 [WeChatSender.runAsync] 提交到
 * WAHost-Sender 线程;返回 true 只表示已提交,成败看日志。
 */
object WeChatExtraSender {

    /** 宿主 ClassLoader:任一已定位的宿主类所在加载器,或宿主 Application 的。 */
    private fun hostLoader(): ClassLoader? =
        Targets.msgInfoClass?.classLoader
            ?: DexResolver.hostApp()?.classLoader

    // ===== 位置 =====

    /**
     * 发送位置(WA sendLocation 六参形态):x=经度、y=纬度、scale=缩放级别
     * (WA 文档口径,均为字符串)。坐标不可解析为数字时同步返回 false。
     * JSON 组装用 JSONObject 做转义(WeKit 是字符串模板,含引号的地点名
     * 会破 JSON,这里更稳)。
     */
    fun sendLocation(
        talker: String,
        poiName: String,
        label: String,
        x: String,
        y: String,
        scale: String
    ): Boolean {
        if (talker.isEmpty()) return false
        if (x.toDoubleOrNull() == null || y.toDoubleOrNull() == null) {
            Logger.w("WeChatExtraSender: sendLocation 坐标非法 x=$x y=$y")
            return false
        }
        val loc = JSONObject()
            .put("poiname", poiName)
            .put("label", label)
            .put("x", x)
            .put("y", y)
            .put("scale", scale)
        val json = JSONObject().put("msg", JSONObject().put("location", loc)).toString()
        return WeChatSender.sendText(talker, json)
    }

    /** 发送位置(WA sendLocation 的 JSONObject 形态):键同六参形态。 */
    fun sendLocation(talker: String, jsonObj: JSONObject): Boolean {
        return sendLocation(
            talker,
            jsonObj.optString("poiName"),
            jsonObj.optString("label"),
            jsonObj.optString("x"),
            jsonObj.optString("y"),
            jsonObj.optString("scale")
        )
    }

    // ===== 名片 =====

    /**
     * 发送分享名片(WA sendShareCard):JSON {"msg":{"username","nickname",
     * "certflag"}} 走 NetSceneSendMsg 通道(WeKit WeMessageApi.sendShareCard)。
     * nickname 取被分享者的显示名(查库,在发送线程做);certflag 是 WeKit
     * 写死的两个魔数(公众号 gh_ 与普通联系人各一),原样沿用。
     */
    fun sendShareCard(talker: String, cardWxid: String): Boolean {
        if (talker.isEmpty() || cardWxid.isEmpty()) return false
        WeChatSender.runAsync("sendShareCard") {
            val nickname = WeChatContacts.getDisplayName(cardWxid)
            val msg = JSONObject()
                .put("username", cardWxid)
                .put("nickname", nickname)
                .put(
                    "certflag",
                    if (cardWxid.startsWith("gh_")) 4928270286903575946L
                    else 4928270274018674058L
                )
            val json = JSONObject().put("msg", msg).toString()
            WeChatSender.sendText(talker, json)
        }
        return true
    }

    // ===== 拍一拍 =====

    /**
     * 发送拍一拍(WA sendPat(talker, pattedUser)):WeKit WeMessageApi.sendPat
     * 全流程 —— getService(PatMsgExtension 类) 拿服务实例 → 服务上
     * (String,String)->String 方法以 (pattedUser, talker) 生成模板串 →
     * (String,String,String,String,int,long)->Pair 方法以
     * (talker, 本人 wxid, pattedUser, 模板串, 秒级时间戳, 0L) 生成数据对 →
     * NetSceneSendPat(Pair, talker, pattedUser, 0) 入队。
     * 细粒度方法按签名在使用时反射挑(服务类混淆,方法名不可知,同
     * WeChatVoiceSender 的 setVoice 先例)。
     */
    fun sendPat(talker: String, pattedUser: String): Boolean {
        if (talker.isEmpty() || pattedUser.isEmpty()) return false
        WeChatSender.runAsync("sendPat") { sendPatBlocking(talker, pattedUser) }
        return true
    }

    private fun sendPatBlocking(talker: String, pattedUser: String) {
        val getService = Targets.serviceManagerGetServiceMethod ?: run {
            Logger.w("WeChatExtraSender: sendPat 失败:getService 方法未定位")
            return
        }
        val extClass = Targets.patMsgExtensionClass ?: run {
            Logger.w("WeChatExtraSender: sendPat 失败:PatMsgExtension 类未定位")
            return
        }
        val ctor = Targets.netSceneSendPatCtor ?: run {
            Logger.w("WeChatExtraSender: sendPat 失败:NetSceneSendPat 构造器未定位")
            return
        }
        runCatching {
            val service = getService.invoke(null, extClass) ?: run {
                Logger.w("WeChatExtraSender: sendPat 失败:getService(PatMsgExtension) 返回 null")
                return
            }
            val strMethod = Reflect.allMethods(service.javaClass).firstOrNull { m ->
                m.parameterTypes.contentEquals(
                    arrayOf(String::class.java, String::class.java)
                ) && m.returnType == String::class.java
            } ?: run {
                Logger.w("WeChatExtraSender: sendPat 失败:服务上无 (String,String)->String 方法")
                return
            }
            val template = strMethod.invoke(service, pattedUser, talker) as? String ?: run {
                Logger.w("WeChatExtraSender: sendPat 失败:模板串生成返回 null")
                return
            }
            val pairMethod = Reflect.allMethods(service.javaClass).firstOrNull { m ->
                m.parameterTypes.contentEquals(
                    arrayOf(
                        String::class.java, String::class.java, String::class.java,
                        String::class.java, Int::class.javaPrimitiveType,
                        Long::class.javaPrimitiveType
                    )
                ) && m.returnType.name == "android.util.Pair"
            } ?: run {
                Logger.w("WeChatExtraSender: sendPat 失败:服务上无 (String×4,int,long)->Pair 方法")
                return
            }
            val timestamp = (System.currentTimeMillis() / 1000).toInt()
            val pair = pairMethod.invoke(
                service, talker, SelfInfo.wxId, pattedUser, template, timestamp, 0L
            ) ?: run {
                Logger.w("WeChatExtraSender: sendPat 失败:Pair 生成返回 null")
                return
            }
            val scene = ctor.newInstance(pair, talker, pattedUser, 0)
            val ok = WeChatSender.enqueueScene(scene)
            Logger.i("WeChatExtraSender: sendPat 已入队=$ok talker=$talker patted=$pattedUser")
        }.onFailure { Logger.e("WeChatExtraSender: sendPat 失败", it) }
    }

    // ===== 媒体消息 / 分享家族 =====

    private const val WX_MEDIA_MESSAGE = "com.tencent.mm.opensdk.modelmsg.WXMediaMessage"

    /**
     * 发送媒体消息(WA sendMediaMsg):mediaMessage 必须是宿主 opensdk 的
     * WXMediaMessage 实例(语料插件用 WXWebpageObject 等组装后传入)。
     * 同步段只验 talker 非空 + 对象类名,实际调用在发送线程经
     * Targets.shareFileMethod 静态调用 (mediaMessage, appId, "", talker, 3, null)
     * (WeKit WeMessageApi.sendMediaMsg 原样)。
     */
    fun sendMediaMsg(talker: String, mediaMessage: Any?, appId: String?): Boolean {
        if (talker.isEmpty() || mediaMessage == null) return false
        if (mediaMessage.javaClass.name != WX_MEDIA_MESSAGE) {
            Logger.w(
                "WeChatExtraSender: sendMediaMsg 参数不是 WXMediaMessage: " +
                    mediaMessage.javaClass.name
            )
            return false
        }
        WeChatSender.runAsync("sendMediaMsg") {
            invokeShareFile(talker, mediaMessage, appId, "sendMediaMsg")
        }
        return true
    }

    /** share* 家族共用:反射组装 WXMediaMessage 后走 shareFile 方法发送。 */
    private fun shareBuilt(
        what: String,
        talker: String,
        appId: String?,
        mediaObjectClass: String,
        objectFields: Map<String, Any?>,
        title: String?,
        description: String?,
        thumbData: ByteArray?
    ): Boolean {
        if (talker.isEmpty()) return false
        WeChatSender.runAsync(what) {
            val wxMsg = buildWxMediaMessage(
                mediaObjectClass, objectFields, title, description, thumbData, what
            ) ?: return@runAsync
            invokeShareFile(talker, wxMsg, appId, what)
        }
        return true
    }

    /** 分享网页(WA shareWebpage)。 */
    fun shareWebpage(
        talker: String, title: String, description: String,
        webpageUrl: String, thumbData: ByteArray?, appId: String?
    ): Boolean = shareBuilt(
        "shareWebpage", talker, appId,
        "com.tencent.mm.opensdk.modelmsg.WXWebpageObject",
        mapOf("webpageUrl" to webpageUrl), title, description, thumbData
    )

    /** 分享视频链接(WA shareVideo)。 */
    fun shareVideo(
        talker: String, title: String, description: String,
        videoUrl: String, thumbData: ByteArray?, appId: String?
    ): Boolean = shareBuilt(
        "shareVideo", talker, appId,
        "com.tencent.mm.opensdk.modelmsg.WXVideoObject",
        mapOf("videoUrl" to videoUrl), title, description, thumbData
    )

    /** 分享文本(WA shareText):WXTextObject,无标题/描述(同 WeKit)。 */
    fun shareText(talker: String, text: String, appId: String?): Boolean =
        shareBuilt(
            "shareText", talker, appId,
            "com.tencent.mm.opensdk.modelmsg.WXTextObject",
            mapOf("text" to text), null, null, null
        )

    /** 分享音乐(WA shareMusic)。 */
    fun shareMusic(
        talker: String, title: String, description: String,
        musicUrl: String, musicDataUrl: String, thumbData: ByteArray?, appId: String?
    ): Boolean = shareBuilt(
        "shareMusic", talker, appId,
        "com.tencent.mm.opensdk.modelmsg.WXMusicObject",
        mapOf("musicUrl" to musicUrl, "musicDataUrl" to musicDataUrl),
        title, description, thumbData
    )

    /** 分享音乐视频(WA shareMusicVideo)。 */
    fun shareMusicVideo(
        talker: String, title: String, description: String,
        musicUrl: String, musicDataUrl: String, singerName: String,
        duration: Int, songLyric: String, thumbData: ByteArray?, appId: String?
    ): Boolean = shareBuilt(
        "shareMusicVideo", talker, appId,
        "com.tencent.mm.opensdk.modelmsg.WXMusicVideoObject",
        mapOf(
            "musicUrl" to musicUrl, "musicDataUrl" to musicDataUrl,
            "singerName" to singerName, "duration" to duration,
            "songLyric" to songLyric
        ),
        title, description, thumbData
    )

    /**
     * 分享小程序(WA shareMiniProgram):WXMiniProgramObject 的 webpageUrl
     * 按 WeKit 写死 "https://github.com"(占位,不影响小程序卡片本身)。
     */
    fun shareMiniProgram(
        talker: String, title: String, description: String,
        userName: String, path: String, thumbData: ByteArray?, appId: String?
    ): Boolean = shareBuilt(
        "shareMiniProgram", talker, appId,
        "com.tencent.mm.opensdk.modelmsg.WXMiniProgramObject",
        mapOf(
            "webpageUrl" to "https://github.com",
            "userName" to userName, "path" to path
        ),
        title, description, thumbData
    )

    /**
     * 分享文件(WA shareFile):WXFileObject 优先设 filePath 字段;该字段
     * 不存在时退回读文件字节设 fileData。文件不存在同步返回 false。
     */
    fun shareFile(talker: String, title: String, filePath: String, appId: String?): Boolean {
        if (talker.isEmpty()) return false
        val file = File(filePath)
        if (!file.isFile) {
            Logger.w("WeChatExtraSender: shareFile 文件不存在: $filePath")
            return false
        }
        WeChatSender.runAsync("shareFile") {
            val loader = hostLoader() ?: run {
                Logger.w("WeChatExtraSender: shareFile 失败:宿主 ClassLoader 不可用")
                return@runAsync
            }
            val objCls = runCatching {
                loader.loadClass("com.tencent.mm.opensdk.modelmsg.WXFileObject")
            }.getOrElse {
                Logger.w("WeChatExtraSender: shareFile 失败:WXFileObject 加载失败: $it")
                return@runAsync
            }
            val obj = runCatching {
                objCls.getDeclaredConstructor().apply { isAccessible = true }.newInstance()
            }.getOrElse {
                Logger.w("WeChatExtraSender: shareFile 失败:WXFileObject 构造失败: $it")
                return@runAsync
            }
            val byPath = Reflect.setField(obj, "filePath", file.absolutePath)
            if (!byPath) {
                val bytes = runCatching { file.readBytes() }.getOrElse {
                    Logger.w("WeChatExtraSender: shareFile 失败:读文件失败: $it")
                    return@runAsync
                }
                if (!Reflect.setField(obj, "fileData", bytes)) {
                    Logger.w("WeChatExtraSender: shareFile 失败:WXFileObject 无 filePath/fileData 字段")
                    return@runAsync
                }
            }
            val wxMsg = buildWxMediaMessageFromObject(obj, title, null, null, "shareFile")
                ?: return@runAsync
            invokeShareFile(talker, wxMsg, appId, "shareFile")
        }
        return true
    }

    /** 反射构造 WXMediaMessage:先造媒体对象、设字段,再包进消息对象。 */
    private fun buildWxMediaMessage(
        mediaObjectClass: String,
        objectFields: Map<String, Any?>,
        title: String?,
        description: String?,
        thumbData: ByteArray?,
        what: String
    ): Any? {
        val loader = hostLoader() ?: run {
            Logger.w("WeChatExtraSender: $what 失败:宿主 ClassLoader 不可用")
            return null
        }
        val obj = runCatching {
            val cls = loader.loadClass(mediaObjectClass)
            cls.getDeclaredConstructor().apply { isAccessible = true }.newInstance()
        }.getOrElse {
            Logger.w("WeChatExtraSender: $what 失败:媒体对象 $mediaObjectClass 构造失败: $it")
            return null
        }
        for ((name, value) in objectFields) {
            if (!Reflect.setField(obj, name, value)) {
                Logger.w("WeChatExtraSender: $what 失败:媒体对象无字段 $name")
                return null
            }
        }
        return buildWxMediaMessageFromObject(obj, title, description, thumbData, what)
    }

    /** 把已构造的媒体对象包进 WXMediaMessage 并设 title/description/thumbData。 */
    private fun buildWxMediaMessageFromObject(
        mediaObject: Any,
        title: String?,
        description: String?,
        thumbData: ByteArray?,
        what: String
    ): Any? {
        val loader = hostLoader() ?: return null
        val msg = runCatching {
            val cls = loader.loadClass(WX_MEDIA_MESSAGE)
            cls.getDeclaredConstructor().apply { isAccessible = true }.newInstance()
        }.getOrElse {
            Logger.w("WeChatExtraSender: $what 失败:WXMediaMessage 构造失败: $it")
            return null
        }
        if (title != null) Reflect.setField(msg, "title", title)
        if (description != null) Reflect.setField(msg, "description", description)
        if (thumbData != null) Reflect.setField(msg, "thumbData", thumbData)
        if (!Reflect.setField(msg, "mediaObject", mediaObject)) {
            Logger.w("WeChatExtraSender: $what 失败:WXMediaMessage 无 mediaObject 字段")
            return null
        }
        return msg
    }

    /** 调 Targets.shareFileMethod 发送(WeKit 调用形态,见 Targets 注释)。 */
    private fun invokeShareFile(talker: String, wxMsg: Any, appId: String?, what: String) {
        val method = Targets.shareFileMethod ?: run {
            Logger.w("WeChatExtraSender: $what 失败:媒体发送方法未定位")
            return
        }
        runCatching {
            method.invoke(null, wxMsg, appId ?: "", "", talker, 3, null)
            Logger.i("WeChatExtraSender: $what 已提交 talker=$talker")
        }.onFailure { Logger.e("WeChatExtraSender: $what 调用媒体发送方法失败", it) }
    }

    // ===== 好友申请 =====

    /**
     * 通过好友申请(WA verifyUser):NetSceneVerifyUser(3, wxid, ticket,
     * scene, "", privacy, null, null) 入队(WeKit WeContactApi.verifyUser
     * 原样;首参 3 为 opcode,通过申请)。WA 三参形态 privacy=0。
     */
    fun verifyUser(wxid: String, ticket: String, scene: Int, privacy: Int) {
        if (wxid.isEmpty()) {
            Logger.w("WeChatExtraSender: verifyUser 忽略空 wxid")
            return
        }
        WeChatSender.runAsync("verifyUser") {
            val ctor = Targets.verifyUserCtor ?: run {
                Logger.w("WeChatExtraSender: verifyUser 失败:NetSceneVerifyUser 构造器未定位")
                return@runAsync
            }
            runCatching {
                val sceneObj = ctor.newInstance(3, wxid, ticket, scene, "", privacy, null, null)
                val ok = WeChatSender.enqueueScene(sceneObj)
                Logger.i("WeChatExtraSender: verifyUser 已入队=$ok wxid=$wxid scene=$scene")
            }.onFailure { Logger.e("WeChatExtraSender: verifyUser 失败", it) }
        }
    }

    // ===== 群成员管理 =====

    /**
     * 添加群成员(WA addChatroomMember):NetSceneAddChatRoomMember
     * (roomId, members, reason, null) 入队。WeKit 的同名构造器第三参为
     * sceneNote(备注),WA 的 reason(申请理由)映射到此参;无 reason 传 null。
     */
    fun addChatroomMember(roomId: String, members: List<String>, reason: String?) {
        if (roomId.isEmpty() || members.isEmpty()) return
        WeChatSender.runAsync("addChatroomMember") {
            val ctor = Targets.addChatroomMemberCtor ?: run {
                Logger.w("WeChatExtraSender: addChatroomMember 失败:构造器未定位")
                return@runAsync
            }
            runCatching {
                val scene = ctor.newInstance(roomId, ArrayList(members), reason, null)
                val ok = WeChatSender.enqueueScene(scene)
                Logger.i(
                    "WeChatExtraSender: addChatroomMember 已入队=$ok room=$roomId " +
                        "count=${members.size}"
                )
            }.onFailure { Logger.e("WeChatExtraSender: addChatroomMember 失败", it) }
        }
    }

    /**
     * 邀请群成员(WA inviteChatroomMember):NetSceneInviteChatRoomMember
     * (roomId, members, 0, null) 入队。定位到的构造器没有 reason 槽位,
     * reason 非空时打日志说明未透传(不编造通道)。
     */
    fun inviteChatroomMember(roomId: String, members: List<String>, reason: String?) {
        if (roomId.isEmpty() || members.isEmpty()) return
        if (!reason.isNullOrEmpty()) {
            Logger.w("WeChatExtraSender: inviteChatroomMember 的 reason 无透传槽位,已忽略")
        }
        WeChatSender.runAsync("inviteChatroomMember") {
            val ctor = Targets.inviteChatroomMemberCtor ?: run {
                Logger.w("WeChatExtraSender: inviteChatroomMember 失败:构造器未定位")
                return@runAsync
            }
            runCatching {
                val scene = ctor.newInstance(roomId, ArrayList(members), 0, null)
                val ok = WeChatSender.enqueueScene(scene)
                Logger.i(
                    "WeChatExtraSender: inviteChatroomMember 已入队=$ok room=$roomId " +
                        "count=${members.size}"
                )
            }.onFailure { Logger.e("WeChatExtraSender: inviteChatroomMember 失败", it) }
        }
    }

    /** 移除群成员(WA delChatroomMember):NetSceneDelChatRoomMember(roomId, members, 0) 入队。 */
    fun delChatroomMember(roomId: String, members: List<String>) {
        if (roomId.isEmpty() || members.isEmpty()) return
        WeChatSender.runAsync("delChatroomMember") {
            val ctor = Targets.delChatroomMemberCtor ?: run {
                Logger.w("WeChatExtraSender: delChatroomMember 失败:构造器未定位")
                return@runAsync
            }
            runCatching {
                val scene = ctor.newInstance(roomId, ArrayList(members), 0)
                val ok = WeChatSender.enqueueScene(scene)
                Logger.i(
                    "WeChatExtraSender: delChatroomMember 已入队=$ok room=$roomId " +
                        "count=${members.size}"
                )
            }.onFailure { Logger.e("WeChatExtraSender: delChatroomMember 失败", it) }
        }
    }

    // ===== 修改好友标签 =====

    /**
     * 修改好友标签(WA modifyContactLabelList):标签名逐个查 ID(不存在的
     * 名字跳过并打日志,同 WeKit),组装 ContactLabelPb(两个 String 字段
     * 依次为 username 与逗号拼接的标签 ID 串),装入 LinkedList 构造
     * NetSceneModifyContactLabelList 入队。注意这是**整表替换**语义:
     * 目标联系人的标签会被设为给定集合(同 WeKit modifyLabel)。
     */
    fun modifyContactLabelList(username: String, labelNames: List<String>) {
        if (username.isEmpty()) {
            Logger.w("WeChatExtraSender: modifyContactLabelList 忽略空 username")
            return
        }
        WeChatSender.runAsync("modifyContactLabelList") {
            val pbClass = Targets.contactLabelPbClass ?: run {
                Logger.w("WeChatExtraSender: modifyContactLabelList 失败:ContactLabelPb 类未定位")
                return@runAsync
            }
            val ctor = Targets.modifyContactLabelListCtor ?: run {
                Logger.w(
                    "WeChatExtraSender: modifyContactLabelList 失败:" +
                        "NetSceneModifyContactLabelList 构造器未定位"
                )
                return@runAsync
            }
            runCatching {
                val ids = ArrayList<String>()
                for (name in labelNames) {
                    val id = WeChatContacts.getContactLabelIdByName(name)
                    if (id != null) ids.add(id.toString())
                    else Logger.w("WeChatExtraSender: modifyContactLabelList 标签不存在,跳过: $name")
                }
                val pb = pbClass.getDeclaredConstructor()
                    .apply { isAccessible = true }.newInstance()
                val stringFields = pbClass.declaredFields
                    .filter { it.type == String::class.java }
                    .onEach { it.isAccessible = true }
                if (stringFields.size < 2) {
                    Logger.w(
                        "WeChatExtraSender: modifyContactLabelList 失败:" +
                            "ContactLabelPb String 字段不足 2 个(${stringFields.size})"
                    )
                    return@runCatching
                }
                stringFields[0].set(pb, username)
                stringFields[1].set(pb, ids.joinToString(","))
                val list = LinkedList<Any>()
                list.add(pb)
                val scene = ctor.newInstance(list)
                val ok = WeChatSender.enqueueScene(scene)
                Logger.i(
                    "WeChatExtraSender: modifyContactLabelList 已入队=$ok " +
                        "username=$username labels=$labelNames ids=$ids"
                )
            }.onFailure { Logger.e("WeChatExtraSender: modifyContactLabelList 失败", it) }
        }
    }
}
