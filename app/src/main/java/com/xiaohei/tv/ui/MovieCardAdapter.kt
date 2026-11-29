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

/** 海报卡：一张片子。点击回调给 Activity，OK 键由 Activity 统一拦截。 */
class MovieCardAdapter(
    private val movies: List<Movie>,
    private val onOpen: (Movie) -> Unit
) : RecyclerView.Adapter<MovieCardAdapter.VH>() {

    fun movieAt(position: Int): Movie? = movies.getOrNull(position)

    override fun getItemCount(): Int = movies.size

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): VH =
        VH(LayoutInflater.from(parent.context).inflate(R.layout.item_movie_card, parent, false))

    override fun onBindViewHolder(holder: VH, position: Int) = holder.bind(movies[position])

    inner class VH(view: View) : RecyclerView.ViewHolder(view) {
        private val image: ImageView = view.findViewById(R.id.posterImage)
        private val fallback: View = view.findViewById(R.id.posterFallback)
        private val initial: TextView = view.findViewById(R.id.posterInitial)
        private val title: TextView = view.findViewById(R.id.cardTitle)
        private val meta: TextView = view.findViewById(R.id.cardMeta)
        private val badge: TextView = view.findViewById(R.id.episodeBadge)

        fun bind(movie: Movie) {
            title.text = movie.title
            meta.text = buildString {
                append(movie.year)
                if (movie.genres.isNotEmpty()) append(" · ").append(movie.genres.first())
            }
            if (movie.isSeries) {
                badge.visibility = View.VISIBLE
                badge.text = "${movie.episodes.size} 集"
            } else {
                badge.visibility = View.GONE
            }
            initial.text = movie.title.take(1)

            val local = localPoster(movie.poster)
            if (local != 0) {
                image.visibility = View.GONE
                fallback.visibility = View.VISIBLE
                fallback.setBackgroundResource(local)
            } else if (movie.poster.isNotBlank()) {
                fallback.visibility = View.GONE
                image.visibility = View.VISIBLE
                val radius = (image.resources.displayMetrics.density * 8f).toInt()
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

    companion object {
        /** local://1..6 → 内置渐变；返回 0 表示是网络图 */
        fun localPoster(path: String): Int {
            if (!path.startsWith("local://")) return 0
            val n = path.removePrefix("local://").toIntOrNull() ?: return 0
            return when (n.coerceIn(1, 6)) {
                1 -> R.drawable.movie_poster_1
                2 -> R.drawable.movie_poster_2
                3 -> R.drawable.movie_poster_3
                4 -> R.drawable.movie_poster_4
                5 -> R.drawable.movie_poster_5
                else -> R.drawable.movie_poster_6
            }
        }
    }
}
