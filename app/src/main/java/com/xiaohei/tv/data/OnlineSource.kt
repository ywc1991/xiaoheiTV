package com.xiaohei.tv.data

import org.json.JSONArray
import org.json.JSONObject

/**
 * 在线片源：TVBox 配置（一份 JSON 里塞了几十上百个站点）的解析。
 *
 * 为什么只认 type=1：
 *   - type 0：老式 XML 采集接口，目前给的清单里基本已失效
 *   - type 1：苹果 CMS 的 JSON 采集接口（?ac=list / ?ac=detail），拿到的就是直链 m3u8，本应用能直接播
 *   - type 3：需要 TVBox 的 spider jar（dex 爬虫），纯客户端跑不了，直接跳过
 * 所以同一份配置里能用的站点通常只是一小部分，[parseSites] 只把能用的挑出来，
 * 界面上不摆一堆点了没反应的条目。
 */
data class ConfigSource(
    val name: String,
    val url: String,
    /** true 表示这是一个网页（下载页/导航页），不是配置 JSON，点了只能给提示 */
    val web: Boolean = false
)

data class OnlineSite(
    val key: String,
    val name: String,
    val api: String,
    /** 所属配置源名称，用来在界面上标注来源 */
    val source: String
)

object OnlineSource {

    /** 用户给的 9 条 TVBox 接口地址，顺序与截图一致；配置越靠前越优先展示 */
    val BUILT_IN: List<ConfigSource> = listOf(
        ConfigSource("王小二（新版）", "https://9280.kstore.vip/newwex.json"),
        ConfigSource("摸鱼儿", "http://www.y456y.com", web = true),
        ConfigSource("菜妮丝", "https://tv.xn--yhqu5zs87a.top", web = true),
        ConfigSource("老刘备", "https://raw.liucn.cc/box/m.json"),
        ConfigSource("小马", "https://szyyds.cn/tv/x.json"),
        ConfigSource("创享影视", "https://ys.cxkjg.cn/api/provide/tvbox"),
        ConfigSource("饭太硬（qist托管版）", "https://qist.wyfc.qzz.io/fty.json"),
        ConfigSource("潇洒（qist托管版）", "https://qist.wyfc.qzz.io/xiaosa/api.json"),
        ConfigSource("qist综合配置", "https://qist.wyfc.qzz.io/jsm.json")
    )

    /**
     * 解析配置 JSON 里的 sites。
     *
     * 清洗是必须的：这类配置文件常带 BOM、行首 // 注释（老刘备那份注释和 JSON 在同一行），
     * 直接 JSONObject 会抛异常。
     */
    fun parseSites(raw: String, sourceName: String): List<OnlineSite> {
        val text = cleanJson(raw)
        if (text.isEmpty()) return emptyList()
        val root = runCatching { JSONObject(text) }.getOrNull() ?: return emptyList()
        val arr = root.optJSONArray("sites") ?: return emptyList()
        val out = ArrayList<OnlineSite>(arr.length())
        val seen = HashSet<String>()
        for (i in 0 until arr.length()) {
            val o = arr.optJSONObject(i) ?: continue
            // TVBox 里 type 缺省按 3（爬虫）算
            if (o.optInt("type", 3) != 1) continue
            val api = o.optString("api", "").trim().trimEnd('/', '\n', ' ')
            if (!api.startsWith("http")) continue
            if (api.contains("csp_")) continue
            if (!seen.add(api)) continue
            val name = o.optString("name", "").trim().ifEmpty { o.optString("key", api) }
            out.add(
                OnlineSite(
                    key = o.optString("key", name).ifEmpty { name },
                    name = name,
                    api = api,
                    source = sourceName
                )
            )
        }
        return out
    }

    /** 去掉 BOM 与行首 // 注释；注释和 JSON 挤在同一行时，从第一个 '{' 开始截 */
    internal fun cleanJson(raw: String): String {
        var s = raw.trim().removePrefix("\uFEFF").trim()
        while (s.isNotEmpty()) {
            val i = s.indexOfFirst { !it.isWhitespace() }
            if (i < 0) return ""
            if (!s.startsWith("//", i)) return s.substring(i)
            val lineEnd = s.indexOf('\n', i).let { if (it < 0) s.length else it }
            val brace = s.indexOf('{', i)
            if (brace in (i + 2) until lineEnd) return s.substring(brace)
            if (lineEnd >= s.length) return ""
            s = s.substring(lineEnd + 1)
        }
        return ""
    }

    /** 配置里的站点统计（给界面显示「这份配置能用几个」） */
    fun countByType(raw: String): Pair<Int, Int> {
        val text = cleanJson(raw)
        val root = runCatching { JSONObject(text) }.getOrNull() ?: return 0 to 0
        val arr: JSONArray = root.optJSONArray("sites") ?: return 0 to 0
        var usable = 0
        for (i in 0 until arr.length()) {
            val o = arr.optJSONObject(i) ?: continue
            if (o.optInt("type", 3) == 1 && o.optString("api").startsWith("http") &&
                !o.optString("api").contains("csp_")
            ) usable++
        }
        return usable to arr.length()
    }
}
