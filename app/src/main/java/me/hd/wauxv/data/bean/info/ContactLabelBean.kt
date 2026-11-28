package me.hd.wauxv.data.bean.info

/**
 * WA 插件 API 的联系人标签对象(WA 文档 getContactLabelList() 的元素类型
 * `ContactLabelBean`)。数据来自微信主库的 ContactLabel 表
 * (labelID / labelName),取数见 core/WeChatContacts。
 *
 * WA 未公开该类的确切字段/方法名;语料插件(如「分组管理」)对它也是
 * 反射探测 getName/getLabelName/getId/getLabelId 等候选方法名后取值的,
 * 故这里把这些候选 getter 全部提供,任一口径都能取到值。
 */
@Suppress("unused")
class ContactLabelBean(
    private val labelId: Int,
    private val labelName: String
) {
    fun getLabelId(): Int = labelId

    /** 兼容语料探测的 getLabelID 拼写。 */
    fun getLabelID(): Int = labelId

    /** 兼容语料探测的 getId 形态。 */
    fun getId(): Int = labelId
    fun getLabelName(): String = labelName

    /** 兼容语料探测的 getName 形态。 */
    fun getName(): String = labelName

    override fun toString(): String =
        "ContactLabelBean(labelId=$labelId, labelName=$labelName)"
}
