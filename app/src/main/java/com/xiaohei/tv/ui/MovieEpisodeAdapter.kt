package com.xiaohei.tv.ui

import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.TextView
import androidx.recyclerview.widget.RecyclerView
import com.xiaohei.tv.R
import com.xiaohei.tv.model.MovieEpisode

/**
 * 详情页的选集网格（6 列）。
 *
 * 线路不再放在每一格里：多线路时由详情页上方的线路条统一选，
 * 这里只把每一集铺成方正的按钮，和影视仓 / FongMi 的选集墙一致。
 */
class MovieEpisodeAdapter(
    private val onOpen: (MovieEpisode, Int) -> Unit
) : RecyclerView.Adapter<MovieEpisodeAdapter.VH>() {

    private val episodes = mutableListOf<MovieEpisode>()
    /** 全局线路下标：所有集共用同一条线路，切线路时整屏一起换 */
    private var line = 0

    fun submit(list: List<MovieEpisode>) {
        episodes.clear()
        episodes.addAll(list)
        line = 0
        notifyDataSetChanged()
    }

    fun episodeAt(position: Int): MovieEpisode? = episodes.getOrNull(position)

    /** 这个片子最多有几条线路（各集取最大值） */
    fun lineCount(): Int = episodes.maxOfOrNull { it.urls.size } ?: 1

    fun currentLine(position: Int): Int {
        val ep = episodes.getOrNull(position) ?: return 0
        return line.coerceIn(0, (ep.urls.size - 1).coerceAtLeast(0))
    }

    /** 切到第 [index] 条线路；某集线路不足时回落最后一条 */
    fun selectLine(index: Int) {
        line = index.coerceAtLeast(0)
        notifyDataSetChanged()
    }

    override fun getItemCount(): Int = episodes.size

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): VH =
        VH(LayoutInflater.from(parent.context).inflate(R.layout.item_movie_episode, parent, false))

    override fun onBindViewHolder(holder: VH, position: Int) = holder.bind(episodes[position], position)

    inner class VH(view: View) : RecyclerView.ViewHolder(view) {
        private val title: TextView = view.findViewById(R.id.episodeTitle)

        fun bind(ep: MovieEpisode, position: Int) {
            title.text = ep.title
            itemView.setOnClickListener { onOpen(ep, position) }
        }
    }
}
