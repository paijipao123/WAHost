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

    // ===== 第十四批:一步到位的组合摘要(高频三五步合成一次调用) =====
    // 开发者最常写的组合:查人→查名/头像/标签→查共同群/消息量,
    // 这里一次调用打包返 Map,省掉插件里四五次桥调用的样板。

    /** 好友名片摘要:显示名/昵称/备注/微信号/头像/标签/共同群数/消息量。 */
    fun friendSummary(wxid: String): Map<String, Any?>? {
        if (wxid.isEmpty()) return null
        val info = runCatching { WeChatContacts.getContactInfo(wxid) }.getOrNull()
            ?: return null
        val m = LinkedHashMap<String, Any?>(info)
        m["displayName"] = runCatching { WeChatContacts.getDisplayName(wxid) }
            .getOrDefault("")
        m["labelNames"] = runCatching { WeChatContacts.getContactLabelNames(wxid) }
            .getOrDefault(emptyList())
        m["commonGroupCount"] = runCatching {
            WeChatContacts.getCommonGroups(wxid).size
        }.getOrDefault(0)
        m["messageCount"] = runCatching { WeChatMsgQuery.countMessages(wxid) }
            .getOrDefault(-1)
        return m
    }

    /** 群摘要:群名/群主/人数/公告 + 我在本群的发言数与头号发言者。 */
    fun groupSummary(roomId: String): Map<String, Any?>? {
        if (roomId.isEmpty()) return null
        val info = runCatching { WeChatContacts.getChatroomInfo(roomId) }.getOrNull()
            ?: return null
        val m = LinkedHashMap<String, Any?>(info)
        m["myMessageCount"] = runCatching { WeChatMsgStats.countMyMessages(roomId) }
            .getOrDefault(-1)
        val top = runCatching { WeChatMsgStats.getGroupTopSpeakers(roomId, 1) }
            .getOrDefault(emptyList()).firstOrNull()
        m["topSpeaker"] = top?.get("wxid") ?: ""
        m["topSpeakerCount"] = (top?.get("count") as? Number)?.toInt() ?: 0
        return m
    }

    /** 朋友圈摘要:解析详情 + 点赞数/评论数/我是否点过赞 + 作者显示名。 */
    fun snsSummary(snsId: Long): Map<String, Any?>? {
        if (snsId == 0L) return null
        // 字节来源优先序同桥 getSnsDetail:活行 → 缓存(含已删除归档)
        var deleted = false
        var bytes = runCatching { WeChatSnsQuery.getSnsContentBytes(snsId) }.getOrNull()
        if (bytes == null) {
            bytes = runCatching { WeChatSnsGuard.deletedSnsContentBytes(snsId) }.getOrNull()
            deleted = bytes != null
        }
        val detail = bytes?.let {
            runCatching { WeChatSnsMedia.parseTimeline(it) }.getOrNull()
        } ?: return null
        val m = LinkedHashMap<String, Any?>(detail)
        m["snsId"] = snsId
        m["deleted"] = deleted
        m["likeCount"] = runCatching { WeChatSnsExt.getSnsLikeCount(snsId) }
            .getOrDefault(-1)
        m["commentCount"] = runCatching { WeChatSnsExt.getSnsRealCommentCount(snsId) }
            .getOrDefault(-1)
        m["likedByMe"] = runCatching { WeChatSnsExt.isSnsLikedByMe(snsId) }
            .getOrDefault(false)
        val author = detail["userName"] as? String ?: ""
        m["authorDisplayName"] = if (author.isEmpty()) "" else {
            runCatching { WeChatContacts.getDisplayName(author) }.getOrDefault("")
        }
        return m
    }

    /** 会话摘要:类型/显示名/未读/最后消息时间/总消息数/我发的数。 */
    fun talkerSummary(talker: String): Map<String, Any?>? {
        if (talker.isEmpty()) return null
        val m = LinkedHashMap<String, Any?>()
        m["talker"] = talker
        m["type"] = talkerType(talker)
        m["displayName"] = runCatching { WeChatContacts.getDisplayName(talker) }
            .getOrDefault("")
        m["unreadCount"] = runCatching {
            WeChatConversationState.getUnreadCount(talker)
        }.getOrDefault(-1)
        m["lastMessageTime"] = runCatching {
            WeChatConversationState.getConversationLastTime(talker)
        }.getOrDefault(0L)
        m["messageCount"] = runCatching { WeChatMsgQuery.countMessages(talker) }
            .getOrDefault(-1)
        m["myMessageCount"] = runCatching { WeChatMsgStats.countMyMessages(talker) }
            .getOrDefault(-1)
        return m
    }

    /** 自己账号摘要:wxid/微信号/昵称/显示名/头像/签名/性别文案。 */
    fun selfSummary(): Map<String, Any?> {
        val m = LinkedHashMap<String, Any?>()
        m["wxid"] = SelfInfo.wxId
        m["alias"] = SelfInfo.alias
        m["nickname"] = selfNickname()
        m["displayName"] = selfDisplayName()
        m["avatarUrl"] = selfAvatarUrl()
        m["signature"] = selfSignature()
        m["genderText"] = selfGenderText()
        m["province"] = selfProvince()
        m["city"] = selfCity()
        return m
    }
}
