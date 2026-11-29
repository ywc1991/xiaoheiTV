package com.xiaohei.tv.ui

import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.ImageView
import android.widget.TextView
import androidx.recyclerview.widget.RecyclerView
import com.bumptech.glide.Glide
import com.bumptech.glide.load.resource.bitmap.RoundedCorners
import com.bumptech.glide.request.RequestOptions
import com.xiaohei.tv.R
import com.xiaohei.tv.model.Movie

/**
 * 影视首页的海报墙（影视仓 / FongMi 那种铺满屏的网格）。
 *
 * 和原来的「一行一条横滑」不同：整片区域就是一个 Grid，遥控器方向键完全交给
 * RecyclerView 自己算，上下跨行、左右换片的落点都由系统按屏幕位置决定，
 * 不需要 Activity 再维护 row/column 两套下标。
 *
 * 卡片尺寸按屏宽和列数算出来，海报固定 2:3，换分辨率不会变形。
 */
class MovieGridAdapter(
    private val spanCount: Int,
    private val onOpen: (Movie) -> Unit
) : RecyclerView.Adapter<MovieGridAdapter.VH>() {

    private val items = mutableListOf<Movie>()

    /** 当前列表里第 [position] 部片子（给焦点恢复用） */
    fun movieAt(position: Int): Movie? = items.getOrNull(position)

    fun size(): Int = items.size

    fun indexOf(movieId: String): Int = items.indexOfFirst { it.id == movieId }

    fun submit(list: List<Movie>) {
        items.clear()
        items.addAll(list)
        notifyDataSetChanged()
    }

    /** 在线源翻页：追加到已有列表后面，不打断当前焦点 */
    fun append(list: List<Movie>) {
        if (list.isEmpty()) return
        val start = items.size
        items.addAll(list)
        notifyItemRangeInserted(start, list.size)
    }

    override fun getItemCount(): Int = items.size

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): VH {
        val view = LayoutInflater.from(parent.context)
            .inflate(R.layout.item_movie_grid_card, parent, false)
        val dm = parent.resources.displayMetrics
        val density = dm.density
        // 屏宽去掉左右 34dp 内边距，再按列数均分，扣掉卡片自身的 6dp+6dp 外边距
        val usable = dm.widthPixels / density - 68f
        val cardWidth = (usable / spanCount - 12f).coerceAtLeast(96f)
        view.findViewById<View>(R.id.gridPosterWrap).layoutParams =
            view.findViewById<View>(R.id.gridPosterWrap).layoutParams.apply {
                height = (cardWidth * 1.5f * density).toInt()
            }
        return VH(view)
    }

    override fun onBindViewHolder(holder: VH, position: Int) = holder.bind(items[position])

    inner class VH(view: View) : RecyclerView.ViewHolder(view) {
        private val image: ImageView = view.findViewById(R.id.gridPosterImage)
        private val fallback: View = view.findViewById(R.id.gridPosterFallback)
        private val initial: TextView = view.findViewById(R.id.gridPosterInitial)
        private val title: TextView = view.findViewById(R.id.gridTitle)
        private val meta: TextView = view.findViewById(R.id.gridMeta)
        private val badge: TextView = view.findViewById(R.id.gridBadge)
        private val rating: TextView = view.findViewById(R.id.gridRating)

        fun bind(movie: Movie) {
            title.text = movie.title
            meta.text = buildString {
                if (movie.year.isNotBlank()) append(movie.year)
                val g = movie.genres.firstOrNull()
                if (!g.isNullOrBlank()) {
                    if (isNotEmpty()) append(" · ")
                    append(g)
                }
                if (isEmpty()) append(if (movie.isSeries) "剧集" else "电影")
            }

            if (movie.isSeries) {
                badge.visibility = View.VISIBLE
                badge.text = "${movie.episodes.size} 集"
            } else {
                badge.visibility = View.GONE
            }

            // 评分只在有真实分数时出现，避免满屏「—」
            val r = movie.rating.trim()
            if (r.isNotEmpty() && r != "—" && r != "0" && r != "0.0") {
                rating.visibility = View.VISIBLE
                rating.text = "★ $r"
            } else {
                rating.visibility = View.GONE
            }

            initial.text = movie.title.take(1)

            val local = MovieCardAdapter.localPoster(movie.poster)
            if (local != 0) {
                image.visibility = View.GONE
                fallback.visibility = View.VISIBLE
                fallback.setBackgroundResource(local)
            } else if (movie.poster.isNotBlank()) {
                fallback.visibility = View.VISIBLE
                image.visibility = View.VISIBLE
                val radius = (image.resources.displayMetrics.density * 6f).toInt()
                Glide.with(image)
                    .load(movie.poster)
                    .apply(
                        RequestOptions.bitmapTransform(RoundedCorners(radius))
                            .placeholder(android.R.color.transparent)
                            .error(android.R.color.transparent)
                    )
                    .into(image)
            } else {
                image.visibility = View.GONE
                fallback.visibility = View.VISIBLE
                fallback.setBackgroundResource(R.drawable.movie_poster_6)
            }

            itemView.setOnClickListener { onOpen(movie) }
        }
    }
}
