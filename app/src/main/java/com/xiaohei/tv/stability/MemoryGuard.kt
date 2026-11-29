package com.xiaohei.tv.stability

/**
 * 运行时内存闸门：把「等它 OOM 再降级」改成「在还来得及的时候就少开一路流」。
 *
 * 现场两次闪退都是 java.lang.OutOfMemoryError，堆撑满 192MB 后由**任意线程**先炸
 * （一次是字幕渲染线程，一次是 SharedPreferences 落盘线程）——也就是说等看到崩溃
 * 再去救已经晚了，必须在内存爬升阶段主动丢掉「可丢的部分」：
 *
 *  - 预播槽：最多两路额外解码 + 两份缓冲，是纯加分项，丢了只影响秒切。
 *  - 图片缓存（Glide）：台标/海报，丢了下次从磁盘重新解码。
 *
 * 闸门带滞回：超过 72% 关掉预播，掉回 62% 才恢复。否则贴着阈值反复开关，
 * 反而让每次切台都在「建流 / 拆流」之间抖动。
 */
object MemoryGuard {

    private const val MB = 1024L * 1024L

    /** 关闸阈值：堆用到 70% 就停预播 */
    private const val SHED_RATIO = 0.70f
    /** 恢复阈值：留 10 个百分点余量做滞回 */
    private const val RESUME_RATIO = 0.60f
    /** 绝对闸门：largeHeap 下上限可能是 512MB，不能等到 70% 才动作 */
    private const val SHED_ABS_MB = 160L
    private const val RESUME_ABS_MB = 140L

    @Volatile
    private var shedding = false

    fun usedMb(): Long {
        val rt = Runtime.getRuntime()
        return (rt.totalMemory() - rt.freeMemory()) / MB
    }

    fun maxMb(): Long = Runtime.getRuntime().maxMemory() / MB

    fun ratio(): Float {
        val max = maxMb()
        return if (max <= 0L) 0f else usedMb().toFloat() / max.toFloat()
    }

    /**
     * 是否应该停掉预播。带滞回，调用点可以每次换台都问一遍。
     * 返回 true 时调用方应当 cancelPrebuffer()，避免槽里的播放器继续吃解码器和带宽。
     */
    fun shedPreload(): Boolean {
        val used = usedMb()
        val r = ratio()
        if (!shedding) {
            if (r >= SHED_RATIO || used >= SHED_ABS_MB) shedding = true
        } else if (r <= RESUME_RATIO && used <= RESUME_ABS_MB) {
            shedding = false
        }
        return shedding
    }

    /** 供日志显示：堆 132/192MB（69%） */
    fun describe(): String = "堆 ${usedMb()}/${maxMb()}MB（${(ratio() * 100).toInt()}%）"
}
