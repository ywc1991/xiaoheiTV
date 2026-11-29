package com.xiaohei.tv.data

import com.xiaohei.tv.model.Movie
import com.xiaohei.tv.model.MovieEpisode
import com.xiaohei.tv.player.TlsRelax
import org.json.JSONArray
import org.json.JSONObject

/**
 * 苹果 CMS（maccms）采集接口客户端。
 *
 * 协议就三个请求：
 *   ?ac=list&t={分类id}&pg={页}   分类列表 / 分页
 *   ?ac=list&wd={关键词}&pg={页}  搜索
 *   ?ac=detail&ids={id}          详情（带 vod_play_from / vod_play_url）
 *
 * 坑点记录：
 *  - 有的站 ac=list 不返回 class（分类），只能从 list 里的 type_id/type_name 反推，
 *    所以 home() 会多拉一页来凑分类；凑不出来就只给一个「全部」。
 *  - api 本身可能已经带 query（创享影视的 ?source=xxx），拼参数要判断 ? 还是 &。
 *  - 详情有的站只认 ac=videolist，所以 detail() 失败会回退再试一次。
 */
object CmsClient {

    data class Tab(val id: String, val name: String)

    data class PageData(
        val movies: List<Movie>,
        val tabs: List<Tab>,
        val page: Int,
        val pageCount: Int
    )

    private const val UA = "Mozilla/5.0 (Linux; Android 9) XiaoHeiTV/3.0.0"

    /** 首页：分类 + 第一页内容。分类缺失时用这一页的 type_id/type_name 反推。 */
    fun home(api: String): PageData {
        val first = fetchPage(api, tid = "", page = 1)
        if (first.tabs.isNotEmpty() || first.movies.isEmpty()) return first
        // 无 class：从列表里每条自带的 type_id/type_name 凑分类。
        // 只翻这一页——再多拉一页会多等一整轮超时，收益只是多几个分类，不划算。
        val tabs = LinkedHashMap<String, String>()
        first.movies.forEach { m ->
            val tid = m.id.substringAfter("tid=", "").substringBefore('|')
            val name = m.genres.firstOrNull().orEmpty()
            if (tid.isNotEmpty() && name.isNotEmpty()) tabs.putIfAbsent(tid, name)
        }
        return PageData(
            movies = first.movies,
            tabs = tabs.map { Tab(it.key, it.value) },
            page = 1,
            pageCount = first.pageCount
        )
    }

    fun list(api: String, tid: String, page: Int): PageData = fetchPage(api, tid, page)

    fun search(api: String, keyword: String, page: Int): PageData {
        val url = build(api, "ac" to "list", "wd" to keyword, "pg" to page.toString())
        val text = get(url) ?: return PageData(emptyList(), emptyList(), page, 1)
        val (movies, tabs, pageCount) = parse(text)
        if (movies.isNotEmpty()) return PageData(movies, tabs, page, pageCount)
        // 有的站搜索只认 videolist
        val alt = get(build(api, "ac" to "videolist", "wd" to keyword, "pg" to page.toString()))
            ?: return PageData(emptyList(), emptyList(), page, 1)
        val r = parse(alt)
        return PageData(r.first, r.second, page, r.third)
    }

    /** 详情：补齐多线路多集。列表接口不给播放地址，点进详情才拉。 */
    fun detail(api: String, vodId: String): Movie? {
        val keys = listOf("ac" to "detail", "ids" to vodId)
        val text = get(build(api, *keys.toTypedArray()))
            ?: get(build(api, "ac" to "videolist", "ids" to vodId))
            ?: return null
        val root = runCatching { JSONObject(text) }.getOrNull() ?: return null
        val arr = root.optJSONArray("list") ?: return null
        if (arr.length() == 0) return null
        val o = arr.optJSONObject(0) ?: return null
        return toMovie(o, withEpisodes = true) ?: null
    }

    // ==================== 内部实现 ====================

    private fun fetchPage(api: String, tid: String, page: Int): PageData {
        val params = mutableListOf("ac" to "list")
        if (tid.isNotEmpty()) params.add("t" to tid)
        params.add("pg" to page.toString())
        val text = get(build(api, *params.toTypedArray()))
            ?: return PageData(emptyList(), emptyList(), page, 1)
        val (movies, tabs, pageCount) = parse(text)
        return PageData(movies, tabs, page, pageCount)
    }

    private fun parse(text: String): Triple<List<Movie>, List<Tab>, Int> {
        val root = runCatching { JSONObject(text) }.getOrNull()
            ?: return Triple(emptyList(), emptyList(), 1)
        val tabs = ArrayList<Tab>()
        root.optJSONArray("class")?.let { ca ->
            for (i in 0 until ca.length()) {
                val c = ca.optJSONObject(i) ?: continue
                val id = c.optString("type_id", "")
                val name = c.optString("type_name", "").trim()
                if (id.isNotEmpty() && name.isNotEmpty()) tabs.add(Tab(id, name))
            }
        }
        val movies = ArrayList<Movie>()
        root.optJSONArray("list")?.let { la ->
            for (i in 0 until la.length()) {
                val o = la.optJSONObject(i) ?: continue
                toMovie(o, withEpisodes = false)?.let { movies.add(it) }
            }
        }
        val pageCount = root.optInt("pagecount", 1).coerceAtLeast(1)
        return Triple(movies, tabs, pageCount)
    }

    /**
     * 列表项没有播放地址，episodes 为空；把分类 id 编进 id 里（"tid=xx|vodid"），
     * 供 home() 在没有 class 时反推分类，取真实 id 时再切出来。
     */
    private fun toMovie(o: JSONObject, withEpisodes: Boolean): Movie? {
        val vodId = o.optString("vod_id", "").trim()
        val title = o.optString("vod_name", "").trim()
        if (vodId.isEmpty() || title.isEmpty()) return null

        val typeName = o.optString("type_name", "").trim()
        val typeId = o.optString("type_id", "").trim()
        val genres = ArrayList<String>()
        if (typeName.isNotEmpty()) genres.add(typeName)
        o.optString("vod_class", "").split(',', '，', '/')
            .map { it.trim() }.filter { it.isNotEmpty() && it !in genres }
            .take(4).forEach { genres.add(it) }

        val score = o.optString("vod_score", "").trim()
        val rating = if (score.isEmpty() || score == "0" || score == "0.0") "" else score

        val episodes = if (withEpisodes) parsePlay(o) else emptyList()

        // 采集站常有空海报；用内置渐变图按 id 取模，海报墙不会一片纯色
        val pic = o.optString("vod_pic", "").trim()
        val poster = pic.ifEmpty {
            "local://${(kotlin.math.abs(vodId.hashCode()) % 6) + 1}"
        }

        return Movie(
            id = if (typeId.isEmpty()) vodId else "tid=$typeId|$vodId",
            title = title,
            poster = poster,
            backdrop = o.optString("vod_pic_slide", "").ifBlank { poster },
            year = o.optString("vod_year", "").trim(),
            duration = o.optString("vod_remarks", "").trim(),
            rating = rating,
            genres = genres,
            description = clean(o.optString("vod_content", "").ifBlank {
                o.optString("vod_blurb", "")
            }).take(300),
            episodes = episodes
        )
    }

    /**
     * vod_play_from 用 $$$ 分线路，vod_play_url 同样用 $$$ 分线路；
     * 每线路内 # 分集，每集 "集名$地址"。以第一条线路的集数为基准，
     * 其它线路同序地址并进同一集的 urls，播放失败自动换线。
     */
    private fun parsePlay(o: JSONObject): List<MovieEpisode> {
        val urlRaw = o.optString("vod_play_url", "")
        if (urlRaw.isBlank()) return emptyList()

        val lines = urlRaw.split("$$$")
        val baseSegs = lines.firstOrNull().orEmpty().split('#').filter { it.isNotBlank() }
        if (baseSegs.isEmpty()) return emptyList()

        val episodes = ArrayList<MovieEpisode>(baseSegs.size)
        for (i in baseSegs.indices) {
            val urls = ArrayList<String>(lines.size)
            var epTitle = ""
            for (li in lines.indices) {
                val segs = lines[li].split('#')
                val seg = segs.getOrNull(i) ?: continue
                if (seg.isBlank()) continue
                val sep = seg.lastIndexOf('$')
                val name = if (sep > 0) seg.substring(0, sep).trim() else ""
                val url = (if (sep >= 0) seg.substring(sep + 1) else seg).trim()
                if (url.isEmpty() || !(url.startsWith("http") || url.startsWith("rtmp"))) continue
                if (li == 0 && name.isNotEmpty()) epTitle = name
                if (url !in urls) urls.add(url)
            }
            if (urls.isEmpty()) continue
            episodes.add(MovieEpisode(epTitle.ifEmpty { "第${i + 1}集" }, urls))
        }
        return episodes
    }

    private fun clean(html: String): String =
        html.replace(Regex("<[^>]*>"), "")
            .replace("&nbsp;", " ")
            .replace("&amp;", "&")
            .replace("&quot;", "\"")
            .trim()

    private fun build(api: String, vararg params: Pair<String, String>): String {
        val sb = StringBuilder(api)
        var first = !api.contains('?')
        params.forEach { (k, v) ->
            sb.append(if (first) '?' else '&').append(k).append('=').append(enc(v))
            first = false
        }
        return sb.toString()
    }

    private fun enc(s: String): String =
        java.net.URLEncoder.encode(s, "UTF-8")

    /** 同步 GET；调用方负责放到工作线程。 */
    fun get(url: String, timeoutMs: Int = 12_000): String? {
        TlsRelax.apply()
        var conn: java.net.HttpURLConnection? = null
        return try {
            conn = java.net.URL(url).openConnection() as java.net.HttpURLConnection
            conn.connectTimeout = timeoutMs
            conn.readTimeout = timeoutMs
            conn.setRequestProperty("User-Agent", UA)
            conn.setRequestProperty("Accept", "application/json, text/plain, */*")
            conn.instanceFollowRedirects = true
            val code = conn.responseCode
            if (code !in 200..299) return null
            conn.inputStream.bufferedReader(Charsets.UTF_8).use { it.readText() }
        } catch (_: Throwable) {
            null
        } finally {
            runCatching { conn?.disconnect() }
        }
    }
}
