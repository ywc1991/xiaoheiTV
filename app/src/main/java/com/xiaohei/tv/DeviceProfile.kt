package com.xiaohei.tv

import android.app.ActivityManager
import android.content.Context
import android.os.Build

/**
 * 设备画像：把「这台电视到底撑不撑得住多路解码」变成可判定、可导出、可单测的事实。
 *
 * 背景：TCL 75T6（TV+OS 4.0 / Android 8.0 / 2GB / A73×2+A53×2）换台闪退。
 * v2.6.0 的低内存判断是 `isLowRamDevice || memoryClass <= 64`：
 * 2GB 的电视 isLowRamDevice=false、memoryClass 通常 128~192，**两条都不命中**，
 * 于是它照样开满 2 个预播槽 + 主播放器 = 3 路解码，等于没做保护。
 *
 * 真正决定能不能多开的是：Android 版本（老固件 MediaCodec 异步回调实现有缺陷）、
 * 物理内存总量、单进程堆上限、硬件视频解码器数量。这里把这些都采出来，
 * 命中任意一条就进「保守档」：只开 1 个预播槽（最多 2 路解码），并关闭异步解码队列。
 *
 * 判定逻辑刻意抽成不依赖 Android 类型的纯函数 [classify]，方便 JVM 单元测试覆盖具体机型。
 */
object DeviceProfile {

    private const val PREF = "xiaohei_profile"
    private const val KEY_FORCE = "force"

    /**
     * 国产电视 / 盒子 / 投影仪里 MediaCodec 实现问题较多的老固件品牌。
     * 只是「进保守档」的加速条件，真正的兜底仍是 RAM / 堆 / 硬解路数这些硬件事实——
     * 即使某台设备品牌不在这个表里，硬件参数不达标照样进保守档。
     * 注意：这里只针对 SDK<=27 的老机器，新机器有 SDK 门槛保护，不会因为品牌被误伤。
     */
    private val LEGACY_TV_BRANDS = listOf(
        "TCL", "Hisense", "Skyworth", "Changhong", "Konka", "Sharp",
        "Xiaomi", "MiTV", "Redmi", "Dangbei", "Xgimi", "JMGO",
        "Letv", "LeTV", "Sony", "Philips", "Panasonic", "Toshiba",
        "Formovie", "Wemax", "Mijia", "Haier", "Hisilicon", "Amlogic", "Rockchip"
    )

    enum class Tier { STANDARD, CONSERVATIVE }

    /** 采集到的事实。全部是基础类型，[classify] 可在 JVM 单测里直接构造。 */
    data class Facts(
        val manufacturer: String = "",
        val model: String = "",
        val release: String = "",
        val sdk: Int = 0,
        val totalMemMb: Long = 0L,
        val memoryClassMb: Int = 0,
        val lowRam: Boolean = false,
        val hardwareVideoDecoders: Int = 0,
        /** Java 堆上限（Runtime.maxMemory）。OOM 的直接天花板，比 memoryClass 更贴近真实约束 */
        val heapLimitMb: Long = 0L
    )

    /** 判定结果：档位 + 命中原因（写进日志与崩溃报告，方便别人家的电视回传） */
    data class Verdict(val tier: Tier, val reason: String)

    /**
     * 保守档判定。任一条件成立即保守——宁可少一路预播，也不要在老电视上闪退。
     * 预播只是「加分项」，少一路最多损失连续切第 3 个台时的秒切，用户可手动恢复标准档。
     */
    fun classify(f: Facts): Verdict {
        val reasons = ArrayList<String>(5)
        if (f.lowRam) reasons += "lowRam"
        // Android 4.1~4.3（API 16~18）：这一代 MediaCodec 是 OMX IL 的老实现，缓冲
        // 和取帧行为都没法按现代机器假设，且 RAM/硬解路数在这种机器上也探测不全
        // （isLowRamDevice 要 19、MediaCodecList 要 21）。索性一律保守档：少一路预播
        // 换稳定，用户几乎感知不到。sdk=0 表示采集失败，不算命中。
        if (f.sdk in 1..18) reasons += "API${f.sdk}(<=4.3)"
        // API 26/27（Android 8.0/8.1）厂商固件的 MediaCodec 异步队列实现最容易出现
        // CodecException / 回调线程崩溃；同步队列更慢一点但稳得多。
        if (f.sdk in 21..27) reasons += "API${f.sdk}(<=8.1)"
        if (f.totalMemMb in 1..2560) reasons += "RAM${f.totalMemMb}MB(<=2.5G)"
        if (f.memoryClassMb in 1..160) reasons += "memClass${f.memoryClassMb}(<=160)"
        // 堆上限才是 OOM 的真实天花板：不少 2GB 电视的 memoryClass 看着有 192，
        // 但 Runtime.maxMemory 只有 128~160MB，多开一路预播就是拿闪退换秒切。
        if (f.heapLimitMb in 1..160) reasons += "堆${f.heapLimitMb}MB(<=160)"
        if (f.hardwareVideoDecoders in 1..2) reasons += "硬解${f.hardwareVideoDecoders}路(<=2)"
        // 已知老固件品牌 / 系统：这些厂商的旧系统 MediaCodec 实现坑多，即便 RAM、
        // 堆、硬解路数看起来够，也进保守档。严格带 SDK<=27（Android 8.1）门槛，
        // 新固件（9.0+）一律不因品牌被误降档——已由单测钉死。
        val legacyBrand = LEGACY_TV_BRANDS.any {
            f.manufacturer.contains(it, true) || f.model.contains(it, true)
        }
        val legacyRom = f.release.contains("TV+OS", true) || f.release.contains("Android 6", true) ||
            f.release.contains("Android 7", true) || f.release.contains("Android 8", true)
        if ((legacyBrand || legacyRom || f.model.contains("75T6", true)) && f.sdk in 21..27) {
            reasons += "老电视固件"
        }
        return if (reasons.isEmpty()) Verdict(Tier.STANDARD, "资源充足")
        else Verdict(Tier.CONSERVATIVE, reasons.joinToString("+"))
    }

    @Volatile
    private var cached: Pair<Facts, Verdict>? = null

    private fun factsOf(c: Context): Facts = cached?.first ?: read(c).also { f ->
        cached = f to classify(f)
    }

    fun facts(c: Context): Facts = factsOf(c)

    fun verdict(c: Context): Verdict {
        // 强制档位只用于诊断/验证：让新设备也能真实跑一遍老电视的代码路径。
        // 例如 `--es action profile --es force conservative`，重启 App 生效。
        return when (forced(c)) {
            0 -> Verdict(Tier.STANDARD, "手动强制标准")
            1 -> Verdict(Tier.CONSERVATIVE, "手动强制保守")
            else -> cached?.second ?: classify(factsOf(c))
        }
    }

    /** -1 跟随自动判定 / 0 强制标准 / 1 强制保守 */
    fun forced(c: Context): Int =
        c.getSharedPreferences(PREF, Context.MODE_PRIVATE).getInt(KEY_FORCE, -1)

    fun setForced(c: Context, mode: Int) =
        // 诊断场景常常「发完广播立刻 force-stop」，apply() 异步写盘可能丢；
        // 用同步 commit 保证设置真正生效。
        c.getSharedPreferences(PREF, Context.MODE_PRIVATE).edit()
            .putInt(KEY_FORCE, mode.coerceIn(-1, 1)).commit()

    fun tier(c: Context): Tier = verdict(c).tier

    fun isConservative(c: Context): Boolean = tier(c) == Tier.CONSERVATIVE

    private fun read(c: Context): Facts = runCatching {
        val am = c.getSystemService(Context.ACTIVITY_SERVICE) as? ActivityManager
        var totalMb = 0L
        var memClass = 0
        var lowRam = false
        if (am != null) {
            val mi = ActivityManager.MemoryInfo()
            runCatching { am.getMemoryInfo(mi); totalMb = mi.totalMem / (1024L * 1024L) }
            runCatching { memClass = am.memoryClass }
            // isLowRamDevice 是 API 19 才有的方法。Android 4.3 (API 18) 上 Dalvik 在
            // 类验证阶段解析方法引用就会失败，此时 runCatching 也接不住（VerifyError
            // 发生在方法执行之前），所以必须先判版本再调用。
            if (Build.VERSION.SDK_INT >= 19) {
                runCatching { lowRam = am.isLowRamDevice }
            }
        }
        Facts(
            manufacturer = Build.MANUFACTURER.orEmpty(),
            model = Build.MODEL.orEmpty(),
            release = Build.VERSION.RELEASE.orEmpty(),
            sdk = Build.VERSION.SDK_INT,
            totalMemMb = totalMb,
            memoryClassMb = memClass,
            lowRam = lowRam,
            hardwareVideoDecoders = hardwareVideoDecoderCount(),
            // 堆上限读一次即可：largeHeap 声明后它才是「真实可用上限」，
            // 比 memoryClass（申请额）更能解释 OOM 为什么发生
            heapLimitMb = runCatching { Runtime.getRuntime().maxMemory() / (1024L * 1024L) }
                .getOrDefault(0L)
        )
    }.getOrElse {
        Facts(sdk = Build.VERSION.SDK_INT, release = Build.VERSION.RELEASE.orEmpty())
    }

    /**
     * 只枚举不实例化，开销可忽略；软解（google/swiftshader）不算硬件解码器。
     *
     * 关键：MediaCodecList 是 API 21 才有的类。Android 4.4 (API 19) 上即使整段包在
     * runCatching 里也没用——Dalvik 在**类验证/链接**阶段解析方法体里的类引用时就会
     * 抛 VerifyError/NoClassDefFoundError，那一步发生在方法执行之前，try 根本接不到。
     * 因为 DeviceProfile 在 Application.onCreate 的 CrashGuard 日志里就会被调用，
     * 4.4 上一次引用就直接启动崩溃。所以这里改成反射 + 显式版本判断：
     *  - 4.4 上 SDK_INT < 21 直接返回 0，连类都不会去加载；
     *  - 5.0+ 用反射取类，行为与原来一致（拿不到就当 0 路，走保守档更稳）。
     */
    private fun hardwareVideoDecoderCount(): Int {
        if (Build.VERSION.SDK_INT < 21) return 0
        return runCatching {
            val cls = Class.forName("android.media.MediaCodecList")
            val ctor = cls.getConstructor(Int::class.javaPrimitiveType)
            val list = ctor.newInstance(0) // MediaCodecList.REGULAR_CODECS = 0
            val infos = cls.getMethod("getCodecInfos").invoke(list) as? Array<*>
                ?: return 0
            infos.count { info ->
                info != null && countAsHardwareDecoder(info)
            }
        }.getOrDefault(0)
    }

    /** 用反射逐个判断 codecInfo，避免在本类方法体里出现 MediaCodecInfo 的类型引用 */
    private fun countAsHardwareDecoder(info: Any): Boolean {
        val isEncoder: Boolean = try {
            (info.javaClass.getMethod("isEncoder").invoke(info) as? Boolean) ?: true
        } catch (t: Throwable) {
            true
        }
        if (isEncoder) return false
        val types: Array<*> = try {
            (info.javaClass.getMethod("getSupportedTypes").invoke(info) as? Array<*>)
                ?: arrayOfNulls<Any>(0)
        } catch (t: Throwable) {
            arrayOfNulls<Any>(0)
        }
        val hasVideo = types.any { (it as? String)?.startsWith("video/", true) == true }
        if (!hasVideo) return false
        val name: String = try {
            (info.javaClass.getMethod("getName").invoke(info) as? String).orEmpty()
        } catch (t: Throwable) {
            ""
        }
        return !name.contains("google", true) &&
            !name.contains("swiftshader", true) &&
            !name.contains("software", true)
    }

    /** 一行摘要：启动日志、关于页、崩溃报告、后台广播共用 */
    fun summary(c: Context): String {
        val f = factsOf(c)
        val v = verdict(c)
        return buildString {
            append(f.manufacturer).append(' ').append(f.model)
            append(" / Android ").append(f.release).append(" (API ").append(f.sdk).append(')')
            append(" / RAM ").append(f.totalMemMb).append("MB")
            append(" / memClass ").append(f.memoryClassMb)
            append(" / 堆 ").append(f.heapLimitMb).append("MB")
            append(" / lowRam=").append(f.lowRam)
            append(" / 硬解 ").append(f.hardwareVideoDecoders).append(" 路")
            append(" / ").append(if (v.tier == Tier.CONSERVATIVE) "保守档" else "标准档")
            append(" (").append(v.reason).append(')')
        }
    }
}
