package me.hd.wauxv.data.bean.info

/**
 * 生态插件 API 的好友信息对象(类名/包名与既有插件生态保持一致(兼容保留,勿改):
 * 语料插件显式 `import me.hd.wauxv.data.bean.info.FriendInfo` 后强转
 * getFriendList() 的元素并调 getWxid()/getNickname()/getRemark(),
 * 故宿主必须以同名类返回,不能用 Map 代替)。
 *
 * 字段来自 rcontact 表(username/alias/conRemark/nickname)+ img_flag
 * 表的头像 URL(reserved2),取数见 core/WeChatContacts。
 */
@Suppress("unused")
class FriendInfo(
    private val wxid: String,
    private val nickname: String,
    private val remark: String,
    private val alias: String,
    private val avatarUrl: String
) {
    fun getWxid(): String = wxid
    fun getNickname(): String = nickname

    /** 兼容语料里偶见的 getNickName 拼写。 */
    fun getNickName(): String = nickname
    fun getRemark(): String = remark

    /** 好友的自定义微信号(无则空串)。 */
    fun getAlias(): String = alias
    fun getAvatarUrl(): String = avatarUrl

    override fun toString(): String =
        "FriendInfo(wxid=$wxid, nickname=$nickname, remark=$remark, alias=$alias)"
}
