package com.xiaohei.tv.ui

import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.TextView
import androidx.recyclerview.widget.RecyclerView
import com.xiaohei.tv.R

/**
 * 分类导航条。
 *
 * 本地片库时是「全部 / 电视剧 / 电影 / 动漫 / 综艺」，
 * 在线源时是接口返回的分类名（每家的分类都不一样，所以统一用字符串标签 + 下标）。
 * 焦点落点交给 RecyclerView 自身水平滚动处理；跨到搜索按钮的边界由 Activity 兜。
 */
class MovieTabAdapter(
    private val onPick: (Int) -> Unit
) : RecyclerView.Adapter<MovieTabAdapter.VH>() {

    private val labels = mutableListOf<String>()
    private var selected = 0

    fun submitLabels(list: List<String>, selectedIndex: Int) {
        labels.clear()
        labels.addAll(list)
        selected = selectedIndex.coerceIn(0, (labels.size - 1).coerceAtLeast(0))
        notifyDataSetChanged()
    }

    fun labelAt(index: Int): String = labels.getOrNull(index).orEmpty()

    fun selectIndex(index: Int) {
        val i = index.coerceIn(0, (labels.size - 1).coerceAtLeast(0))
        if (i == selected) return
        selected = i
        notifyDataSetChanged()
    }

    fun indexOfLabel(label: String): Int = labels.indexOf(label)

    override fun getItemCount(): Int = labels.size

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): VH =
        VH(LayoutInflater.from(parent.context).inflate(R.layout.item_movie_tab, parent, false))

    override fun onBindViewHolder(holder: VH, position: Int) {
        holder.bind(labels[position], position == selected, position)
    }

    inner class VH(view: View) : RecyclerView.ViewHolder(view) {
        private val text: TextView = view.findViewById(R.id.tabText)

        fun bind(label: String, isSelected: Boolean, index: Int) {
            text.text = label
            text.isSelected = isSelected
            // 单击（触摸/OK）切分类；左右移动由 Activity 统一接管，这里不再拦截方向键
            text.setOnClickListener { onPick(index) }
        }
    }
}
