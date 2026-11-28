package simple.hook.wahost.core

import android.content.Context
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.InputStream
import java.io.OutputStream
import java.lang.reflect.Method
import java.lang.reflect.Modifier

/**
 * 表情/语音发送(WA 插件 API 第二批的发送类接口后端)。
 *
 * 实现路线全部对照 Ujhhgtg/WeKit 的 WeServiceApi / WeMessageApi(独立移植):
 * - sendEmoji:EmojiMgrImpl 特性服务路线 —— processEmojiPath(文件路径→md5)
 *   → EmojiInfoStorage 上按 md5 取/建 EmojiInfo(WeKit 的 saveEmojiThumb:
 *   (String)->EmojiInfo)→ 调 EmojiMgrImpl 上 (String, EmojiInfo, MsgInfo,
 *   ...) 的 void 发送方法(尾参按参数个数补 null/0,同 WeKit 的分支)。
 * - sendVoice:VoiceLogic 路线(WeKit sendVoice 的双路线都移植):
 *   路线 A:VoiceLogic 的 (String, ?)->String 文件名生成 → AccPath +
 *   平台路径工具拼 voice2 目标路径 → 拷文件(VFS 优先,普通 IO 兜底)
 *   → VoiceLogic.setVoice(文件名, 时长ms, 0, null[, ""])登记
 *   → SceneVoiceService 启动发送(优先 run(),退回 startRecvAndSend);
 *   路线 B(WAuxv 形态):VoiceLogic 静态 (String, String)->String 生成
 *   相对路径 → getAmrFullPath 展开全路径 → 拷贝 → setVoice → 同样启动。
 *   AccPath 的取法同 WeKit getAccPath:MMKernel.getStorage() 拿
 *   CoreStorage 后扫其类层次上「无参、返回 String、值含 MicroMsg 且
 *   以 / 结尾」的方法。
 *
 * 线程模型(与第一批一致,防 ANR):同步段只做廉价校验(参数、文件存在、
 * 关键定位非空),实际工作(取服务/拷文件/登记/启动服务)整体提交到
 * 宿主发送线程 WAHost-Sender 异步执行,返回 true 仅表示**已提交**,
 * 实际成败看日志。失败一律打带原因的日志,绝不把微信内部对象抛给脚本层。
 */
object WeChatVoiceSender {

    // ===== 表情 =====

    /**
     * 发送表情(WA 签名 sendEmoji(talker, sendPath),sendPath 为本地表情
     * 文件路径)。同步校验通过后提交发送线程,返回 true 仅表示已提交。
     */
    fun sendEmoji(talker: String, emojiPath: String): Boolean {
        if (talker.isEmpty()) {
            Logger.w("WeChatVoiceSender: sendEmoji talker 为空")
            return false
        }
        val file = File(emojiPath)
        if (!file.isFile) {
            Logger.w("WeChatVoiceSender: sendEmoji 文件不存在: $emojiPath")
            return false
        }
        if (Targets.emojiMgrImplClass == null || Targets.emojiSaveThumbMethod == null) {
            Logger.w(
                "WeChatVoiceSender: 表情组件未定位(mgr=${Targets.emojiMgrImplClass} " +
                    "saveThumb=${Targets.emojiSaveThumbMethod}),sendEmoji 不可用"
            )
            return false
        }
        WeChatSender.runAsync("sendEmoji") { sendEmojiBlocking(talker, emojiPath) }
        return true
    }

    /**
     * sendEmoji(talker, path, msgId):WA 语义为表情引用发送。宿主暂无表情
     * 引用的实证通道,降级为普通表情发送(表情本身可达,引用关系缺失)并打日志。
     */
    fun sendEmoji(talker: String, emojiPath: String, msgId: Long): Boolean {
        if (msgId > 0) {
            Logger.w("WeChatVoiceSender: sendEmoji 引用表情暂不支持引用关系,按普通表情发送 msgId=$msgId")
        }
        return sendEmoji(talker, emojiPath)
    }

    /** sendEmoji 的实际工作,只在 WAHost-Sender 线程执行。 */
    private fun sendEmojiBlocking(talker: String, emojiPath: String): Boolean {
        return runCatching {
            val mgr = emojiMgrImpl() ?: run {
                Logger.w("WeChatVoiceSender: sendEmoji 取 EmojiMgrImpl 实例失败")
                return false
            }
            val md5 = processEmojiPath(mgr, emojiPath) ?: run {
                Logger.w("WeChatVoiceSender: sendEmoji processEmojiPath 失败 path=$emojiPath")
                return false
            }
            val storage = emojiInfoStorage() ?: run {
                Logger.w("WeChatVoiceSender: sendEmoji 取 EmojiInfoStorage 实例失败")
                return false
            }
            val info = buildEmojiInfo(storage, md5) ?: run {
                Logger.w("WeChatVoiceSender: sendEmoji 构造 EmojiInfo 失败 md5=$md5")
                return false
            }
            val ok = invokeEmojiSend(mgr, talker, info)
            if (ok) Logger.i("WeChatVoiceSender: sendEmoji 已提交 talker=$talker md5=$md5")
            ok
        }.getOrElse {
            Logger.e("WeChatVoiceSender: sendEmoji 失败", it)
            false
        }
    }

    /** EmojiMgrImpl 实例:服务管理 getService(EmojiFeatureService 类) → 其上返回 impl 类的方法(同 WeKit emojiMgrImpl)。 */
    private fun emojiMgrImpl(): Any? {
        val featureCls = Targets.emojiFeatureServiceClass ?: return null
        val implCls = Targets.emojiMgrImplClass ?: return null
        val service = serviceInstanceFor(featureCls) ?: return null
        val m = Reflect.allMethods(service.javaClass).firstOrNull { mm ->
            !Modifier.isStatic(mm.modifiers) && mm.parameterCount == 0 && mm.returnType == implCls
        } ?: Reflect.allMethods(service.javaClass).firstOrNull { mm ->
            !Modifier.isStatic(mm.modifiers) && mm.returnType == implCls
        } ?: return null
        return runCatching {
            m.invoke(service, *arrayOfNulls<Any>(m.parameterCount))
        }.getOrNull()
    }

    /** processEmojiPath:(Context, String) -> String,文件路径 → 表情 md5(同 WeKit)。 */
    private fun processEmojiPath(mgr: Any, path: String): String? {
        val app = DexResolver.hostApp() ?: return null
        val m = Reflect.allMethods(mgr.javaClass).firstOrNull { mm ->
            mm.parameterCount == 2 &&
                mm.parameterTypes[0] == Context::class.java &&
                mm.parameterTypes[1] == String::class.java &&
                mm.returnType == String::class.java
        } ?: return null
        return runCatching { m.invoke(mgr, app, path) as? String }.getOrNull()
    }

    /** EmojiInfoStorage 实例:EmojiStorageMgr 静态单例 → 其上返回 infoStorage 类的无参方法(同 WeKit)。 */
    private fun emojiInfoStorage(): Any? {
        val mgrCls = Targets.emojiStorageMgrClass ?: return null
        val infoCls = Targets.emojiInfoStorageClass ?: return null
        val mgr = Reflect.allMethods(mgrCls).firstOrNull { m ->
            Modifier.isStatic(m.modifiers) && m.parameterCount == 0 && m.returnType == mgrCls
        }?.let { runCatching { it.invoke(null) }.getOrNull() } ?: return null
        return Reflect.allMethods(mgr.javaClass).firstOrNull { m ->
            !Modifier.isStatic(m.modifiers) && m.parameterCount == 0 && m.returnType == infoCls
        }?.let { runCatching { it.invoke(mgr) }.getOrNull() }
    }

    /** 按 md5 取/建 EmojiInfo:EmojiInfoStorage 上 (String) -> EmojiInfo 的方法(同 WeKit saveEmojiThumb)。 */
    private fun buildEmojiInfo(storage: Any, md5: String): Any? {
        val infoCls = Targets.emojiInfoClass ?: return null
        val m = Reflect.allMethods(storage.javaClass).firstOrNull { mm ->
            mm.parameterCount == 1 &&
                mm.parameterTypes[0] == String::class.java &&
                mm.returnType == infoCls
        } ?: return null
        return runCatching { m.invoke(storage, md5) }.getOrNull()
    }

    /**
     * 调 EmojiMgrImpl 的表情发送方法:(String, EmojiInfo, MsgInfo, ...) -> void,
     * 参数个数 3/4/5 的尾参补法同 WeKit(4 参尾补 null;5 参尾补 null + 0)。
     */
    private fun invokeEmojiSend(mgr: Any, talker: String, emojiInfo: Any): Boolean {
        val infoCls = Targets.emojiInfoClass ?: return false
        val msgInfoCls = Targets.msgInfoClass ?: run {
            Logger.w("WeChatVoiceSender: sendEmoji MsgInfo 类未定位")
            return false
        }
        val m = Reflect.allMethods(mgr.javaClass)
            .filter { mm ->
                mm.parameterCount in 3..5 &&
                    mm.parameterTypes[0] == String::class.java &&
                    mm.parameterTypes[1] == infoCls &&
                    mm.parameterTypes[2] == msgInfoCls &&
                    mm.returnType == Void.TYPE
            }
            .minByOrNull { it.parameterCount }
            ?: run {
                Logger.w("WeChatVoiceSender: sendEmoji 发送方法未找到(mgr=${mgr.javaClass.name})")
                return false
            }
        val args = arrayOfNulls<Any>(m.parameterCount)
        args[0] = talker
        args[1] = emojiInfo
        args[2] = null
        if (m.parameterCount == 5) args[4] = 0
        m.invoke(mgr, *args)
        return true
    }

    // ===== 语音 =====

    /** 发送语音(WA 签名 sendVoice(talker, sendPath)):时长未知,按 0 传入,登记时兜底为 1 秒下限外的值。 */
    fun sendVoice(talker: String, voicePath: String): Boolean =
        sendVoice(talker, voicePath, 0)

    /**
     * 发送语音(WA 签名 sendVoice(talker, sendPath, duration),duration 单位秒)。
     * 同步校验通过后提交发送线程,返回 true 仅表示已提交。
     */
    fun sendVoice(talker: String, voicePath: String, durationSec: Int): Boolean {
        if (talker.isEmpty()) {
            Logger.w("WeChatVoiceSender: sendVoice talker 为空")
            return false
        }
        val file = File(voicePath)
        if (!file.isFile) {
            Logger.w("WeChatVoiceSender: sendVoice 文件不存在: $voicePath")
            return false
        }
        if (Targets.voiceLogicClass == null) {
            Logger.w("WeChatVoiceSender: VoiceLogic 未定位,sendVoice 不可用")
            return false
        }
        val durationMs = (durationSec * 1000).coerceIn(0, 60_000)
        WeChatSender.runAsync("sendVoice") { sendVoiceBlocking(talker, voicePath, durationMs) }
        return true
    }

    /** sendVoice 的实际工作:路线 A 失败自动退路线 B,只在 WAHost-Sender 线程执行。 */
    private fun sendVoiceBlocking(talker: String, voicePath: String, durationMs: Int): Boolean {
        val a = runCatching { sendVoiceRouteA(talker, voicePath, durationMs) }
            .getOrElse {
                Logger.w("WeChatVoiceSender: sendVoice 路线 A 异常: $it")
                false
            }
        if (a) return true
        Logger.w("WeChatVoiceSender: sendVoice 路线 A 未成功,退路线 B")
        return runCatching { sendVoiceRouteB(talker, voicePath, durationMs) }
            .getOrElse {
                Logger.e("WeChatVoiceSender: sendVoice 路线 B 失败", it)
                false
            }
    }

    /** 路线 A(WeKit 主路线):生成文件名 → 拼 voice2 路径 → 拷贝 → setVoice → 启动服务。 */
    private fun sendVoiceRouteA(talker: String, srcPath: String, durationMs: Int): Boolean {
        val logicCls = Targets.voiceLogicClass ?: return false
        val nameGen = resolveVoiceNameGen(logicCls) ?: run {
            Logger.w("WeChatVoiceSender: 路线 A 文件名生成方法未找到")
            return false
        }
        val receiver = if (Modifier.isStatic(nameGen.modifiers)) {
            null
        } else {
            serviceInstanceFor(nameGen.declaringClass)
        }
        if (!Modifier.isStatic(nameGen.modifiers) && receiver == null) {
            Logger.w("WeChatVoiceSender: 路线 A 文件名生成方法取不到接收者")
            return false
        }
        val fileName = runCatching {
            nameGen.invoke(receiver, talker, "amr_") as? String
        }.getOrNull() ?: run {
            Logger.w("WeChatVoiceSender: 路线 A 生成语音文件名失败")
            return false
        }
        val accPath = resolveAccPath() ?: run {
            Logger.w("WeChatVoiceSender: 路线 A AccPath 未解析")
            return false
        }
        val voice2Root = if (accPath.endsWith("/")) accPath + "voice2/" else "$accPath/voice2/"
        val pathGen = resolvePathGen() ?: run {
            Logger.w("WeChatVoiceSender: 路线 A 路径生成方法未找到")
            return false
        }
        val dest = runCatching {
            pathGen.invoke(null, voice2Root, "msg_", fileName, ".amr", 2) as? String
        }.getOrNull() ?: run {
            Logger.w("WeChatVoiceSender: 路线 A 拼目标路径失败")
            return false
        }
        if (!copyVoiceFile(srcPath, dest)) {
            Logger.w("WeChatVoiceSender: 路线 A 拷贝语音文件失败 $srcPath -> $dest")
            return false
        }
        if (!setVoice(fileName, durationMs)) {
            // 同 WeKit:setVoice 返回 false 也继续启动服务尝试发送
            Logger.w("WeChatVoiceSender: setVoice 返回 false,仍启动语音服务 fileName=$fileName")
        }
        val started = startVoiceService()
        if (started) {
            Logger.i("WeChatVoiceSender: sendVoice 已提交(路线 A) talker=$talker file=$fileName")
        }
        return started
    }

    /** 路线 B(WAuxv 形态):静态生成相对路径 → getAmrFullPath 展开 → 拷贝 → setVoice → 启动服务。 */
    private fun sendVoiceRouteB(talker: String, srcPath: String, durationMs: Int): Boolean {
        val logicCls = Targets.voiceLogicClass ?: return false
        val partial = Reflect.allMethods(logicCls).firstOrNull { m ->
            Modifier.isStatic(m.modifiers) && m.parameterCount == 2 &&
                m.parameterTypes[0] == String::class.java &&
                m.parameterTypes[1] == String::class.java &&
                m.returnType == String::class.java
        }?.let {
            runCatching { it.invoke(null, talker, "amr_") as? String }.getOrNull()
        } ?: run {
            Logger.w("WeChatVoiceSender: 路线 B 语音名生成失败")
            return false
        }
        val full = getVoiceFullPath(partial) ?: run {
            Logger.w("WeChatVoiceSender: 路线 B getAmrFullPath 失败 partial=$partial")
            return false
        }
        if (!copyVoiceFile(srcPath, full)) {
            Logger.w("WeChatVoiceSender: 路线 B 拷贝语音文件失败 $srcPath -> $full")
            return false
        }
        setVoice(partial, durationMs)
        val started = startVoiceService()
        if (started) {
            Logger.i("WeChatVoiceSender: sendVoice 已提交(路线 B) talker=$talker file=$partial")
        }
        return started
    }

    /** VoiceLogic 上的文件名生成方法:(String, ?)->String(同 WeKit voiceNameGenMethod 的形态)。 */
    private fun resolveVoiceNameGen(logicCls: Class<*>): Method? {
        return Reflect.allMethods(logicCls).firstOrNull { m ->
            m.parameterCount == 2 &&
                m.parameterTypes[0] == String::class.java &&
                m.returnType == String::class.java
        }
    }

    /** 平台路径工具上的拼装方法:static (String, String, String, String, int)->String(同 WeKit pathGenMethod)。 */
    private fun resolvePathGen(): Method? {
        val cls = Targets.voicePathUtilClass ?: return null
        return Reflect.allMethods(cls).firstOrNull { m ->
            Modifier.isStatic(m.modifiers) && m.parameterCount == 5 &&
                m.parameterTypes[0] == String::class.java &&
                m.parameterTypes[1] == String::class.java &&
                m.parameterTypes[2] == String::class.java &&
                m.parameterTypes[3] == String::class.java &&
                (m.parameterTypes[4] == Int::class.javaPrimitiveType ||
                    m.parameterTypes[4] == Int::class.java) &&
                m.returnType == String::class.java
        }
    }

    /**
     * VoiceLogic.setVoice:static (String, int, int, MsgInfo[, String]) -> boolean
     * (同 WeKit methodSetVoice 的两组签名;5 参时尾参传空串,让 VoiceLogic
     * 自己生成 msgsource)。登记成功返回 true。
     */
    private fun setVoice(fileName: String, durationMs: Int): Boolean {
        val logicCls = Targets.voiceLogicClass ?: return false
        val infoName = Targets.msgInfoClass?.name
        val m = Reflect.allMethods(logicCls).firstOrNull { mm ->
            Modifier.isStatic(mm.modifiers) &&
                (mm.returnType == Boolean::class.javaPrimitiveType ||
                    mm.returnType == Boolean::class.java) &&
                (mm.parameterCount == 4 || mm.parameterCount == 5) &&
                mm.parameterTypes[0] == String::class.java &&
                (mm.parameterTypes[1] == Int::class.javaPrimitiveType ||
                    mm.parameterTypes[1] == Int::class.java) &&
                (mm.parameterTypes[2] == Int::class.javaPrimitiveType ||
                    mm.parameterTypes[2] == Int::class.java) &&
                (infoName == null || mm.parameterTypes[3].name == infoName)
        } ?: run {
            Logger.w("WeChatVoiceSender: VoiceLogic.setVoice 未找到")
            return false
        }
        val dur = durationMs.coerceIn(1, 60_000)
        return runCatching {
            if (m.parameterCount == 4) {
                m.invoke(null, fileName, dur, 0, null) as? Boolean ?: false
            } else {
                m.invoke(null, fileName, dur, 0, null, "") as? Boolean ?: false
            }
        }.getOrElse {
            Logger.w("WeChatVoiceSender: setVoice 调用失败: $it")
            false
        }
    }

    /**
     * 启动 SceneVoiceService 触发发送:先按 WeKit 的方式从
     * SceneVoiceService 类的静态无参 getter 拿服务实例(返回类型为
     * startRecvAndSend 的声明类),优先调 run()(在服务自己的 looper
     * 线程派发;直接在发送线程调 startRecvAndSend 会因无 Looper 构造
     * Handler 抛 "looper and serial is null!",WeKit 注释有此教训),
     * run 未定位才退回 startRecvAndSend(接收者/参数口径同 WeKit)。
     */
    private fun startVoiceService(): Boolean {
        val startMethod = Targets.voiceStartRecvAndSendMethod ?: run {
            Logger.w("WeChatVoiceSender: startRecvAndSend 未定位,语音服务无法启动")
            return false
        }
        val svcCls = Targets.sceneVoiceServiceClass ?: run {
            Logger.w("WeChatVoiceSender: SceneVoiceService 类未定位")
            return false
        }
        val serviceType = startMethod.declaringClass
        val getter = Reflect.allMethods(svcCls).firstOrNull { m ->
            Modifier.isStatic(m.modifiers) && m.parameterCount == 0 && m.returnType == serviceType
        } ?: run {
            Logger.w("WeChatVoiceSender: SceneVoiceService 静态 getter 未找到")
            return false
        }
        val service = runCatching { getter.invoke(null) }.getOrNull() ?: run {
            Logger.w("WeChatVoiceSender: SceneVoiceService 实例获取失败")
            return false
        }
        val runMethod = Targets.voiceRunMethod
        if (runMethod != null) {
            return runCatching {
                runMethod.invoke(service)
                true
            }.getOrElse {
                Logger.w("WeChatVoiceSender: SceneVoiceService.run() 调用失败: $it")
                false
            }
        }
        val receiver = if (Modifier.isStatic(startMethod.modifiers)) {
            null
        } else {
            serviceInstanceFor(startMethod.declaringClass) ?: service
        }
        return runCatching {
            startMethod.invoke(receiver, service)
            true
        }.getOrElse {
            Logger.w("WeChatVoiceSender: startRecvAndSend 调用失败: $it")
            false
        }
    }

    /** getAmrFullPath:相对路径 → 语音文件全路径(调用形态同 WeKit:(接收者, null, encPath, true))。 */
    private fun getVoiceFullPath(encPath: String): String? {
        val m = Targets.voiceGetAmrFullPathMethod ?: return null
        if (m.parameterCount != 3) {
            Logger.w("WeChatVoiceSender: getAmrFullPath 参数个数异常: ${m.parameterCount}")
            return null
        }
        val receiver = if (Modifier.isStatic(m.modifiers)) {
            null
        } else {
            serviceInstanceFor(m.declaringClass)
        }
        if (!Modifier.isStatic(m.modifiers) && receiver == null) return null
        return runCatching { m.invoke(receiver, null, encPath, true) as? String }.getOrNull()
    }

    @Volatile
    private var cachedAccPath: String? = null

    /**
     * 账号数据根目录(AccPath):同 WeKit getAccPath —— MMKernel.getStorage()
     * 拿 CoreStorage,扫其类层次上无参、返回 String 的方法,值含 "MicroMsg"
     * 且以 "/" 结尾的即是。解析成功后缓存。
     */
    private fun resolveAccPath(): String? {
        cachedAccPath?.let { return it }
        val getStorage = Targets.mmKernelGetStorageMethod ?: return null
        val core = runCatching { getStorage.invoke(null) }.getOrNull() ?: return null
        var cls: Class<*>? = core.javaClass
        while (cls != null && cls != Any::class.java) {
            val candidates = cls.declaredMethods.filter {
                it.parameterCount == 0 && it.returnType == String::class.java &&
                    it.name != "toString"
            }
            for (m in candidates) {
                val v = runCatching {
                    m.isAccessible = true
                    m.invoke(core) as? String
                }.getOrNull()
                if (v != null && v.contains("MicroMsg") && v.endsWith("/")) {
                    cachedAccPath = v
                    Logger.i(
                        "WeChatVoiceSender: AccPath 已解析 ${core.javaClass.name}.${m.name} -> $v"
                    )
                    return v
                }
            }
            cls = cls.superclass
        }
        Logger.w("WeChatVoiceSender: AccPath 解析失败(CoreStorage=${core.javaClass.name})")
        return null
    }

    /**
     * 拷贝语音文件到微信 voice2 目录:优先微信 VFS(VFSFileOp 的静态
     * (String)->InputStream 读 / (String, boolean)->OutputStream 写 /
     * (String)->boolean 验存,同 WeKit copyFileViaVfs 的形态挑法),
     * VFS 不可用或失败退回普通文件 IO(目标父目录自动创建)。
     */
    private fun copyVoiceFile(src: String, dst: String): Boolean {
        val vfs = Targets.vfsClass
        if (vfs != null) {
            val ok = runCatching {
                val read = Reflect.allMethods(vfs).firstOrNull { m ->
                    Modifier.isStatic(m.modifiers) && m.parameterCount == 1 &&
                        m.parameterTypes[0] == String::class.java &&
                        InputStream::class.java.isAssignableFrom(m.returnType)
                }
                val write = Reflect.allMethods(vfs).firstOrNull { m ->
                    Modifier.isStatic(m.modifiers) && m.parameterCount == 2 &&
                        m.parameterTypes[0] == String::class.java &&
                        (m.parameterTypes[1] == Boolean::class.javaPrimitiveType ||
                            m.parameterTypes[1] == Boolean::class.java) &&
                        OutputStream::class.java.isAssignableFrom(m.returnType)
                }
                val exists = Reflect.allMethods(vfs).firstOrNull { m ->
                    Modifier.isStatic(m.modifiers) && m.parameterCount == 1 &&
                        m.parameterTypes[0] == String::class.java &&
                        (m.returnType == Boolean::class.javaPrimitiveType ||
                            m.returnType == Boolean::class.java)
                }
                if (read == null || write == null) return@runCatching false
                val input = read.invoke(null, src) as? InputStream ?: return@runCatching false
                val output = write.invoke(null, dst, false) as? OutputStream
                    ?: return@runCatching false
                input.use { i -> output.use { o -> i.copyTo(o) } }
                exists?.let { it.invoke(null, dst) as? Boolean } ?: true
            }.getOrElse {
                Logger.w("WeChatVoiceSender: VFS 拷贝失败,退回普通文件拷贝: $it")
                false
            }
            if (ok) return true
        }
        return runCatching {
            val dstFile = File(dst)
            dstFile.parentFile?.mkdirs()
            FileInputStream(src).use { i ->
                FileOutputStream(dstFile).use { o -> i.copyTo(o) }
            }
            dstFile.isFile && dstFile.length() > 0
        }.getOrElse {
            Logger.w("WeChatVoiceSender: 文件拷贝失败 $src -> $dst: $it")
            false
        }
    }

    // ===== 共用 =====

    /** 经 MMKernel 服务管理静态 getService(Class) 取服务实例(同 WeKit getServiceByClass)。 */
    private fun serviceInstanceFor(cls: Class<*>): Any? {
        val getService = Targets.serviceManagerGetServiceMethod ?: run {
            Logger.w("WeChatVoiceSender: getService 方法未定位")
            return null
        }
        return runCatching { getService.invoke(null, cls) }.getOrElse {
            Logger.w("WeChatVoiceSender: getService(${cls.name}) 调用失败: $it")
            null
        }
    }
}
