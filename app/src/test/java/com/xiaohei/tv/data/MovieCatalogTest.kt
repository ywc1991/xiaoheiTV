package com.xiaohei.tv.data

import com.xiaohei.tv.data.MovieCatalog.Category
import com.xiaohei.tv.model.Movie
import com.xiaohei.tv.model.MovieEpisode
import com.xiaohei.tv.model.MovieLibrary
import com.xiaohei.tv.model.MovieRow
import org.junit.Assert.*
import org.junit.Test

class MovieCatalogTest {

    private fun m(title: String, genres: List<String>, eps: Int): Movie = Movie(
        id = title, title = title, poster = "", backdrop = "", year = "2026",
        duration = "", rating = "", genres = genres, description = "",
        episodes = (1..eps).map { MovieEpisode("第${it}集", listOf("http://x/$it.m3u8")) }
    )

    private val lib = MovieLibrary(listOf(
        MovieRow("热播剧集", listOf(
            m("对手 第二季", listOf("欧美剧", "剧情"), 11),
            m("再婚皇后", listOf("韩剧", "爱情"), 10)
        )),
        MovieRow("动漫", listOf(
            m("转生成为魔剑了第二季", listOf("日本动漫", "奇幻"), 9),
            m("侦探已死第二季", listOf("动画", "悬疑"), 8)
        )),
        MovieRow("综艺", listOf(m("文明之旅第三季", listOf("大陆综艺"), 20))),
        MovieRow("电影", listOf(
            m("伊利亚：杰拉姆1", listOf("战争片"), 1),
            m("鹡鸰女神OVA", listOf("动画"), 1)
        ))
    ))

    @Test
    fun `category by genres`() {
        assertEquals(Category.TV, MovieCatalog.categoryOf(lib.rows[0].movies[0], "热播剧集"))
        assertEquals(Category.ANIME, MovieCatalog.categoryOf(lib.rows[1].movies[0], "动漫"))
        assertEquals(Category.VARIETY, MovieCatalog.categoryOf(lib.rows[2].movies[0], "综艺"))
        assertEquals(Category.MOVIE, MovieCatalog.categoryOf(lib.rows[3].movies[0], "电影"))
        // 动画电影（OVA 单集）归动漫而非电影
        assertEquals(Category.ANIME, MovieCatalog.categoryOf(lib.rows[3].movies[1], "电影"))
    }

    @Test
    fun `filter by category`() {
        val anime = MovieCatalog.filter(lib, Category.ANIME)
        assertEquals(1, anime.rows.size)
        // 转生、侦探、鹡鸰女神OVA（动画，单集）三部都归动漫
        assertEquals(3, anime.rows[0].movies.size)
        assertTrue(anime.rows[0].movies.all {
            it.title.contains("转生") || it.title.contains("侦探") || it.title.contains("鹡鸰")
        })

        val all = MovieCatalog.filter(lib, Category.ALL)
        assertEquals(4, all.rows.size)
    }

    @Test
    fun `pinyin initials for chinese`() {
        // 转(z)生(s)成(c)为(w)魔(m)剑(j)了(l)第(d)二(e)季(j)
        assertEquals("zscwmjldej", MovieCatalog.pinyinInitials("转生成为魔剑了第二季"))
        assertEquals("zs", MovieCatalog.pinyinInitials("转生"))
        assertEquals("dsj", MovieCatalog.pinyinInitials("第三季"))
        assertEquals("zsd8", MovieCatalog.pinyinInitials("转生第8")) // 数字保留
    }

    @Test
    fun `search by title and pinyin`() {
        assertEquals(1, MovieCatalog.search(lib, "对手").allMovies.size)
        assertEquals(2, MovieCatalog.search(lib, "ds").allMovies.size) // 对手(ds) + 文明之旅第三季(…dsj)
        assertEquals(1, MovieCatalog.search(lib, "zs").allMovies.size) // 转生 → zs
        assertEquals(lib.allMovies.size, MovieCatalog.search(lib, "2026").allMovies.size) // 年份命中全部
        assertEquals(0, MovieCatalog.search(lib, "不存在的片").allMovies.size)
        assertEquals(0, MovieCatalog.search(lib, "").allMovies.size)
    }

    @Test
    fun `available categories`() {
        val cats = MovieCatalog.availableCategories(lib)
        assertTrue(cats.contains(Category.ALL))
        assertTrue(cats.contains(Category.TV))
        assertTrue(cats.contains(Category.ANIME))
        assertTrue(cats.contains(Category.VARIETY))
        assertTrue(cats.contains(Category.MOVIE))
    }
}
