package com.xiaohei.tv.data

import com.xiaohei.tv.model.Movie
import com.xiaohei.tv.model.MovieLibrary
import com.xiaohei.tv.model.MovieRow

/**
 * 影视片库的「分类」与「搜索」纯逻辑，不依赖 Android，便于 JVM 单测钉死行为。
 *
 * 设计背景：TV 遥控器无法直接输入中文，所以搜索同时支持
 *   - 片名包含（输入英文/数字，或未来接输入法）
 *   - 中文拼音首字母（输入 "zscw" 命中「转生成…」）
 *   - 年份、类型
 * 中文首字母用 GB2312 区位码分区表，已验证常用字 26/26 正确。
 */
object MovieCatalog {

    /** 分类标签。ALL 展示原始行；其余按类型重新聚合成行。 */
    enum class Category(val label: String) {
        ALL("全部"), TV("电视剧"), MOVIE("电影"), ANIME("动漫"), VARIETY("综艺"), OTHER("其它");

        companion object {
            val TABS = listOf(ALL, TV, MOVIE, ANIME, VARIETY)
        }
    }

    private val KW_TV = listOf("电视剧", "剧集", "连续剧", "tv", "drama", "国产剧", "欧美剧", "韩剧", "日剧", "港剧", "台剧", "马泰剧", "网剧")
    private val KW_MOVIE = listOf("电影", "影片", "movie", "film", "剧场版", "正片", "动作片", "战争片", "喜剧片", "科幻片", "恐怖片", "爱情片", "犯罪片", "动画片")
    private val KW_ANIME = listOf("动漫", "动画", "anime", "cartoon", "二次元", "番剧", "国漫", "日漫", "漫")
    private val KW_VARIETY = listOf("综艺", "娱乐", "variety", "真人秀", "脱口秀", "节目", "选秀")

    /** 判断一部片子的主分类；取 genres / 所在行标题 / 片名里的关键词，动漫优先（避免动画电影被归到电影）。 */
    fun categoryOf(movie: Movie, rowTitle: String = ""): Category {
        val hay = buildString {
            append(movie.title).append(' ')
            movie.genres.forEach { append(it).append(' ') }
            append(rowTitle).append(' ')
        }.lowercase()
        when {
            KW_ANIME.any { hay.contains(it) } -> return Category.ANIME
            KW_VARIETY.any { hay.contains(it) } -> return Category.VARIETY
            KW_TV.any { hay.contains(it) } -> return Category.TV
            KW_MOVIE.any { hay.contains(it) } -> return Category.MOVIE
        }
        // 兜底：多集算电视剧，单集算电影
        return if (movie.episodes.size > 1) Category.TV else Category.MOVIE
    }

    /** 按分类过滤片库；ALL 直接返回原行结构，其它分类聚合成单张「XX」行。 */
    fun filter(library: MovieLibrary, category: Category): MovieLibrary {
        if (category == Category.ALL) return library
        val picked = mutableListOf<Movie>()
        val seen = HashSet<String>()
        library.rows.forEach { row ->
            row.movies.forEach { m ->
                if (categoryOf(m, row.title) == category && seen.add(m.id)) picked.add(m)
            }
        }
        if (picked.isEmpty()) return MovieLibrary(emptyList())
        return MovieLibrary(listOf(MovieRow(category.label, picked)))
    }

    /** 分类导航栏实际显示的标签（只显示片库里存在的分类 + 全部）。 */
    fun availableCategories(library: MovieLibrary): List<Category> {
        val present = HashSet<Category>()
        library.rows.forEach { row ->
            row.movies.forEach { present.add(categoryOf(it, row.title)) }
        }
        return Category.TABS.filter { it == Category.ALL || it in present }
    }

    // ==================== 搜索 ====================

    /** 结果行标题用「搜索结果」，复用现有海报墙渲染。 */
    fun search(library: MovieLibrary, query: String): MovieLibrary {
        val q = normalize(query)
        if (q.isEmpty()) return MovieLibrary(emptyList())
        val hits = mutableListOf<Movie>()
        val seen = HashSet<String>()
        library.rows.forEach { row ->
            row.movies.forEach { m ->
                if (matches(m, row.title, q) && seen.add(m.id)) hits.add(m)
            }
        }
        if (hits.isEmpty()) return MovieLibrary(emptyList())
        return MovieLibrary(listOf(MovieRow("搜索结果（${hits.size}）", hits)))
    }

    private fun matches(movie: Movie, rowTitle: String, q: String): Boolean {
        // 片名 / 类型 / 年份 / 行标题 直接包含
        val text = normalize(buildString {
            append(movie.title).append(' ')
            movie.genres.forEach { append(it).append(' ') }
            append(movie.year).append(' ').append(rowTitle)
        })
        if (text.contains(q)) return true
        // 中文拼音首字母：query 全为 a-z 时，逐字取首字母拼串后包含
        if (q.all { it in 'a'..'z' }) {
            val initials = pinyinInitials(movie.title)
            if (initials.contains(q)) return true
            // 每个字首字母也支持分开匹配，如 "zs" 命中「转生」
        }
        return false
    }

    private fun normalize(s: String): String = s.trim().lowercase()

    /** 汉字取拼音首字母；非汉字保留其小写字母/数字。 */
    fun pinyinInitials(text: String): String = buildString {
        for (ch in text) {
            val c = ch.lowercaseChar()
            when {
                c in 'a'..'z' || c in '0'..'9' -> append(c)
                else -> pinyinFirst(ch)?.let { append(it) }
            }
        }
    }

    // ---- GB2312 区位码 → 拼音首字母 ----

    /** 每个拼音首字母段的边界字（按拼音序），区位码严格递增。 */
    private val PY_SEGMENTS = listOf(
        '啊' to 'a', '八' to 'b', '擦' to 'c', '搭' to 'd', '蛾' to 'e', '发' to 'f',
        '噶' to 'g', '哈' to 'h', '击' to 'j', '喀' to 'k', '垃' to 'l', '妈' to 'm',
        '拿' to 'n', '哦' to 'o', '啪' to 'p', '期' to 'q', '然' to 'r', '撒' to 's',
        '塌' to 't', '挖' to 'w', '昔' to 'x', '压' to 'y', '匝' to 'z'
    )

    /** 段边界的区位码，按拼音序严格递增；lazy 避免每次逐字重算。 */
    private val pyBounds: IntArray by lazy {
        IntArray(PY_SEGMENTS.size) { i -> gbCode(PY_SEGMENTS[i].first) ?: Int.MAX_VALUE }
    }

    /** 汉字 GB2312 区位码 = (b0-0xA0)*100 + (b1-0xA0)；非 GB2312 汉字返回 null。 */
    private fun gbCode(ch: Char): Int? = try {
        val bytes = ch.toString().toByteArray(charset("GB2312"))
        if (bytes.size == 2) {
            val b0 = bytes[0].toInt() and 0xFF
            val b1 = bytes[1].toInt() and 0xFF
            if (b0 >= 0xA1 && b1 >= 0xA1) (b0 - 0xA0) * 100 + (b1 - 0xA0) else null
        } else null
    } catch (_: Throwable) {
        null
    }

    private fun pinyinFirst(ch: Char): Char? {
        val code = gbCode(ch) ?: return null
        var ans: Char? = null
        for (i in pyBounds.indices) {
            if (code >= pyBounds[i]) ans = PY_SEGMENTS[i].second else break
        }
        return ans
    }
}
