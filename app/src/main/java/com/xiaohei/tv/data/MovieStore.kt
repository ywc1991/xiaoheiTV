package com.xiaohei.tv.data

import android.content.Context
import com.xiaohei.tv.model.Movie
import com.xiaohei.tv.model.MovieEpisode
import com.xiaohei.tv.model.MovieLibrary
import com.xiaohei.tv.model.MovieRow
import org.json.JSONArray
import org.json.JSONObject
import java.io.File

/**
 * 影视片库存储。
 *
 * 设计原则：应用不内置任何片源，只提供"读取用户自己填的片库"。
 * 读取顺序：
 *   1. [externalFile] = /sdcard/Android/data/com.xiaohei.tv/files/movies.json（用户自己放）
 *   2. assets/movies_demo.json（示例，仅含公开的官方测试流，可随时替换）
 *
 * 用户在电视上填源的三种方式：
 *   - 用 U 盘/文件管理把 movies.json 放进上面第 1 条路径
 *   - adb push 到同一路径
 *   - 在影视页按菜单键，粘贴一个 JSON 地址在线下载
 */
class MovieStore(context: Context) {

    private val app = context.applicationContext

    /** 用户自定义片库：外置私有目录，文件管理器 / adb 都能写，且不需要存储权限 */
    fun externalFile(): File = File(app.getExternalFilesDir(null), "movies.json")

    /** 兼容旧路径：内部 files 目录，用户也可放这里 */
    private fun internalFile(): File = File(app.filesDir, "movies.json")

    /** 当前实际使用的文件，null 表示用 assets 示例 */
    fun activeFile(): File? {
        val ext = externalFile()
        if (ext.exists() && ext.length() > 0) return ext
        val int = internalFile()
        if (int.exists() && int.length() > 0) return int
        return null
    }

    /** 是否正在用示例片库（用户还没放自己的 movies.json） */
    fun isDemo(): Boolean = activeFile() == null

    fun load(): Result = try {
        val file = activeFile()
        val text = if (file != null) {
            file.readText(Charsets.UTF_8)
        } else {
            app.assets.open("movies_demo.json").bufferedReader().use { it.readText() }
        }
        Result.Success(parse(text), from = file?.absolutePath ?: "assets/movies_demo.json")
    } catch (e: Exception) {
        Result.Error(e.message ?: "片库读取失败", e)
    }

    /** 读取当前片库原始 JSON 文本（合并新源用；示例片库返回 assets 原文） */
    fun readText(): String = try {
        val file = activeFile()
        if (file != null) {
            file.readText(Charsets.UTF_8)
        } else {
            app.assets.open("movies_demo.json").bufferedReader().use { it.readText() }
        }
    } catch (_: Exception) {
        ""
    }

    /** 保存用户粘贴/下载的 JSON 文本 */
    fun save(text: String) {
        val f = externalFile()
        f.parentFile?.mkdirs()
        f.writeText(text, Charsets.UTF_8)
    }

    /** 用内置示例覆盖自定义片库（恢复默认） */
    fun resetToDemo() {
        val text = app.assets.open("movies_demo.json").bufferedReader().use { it.readText() }
        save(text)
    }

    sealed class Result {
        data class Success(val library: MovieLibrary, val from: String) : Result()
        data class Error(val message: String, val cause: Throwable? = null) : Result()
    }

    companion object {
        /** 解析用户片库 JSON。容错：坏条目跳过，不影响其它片子。 */
        fun parse(text: String): MovieLibrary {
            val root = JSONObject(text)
            val rows = mutableListOf<MovieRow>()
            val arr = root.optJSONArray("rows") ?: JSONArray()
            for (i in 0 until arr.length()) {
                val ro = arr.optJSONObject(i) ?: continue
                val title = ro.optString("title", "未分类")
                val movies = mutableListOf<Movie>()
                val ma = ro.optJSONArray("movies") ?: JSONArray()
                for (j in 0 until ma.length()) {
                    parseMovie(ma.optJSONObject(j) ?: continue)?.let { movies.add(it) }
                }
                if (movies.isNotEmpty()) rows.add(MovieRow(title, movies))
            }
            return MovieLibrary(rows)
        }

        private fun parseMovie(o: JSONObject): Movie? {
            val title = o.optString("title", "").trim()
            if (title.isEmpty()) return null
            val episodes = mutableListOf<MovieEpisode>()
            val ea = o.optJSONArray("episodes")
            if (ea != null) {
                for (k in 0 until ea.length()) {
                    val eo = ea.optJSONObject(k) ?: continue
                    val urls = eo.optJSONArray("urls") ?: JSONArray()
                    val list = (0 until urls.length()).mapNotNull { urls.optString(it, "").trim().ifEmpty { null } }
                    if (list.isNotEmpty()) {
                        episodes.add(MovieEpisode(eo.optString("title", "正片"), list))
                    }
                }
            }
            // 也接受扁平写法：{"url": "..."} 或 {"urls": [...]} = 单集电影
            if (episodes.isEmpty()) {
                val flat = mutableListOf<String>()
                o.optJSONArray("urls")?.let { ua ->
                    for (k in 0 until ua.length()) ua.optString(k, "").trim().ifEmpty { null }?.let { flat.add(it) }
                }
                o.optString("url", "").trim().ifEmpty { null }?.let { flat.add(0, it) }
                if (flat.isNotEmpty()) episodes.add(MovieEpisode("正片", flat))
            }
            if (episodes.isEmpty()) return null
            return Movie(
                id = o.optString("id", title).ifEmpty { title },
                title = title,
                poster = o.optString("poster", ""),
                backdrop = o.optString("backdrop", ""),
                year = o.optString("year", ""),
                duration = o.optString("duration", ""),
                rating = o.optString("rating", ""),
                genres = o.optJSONArray("genres")?.let { ga ->
                    (0 until ga.length()).mapNotNull { ga.optString(it, "").ifEmpty { null } }
                } ?: emptyList(),
                description = o.optString("description", ""),
                episodes = episodes
            )
        }
    }
}
