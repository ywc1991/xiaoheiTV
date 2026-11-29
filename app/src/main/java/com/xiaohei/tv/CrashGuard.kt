package com.xiaohei.tv

import android.content.Context
import android.util.Log
import java.io.File
import java.io.PrintWriter
import java.io.StringWriter
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * 稳定性守护：给「别人家的电视」用的兜底。
 *
 * 别厂盒子/老电视的解码器实例数、内存、MediaCodec 实现差异很大，
 * 同一份代码在小米电视上稳如泰山，在廉价盒子上换台就可能直接崩。
 * 现场日志又拿不到，所以做三件事：
 *
 *  1. 全局未捕获异常落盘：机型、系统、版本、最近频道、完整堆栈写到应用私有目录，
 *     下次可用后台广播导出（BenchReceiver action=crash），不上传任何数据。
 *  2. 反复崩溃自动降级：10 分钟内崩 2 次就把「双槽预播」降成单槽，再崩就干脆关掉预播，
 *     回到一台一个播放器的最稳路径。正常设备完全不受影响，切台速度也不变。
 *  3. 按设备画像（Android 版本 / 物理内存 / 堆上限 / 硬解码器数）启动即收敛预播槽数量，
 *     别等它崩了才降级；TCL 75T6 这类 Android 8 + 2GB 老电视默认只开 1 槽。
 *
 * 这是兜底而不是修复：真正的原因仍要靠导出的堆栈定位。
 */
object CrashGuard {

    private const val TAG = "XiaoHeiTV"
    private const val PREF = "xiaohei_stability"
    private const val KEY_LEVEL = "level"
    private const val KEY_COUNT = "count"
    private const val KEY_LAST = "lastAt"
    private const val KEY_MANUAL = "manual"
    private const val KEY_DECODER_FAIL = "decoderFail"
    /** 已经展示过的崩溃文件时间，避免每次启动都弹报告 */
    private const val KEY_SEEN = "seenAt"
    private const val WINDOW_MS = 10 * 60 * 1000L
    private const val CRASHES_PER_STEP = 2
    private const val MAX_LEVEL = 2
    private const val MAX_FILES = 3

    /**
     * 标准档预播槽数。原为 3（覆盖 ZapPredict 三个候选），但真机实测第 3 槽常空转：
     * 3 路预播 + 1 路主播 = 4 个解码器同时在线，MTK 硬解服务持续报 dequeue 失败
     * （12 秒 1205 次），白占硬解实例与带宽。回退到 2 槽（下一台 + 回切台这两个
     * 最高频候选仍命中），实测依据见 2026-11-24 优化对比。只影响标准档；保守档锁 1 槽不变。
     */
    private const val STANDARD_SLOTS = 2

    /** 崩溃时写进报告：知道是在切哪个台、走到哪一步挂的 */
    @Volatile var lastChannel: String = "-"
    @Volatile var lastPhase: String = "-"

    private var previousHandler: Thread.UncaughtExceptionHandler? = null
    private var installed = false
    private val fmt = SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.CHINA)

    private fun prefs(c: Context) = c.getSharedPreferences(PREF, Context.MODE_PRIVATE)

    fun install(app: Context) {
        if (installed) return
        installed = true
        val previous = Thread.getDefaultUncaughtExceptionHandler()
        previousHandler = previous
        Thread.setDefaultUncaughtExceptionHandler { thread, error ->
            // 写盘失败也不能掩盖原始崩溃；最后一定交回系统默认处理（保持正常闪退行为）
            runCatching { record(app, thread, error) }
            previous?.uncaughtException(thread, error)
        }
        // 捕获器会被提前到 Application.attachBaseContext 安装，那一刻
        // getApplicationContext() 还是 null，必须直接用传入的 base Context。
        val c = app.applicationContext ?: app
        Log.i(TAG, "stability level=${level(c)} slots=${slotCount(c)} ${deviceInfo(c)}")
    }

    private fun record(app: Context, thread: Thread, error: Throwable) {
        // 生成堆栈本身就分配不少内存；崩溃原因如果是 OOM，这一步很可能再抛一次。
        // 兜住它，让后面的「降级 + 落盘」还有机会执行——否则就是「崩了但没降级」。
        val stack = runCatching {
            val sw = StringWriter()
            error.printStackTrace(PrintWriter(sw))
            sw.toString()
        }.getOrDefault("(堆栈生成失败，可能是内存不足)")

        val p = prefs(app)
        val now = System.currentTimeMillis()
        val withinWindow = now - p.getLong(KEY_LAST, 0L) <= WINDOW_MS
        var count = (if (withinWindow) p.getInt(KEY_COUNT, 0) else 0) + 1
        var lv = p.getInt(KEY_LEVEL, 0).coerceIn(0, MAX_LEVEL)
        // 内存打满和「偶发解码失败」不是一回事：堆一旦被撑到上限，同一条路径下次还会崩，
        // 而且任何线程都可能先炸（现场两次分别是字幕线程和落盘线程）。所以 OOM 一次
        // 就直接降一级，不等凑满两次——少一路预播的代价远小于再崩一次。
        if (error is OutOfMemoryError && lv < MAX_LEVEL) {
            lv++
            count = 0
            Log.e(TAG, "OutOfMemoryError，立即降级到 level=$lv（预播槽 ${if (lv >= 2) 0 else 1}）")
        } else if (count >= CRASHES_PER_STEP && lv < MAX_LEVEL) {
            lv++
            count = 0
            Log.e(TAG, "stability 连续崩溃，自动降级到 level=$lv（预播槽 ${if (lv >= 2) 0 else 1}）")
        }
        // 崩溃路径必须同步落盘，apply() 是异步的，进程马上就没了。
        // OOM 状态下这一步也可能分配失败，降级信息写不进去就等于没降级，所以单独兜一层。
        runCatching {
            p.edit()
                .putInt(KEY_COUNT, count)
                .putLong(KEY_LAST, now)
                .putInt(KEY_LEVEL, lv)
                .commit()
        }

        val text = runCatching {
            buildString {
                append("time=").append(fmt.format(Date(now))).append('\n')
                append("device=").append(DeviceProfile.summary(app)).append('\n')
                append("slots=").append(slotCount(app)).append('\n')
                // OOM 类崩溃最需要知道「崩之前堆已经用掉多少」。堆上限、build 分支、
                // 以及是不是老机器，光看堆栈判断不出来，这一行补上就不用再猜。
                val rt = Runtime.getRuntime()
                append("heap=")
                    .append((rt.totalMemory() - rt.freeMemory()) / (1024 * 1024)).append("MB used / ")
                    .append(rt.maxMemory() / (1024 * 1024)).append("MB max")
                    .append('\n')
                append("thread=").append(thread.name).append('\n')
                append("channel=").append(lastChannel).append('\n')
                append("phase=").append(lastPhase).append('\n')
                append("level=").append(lv).append(" crashInWindow=").append(count).append('\n')
                append('\n').append(stack.take(60_000))
            }
        }.getOrNull()

        if (text != null) runCatching {
            val dir = File(app.filesDir, "crashes")
            if (!dir.exists()) dir.mkdirs()
            File(dir, "crash-${now}.txt").writeText(text)
            val files = dir.listFiles()?.sortedBy { it.name } ?: emptyList()
            if (files.size > MAX_FILES) {
                files.take(files.size - MAX_FILES).forEach { it.delete() }
            }
        }
        Log.e(TAG, "CRASH ${error.javaClass.name}: ${error.message}\n${stack.lineSequence().take(8).joinToString("\n")}")
    }

    /** 自动降级等级：0 正常 / 1 单槽 / 2 无预播 */
    fun level(c: Context): Int = prefs(c).getInt(KEY_LEVEL, 0).coerceIn(0, MAX_LEVEL)

    /** 手动指定等级，-1 表示跟随自动值（用于「关于」里恢复正常模式） */
    fun manual(c: Context): Int = prefs(c).getInt(KEY_MANUAL, -1)

    fun setManual(c: Context, value: Int) =
        prefs(c).edit().putInt(KEY_MANUAL, value).apply()

    fun reset(c: Context) =
        prefs(c).edit()
            .putInt(KEY_LEVEL, 0)
            .putInt(KEY_COUNT, 0)
            .putInt(KEY_DECODER_FAIL, 0)
            .putInt(KEY_MANUAL, -1)
            .apply()

    fun crashCount(c: Context): Int = prefs(c).getInt(KEY_COUNT, 0)

    /** 已保存的崩溃报告份数 */
    fun crashFiles(c: Context): Int = runCatching {
        File(c.filesDir, "crashes").listFiles()?.size ?: 0
    }.getOrDefault(0)

    /** 最近一次崩溃的时间戳；0 表示从来没有 */
    fun lastCrashAt(c: Context): Long = runCatching { newest(c)?.lastModified() ?: 0L }.getOrDefault(0L)

    /**
     * 本次启动要创建几个预播槽。
     *
     * 手动 level=0 是「强制标准」，忽略设备画像；其余情况按档位收敛：
     * 保守档（Android 8.1 及以下 / ≤2.5GB / 硬解 ≤2 路，例如 TCL 75T6）最多 1 槽，
     * 这样同时最多 2 路解码，不再出现 3 个解码器抢实例的换台闪退。
     *
     * 标准档回到 2 槽（见 [STANDARD_SLOTS]）：3 槽虽覆盖 ZapPredict 全部三个候选，
     * 但真机实测第 3 槽常空转、白占一路硬解，"下下台"那点秒切收益抵不过持续的资源浪费。
     * 2 槽保留「下一台 + 回切台」两个最高频候选，主流使用场景不受影响。
     * 保守档仍锁 1 槽，老盒子不受影响。
     */
    fun slotCount(c: Context): Int {
        val m = manual(c)
        val lv = if (m >= 0) m.coerceIn(0, MAX_LEVEL) else level(c)
        val base = when {
            lv >= 2 -> 0
            lv >= 1 -> 1
            else -> STANDARD_SLOTS
        }
        if (base == 0) return 0
        if (m == 0) return STANDARD_SLOTS // 用户在「关于」里主动恢复标准模式
        return if (DeviceProfile.isConservative(c)) minOf(base, 1) else base
    }

    /**
     * 解码器运行时失败（不是线路问题）是「这台机器撑不住」的强信号。
     * 累计 2 次就自动降一级，不等进程真的崩掉。
     */
    fun noteDecoderFailure(c: Context) {
        val p = prefs(c)
        val n = p.getInt(KEY_DECODER_FAIL, 0) + 1
        var lv = p.getInt(KEY_LEVEL, 0).coerceIn(0, MAX_LEVEL)
        var next = n
        if (n >= 2 && lv < MAX_LEVEL) {
            lv = if (lv >= 1) MAX_LEVEL else 1
            next = 0
            Log.w(TAG, "解码器连续失败，自动降级到 level=$lv（预播槽 ${if (lv >= 2) 0 else 1}）")
        }
        p.edit().putInt(KEY_DECODER_FAIL, next).putInt(KEY_LEVEL, lv).commit()
    }

    fun deviceInfo(c: Context): String = DeviceProfile.summary(c)

    /**
     * 老电视现场日志拿不到：崩溃后下次冷启动直接把堆栈摊在屏幕上，
     * 用户拍照即可反馈。只在「新崩溃」时弹一次，close 后不再重复。
     * 用 Handler 延后到主线程队列，等 Activity 都起来后再置顶，避免被启动页盖住。
     */
    fun showPendingReport(c: Context) {
        android.os.Handler(android.os.Looper.getMainLooper()).post {
            val f = newest(c) ?: return@post
            val p = prefs(c)
            if (f.lastModified() <= p.getLong(KEY_SEEN, 0L)) return@post
            p.edit().putLong(KEY_SEEN, f.lastModified()).commit()
            runCatching {
                c.startActivity(
                    android.content.Intent(c, CrashReportActivity::class.java)
                        .addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK)
                )
            }
        }
    }

    /** 最近一次崩溃的摘要，给「关于」页显示 */
    fun recentSummary(c: Context): String {
        val f = newest(c) ?: return ""
        val head = runCatching { f.readText().lineSequence().take(8).toList() }.getOrDefault(emptyList())
        val time = head.firstOrNull { it.startsWith("time=") }?.substringAfter('=') ?: f.name
        val err = head.firstOrNull { it.contains("Exception") || it.contains("Error") }
            ?.trim()?.take(90) ?: "未知异常"
        val ch = head.firstOrNull { it.startsWith("channel=") }?.substringAfter('=') ?: "-"
        return "$time · $err · 频道 $ch"
    }

    /** 最近一次崩溃的完整文本，给后台广播导出 */
    fun dump(c: Context): String {
        val f = newest(c) ?: return "暂无崩溃记录"
        return runCatching { f.readText() }.getOrDefault("崩溃记录读取失败")
    }

    private fun newest(c: Context): File? = runCatching {
        File(c.filesDir, "crashes").listFiles()?.maxByOrNull { it.lastModified() }
    }.getOrNull()

    fun noteChannel(name: String) {
        lastChannel = name
    }

    fun notePhase(phase: String) {
        lastPhase = phase
    }
}
