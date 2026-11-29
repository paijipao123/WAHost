package simple.hook.webox.core

import android.os.Looper

/**
 * 宿主/账号/会话类型杂项(第十三批):自身资料字段直读、ConfigStorage
 * 通用取值、talker 类型判定细化、querySql 便捷口径、线程判断。
 *
 * 自身字段口径全在 [SelfInfo](ConfigStorage 键号出自 WeKit
 * SelfProfileField,见 SelfInfo 类头注释);talker 判定是纯字符串
 * 规则(@chatroom/@im.chatroom/@openim 后缀、gh_ 前缀、系统账号
 * 名单),与 MsgInfoBean 的 isChatroom/isOfficialAccount 等既有
 * 判定同源;querySql 便捷口径走既有 WeChatOpenDb(只读校验在那层)。
 */
object WeChatHostExt {

    // ===== 自身资料 =====

    fun selfNickname(): String = runCatching { SelfInfo.nickname }.getOrDefault("")
    fun selfGender(): Int = runCatching { SelfInfo.gender }.getOrDefault(0)

    fun selfGenderText(): String = when (selfGender()) {
        1 -> "男"
        2 -> "女"
        else -> "未设置"
    }

    fun selfSignature(): String = runCatching { SelfInfo.signature }.getOrDefault("")
    fun selfCity(): String = runCatching { SelfInfo.city }.getOrDefault("")
    fun selfProvince(): String = runCatching { SelfInfo.province }.getOrDefault("")
    fun selfCountryCode(): String = runCatching { SelfInfo.countryCode }.getOrDefault("")

    fun selfAvatarUrl(): String {
        val wxid = SelfInfo.wxId
        if (wxid.isEmpty()) return ""
        return runCatching { WeChatContacts.getAvatarUrl(wxid, true) }.getOrDefault("")
    }

    fun selfAvatarUrlSmall(): String {
        val wxid = SelfInfo.wxId
        if (wxid.isEmpty()) return ""
        return runCatching { WeChatContacts.getAvatarUrl(wxid, false) }.getOrDefault("")
    }

    fun selfDisplayName(): String {
        val wxid = SelfInfo.wxId
        if (wxid.isEmpty()) return ""
        return runCatching { WeChatContacts.getDisplayName(wxid) }.getOrDefault("")
    }

    /** ConfigStorage 任意键取值(键号口径见 SelfInfo;取不到返 null)。 */
    fun selfConfigValue(key: Int): Any? =
        runCatching { SelfInfo.configGetAny(key) }.getOrNull()

    // ===== talker 类型判定 =====

    private val SYSTEM_TALKERS = setOf(
        "weixin", "filehelper", "fmessage", "newsapp", "weixinreminder",
        "floatbottle", "qqmail", "tmessage", "qmessage", "medianote",
        "blogapp", "facebookapp", "masssendapp", "meishiapp", "feedsapp",
        "voipapp", "officialaccounts", "helper_entry", "mphelper",
        "notifymessage", "notification_messages", "userexperience_alarm",
        "opencustomerservicemsg", "lbsapp", "shakeapp", "lbsapp"
    )

    fun isGroupTalker(talker: String): Boolean =
        talker.endsWith("@chatroom") || talker.endsWith("@im.chatroom")

    fun isImChatroomTalker(talker: String): Boolean = talker.endsWith("@im.chatroom")

    fun isOpenImTalker(talker: String): Boolean = talker.endsWith("@openim")

    fun isFileHelperTalker(talker: String): Boolean = talker == "filehelper"

    fun isSystemTalker(talker: String): Boolean = talker in SYSTEM_TALKERS

    fun isPrivateTalker(talker: String): Boolean {
        if (talker.isEmpty()) return false
        if (isGroupTalker(talker) || isOpenImTalker(talker)) return false
        if (talker.startsWith("gh_")) return false
        if (isSystemTalker(talker)) return false
        return true
    }

    /** 会话类型名:group / im_group / openim / official / system / private / unknown。 */
    fun talkerType(talker: String): String = when {
        talker.isEmpty() -> "unknown"
        talker.endsWith("@im.chatroom") -> "im_group"
        talker.endsWith("@chatroom") -> "group"
        talker.endsWith("@openim") -> "openim"
        talker.startsWith("gh_") -> "official"
        isSystemTalker(talker) -> "system"
        else -> "private"
    }

    /** 当前聊天页的会话类型(无当前会话返 "none")。 */
    fun currentChatType(): String {
        val talker = CurrentConversation.targetTalker
        return if (talker.isEmpty()) "none" else talkerType(talker)
    }

    // ===== querySql 便捷口径(只读,校验在 WeChatOpenDb) =====

    fun querySqlCount(sql: String): Int {
        val rows = runCatching { WeChatOpenDb.queryMain(sql, emptyArray()) }
            .getOrDefault(emptyList())
        val first = rows.firstOrNull() ?: return -1
        val value = first.values.firstOrNull() ?: return -1
        return (value as? Number)?.toInt() ?: -1
    }

    fun querySqlFirstValue(sql: String): String {
        val rows = runCatching { WeChatOpenDb.queryMain(sql, emptyArray()) }
            .getOrDefault(emptyList())
        val first = rows.firstOrNull() ?: return ""
        return first.values.firstOrNull()?.toString() ?: ""
    }

    fun querySqlColumn(sql: String): List<String> {
        val rows = runCatching { WeChatOpenDb.queryMain(sql, emptyArray()) }
            .getOrDefault(emptyList())
        return rows.map { it.values.firstOrNull()?.toString() ?: "" }
    }

    fun querySnsSqlCount(sql: String): Int {
        val rows = runCatching { WeChatOpenDb.querySns(sql, emptyArray()) }
            .getOrDefault(emptyList())
        val first = rows.firstOrNull() ?: return -1
        val value = first.values.firstOrNull() ?: return -1
        return (value as? Number)?.toInt() ?: -1
    }

    fun querySnsSqlFirstValue(sql: String): String {
        val rows = runCatching { WeChatOpenDb.querySns(sql, emptyArray()) }
            .getOrDefault(emptyList())
        val first = rows.firstOrNull() ?: return ""
        return first.values.firstOrNull()?.toString() ?: ""
    }

    fun querySnsSqlColumn(sql: String): List<String> {
        val rows = runCatching { WeChatOpenDb.querySns(sql, emptyArray()) }
            .getOrDefault(emptyList())
        return rows.map { it.values.firstOrNull()?.toString() ?: "" }
    }

    // ===== 线程 / 进程杂项 =====

    fun isMainThread(): Boolean = Looper.myLooper() == Looper.getMainLooper()

    fun currentThreadName(): String = Thread.currentThread().name ?: ""

    fun activeThreadCount(): Int = Thread.activeCount()
}
