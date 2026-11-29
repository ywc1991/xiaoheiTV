package com.xiaohei.tv.data

import com.xiaohei.tv.model.Movie
import com.xiaohei.tv.model.MovieEpisode
import com.xiaohei.tv.model.MovieLibrary
import com.xiaohei.tv.model.MovieRow

/**
 * 把手机扫码提交上来的「源文本」解析成片库。
 *
 * 支持三种（自动识别）：
 *  1. 整份片库 JSON：  {"rows":[{"title":"...","movies":[...]}]}
 *  2. 单条播放地址：   http(s)://.../xx.m3u8 （或 .mp4），每行一部
 *  3. 苹果CMS采集 JSON：{"code":1,"list":[{"vod_name":..,"vod_play_from":..,"vod_play_url":..}]}
 *
 * 用项目自带的 MiniJson（纯 Kotlin），不依赖 org.json / Android，便于 JVM 单测钉死格式兼容。
 * 解析失败返回 [ParseResult.Fail]，不抛异常——一条坏源不该让整个页面崩掉。
 */
object SourceImporter {

    enum class Kind { LIBRARY, CMS, SINGLE_URL, UNKNOWN }

    sealed class ParseResult {
        data class Ok(val library: MovieLibrary, val kind: Kind, val movieCount: Int) : ParseResult()
        data class Fail(val message: String) : ParseResult()
    }

    /** 自动识别源类型。 */
    fun detect(text: String): Kind {
        val t = text.trim()
        if (t.isEmpty()) return Kind.UNKNOWN
        if (t.startsWith("http://", true) || t.startsWith("https://", true)) return Kind.SINGLE_URL
        if (t.startsWith("{") || t.startsWith("[")) {
            val v = try { MiniJson.parse(t) } catch (_: Throwable) { null }
            return when (v) {
                is Map<*, *> -> when {
                    v.containsKey("rows") || v.containsKey("movies") -> Kind.LIBRARY
                    v.containsKey("list") || v.containsKey("vod_play_url") || v.containsKey("code") -> Kind.CMS
                    else -> Kind.UNKNOWN
                }
                is List<*> -> Kind.CMS   // 顶层数组：视为裸 list
                else -> Kind.UNKNOWN
            }
        }
        return Kind.UNKNOWN
    }

    fun parse(text: String): ParseResult {
        val t = text.trim()
        if (t.isEmpty()) return ParseResult.Fail("内容为空")
        return when (detect(t)) {
            Kind.LIBRARY -> parseLibrary(t)
            Kind.CMS -> parseCms(t)
            Kind.SINGLE_URL -> ParseResult.Ok(singleUrlLibrary(t), Kind.SINGLE_URL, t.lines().size)
            Kind.UNKNOWN -> ParseResult.Fail("无法识别的源格式，请粘贴片库 JSON / 采集接口 JSON / 播放地址")
        }
    }

    private fun parseLibrary(text: String): ParseResult {
        return try {
            val library = parseLibraryJson(text)
            if (library.allMovies.isEmpty()) {
                ParseResult.Fail("片库里没有有效的影片（rows 为空或条目缺 title/urls）")
            } else {
                ParseResult.Ok(library, Kind.LIBRARY, library.allMovies.size)
            }
        } catch (e: Exception) {
            ParseResult.Fail("片库 JSON 解析失败：${e.message ?: "格式错误"}")
        }
    }

    /** 与 MovieStore.parse 行为一致：坏条目跳过，不影响其它片子。 */
    private fun parseLibraryJson(text: String): MovieLibrary {
        val root = MiniJson.parse(text) as? Map<*, *> ?: return MovieLibrary(emptyList())
        val rows = mutableListOf<MovieRow>()
        val arr = root["rows"] as? List<*> ?: emptyList<Any?>()
        for (item in arr) {
            val ro = item as? Map<*, *> ?: continue
            val title = s(ro, "title").ifEmpty { "未分类" }
            val movies = mutableListOf<Movie>()
            val ma = ro["movies"] as? List<*> ?: emptyList<Any?>()
            for (mi in ma) {
                val mo = mi as? Map<*, *> ?: continue
                parseMovieObj(mo)?.let { movies.add(it) }
            }
            if (movies.isNotEmpty()) rows.add(MovieRow(title, movies))
        }
        return MovieLibrary(rows)
    }

    /** 从 Map<*,*> 取字符串（MiniJson.str 只收 Map<String,Any?>，这里擦除后自行取值） */
    private fun s(m: Map<*, *>, key: String): String = (m[key] as? String)?.trim().orEmpty()

    private fun parseMovieObj(o: Map<*, *>): Movie? {
        val title = s(o, "title")
        if (title.isEmpty()) return null
        val episodes = mutableListOf<MovieEpisode>()
        val ea = o["episodes"] as? List<*>
        if (ea != null) {
            for (item in ea) {
                val eo = item as? Map<*, *> ?: continue
                val urls = strList(eo["urls"])
                if (urls.isNotEmpty()) {
                    episodes.add(MovieEpisode(s(eo, "title").ifEmpty { "正片" }, urls))
                }
            }
        }
        if (episodes.isEmpty()) {
            val flat = strList(o["urls"]).toMutableList()
            val single = s(o, "url")
            if (single.isNotEmpty()) flat.add(0, single)
            if (flat.isNotEmpty()) episodes.add(MovieEpisode("正片", flat))
        }
        if (episodes.isEmpty()) return null
        return Movie(
            id = s(o, "id").ifEmpty { title },
            title = title,
            poster = s(o, "poster"),
            backdrop = s(o, "backdrop"),
            year = s(o, "year"),
            duration = s(o, "duration"),
            rating = s(o, "rating"),
            genres = strList(o["genres"]),
            description = s(o, "description"),
            episodes = episodes
        )
    }

    private fun strList(v: Any?): List<String> = (v as? List<*>)
        ?.mapNotNull { (it as? String)?.trim()?.ifEmpty { null } }
        ?: emptyList()

    /** 多条播放地址（可能多行）→ 每行一部单片。 */
    private fun singleUrlLibrary(text: String): MovieLibrary {
        val movies = text.lines().map { it.trim() }.filter {
            it.startsWith("http://", true) || it.startsWith("https://", true)
        }.map { url ->
            val name = url.substringAfterLast('/').substringBefore('?')
                .removeSuffix(".m3u8").removeSuffix(".mp4").ifBlank { "自定义片源" }
            Movie(
                id = "custom_${url.hashCode()}",
                title = name,
                poster = "local://1",
                backdrop = "local://1",
                year = "",
                duration = "",
                rating = "",
                genres = listOf("自定义"),
                description = "扫码添加的播放地址：$url",
                episodes = listOf(MovieEpisode("正片", listOf(url)))
            )
        }
        return MovieLibrary(listOf(MovieRow("扫码添加", movies)))
    }

    /**
     * 苹果 CMS provide/vod 格式 → 片库。
     * vod_play_from 用 "$$$" 分线路；vod_play_url 用 "$$$" 分线路，
     * 每条线路内用 "#" 分集，每集用 "$" 分「集名$地址」。
     * 以第一条线路为集数基准，把其它线路的同序号地址并入同一集的 urls 作为备用线路。
     */
    private fun parseCms(text: String): ParseResult {
        return try {
        val v = MiniJson.parse(text)
        val list: List<*> = when (v) {
            is Map<*, *> -> (v["list"] as? List<*>) ?: listOf<Any?>(v)   // 单条：对象本身即一条
            is List<*> -> v
            else -> emptyList<Any?>()
        }
        if (list.isEmpty()) return ParseResult.Fail("采集接口没有返回影片列表（list 为空）")

        val movies = mutableListOf<Movie>()
        for (mi in list) {
            val o = mi as? Map<*, *> ?: continue
            val title = s(o, "vod_name")
            if (title.isEmpty()) continue
            val fromRaw = s(o, "vod_play_from").ifEmpty { "线路1" }
            val urlRaw = s(o, "vod_play_url")
            if (urlRaw.isEmpty()) continue

            val lines = urlRaw.split("\$\$\$")
            val names = fromRaw.split("\$\$\$")
            val firstLine = lines.firstOrNull().orEmpty()
            val epCount = firstLine.split('#').count { it.contains('$') }
            val episodes = mutableListOf<MovieEpisode>()
            for (epIdx in 0 until epCount) {
                val urls = mutableListOf<String>()
                var epTitle = "第${epIdx + 1}集"
                for (lineIdx in lines.indices) {
                    val eps = lines[lineIdx].split('#')
                    val seg = eps.getOrNull(epIdx) ?: continue
                    val sep = seg.lastIndexOf('$')
                    if (sep <= 0) continue
                    val n = seg.substring(0, sep).trim()
                    val u = seg.substring(sep + 1).trim()
                    if (u.isEmpty()) continue
                    if (lineIdx == 0 && n.isNotEmpty()) epTitle = n
                    if (u !in urls) urls.add(u)
                }
                if (urls.isNotEmpty()) episodes.add(MovieEpisode(epTitle, urls))
            }
            if (episodes.isEmpty()) continue
            val genres = s(o, "vod_class")
                .split(",", "，").map { it.trim() }.filter { it.isNotEmpty() }
            var desc = s(o, "vod_content").replace(Regex("<[^>]*>"), "").take(160)
            if (lines.size > 1) desc = (desc + "\n线路：${names.joinToString(" / ")}").trim()
            movies.add(
                Movie(
                    id = "cms_${s(o, "vod_id")}_${title}",
                    title = title,
                    poster = localPosterFor(movies.size),
                    backdrop = localPosterFor(movies.size),
                    year = s(o, "vod_year"),
                    duration = s(o, "vod_remarks"),
                    rating = s(o, "vod_score"),
                    genres = genres,
                    description = desc,
                    episodes = episodes
                )
            )
        }
        if (movies.isEmpty()) return ParseResult.Fail("采集接口里的影片都缺少播放地址（vod_play_url 为空）")
        ParseResult.Ok(MovieLibrary(listOf(MovieRow("扫码采集", movies))), Kind.CMS, movies.size)
        } catch (e: Exception) {
            ParseResult.Fail("采集接口解析失败：${e.message ?: "格式错误"}")
        }
    }

    private fun localPosterFor(index: Int): String = "local://${(index % 6) + 1}"

    /**
     * 把新导入的行追加到当前片库文本后面，返回新的完整 JSON。
     * 按影片 id 去重，重复扫码同一源不会产生一模一样的条目。
     */
    fun merge(currentText: String?, incoming: MovieLibrary): String {
        val existing = try {
            if (currentText.isNullOrBlank()) null else parseLibraryJson(currentText)
        } catch (_: Exception) {
            null
        }
        val allRows = mutableListOf<MovieRow>()
        val seen = HashSet<String>()
        existing?.rows?.forEach { row ->
            val kept = row.movies.filter { seen.add(it.id) }
            if (kept.isNotEmpty()) allRows.add(MovieRow(row.title, kept))
        }
        incoming.rows.forEach { row ->
            val kept = row.movies.filter { seen.add(it.id) }
            if (kept.isNotEmpty()) allRows.add(MovieRow(row.title, kept))
        }
        return serializeLibrary(MovieLibrary(allRows))
    }

    private fun serializeLibrary(lib: MovieLibrary): String = buildString {
        append("{\n  \"rows\": [\n")
        lib.rows.forEachIndexed { ri, row ->
            append("    {\"title\": ").append(q(row.title)).append(", \"movies\": [\n")
            row.movies.forEachIndexed { mi, m ->
                append("      ").append(serializeMovie(m))
                if (mi < row.movies.size - 1) append(',')
                append('\n')
            }
            append("    ]}")
            if (ri < lib.rows.size - 1) append(',')
            append('\n')
        }
        append("  ]\n}")
    }

    private fun serializeMovie(m: Movie): String = buildString {
        append('{')
        append("\"id\": ").append(q(m.id)).append(", ")
        append("\"title\": ").append(q(m.title)).append(", ")
        append("\"poster\": ").append(q(m.poster)).append(", ")
        append("\"backdrop\": ").append(q(m.backdrop)).append(", ")
        append("\"year\": ").append(q(m.year)).append(", ")
        append("\"duration\": ").append(q(m.duration)).append(", ")
        append("\"rating\": ").append(q(m.rating)).append(", ")
        append("\"genres\": [").append(m.genres.joinToString(",") { q(it) }).append("], ")
        append("\"description\": ").append(q(m.description)).append(", ")
        append("\"episodes\": [")
        m.episodes.forEachIndexed { i, ep ->
            append("{\"title\": ").append(q(ep.title)).append(", \"urls\": [")
            append(ep.urls.joinToString(",") { q(it) }).append("]}")
            if (i < m.episodes.size - 1) append(',')
        }
        append(']')
        append('}')
    }

    /** JSON 字符串字面量：加引号并转义控制字符 / 引号 / 反斜杠 */
    private fun q(s: String): String = buildString {
        append('"')
        for (c in s) when (c) {
            '"' -> append("\\\"")
            '\\' -> append("\\\\")
            '\n' -> append("\\n")
            '\r' -> append("\\r")
            '\t' -> append("\\t")
            else -> if (c < ' ') append("\\u%04x".format(c.code)) else append(c)
        }
        append('"')
    }
}
