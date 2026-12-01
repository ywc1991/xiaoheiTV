package com.xiaohei.tv

import android.app.Application
import android.content.Context
import androidx.multidex.MultiDex
import com.bumptech.glide.Glide
import com.bumptech.glide.MemoryCategory

class App : Application() {

    override fun attachBaseContext(base: Context) {
        super.attachBaseContext(base)

        // 崩溃捕获必须赶在 MultiDex / 类初始化之前装好：
        // Android 4.3 上最危险的阶段恰恰就是这段，晚装就什么都抓不到。
        CrashGuard.install(base)

        // 5.0+ 原生 multidex 会自己跳过；4.x 必须在这里装第二段 dex。
        MultiDex.install(this)
    }

    override fun onCreate() {
        super.onCreate()

        // 堆小的机器把图片内存缓存压到最低档：台标/封面都是小图，
        // 从磁盘重新解码最多一次轻微卡顿，而缓存撑爆堆是一次闪退。
        // 阈值取 256MB：老电视常见 128/160/192，主流新机通常 256 以上。
        val heapMb = Runtime.getRuntime().maxMemory() / (1024L * 1024L)
        if (heapMb <= 256L) {
            runCatching { Glide.get(this).setMemoryCategory(MemoryCategory.LOW) }
        }

        // 上次如果闪退过，直接把堆栈显示出来，用户拍照即可反馈。
        // 未授权时不弹：此时用户连主界面都没进去过，先让他完成授权，
        // 否则冷启动会先蹦一页堆栈、再蹦授权页，顺序很乱。
        if (LicenseGate.isGranted(this)) {
            CrashGuard.showPendingReport(this)
        }
    }

    /**
     * 进程级内存让步。Activity 那边只收「预播槽」——保住正在播的画面；
     * 这里再补一刀图片缓存：台标/海报缓存是纯加分项，系统内存吃紧时
     * 先丢它，比让 ART 在某个随机线程上抛 OutOfMemoryError 划算得多
     * （现场崩过两次，都是在解码/加载线程上 OOM 的）。
     * 清掉的都是弱引用可达的位图，下次需要时会从磁盘缓存重新解码，最多一次轻微卡顿。
     */
    override fun onTrimMemory(level: Int) {
        super.onTrimMemory(level)
        // TRIM_MEMORY_RUNNING_LOW = 10 起就该动手，等到 COMPLETE 已经来不及
        if (level >= 10) {
            runCatching { Glide.get(this).clearMemory() }
        }
    }

    override fun onLowMemory() {
        super.onLowMemory()
        runCatching { Glide.get(this).clearMemory() }
    }
}
