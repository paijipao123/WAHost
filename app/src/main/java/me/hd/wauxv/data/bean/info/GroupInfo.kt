package me.hd.wauxv.data.bean.info

/**
 * 生态插件 API 的群聊信息对象(类名/包名与既有插件生态保持一致(兼容保留,勿改):
 * 语料插件显式 `import me.hd.wauxv.data.bean.info.GroupInfo` 后强转
 * getGroupList() 的元素并调 getRoomId()/getName())。
 *
 * 字段来自 rcontact 表(username/nickname)+ chatroom 表的 memberCount,
 * 取数见 core/WeChatContacts。
 */
@Suppress("unused")
class GroupInfo(
    private val roomId: String,
    private val name: String,
    private val avatarUrl: String,
    private val memberCount: Int
) {
    fun getRoomId(): String = roomId
    fun getName(): String = name

    /** 群名在 rcontact 里就是 nickname 列,同义别名。 */
    fun getNickname(): String = name
    fun getAvatarUrl(): String = avatarUrl
    fun getMemberCount(): Int = memberCount

    override fun toString(): String =
        "GroupInfo(roomId=$roomId, name=$name, memberCount=$memberCount)"
}
