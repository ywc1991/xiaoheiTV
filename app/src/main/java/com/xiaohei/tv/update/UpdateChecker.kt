package com.xiaohei.tv.update

import android.app.Activity
import android.app.AlertDialog
import android.app.ProgressDialog
import android.content.ClipData
import android.content.ContentValues
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.provider.MediaStore
import android.provider.Settings
import android.widget.Toast
import androidx.core.content.FileProvider
import org.json.JSONObject
import java.io.File
import java.net.HttpURLConnection
import java.net.URL

/**
 * 版本检测 + 应用内下载安装。
 *
 * 版本信息来源是 GitHub Releases 的 latest 接口（仓库 ywc1991/xiaoheiTV），
 * 里面 tag_name 当版本号、body 当更新说明、apk 资产的 browser_download_url 当下载地址。
 * 下载走本进程直连，存到外部私有目录，再用 FileProvider 交给系统安装器，
 * 这样不需要读写公共存储权限，也绕开了 targetSdk 33 的 file:// 限制。
 */
object UpdateChecker {

    private const val OWNER_REPO = "ywc1991/xiaoheiTV"
    private const val API_URL = "https://api.github.com/repos/$OWNER_REPO/releases/latest"
    private const val UA = "xiaoheiTV-updater"
    private const val TAG = "XiaoHeiTV-update"

    /**
     * 已知系统安装器包名。只用于「把 content:// 读权限授出去」这一步的兜底，
     * 不参与任何解析或跳转判断；包不存在时是空操作，因此对老系统零影响。
     */
    private val KNOWN_INSTALLERS = listOf(
        "com.android.packageinstaller",        // AOSP / 多数国产 ROM
        "com.google.android.packageinstaller", // 带 GMS 的机型
        "com.android.permissioncontroller",    // Android 10+ 合并了安装器角色
        "com.huawei.packageinstaller",         // 鸿蒙 4.x（实测「安装器无法打开」的机型）
        "com.huawei.android.packageinstaller", // 华为 EMUI / 老鸿蒙
        "com.hihonor.android.packageinstaller",// 荣耀
        "com.honor.packageinstaller",          // 荣耀新机型
        "com.miui.packageinstaller",           // 小米 / 红米
        "com.sec.android.app.packageinstaller",// 三星
        "com.coloros.packageinstaller",        // OPPO / 一加
        "com.vivo.packageinstaller",           // vivo
        // 纯血鸿蒙 5/7 的卓易通容器：应用内升级要由容器自己的安装器接管
        "com.zhuoyi.appstore.lite",
        "com.droi.sys",
        "com.droi.tong"
    )

    private const val APK_MIME = "application/vnd.android.package-archive"

    /** GitHub 上一个可安装的版本。 */
    data class Release(
        val tag: String,
        val version: String,
        val notes: String,
        val apkUrl: String,
        val apkSize: Long,
        /** 资源接口地址（api.github.com/.../releases/assets/:id），国内最可靠的下载入口 */
        val apkApiUrl: String = ""
    )

    /** 结果：release 与 error 互斥，两个都为 null 则表示「已是最新」。 */
    class CheckResult(val release: Release?, val error: String?)

    fun currentVersion(ctx: Context): String = try {
        ctx.packageManager.getPackageInfo(ctx.packageName, 0).versionName ?: "?"
    } catch (e: Exception) {
        "?"
    }

    /** 后台请求 GitHub，结果回主线程。 */
    fun check(ctx: Context, callback: (CheckResult) -> Unit) {
        Thread {
            var release: Release? = null
            var err: String? = null
            var conn: HttpURLConnection? = null
            try {
                conn = URL(API_URL).openConnection() as HttpURLConnection
                conn.connectTimeout = 12000
                conn.readTimeout = 15000
                conn.instanceFollowRedirects = true
                conn.setRequestProperty("User-Agent", UA)
                conn.setRequestProperty("Accept", "application/vnd.github+json")
                conn.connect()
                val code = conn.responseCode
                if (code == 403) {
                    err = "请求太频繁，请稍后再试"
                } else if (code != 200) {
                    err = "服务器返回 $code"
                } else {
                    val text = conn.inputStream.bufferedReader().use { it.readText() }
                    val o = JSONObject(text)
                    val tag = o.optString("tag_name", "")
                    val assets = o.optJSONArray("assets")
                    var url = ""
                    var apiUrl = ""
                    var size = 0L
                    if (assets != null) {
                        for (i in 0 until assets.length()) {
                            val a = assets.getJSONObject(i)
                            val name = a.optString("name", "")
                            if (name.endsWith(".apk", true) && !name.contains("source", true)) {
                                url = a.optString("browser_download_url", "")
                                apiUrl = a.optString("url", "")
                                size = a.optLong("size", 0L)
                                break
                            }
                        }
                    }
                    if (tag.isEmpty() || url.isEmpty()) {
                        err = "未找到可下载的安装包"
                    } else {
                        release = Release(
                            tag = tag,
                            version = normalize(tag),
                            notes = o.optString("body", "").trim(),
                            apkUrl = url,
                            apkSize = size,
                            apkApiUrl = apiUrl
                        )
                    }
                }
            } catch (e: Exception) {
                err = e.message ?: "网络不可用"
            } finally {
                conn?.disconnect()
            }
            val act = ctx as? Activity
            if (act != null) {
                if (act.isFinishing) return@Thread
                act.runOnUiThread { callback(CheckResult(release, err)) }
            } else {
                callback(CheckResult(release, err))
            }
        }.start()
    }

    /** 去掉 v 前缀，只留数字点分。 */
    fun normalize(v: String): String =
        v.trim().removePrefix("v").removePrefix("V").trim()

    /** 按点分段比较数字，段数不足视为 0；忽略 -beta 之类后缀。 */
    fun isNewer(latest: String, current: String): Boolean {
        val a = segments(latest)
        val b = segments(current)
        for (i in 0 until maxOf(a.size, b.size)) {
            val x = a.getOrElse(i) { 0 }
            val y = b.getOrElse(i) { 0 }
            if (x != y) return x > y
        }
        return false
    }

    private fun segments(v: String): List<Int> =
        normalize(v).split(".", "-", "_", "+")
            .map { part -> part.takeWhile { it.isDigit() } }
            .mapNotNull { it.toIntOrNull() }

    fun sizeText(bytes: Long): String =
        if (bytes <= 0) "" else String.format("%.1f MB", bytes / 1024.0 / 1024.0)

    /** GitHub 的更新说明是 markdown，电视上只显示纯文本，去掉标题井号和代码围栏 */
    fun cleanNotes(raw: String): String = raw.replace("\r", "")
        .lines()
        .joinToString("\n") { line ->
            val t = line.trim()
            when {
                t.startsWith("#") -> t.trimStart('#').trim()
                t.startsWith("```") -> ""
                else -> line.trimEnd()
            }
        }
        .replace(Regex("\n{3,}"), "\n\n")
        .trim()

    /** 更新包目录（外部私有目录优先，无外部存储时退回内部）。 */
    fun updateDir(ctx: Context): File {
        val base = ctx.getExternalFilesDir(null) ?: ctx.filesDir
        return File(base, "update").apply { mkdirs() }
    }

    /** 已经下载好、且大小与远端一致的本地安装包；对不上就丢掉，避免拿残留的旧文件去装 */
    fun pendingApk(ctx: Context, version: String, expectedSize: Long): File? {
        val f = File(updateDir(ctx), fileName(version))
        if (!f.exists()) return null
        val len = f.length()
        if (len <= 256 * 1024) {
            f.delete()
            return null
        }
        if (expectedSize > 0 && len != expectedSize) {
            f.delete()
            return null
        }
        return f
    }

    private fun fileName(version: String) = "xiaoheiTV-$version.apk"

    /**
     * 下载并安装。
     * @param onNeedPermission Android 8+ 未授予「安装未知应用」时回调，一般用于提示用户去开启。
     */
    fun downloadAndInstall(activity: Activity, release: Release, onNeedPermission: () -> Unit = {}) {
        // 先确认能装，再决定是直装本地包还是重新下载
        val canInstall = if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) true
        else runCatching { activity.packageManager.canRequestPackageInstalls() }.getOrDefault(true)
        android.util.Log.i(TAG, "downloadAndInstall v${release.version} canInstall=$canInstall")
        if (!canInstall) {
            onNeedPermission()
            return
        }
        // 已经下过同一版本，直接装，省一次流量
        pendingApk(activity, release.version, release.apkSize)?.let {
            android.util.Log.i(TAG, "reuse pending apk ${it.absolutePath} ${it.length()}")
            install(activity, it)
            return
        }
        startDownload(activity, release, retry = 1)
    }

    /** 弹「去设置里开启安装未知应用」。 */
    fun showPermissionDialog(activity: Activity) {
        val builder = AlertDialog.Builder(activity)
            .setTitle("需要「安装未知应用」权限")
            .setMessage("系统要求先允许小黑TV安装应用。开启后返回本页，再点一次「下载并安装」即可。")
            .setPositiveButton("去开启") { _, _ ->
                val ok = try {
                    activity.startActivity(
                        Intent(
                            Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES,
                            Uri.parse("package:" + activity.packageName)
                        )
                    )
                    true
                } catch (e: Exception) {
                    false
                }
                if (!ok) {
                    try {
                        activity.startActivity(Intent(Settings.ACTION_SECURITY_SETTINGS))
                    } catch (_: Exception) {
                        toast(activity, "请到系统设置里允许安装未知来源应用")
                    }
                }
            }
            .setNegativeButton("取消", null)
        // TCL T-UI / 电视卫士这类定制主题上，系统对话框偶尔会因主题资源缺失抛异常；
        // 提示框挂了不该挡住用户去开权限。
        runCatching { builder.show() }.onFailure {
            toast(activity, "请到系统设置里允许小黑TV安装未知来源应用")
        }
    }

    /**
     * 下载候选地址。
     *
     * 顺序很重要：国内直连 GitHub 的 release 资产（github.com/…/releases/download/…）
     * 基本是握手超时，但 `api.github.com` 通常是通的——检查更新能返回结果就是证据。
     * 所以第一顺位走资源接口，把 Accept 设成 application/octet-stream 直接拿二进制。
     */
    private data class Source(val url: String, val accept: String, val label: String)

    private fun sources(release: Release): List<Source> {
        val raw = release.apkUrl
        val list = ArrayList<Source>(4)
        if (release.apkApiUrl.isNotEmpty()) {
            list.add(Source(release.apkApiUrl, "application/octet-stream", "GitHub 接口"))
        }
        if (raw.isNotEmpty()) list.add(Source(raw, "", "GitHub 直连"))
        if (raw.isNotEmpty()) {
            list.add(Source("https://ghproxy.net/$raw", "", "镜像 ghproxy"))
            list.add(Source("https://gh-proxy.com/$raw", "", "镜像 gh-proxy"))
            list.add(Source("https://ghfast.top/$raw", "", "镜像 ghfast"))
        }
        return list
    }

    /**
     * 手动跟随重定向：资源接口会 302 到 objects.githubusercontent.com，
     * 交给 HttpURLConnection 自动跟会把 Accept 头丢掉，拿回来的就是一段 JSON 说明而不是 APK。
     * （现象正是「大小不对」或下到一个几十 KB 的错误页。）
     */
    private fun openFollowing(url: String, accept: String): HttpURLConnection {
        var current = url
        var hops = 0
        while (true) {
            val c = URL(current).openConnection() as HttpURLConnection
            c.connectTimeout = 10000
            c.readTimeout = 20000
            c.instanceFollowRedirects = false
            c.setRequestProperty("User-Agent", UA)
            if (accept.isNotEmpty()) c.setRequestProperty("Accept", accept)
            c.connect()
            val code = c.responseCode
            if (code == 301 || code == 302 || code == 303 || code == 307 || code == 308) {
                val loc = c.getHeaderField("Location")
                c.disconnect()
                if (loc.isNullOrEmpty() || hops >= 5) throw java.io.IOException("下载跳转失败（HTTP $code）")
                current = if (loc.startsWith("http")) loc
                else URL(URL(current), loc).toString()
                hops++
                continue
            }
            return c
        }
    }

    private fun startDownload(activity: Activity, release: Release, retry: Int) {
        val dir = updateDir(activity)
        android.util.Log.i(TAG, "startDownload ${release.apkUrl} api=${release.apkApiUrl} -> ${dir.absolutePath}")
        dir.listFiles()?.forEach { if (it.name.endsWith(".apk") || it.name.endsWith(".part")) it.delete() }
        val target = File(dir, fileName(release.version))
        val tmp = File(dir, target.name + ".part")
        val urls = sources(release)

        val dialog = ProgressDialog(activity).apply {
            setTitle("正在下载 v${release.version}")
            setMessage(if (release.apkSize > 0) "0% · 共 ${sizeText(release.apkSize)}" else "0%")
            setProgressStyle(ProgressDialog.STYLE_HORIZONTAL)
            max = 100
            progress = 0
            setCancelable(true)
            setButton(AlertDialog.BUTTON_NEGATIVE, "取消") { _, _ -> cancel() }
        }
        dialog.setOnCancelListener { tmp.delete() }
        // 厂商定制主题（T-UI 4.0 / 电视卫士）里 ProgressDialog 可能因主题资源缺失直接抛异常。
        // 对话框只是进度提示，挂了也要把安装包下完装好，不能让升级功能整个失效。
        var uiFailed = false
        runCatching { dialog.show() }.onFailure {
            uiFailed = true
            android.util.Log.w(TAG, "进度框无法显示，改为静默下载", it)
        }

        Thread {
            var ok = false
            var err = ""
            var cancelled = false
            var round = 0
            // 每个地址一轮；全部失败后再整体重试 retry 次
            while (round <= retry && !ok && !cancelled) {
                round++
                var src = 0
                while (src < urls.size && !ok && !cancelled) {
                    val cand = urls[src]
                    src++
                    val label = cand.label
                    if (src > 1) {
                        activity.runOnUiThread {
                            if (!activity.isFinishing && !uiFailed && dialog.isShowing) {
                                dialog.setMessage("上一路不通，改走$label…")
                            }
                        }
                    }
                    var conn: HttpURLConnection? = null
                    try {
                        conn = openFollowing(cand.url, cand.accept)
                        val code = conn.responseCode
                        android.util.Log.i(TAG, "download $label http=$code len=${conn.contentLength}")
                        if (code != 200) {
                            err = "下载失败（HTTP $code）"
                            continue
                        }
                        val total = if (conn.contentLength > 0) conn.contentLength.toLong() else release.apkSize
                        conn.inputStream.use { input ->
                            tmp.outputStream().use { out ->
                                val buf = ByteArray(64 * 1024)
                                var done = 0L
                                var lastPct = -1
                                while (true) {
                                    if (!uiFailed && dialog.isShowing.not()) {
                                        cancelled = true
                                        break
                                    }
                                    val n = input.read(buf)
                                    if (n < 0) break
                                    out.write(buf, 0, n)
                                    done += n
                                    val pct = if (total > 0) ((done * 100) / total).toInt() else 0
                                    if (pct != lastPct) {
                                        lastPct = pct
                                        activity.runOnUiThread {
                                            if (!activity.isFinishing && !uiFailed && dialog.isShowing) {
                                                dialog.progress = pct
                                                dialog.setMessage(
                                                    if (release.apkSize > 0)
                                                        "$pct% · ${sizeText(done)} / ${sizeText(release.apkSize)}"
                                                    else "$pct%"
                                                )
                                            }
                                        }
                                    }
                                }
                            }
                        }
                        if (cancelled) {
                            tmp.delete()
                        } else {
                            val got = tmp.length()
                            // 大小必须和远端一致：既挡半截文件，也挡镜像返回的错误网页
                            val sizeOk = if (release.apkSize > 0) got == release.apkSize else got > 256 * 1024
                            if (sizeOk) {
                                if (target.exists()) target.delete()
                                ok = tmp.renameTo(target)
                                if (!ok) err = "写入安装包失败"
                            } else {
                                android.util.Log.w(TAG, "size mismatch $got != ${release.apkSize} via $label")
                                tmp.delete()
                                err = "安装包大小不对（$got 字节）"
                            }
                        }
                    } catch (e: Exception) {
                        err = e.message ?: "下载中断"
                        tmp.delete()
                    } finally {
                        conn?.disconnect()
                    }
                }
                if (cancelled) break
            }

            activity.runOnUiThread {
                if (activity.isFinishing) return@runOnUiThread
                if (!uiFailed) runCatching { dialog.dismiss() }
                when {
                    ok -> install(activity, target)
                    cancelled -> toast(activity, "已取消下载")
                    else -> {
                        val dlg = AlertDialog.Builder(activity)
                            .setTitle("下载失败")
                            .setMessage(err.ifEmpty { "网络异常" } + "\n\n可以稍后重试，或到官网手动下载安装包。")
                            .setPositiveButton("重试") { _, _ -> startDownload(activity, release, 0) }
                            .setNegativeButton("取消", null)
                        runCatching { dlg.show() }.onFailure {
                            toast(activity, "下载失败：" + err.ifEmpty { "网络异常" })
                        }
                    }
                }
            }
        }.start()
    }

    /**
     * 把下载好的 APK 交给系统安装器。
     *
     * 现在分两梯队，原因是鸿蒙 4.x：
     * 安装包原本放在应用自己的外部目录（getExternalFilesDir/update），再用 FileProvider 转成
     * content:// 交给安装器。绝大多数电视/盒子没问题，但鸿蒙 4.2 会拦下「来自应用沙箱的 apk」，
     * startActivity 直接抛异常，用户看到的就是「安装器无法打开」。
     *
     * 第一梯队：沙箱内 FileProvider（原来的路径，不动）。
     * 第二梯队：复制一份到系统「下载」目录，用 MediaStore 的公共 content:// 再调一次 ——
     *           鸿蒙对公共下载目录不做这层拦截，也是这次报障机型最可能走通的路。
     * 都失败时不再只说「无法打开安装器」，而是告诉用户文件在哪、怎么手动装。
     */
    private fun install(activity: Activity, apk: File) {
        android.util.Log.i(TAG, "install ${apk.absolutePath} len=${apk.length()}")
        verify(activity, apk)?.let {
            android.util.Log.w(TAG, "verify failed: $it")
            toast(activity, it)
            return
        }

        val sandboxUri = runCatching {
            FileProvider.getUriForFile(activity, activity.packageName + ".fileprovider", apk)
        }.onFailure { android.util.Log.w(TAG, "fileprovider uri failed", it) }.getOrNull()
        if (sandboxUri != null && launchInstaller(activity, sandboxUri, "sandbox")) return
        val publicUri = exportToDownloads(activity, apk)
        if (publicUri != null && launchInstaller(activity, publicUri, "downloads")) return

        val where = if (publicUri != null) "「文件管理 → 下载」里的 ${apk.name}"
        else apk.absolutePath
        toast(activity, "系统安装器没能打开。安装包已保存到 $where，请用文件管理手动打开安装")
    }

    /**
     * 依次尝试三种调起方式，任一成功即返回 true：
     * 1. ACTION_VIEW + content://（现代安装器，绝大多数设备走这条）
     * 2. ACTION_INSTALL_PACKAGE + content://（旧接口，部分 ROM 只认这个）
     * 3. 解析出具体处理者后显式指定组件（应对不接受隐式 intent 的定制安装器）
     */
    private fun launchInstaller(activity: Activity, uri: Uri, source: String): Boolean {
        grantRead(activity, uri)

        val view = Intent(Intent.ACTION_VIEW).apply {
            setDataAndType(uri, APK_MIME)
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            // 部分厂商安装器只读 clipData 取 URI（TCL 电视卫士 / TV+OS 常见）
            clipData = ClipData.newRawUri("APK", uri)
        }
        if (tryStart(activity, view, "$source/view")) return true

        val legacy = Intent(Intent.ACTION_INSTALL_PACKAGE).apply {
            setDataAndType(uri, APK_MIME)
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            putExtra(Intent.EXTRA_NOT_UNKNOWN_SOURCE, true)
            clipData = ClipData.newRawUri("APK", uri)
        }
        if (tryStart(activity, legacy, "$source/install_package")) return true

        val handlers = runCatching {
            activity.packageManager.queryIntentActivities(view, PackageManager.MATCH_DEFAULT_ONLY)
        }.getOrDefault(emptyList())
        for (ri in handlers) {
            val explicit = Intent(view).setClassName(ri.activityInfo.packageName, ri.activityInfo.name)
            if (tryStart(activity, explicit, "$source/${ri.activityInfo.packageName}")) return true
        }
        if (handlers.isEmpty()) android.util.Log.w(TAG, "$source: 没有解析到任何安装器")
        return false
    }

    private fun tryStart(activity: Activity, intent: Intent, tag: String): Boolean = try {
        activity.startActivity(intent)
        android.util.Log.i(TAG, "installer ok via $tag")
        true
    } catch (e: Exception) {
        // ActivityNotFound / SecurityException 都记下具体类型，装不上时看日志能直接定位
        android.util.Log.w(TAG, "installer failed via $tag: ${e.javaClass.simpleName}: ${e.message}")
        false
    }

    /** 把 content:// 的读权限授给能处理它的 Activity，外加已知安装器包名（包不存在时是空操作） */
    private fun grantRead(activity: Activity, uri: Uri) {
        val probe = Intent(Intent.ACTION_VIEW).apply { setDataAndType(uri, APK_MIME) }
        runCatching {
            activity.packageManager
                .queryIntentActivities(probe, PackageManager.MATCH_DEFAULT_ONLY)
                .forEach { ri ->
                    activity.grantUriPermission(
                        ri.activityInfo.packageName,
                        uri,
                        Intent.FLAG_GRANT_READ_URI_PERMISSION
                    )
                }
        }
        // 包可见性过滤可能把安装器挡在查询结果外（已配 <queries>，个别机型仍有额外过滤）
        runCatching {
            KNOWN_INSTALLERS.forEach { pkg ->
                activity.grantUriPermission(pkg, uri, Intent.FLAG_GRANT_READ_URI_PERMISSION)
            }
        }
    }

    /**
     * 复制安装包到系统「下载」目录，返回 MediaStore 的 content://；不支持或失败返回 null。
     * 只走 API 29+（免存储权限），鸿蒙 3/4、Android 10+ 都在这条线上。
     */
    private fun exportToDownloads(activity: Activity, apk: File): Uri? {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) return null
        return runCatching {
            val resolver = activity.contentResolver
            val values = ContentValues().apply {
                put(MediaStore.Downloads.DISPLAY_NAME, apk.name)
                put(MediaStore.Downloads.MIME_TYPE, APK_MIME)
                put(MediaStore.Downloads.RELATIVE_PATH, Environment.DIRECTORY_DOWNLOADS)
                put(MediaStore.Downloads.IS_PENDING, 1)
            }
            val uri = resolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, values)
            if (uri == null) {
                android.util.Log.w(TAG, "MediaStore insert returned null")
                return null
            }
            resolver.openOutputStream(uri)?.use { out ->
                apk.inputStream().use { it.copyTo(out) }
            } ?: run {
                android.util.Log.w(TAG, "openOutputStream null for $uri")
                return null
            }
            values.clear()
            values.put(MediaStore.Downloads.IS_PENDING, 0)
            resolver.update(uri, values, null, null)
            android.util.Log.i(TAG, "exported to downloads: $uri")
            uri
        }.onFailure { android.util.Log.w(TAG, "exportToDownloads failed", it) }.getOrNull()
    }

    /**
     * 安装前核对包名与签名，避免把下载到的东西（被劫持/下错文件）交给安装器。
     * 返回 null 表示通过，否则返回错误提示。
     */
    @Suppress("DEPRECATION")
    private fun verify(ctx: Context, apk: File): String? {
        val pm = ctx.packageManager
        val info = try {
            pm.getPackageArchiveInfo(apk.absolutePath, android.content.pm.PackageManager.GET_SIGNATURES)
        } catch (e: Exception) {
            null
        } ?: return "安装包已损坏，请重新下载"
        if (info.packageName != ctx.packageName) {
            return "下载到的不是小黑TV（包名 ${info.packageName}），已阻止安装"
        }
        val self = try {
            pm.getPackageInfo(ctx.packageName, android.content.pm.PackageManager.GET_SIGNATURES)
        } catch (e: Exception) {
            null
        } ?: return "无法读取本机签名"
        val a = info.signatures?.map { it.toCharsString() }?.toSet().orEmpty()
        val b = self.signatures?.map { it.toCharsString() }?.toSet().orEmpty()
        if (a.isEmpty() || b.isEmpty() || a.none { b.contains(it) }) {
            return "安装包签名与当前版本不一致，已阻止安装"
        }
        return null
    }

    private fun toast(ctx: Context, msg: String) = runCatching {
        Toast.makeText(ctx, msg, Toast.LENGTH_LONG).show()
    }
}
