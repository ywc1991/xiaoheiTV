package com.xiaohei.tv

import android.content.Context
import android.content.SharedPreferences
import android.net.wifi.WifiManager
import android.util.Log
import android.util.Xml
import org.xmlpull.v1.XmlPullParser
import java.io.ByteArrayInputStream
import java.io.InputStream
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.HttpURLConnection
import java.net.InetAddress
import java.net.URL
import java.nio.charset.StandardCharsets
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/**
 * 极轻量 DLNA/UPnP 控制点：扫描局域网里的电视（MediaRenderer），
 * 用 AVTransport 服务把一条视频 URL 推给电视播放。
 *
 * 为什么不引第三方库（Cling 等）：
 * - 本工程 minSdk 19、还有 legacy18(18) / legacy16(16) 三个 flavor，老电视 Dalvik
 *   dexopt 对 dex 体积敏感，引整库投屏栈会显著增大包体、提升启动崩溃风险；
 * - 我们只需要「发现设备 + SetAVTransportURI + Play」三步，用 JDK 标准库即可，
 *   全部 API 在 API 16 就有，脱糖也不受影响。
 *
 * 线程约定：所有方法都是阻塞的，调用方必须在子线程执行；结果回到主线程由调用方处理。
 * Android 4.4 上 StrictMode 不允许主线程网络，这里不自己做线程切换，交给调用方更清晰。
 */
object DlnaCaster {
    private const val TAG = "DlnaCaster"
    private const val MCAST_ADDR = "239.255.255.250"
    private const val MCAST_PORT = 1900
    private const val ST_RENDERER = "urn:schemas-upnp-org:device:MediaRenderer:1"
    private const val ST_ROOT = "upnp:rootdevice"
    private const val PREF_NAME = "xiaohei_dlna_cache"
    private const val KEY_DEVICES = "devices"
    private const val DESCRIBE_TIMEOUT_MS = 1800
    private const val SOCK_TIMEOUT_MS = 2000

    /** 一台被发现的设备。name 是电视名（friendlyName），controlUrl 是 AVTransport 的控制地址。 */
    data class Device(
        val name: String,
        val location: String,
        val controlUrl: String,
        val host: String
    )

    /** 扫描结果或一个操作的返回。 */
    data class Result(val ok: Boolean, val message: String, val devices: List<Device> = emptyList())

    /**
     * 扫描局域网 DLNA 设备（加速版）。
     *
     * 提速点：
     * 1) 两种 ST 的 M-SEARCH 共用同一个 socket 一次发出、一次收包，不再串行等两遍；
     * 2) MX 从 2 降到 1，电视最快 1 秒内应答；
     * 3) 收到 LOCATION 后用线程池并行拉设备描述 XML（原来串行，设备多时是主要瓶颈）；
     * 4) 一旦凑够 4 台就提前收网，不必等满超时。
     *
     * @param timeoutMs 收集 SSDP 响应的时长，默认 1.6 秒（原来两次共 5 秒）
     */
    fun discover(context: Context, timeoutMs: Int = 1600): Result {
        val lock = acquireMulticastLock(context)
        val found = CopyOnWriteArrayList<Device>()
        var lastError = ""
        try {
            val locations = searchBoth(timeoutMs)
            if (locations.isEmpty()) {
                lastError = ""
            } else {
                // 并行拉设备描述：每台一个任务，最多等 describeTimeoutMs
                val unique = locations.distinct().filter { it.isNotBlank() }
                val latch = CountDownLatch(unique.size)
                for (location in unique) {
                    Thread {
                        try {
                            describe(location)?.let { found.add(it) }
                        } finally {
                            latch.countDown()
                        }
                    }.start()
                }
                runCatching { latch.await(DESCRIBE_TIMEOUT_MS.toLong(), TimeUnit.MILLISECONDS) }
            }
        } catch (t: Throwable) {
            lastError = t.message ?: t.javaClass.simpleName
            Log.w(TAG, "discover failed: ${t.message}")
        } finally {
            lock?.let { runCatching { if (it.isHeld) it.release() } }
        }
        val list = found.distinctBy { it.controlUrl }
        if (list.isNotEmpty()) saveDevices(context, list)
        return Result(
            ok = list.isNotEmpty(),
            message = if (list.isNotEmpty()) "发现 ${list.size} 台设备" else
                if (lastError.isNotBlank()) "扫描失败：$lastError" else "未发现支持 DLNA 的电视",
            devices = list
        )
    }

    /** 读上次扫描到的设备缓存：打开弹窗时先显示它，后台再刷新，实现「秒出列表」。 */
    fun cachedDevices(context: Context): List<Device> {
        val raw = prefs(context).getString(KEY_DEVICES, "") ?: return emptyList()
        if (raw.isBlank()) return emptyList()
        return raw.split("\n").mapNotNull { line ->
            val p = line.split("\u0001")
            if (p.size >= 4) Device(p[0], p[1], p[2], p[3]) else null
        }
    }

    private fun saveDevices(context: Context, devices: List<Device>) {
        val raw = devices.take(12).joinToString("\n") { d ->
            listOf(d.name, d.location, d.controlUrl, d.host).joinToString("\u0001")
        }
        runCatching { prefs(context).edit().putString(KEY_DEVICES, raw).apply() }
    }

    private fun prefs(context: Context): SharedPreferences =
        context.applicationContext.getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE)

    /** 把一个 URL 推给电视播放：SetAVTransportURI 然后 Play。 */
    fun play(device: Device, url: String, title: String = ""): Result {
        if (device.controlUrl.isBlank()) return Result(false, "设备缺少播放控制地址")
        return try {
            val setBody = soapEnvelope(
                "SetAVTransportURI",
                "<InstanceID>0</InstanceID>" +
                    "<CurrentURI>${xmlEscape(url)}</CurrentURI>" +
                    "<CurrentURIMetaData>${xmlEscape(didl(title, url))}</CurrentURIMetaData>"
            )
            val r1 = soapPost(device.controlUrl, setBody, "SetAVTransportURI")
            if (!r1.ok) return r1

            val playBody = soapEnvelope(
                "Play",
                "<InstanceID>0</InstanceID><Speed>1</Speed>"
            )
            val r2 = soapPost(device.controlUrl, playBody, "Play")
            if (!r2.ok) return r2
            Result(true, "已推送到 ${device.name}")
        } catch (t: Throwable) {
            Log.w(TAG, "play failed: ${t.message}")
            Result(false, "推送失败：${t.message ?: t.javaClass.simpleName}")
        }
    }

    /** 停止电视端播放（可选，留作将来用）。 */
    fun stop(device: Device): Result = try {
        val body = soapEnvelope("Stop", "<InstanceID>0</InstanceID>")
        soapPost(device.controlUrl, body, "Stop")
    } catch (t: Throwable) {
        Result(false, "停止失败：${t.message ?: t.javaClass.simpleName}")
    }

    // ---------------------------------------------------------------- SSDP

    /**
     * 两种 ST 的 M-SEARCH 用同一个 socket 连续发出，然后一次收包。
     * SSDP 设备通常 1 秒内就回，凑够 4 台提前结束，不必等满超时。
     */
    private fun searchBoth(timeoutMs: Int): List<String> {
        val socket = DatagramSocket()
        val locations = ArrayList<String>()
        try {
            socket.soTimeout = timeoutMs.coerceAtMost(SOCK_TIMEOUT_MS)
            val addr = InetAddress.getByName(MCAST_ADDR)
            for (st in arrayOf(ST_RENDERER, ST_ROOT)) {
                val req = (
                    "M-SEARCH * HTTP/1.1\r\n" +
                        "HOST: $MCAST_ADDR:$MCAST_PORT\r\n" +
                        "MAN: \"ssdp:discover\"\r\n" +
                        "MX: 1\r\n" +
                        "ST: $st\r\n\r\n"
                    ).toByteArray(StandardCharsets.UTF_8)
                socket.send(DatagramPacket(req, req.size, addr, MCAST_PORT))
            }

            val deadline = System.currentTimeMillis() + timeoutMs.toLong()
            val buf = ByteArray(8192)
            while (System.currentTimeMillis() < deadline && locations.size < 4) {
                try {
                    val resp = DatagramPacket(buf, buf.size)
                    socket.receive(resp)
                    val text = String(resp.data, 0, resp.length, StandardCharsets.UTF_8)
                    parseHeader(text, "LOCATION")?.let { locations.add(it) }
                } catch (_: java.net.SocketTimeoutException) {
                    break
                }
            }
        } finally {
            socket.close()
        }
        return locations
    }

    /** 大小写不敏感地取 HTTP 头。 */
    private fun parseHeader(head: String, name: String): String? {
        head.lineSequence().forEach { line ->
            val i = line.indexOf(':')
            if (i > 0 && line.substring(0, i).trim().equals(name, ignoreCase = true)) {
                return line.substring(i + 1).trim()
            }
        }
        return null
    }

    // ---------------------------------------------------------------- 设备描述

    /** 拉 LOCATION 对应的 XML，取 friendlyName 和 AVTransport 的 controlURL。 */
    private fun describe(location: String): Device? {
        var conn: HttpURLConnection? = null
        try {
            conn = URL(location).openConnection() as HttpURLConnection
            conn.connectTimeout = 1200
            conn.readTimeout = 1200
            conn.requestMethod = "GET"
            if (conn.responseCode !in 200..299) return null
            val bytes = readAll(conn.inputStream)
            return parseDescription(location, bytes)
        } catch (t: Throwable) {
            Log.d(TAG, "describe $location failed: ${t.message}")
            return null
        } finally {
            conn?.disconnect()
        }
    }

    /**
     * 解析 UPnP 设备描述 XML。结构：
     * <root><device><friendlyName>..</friendlyName><serviceList>
     *   <service><serviceType>...AVTransport:1</serviceType><controlURL>/ctl/AVTransport</controlURL>
     * </service></serviceList></device></root>
     * controlURL 可能是相对路径，要按 LOCATION 拼成绝对 URL。
     */
    private fun parseDescription(location: String, bytes: ByteArray): Device? {
        val parser = Xml.newPullParser()
        parser.setInput(ByteArrayInputStream(bytes), null)
        var name = ""
        var serviceType = ""
        var controlUrl = ""
        var inService = false
        var event = parser.eventType
        while (event != XmlPullParser.END_DOCUMENT) {
            if (event == XmlPullParser.START_TAG) {
                when (parser.name) {
                    "friendlyName" -> if (name.isEmpty()) name = parser.nextText().trim()
                    "service" -> {
                        inService = true
                        serviceType = ""
                        controlUrl = ""
                    }
                    "serviceType" -> if (inService) serviceType = parser.nextText().trim()
                    "controlURL" -> if (inService) controlUrl = parser.nextText().trim()
                }
            } else if (event == XmlPullParser.END_TAG && parser.name == "service") {
                if (serviceType.contains("AVTransport", ignoreCase = true) && controlUrl.isNotBlank()) {
                    val absolute = try {
                        URL(URL(location), controlUrl).toString()
                    } catch (_: Throwable) {
                        controlUrl
                    }
                    val host = try { URL(location).host } catch (_: Throwable) { "" }
                    return Device(
                        name = name.ifBlank { host },
                        location = location,
                        controlUrl = absolute,
                        host = host
                    )
                }
                inService = false
            }
            event = parser.next()
        }
        return null
    }

    // ---------------------------------------------------------------- SOAP

    private fun soapEnvelope(action: String, body: String): String =
        "<?xml version=\"1.0\" encoding=\"utf-8\"?>" +
            "<s:Envelope xmlns:s=\"http://schemas.xmlsoap.org/soap/envelope/\"" +
            " s:encodingStyle=\"http://schemas.xmlsoap.org/soap/encoding/\">" +
            "<s:Body><u:$action xmlns:u=\"urn:schemas-upnp-org:service:AVTransport:1\">" +
            body +
            "</u:$action></s:Body></s:Envelope>"

    /** didl-lite 元数据，部分电视不接受空 meta，带上能让电视显示片名。 */
    private fun didl(title: String, url: String): String {
        val t = title.ifBlank { "小黑TV 投屏" }
        return "<DIDL-Lite xmlns=\"urn:schemas-upnp-org:metadata-1-0/DIDL-Lite/\"" +
            " xmlns:dc=\"http://purl.org/dc/elements/1.1/\"" +
            " xmlns:upnp=\"urn:schemas-upnp-org:metadata-1-0/upnp/\">" +
            "<item id=\"0\" parentID=\"-1\" restricted=\"0\">" +
            "<dc:title>${xmlEscape(t)}</dc:title>" +
            "<upnp:class>object.item.videoItem</upnp:class>" +
            "<res protocolInfo=\"http-get:*:video/mp4:*\">${xmlEscape(url)}</res>" +
            "</item></DIDL-Lite>"
    }

    private fun soapPost(controlUrl: String, body: String, action: String): Result {
        var conn: HttpURLConnection? = null
        try {
            conn = URL(controlUrl).openConnection() as HttpURLConnection
            conn.requestMethod = "POST"
            conn.connectTimeout = 2500
            conn.readTimeout = 3500
            conn.doOutput = true
            conn.setRequestProperty("Content-Type", "text/xml; charset=\"utf-8\"")
            conn.setRequestProperty("SOAPACTION", "\"urn:schemas-upnp-org:service:AVTransport:1#$action\"")
            val bytes = body.toByteArray(StandardCharsets.UTF_8)
            conn.setFixedLengthStreamingMode(bytes.size)
            conn.outputStream.use { it.write(bytes) }
            val code = conn.responseCode
            val resp = String(readAll(if (code in 200..299) conn.inputStream else conn.errorStream))
            if (code !in 200..299) return Result(false, "电视拒绝请求（HTTP $code）")
            if (resp.contains("s:Fault", ignoreCase = true)) {
                // 常见Fault：701 频道切换中、702 无此实例；把错误说明截出来便于排查
                val detail = Regex("<errorDescription>(.*?)</errorDescription>", RegexOption.IGNORE_CASE)
                    .find(resp)?.groupValues?.getOrNull(1) ?: "电视返回 SOAP 错误"
                return Result(false, detail)
            }
            return Result(true, "ok")
        } catch (t: Throwable) {
            return Result(false, "网络错误：${t.message ?: t.javaClass.simpleName}")
        } finally {
            conn?.disconnect()
        }
    }

    // ---------------------------------------------------------------- 工具

    /** 组播锁：部分手机熄屏/省电时收不到 SSDP 组播，拿锁再扫描。 */
    private fun acquireMulticastLock(context: Context): WifiManager.MulticastLock? = try {
        val wm = context.applicationContext.getSystemService(Context.WIFI_SERVICE) as? WifiManager
        wm?.createMulticastLock("xiaohei_dlna")?.apply { setReferenceCounted(false); acquire() }
    } catch (t: Throwable) {
        Log.d(TAG, "multicast lock unavailable: ${t.message}")
        null
    }

    private fun readAll(input: InputStream): ByteArray {
        val out = java.io.ByteArrayOutputStream()
        val buf = ByteArray(8192)
        while (true) {
            val n = input.read(buf)
            if (n <= 0) break
            out.write(buf, 0, n)
        }
        return out.toByteArray()
    }

    private fun xmlEscape(s: String): String = s
        .replace("&", "&amp;")
        .replace("<", "&lt;")
        .replace(">", "&gt;")
        .replace("\"", "&quot;")
        .replace("'", "&apos;")
}
