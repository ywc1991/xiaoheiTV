package com.xiaohei.tv.ui

import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.TextView
import androidx.recyclerview.widget.RecyclerView
import com.xiaohei.tv.R

/**
 * 遥控器搜索键盘：A-Z + 0-9 + 删除。
 * 一个按键一个字符，点击回调给 Activity 拼进搜索框。
 * 遥控器上下左右由 GridLayoutManager 自身处理，OK 触发 onClick。
 */
class SearchKeyAdapter(
    private val onKey: (String) -> Unit
) : RecyclerView.Adapter<SearchKeyAdapter.VH>() {

    /** 键盘布局：26 字母 + 10 数字 + 删除，按 10 列排 */
    private val keys: List<String> = buildList {
        for (c in 'A'..'Z') add(c.toString())
        for (d in '0'..'9') add(d.toString())
        add("⌫") // 删除
    }

    override fun getItemCount(): Int = keys.size

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): VH =
        VH(LayoutInflater.from(parent.context).inflate(R.layout.item_search_key, parent, false))

    override fun onBindViewHolder(holder: VH, position: Int) = holder.bind(keys[position])

    inner class VH(view: View) : RecyclerView.ViewHolder(view) {
        private val text: TextView = view.findViewById(R.id.keyText)
        fun bind(key: String) {
            text.text = key
            text.setOnClickListener { onKey(key) }
        }
    }
}
