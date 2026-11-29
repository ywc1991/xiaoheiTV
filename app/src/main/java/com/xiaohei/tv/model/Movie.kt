package com.xiaohei.tv.model

/**
 * 影视模块的片库模型。
 *
 * 片库完全由用户自己提供（assets/movies_demo.json 或外部 files/movies.json），
 * 应用本身不内置任何采集源。每部片子的每一集都可以有多条线路，播放失败时逐条切换。
 */
data class MovieEpisode(
    val title: String,
    val urls: List<String>
)

data class Movie(
    val id: String,
    val title: String,
    /** 海报图 URL；以 "local://N" 开头时使用内置渐变图，离线也有画面 */
    val poster: String,
    /** 顶部大图 URL；为空时回退到 poster */
    val backdrop: String,
    val year: String,
    val duration: String,
    val rating: String,
    val genres: List<String>,
    val description: String,
    val episodes: List<MovieEpisode>
) {
    val isSeries: Boolean get() = episodes.size > 1
}

data class MovieRow(
    val title: String,
    val movies: List<Movie>
)

data class MovieLibrary(
    val rows: List<MovieRow>
) {
    val allMovies: List<Movie> get() = rows.flatMap { it.movies }.distinctBy { it.id }
}
