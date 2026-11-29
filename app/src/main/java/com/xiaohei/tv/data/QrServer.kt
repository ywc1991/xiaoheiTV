package com.xiaohei.tv.data

import java.io.BufferedReader
import java.io.IOException
import java.io.InputStreamReader
import java.io.OutputStream
import java.net.Inet4Address
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.NetworkInterface
import java.net.ServerSocket
import java.net.Socket
import java.net.URLDecoder
import java.security.SecureRandom
import java.util.Locale

/**
 * 「扫码添加源」的局域网服务。
 *
 * 电视侧起一个极小的 HTTP 服务（只绑本机、开二维码期间才运行），
 * 手机同 WiFi 扫屏幕上的二维码打开一个网页，把片源文本提交回来。
 *
 * 设计取舍：
 *  - 用 JDK 自带的 ServerSocket，不引入 NanoHTTPD 等第三方库（dex 体积 / 4.4 兼容）
 *  - 全部是 API 1 就有的类，4.3/4.4 可用
 *  - URL 带随机 token，避免同一 WiFi 下别人误提交
 *  - 单线程 Accept + 逐请求处理：手机偶发提交，够用且省电
 */
class QrServer(private val listener: Listener) {

    interface Listener {
        /** 在服务器线程调用；实现方自己在需要时 handler.post 回主线程更新 UI */
        fun onSubmit(type: String, text: String): SubmitResult
    }

    data class SubmitResult(val ok: Boolean, val message: String, val movieCount: Int = 0)

    @Volatile
    private var running = false
    private var serverSocket: ServerSocket? = null
    private var worker: Thread? = null

    var port: Int = 0
        private set
    var token: String = ""
        private set

    fun isRunning(): Boolean = running

    fun start(): Boolean {
        if (running) return true
        val bound = bindSocket() ?: return false
        serverSocket = bound
        port = bound.localPort
        token = newToken()
        running = true
        worker = Thread({
            while (running) {
                try {
                    val client = bound.accept()
                    client.soTimeout = 15000
                    handle(client)
                } catch (e: IOException) {
                    if (running) continue else break
                } catch (t: Throwable) {
                    if (!running) break
                }
            }
        }, "xiaohei-qr-server").apply { isDaemon = true; start() }
        return true
    }

    fun stop() {
        running = false
        try { serverSocket?.close() } catch (_: Throwable) {}
        serverSocket = null
        worker = null
    }

    /** 二维码内容：带上 token，扫码即带鉴权 */
    fun urlFor(ip: String): String = "http://$ip:$port/?t=$token"

    private fun bindSocket(): ServerSocket? {
        for (p in intArrayOf(8899, 8900, 8901, 8902, 8903)) {
            try {
                val s = ServerSocket()
                s.reuseAddress = true
                s.bind(InetSocketAddress(p))
                return s
            } catch (_: IOException) {
                continue
            }
        }
        return null
    }

    private fun newToken(): String {
        val r = SecureRandom()
        val alphabet = "abcdefghjkmnpqrstuvwxyz23456789"
        val sb = StringBuilder(8)
        // 用字符表实际长度取模，绝不能写死 32——写错一个就 index 越界直接崩
        repeat(8) { sb.append(alphabet[r.nextInt(alphabet.length)]) }
        return sb.toString()
    }

    private fun handle(client: Socket) {
        try {
            val reader = BufferedReader(InputStreamReader(client.getInputStream(), Charsets.UTF_8))
            val requestLine = reader.readLine() ?: return
            val parts = requestLine.split(" ")
            if (parts.size < 2) return
            val method = parts[0].uppercase(Locale.ROOT)
            val target = parts[1]

            var contentLength = 0
            while (true) {
                val line = reader.readLine() ?: break
                if (line.isEmpty()) break
                if (line.lowercase(Locale.ROOT).startsWith("content-length:")) {
                    contentLength = line.substringAfter(':').trim().toIntOrNull() ?: 0
                }
            }

            // 取 URL 里的 token
            val query = target.substringAfter('?', "")
            val urlToken = param(query, "t")

            if (method == "POST" && target.startsWith("/add")) {
                val body = CharArray(contentLength.coerceAtMost(1024 * 1024))
                var read = 0
                while (read < body.size) {
                    val n = reader.read(body, read, body.size - read)
                    if (n < 0) break
                    read += n
                }
                val form = String(body, 0, read)
                val formToken = param(form, "t")
                if (formToken != token && urlToken != token) {
                    respond(client, 403, "text/plain; charset=utf-8", "Forbidden")
                    return
                }
                val type = param(form, "type")
                val raw = param(form, "text")
                // 表单是 application/x-www-form-urlencoded：+ 表示空格，%XX 是转义。
                // URLDecoder 一次解码即可，不能再手动替换 +（会把地址里的 + 破坏）。
                val text = try { URLDecoder.decode(raw, "UTF-8") } catch (_: Throwable) { raw }
                val result = listener.onSubmit(type, text)
                val msg = buildString {
                    append("{\"ok\":").append(result.ok)
                    append(",\"msg\":\"").append(escapeJson(result.message)).append("\"")
                    append(",\"count\":").append(result.movieCount).append("}")
                }
                respond(client, 200, "application/json; charset=utf-8", msg)
            } else {
                if (urlToken != token) {
                    respond(client, 403, "text/plain; charset=utf-8", "Forbidden")
                    return
                }
                respond(client, 200, "text/html; charset=utf-8", page(token))
            }
        } catch (_: Throwable) {
        } finally {
            try { client.close() } catch (_: Throwable) {}
        }
    }

    private fun param(query: String, key: String): String {
        if (query.isEmpty()) return ""
        for (pair in query.split('&')) {
            val eq = pair.indexOf('=')
            if (eq < 0) continue
            if (pair.substring(0, eq) == key) return pair.substring(eq + 1)
        }
        return ""
    }

    private fun escapeJson(s: String): String = s.replace("\\", "\\\\")
        .replace("\"", "\\\"").replace("\n", " ").replace("\r", "")

    private fun respond(client: Socket, code: Int, contentType: String, body: String) {
        try {
            val out: OutputStream = client.getOutputStream()
            val data = body.toByteArray(Charsets.UTF_8)
            val status = if (code == 200) "OK" else "Forbidden"
            val head = "HTTP/1.1 $code $status\r\n" +
                "Content-Type: $contentType\r\n" +
                "Content-Length: ${data.size}\r\n" +
                "Cache-Control: no-store\r\n" +
                "Connection: close\r\n\r\n"
            out.write(head.toByteArray(Charsets.US_ASCII))
            out.write(data)
            out.flush()
        } catch (_: Throwable) {}
    }

    /** 手机端页面：三种源各一个卡片，纯 HTML，老浏览器也能用 */
    private fun page(tok: String): String = """
<!doctype html><html lang="zh-CN"><head><meta charset="utf-8">
<meta name="viewport" content="width=device-width,initial-scale=1">
<title>小黑影视 · 添加片源</title>
<style>
body{margin:0;padding:18px;background:#111;color:#eee;font-family:-apple-system,BlinkMacSystemFont,"PingFang SC","Microsoft YaHei",sans-serif}
h1{font-size:20px;margin:4px 0 4px} .sub{color:#aaa;font-size:13px;margin-bottom:18px}
.card{background:#1d1d1f;border-radius:12px;padding:14px;margin-bottom:14px}
.card h2{font-size:15px;margin:0 0 8px;color:#ff4d4f}
textarea,input[type=text]{width:100%;box-sizing:border-box;background:#2a2a2c;color:#fff;border:1px solid #3a3a3c;border-radius:8px;padding:10px;font-size:14px}
textarea{height:90px;resize:vertical}
button{margin-top:10px;width:100%;padding:11px;border:0;border-radius:8px;background:#ff4d4f;color:#fff;font-size:15px;font-weight:600}
.tip{color:#888;font-size:12px;margin-top:6px;line-height:1.5}
#log{margin-top:14px;font-size:14px;color:#7ee787;min-height:20px}
</style></head><body>
<h1>小黑影视 · 添加片源</h1>
<div class="sub">和电视连同一个 WiFi。提交后电视会自动刷新片库。</div>

<form class="card" method="post" action="/add?t=$tok" onsubmit="return go(this)">
<input type="hidden" name="t" value="$tok"><input type="hidden" name="type" value="cms">
<h2>① 采集接口地址</h2>
<input type="text" name="text" placeholder="https://.../api.php/provide/vod/?ac=detail" required>
<div class="tip">苹果 CMS 采集接口，自动读取影片和线路。粘贴接口网址。</div>
<button type="submit">读取并添加</button>
</form>

<form class="card" method="post" action="/add?t=$tok" onsubmit="return go(this)">
<input type="hidden" name="t" value="$tok"><input type="hidden" name="type" value="single">
<h2>② 播放地址</h2>
<textarea name="text" placeholder="https://.../movie.m3u8" required></textarea>
<div class="tip">一行一个 m3u8 / mp4 地址，每行成为一部片。</div>
<button type="submit">添加播放地址</button>
</form>

<form class="card" method="post" action="/add?t=$tok" onsubmit="return go(this)">
<input type="hidden" name="t" value="$tok"><input type="hidden" name="type" value="json">
<h2>③ 整份 movies.json</h2>
<textarea name="text" placeholder='{"rows":[...]}' required></textarea>
<div class="tip">直接粘贴完整片库 JSON，会追加到现有片库。</div>
<button type="submit">导入片库</button>
</form>

<div id="log"></div>
<script>
function go(f){
  var log=document.getElementById('log');log.textContent='提交中…';
  // 手动拼 urlencoded，和电视侧解析保持一致；不要交给 FormData（它是 multipart）
  var els=f.elements, parts=[];
  for(var i=0;i<els.length;i++){var e=els[i];if(!e.name)continue;
    parts.push(encodeURIComponent(e.name)+'='+encodeURIComponent(e.value));}
  var body=parts.join('&');var x=new XMLHttpRequest();
  x.open('POST',f.action,true);
  x.setRequestHeader('Content-Type','application/x-www-form-urlencoded; charset=UTF-8');
  x.onload=function(){try{var r=JSON.parse(x.responseText);log.textContent=(r.ok?'OK ':'FAIL ')+r.msg;}catch(e){log.textContent='提交失败：'+x.status;}};
  x.onerror=function(){log.textContent='网络错误，确认和电视同 WiFi';};
  x.send(body);return false;
}
</script></body></html>
""".trimIndent()

    companion object {
        /** 取本机局域网 IPv4（Wi-Fi 或以太网均可，不依赖 WifiManager 权限） */
        fun localIps(): List<String> {
            val out = mutableListOf<String>()
            try {
                val en = NetworkInterface.getNetworkInterfaces() ?: return out
                while (en.hasMoreElements()) {
                    val ni = en.nextElement()
                    if (!ni.isUp || ni.isLoopback || ni.isVirtual) continue
                    val addrs = ni.inetAddresses ?: continue
                    while (addrs.hasMoreElements()) {
                        val a = addrs.nextElement()
                        if (a is Inet4Address && !a.isLoopbackAddress && !a.isLinkLocalAddress) {
                            val ip = a.hostAddress
                            if (ip != null && ip !in out) out.add(ip)
                        }
                    }
                }
            } catch (_: Throwable) {}
            // 常见的私有地址排前面，展示时用户一眼能看到可用的那个
            return out.sortedByDescending { it.startsWith("192.168.") || it.startsWith("10.") }
        }
    }
}
