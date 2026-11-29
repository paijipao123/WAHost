package simple.hook.webox.core

import android.app.Activity
import android.app.AlertDialog
import android.content.Context
import android.content.DialogInterface
import android.content.Intent
import android.os.Handler
import android.os.Looper
import android.widget.EditText
import android.widget.TextView
import de.robv.android.xposed.XC_MethodHook
import de.robv.android.xposed.XposedBridge
import java.lang.ref.WeakReference
import java.lang.reflect.Method

/**
 * UI 界面家族扩容(第六批):页面打开 / 当前界面查询 / 对话框。
 *
 * 页面打开:全部是微信自己的显式组件 Intent,类名与 extra 键移植
 * Ujhhgtg/WeKit —— openChat/openContactInfo/openContactSettings/
 * openUserMoments 出自 WeApi.openContact/openMoments;openMoments/
 * openScan/openWeChatSettings/openFavorites/openFinder/openAddFriends
 * 的类名出自 WeKit AddMainScreenFab 预设与 HomeSidePanelActions 的
 * startWeChatActivity 调用点。这些类名均不混淆(微信 UI 入口类),
 * 从当前 Activity(微信进程内)启动,不依赖 exported。
 *
 * 当前界面查询:hook android.app.Activity 的 onResume/onPause 只跟踪
 * 微信包内的 Activity(类名过滤),弱引用持有当前 Activity;
 * getTopActivity 的 ActivityThread 反射读法与 ApiBridge 既有实现
 * 同法,作跟踪未就绪时的兜底。
 *
 * 对话框:showDialog 优先走微信自带 MMAlert(方法由 Targets 用
 * [Targets.pickMmAlertMethod] 三级判据与定位共用同一套挑法挑好,
 * 存 Targets.mmAlertMethod),未定位/调用失败时退回系统
 * AlertDialog;showConfirmDialog/showInputDialog 走系统 AlertDialog
 * (MMAlert 无输入形态)。全部切主线程执行,按钮回调由调用方
 * (ApiBridge)经 PluginHost 分发,不在这里直接跑插件代码。
 */
object WeChatUiExt {

    private const val PKG_WECHAT = "com.tencent.mm"
    private const val CLS_CHATTING_UI = "com.tencent.mm.ui.chatting.ChattingUI"
    private const val CLS_CONTACT_INFO_UI = "com.tencent.mm.plugin.profile.ui.ContactInfoUI"
    private const val CLS_PROFILE_SETTING_UI = "com.tencent.mm.plugin.profile.ui.ProfileSettingUI"
    private const val CLS_SNS_USER_UI = "com.tencent.mm.plugin.sns.ui.SnsUserUI"
    private const val CLS_SNS_TIMELINE_UI = "com.tencent.mm.plugin.sns.ui.improve.ImproveSnsTimelineUI"
    private const val CLS_SCAN_UI = "com.tencent.mm.plugin.scanner.ui.BaseScanUI"
    private const val CLS_MAIN_SETTINGS_UI = "com.tencent.mm.plugin.setting.ui.setting_new.MainSettingsUI"
    private const val CLS_FAVORITE_UI = "com.tencent.mm.plugin.fav.ui.FavoriteIndexUI"
    private const val CLS_FINDER_UI = "com.tencent.mm.plugin.finder.ui.FinderHomeAffinityUI"
    private const val CLS_ADD_FRIENDS_UI = "com.tencent.mm.plugin.subapp.ui.pluginapp.AddMoreFriendsUI"
    private const val CLS_CHATROOM_INFO_UI = "com.tencent.mm.chatroom.ui.ChatroomInfoUI"
    private const val CLS_SNS_UPLOAD_UI = "com.tencent.mm.plugin.sns.ui.SnsUploadUI"
    // 第八批:个人信息页(setting_new 容器 + key_config_item 定位到
    // 个人信息组,WeKit HomeSidePanelState.openPersonalProfileActivity
    // 实证;旧版回退 legacy 类,WeKit CenterProfileCard 亦直开此类)
    private const val CLS_COMMON_SETTINGS_UI = "com.tencent.mm.plugin.setting.ui.setting_new.CommonSettingsUI"
    private const val CLS_LEGACY_PERSONAL_INFO_UI = "com.tencent.mm.plugin.setting.ui.setting.SettingsPersonalInfoUI"
    // 第八批:我的二维码页(WeKit Themes 以该类名识别二维码页 Activity)
    private const val CLS_SELF_QR_UI = "com.tencent.mm.plugin.setting.ui.setting.ColorfulSelfQRCodeUI"
    // 第八批:朋友圈互动消息页(WeKit AlwaysShowInteractionEntry 实证:
    // SnsMsgUIWithAll 为「全部互动消息」页)
    private const val CLS_SNS_MSG_UI = "com.tencent.mm.plugin.sns.ui.SnsMsgUIWithAll"
    // 第八批:购物页(WeKit AddMainScreenFab / HomeSidePanelActions 预设类名)
    private const val CLS_MALL_UI = "com.tencent.mm.plugin.mall.ui.MallIndexUIv2"
    // 第八批:主页 tab 容器(WeKit ReplaceNavigationBar 实证:MainTabUI
    // 持有 mViewPager,类型为此 WxViewPager;逻辑序 0 微信 / 1 通讯录
    // / 2 发现 / 3 我)
    private const val CLS_WX_VIEW_PAGER = "com.tencent.mm.ui.mogic.WxViewPager"

    private val mainHandler = Handler(Looper.getMainLooper())

    @Volatile
    private var currentActivityRef: WeakReference<Activity>? = null

    @Volatile
    private var foreground = false

    /** 装配:跟踪微信当前 Activity(供当前界面查询与页面打开的 Context)。 */
    fun hook() {
        runCatching {
            XposedBridge.hookAllMethods(Activity::class.java, "onResume", object : XC_MethodHook() {
                override fun afterHookedMethod(param: MethodHookParam) {
                    val act = param.thisObject as? Activity ?: return
                    if (!act.javaClass.name.startsWith(PKG_WECHAT)) return
                    currentActivityRef = WeakReference(act)
                    foreground = true
                }
            })
            XposedBridge.hookAllMethods(Activity::class.java, "onPause", object : XC_MethodHook() {
                override fun beforeHookedMethod(param: MethodHookParam) {
                    val act = param.thisObject as? Activity ?: return
                    if (currentActivityRef?.get() === act) foreground = false
                }
            })
            Logger.i("WeChatUiExt: Activity 跟踪已 hook(当前界面查询)")
        }.onFailure { Logger.w("WeChatUiExt: Activity 跟踪 hook 失败: $it") }
    }

    /** 当前微信 Activity:跟踪值优先,失效时用 ActivityThread 反射兜底。 */
    fun currentActivity(): Activity? {
        currentActivityRef?.get()?.let { return it }
        return topActivityByThread()
    }

    /** ActivityThread.mActivities 反射读当前未暂停的 Activity(与 ApiBridge.getTopActivity 同法)。 */
    private fun topActivityByThread(): Activity? = runCatching {
        val at = Class.forName("android.app.ActivityThread")
            .getMethod("currentActivityThread").invoke(null) ?: return null
        @Suppress("UNCHECKED_CAST")
        val activities = Reflect.getField(at, "mActivities") as? Map<Any, Any> ?: return null
        for (record in activities.values) {
            val paused = Reflect.getField(record, "paused") as? Boolean ?: true
            if (!paused) {
                return Reflect.getField(record, "activity") as? Activity
            }
        }
        null
    }.getOrNull()

    // ---- 当前界面查询 ----

    /** 当前界面 Activity 的完整类名;取不到返回空串。 */
    fun getCurrentActivityName(): String = currentActivity()?.javaClass?.name ?: ""

    /** 微信是否在前台(有自家 Activity 处于 resumed)。 */
    fun isForeground(): Boolean = foreground || currentActivity() != null

    /** 当前是否在聊天页。 */
    fun isInChat(): Boolean {
        val name = getCurrentActivityName()
        return name == CLS_CHATTING_UI || name.endsWith(".ChattingUI")
    }

    /** 当前页面标识:home/chat/moments/settings/contact_info/webview,其余回退简单类名,无界面时空串。 */
    fun getCurrentPage(): String {
        val name = getCurrentActivityName()
        if (name.isEmpty()) return ""
        return when {
            name.endsWith(".LauncherUI") -> "home"
            name == CLS_CHATTING_UI || name.endsWith(".ChattingUI") -> "chat"
            name.contains(".plugin.sns.ui.") -> "moments"
            name.endsWith(".MainSettingsUI") || name.contains(".plugin.setting.ui.") -> "settings"
            name == CLS_CONTACT_INFO_UI -> "contact_info"
            name.contains(".plugin.webview.") -> "webview"
            else -> name.substringAfterLast('.')
        }
    }

    // ---- 页面打开 ----

    /**
     * 以显式组件打开微信内部页面(主线程执行)。Context 取当前
     * Activity,缺失时退回 Application 并加 NEW_TASK 标记。
     * @return true 表示 startActivity 已提交(页面类不存在等失败返回 false 并打日志)。
     */
    fun openActivity(className: String, extras: Map<String, String>): Boolean {
        if (className.isBlank()) return false
        val submitted = booleanArrayOf(false)
        val task = Runnable {
            runCatching {
                val intent = Intent().apply {
                    setClassName(PKG_WECHAT, className)
                    for ((k, v) in extras) putExtra(k, v)
                }
                val act = currentActivity()
                if (act != null) {
                    act.startActivity(intent)
                } else {
                    val app = DexResolver.hostApp()
                        ?: throw IllegalStateException("无当前 Activity 且 Application 不可用")
                    intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                    (app as Context).startActivity(intent)
                }
                submitted[0] = true
            }.onFailure { Logger.w("WeChatUiExt: 打开页面失败 $className: $it") }
        }
        if (Looper.myLooper() == Looper.getMainLooper()) {
            task.run()
        } else {
            mainHandler.post(task)
            // startActivity 提交是瞬时动作,不等结果;submitted 只在同线程路径有意义,
            // 跨线程一律以「已投递」为准返回 true(失败细节看日志)。
            return true
        }
        return submitted[0]
    }

    /**
     * 带类型 extras 的页面打开(第八批,红包领取页用):extras 值支持
     * String / Int / Boolean / ByteArray,主线程同步执行并回传结果
     * (类不可解析 / 启动异常返回 false)。类名可为 DexKit 定位到的
     * 混淆页(红包领取页),不要求是未混淆入口类。
     */
    fun openActivityTyped(className: String, extras: Map<String, Any?>): Boolean {
        if (className.isBlank()) return false
        return runOnMain {
            val intent = Intent().apply {
                setClassName(PKG_WECHAT, className)
                for ((k, v) in extras) {
                    when (v) {
                        is String -> putExtra(k, v)
                        is Int -> putExtra(k, v)
                        is Boolean -> putExtra(k, v)
                        is ByteArray -> putExtra(k, v)
                        null -> Unit
                        else -> putExtra(k, v.toString())
                    }
                }
            }
            val act = currentActivity()
            if (act != null) {
                if (intent.resolveActivity(act.packageManager) == null) {
                    Logger.w("WeChatUiExt: openActivityTyped 类不可解析 $className")
                    return@runOnMain false
                }
                runCatching { act.startActivity(intent) }.getOrElse {
                    Logger.w("WeChatUiExt: openActivityTyped 启动失败 $className: $it")
                    return@runOnMain false
                }
            } else {
                val app = DexResolver.hostApp() ?: return@runOnMain false
                intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                runCatching { (app as Context).startActivity(intent) }.getOrElse {
                    Logger.w("WeChatUiExt: openActivityTyped 启动失败 $className: $it")
                    return@runOnMain false
                }
            }
            true
        }
    }

    /** 打开与某人的聊天页(WeKit WeApi:ChattingUI + Chat_User)。 */
    fun openChat(talker: String): Boolean =
        openActivity(CLS_CHATTING_UI, mapOf("Chat_User" to talker))

    /** 打开好友资料页(WeKit WeApi:ContactInfoUI + Contact_User)。 */
    fun openContactInfo(wxid: String): Boolean =
        openActivity(CLS_CONTACT_INFO_UI, mapOf("Contact_User" to wxid))

    /** 打开好友资料设置页(WeKit WeApi:ProfileSettingUI + Contact_User)。 */
    fun openContactSettings(wxid: String): Boolean =
        openActivity(CLS_PROFILE_SETTING_UI, mapOf("Contact_User" to wxid))

    /** 打开某人的朋友圈页(WeKit WeApi:SnsUserUI + sns_userName)。 */
    fun openUserMoments(wxid: String): Boolean =
        openActivity(CLS_SNS_USER_UI, mapOf("sns_userName" to wxid))

    /** 打开朋友圈时间线(WeKit 预设类名 ImproveSnsTimelineUI)。 */
    fun openMoments(): Boolean = openActivity(CLS_SNS_TIMELINE_UI, emptyMap())

    /** 打开扫一扫(WeKit 预设类名 BaseScanUI)。 */
    fun openScan(): Boolean = openActivity(CLS_SCAN_UI, emptyMap())

    /** 打开微信设置页(WeKit 预设类名 MainSettingsUI)。 */
    fun openWeChatSettings(): Boolean = openActivity(CLS_MAIN_SETTINGS_UI, emptyMap())

    /** 打开收藏页(WeKit 预设类名 FavoriteIndexUI)。 */
    fun openFavorites(): Boolean = openActivity(CLS_FAVORITE_UI, emptyMap())

    /** 打开视频号主页(WeKit 预设类名 FinderHomeAffinityUI)。 */
    fun openFinder(): Boolean = openActivity(CLS_FINDER_UI, emptyMap())

    /** 打开添加朋友页(WeKit HomeSidePanelActions 类名 AddMoreFriendsUI)。 */
    fun openAddFriends(): Boolean = openActivity(CLS_ADD_FRIENDS_UI, emptyMap())

    /**
     * 打开群聊信息页(第七批):类名 com.tencent.mm.chatroom.ui.
     * ChatroomInfoUI 不混淆(WeKit WeContactPrefsScreenApi 以编译期
     * 桩类直接引用并 hook 其 initView);extra RoomInfo_Id 是微信
     * 页面间传群 id 的标准键(WeKit ActivityUtils.currentWxId 即
     * 从页面 Intent 的 RoomInfo_Id 读当前群)。置信度:中高。
     */
    fun openChatroomInfo(talker: String): Boolean =
        openActivity(CLS_CHATROOM_INFO_UI, mapOf("RoomInfo_Id" to talker))

    /**
     * 打开发朋友圈编辑页(第七批):类名 com.tencent.mm.plugin.sns.
     * ui.SnsUploadUI 不混淆(WeKit WeMomentsApi 的 MOMENTS_CLASS
     * 常量,且以 "MicroMsg.SnsUploadUI" 串定位其 initView);无
     * extra 直开即空白图文编辑页。置信度:中高。
     */
    fun openSnsPost(): Boolean = openActivity(CLS_SNS_UPLOAD_UI, emptyMap())

    // ---- 第八批:个人/发现页面 ----

    /**
     * 打开个人信息页(第八批):先试 setting_new 容器 CommonSettingsUI
     * + extra key_config_item="SettingGroup_Main_PersonalInfo"
     * (WeKit HomeSidePanelState.openPersonalProfileActivity 原样),
     * 类不可解析时回退旧版 SettingsPersonalInfoUI(WeKit
     * CenterProfileCard 直开实证)。同步在主线程判定,两条都失败
     * 返回 false。置信度:高(WeKit 两处实证)。
     */
    fun openSelfInfo(): Boolean {
        return runOnMain {
            val ctx = currentActivity() ?: run {
                Logger.w("WeChatUiExt: openSelfInfo 无当前 Activity,放弃")
                return@runOnMain false
            }
            val newIntent = Intent().apply {
                setClassName(PKG_WECHAT, CLS_COMMON_SETTINGS_UI)
                putExtra("key_config_item", "SettingGroup_Main_PersonalInfo")
            }
            if (newIntent.resolveActivity(ctx.packageManager) != null) {
                runCatching { ctx.startActivity(newIntent) }.isSuccess
            } else {
                val legacyIntent = Intent().setClassName(PKG_WECHAT, CLS_LEGACY_PERSONAL_INFO_UI)
                if (legacyIntent.resolveActivity(ctx.packageManager) == null) {
                    Logger.w("WeChatUiExt: openSelfInfo 两条类名都不可解析")
                    false
                } else {
                    runCatching { ctx.startActivity(legacyIntent) }.isSuccess
                }
            }
        }
    }

    /** 打开我的二维码页(第八批;WeKit Themes 类名识别实证)。置信度:中。 */
    fun openMyQrCode(): Boolean = openActivity(CLS_SELF_QR_UI, emptyMap())

    /** 打开朋友圈互动消息页(第八批;WeKit AlwaysShowInteractionEntry 实证)。置信度:中高。 */
    fun openMomentsMsg(): Boolean = openActivity(CLS_SNS_MSG_UI, emptyMap())

    /** 打开购物页(第八批;WeKit FAB 预设类名 MallIndexUIv2)。置信度:中高。 */
    fun openShopping(): Boolean = openActivity(CLS_MALL_UI, emptyMap())

    // ---- 第八批:主页 tab 切换 / 聊天标题 ----

    /**
     * 切换微信主页 tab(第八批):index 逻辑序 0=微信 / 1=通讯录 /
     * 2=发现 / 3=我。路线:当前 Activity 须为 LauncherUI,在其视图
     * 树里找 MainTabUI 的 WxViewPager(WeKit ReplaceNavigationBar
     * 实证 MainTabUI 持有 mViewPager 且 setCurrentItem(int, boolean)
     * 即原生的切页入口,手指滑动走的也是它,底部栏高亮由 pager 的
     * 页面变更监听同步),反射调 setCurrentItem(index, false)。
     * 不在主页 / 找不到 pager 返回 false。置信度:中。
     */
    fun switchToTab(index: Int): Boolean {
        if (index !in 0..3) return false
        return runOnMain {
            val act = currentActivity() ?: return@runOnMain false
            if (!act.javaClass.name.endsWith(".LauncherUI")) {
                Logger.w("WeChatUiExt: switchToTab 当前不在主页(${act.javaClass.name})")
                return@runOnMain false
            }
            val decor = act.window?.decorView ?: return@runOnMain false
            val pager = findViewByClassName(decor, CLS_WX_VIEW_PAGER) ?: run {
                Logger.w("WeChatUiExt: switchToTab 未找到 WxViewPager")
                return@runOnMain false
            }
            val method = Reflect.allMethods(pager.javaClass).firstOrNull { m ->
                m.name == "setCurrentItem" && m.parameterCount == 2 &&
                    (m.parameterTypes[0] == Int::class.javaPrimitiveType ||
                        m.parameterTypes[0] == Int::class.java)
            } ?: Reflect.allMethods(pager.javaClass).firstOrNull { m ->
                m.name == "setCurrentItem" && m.parameterCount == 1
            } ?: run {
                Logger.w("WeChatUiExt: switchToTab WxViewPager 无 setCurrentItem 方法")
                return@runOnMain false
            }
            runCatching {
                if (method.parameterCount == 2) method.invoke(pager, index, false)
                else method.invoke(pager, index)
                true
            }.getOrElse {
                Logger.w("WeChatUiExt: switchToTab 调用失败: $it")
                false
            }
        }
    }

    /** 按名切换主页 tab(name 见 ApiBridge.switchToTab 的映射表)。 */
    fun switchToTabByName(name: String): Boolean {
        val index = when (name.trim().lowercase()) {
            "wechat", "chat", "home", "微信" -> 0
            "contacts", "address", "addressbook", "通讯录" -> 1
            "discover", "find", "发现" -> 2
            "me", "profile", "mine", "我" -> 3
            else -> return false
        }
        return switchToTab(index)
    }

    /**
     * 当前聊天页标题文本(第八批):在 ChattingUI 的视图树里找与当前
     * 会话显示名一致(或以其开头的,如群标题带 "(93)" 后缀)的
     * TextView 并返回其全文;找不到回退显示名本身。不在聊天页
     * 返回空串。置信度:中低(标题控件无定位实证,靠文本匹配)。
     */
    fun getChatTitle(): String {
        if (!isInChat()) return ""
        val talker = CurrentConversation.targetTalker
        if (talker.isEmpty()) return ""
        val display = runCatching { WeChatContacts.getDisplayName(talker) }.getOrDefault("")
        if (display.isEmpty()) return ""
        val act = currentActivity() ?: return display
        val decor = act.window?.decorView ?: return display
        val texts = ArrayList<String>()
        collectTextViewTexts(decor, texts)
        return texts.firstOrNull { it == display }
            ?: texts.firstOrNull { it.startsWith(display) }
            ?: display
    }

    private fun findViewByClassName(root: android.view.View, className: String): android.view.View? {
        if (root.javaClass.name == className) return root
        if (root is android.view.ViewGroup) {
            for (i in 0 until root.childCount) {
                val hit = findViewByClassName(root.getChildAt(i), className)
                if (hit != null) return hit
            }
        }
        return null
    }

    private fun collectTextViewTexts(root: android.view.View, out: ArrayList<String>) {
        if (root is android.widget.TextView) {
            val t = root.text?.toString() ?: ""
            if (t.isNotEmpty()) out.add(t)
        }
        if (root is android.view.ViewGroup) {
            for (i in 0 until root.childCount) {
                collectTextViewTexts(root.getChildAt(i), out)
            }
        }
    }

    // ---- 对话框 ----

    /**
     * 显示对话框(主线程):优先 MMAlert 原生静态方法,未定位/失败退回
     * 系统 AlertDialog。[onOk]/[onCancel] 为已适配好的监听动作,由
     * 调用方负责把插件回调分发出去,这里只接平台监听。
     * @return true 表示对话框已提交显示。
     */
    fun showDialog(
        title: String,
        content: String,
        okText: String,
        cancelText: String,
        onOk: () -> Unit,
        onCancel: () -> Unit
    ): Boolean {
        return runOnMain {
            val ctx = currentActivity() ?: run {
                Logger.w("WeChatUiExt: showDialog 无当前 Activity,放弃")
                return@runOnMain false
            }
            if (tryShowMmAlert(ctx, title, content, okText, cancelText, onOk, onCancel)) {
                return@runOnMain true
            }
            runCatching {
                val builder = AlertDialog.Builder(ctx)
                    .setTitle(title)
                    .setMessage(content)
                    .setPositiveButton(okText) { _, _ -> onOk() }
                if (cancelText.isNotEmpty()) {
                    builder.setNegativeButton(cancelText) { _, _ -> onCancel() }
                } else {
                    builder.setOnCancelListener { onCancel() }
                }
                builder.show()
                true
            }.getOrElse {
                Logger.w("WeChatUiExt: showDialog 系统对话框失败: $it")
                false
            }
        }
    }

    /**
     * MMAlert 路线:方法优先用定位时已挑好的 [Targets.mmAlertMethod];
     * 缺方法时(旧定位结果)再用 [Targets.pickMmAlertMethod] 同一套
     * 判据补挑一次,不在这里另写判据。实参按目标方法签名逐位组装
     * (见 [buildMmAlertArgs]),组装/调用失败退回系统对话框。
     */
    private fun tryShowMmAlert(
        ctx: Context,
        title: String,
        content: String,
        okText: String,
        cancelText: String,
        onOk: () -> Unit,
        onCancel: () -> Unit
    ): Boolean {
        val cls = Targets.mmAlertClass ?: return false
        val method = Targets.mmAlertMethod ?: Targets.pickMmAlertMethod(cls) ?: run {
            Logger.w("WeChatUiExt: MMAlert 上未找到目标静态方法,退回系统对话框")
            return false
        }
        return runCatching {
            method.invoke(
                null,
                *buildMmAlertArgs(method, ctx, title, content, okText, cancelText, onOk, onCancel)
            )
            true
        }.getOrElse {
            Logger.w("WeChatUiExt: MMAlert 调用失败,退回系统对话框: $it")
            false
        }
    }

    /**
     * 依目标方法签名逐位组装实参:Context 位传 [ctx];String/
     * CharSequence 位按 WeKit WeAlertDialogApi 的实参序
     * (content, title, okText, cancelText) 依次消耗,多出的文本位
     * 填空串;OnClickListener 位首个为确定、其余为取消;宽松形态
     * 多出的 int/boolean 位填 0/false;其余类型填 null。
     */
    private fun buildMmAlertArgs(
        method: Method,
        ctx: Context,
        title: String,
        content: String,
        okText: String,
        cancelText: String,
        onOk: () -> Unit,
        onCancel: () -> Unit
    ): Array<Any?> {
        val texts = listOf(content, title, okText, cancelText)
        var textIdx = 0
        var listenerSeen = 0
        return method.parameterTypes.map { t ->
            when {
                Context::class.java.isAssignableFrom(t) -> ctx
                t == String::class.java || t == CharSequence::class.java ->
                    texts.getOrElse(textIdx++) { "" }
                t == DialogInterface.OnClickListener::class.java -> {
                    listenerSeen++
                    if (listenerSeen == 1) {
                        DialogInterface.OnClickListener { _, _ -> onOk() }
                    } else {
                        DialogInterface.OnClickListener { _, _ -> onCancel() }
                    }
                }
                t == Integer.TYPE || t == Integer::class.java -> 0
                t == java.lang.Boolean.TYPE || t == java.lang.Boolean::class.java -> false
                else -> null
            }
        }.toTypedArray()
    }

    /** 确认框(系统 AlertDialog):确定回调 [onResult](true),取消/关闭回调 [onResult](false)。 */
    fun showConfirmDialog(title: String, content: String, onResult: (Boolean) -> Unit): Boolean {
        return runOnMain {
            val ctx = currentActivity() ?: run {
                Logger.w("WeChatUiExt: showConfirmDialog 无当前 Activity,放弃")
                return@runOnMain false
            }
            runCatching {
                AlertDialog.Builder(ctx)
                    .setTitle(title)
                    .setMessage(content)
                    .setPositiveButton("确定") { _, _ -> onResult(true) }
                    .setNegativeButton("取消") { _, _ -> onResult(false) }
                    .setOnCancelListener { onResult(false) }
                    .show()
                true
            }.getOrElse {
                Logger.w("WeChatUiExt: showConfirmDialog 失败: $it")
                false
            }
        }
    }

    /** 输入框弹窗(系统 AlertDialog + EditText):确定回调 [onResult](输入文本),取消/关闭回调 [onResult](null)。 */
    fun showInputDialog(
        title: String,
        hint: String,
        initial: String,
        onResult: (String?) -> Unit
    ): Boolean {
        return runOnMain {
            val ctx = currentActivity() ?: run {
                Logger.w("WeChatUiExt: showInputDialog 无当前 Activity,放弃")
                return@runOnMain false
            }
            runCatching {
                val edit = EditText(ctx).apply {
                    if (hint.isNotEmpty()) this.hint = hint
                    if (initial.isNotEmpty()) {
                        setText(initial)
                        setSelection(initial.length)
                    }
                }
                AlertDialog.Builder(ctx)
                    .setTitle(title)
                    .setView(edit)
                    .setPositiveButton("确定") { _, _ -> onResult(edit.text?.toString() ?: "") }
                    .setNegativeButton("取消") { _, _ -> onResult(null) }
                    .setOnCancelListener { onResult(null) }
                    .show()
                true
            }.getOrElse {
                Logger.w("WeChatUiExt: showInputDialog 失败: $it")
                false
            }
        }
    }

    /** 切主线程同步执行并回传结果(已在主线程则直接跑)。 */
    private fun runOnMain(block: () -> Boolean): Boolean {
        if (Looper.myLooper() == Looper.getMainLooper()) {
            return runCatching(block).getOrElse {
                Logger.w("WeChatUiExt: 主线程执行异常: $it")
                false
            }
        }
        val latch = java.util.concurrent.CountDownLatch(1)
        var result = false
        mainHandler.post {
            result = runCatching(block).getOrElse {
                Logger.w("WeChatUiExt: 主线程执行异常: $it")
                false
            }
            latch.countDown()
        }
        if (!latch.await(5, java.util.concurrent.TimeUnit.SECONDS)) {
            Logger.w("WeChatUiExt: 等主线程执行超时")
            return false
        }
        return result
    }
}
