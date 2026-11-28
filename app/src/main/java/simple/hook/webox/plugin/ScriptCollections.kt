package simple.hook.webox.plugin

/**
 * 脚本方言 `{...}` 集合字面量的运行时支撑。
 *
 * 列表形态由 DialectPreprocessor 直接内联成
 * `new ArrayList(Arrays.asList(new Object[]{...}))`(与 生态文档语义一致:
 * `{...}` 是 List);只有 Map 形态 `{"k": v, ...}` 需要把键值对组装成
 * LinkedHashMap,表达式里没法内联,故走本工厂:预处理器生成
 * `ScriptCollections.mapOf(new Object[]{k1, v1, k2, v2})`。
 */
object ScriptCollections {

    /** entries 为扁平的 [k1, v1, k2, v2, ...];奇数个时最后一个键丢弃。 */
    @JvmStatic
    fun mapOf(entries: Array<Any?>): Map<Any?, Any?> {
        val map = LinkedHashMap<Any?, Any?>()
        var i = 0
        while (i + 1 < entries.size) {
            map[entries[i]] = entries[i + 1]
            i += 2
        }
        return map
    }
}
