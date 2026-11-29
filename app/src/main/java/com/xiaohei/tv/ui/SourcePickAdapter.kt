package com.xiaohei.tv.ui

import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.TextView
import androidx.recyclerview.widget.RecyclerView
import com.xiaohei.tv.R
import com.xiaohei.tv.data.ConfigSource
import com.xiaohei.tv.data.OnlineSite

/**
 * 片源选择列表。三种行：
 *  - 本地片库（回到 movies.json）
 *  - 配置源（TVBox 的那份 json，点进去展开站点）
 *  - 站点（真正能拉数据的那一条接口）
 */
class SourcePickAdapter(
    private val onPick: (Row) -> Unit
) : RecyclerView.Adapter<SourcePickAdapter.VH>() {

    sealed class Row {
        abstract val title: String
        abstract val note: String

        data class Local(override val title: String, override val note: String) : Row()
        data class Config(
            val source: ConfigSource,
            override val title: String,
            override val note: String
        ) : Row()

        data class Site(
            val site: OnlineSite,
            override val title: String,
            override val note: String
        ) : Row()

        data class Back(override val title: String, override val note: String) : Row()
    }

    private val rows = mutableListOf<Row>()

    fun submit(list: List<Row>) {
        rows.clear()
        rows.addAll(list)
        notifyDataSetChanged()
    }

    fun size(): Int = rows.size

    fun rowAt(i: Int): Row? = rows.getOrNull(i)

    override fun getItemCount(): Int = rows.size

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): VH =
        VH(LayoutInflater.from(parent.context).inflate(R.layout.item_source_pick, parent, false))

    override fun onBindViewHolder(holder: VH, position: Int) {
        val row = rows[position]
        holder.name.text = row.title
        holder.note.text = row.note
        holder.itemView.setOnClickListener { onPick(row) }
    }

    class VH(view: View) : RecyclerView.ViewHolder(view) {
        val name: TextView = view.findViewById(R.id.pickName)
        val note: TextView = view.findViewById(R.id.pickNote)
    }
}
