package simple.hook.webox.core

import android.view.View
import android.view.ViewGroup
import androidx.recyclerview.widget.RecyclerView

/**
 * 给微信设置页的 RecyclerView 适配器包一层:在原有行数末尾多加一行
 * 「WeBox 插件管理」,跟列表一起滚动,样式与原生设置项一致。
 * 原适配器的所有行、回调与数据变更通知都原样转发,不动微信自己的数据。
 * 类由微信进程的类加载器加载,RecyclerView 解析到微信自带的那份。
 */
class SettingsEntryAdapter(
    private val delegate: RecyclerView.Adapter<RecyclerView.ViewHolder>,
    private val rowProvider: () -> View
) : RecyclerView.Adapter<RecyclerView.ViewHolder>() {

    companion object {
        const val ENTRY_VIEW_TYPE = 0x5A5A21
    }

    init {
        delegate.registerAdapterDataObserver(object : RecyclerView.AdapterDataObserver() {
            override fun onChanged() = notifyDataSetChanged()
            override fun onItemRangeChanged(positionStart: Int, itemCount: Int) =
                notifyItemRangeChanged(positionStart, itemCount)
            override fun onItemRangeChanged(positionStart: Int, itemCount: Int, payload: Any?) =
                notifyItemRangeChanged(positionStart, itemCount, payload)
            override fun onItemRangeInserted(positionStart: Int, itemCount: Int) =
                notifyItemRangeInserted(positionStart, itemCount)
            override fun onItemRangeRemoved(positionStart: Int, itemCount: Int) =
                notifyItemRangeRemoved(positionStart, itemCount)
            override fun onItemRangeMoved(fromPosition: Int, toPosition: Int, itemCount: Int) =
                notifyItemMoved(fromPosition, toPosition)
        })
    }

    private fun isEntry(position: Int): Boolean = position == delegate.itemCount

    override fun getItemCount(): Int = delegate.itemCount + 1

    override fun getItemViewType(position: Int): Int =
        if (isEntry(position)) ENTRY_VIEW_TYPE else delegate.getItemViewType(position)

    override fun getItemId(position: Int): Long =
        if (isEntry(position)) -0x5A5A21L else delegate.getItemId(position)

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): RecyclerView.ViewHolder =
        if (viewType == ENTRY_VIEW_TYPE) {
            object : RecyclerView.ViewHolder(rowProvider()) {}
        } else {
            delegate.onCreateViewHolder(parent, viewType)
        }

    override fun onBindViewHolder(holder: RecyclerView.ViewHolder, position: Int) {
        if (!isEntry(position)) delegate.onBindViewHolder(holder, position)
    }

    override fun onBindViewHolder(
        holder: RecyclerView.ViewHolder,
        position: Int,
        payloads: MutableList<Any>
    ) {
        if (!isEntry(position)) delegate.onBindViewHolder(holder, position, payloads)
    }

    override fun onViewRecycled(holder: RecyclerView.ViewHolder) {
        if (holder.itemViewType != ENTRY_VIEW_TYPE) delegate.onViewRecycled(holder)
    }

    override fun onViewAttachedToWindow(holder: RecyclerView.ViewHolder) {
        if (holder.itemViewType != ENTRY_VIEW_TYPE) delegate.onViewAttachedToWindow(holder)
    }

    override fun onViewDetachedFromWindow(holder: RecyclerView.ViewHolder) {
        if (holder.itemViewType != ENTRY_VIEW_TYPE) delegate.onViewDetachedFromWindow(holder)
    }

    override fun onFailedToRecycleView(holder: RecyclerView.ViewHolder): Boolean =
        if (holder.itemViewType == ENTRY_VIEW_TYPE) false else delegate.onFailedToRecycleView(holder)

    override fun onAttachedToRecyclerView(recyclerView: RecyclerView) {
        delegate.onAttachedToRecyclerView(recyclerView)
    }

    override fun onDetachedFromRecyclerView(recyclerView: RecyclerView) {
        delegate.onDetachedFromRecyclerView(recyclerView)
    }
}
