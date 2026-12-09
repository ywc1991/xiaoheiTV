package com.xiaohei.tv

import android.content.Context
import android.os.Build
import java.io.File

/**
 * 鸿蒙（HarmonyOS）识别与兼容开关。
 *
 * **设计原则：只做加法，不做替换。**
 *  - 识别不出来 → 所有开关保持 false，走的还是原来那条代码路径，
 *    任何安卓设备（包括华为 EMUI 安卓机、小米/创维/TCL 电视）行为零变化；
 *  - 只有确认跑在鸿蒙上，才额外打开对应的兼容项。
 *
 * 为什么单独一个类、而不并进 [DeviceProfile]：
 * DeviceProfile 判的是「这台机器能不能多开解码」，一改档位就会波及所有设备；
 * 鸿蒙要处理的是另一类差异（包可见性、自研 MediaCodec 的异步队列实现），
 * 混在一起会让老设备的既有行为变得不可预测。
 *
 * 鸿蒙各版本的 AOSP 基线：2.x≈Android 10、3.x≈11、4.x≈12。
 * 也就是说鸿蒙会命中 Android 11+ 的包可见性过滤、Android 12 的组件导出校验等新规则。
 *
 * 识别顺序按「成本从低到高」排，非华为设备第 1 步就结束，不做任何多余反射。
 */
object HarmonyCompat {

    /** 鸿蒙版本号可能落在这几个系统属性里，按可信度排序 */
    private val VERSION_KEYS = listOf(
        "ro.build.version.harmony",
        "hw_sc.build.platform.version",
        "ro.build.harmony.version",
        "persist.sys.harmony.version"
    )

    /** 识别结果。version 为空表示「确认是鸿蒙但没读到版本号」。 */
    data class Detect(val harmony: Boolean, val version: String)

    /**
     * 纯函数：给一组系统属性 + 构建描述字符串 + 厂商品牌标识，判断是不是鸿蒙。
     * 抽出来是为了能在 JVM 单测里钉死——真机上读属性的反射在 CI 里跑不起来。
     *
     * @param osBrand 华为 BuildEx.getOsBrand() 的返回值（"harmony" / "Android"），拿不到传空串
     */
    fun detect(props: Map<String, String>, buildMarks: String, osBrand: String = ""): Detect {
        // 最可靠的一路：华为在鸿蒙 2+ 提供了 com.huawei.system.BuildEx#getOsBrand，
        // 真鸿蒙返回 "harmony"，EMUI 安卓机返回 "Android"。
        if (osBrand.contains("harmony", true)) return Detect(true, propsVersion(props))
        for (k in VERSION_KEYS) {
            val v = props[k]?.trim().orEmpty()
            // 少数 ROM 会把属性填成 "unknown"/"0"，当没读到处理
            if (v.isNotEmpty() && v != "unknown" && v != "0") return Detect(true, v)
        }
        // 有的机型不写 harmony 属性，只在 Build.DISPLAY / RELEASE 里带 "HarmonyOS"
        val marks = buildMarks.lowercase()
        if (marks.contains("harmony") || marks.contains("hmos")) return Detect(true, "")
        return Detect(false, "")
    }

    /** 只取版本号，不重复判定 */
    private fun propsVersion(props: Map<String, String>): String {
        for (k in VERSION_KEYS) {
            val v = props[k]?.trim().orEmpty()
            if (v.isNotEmpty() && v != "unknown" && v != "0") return v
        }
        return ""
    }

    /**
     * 华为官方的鸿蒙品牌位：com.huawei.system.BuildEx#getOsBrand()。
     * 非公开 SDK，但鸿蒙各版本都带着；非华为设备上这里抛 ClassNotFound 直接返回空串。
     */
    private fun readOsBrand(): String = runCatching {
        val clz = Class.forName("com.huawei.system.BuildEx")
        val m = clz.getMethod("getOsBrand")
        val v = runCatching { m.invoke(null) }.getOrNull()
            ?: runCatching { m.invoke(clz.getDeclaredConstructor().newInstance()) }.getOrNull()
        (v as? String).orEmpty()
    }.getOrDefault("")

    /** 读系统属性的反射句柄；读不到就是 null（Android 9+ 有隐藏 API 限制） */
    private val systemProperties: java.lang.reflect.Method? by lazy {
        runCatching {
            Class.forName("android.os.SystemProperties").getMethod("get", String::class.java)
        }.getOrNull()
    }

    private fun readProps(): Map<String, String> {
        val m = systemProperties ?: return emptyMap()
        val out = HashMap<String, String>(VERSION_KEYS.size)
        for (k in VERSION_KEYS) {
            runCatching { m.invoke(null, k) as? String }
                .getOrNull()?.takeIf { it.isNotBlank() }
                ?.let { out[k] = it }
        }
        return out
    }

    private val buildMarksText: String by lazy {
        listOf(Build.DISPLAY, Build.VERSION.RELEASE, Build.VERSION.INCREMENTAL, Build.ID, Build.HOST)
            .joinToString(" ")
    }

    /** 鸿蒙只跑在华为 / 荣耀硬件上，别的品牌没必要再往下查属性 */
    private val isHuaweiFamily: Boolean by lazy {
        val s = (Build.MANUFACTURER.orEmpty() + " " + Build.BRAND.orEmpty()).lowercase()
        s.contains("huawei") || s.contains("honor") || s.contains("华为") || s.contains("荣耀")
    }

    @Volatile
    private var cached: Detect? = null

    private fun compute(): Detect {
        val brand = readOsBrand()
        if (brand.contains("harmony", true)) return Detect(true, propsVersion(readProps()))
        val marks = buildMarksText.lowercase()
        if (marks.contains("harmony") || marks.contains("hmos")) return Detect(true, propsVersion(readProps()))
        if (!isHuaweiFamily) return Detect(false, "")
        return detect(readProps(), marks, brand)
    }

    val info: Detect
        get() = cached ?: compute().also { cached = it }

    val isHarmony: Boolean get() = info.harmony

    /** 鸿蒙版本号（如 "4.0.0"），非鸿蒙或未读到则为空串 */
    val version: String get() = info.version

    /**
     * 是否对本机强制「同步解码队列」。
     *
     * 只在鸿蒙上为 true：华为自研的 MediaCodec 在异步队列模式下，切台时
     * 两个解码器交接 Surface 偶发 CodecException / 回调线程异常；同步队列慢一点但稳得多。
     * 安卓设备（含 EMUI）恒为 false —— 它们仍由 DeviceProfile 的保守档决定，
     * 既有行为一个字节都不变。
     */
    val needsSyncCodec: Boolean get() = isHarmony

    /** 写日志用的一行摘要 */
    fun summary(): String = if (isHarmony) {
        "harmony=${version.ifEmpty { "?" }} syncCodec=$needsSyncCodec"
    } else {
        "harmony=no"
    }

    // ==================== 卓易通（纯血鸿蒙的安卓容器） ====================

    /**
     * 卓易通的安装器包名。它能识别"从卓易通应用商店装进来的"应用；
     * 走「文件互传 / 文件管理 → 用卓易通打开」侧载的包安装器可能是系统包，
     * 所以不能只看这一条，必须配合 cgroup。
     */
    private val ZHUOYI_INSTALLERS = listOf(
        "com.zhuoyi.appstore.lite", // 华为应用市场的卓易通鸿蒙版
        "com.zhuoyi.appstore",      // 部分版本
        "com.droi.tong",            // 卓易通企业版
        "com.droi.sys"              // 容器内的包管理/安装服务
    )

    /** iSulad 是卓易通底层的容器引擎，cgroup 里会带这些字样 */
    private val ZHUOYI_CGROUP_MARKS = listOf("isulad", "zhuoyi", "droi")

    /** 容器偶尔会把宿主特征透传到属性里，作为兜底证据 */
    private val ZHUOYI_PROP_KEYS = listOf(
        "ro.build.characteristics",
        "hw_sc.build.os.name",
        "ro.hardware.harmony",
        "persist.sys.droi.version"
    )

    /**
     * 纯函数：给安装器包名 + /proc/self/cgroup 内容 + 系统属性，判断是否跑在卓易通容器里。
     * 抽出来是为了能在 JVM 单测里钉死，真机上读 cgroup / 隐藏 API 在 CI 里跑不起来。
     *
     * 三条证据任意命中即判 true；全部读不到（权限限制）时保守返回 false，
     * 走的还是原来的安卓/鸿蒙路径，不会因为识别失败而让普通设备行为变化。
     */
    fun detectZhuoyi(
        installer: String?,
        cgroupText: String,
        props: Map<String, String>
    ): Boolean {
        if (!installer.isNullOrBlank() &&
            ZHUOYI_INSTALLERS.any { installer.equals(it, ignoreCase = true) }
        ) return true

        val cg = cgroupText.lowercase()
        if (ZHUOYI_CGROUP_MARKS.any { cg.contains(it) }) return true

        for (k in ZHUOYI_PROP_KEYS) {
            val v = props[k]?.lowercase().orEmpty()
            if (v.contains("droi") || v.contains("zhuoyi") || v.contains("harmony")) return true
        }
        return false
    }

    @Volatile
    private var zhuoyiCached: Boolean? = null

    /** 是否在卓易通容器里。结果缓存，识别失败一律按 false 处理。 */
    fun isZhuoyiContainer(context: Context): Boolean {
        zhuoyiCached?.let { return it }
        val result = runCatching {
            val app = context.applicationContext
            val installer = runCatching {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                    app.packageManager.getInstallSourceInfo(app.packageName).installingPackageName
                } else {
                    @Suppress("DEPRECATION")
                    app.packageManager.getInstallerPackageName(app.packageName)
                }
            }.getOrNull()
            // 容器内能看到卓易通自身的包（manifest 的 <queries> 已声明可见性），
            // 这是侧载安装包最稳的一条辅助证据；读不到就跳过，不影响主判定。
            val containerAppVisible = ZHUOYI_INSTALLERS.any { pkg ->
                runCatching { app.packageManager.getPackageInfo(pkg, 0) }.isSuccess
            }
            if (containerAppVisible) return@runCatching true

            val cgroup = runCatching {
                File("/proc/self/cgroup").bufferedReader().use { it.readText() }
            }.getOrDefault("")
            val props = HashMap<String, String>(ZHUOYI_PROP_KEYS.size)
            systemProperties?.let { get ->
                for (k in ZHUOYI_PROP_KEYS) {
                    runCatching { get.invoke(null, k) as? String }
                        .getOrNull()?.takeIf { it.isNotBlank() }?.let { props[k] = it }
                }
            }
            detectZhuoyi(installer, cgroup, props)
        }.getOrDefault(false)
        zhuoyiCached = result
        return result
    }

    /**
     * 卓易通里 MediaCodec 能力残缺（Android 16 容器 + 无厂商 HAL），
     * 硬解很难稳定处理 mp2 / ac3 这类冷门编码。
     * 这里只打开"FFmpeg 音频软解优先"，不动视频路径，也不动其它任何设备。
     */
    fun preferSoftAudio(context: Context): Boolean = isZhuoyiContainer(context)
}
