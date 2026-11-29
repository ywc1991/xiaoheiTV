package com.xiaohei.tv.data

import com.xiaohei.tv.model.MovieLibrary
import com.xiaohei.tv.model.MovieRow
import com.xiaohei.tv.model.Movie
import com.xiaohei.tv.model.MovieEpisode
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** 扫码添加源的解析必须纯 JVM 可测：用户从网页粘什么都可能，格式识别错就是「加了没反应」。 */
class SourceImporterTest {

    @Test
    fun `识别三种格式与未知格式`() {
        assertEquals(SourceImporter.Kind.LIBRARY, SourceImporter.detect("""{"rows":[]}"""))
        assertEquals(
            SourceImporter.Kind.CMS,
            SourceImporter.detect("""{"code":1,"list":[{"vod_name":"x"}]}""")
        )
        assertEquals(
            SourceImporter.Kind.SINGLE_URL,
            SourceImporter.detect("https://test-streams.mux.dev/x.m3u8")
        )
        assertEquals(SourceImporter.Kind.UNKNOWN, SourceImporter.detect("随便一段文字"))
    }

    @Test
    fun `单条地址生成一部单片`() {
        val r = SourceImporter.parse("https://test-streams.mux.dev/x36xhzz/x36xhzz.m3u8")
        assertTrue(r is SourceImporter.ParseResult.Ok)
        val ok = r as SourceImporter.ParseResult.Ok
        assertEquals(1, ok.movieCount)
        assertEquals("x36xhzz", ok.library.allMovies.first().title)
        assertEquals(
            "https://test-streams.mux.dev/x36xhzz/x36xhzz.m3u8",
            ok.library.allMovies.first().episodes.first().urls.first()
        )
    }

    @Test
    fun `多行地址生成多部`() {
        val text = """
            https://a.com/1.m3u8
            https://b.com/2.mp4
        """.trimIndent()
        val ok = SourceImporter.parse(text) as SourceImporter.ParseResult.Ok
        assertEquals(2, ok.movieCount)
    }

    @Test
    fun `苹果CMS采集格式解析分集与多线路`() {
        val d = '\$'  // 美元符，避免字符串模板解析
        val sep = "$d$d$d"  // $$$ 线路分隔符
        val json = """{
            "code":1,
            "list":[{
                "vod_id":123,
                "vod_name":"测试剧",
                "vod_class":"剧情,动作",
                "vod_content":"<p>简介文字</p>",
                "vod_play_from":"线路A${sep}线路B",
                "vod_play_url":"第1集${d}https://a.com/1.m3u8#第2集${d}https://a.com/2.m3u8${sep}第1集${d}https://b.com/1.m3u8#第2集${d}https://b.com/2.m3u8"
            }]
        }""".trimIndent()
        val ok = SourceImporter.parse(json) as SourceImporter.ParseResult.Ok
        assertEquals(SourceImporter.Kind.CMS, ok.kind)
        assertEquals(1, ok.movieCount)
        val m = ok.library.allMovies.first()
        assertEquals("测试剧", m.title)
        assertEquals(2, m.episodes.size)
        assertEquals("第1集", m.episodes[0].title)
        // 同一集的两条线路都要保留，播放失败才能切换
        assertEquals(2, m.episodes[0].urls.size)
        assertTrue(m.episodes[0].urls.contains("https://a.com/1.m3u8"))
        assertTrue(m.episodes[0].urls.contains("https://b.com/1.m3u8"))
        assertTrue(m.description.contains("简介文字"))
        assertTrue(!m.description.contains("<p>"))
        assertEquals(listOf("剧情", "动作"), m.genres)
    }

    @Test
    fun `整份片库JSON解析`() {
        val json = """{"rows":[{"title":"电影","movies":[
            {"title":"片子A","url":"https://a.com/a.m3u8"}
        ]}]}""".trimIndent()
        val ok = SourceImporter.parse(json) as SourceImporter.ParseResult.Ok
        assertEquals(SourceImporter.Kind.LIBRARY, ok.kind)
        assertEquals(1, ok.movieCount)
        assertEquals("片子A", ok.library.allMovies.first().title)
    }

    @Test
    fun `坏数据返回失败而不抛异常`() {
        assertTrue(SourceImporter.parse("") is SourceImporter.ParseResult.Fail)
        assertTrue(SourceImporter.parse("完全不是源") is SourceImporter.ParseResult.Fail)
        assertTrue(SourceImporter.parse("""{"rows":[]}""") is SourceImporter.ParseResult.Fail)
    }

    @Test
    fun `合并追加且按id去重`() {
        val existing = """{"rows":[{"title":"原有","movies":[
            {"id":"m1","title":"老片","url":"https://a.com/1.m3u8"}
        ]}]}"""
        val incoming = MovieLibrary(listOf(MovieRow("扫码", listOf(
            Movie("m1", "老片重复", "", "", "", "", "", emptyList(), "", listOf(MovieEpisode("正片", listOf("https://a.com/1.m3u8")))),
            Movie("m2", "新片", "", "", "", "", "", emptyList(), "", listOf(MovieEpisode("正片", listOf("https://a.com/2.m3u8"))))
        ))))
        val merged = SourceImporter.merge(existing, incoming)
        // 重新解析，应只有 2 部（m1 去重 + m2 新增）
        val lib = (SourceImporter.parse(merged) as SourceImporter.ParseResult.Ok).library
        assertEquals(2, lib.allMovies.size)
        assertTrue(lib.allMovies.any { it.id == "m1" && it.title == "老片" })
        assertTrue(lib.allMovies.any { it.id == "m2" })
    }

    @Test
    fun `合并后JSON转义正确可再解析`() {
        val incoming = MovieLibrary(listOf(MovieRow("带引号\"和换行", listOf(
            Movie("x\"1", "片名\"特殊\n字符", "", "", "", "", "", emptyList(), "含\"引号", listOf(MovieEpisode("正片\n", listOf("https://a.com/x?a=1&b=2"))))
        ))))
        val merged = SourceImporter.merge(null, incoming)
        val lib = (SourceImporter.parse(merged) as SourceImporter.ParseResult.Ok).library
        assertEquals("片名\"特殊\n字符", lib.allMovies.first().title)
        assertEquals("含\"引号", lib.allMovies.first().description)
        assertEquals("https://a.com/x?a=1&b=2", lib.allMovies.first().episodes.first().urls.first())
    }
}
