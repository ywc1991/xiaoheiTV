package com.xiaohei.tv

import android.app.Activity
import android.app.AlertDialog
import android.content.Context
import android.graphics.Color
import android.graphics.Paint
import android.graphics.drawable.ColorDrawable
import android.content.Intent
import android.content.pm.ActivityInfo
import android.content.res.Configuration
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.util.Log
import android.view.GestureDetector
import android.view.Gravity
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.view.WindowManager
import android.widget.FrameLayout
import android.widget.ImageButton
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.TextView
import android.widget.Toast
import androidx.media3.common.AudioAttributes
import androidx.media3.common.C
import androidx.media3.common.MediaItem
import androidx.media3.common.MimeTypes
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.exoplayer.DefaultLoadControl
import androidx.media3.exoplayer.DefaultRenderersFactory
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.LoadControl
import androidx.media3.exoplayer.analytics.AnalyticsListener
import androidx.media3.exoplayer.source.DefaultMediaSourceFactory
import androidx.media3.exoplayer.upstream.DefaultLoadErrorHandlingPolicy
import androidx.recyclerview.widget.GridLayoutManager
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import com.bumptech.glide.Glide
import com.bumptech.glide.load.resource.bitmap.RoundedCorners
import com.bumptech.glide.request.RequestOptions
import com.xiaohei.tv.data.AudiobookCatalog
import com.xiaohei.tv.data.ChannelGroups
import com.xiaohei.tv.data.EpgEntry
import com.xiaohei.tv.data.EpgRepository
import com.xiaohei.tv.data.LineOrder
import com.xiaohei.tv.data.PodcastCatalog
import com.xiaohei.tv.data.PodcastDirStore
import com.xiaohei.tv.data.PodcastStore
import com.xiaohei.tv.data.PodcastTranscript
import com.xiaohei.tv.data.SourceStore
import com.xiaohei.tv.data.TranscriptCue
import com.xiaohei.tv.data.TranscriptStore
import com.xiaohei.tv.model.Channel
import com.xiaohei.tv.model.PodcastEpisode
import com.xiaohei.tv.model.PodcastShow
import com.xiaohei.tv.player.AdFilter
import com.xiaohei.tv.player.AdFilterDataSourceFactory
import com.xiaohei.tv.player.AdaptiveLoadControl
import com.xiaohei.tv.player.NetProbe
import com.xiaohei.tv.player.AdRules
import com.xiaohei.tv.player.IcyDataSourceFactory
import com.xiaohei.tv.player.RtmpRoutingDataSourceFactory
import com.xiaohei.tv.player.TlsRelax
import com.xiaohei.tv.stability.MemoryGuard
import com.xiaohei.tv.ui.BookAdapter
import com.xiaohei.tv.ui.ChannelAdapter
import com.xiaohei.tv.ui.LicenseActivity
import com.xiaohei.tv.ui.MovieActivity
import com.xiaohei.tv.ui.EpisodeAdapter
import com.xiaohei.tv.ui.GroupAdapter
import com.xiaohei.tv.ui.GroupEntry
import com.xiaohei.tv.ui.RadioBackdropView
import com.xiaohei.tv.ui.SettingsActivity
import com.xiaohei.tv.ui.ZapPredict
import java.util.Locale

/**
 * 两栏式频道浏览：
 *
 *   左栏＝分组（收藏 / 央视 / 卫视 / 港澳台 / 广播 / 播客，自定义源自带分组追加在后）
 *   右栏＝当前选中分组下的频道
 *
 * 按键：
 *   ↑↓      左栏切分组（右栏即时跟随） / 右栏移动高亮（不自动播放）
 *   OK / →  左栏时进入右栏（「向右展开」）；右栏时播放高亮频道
 *   ← / 返回 焦点回到左栏（「收起」）
 *   长按 OK  收藏 / 取消收藏
 *   返回     逐层退出：右栏 → 左栏 → 全屏 → 回到电视首页
 *
 * 所有按键统一在 [dispatchKeyEvent] 里处理，避免 RecyclerView 抢走 OK 与左右键
 * （1.6.3 的 bug 就是 OK/左右键被 onKeyDown 全局拦截成「全屏/切台」，
 *  导致分组永远展不开）。
 */
class MainActivity : Activity() {

    /**
     * 在 super 之前把系统超大字体钳到安全区间：老人模式 / 投影仪出厂 1.3~2.0 的字体
     * 会撑破按固定 px 布局的频道面板（文字截断、重叠）。正常设备 fontScale=1.0，
     * correctedConfig 返回 null，完全不 wrap，行为与改动前一致。
     * 必须在 attachBaseContext 阶段做——setContentView Inflate 时就要用收敛后的资源。
     */
    override fun attachBaseContext(newBase: Context) {
        super.attachBaseContext(DisplayCompat.wrap(newBase))
    }

    private data class GroupBucket(val name: String, val channels: List<Channel>)

    /**
     * 左栏「影视」入口：一个哨兵分组，不承载任何直播频道。
     * 选中它不切右栏、不预热，只打开独立的 MovieActivity（Netflix 风格海报墙 + 用户自填片源）。
     * 放在最前面，按 ↑ 到底就能看到；与直播分组完全隔离，不影响切台序列与收藏记忆。
     */
    private val movieGroupName = "影视"

    private lateinit var store: SourceStore

    private lateinit var groupAdapter: GroupAdapter
    private lateinit var channelAdapter: ChannelAdapter
    /** 地方台的第二列（地区）；其他分组整体 GONE，只剩频道列一列 */
    private lateinit var provinceAdapter: ChannelAdapter
    private lateinit var groupList: RecyclerView
    private lateinit var channelList: RecyclerView
    private lateinit var provinceList: RecyclerView
    /** 分组列容器：宽度钉死，面板加宽时它不跟着变宽 */
    private lateinit var groupColumn: View
    private lateinit var provinceDivider: View
    private lateinit var provinceTitle: TextView
    private lateinit var channelTitle: TextView
    /** 左上角猫头：面板里唯一的品牌区，兼作设置入口（点一下 / 方向键移上来按 OK） */
    private lateinit var brandLogo: ImageView
    private lateinit var listPanel: LinearLayout
    /** 列表面板下面那层压暗：玻璃浮起来需要背景够沉 */
    private lateinit var listScrim: View
    /** 底部操作提示：不同分组下 OK 的含义不一样（播放 / 看分集 / 开书架） */
    private lateinit var laneHint: TextView
    private lateinit var playerView: androidx.media3.ui.PlayerView
    private lateinit var infoBar: View
    private lateinit var infoName: TextView
    private lateinit var infoMeta: TextView
    private lateinit var infoProgram: TextView
    private lateinit var errorHint: TextView
    private lateinit var loadingBar: com.xiaohei.tv.ui.SpinRingView

    /** 手机 or 电视：决定面板宽度、提示文案、是否启用触摸手势。冷启动时定一次。 */
    private var isPhone = false

    /** 手机专用横竖屏切换按钮；电视上永远是 gone，不参与任何逻辑。 */
    private lateinit var orientationBtn: TextView

    /** 手机专用投屏弹窗（DLNA 设备列表）；电视上不会创建。 */
    private var castDialog: AlertDialog? = null
    private val castHandler = Handler(Looper.getMainLooper())

    private var player: ExoPlayer? = null
    private var allChannels: List<Channel> = emptyList()
    private var groups: List<GroupBucket> = emptyList()
    private var groupIndex = 0

    private var currentChannel: Channel? = null
    private var urlIndex = 0

    // ---------------------------------------------------------------- 地方频道三级导航
    /** 地方频道的省份列表（按频道数从多到少），仅当选中「地方」分组时用作二级目录 */
    private var localProvinces: List<String> = emptyList()
    /** 各省的地方频道，key 为省份名 */
    private var localByProvince: Map<String, List<Channel>> = emptyMap()
    /**
     * 当前下钻到的省份。
     * - null＝焦点在第二列（地区列），第三列显示 [provinceCursor] 那一省的频道（预览）
     * - 非 null＝已下钻，第三列就是这一省的频道，焦点在第三列
     * 只在「地方」分组内有意义，离开该分组时清空。
     */
    private var localProvince: String? = null

    /** 省份列当前高亮的位置；null 态下第三列显示它对应的省份（焦点一动就跟着换） */
    private var provinceCursor = 0

    /** 省份导航项的伪分组标记：这类 Channel 只用于右栏点击下钻，绝不进播放/切台/收藏 */
    private val provinceMarker = "__province__"

    private fun inLocalGroup(): Boolean =
        groups.getOrNull(groupIndex)?.name == ChannelGroups.LOCAL

    /**
     * 焦点此刻真正落在哪一列：0＝分组列，1＝地区列，2＝频道列。
     *
     * 只看 [focusInGroups] 不够——RecyclerView 重刷列表的一瞬间子项没有焦点，
     * 那个空档里按方向键就会判错列。所以优先问「谁真的持有焦点」，
     * 都拿不到时才回落到意图标记。
     */
    private fun laneNow(): Int = when {
        !::provinceList.isInitialized -> 0
        provinceList.visibility == View.VISIBLE && provinceList.hasFocus() -> 1
        channelList.hasFocus() -> 2
        !::groupList.isInitialized -> 0
        groupList.hasFocus() -> 0
        focusInGroups -> 0
        inLocalGroup() && localProvince == null -> 1
        else -> 2
    }

    /** 当前右栏是否在显示「省份列表」（选中的是地方组、且尚未下钻） */
    private fun showingProvinces(): Boolean =
        inLocalGroup() && localProvince == null

    /** 判断一个 Channel 是不是省份导航项 */
    private fun isProvinceEntry(c: Channel?): Boolean = c?.group == provinceMarker

    /**
     * 「嗅探猜错格式」时按 HLS 重试的那条地址。
     *
     * 有些台的清单地址没有扩展名（`…/tvb/fct/stream_0.php`、`…/163189/lhox`），
     * ExoPlayer 嗅探一圈对不上就抛 UnrecognizedInputFormatException，屏幕直接黑。
     * 这类地址其实都是 HLS 清单，所以第一次报「容器不识别」时不换线、先给 MIME 强指一次；
     * 只有这条重试也失败，才按真正的死线处理。
     */
    private var hlsRetryUrl: String? = null

    /**
     * 当前播的是不是纯音频网络电台。
     * 预播槽为了防爆音把音轨整个禁用了，纯音频流进去会变成「没有轨可播」，
     * 所以电台一律走直接起播；这个值还被清单过滤器跨线程读取，故用 volatile。
     */
    @Volatile
    private var radioMode = false

    private lateinit var radioOverlay: View
    private lateinit var radioName: TextView
    private lateinit var radioKicker: TextView
    private lateinit var radioNowPlaying: TextView
    private lateinit var radioBackdrop: RadioBackdropView

    // ---------------------------------------------------------------- 播客
    // 播客是点播：一档节目一行，按 OK 展开这一档的分集，选中哪集播哪集。
    // 分集不在 APK 里，打开面板时才按 RSS 拉取（PodcastStore 会缓存 12 小时）。
    private lateinit var podcastStore: PodcastStore
    /** 远端节目单（GitHub 上的 podcasts.json）：启动时合并，改节目不用发版 */
    private lateinit var podcastDir: PodcastDirStore
    private lateinit var episodePanel: View
    private lateinit var episodeList: RecyclerView
    private lateinit var episodeAdapter: EpisodeAdapter
    private lateinit var episodeShowName: TextView
    private lateinit var episodeShowMeta: TextView
    /** 有声书才显示的封面；播客留 GONE，标题仍从面板最上面开始 */
    private lateinit var episodeCover: ImageView
    private lateinit var episodeLoading: View
    private lateinit var episodeEmpty: TextView
    private lateinit var podcastProgress: View
    private lateinit var podcastBar: ProgressBar
    private lateinit var podcastTime: TextView
    /** 字幕只在播客播放页出现；电台和视频台永远不显示 */
    private lateinit var podcastSubtitle: TextView
    /** 播放页的播放/暂停开关：触屏点它控制播放；仅在播客/有声书时显示，图标跟随状态 */
    private lateinit var playPauseBtn: ImageButton
    /** 当前按钮图标资源，避免每秒重复设置同一张图 */
    private var playPauseIconRes = 0
    private lateinit var transcriptStore: TranscriptStore
    /** 当前这一集的字幕表，只在主线程读写 */
    private var activeCues: List<TranscriptCue> = emptyList()
    /** 换集时让上一集还没下完的字幕结果作废 */
    private var transcriptSeq = 0

    /** 频道列表里按菜单键弹出的「手动换源」对话框 */
    private var sourceDialog: AlertDialog? = null
    /** 分集面板是否展开（展开时方向键交给分集列表，返回逐层退出） */
    private var panelOpen = false
    /** 章节面板是从书架打开的：返回时回书架，而不是回两栏列表 */
    private var panelFromShelf = false
    private var panelShow: PodcastShow? = null
    private var panelEpisodes: List<PodcastEpisode> = emptyList()

    // ---------------------------------------------------------------- 书架
    // 有声书与播客共用同一层封面墙：封面 + 名字 + 一行说明，按分类分节。
    // 两者的条目本身就是一档 RSS 专辑，所以播放、续播、字幕全部复用同一套链路。
    private lateinit var shelfPanel: View
    private lateinit var shelfTitle: TextView
    private lateinit var shelfGrid: RecyclerView
    private lateinit var shelfAdapter: BookAdapter
    private lateinit var shelfMeta: TextView
    private lateinit var shelfHint: TextView
    /** 书架是否展开 */
    private var shelfOpen = false
    /** 当前书架装的是哪一类：[ChannelGroups.AUDIOBOOK] 或 [ChannelGroups.PODCAST] */
    private var shelfKind = ChannelGroups.AUDIOBOOK

    /** 当前在播的那一集；为 null 说明在播视频或电台 */
    private var currentEpisode: PodcastEpisode? = null
    /** 用户主动按 OK 暂停了：退后台再回来要尊重这个意图，不能擅自续播 */
    private var podcastPaused = false

    /** 续播待跳转的位置：等播放器 READY 之后再 seek，太早会被 prepare 覆盖 */
    private var pendingSeekMs = 0L

    /** 分集加载的序号，防止用户换档后旧结果把新列表冲掉 */
    private var podcastLoadSeq = 0

    /** 进度落盘节流：每 5 秒写一次，不每秒都写 SharedPreferences */
    private var tickSaveCounter = 0

    /**
     * 当前频道的线路优先顺序（存 urls 的原始下标）。
     * 只把 IPv6 字面量地址排到最后，其余保持源里的原始顺序，不再记录「哪条线路不好用」。
     */
    private var lineOrder: List<Int> = emptyList()

    /** 当前用的是 lineOrder 里的第几项 */
    private var orderPos = 0

    /** 本轮自动换源已经试过几条，防止无限循环 */
    private var autoTries = 0

    /** 本次起播的请求时刻，用于打印「从点台到出图」的耗时 */
    private var playStartedAt = 0L

    /** 首帧看门狗任务：非 null 表示正在等首帧 */
    private var firstFrameWatchdog: Runnable? = null

    /** 本轮起播上弦的时刻，用于日志里给真实耗时 */
    private var firstFrameArmedAt = 0L

    /** 主播放器本轮起播已完成的数据加载次数：0 = 连清单都没拉下来（典型死线） */
    private var activeLoadsDone = 0

    /** 退到后台（含被设置页盖住）的时刻：回来时据此判断要不要跳回直播点 */
    private var pausedAt = 0L

    // ---------------------------------------------------------------- 预播流水线
    //
    // 单个预播播放器有个天花板：实测一条 HLS 流从零冷启动到 STATE_READY 要
    // 2.4~2.6 秒，而用户在上一台出图后 1.3~2.4 秒就按了下一次——预播永远差一口气，
    // 再把调度提前也追不上。所以改成流水线：同时备好「未来两个台」。
    //
    // 连续按 ↓ 时，换完画面后另一个槽里装的正是「下一次要切的台」，
    // 它比原来多缓冲了一整个切台周期，于是从第 2 次起一路都是百毫秒级秒切。
    // 每个槽都是活的播放器，自己刷新清单、跟着直播边缘走，不会喂过期清单。

    /** 本次卡顿开始的时刻，0 表示当前不在卡顿中（只统计「出过图之后又断粮」） */
    private var stutterStart = 0L

    /** 当前这条线是否已经正常出过图：只有出过图之后的 BUFFERING 才算真卡顿 */
    private var settledChannel: String? = null

    /**
     * 这条线切过来之后，画面有没有真的画出第一帧。
     *
     * 画面用的是 TextureView + keep_content_on_player_reset，切台时旧帧会一直留着，
     * 直到新流送来第一帧。所以「只听到声音、画面停在上一台」＝音频在走但视频帧没来：
     * 要么在等关键帧，要么这条线的视频轨本身解不出来。靠 [videoWatchdog] 兜底。
     */
    private var videoFrameSeen = false

    /** 视频首帧兜底的补救次数：1 请求关键帧、2 重挂画面、3 换线路 */
    private var videoFixTries = 0

    /** 一个预播槽：一台静音、不接画面的播放器 + 它当前缓冲的目标 */
    private class PreSlot(
        val index: Int,
        var player: ExoPlayer,
        var channel: Channel? = null,
        var url: String? = null,
        var failed: Boolean = false,
        var tries: Int = 0,
        /** 这次起流的时刻，用来量「预播多久能到 READY」，是切台命中率的核心指标 */
        var startedAt: Long = 0L
    )

    /** 两个槽轮换；主播放器永远不在列表里，swap 时和某个槽互换 */
    private val preSlots = ArrayList<PreSlot>(2)

    private fun slotOf(p: ExoPlayer): PreSlot? = preSlots.firstOrNull { it.player === p }

    /** 最近一次切台的方向，用来决定预播哪一边 */
    private var lastZapDir = 1

    /**
     * 主播放器里**真正装着**的频道。
     *
     * 它和 [currentChannel]（用户想看的）在切台过程中会短暂不一致：
     * 新台还在预播播放器里缓冲时，屏幕上放的还是上一个台。
     * 判断「重复点同一个台」必须看这个，否则用户连按两次 OK 会被误判成「已经在播了」而没反应。
     */
    private var activeChannel: Channel? = null

    /** 换画面发生的时刻，用来量「从切过去到真正出图」的耗时 */
    private var swapAt = 0L

    /**
     * 线路直通表：频道名 → 最近一次真正出过图的线路。
     *
     * 只记「成功过的那条」，不做失败计数、不屏蔽线路、不进设置页、没有任何界面，
     * 和之前移除的「线路自动避坑模块」不是一回事。
     * 这次顺手写进 SharedPreferences：实测 App 冷启动第一次切台会重新踩到
     * CCTV-7 那条 6 秒慢源，重启后不该再交一遍学费。
     */
    private val goodLine = HashMap<String, String>()

    private fun goodUrlFor(name: String): String? = goodLine[name] ?: store.goodLine(name)

    /**
     * 频道行第二行标「线路几」用：正在播的台取真实播放索引，其余台取记住的好线；
     * 都没有就落到第 1 条，保证显示的一定是 1..N 范围内的序号。
     */
    private fun selectedLineIndex(ch: Channel): Int {
        val url = if (ch.name == currentChannel?.name) ch.urls.getOrNull(urlIndex)
        else goodUrlFor(ch.name)
        val i = ch.urls.indexOf(url)
        return if (i >= 0) i else 0
    }

    private fun rememberGoodLine(name: String, url: String) {
        goodLine[name] = url
        store.setGoodLine(name, url)
        // 同一条线不可能既好又慢：好线一旦被认可，就把慢线记录撤掉
        if (slowLine[name] == url) {
            slowLine.remove(name)
            store.clearSlowLine(name)
        }
    }

    private fun forgetGoodLine(name: String) {
        goodLine.remove(name)
        store.clearGoodLine(name)
    }

    // ---------------------------------------------------------------- 线路偏好
    // 换线只由真正的报错驱动（onActiveError / onPreError）：
    // 播放中单纯缓冲卡顿不再静默换线，避免把只是慢的好线误判成坏线、来回折腾。

    /** 报错换线时把坏过的线路排到最后，下次起播优先用验证过的好线 */
    private val slowLine = HashMap<String, String>()

    private fun slowUrlFor(name: String): String? = slowLine[name] ?: store.slowLine(name)

    private fun rememberSlowLine(name: String, url: String) {
        slowLine[name] = url
        store.setSlowLine(name, url)
    }

    /** 用户按下切台键的时刻，用来量「从按键到画面真正变成新台」的端到端耗时 */
    private var zapStartedAt = 0L

    private var loadedKey = ""
    private var fullscreen = false
    private var epgMap: Map<String, EpgEntry> = emptyMap()
    private var epgLoading = false

    /** 已经给用户看过的节目名：换档提示靠它判断「是不是真的换了」，没换就一直安静 */
    private var programTitleShown: String? = null

    /** true＝焦点在左栏分组，false＝焦点在右栏频道 */
    private var focusInGroups = true

    /** 右栏正在移动焦点的目标位置（连按方向键时用它做基准，避免 30ms 内多次按键算错） */
    private var pendingChannelPos = -1
    private var pendingChannelAt = 0L

    /** 最近一次把焦点移到右栏第几项，用于取消尚未执行完的焦点任务 */
    private var focusChannelTask: Runnable? = null

    /** 左栏分组焦点任务：连按时取消上一次未执行的，避免焦点滞后/跳错 */
    private var groupFocusTask: Runnable? = null

    /** 长按 OK 已触发（用于区分短按与长按） */
    private var longPressFired = false

    /** OK 按下的时刻，用于在抬起时比较按住时长 */
    private var okDownTime = 0L

    /** 最外层双击返回退出的判定窗口：两次按下间隔小于它才算双击 */
    private val exitDoubleTapMs = 2_000L

    /** 最外层第一次按下返回键的时刻（0＝当前窗口内还没按过） */
    private var lastBackExitAt = 0L

    /** 判定为长按的按住时长阈值（毫秒） */
    private val longPressThreshold = 400L

    private val startTime = SystemClock.uptimeMillis()

    /** 启动后 1 秒内忽略按键，防止系统残留事件误触 */
    private fun justLaunched(): Boolean = SystemClock.uptimeMillis() - startTime < 1000

    /** 设备画像判定的保守档：老电视 / 小内存 / 少硬解，少开一路预播并关掉异步解码队列 */
    private var conservative = false

    /**
     * 是否强制「同步解码队列」。
     * 取值 = 保守档 || 鸿蒙。安卓设备上它就等于 [conservative]，与改动前完全一致；
     * 只有鸿蒙设备会额外被置 true（华为自研 MediaCodec 的异步实现切台时易抛 CodecException）。
     */
    private var forceSyncCodec = false

    /** Activity 是否还活着：所有延迟任务执行前都查它，避免销毁后访问 View / 已释放的播放器 */
    private var destroyed = false

    /** 是否处于可交互前台：退到后台绝不启预播，也不让残留回调再把流拉起来 */
    private var resumed = true

    /** 极快连按时把「需要冷启动」的请求合并成最后一次，见 [playDirect] */
    private var pendingDirect: Runnable? = null
    private var lastDirectAt = 0L

    private val handler = Handler(Looper.getMainLooper())
    private val hideInfo = Runnable { if (!destroyed) infoBar.visibility = View.GONE }
    private val longPressRunnable = Runnable {
        longPressFired = true
        val ch = focusedChannel()
        if (ch != null) toggleFavorite(ch)
    }
    private var digitBuffer = ""
    private val digitTimeout = Runnable { digitBuffer = "" }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        // 授权门（双保险）：正常启动走 LicenseActivity，这里的判断只在
        // 有人绕过入口直接拉起主界面时生效。未授权时不初始化播放器、不建网络、
        // 不碰预播槽，直接把用户送到授权页。
        if (!LicenseGate.isGranted(this)) {
            startActivity(Intent(this, LicenseActivity::class.java))
            finish()
            return
        }
        CrashGuard.notePhase("onCreate")
        conservative = DeviceProfile.isConservative(this)
        // 鸿蒙设备额外关异步解码队列；安卓设备这里是 false，行为与改动前一致。
        // 诊断项里手动「强制标准」（forced=0）时也一并关掉，与「恢复全速」的既有语义对齐。
        forceSyncCodec = conservative ||
            (HarmonyCompat.needsSyncCodec && DeviceProfile.forced(this) != 0)
        isPhone = UiMode.isPhone(this)
        Log.i("XiaoHeiTV", "device ${DeviceProfile.summary(this)} phone=$isPhone ${UiMode.deviceReason(this)} ${HarmonyCompat.summary()} syncCodec=$forceSyncCodec")
        // 网络速度自适应：先建共享带宽估计器，后面所有播放器的拉流字节都计入它。
        // 必须在任何 prepare 之前——估计器没有数据时会按快网档处理（=v2.18.1 行为）。
        NetProbe.init(this)
        relaxTls()
        setContentView(R.layout.activity_main)
        window.addFlags(android.view.WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        store = SourceStore(this)
        // 只在冷启动读一次本地规则（内存快照，清单解析时零 IO）；不改线路、不动画质
        AdRules.update(store.adRules)
        // 把首次正则编译/类加载的 10~18ms 挪到启动阶段，播放中不出现首次开销
        AdFilter.warmUp()

        listPanel = findViewById(R.id.listPanel)
        listScrim = findViewById(R.id.listScrim)
        // 面板宽度按「设备 + 方向」算：电视横屏 1/3 屏宽维持原观感；
        // 手机竖屏几乎铺满、横屏 62%，保证触摸面积。旋转时 applyLayoutForCurrentOrientation 会重算。
        applyLayoutForCurrentOrientation()
        groupList = findViewById(R.id.groupList)
        channelList = findViewById(R.id.channelList)
        provinceList = findViewById(R.id.provinceList)
        groupColumn = findViewById(R.id.groupColumn)
        provinceDivider = findViewById(R.id.provinceDivider)
        provinceTitle = findViewById(R.id.provinceTitle)
        channelTitle = findViewById(R.id.channelTitle)
        // 左栏宽度要等 groupColumn 拿到手才能算，所以在绑定之后再刷一次布局参数
        applyLayoutForCurrentOrientation()
        // 猫头＝设置入口。点击（鼠标/触摸/空中飞鼠）直接走这里，
        // 纯方向键遥控器则是「分组栏最上面再按 ↑」把焦点移上来，再按 OK。
        brandLogo = findViewById(R.id.brandLogo)
        brandLogo.setOnClickListener { openSettings() }
        laneHint = findViewById(R.id.laneHint)
        playerView = findViewById(R.id.playerView)
        // 换台时旧画面先「冻住」，直到新台首帧真正上屏。
        // SurfaceView 只要不被主动清屏，上一帧会一直显示；而库的默认行为是
        // setMediaItem 之后立刻清空，于是冷启动那 2~3 秒里用户看到的是一整块黑屏。
        // 体感上「换台慢」有一半来自这块黑屏，而不是真实的出图时间。
        // 出图后 PlayerView 会自动恢复，画面照常刷新。
        // 注意必须显式调 setter：PlayerView 里有个同名 private 字段会挡掉 Kotlin 的属性语法
        playerView.setKeepContentOnPlayerReset(true)
        infoBar = findViewById(R.id.infoBar)
        infoName = findViewById(R.id.infoChannelName)
        infoMeta = findViewById(R.id.infoMeta)
        infoProgram = findViewById(R.id.infoProgram)
        errorHint = findViewById(R.id.errorHint)
        loadingBar = findViewById(R.id.loadingBar)
        radioOverlay = findViewById(R.id.radioOverlay)
        radioName = findViewById(R.id.radioName)
        radioBackdrop = findViewById(R.id.radioBackdrop)
        // 老电视（DeviceProfile 保守档）自动降帧、少光晕；标准档用完整效果
        radioBackdrop.setConservative(conservative)

        radioKicker = findViewById(R.id.radioKicker)
        radioNowPlaying = findViewById(R.id.radioNowPlaying)
        podcastProgress = findViewById(R.id.podcastProgress)
        podcastBar = findViewById(R.id.podcastBar)
        podcastTime = findViewById(R.id.podcastTime)
        podcastSubtitle = findViewById(R.id.podcastSubtitle)
        playPauseBtn = findViewById(R.id.playPauseBtn)
        playPauseBtn.setOnClickListener {
            if (justLaunched()) return@setOnClickListener
            togglePodcastPlayback()
        }
        podcastSubtitle.maxWidth = (resources.displayMetrics.widthPixels * 0.78f).toInt()
        episodePanel = findViewById(R.id.episodePanel)
        episodeList = findViewById(R.id.episodeList)
        episodeShowName = findViewById(R.id.episodeShowName)
        episodeShowMeta = findViewById(R.id.episodeShowMeta)
        episodeCover = findViewById(R.id.episodeCover)
        episodeLoading = findViewById(R.id.episodeLoading)
        episodeEmpty = findViewById(R.id.episodeEmpty)
        shelfPanel = findViewById(R.id.shelfPanel)
        shelfTitle = findViewById(R.id.shelfTitle)
        shelfGrid = findViewById(R.id.shelfGrid)
        shelfMeta = findViewById(R.id.shelfMeta)
        shelfHint = findViewById(R.id.shelfHint)
        podcastStore = PodcastStore(this)
        transcriptStore = TranscriptStore(this)
        podcastDir = PodcastDirStore(this)
        episodeAdapter = EpisodeAdapter(
            onPlay = { ep -> panelShow?.let { playEpisode(it, ep) } },
            positionOf = { ep -> store.podcastPosition(ep.id) }
        )
        episodeList.layoutManager = LinearLayoutManager(this)
        episodeList.adapter = episodeAdapter

        // 书架：6 列。最后一列留一点余量，封面不会被屏幕边缘切掉。
        shelfAdapter = BookAdapter { show -> openBook(show) }
        val grid = GridLayoutManager(this, BOOK_COLUMNS)
        // 分类标题占满整行，封面卡片各占一格——分节就是靠这个撑出「一条横带」的
        grid.spanSizeLookup = object : GridLayoutManager.SpanSizeLookup() {
            override fun getSpanSize(position: Int): Int =
                if (shelfAdapter.isHeader(position)) BOOK_COLUMNS else 1
        }
        shelfGrid.layoutManager = grid
        shelfGrid.adapter = shelfAdapter
        // 一次性铺开，进出书架不需要逐项动画（老电视上反而会卡一下）
        shelfGrid.itemAnimator = null

        groupAdapter = GroupAdapter { index ->
            if (justLaunched()) return@GroupAdapter
            selectGroup(index)
            // 影视是入口项：单击直接进海报墙，不进右栏（右栏为空）
            if (groups.getOrNull(groupIndex)?.name == movieGroupName) {
                openMovie()
                return@GroupAdapter
            }
            enterChannels()
        }
        channelAdapter = ChannelAdapter(
            onClick = { channel ->
                if (justLaunched()) return@ChannelAdapter
                when {
                    // 播客节目行：点开分集，而不是起播
                    channel.isPodcast -> openEpisodePanel(channel)
                    channel.name == currentChannel?.name -> toggleFullscreen()
                    else -> {
                        playChannel(channel)
                        // 手机：点频道即进全屏看画面（电视保持列表，方便连续选台）
                        if (isPhone && !fullscreen) applyFullscreen(true, persist = true)
                    }
                }
            },
            onLongClick = { channel ->
                // 触摸长按本身就是明确意图（只可能发生在频道项上），不必再判断焦点在哪一栏
                if (!justLaunched()) toggleFavorite(channel, force = true)
            },
            selectedLineOf = { channel -> selectedLineIndex(channel) }
        )
        // 第二列（地区）：点一下＝进这一省的频道，第三列同时留在原地。
        // 地区项是伪 Channel，长按收藏没有意义，所以 onLongClick 留空。
        provinceAdapter = ChannelAdapter(
            onClick = { province ->
                if (justLaunched()) return@ChannelAdapter
                // 手机：点一次地区就确保两列铺开，再把第三列换成该地区的频道。
                // 电视走到这里通常是 OK 键（已由按键逻辑处理），这里只服务触摸路径。
                if (isPhone) updateColumnsForFocus()
                drillProvince(province.name)
            },
            onFocus = { province ->
                // 手机触摸第一次点击只会让地区项聚焦、不触发 onClick（focusableInTouchMode）。
                // 所以「焦点落到地区上」的那一刻就把第三列切成该省频道，不用等第二次点击。
                // 电视端焦点移动由 moveProvinceFocus 走同一套 previewProvince，这里不重复插手。
                if (isPhone && !justLaunched()) {
                    val idx = localProvinces.indexOf(province.name)
                    if (idx >= 0) {
                        provinceCursor = idx
                        previewProvince(idx)
                    }
                }
            }
        )

        groupList.layoutManager = LinearLayoutManager(this)
        groupList.adapter = groupAdapter
        channelList.layoutManager = LinearLayoutManager(this)
        channelList.adapter = channelAdapter
        provinceList.layoutManager = LinearLayoutManager(this)
        provinceList.adapter = provinceAdapter
        // 关掉 RecyclerView 默认的 change 动画：切分组/切台时反白本该瞬时跟随，
        // 默认的淡入淡出约 250ms，快速连按遥控器时会叠加成明显的迟滞感。
        // 书架网格早就这么做了，两个主列表保持一致。
        groupList.itemAnimator = null
        channelList.itemAnimator = null
        provinceList.itemAnimator = null
        groupList.requestFocus()

        val mainPlayer = newPlayerSafe()
        player = mainPlayer
        if (mainPlayer != null) {
            playerView.useController = false
            playerView.player = mainPlayer
            attach(mainPlayer)
        } else {
            // 极少数机器上连最小播放器都创建不出来：不让 App 白屏崩溃，
            // 给一条明确提示，列表仍可用（用户至少知道是本机解码能力问题）。
            errorHint.visibility = View.VISIBLE
            errorHint.text = "本机无法初始化视频播放器，请尝试重启设备或减少后台应用"
            Log.e("XiaoHeiTV", "主播放器创建失败，显示降级提示；列表仍加载")
        }
        // 预播槽数量由设备能力与历史崩溃决定：正常电视仍是 2 个（切台秒切不变），
        // 低内存或反复崩溃过的盒子自动降到 1 个甚至 0 个，避免解码器实例打满而闪退。
        val slots = CrashGuard.slotCount(this)
        Log.i("XiaoHeiTV", "stability level=${CrashGuard.level(this)} slots=$slots conservative=$conservative ${CrashGuard.deviceInfo(this)}")
        repeat(slots) { i ->
            val p = newPlayerSafe(forPrebuffer = true) ?: return@repeat
            p.volume = 0f
            setAudioEnabled(p, false)
            attach(p)
            preSlots.add(PreSlot(preSlots.size, p))
        }

        // 启动时始终显示两栏列表：不再恢复「上次是全屏」的状态，
        // 否则用户开机后看不到列表，会以为分组功能没了（按方向键才唤出）
        applyFullscreen(false, persist = false)
        if (isPhone) {
            setupTouchInteractions()
            setupOrientationButton()
            setupCastButton()
        }
        loadChannels()
    }

    // ---------------------------------------------------------------- 横竖屏 / 手机适配

    /** 面板当前是不是「地方台三列」那一档宽度 */
    private var panelWide = false

    /**
     * 切换面板宽度档位：地方台三列需要更宽，其他分组回到原宽度。
     * 与渲染解耦——只改 layoutParams，不碰播放器。
     */
    private fun applyPanelWidth(wide: Boolean) {
        if (!::listPanel.isInitialized) return
        if (panelWide == wide) return
        panelWide = wide
        (listPanel.layoutParams as? FrameLayout.LayoutParams)?.let { lp ->
            lp.width = UiMode.panelWidthPx(this, wide)
            listPanel.layoutParams = lp
        }
        applyGroupColumnWidth()
    }

    /**
     * 分组列宽度钉死成「窄面板时的宽度」，与面板宽度档位无关。
     *
     * 进地方台时面板会从 1/3 屏宽放宽到 44%，而分组列是按 weight 36% 分摊的，
     * 结果点一下地方台整排第一列跟着变宽、图标文字位置全跳一下（「第一排会变宽」）。
     * 这里把左栏固定成窄面板下的那一档，多出来的宽度全部给右边的地区列/频道列，
     * 左栏在两种宽度下完全一致。
     */
    private fun applyGroupColumnWidth() {
        if (!::groupColumn.isInitialized) return
        val lp = groupColumn.layoutParams as? LinearLayout.LayoutParams ?: return
        // 面板宽度本身就是列表可用宽度（margin 在面板外），不能把 margin 再减一次。
        // 这里钉死成「窄面板 + weight 36」那一档，也就是上一版电视单列的左栏宽度。
        val panelW = UiMode.panelWidthPx(this, wide = false)
        val dividerPx = (1f * resources.displayMetrics.density).toInt().coerceAtLeast(1)
        val w = ((panelW - dividerPx) * GROUP_COLUMN_WEIGHT / 100f).toInt().coerceAtLeast(1)
        // 关键：必须同时清掉 weight。LinearLayout 对「固定 width 且 weight>0」的子 View
        // 会在剩余空间里再按 weight 分一次——面板放宽到 44% 时左栏因此再次变宽，
        // 这就是「点地方台第一排变宽」的根因。
        if (lp.width != w || lp.weight != 0f) {
            lp.width = w
            lp.weight = 0f
            groupColumn.layoutParams = lp
        }
    }

    /**
     * 按当前设备与屏幕方向重算面板尺寸与提示文案。
     * 电视保持原有 1/3 屏宽（地方台时放宽一档）；手机竖屏面板几乎铺满、横屏 52%。
     * 这个方法在 onCreate 和每次旋转后都会调用——configChanges 已接管方向变化，
     * 所以只更新布局参数，绝不重建播放器（换台 continuity 不受影响）。
     */
    private fun applyLayoutForCurrentOrientation() {
        // 面板宽度
        (listPanel.layoutParams as? FrameLayout.LayoutParams)?.let { lp ->
            lp.width = UiMode.panelWidthPx(this, panelWide)
            lp.setMargins(UiMode.panelMarginPx(this), lp.topMargin, lp.rightMargin, UiMode.panelMarginPx(this))
            listPanel.layoutParams = lp
        }
        // 旋转/尺寸变化后左栏固定宽度也要重算（它跟屏宽走，不跟面板档位走）
        applyGroupColumnWidth()
        // 播客字幕宽度跟随屏宽
        if (::podcastSubtitle.isInitialized) {
            podcastSubtitle.maxWidth = (resources.displayMetrics.widthPixels * 0.78f).toInt()
        }
        // 提示文案（手机强调点击，电视强调遥控器）——具体分组文案在 selectGroup 里再刷一次
        refreshHintForCurrentGroup()
    }

    /** 用 UiMode 刷新底部提示；分组相关文案沿用 selectGroup 的逻辑 */
    private fun refreshHintForCurrentGroup() {
        if (!::laneHint.isInitialized) return
        val g = groups.getOrNull(groupIndex)?.name
        laneHint.text = UiMode.hintText(
            phone = isPhone,
            isPodcast = g == ChannelGroups.PODCAST,
            isAudiobook = g == ChannelGroups.AUDIOBOOK
        )
    }

    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
        // 旋转后布局参数全部重算；Activity/播放器不重建，当前频道继续播。
        // isPhone 不重新判定（设备类型恒定，旋转不会改变）。
        applyLayoutForCurrentOrientation()
        // 面板/列表的宽度变了，通知适配器重绘以套用新的行高
        if (::channelAdapter.isInitialized) channelAdapter.notifyDataSetChanged()
        if (::provinceAdapter.isInitialized) provinceAdapter.notifyDataSetChanged()
        // 方向按钮文案跟着当前方向刷新（仅手机初始化过，电视上是未初始化直接返回）
        if (isPhone) refreshOrientationLabel()
        Log.i("XiaoHeiTV", "orientation changed -> portrait=${UiMode.isPortrait(this)} phone=$isPhone")
    }

    /**
     * 手机触摸交互（电视不调用，避免干扰遥控器焦点体系）。
     *
     * - 点列表下方的压暗层（画面区）→ 收起列表进全屏
     * - 全屏点画面 → 唤出频道列表
     * - 双击画面（列表展开或全屏）→ 唤出手动换源面板
     * - 全屏上下滑 → 下一个/上一个台；左右滑 → 下一个/上一个台
     * 列表项本身的点击由 ChannelAdapter/GroupAdapter 处理，这里不重复。
     */
    private fun setupTouchInteractions() {
        // 双击画面唤出手动换源：优先当前播放台，其次焦点频道，都拿不到才回设置。
        // 与菜单键共用同一套取台逻辑，避免两种入口行为不一致。
        fun doubleTapSource(): Boolean {
            if (justLaunched()) return true
            val ch = currentChannel?.takeIf { it.urls.isNotEmpty() }
                ?: focusedChannel()?.takeIf { it.urls.isNotEmpty() }
            if (ch != null) openSourcePicker(ch) else openSettings()
            return true
        }

        // 列表展开时，点画面区（scrim）收起列表；双击则唤出手动换源
        val scrimDetector = GestureDetector(this, object : GestureDetector.SimpleOnGestureListener() {
            override fun onDown(e: MotionEvent): Boolean = true
            override fun onSingleTapConfirmed(e: MotionEvent): Boolean {
                if (!justLaunched()) applyFullscreen(true, persist = true)
                return true
            }
            override fun onDoubleTap(e: MotionEvent): Boolean = doubleTapSource()
        })
        listScrim.setOnTouchListener { _, event ->
            scrimDetector.onTouchEvent(event)
            true // 吃掉触摸，避免穿透到播放器
        }

        // 全屏播放区：轻点唤出列表 / 双击换源 / 滑动切台
        val detector = GestureDetector(this, object : GestureDetector.SimpleOnGestureListener() {
            override fun onDown(e: MotionEvent): Boolean = true

            override fun onSingleTapConfirmed(e: MotionEvent): Boolean {
                if (justLaunched()) return true
                if (fullscreen) showListOnCurrentChannel()
                return true
            }

            override fun onDoubleTap(e: MotionEvent): Boolean = doubleTapSource()

            override fun onFling(e1: MotionEvent?, e2: MotionEvent, vx: Float, vy: Float): Boolean {
                if (e1 == null || justLaunched()) return false
                val dx = e2.x - e1.x
                val dy = e2.y - e1.y
                // 只认明确的滑动（避免误触）：主轴位移 > 60px 且明显大于副轴
                if (kotlin.math.abs(dy) > 60 && kotlin.math.abs(dy) > kotlin.math.abs(dx) * 1.4f) {
                    // 上滑 → 下一个台，下滑 → 上一个台（与全屏 ↑↓ 键顺序一致）
                    touchZap(if (dy < 0) 1 else -1)
                    return true
                }
                if (kotlin.math.abs(dx) > 60 && kotlin.math.abs(dx) > kotlin.math.abs(dy) * 1.4f) {
                    // 左滑 → 下一个台，右滑 → 上一个台
                    touchZap(if (dx < 0) 1 else -1)
                    return true
                }
                return false
            }
        })
        playerView.setOnTouchListener { _, event -> detector.onTouchEvent(event) }
    }

    /**
     * 触摸滑动换台：无论当前是否全屏，都切到相邻频道并起播。
     * 复用全屏的 zapChannel（已处理跨分组、左栏同步、预播衔接），
     * 但如果此时列表是展开的，先收起进全屏，避免"台换了但列表还挡着"。
     */
    private fun touchZap(offset: Int) {
        if (!fullscreen) applyFullscreen(true, persist = true)
        zapChannel(offset)
    }

    /**
     * 手机专用横竖屏切换按钮：只在 isPhone 时由 onCreate 调用，电视端完全不碰。
     * 按钮文案显示「点它会切到的方向」——当前竖屏写「横屏」，当前横屏写「竖屏」。
     * 用 setRequestedOrientation 锁定目标方向；Activity 已声明 configChanges，
     * 旋转只走 onConfigurationChanged，播放器不重建、当前频道不中断。
     */
    private fun setupOrientationButton() {
        orientationBtn = findViewById(R.id.orientationBtn)
        orientationBtn.visibility = View.VISIBLE
        refreshOrientationLabel()
        orientationBtn.setOnClickListener {
            if (justLaunched()) return@setOnClickListener
            val toLandscape = UiMode.isPortrait(this)
            requestedOrientation = if (toLandscape)
                ActivityInfo.SCREEN_ORIENTATION_LANDSCAPE
            else
                ActivityInfo.SCREEN_ORIENTATION_PORTRAIT
            // 配置变化回调里会刷新文案；这里兜底立即刷一次，避免个别机型回调延迟
            refreshOrientationLabel(toLandscape = toLandscape)
        }
    }

    /** 刷新方向按钮文案。参数非空时按目标方向算，否则按当前方向反推目标。 */
    private fun refreshOrientationLabel(toLandscape: Boolean? = null) {
        if (!::orientationBtn.isInitialized) return
        val targetLandscape = toLandscape ?: !UiMode.isPortrait(this)
        // 文案 = 点它会切到的方向：目标横屏→写「竖屏」，目标竖屏→写「横屏」
        orientationBtn.text = if (targetLandscape) "竖屏" else "横屏"
    }

    // ---------------------------------------------------------------- 手机投屏（DLNA）

    /** 手机端投屏按钮：电视端整个按钮条 gone，这里只会被 isPhone 调用一次。 */
    private fun setupCastButton() {
        val bar = findViewById<View>(R.id.phoneButtonBar) ?: return
        bar.visibility = View.VISIBLE
        findViewById<View>(R.id.castBtn).setOnClickListener {
            if (justLaunched()) return@setOnClickListener
            openCastPicker()
        }
    }

    /**
     * 打开投屏弹窗：后台扫描 DLNA 设备 → 主线程更新列表 → 点某台把当前频道推过去。
     * 网络扫描全部在 Thread 里跑（4.4 StrictMode 禁止主线程网络），结果回主线程。
     */
    private fun openCastPicker() {
        if (destroyed) return
        castDialog?.dismiss()
        // 当前正在播的那条线路；没播台则提示先选台
        val ch = currentChannel
        val url = ch?.urls?.getOrNull(urlIndex)
        if (ch == null || url.isNullOrBlank()) {
            safeToast("请先播放一个频道再投屏")
            return
        }

        val view = layoutInflater.inflate(R.layout.dialog_cast, null, false)
        val hint = view.findViewById<TextView>(R.id.castHint)
        val progress = view.findViewById<ProgressBar>(R.id.castProgress)
        val list = view.findViewById<RecyclerView>(R.id.castList)
        list.layoutManager = LinearLayoutManager(this)

        val devices = ArrayList<DlnaCaster.Device>()
        class DeviceVH(v: View) : RecyclerView.ViewHolder(v) {
            val text: TextView = v.findViewById(R.id.castDeviceText)
        }
        val adapter = object : RecyclerView.Adapter<DeviceVH>() {
            override fun getItemCount() = devices.size
            override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): DeviceVH =
                DeviceVH(layoutInflater.inflate(R.layout.item_cast_device, parent, false))
            override fun onBindViewHolder(holder: DeviceVH, position: Int) {
                val d = devices[position]
                holder.text.text = d.name
                holder.itemView.setOnClickListener {
                    // 推流放后台，先给个即时反馈（不再重新扫描，直接用缓存的 controlUrl 直投）
                    hint.text = "正在连接 ${d.name}…"
                    progress.visibility = View.VISIBLE
                    Thread {
                        val result = DlnaCaster.play(d, url, ch.displayName.ifEmpty { ch.name })
                        castHandler.post {
                            progress.visibility = View.GONE
                            safeToast(result.message)
                            if (result.ok) castDialog?.dismiss()
                            else hint.text = result.message
                        }
                    }.start()
                }
            }
        }
        list.adapter = adapter

        fun scan() {
            hint.text = "正在搜索同一 WiFi 下的电视…"
            progress.visibility = View.VISIBLE
            list.visibility = View.GONE
            Thread {
                val result = DlnaCaster.discover(this)
                castHandler.post {
                    if (destroyed) return@post
                    progress.visibility = View.GONE
                    devices.clear()
                    devices.addAll(result.devices)
                    adapter.notifyDataSetChanged()
                    list.visibility = if (devices.isEmpty()) View.GONE else View.VISIBLE
                    hint.text = if (result.ok) "发现 ${devices.size} 台设备，点一台开始播放"
                    else "${result.message}（确认手机与电视在同一 WiFi）"
                }
            }.start()
        }

        val dialog = AlertDialog.Builder(this)
            .setView(view)
            .setOnDismissListener { castDialog = null }
            .create()
        castDialog = dialog
        if (runCatching { dialog.show() }.isFailure) {
            castDialog = null
            return
        }
        // 手机竖屏下弹窗宽度贴着屏宽减去边距，避免设备名太长被裁
        val density = resources.displayMetrics.density
        val panelWidth = (resources.displayMetrics.widthPixels - 40f * density).toInt()
            .coerceAtMost((560f * density).toInt())
        dialog.window?.apply {
            setBackgroundDrawable(ColorDrawable(Color.TRANSPARENT))
            addFlags(WindowManager.LayoutParams.FLAG_DIM_BEHIND)
            setDimAmount(0.72f)
            setLayout(panelWidth, WindowManager.LayoutParams.WRAP_CONTENT)
            setGravity(Gravity.CENTER)
        }
        view.findViewById<TextView>(R.id.castCancel).setOnClickListener { dialog.dismiss() }
        view.findViewById<TextView>(R.id.castRescan).setOnClickListener { scan() }

        // 先显示上次扫描到的设备（秒出），再后台刷新
        val cached = DlnaCaster.cachedDevices(this)
        if (cached.isNotEmpty()) {
            devices.addAll(cached)
            adapter.notifyDataSetChanged()
            list.visibility = View.VISIBLE
            hint.text = "上次找到的设备，正在刷新…"
        }
        scan()
    }

    // ---------------------------------------------------------------- 分组 / 频道

    /** 按固定顺序把频道装进分组桶；「收藏」为空时不显示 */
    private fun buildGroups(favoriteNames: Set<String>) {
        val buckets = mutableListOf<GroupBucket>()
        // 影视入口放在左栏最前：channels 为空，selectGroup 会特判为打开独立 Activity。
        // 正式发版（release）默认不显示该模块，debug 测试包才出现（见 BuildConfig.MOVIE_ENABLED）。
        if (com.xiaohei.tv.BuildConfig.MOVIE_ENABLED) {
            buckets.add(GroupBucket(movieGroupName, emptyList()))
        }

        val favs = allChannels.filter { it.name in favoriteNames }
        if (favs.isNotEmpty()) buckets.add(GroupBucket(ChannelGroups.FAVORITE, favs))

        val byGroup = allChannels.groupBy { it.group }
        // 地方频道：清单里以「地方|省份」分组。聚合成一个「地方」入口桶，
        // 省份列表与各省频道留到 buildGroups 末尾单独构建，供右栏二级/三级下钻。
        val localChannels = allChannels.filter { ChannelGroups.isLocal(it.group) }
        localByProvince = localChannels
            .groupBy { ChannelGroups.provinceOf(it.group) }
            .mapValues { (prov, list) ->
                if (prov == "广东") {
                    // 广东：广东/广州/潮州的四字频道按指定顺序置顶（用户要求）
                    list.sortedWith(compareBy({ ChannelGroups.guangdongDisplayKey(it.name) }, { it.name }))
                } else {
                    list.sortedBy { it.name }
                }
            }
        // 省份排序：广东置顶（放在浙江前面），其余按频道数从多到少、再按名称排
        localProvinces = localByProvince.keys
            .sortedWith(compareByDescending<String> { ChannelGroups.provincePriority(it) }
                .thenByDescending { localByProvince[it]?.size ?: 0 }.thenBy { it })
        // 央视系体育频道虽归在「体育」组，用户也要求在「央视」组能看到：
        // 只是往央视桶里多放一份引用（不复制 Channel、不改 allChannels），
        // 这样切台序列 zapList 仍然是每频道一条，收藏/播放记忆也都按频道名走，不受影响。
        val cctvSports = allChannels.filter { it.group == ChannelGroups.SPORTS && ChannelGroups.isCctvSports(it.name) }
        // 戏曲组是聚合视图：戏曲频道仍留在各自主分组，这里只往戏曲桶多放一份引用。
        // 和央视体育的做法一致——不复制、不改 allChannels，切台序列与收藏记忆都不受影响。
        val operas = allChannels.filter { ChannelGroups.isOpera(it.name) }
        // 港澳台体育台（纬来体育台、DAZN体育1 等）同样是聚合视图：
        // 用户要在「体育」组里也能看到它们，同时在「港澳台」原分组照常保留。
        val hkmoSports = allChannels.filter {
            it.group == ChannelGroups.HKMO_TW && ChannelGroups.isHkmoSports(it.name)
        }
        // 环球电视原本归「央视」，用户要求在「港澳台」也能看到：只往港澳台桶
        // 多放一份引用，央视组照常保留，不复制 Channel、不进两次切台序列。
        val cctvMirrorInHkmo = allChannels.filter {
            it.group == ChannelGroups.CCTV && ChannelGroups.isCctvMirrorInHkmo(it.name)
        }
        // 少儿聚合视图：央视 CCTV-14、海外的 Moonbug/PBS Kids/天线宝宝等少儿台
        // 在原分组照常保留，另外往「少儿」桶多放一份引用。不复制 Channel、不改切台序列。
        val kidsMirror = allChannels.filter { ChannelGroups.isKids(it.name) }
        for (g in ChannelGroups.ORDER.filter { it != ChannelGroups.FAVORITE }) {
            var list = if (g == ChannelGroups.LOCAL) localChannels else (byGroup[g] ?: emptyList()).toList()
            if (g == ChannelGroups.CCTV && cctvSports.isNotEmpty()) {
                // 央视体育台（CCTV-5/5+ 等）归位到数字序列：
                // 合并后按央视展示键排序，让 CCTV-5 紧跟 4、5+ 紧跟 5，而不再堆到末尾。
                list = (list + cctvSports)
                    .distinctBy { it.name }
                    .sortedBy { ChannelGroups.cctvDisplayKey(it.name) }
            }
            if (g == ChannelGroups.OPERA && operas.isNotEmpty()) {
                // 按 operaNames 的顺序排列（梨园频道第一位，用户指定）
                list = (list + operas).distinctBy { it.name }
                    .sortedBy { ChannelGroups.operaOrder(it.name) }
            }
            if (g == ChannelGroups.KIDS && kidsMirror.isNotEmpty()) {
                // 原分组的少儿台接在 vbskycn 少儿源之后：先看直播少儿台，
                // 再看到 CCTV-14 / 海外少儿台，原分组里的位置一个都不动。
                // 浙江少儿按用户要求紧跟 CCTV-14（从原位置移出，插到镜像里的 CCTV-14 之后）。
                val zhejiangKids = list.filter { it.name == "浙江少儿" }
                val rest = list.filter { it.name != "浙江少儿" }
                val merged = (rest + kidsMirror).distinctBy { it.name }.toMutableList()
                val cctv14Index = merged.indexOfFirst { it.name == "CCTV-14" }
                if (cctv14Index >= 0) {
                    merged.addAll(cctv14Index + 1, zhejiangKids)
                } else {
                    merged.addAll(0, zhejiangKids)
                }
                list = merged.toList()
            }
            if (g == ChannelGroups.SPORTS && hkmoSports.isNotEmpty()) {
                // 港澳台体育台接在本地体育台之后：一次把体育看全，
                // 也不打乱原有体育组的排序（天津体育、爱体育等仍在前面）。
                list = (list + hkmoSports).distinctBy { it.name }
            }
            if (g == ChannelGroups.HKMO_TW && cctvMirrorInHkmo.isNotEmpty()) {
                // 环球电视插在凤凰中文之后：前面几个是用户指定靠前的常用台，不挤占；
                // 比放在末尾好找。央视组仍保留它，这里只是多一份展示引用。
                // 凤凰中文下面已经接了凤凰资讯时，就顺延到凤凰资讯之后，
                // 免得把凤凰两兄弟拆开。
                val mutable = list.toMutableList()
                val anchor = mutable.indexOfFirst { it.name == "凤凰资讯" }
                    .takeIf { it >= 0 }
                    ?: mutable.indexOfFirst { it.name == "凤凰中文" }
                mutable.addAll(if (anchor >= 0) anchor + 1 else mutable.size, cctvMirrorInHkmo)
                list = mutable.distinctBy { it.name }
            }
            if (list.isEmpty()) continue
            buckets.add(GroupBucket(g, list))
        }
        // 清单自带的分组名（不在固定顺序里的自定义分组）兜底追加，避免丢频道。
        // 「地方|省份」已在上面聚合进「地方台」桶，这里跳过，避免每个省都单列一组。
        for ((g, list) in byGroup) {
            if (g in ChannelGroups.ORDER || ChannelGroups.isLocal(g) || list.isEmpty()) continue
            buckets.add(GroupBucket(g, list))
        }
        groups = buckets
        // 离开「地方」分组或清单重建时重置下钻态
        if (groups.getOrNull(groupIndex)?.name != ChannelGroups.LOCAL) localProvince = null

        groupAdapter.submit(
            buckets.map { GroupEntry(it.name, if (it.name == movieGroupName) -1 else it.channels.size) },
            groupIndex.coerceIn(0, (buckets.size - 1).coerceAtLeast(0))
        )
    }

    /**
     * 渲染右栏。
     *
     * 地方台＝两列并排：地区列（省份）＋ 频道列（该省频道），两列同时可见，
     * 焦点在地区列上下移动时频道列自己跟着换，不再「一列顶掉一列」。
     * 其他分组＝地区列整列收起，频道列独占，观感和旧版完全一致。
     *
     * 地区项是伪 Channel（group=provinceMarker、urls 为空），不会进播放/切台/收藏。
     */
    private fun renderRightPane() {
        val bucket = groups.getOrNull(groupIndex) ?: return
        // 「电影轮播」和「地方台」不显示台标：轮播源多是虎牙/YY 转流，台标基本是错的；
        // 地方台大量小频道没有台标，一列下来又空又乱。这两组只留文字。
        val hideLogo = bucket.name == ChannelGroups.MOVIE_ROTATION || bucket.name == ChannelGroups.LOCAL
        val local = bucket.name == ChannelGroups.LOCAL
        updateColumnsForFocus()
        if (local) {
            val provs = localProvinces.map { name ->
                Channel(
                    name = name,
                    group = provinceMarker,
                    logo = "",
                    urls = emptyList(),
                    subtitle = "${localByProvince[name]?.size ?: 0} 个频道",
                    // 列宽只有面板的 38%，再挂「地区」两个字会把「内蒙古地区」挤成省略号；
                    // 标题行已经写明这是地区列，这里只留省名，一眼看清
                    displayName = name
                )
            }
            provinceCursor = if (provs.isEmpty()) 0
            else provinceCursor.coerceIn(0, provs.size - 1)
            provinceAdapter.submit(provs, emptySet(), hideLogo = true)
            // 第三列显示哪个省：已下钻就用下钻的那个，否则跟地区列当前高亮走
            val cur = localProvince ?: provs.getOrNull(provinceCursor)?.name
            val list = localByProvince[cur].orEmpty()
            channelTitle.text = if (cur == null) getString(R.string.channel_list_title)
            else "$cur · ${list.size} 个频道"
            channelAdapter.submit(list, store.favorites, hideLogo)
        } else {
            channelTitle.text = getString(R.string.channel_list_title)
            channelAdapter.submit(bucket.channels, store.favorites, hideLogo)
        }
    }

    /**
     * 地方台的「第二、三列」什么时候出现——焦点一落在「地方台」分组项就展开。
     *
     * 借鉴小黑HD：左侧选中「地方频道」分类的那一刻，地区列和频道列就并排铺开，
     * 不用再先把焦点挪进第二列。电视上用方向键把焦点移到「地方台」即弹出；
     * 手机上点一下「地方台」同样是进组即展开，再点第二列地区，第三列换成该省频道。
     * 左栏宽度已钉死，面板放宽时第一列完全不动。
     */
    private fun updateColumnsForFocus() {
        val show = inLocalGroup()
        applyPanelWidth(show)
        setProvinceColumnVisible(show)
    }

    /**
     * 第二列（地区列）显隐。
     * 标题权重跟着一起改：两列时频道标题按 62% 对齐频道列，单列时铺满整行，
     * 否则普通分组的「频道列表」会偏到右边、留下一段空白。
     */
    private fun setProvinceColumnVisible(show: Boolean) {
        if (!::provinceList.isInitialized) return
        val v = if (show) View.VISIBLE else View.GONE
        if (provinceList.visibility == v) return
        provinceList.visibility = v
        provinceTitle.visibility = v
        provinceDivider.visibility = v
        (channelTitle.layoutParams as? LinearLayout.LayoutParams)?.let { lp ->
            val target = if (show) 62f else 1f
            if (lp.weight != target) {
                lp.weight = target
                channelTitle.layoutParams = lp
            }
        }
    }

    /** 切换左栏选中分组，右栏即时刷新 */
    private fun selectGroup(index: Int) {
        if (groups.isEmpty()) return
        val changed = index != groupIndex
        groupIndex = index.coerceIn(0, groups.size - 1)
        val bucket = groups[groupIndex]
        // 影视哨兵组：不切右栏、不预热、不自动进入。
        // 方向键翻组经过这里只是普通高亮；真正进入影视页只由 OK / 触摸点击触发
        // （见 handleOkShort 与 groupAdapter 点击回调），避免翻组时被弹出去。
        if (bucket.name == movieGroupName) {
            groupAdapter.setSelected(groupIndex)
            channelAdapter.submit(emptyList(), store.favorites)
            updateColumnsForFocus()
            return
        }
        groupAdapter.setSelected(groupIndex)
        // 每次进入「地方」组都从地区列开头；切到别的组则清空下钻态
        if (bucket.name == ChannelGroups.LOCAL) {
            if (changed) {
                localProvince = null
                // 停在「正在播的台」所在的地区，找不到就用第一个（频道最多的那个）
                val idx = localProvinces.indexOfFirst { prov ->
                    localByProvince[prov].orEmpty().any { it.name == currentChannel?.name }
                }
                provinceCursor = if (idx >= 0) idx else 0
            }
        } else {
            localProvince = null
            provinceCursor = 0
        }
        renderRightPane()
        pendingChannelPos = -1
        refreshHintForCurrentGroup()
        // 若当前播放台属于该组，滚到它（地区列阶段不强定位）
        if (localProvince != null || bucket.name != ChannelGroups.LOCAL) {
            val pos = channelAdapter.positionOf(currentChannel?.name ?: "")
            if (pos >= 0) channelList.scrollToPosition(pos)
        }
        // 焦点还在左栏时不要预热：用户此刻只是在 央视/卫视 之间翻分组，
        // 预热会把一条用不上的流拉起来，和正在播的台抢带宽，正是「一切分组就卡」的来源。
        // 按 → 进入右栏时 enterChannels() 会重新排预热。
        if (!focusInGroups) scheduleWarmUp()
    }

    /**
     * 地方台的「进 / 退」——按键语义与发版完全一致，只是第二列不再被顶掉：
     * - 传省名＝下钻：第三列换成该省频道，焦点落到第三列首项（就是发版的「OK 下钻」）
     * - 传 null＝退回：地区列原地不动，焦点回到地区列（就是发版的「← 返回省份列表」）
     */
    private fun drillProvince(province: String?) {
        if (province == null) {
            // 退回地区列：第三列继续显示当前高亮省份（两列本来就并排，内容不用变）
            localProvince = null
            renderRightPane()
            pendingChannelPos = -1
            refreshHintForCurrentGroup()
            if (isPhone) return
            focusProvinceAt(provinceCursor)
            return
        }
        localProvince = province
        val idx = localProvinces.indexOf(province)
        if (idx >= 0) provinceCursor = idx
        renderRightPane()
        pendingChannelPos = -1
        channelList.scrollToPosition(0)
        refreshHintForCurrentGroup()
        // 手机是触摸操作，没有焦点的概念，抢焦点只会在首项上闪一个白框
        if (isPhone) return
        handler.postDelayed({
            if (destroyed) return@postDelayed
            if (channelAdapter.size() > 0) focusChannelAt(0)
        }, 16)
    }

    /** 焦点进入右栏（「向右展开」）：地方台先落第二列（地区），其他分组直接落频道列 */
    private fun enterChannels() {
        if (groups.isEmpty()) return
        val bucket = groups[groupIndex]
        focusInGroups = false
        if (bucket.name == ChannelGroups.LOCAL) {
            enterProvinces()
            return
        }
        if (bucket.channels.isEmpty()) return
        channelList.requestFocus()
        var pos = channelAdapter.positionOf(currentChannel?.name ?: "")
        if (pos < 0) pos = 0
        pendingChannelPos = -1
        focusChannelAt(pos)
        scheduleWarmUp()
    }

    /**
     * 焦点进第二列（地区）。
     * 第三列此时已经显示了当前高亮省份的频道，所以「进地区列」这一个动作
     * 就等于用户要的「主动弹出第三列」——不用再按 OK 才刷出来。
     */
    private fun enterProvinces() {
        if (localProvinces.isEmpty()) return
        if (provinceAdapter.size() == 0) renderRightPane()
        // 焦点进到第二列：第三列这时候才并排展开（面板同时放宽，左侧分组列宽度不动）
        updateColumnsForFocus()
        val pos = provinceCursor.coerceIn(0, (provinceAdapter.size() - 1).coerceAtLeast(0))
        focusProvinceAt(pos)
        scheduleWarmUp()
    }

    /** 把焦点落到地区列第 index 项 */
    private fun focusProvinceAt(index: Int) {
        val lm = provinceList.layoutManager as? LinearLayoutManager
        if (lm != null) {
            val first = lm.findFirstVisibleItemPosition()
            val last = lm.findLastVisibleItemPosition()
            if (index < first || index > last || first == RecyclerView.NO_POSITION) {
                lm.scrollToPositionWithOffset(index, provinceList.height / 3)
            }
        }
        // 焦点还没进过这一列时才让 RecyclerView 自己接住，避免每次移动都先跳到首项
        if (provinceList.findFocus() == null) provinceList.requestFocus()
        if (tryFocusProvince(index)) return
        // 刚滚过、或刚从 GONE 变 VISIBLE，目标当帧还没布局：退一帧再试
        handler.postDelayed({ if (!destroyed) tryFocusProvince(index) }, 16)
        handler.postDelayed({ if (!destroyed) tryFocusProvince(index) }, 48)
    }

    private fun tryFocusProvince(index: Int): Boolean =
        provinceList.findViewHolderForAdapterPosition(index)?.itemView?.requestFocus() == true

    /**
     * 地区列上下移动：焦点始终留在第二列，第三列实时跟着换成该省频道。
     * 这里只重刷第三列（另一个 RecyclerView），第二列一项都不动，所以焦点不会丢。
     */
    private fun moveProvinceFocus(offset: Int) {
        val n = provinceAdapter.size()
        if (n == 0) return
        val next = ((focusedProvincePosition() + offset) % n + n) % n
        provinceCursor = next
        previewProvince(next)
        focusProvinceAt(next)
    }

    /** 第三列预览：只更新频道列，地区列保持原样 */
    private fun previewProvince(index: Int) {
        val name = localProvinces.getOrNull(index) ?: return
        val list = localByProvince[name].orEmpty()
        channelTitle.text = "$name · ${list.size} 个频道"
        channelAdapter.submit(list, store.favorites, hideLogo = true)
        pendingChannelPos = -1
    }

    private fun focusedProvincePosition(): Int {
        val v = provinceList.focusedChild ?: return provinceCursor
        val p = provinceList.getChildAdapterPosition(v)
        return if (p >= 0) p else provinceCursor
    }

    /**
     * 把焦点直接落到「当前正在播放的频道」上（跨分组也能找到）。
     *
     * 用在所有「回到频道列表」的入口：冷启动、从设置页/后台返回、全屏唤出列表。
     * 用户在这些场景的第一诉求是「继续看刚才那个台」，焦点就该在它上面——
     * 这样按 OK 是对当前台操作，按 ↑↓ 从当前台开始切，不用再满列表找一遍。
     *
     * 分组不在当前台所在组时先切过去（selectGroup 会把右栏换成那一组），
     * 再走 enterChannels 定位到该台；找不到该台（清单变更等）时退回原逻辑，不抢焦点。
     */
    private fun focusOnPlayingChannel() {
        val ch = currentChannel ?: return
        val gi = groups.indexOfFirst { bucket -> bucket.channels.any { it.name == ch.name } }
        if (gi < 0) return
        if (gi != groupIndex) selectGroup(gi)
        enterChannels()
    }

    /**
     * 焦点回到左栏（「收起」）。
     * 地方台仍保持展开——借鉴小黑HD，焦点在「地方台」分组项上时地区列+频道列就并排铺着；
     * 只有切到别的分组，updateColumnsForFocus 才会把这两列收起。
     */
    private fun backToGroups() {
        focusInGroups = true
        pendingChannelPos = -1
        groupList.requestFocus()
        focusGroupAt(groupIndex)
        // 延后一帧再收第三列：全屏唤列表的路径是「先 backToGroups 再 enterChannels」，
        // 同一帧里连调两次，立刻收会让面板宽度闪一下
        handler.post {
            if (!destroyed) updateColumnsForFocus()
        }
    }

    private fun focusGroupAt(index: Int) {
        groupFocusTask?.let { handler.removeCallbacks(it) }
        groupList.scrollToPosition(index)
        // 先立刻抢焦点：绝大多数时候目标就在屏内、ViewHolder 已存在，
        // 删掉原来固定的 30ms 等待，连按分组时反白/右栏跟随才是即时的。
        if (groupList.findViewHolderForAdapterPosition(index)?.itemView?.requestFocus() == true) return
        // 只有刚 scrollToPosition、目标尚未布局时才退一帧兜底；
        // 统一挂在主线程 Handler 上，onDestroy 才能随 removeCallbacksAndMessages 一并撤掉。
        val task = Runnable {
            if (!destroyed) groupList.findViewHolderForAdapterPosition(index)?.itemView?.requestFocus()
        }
        groupFocusTask = task
        handler.postDelayed(task, 16)
    }

    private fun focusChannelAt(index: Int) {
        focusChannelTask?.let { handler.removeCallbacks(it) }
        // 只在目标不在可视范围内时滚动，并让它落在偏上位置（留出后续 ↑↓ 的空间）。
        // 直接 scrollToPosition 会让目标贴边，回绕到列表开头时还会算错位置。
        val lm = channelList.layoutManager as? LinearLayoutManager
        if (lm != null) {
            val first = lm.findFirstVisibleItemPosition()
            val last = lm.findLastVisibleItemPosition()
            if (index < first || index > last || first == RecyclerView.NO_POSITION) {
                lm.scrollToPositionWithOffset(index, channelList.height / 3)
            }
        }
        // 目标已在屏内就直接给焦点，省掉固定 30ms；滚动后尚未布局时才退一帧兜底。
        // 这里必须按 position 精确取 ViewHolder，不能用 getChildAt(0) 抢错项。
        if (channelList.findViewHolderForAdapterPosition(index)?.itemView?.requestFocus() == true) return
        val task = Runnable {
            if (destroyed) return@Runnable
            val vh = channelList.findViewHolderForAdapterPosition(index)
            val target = vh?.itemView ?: channelList.getChildAt(0)
            target?.requestFocus()
        }
        focusChannelTask = task
        handler.postDelayed(task, 16)
    }

    private fun focusedChannel(): Channel? {
        when (laneNow()) {
            // 焦点在分组列：没有「选中的频道」，当前台就是唯一的对象
            0 -> return currentChannel
            // 焦点在地区列：这一格代表一个地区，OK 是进入，不是播放
            1 -> return null
        }
        return channelAdapter.channelAt(focusedChannelPosition()) ?: currentChannel
    }

    private fun focusedChannelPosition(): Int {
        val focused = channelList.focusedChild
        if (focused != null) {
            val pos = channelList.getChildAdapterPosition(focused)
            if (pos >= 0) return pos
        }
        // 焦点意外丢失时用「上次目标位置」或「正在播放的台」兜底，别复位到 0 导致跳台
        if (pendingChannelPos >= 0) return pendingChannelPos
        val playing = channelAdapter.positionOf(currentChannel?.name ?: "")
        return if (playing >= 0) playing else 0
    }

    private fun moveGroupFocus(offset: Int) {
        val n = groups.size
        if (n == 0) return
        val next = ((groupIndex + offset) % n + n) % n
        selectGroup(next)
        focusGroupAt(next)
    }

    private fun moveChannelFocus(offset: Int) {
        val n = channelAdapter.size()
        if (n == 0) return
        // 连按方向键时 30ms 内的焦点任务还没落地，用上次的目标位置做基准，避免漏格
        val now = SystemClock.uptimeMillis()
        val base = if (pendingChannelPos >= 0 && now - pendingChannelAt < 400) {
            pendingChannelPos
        } else {
            focusedChannelPosition()
        }
        val next = ((base + offset) % n + n) % n
        pendingChannelPos = next
        pendingChannelAt = now
        // 只移动高亮，不自动播放：等用户按 OK 确认后再切台，
        // 避免一路按方向键时把中间每一台都拉起来缓冲
        focusChannelAt(next)
        scheduleWarmUp()
    }

    // ---------------------------------------------------------------- 预热（焦点停稳就预播）
    // 切台慢的一大半不在解码，而在「新台那条流要从零建立、取清单、取分片」。
    // 这些都发生在按下 OK 之后，用户看到的就是黑屏等待。
    //
    // 但焦点停在某个台上时，用户下一步十有八九就是播它。所以焦点停稳 220ms 后，
    // 就让静音的预播播放器把这个台真正拉起来缓冲（不是只探一下连接，而是完整起流）。
    // 等真正按下 OK 时，数据已经在内存里，只换画面不重建流。
    //
    // 只在列表界面做，全屏时不掺和——那时预播该留给「下一个台」。

    private val warmTask = Runnable { warmUpFocusedChannel() }

    private fun scheduleWarmUp() {
        handler.removeCallbacks(warmTask)
        if (fullscreen || panelOpen) return
        // 保守档把列表悬停预热放慢一点：快速刷频道时不至于每划过一个台就重建一路解码器。
        // 只是延迟变化，预热本身仍在，点台的起播链路没动。
        handler.postDelayed(warmTask, if (conservative) 500L else 220L)
    }

    private fun warmUpFocusedChannel() {
        if (destroyed || !resumed || panelOpen) return
        // 焦点停在地区列：第三列只是预览，用户还没挑定哪个台，预热带宽全浪费
        if (laneNow() == 1) return
        // 必须按「频道列实际显示的内容」取台：地方台时 group.channels 是全部省的合集，
        // 下标和第三列对不上，用旧写法会预热到一个完全不相干的台
        val ch = channelAdapter.channelAt(focusedChannelPosition()) ?: return
        if (ch.name == currentChannel?.name) return
        // 电台不走预播：槽里音轨是禁用的，纯音频流永远 READY 不了
        if (ch.isAudio) return
        // 电影轮播源会 302 到虎牙，同 IP 并发两条会被限流，悬停预热一律跳过
        if (skipPrebuffer(ch)) return
        // 已经有槽在缓冲它了（可能是方向预测提前备的），别把现成数据丢掉
        if (preSlots.any { it.channel?.name == ch.name }) return
        val url = primaryUrl(ch) ?: return
        val slot = preSlots.firstOrNull { it.channel == null } ?: preSlots.firstOrNull() ?: return
        startPrebuffer(slot, ch, url)
    }

    /**
     * 首选线路：上次真正出过图的那条优先，其次源里第一条非 IPv6、非「卡过」的线路。
     * 慢线只在没有别的选择时才被拿出来，保证预播不会又把用户送进同一条会卡的线。
     */
    private fun primaryUrl(ch: Channel): String? {
        val slow = slowUrlFor(ch.name)
        goodUrlFor(ch.name)?.takeIf { it != slow && ch.urls.contains(it) && !store.isDeadLine(it) }?.let { return it }
        ch.urls.firstOrNull { it != slow && !it.contains("://[") && !store.isDeadLine(it) }?.let { return it }
        return ch.urls.firstOrNull()
    }

    /**
     * 全屏播放时用上下键直接切台。
     *
     * 顺序按「收藏 → 央视 → 卫视 → 港澳台」拼接成一条全台序列循环，
     * 这样从央视最后一个台继续按 ↓ 会自然进到卫视，符合看电视的习惯；
     * 跨分组时同步把左栏选中项与右栏列表切过去，保证之后按返回唤出列表时
     * 看到的还是当前这个台所在的组。
     */
    private fun zapChannel(offset: Int) {
        if (groups.isEmpty()) return
        val flat = zapChannels()
        if (flat.isEmpty()) return
        // 记住切台方向：下次预播就按这个方向猜「下一个台」，连按 ↓ 时会一路命中
        if (offset != 0) lastZapDir = if (offset > 0) 1 else -1
        val cur = currentChannel
        val idx = flat.indexOfFirst { it.name == cur?.name }
        val next = if (idx < 0) {
            if (offset >= 0) 0 else flat.size - 1
        } else {
            ((idx + offset) % flat.size + flat.size) % flat.size
        }
        val target = flat[next]
        val gi = groups.indexOfFirst { b -> b.channels.any { it.name == target.name } }
        if (gi >= 0 && gi != groupIndex) selectGroup(gi)
        playChannel(target)
    }

    // ---------------------------------------------------------------- 全屏

    private fun toggleFullscreen() {
        applyFullscreen(!fullscreen, persist = true)
        // 只有进全屏才需要顶部 OSD；回到列表时面板自己带信息，OSD 会压在面板上
        if (fullscreen) showInfo()
        if (fullscreen) {
            safeToast("全屏播放：↑↓ 切台，← → 或返回打开频道列表")
        } else {
            safeToast("已显示频道列表")
        }
    }

    /** 从全屏唤出列表：焦点直接落在正在播的台上，省得用户再找一遍 */
    private fun showListOnCurrentChannel() {
        applyFullscreen(false, persist = false)
        // applyFullscreen(false) 内部会 backToGroups() 把焦点放到左栏；
        // 这里再统一拉回当前播放频道（含跨分组定位），覆盖「全屏切台后所在组变了」的情况。
        focusOnPlayingChannel()
    }

    /**
     * 打开设置页。
     *
     * 打开前先把 OSD 收掉：设置页要停留一会儿，回来时如果顶部还挂着一条
     * 离开前的台名，会让人以为「刚才那个台已经播了这么久」。
     */
    /**
     * 「确认」键不只有 DPAD_CENTER：
     *   标准遥控器 → DPAD_CENTER；部分蓝牙遥控（极米、坚果一类）报 ENTER；
     *   第三方遥控/手柄 → BUTTON_A、BUTTON_SELECT；带数字键盘的遥控 → NUMPAD_ENTER。
     * 少认一个，那台机器上就是「方向能动、按 OK 没反应」。
     */
    private fun isOkKey(code: Int): Boolean = RemoteKeys.isOk(code)

    /**
     * 各品牌遥控器的「菜单 / 设置」键对不上号，这里把常见的都认下来：
     *   MENU                    标准菜单键（小米、当贝、多数盒子）
     *   SETTINGS                部分电视把「设置」键直接送到应用（海信、创维某些型号）
     *   TV_CONTENTS_MENU        「主菜单」（索尼、飞利浦）
     *   TV_MEDIA_CONTEXT_MENU   「选项 / 更多」（同上）
     *   INFO                    部分老遥控器的「信息」键就是菜单复用键
     *   PROG_RED..BLUE          彩色键：不少机顶盒把菜单做在红键上
     * 只收这些「在本应用里本来没有语义」的键，绝不和方向 / OK / 返回抢键。
     */
    private fun isSettingsKey(code: Int): Boolean = RemoteKeys.isSettings(code)

    private fun openSettings() {
        handler.removeCallbacks(hideInfo)
        infoBar.visibility = View.GONE
        startActivity(Intent(this, SettingsActivity::class.java))
    }

    /**
     * 频道列表弹出、焦点停在频道行时按菜单键：手动挑一条线路。
     *
     * 只在「有真实线路」的频道上接管菜单键；分组列、地区列、全屏、分集、书架
     * 仍然保持原来的「菜单＝进设置」，不抢已有语义。
     */
    private fun openSourcePicker(ch: Channel) {
        if (destroyed || ch.urls.isEmpty()) return
        sourceDialog?.dismiss()
        val currentUrl = if (ch.name == currentChannel?.name)
            ch.urls.getOrNull(urlIndex) else goodUrlFor(ch.name)
        val checked = ch.urls.indexOf(currentUrl).takeIf { it >= 0 } ?: 0

        // 宽度只按文字量取：标题与最长线路文本里较宽的那个，不再按屏幕百分比占半屏
        val density = resources.displayMetrics.density
        val titleText = "${ch.displayName.ifEmpty { ch.name }} · 手动换源"
        val titlePaint = Paint().apply { textSize = 20f * density }
        val linePaint = Paint().apply { textSize = resources.getDimension(R.dimen.text_channel) }
        val widestLine = "线路 ${ch.urls.size}/${ch.urls.size}（当前）"
        // 线路行左右各 16dp padding
        val lineMinWidth = (linePaint.measureText(widestLine) + 32f * density).toInt()
        // 底部「刷新当前线路」+「取消」两个按钮的固定宽度，窄面板不能把它裁掉
        val buttonsMinWidth = 240f * density
        val contentWidth = maxOf(
            titlePaint.measureText(titleText),
            lineMinWidth.toFloat(),
            buttonsMinWidth
        )
        // 面板左右各 26dp padding，再留 8dp 余量
        val panelWidth = (contentWidth + 60f * density).toInt()
            .coerceAtMost(resources.displayMetrics.widthPixels - 16)

        // 和主面板同一块磨砂玻璃、同一套焦点描边；不再用系统默认白框
        val view = layoutInflater.inflate(R.layout.dialog_source, null, false)
        view.findViewById<TextView>(R.id.sourceTitle).text = titleText
        val list = view.findViewById<RecyclerView>(R.id.sourceList)
        list.layoutManager = LinearLayoutManager(this)

        // 线路行：只显示序号与总数，不暴露具体源地址；当前那条明确标出
        class LineVH(v: View) : RecyclerView.ViewHolder(v) {
            val text: TextView = v.findViewById(R.id.sourceLineText)
        }
        val adapter = object : RecyclerView.Adapter<LineVH>() {
            override fun getItemCount() = ch.urls.size
            override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): LineVH =
                LineVH(layoutInflater.inflate(R.layout.item_source_line, parent, false))
            override fun onBindViewHolder(holder: LineVH, position: Int) {
                holder.text.text = "线路 ${position + 1}/${ch.urls.size}" +
                    if (position == checked) "（当前）" else ""
                // 各行按最长那条文字取齐，面板宽度才不会忽宽忽窄
                holder.text.minWidth = lineMinWidth
                holder.text.isActivated = position == checked
                holder.itemView.setOnClickListener {
                    sourceDialog?.dismiss()
                    sourceDialog = null
                    applyManualLine(ch, position)
                }
                // RecyclerView 到底后不会自己把焦点交给外面的按钮，手动接一下
                holder.itemView.setOnKeyListener { _, keyCode, event ->
                    if (event.action == KeyEvent.ACTION_DOWN &&
                        keyCode == KeyEvent.KEYCODE_DPAD_DOWN && position == ch.urls.size - 1
                    ) {
                        view.findViewById<TextView>(R.id.sourceRefresh).requestFocus()
                        true
                    } else false
                }
            }
        }
        list.adapter = adapter

        val dialog = AlertDialog.Builder(this)
            .setView(view)
            .setOnDismissListener { sourceDialog = null }
            .create()
        sourceDialog = dialog
        if (runCatching { dialog.show() }.isFailure) {
            sourceDialog = null
            return
        }
        dialog.window?.apply {
            setBackgroundDrawable(ColorDrawable(Color.TRANSPARENT))
            addFlags(WindowManager.LayoutParams.FLAG_DIM_BEHIND)
            setDimAmount(0.72f)
            setLayout(panelWidth, WindowManager.LayoutParams.WRAP_CONTENT)
            // 贴屏幕右侧，不再居中
            setGravity(Gravity.END or Gravity.CENTER_VERTICAL)
        }
        view.findViewById<TextView>(R.id.sourceCancel).setOnClickListener { dialog.dismiss() }
        val refreshBtn = view.findViewById<TextView>(R.id.sourceRefresh)
        refreshBtn.setOnClickListener {
            dialog.dismiss()
            refreshLine(ch, checked)
        }
        // 从刷新按钮按上，回到当前线路那一行；找不到就落到列表最后一行
        refreshBtn.setOnKeyListener { _, keyCode, event ->
            if (event.action == KeyEvent.ACTION_DOWN && keyCode == KeyEvent.KEYCODE_DPAD_UP) {
                val target = list.findViewHolderForAdapterPosition(checked)?.itemView
                    ?: list.getChildAt(list.childCount - 1)
                target?.requestFocus()
                true
            } else false
        }
        list.post { list.getChildAt(checked)?.requestFocus() }
    }

    /** 手动选中某条线路：记住它、排到队首，并立刻用它起播 */
    private fun applyManualLine(ch: Channel, index: Int) {
        val url = ch.urls.getOrNull(index) ?: return
        // 内存表也要同步，否则切到别的台时 buildLineOrder 仍会读旧的好线
        rememberGoodLine(ch.name, url)
        slowLine.remove(ch.name)
        store.clearSlowLine(ch.name)
        store.clearDeadLine(url)
        safeToast("${ch.name} · 已选线路 ${index + 1}/${ch.urls.size}")
        if (ch.name == currentChannel?.name) {
            // 正在播的就是这个台：不能走 playChannel 的同台短路，直接换 URL 重连。
            // 预播槽里可能还装着这个台的旧线路；不撤掉的话 playCurrentUrl 会把它当
            // 「已备好」热切过去，syncUrlIndexFromPre 又把 urlIndex 改回旧线，
            // 表现就是选了新线路却仍在走原来那条慢源。按台名作废同名槽，再起播新线。
            dropPrebufferFor(ch.name)
            lineOrder = listOf(index) + ch.urls.indices.filter { it != index }
            orderPos = 0
            urlIndex = index
            autoTries = 0
            // 重绘频道行，让第二行的「线路几」跟着手动选择更新
            channelAdapter.setPlaying(ch.name)
            // 手动换源是用户明确指定，跳过极快连按时的 120ms 合并延迟，立刻起播
            playCurrentUrl(immediate = true)
            showInfo()
        } else {
            // 还没在播：先落好偏好，playChannel 会把它排到第一条。
            playChannel(ch)
        }
    }

    /**
     * 换到下一条线路，不把当前这条记成慢线。
     *
     * 只在「已出声但画面一直不来」的兜底里使用；普通卡顿不再自动换线。
     */
    private fun switchToNextLine(ch: Channel): Boolean {
        if (lineOrder.isEmpty()) buildLineOrder(ch)
        if (lineOrder.size < 2) return false
        orderPos = (orderPos + 1) % lineOrder.size
        urlIndex = lineOrder[orderPos]
        dropPrebufferFor(ch.name)
        playCurrentUrl(immediate = true)
        showInfo()
        return true
    }

    /**
     * 刷新当前线路：台和线路都不换，只丢掉旧连接重新起播。
     *
     * 和「手动换源」的区别是不改用户选择，只把这条流重新拉一遍；同样要先作废
     * 同名预播槽，否则 refresh 会被槽里的旧连接热切回去，等于没刷。
     */
    private fun refreshLine(ch: Channel, index: Int) {
        val url = ch.urls.getOrNull(index) ?: return
        rememberGoodLine(ch.name, url)
        slowLine.remove(ch.name)
        store.clearSlowLine(ch.name)
        store.clearDeadLine(url)
        safeToast("正在刷新线路 ${index + 1}/${ch.urls.size}")
        if (ch.name == currentChannel?.name) {
            dropPrebufferFor(ch.name)
            lineOrder = listOf(index) + ch.urls.indices.filter { it != index }
            orderPos = 0
            urlIndex = index
            autoTries = 0
            channelAdapter.setPlaying(ch.name)
            playCurrentUrl(immediate = true)
            showInfo()
        } else {
            playChannel(ch)
        }
    }

    /** 打开影视模块（独立 Activity，海报墙 + 用户自填片源，与直播播放器互不干扰） */    private fun openMovie() {
        // 正式发版关闭影视模块：即使有残留调用也不弹出去
        if (!com.xiaohei.tv.BuildConfig.MOVIE_ENABLED) return
        if (justLaunched()) return
        handler.removeCallbacks(hideInfo)
        infoBar.visibility = View.GONE
        startActivity(Intent(this, MovieActivity::class.java))
    }

    /**
     * 列表面板与它下面那层压暗永远同进同出。
     * 单独藏一个就会露馅：要么面板没了还留着一层灰，要么玻璃直接叠在亮画面上。
     */
    private fun setListPanelVisible(visible: Boolean) {
        listPanel.visibility = if (visible) View.VISIBLE else View.GONE
        listScrim.visibility = if (visible) View.VISIBLE else View.GONE
    }

    private fun applyFullscreen(on: Boolean, persist: Boolean) {
        fullscreen = on
        // 列表一旦重新出现，「隐藏列表后双击退出」的窗口就作废
        if (!on) lastBackExitAt = 0L
        setListPanelVisible(!on)
        if (persist) store.fullscreen = on
        if (on) {
            // 进全屏＝准备一口气看下去：提前把「下一个台」拉起来，第一次 ↓ 就能秒切
            schedulePrebufferNext()
            return
        }
        // 退出全屏：列表自带频道信息，OSD 必须收起，否则会和面板标题叠在一起
        handler.removeCallbacks(hideInfo)
        infoBar.visibility = View.GONE
        backToGroups()
        // 列表里不需要「下下个台」了，重排一次把第二槽的流量省下来
        schedulePrebufferNext()
    }

    // ---------------------------------------------------------------- 加载

    private fun loadChannels() {
        loadedKey = store.sourceKey
        loadingBar.visibility = View.VISIBLE
        val t0 = SystemClock.uptimeMillis()
        Thread {
            // 远端节目单先落定：播客那几行是频道列表的一部分，
            // 等列表建好再插进来就得重排 UI。读的是本地缓存（几 KB），不联网。
            podcastDir.applyCache()
            val loaded = try {
                store.loadChannels()
            } catch (e: Exception) {
                emptyList()
            }
            runOnUiThread {
                if (destroyed || isFinishing) return@runOnUiThread
                Log.i("XiaoHeiTV", "channelsLoaded +${SystemClock.uptimeMillis() - t0}ms ${loaded.size} 频道")
                loadingBar.visibility = View.GONE
                // 播客节目单：内置清单 + GitHub 上的远端目录（启动时合并）。
                // 一档节目就是列表里的一行，分集等打开面板再拉。
                // 它排在视频源之后，且切台序列里会被排除，所以不影响原有频道顺序与切台。
                allChannels = loaded + catalogChannels()
                if (allChannels.isEmpty()) {
                    errorHint.visibility = View.VISIBLE
                    errorHint.text = "频道列表为空，按菜单键检查播放源"
                    return@runOnUiThread
                }
                if (loaded.isEmpty()) {
                    // 视频源挂了但播客还在：照样能进去听，只提示一句
                    errorHint.visibility = View.VISIBLE
                    errorHint.text = "频道列表为空，按菜单键检查播放源"
                } else {
                    errorHint.visibility = View.GONE
                }
                val last = store.lastChannelName
                // 上次听的是播客也不能在冷启动时直接落进分集面板：起点仍放在视频台上
                val target = allChannels.firstOrNull { it.name == last && !it.isPodcast }
                    ?: allChannels.firstOrNull { !it.isPodcast }
                    ?: allChannels.first()

                buildGroups(store.favorites)
                // 打开就停在当前频道所在分组
                val idx = groups.indexOfFirst { b -> b.channels.any { it.name == target.name } }
                selectGroup(if (idx >= 0) idx else 0)

                playChannel(target)
                // 焦点直接落在当前开播的台上（含跨分组定位），不再停在左栏分组。
                // 用户进来的第一件事是「继续看刚才那个台」，按 ↑↓ 就能从它开始切。
                focusOnPlayingChannel()
                loadEpg()
                if (target.name == last) {
                    safeToast("继续播放：${target.name}")
                }
                // 界面已经能用了，再去后台问一次远端节目单：这一步慢、可以慢
                refreshPodcastCatalog()
            }
        }.start()
    }

    /**
     * 后台刷新远端播客目录。
     *
     * 只在节目单**真的变了**（加了一档、下线了一档、改了名）时才动列表：
     * 平时这一步就是一次几 KB 的 GET，用户完全感觉不到。
     */
    private fun refreshPodcastCatalog() {
        Thread {
            val changed = runCatching { podcastDir.refresh() }.getOrDefault(false)
            if (!changed) return@Thread
            runOnUiThread {
                if (destroyed || isFinishing) return@runOnUiThread
                onPodcastCatalogChanged()
            }
        }.start()
    }

    /**
     * 节目单变了以后重排「播客」那几行。
     *
     * 视频源顺序、当前在播的台、分组位置都不动；焦点原来停在哪个频道就还回哪个
     * （那一档被删了才退回当前在播的台）。正在播的那一集不会被打断——
     * 它自己的音频地址早已拿在手上，和节目单是否还有这一档无关。
     */
    private fun onPodcastCatalogChanged() {
        val video = allChannels.filter { !it.isPodcast }
        allChannels = video + catalogChannels()
        Log.i("XiaoHeiTV", "podcastCatalog 更新：${PodcastCatalog.shows.size} 档播客 / ${AudiobookCatalog.books.size} 本书")
        reflowKeepingFocus()
    }

    /**
     * 重排列表但不动用户的位置：分组留在原地，焦点原来停在哪个频道就还回哪个
     * （那个频道没了才退回当前在播的台）。正在播的流不会被打断。
     */
    private fun reflowKeepingFocus() {
        val keepGroup = groupIndex
        val lane = laneNow()
        val focusName = if (lane == 2 && !panelOpen) {
            channelList.focusedChild?.let { channelList.getChildAdapterPosition(it) }
                ?.let { channelAdapter.channelAt(it)?.name }
        } else null

        buildGroups(store.favorites)
        selectGroup(keepGroup.coerceIn(0, (groups.size - 1).coerceAtLeast(0)))
        if (panelOpen || fullscreen) return
        when {
            lane == 0 -> {
                groupList.requestFocus()
                focusGroupAt(groupIndex)
            }
            // 原来是停在地区列：回到地区列原来那一行，第三列不用管（重建时已经跟着渲染好）
            lane == 1 && inLocalGroup() -> focusProvinceAt(provinceCursor)
            else -> {
                channelList.requestFocus()
                val pos = channelAdapter.positionOf(focusName ?: currentChannel?.name ?: "")
                focusChannelAt(if (pos >= 0) pos else 0)
            }
        }
    }

    private fun newPlayer(forPrebuffer: Boolean = false): ExoPlayer =
        ExoPlayer.Builder(
            this,
            // 老盒子 / 厂商定制固件上主解码器经常初始化失败，允许回退到备用解码器，
            // 不至于让一次切台直接把 App 带崩。码流没变，画质不受影响。
            DefaultRenderersFactory(this)
                .setEnableDecoderFallback(true)
                .setExtensionRendererMode(DefaultRenderersFactory.EXTENSION_RENDERER_MODE_OFF)
                .apply {
                    // Android 8.0/8.1（TCL TV+OS 4.0 就在此列）厂商 MediaCodec 的异步回调
                    // 实现普遍有缺陷：切台时两个解码器交接 Surface，异步队列里残留的 buffer
                    // 会触发 CodecException 甚至 native crash。强制走同步队列更稳。
                    // 鸿蒙（华为自研 MediaCodec）同类问题，一并走同步队列。
                    // 其余安卓设备 forceSyncCodec == conservative，取值与改动前完全相同。
                    if (forceSyncCodec) forceDisableMediaCodecAsynchronousQueueing()
                }
        )
            // 关键：不接管音频焦点。否则预播播放器一开始缓冲就会把焦点抢走，
            // 正在看的那个台会「莫名其妙静音」——这正是双播放器最容易踩的坑。
            // 声音由我们自己用音量控制：预播的恒为 0，在播的恒为 1。
            .setAudioAttributes(AudioAttributes.DEFAULT, /* handleAudioFocus = */ false)
            .setLoadControl(buildLoadControl(forPrebuffer))
            .setMediaSourceFactory(
                // 播放列表先经广告过滤器再交给解码器：只改清单，不动画面
                // 视频清单才做广告剔除；电台清单分片时长均匀、没有视频插播块，
                // 走过滤器既无收益又可能误删分片，所以整组直通。
                DefaultMediaSourceFactory(
                    // 港澳台有一批 rtmp:// 源，HTTP 数据源连不上：按 scheme 分流一层。
                    // 非 RTMP 请求只多一次字符串比较，原样进下面这条链路，行为不变。
                    RtmpRoutingDataSourceFactory(
                        // 最外层是 ICY 曲目读取：只在电台态、且服务器真的带曲目信息时才介入，
                        // 视频与 HLS 切片原样直通（响应头里没有 icy-metaint 就不会被碰）。
                        IcyDataSourceFactory(
                            AdFilterDataSourceFactory(
                                this,
                                enabled = { store.adBlock && !radioMode },
                                icyMeta = { radioMode },
                                // 共享带宽估计器：主播放器与预播槽的所有拉流字节都计入同一个 meter
                                transferListener = NetProbe.meterOrNull()
                            ),
                            enabled = { radioMode },
                            onTitle = ::onRadioTitle
                        )
                    )
                )
                    // 免费源的死线路占比很高，而库默认会重试 3 次、每次还退避等待：
                    // 实测一条连不上的线路要白等 4.3 秒才轮到下一条，用户看到的就是「点了没反应」。
                    // 这里改成不重试——失败立刻回来，由错误回调直接换下一条，
                    // 同样的死线路 0.6 秒就能跳过去。场上还有 4 条备选，重试没有意义。
                    .setLoadErrorHandlingPolicy(DefaultLoadErrorHandlingPolicy(0))
            )
            .build()

    /**
     * 播放器创建的兜底。杂牌盒子 / 低内存电视上硬解实例打满或厂商 MediaCodec 初始化失败时，
     * 带各种 DataSource 包装 + decoder fallback 的完整配置可能直接抛异常；这里先试完整配置，
     * 失败则退回「最小可用」配置（只留 HLS + 默认 LoadControl，不带任何自定义 DataSource），
     * 再失败才返回 null。正常设备永远走第一档，行为与改动前完全一致。
     * 返回 null 时主流程只记日志、给提示，不让 App 在 onCreate 阶段崩溃白屏。
     */
    private fun newPlayerSafe(forPrebuffer: Boolean = false): ExoPlayer? {
        val full = runCatching { newPlayer(forPrebuffer) }.getOrNull()
        if (full != null) return full
        Log.w("XiaoHeiTV", "newPlayer 完整配置失败，回退最小配置 conservative=$conservative")
        CrashGuard.noteDecoderFailure(this)
        val minimal = runCatching {
            ExoPlayer.Builder(this)
                .setMediaSourceFactory(
                    DefaultMediaSourceFactory(this).setLoadErrorHandlingPolicy(
                        DefaultLoadErrorHandlingPolicy(0)
                    )
                )
                .build()
        }.getOrNull()
        if (minimal == null) {
            Log.e("XiaoHeiTV", "newPlayer 最小配置也失败：本机无法创建播放器")
        }
        return minimal
    }

    /** 两个播放器各挂一份监听，回调里靠实例身份区分是「在播的」还是「预播的」 */
    private fun attach(p: ExoPlayer) {
        p.addListener(object : Player.Listener {
            override fun onPlayerError(error: PlaybackException) {
                if (p === player) onActiveError(error)
                else slotOf(p)?.let { onPreError(it, error) }
            }

            override fun onPlaybackStateChanged(playbackState: Int) {
                if (p === player) onActiveState(playbackState)
                else slotOf(p)?.let { onPreState(it, playbackState) }
            }
        })
        p.addAnalyticsListener(object : AnalyticsListener {
            override fun onLoadCompleted(
                eventTime: AnalyticsListener.EventTime,
                loadEventInfo: androidx.media3.exoplayer.source.LoadEventInfo,
                mediaLoadData: androidx.media3.exoplayer.source.MediaLoadData
            ) {
                // 只统计在播的播放器：它是「这条线到底给不给数据」的唯一证据
                if (p === player) activeLoadsDone++
            }

            override fun onRenderedFirstFrame(
                eventTime: AnalyticsListener.EventTime,
                output: Any,
                renderTimeMs: Long
            ) {
                // 换画面之后真正出图的时间：这是用户实际感受到的那一段。
                // 只认当前挂在画面上的播放器，预播槽的首帧不算数。
                if (p === player) {
                    // 视频帧到了：「只出声不出画」的兜底可以收工
                    videoFrameSeen = true
                }
                if (p === player && swapAt > 0L) {
                    Log.i("XiaoHeiTV", "firstFrameOnScreen +${SystemClock.uptimeMillis() - swapAt}ms")
                    swapAt = 0L

                    if (zapStartedAt > 0L) {
                        Log.i("XiaoHeiTV", "zapDone +${SystemClock.uptimeMillis() - zapStartedAt}ms（预播命中）")
                        zapStartedAt = 0L
                    }
                    clearZapPending()
                }
            }
        })
    }

    // ---------------------------------------------------------------- 在播的播放器

    private fun onActiveError(error: PlaybackException) {
        if (destroyed) return
        val ch = currentChannel ?: return
        // 切台等待时主播放器里装的还是旧台，它的报错不该算到新台头上，
        // 否则会误换线路、把正在缓冲的新台重来一遍。
        if (activeChannel?.name != ch.name) {
            Log.i("XiaoHeiTV", "playError 忽略（旧播放器，正在切到 ${ch.name}）")
            return
        }
        if (ch.isPodcast) {
            // 播客没有「换线路」这一说：一集就一个音频地址，失败就是这一集的问题
            Log.w("XiaoHeiTV", "podcastError ${currentEpisode?.title} = ${currentEpisode?.url} " +
                "cause=${error.cause?.javaClass?.simpleName}:${error.cause?.message}")
            errorHint.visibility = View.VISIBLE
            errorHint.text = "这一集暂时播不了，换一集试试"
            stopPodcastTick()
            return
        }
        Log.w(
            "XiaoHeiTV",
            "playError ${ch.name} line[${urlIndex + 1}/${ch.urls.size}] = " +
                "${ch.urls.getOrNull(urlIndex)} cause=${error.cause?.javaClass?.simpleName}:${error.cause?.message}"
        )
        disarmFirstFrameWatchdog()
        // 无扩展名的 HLS 清单（stream_0.php / lhox 这类）第一次会被嗅探判成「容器不认识」。
        // 这不是死线，先按 HLS 强指重播一次；同一条线只重试一次，避免来回打转。
        val curUrl = ch.urls.getOrNull(urlIndex).orEmpty()
        if (error.errorCode == PlaybackException.ERROR_CODE_PARSING_CONTAINER_UNSUPPORTED &&
            curUrl.isNotEmpty() &&
            !isHls(curUrl) &&
            hlsRetryUrl != curUrl
        ) {
            hlsRetryUrl = curUrl
            Log.w("XiaoHeiTV", "格式嗅探失败，按 HLS 重试一次：$curUrl")
            playCurrentUrl()
            return
        }
        // 解码器本身失败（不是网络/线路问题）说明这台机器的 MediaCodec 撑不住。
        // 连续两次就自动降到更保守的档位，不用等进程真的崩掉。
        if (isDecoderFailure(error)) {
            Log.w("XiaoHeiTV", "decoderFailure code=${error.errorCode} cause=${error.cause?.javaClass?.name}")
            CrashGuard.noteDecoderFailure(this)
        }
        // 上次能用、这次连不上了：把直通记录作废，别让下一个台继续踩它
        if (goodUrlFor(ch.name) == ch.urls.getOrNull(urlIndex)) forgetGoodLine(ch.name)
        // 死线记 12 小时：同类免费源隔天再坏的几率很高，
        // 记住它就能让下次切台直接跳过一次连接超时，而不是每次都从头试。
        // 解码器失败是本机能力问题，不是线路问题，不能连累这条线。
        if (!isDecoderFailure(error)) {
            ch.urls.getOrNull(urlIndex)?.let { store.markDeadLine(it) }
        }
        // 记下这次坏掉的是哪条，换线后把它排到最后
        val curFailedIdx = urlIndex
        // 线路失败不再记账，直接换下一条试
        advanceLineAfterFailure(ch, curFailedIdx)
    }

    /**
     * 这条线坏了：排到最后、换下一条继续试；全试完就提示。
     *
     * 报错（[onActiveError]）与首帧超时（[onFirstFrameTimeout]）两条路共用：
     * 「连上但不给数据」的死线不会抛错，只能靠超时这条路走到这里。
     */
    private fun advanceLineAfterFailure(ch: Channel, failedIdx: Int) {
        if (autoTries < ch.urls.size - 1) {
            autoTries++
            if (lineOrder.isEmpty()) buildLineOrder(ch)
            // 自定义源可能给出空线路表，取模 0 会直接抛 ArithmeticException
            if (lineOrder.isEmpty()) {
                errorHint.visibility = View.VISIBLE
                errorHint.text = "该频道没有可用线路：${ch.name}"
                cancelPrebuffer()
                return
            }
            orderPos = (orderPos + 1) % lineOrder.size
            urlIndex = lineOrder[orderPos]
            // 失败过的那条排到最后：下次打开这个台别再先踩一遍同一条死线
            ch.urls.getOrNull(failedIdx)?.let { rememberSlowLine(ch.name, it) }
            playCurrentUrl()
        } else {
            // 这个台所有线路都失败：安静地停在这个台上，不提示、不切台。
            // 换台是用户的决定；「所有线路均无法播放」这类文案也不再打扰画面。
            Log.w("XiaoHeiTV", "channelDead ${ch.name} 全部线路失败（保持在本台，不换台不提示）")
            cancelPrebuffer()
        }
    }

    // ---------------------------------------------------------------- 首帧看门狗

    private fun firstFrameTimeoutMs(): Long =
        if (NetProbe.ENABLED && NetProbe.tier() != NetProbe.Tier.FAST) FIRST_FRAME_TIMEOUT_WEAK_MS
        else FIRST_FRAME_TIMEOUT_MS

    private fun armFirstFrameWatchdog(ch: Channel) {
        disarmFirstFrameWatchdog()
        // 播客只有一条地址，没有「换线路」可走，交给它自己的错误提示
        if (ch.isPodcast) return
        activeLoadsDone = 0
        firstFrameArmedAt = SystemClock.uptimeMillis()
        postWatchdogCheck(MANIFEST_STALL_MS)
    }

    private fun disarmFirstFrameWatchdog() {
        firstFrameWatchdog?.let { handler.removeCallbacks(it) }
        firstFrameWatchdog = null
        firstFrameArmedAt = 0L
    }

    private fun postWatchdogCheck(delayMs: Long) {
        val task = Runnable { onFirstFrameCheck() }
        firstFrameWatchdog = task
        handler.postDelayed(task, delayMs.coerceAtLeast(1L))
    }

    /**
     * 首帧看门狗，分两段判断，避免把「慢线」和「死线」混为一谈：
     *
     *  1. [MANIFEST_STALL_MS] 内**一个数据加载都没完成**（清单都没拉下来）：
     *     这是「TCP 连得上、握手成功、但一个字节都不给」的死线，立刻换线，不等档位预算。
     *     正常网络下清单 0.2~1s 就回来了，弱网也很少超过 4s。
     *  2. 有数据但迟迟不出图：这是慢线，等满当前档位预算
     *     （快网 6s / 中速弱网 12s）再换，避免弱网下把好线误判成死线。
     *
     * 这条路不走 onPlayerError——死线根本不报错，只能靠时间兜底。
     */
    private fun onFirstFrameCheck() {
        if (destroyed) {
            firstFrameWatchdog = null
            return
        }
        val ch = currentChannel ?: return
        // 已经切到别的台、或者这条线已经出过图：都不该判死
        if (activeChannel?.name != ch.name || settledChannel == ch.name) {
            firstFrameWatchdog = null
            return
        }
        val elapsed = SystemClock.uptimeMillis() - firstFrameArmedAt
        // RTMP 没有「清单」这一步：ProgressiveMediaSource 直接拉流，
        // 而且握手 + 等首个关键帧天生比 HLS 慢（实测 4s 常常还在等 GOP）。
        // 沿用清单卡死判定会把它当死线踢掉，所以单独给它一档更长的预算。
        val lineUrl = ch.urls.getOrNull(urlIndex) ?: ""
        val rtmpLine = lineUrl.startsWith("rtmp", ignoreCase = true)
        // 电影轮播 / 少儿轮播的 metshop 源是 https→302→虎牙/斗鱼 http→再 302 到 IP 的两级跳转，
        // 跳转期间 activeLoadsDone 一直是 0，但流其实是好的（自检实测 8s 内出画）。
        // 用清单 stall 的 4s 判它会误杀，和 RTMP 一样给足预算。
        val slowRedirect = lineUrl.contains("metshop.top") &&
            (ch.group == ChannelGroups.MOVIE_ROTATION || ch.group == ChannelGroups.KIDS)
        val stallExempt = rtmpLine || slowRedirect
        if (!stallExempt && activeLoadsDone == 0 && elapsed < MANIFEST_STALL_MS + 800L) {
            judgeDeadLine(ch, elapsed, "连接后无任何数据")
            return
        }
        val budget = if (stallExempt) RTMP_FIRST_FRAME_TIMEOUT_MS else firstFrameTimeoutMs()
        if (elapsed < budget) {
            postWatchdogCheck(budget - elapsed)
            return
        }
        if (activeLoadsDone == 0) judgeDeadLine(ch, elapsed, "始终无数据") else judgeDeadLine(ch, elapsed, "超时未出图")
    }

    /** 判这条线为死线：写入死线记忆（12h），换下一条继续试 */
    private fun judgeDeadLine(ch: Channel, elapsed: Long, reason: String) {
        firstFrameWatchdog = null
        val url = ch.urls.getOrNull(urlIndex) ?: return
        Log.w(
            "XiaoHeiTV",
            "firstFrameTimeout ${ch.name} line[${urlIndex + 1}/${ch.urls.size}] " +
                "+${elapsed}ms $reason，判死线换线 = $url"
        )
        store.markDeadLine(url)
        rememberSlowLine(ch.name, url)
        if (goodUrlFor(ch.name) == url) forgetGoodLine(ch.name)
        advanceLineAfterFailure(ch, urlIndex)
    }

    /** 区分「解码器不兼容」与「线路连不上」：前者要降档，后者只需换线路 */
    private fun isDecoderFailure(e: PlaybackException): Boolean {
        when (e.errorCode) {
            PlaybackException.ERROR_CODE_DECODER_INIT_FAILED,
            PlaybackException.ERROR_CODE_DECODER_QUERY_FAILED,
            PlaybackException.ERROR_CODE_DECODING_FAILED,
            PlaybackException.ERROR_CODE_DECODING_FORMAT_EXCEEDS_CAPABILITIES,
            PlaybackException.ERROR_CODE_DECODING_RESOURCES_RECLAIMED -> return true
        }
        var t: Throwable? = e.cause
        var depth = 0
        while (t != null && depth++ < 6) {
            val n = t.javaClass.name
            if (n.contains("MediaCodec") || n.contains("DecoderInitialization")) return true
            t = t.cause
        }
        return false
    }

    // ---------------------------------------------------------------- 视频首帧兜底

    /** 切台后「只出声不出画」的检查器 */
    private val videoWatchdog = Runnable { checkVideoFrame() }

    /**
     * 切台后只出声不出画：每 2.5 秒查一次，逐级补救。
     *
     * 触发前提是「音频已经在响、状态不是 IDLE」——这时流已经通了，只剩视频没接上；
     * 起播阶段的慢不归它管，交给首帧看门狗。
     * ① 请求关键帧：换 surface 后解码器要等 IDR，主动 seek 能立刻要一帧；
     * ② 重挂画面：个别固件上 surface 切换没生效，重新 setPlayer 一次；
     * ③ 换下一条线路：视频轨本身坏了（编码不支持 / 只有声音），换线才有用。
     */
    private fun armVideoWatchdog() {
        videoFrameSeen = false
        videoFixTries = 0
        handler.removeCallbacks(videoWatchdog)
        handler.postDelayed(videoWatchdog, VIDEO_FIRST_FRAME_MS)
    }

    private fun checkVideoFrame() {
        if (destroyed || !resumed) return
        val ch = currentChannel ?: return
        val p = player ?: return
        if (ch.isAudio || ch.isPodcast) return          // 电台/播客本来就没有画面
        if (videoFrameSeen) return                      // 已经出图，收工
        if (activeChannel?.name != ch.name) return      // 正在切台中，别插手
        // 音频都还没响：流还没通，交给首帧看门狗
        if (!p.isPlaying || p.playbackState == Player.STATE_IDLE) {
            handler.postDelayed(videoWatchdog, VIDEO_FIRST_FRAME_MS)
            return
        }
        videoFixTries++
        when (videoFixTries) {
            1 -> {
                Log.w("XiaoHeiTV", "videoStall ${ch.name} 只出声无画面 -> 请求关键帧")
                runCatching { p.seekToDefaultPosition() }
                handler.postDelayed(videoWatchdog, VIDEO_FIRST_FRAME_MS)
            }
            2 -> {
                Log.w("XiaoHeiTV", "videoStall ${ch.name} 仍无画面 -> 重挂画面")
                runCatching {
                    playerView.player = null
                    playerView.player = p
                    p.playWhenReady = true
                }
                handler.postDelayed(videoWatchdog, VIDEO_FIRST_FRAME_MS)
            }
            3 -> {
                Log.w("XiaoHeiTV", "videoStall ${ch.name} 仍无画面 -> 换下一条线路")
                if (!switchToNextLine(ch)) {
                    Log.w("XiaoHeiTV", "videoStall ${ch.name} 没有备用线路，停手")
                }
            }
        }
    }

    private fun onActiveState(playbackState: Int) {
        if (destroyed) return
        if (playbackState == Player.STATE_READY || playbackState == Player.STATE_BUFFERING) {
            errorHint.visibility = View.GONE
        }
        if (playbackState == Player.STATE_BUFFERING) {
            // 只记一条日志：真正的计时在常驻采样器里，进缓冲不需要额外上弦
            val ch = currentChannel
            if (ch != null && settledChannel == ch.name && stutterStart == 0L) {
                stutterStart = SystemClock.uptimeMillis()
                Log.i("XiaoHeiTV", "stutterStart ${ch.name}")
            }
            return
        }
        if (playbackState == Player.STATE_READY) {
            // 切台等待期间主播放器仍是旧台：它的 READY 不能清「切换中」，
            // 更不能把「还没出图」的新台线路提前写成已验证。
            val ch = currentChannel
            if (ch == null || activeChannel?.name != ch.name) return
            // 卡顿结算：出一条可对比的指标行
            if (stutterStart > 0L) {
                Log.i("XiaoHeiTV", "stutterEnd ${ch.name} +${SystemClock.uptimeMillis() - stutterStart}ms")
                stutterStart = 0L
            }
            settledChannel = ch.name
            // 出图了：首帧看门狗可以撤了
            disarmFirstFrameWatchdog()
            // 换线只由报错驱动：缓冲卡顿不再计次、不再触发静默换线或备用线救援
            autoTries = 0
            // 播客续播：等播放器真 READY 再跳，太早 seek 会被 prepare 覆盖掉
            if (pendingSeekMs > 0L) {
                val target = pendingSeekMs
                pendingSeekMs = 0L
                runCatching { player?.seekTo(target) }
                updatePodcastProgress()
            }
            // 真正出过图的线路才有资格进直通表（同时写盘，重启后不用重踩慢源）
            ch.urls.getOrNull(urlIndex)?.let { rememberGoodLine(ch.name, it) }
            // 只打第一次出图的耗时，换线路重试时不重复打
            if (playStartedAt > 0L) {
                Log.i("XiaoHeiTV", "firstFrame +${SystemClock.uptimeMillis() - playStartedAt}ms")
                playStartedAt = 0L
            }
            if (zapStartedAt > 0L) {
                Log.i("XiaoHeiTV", "zapDone +${SystemClock.uptimeMillis() - zapStartedAt}ms（直接起播）")
                zapStartedAt = 0L
            }
            clearZapPending()
            // 画面稳住了，立刻把下一个台提前拉起来（原来等 1.2s，用户 1s 内切台就命中不了）
            schedulePrebufferNext()
        }
    }

    // ---------------------------------------------------------------- 预播的播放器

    private fun onPreError(slot: PreSlot, error: PlaybackException) {
        Log.i(
            "XiaoHeiTV",
            "preError[${slot.index}] ${slot.channel?.name} cause=${error.cause?.javaClass?.simpleName}:${error.cause?.message}"
        )
        // 预播里确认连不上的线路也记账：下一次连这个台时直接跳过，
        // 不用再等一次同样的连接超时。解码器失败不算线路问题。
        // 「容器不识别」但地址看着不像 HLS 的，其实是没扩展名的 m3u8（stream_0.php 那类），
        // 主播放器会带 MIME 重试一次，所以这里不能先把它记成死线。
        val maybeHls = error.errorCode == PlaybackException.ERROR_CODE_PARSING_CONTAINER_UNSUPPORTED &&
            slot.url?.let { !isHls(it) } == true
        if (!isDecoderFailure(error) && !maybeHls) slot.url?.let { store.markDeadLine(it) }
        // 预播不接画面，试错完全不打扰用户：先自己换条线路再拉一次。
        val failed = slot.channel
        if (failed != null && slot.tries < 2 && failed.urls.size > 1) {
            val order = lineOrderFor(failed)
            val cur = order.indexOfFirst { failed.urls[it] == slot.url }
            val nextIdx = if (order.isEmpty()) -1 else ((cur + 1).coerceAtLeast(0)) % order.size
            val nextUrl = if (nextIdx >= 0) failed.urls.getOrNull(nextIdx) else null
            if (nextUrl != null && nextUrl != slot.url) {
                slot.tries++
                Log.i("XiaoHeiTV", "preRetry[${slot.index}] ${failed.name} -> line[${nextIdx + 1}/${failed.urls.size}]")
                startPrebuffer(slot, failed, nextUrl, resetTries = false)
                return
            }
        }
        slot.failed = true
        // 这条线路刚验证过是死的，直通记录也得作废
        if (failed != null && goodUrlFor(failed.name) == slot.url) forgetGoodLine(failed.name)
        val ch = currentChannel ?: return
        if (slot.channel?.name != ch.name || activeChannel?.name == ch.name) return
        // 另一个槽可能已经把用户要的台缓冲好了，先别急着回退
        val other = preSlots.firstOrNull {
            it !== slot && !it.failed && it.channel?.name == ch.name &&
                it.player.playbackState == Player.STATE_READY
        }
        if (other != null) {
            syncUrlIndexFromPre(other, ch)
            swapToPre(other)
            return
        }
        Log.i("XiaoHeiTV", "preFailed -> 回退到直接起播 ${ch.name}")
        playDirect(ch, primaryUrl(ch) ?: return)
    }

    private fun onPreState(slot: PreSlot, playbackState: Int) {
        if (playbackState != Player.STATE_READY) {
            // 诊断：3=ENDED / 1=IDLE 的槽是「僵尸槽」，永远等不到 READY，切过去会黑屏
            if (playbackState == Player.STATE_ENDED || playbackState == Player.STATE_IDLE) {
                Log.w(
                    "XiaoHeiTV",
                    "preZombie[${slot.index}] ${slot.channel?.name} state=$playbackState" +
                        " age=${if (slot.startedAt > 0L) SystemClock.uptimeMillis() - slot.startedAt else -1}ms"
                )
            }
            return
        }
        // 预播就绪耗时：这是「切台能不能命中」的关键指标，一条流 2s 内就绪才算健康
        if (slot.startedAt > 0L && slot.channel != null) {
            Log.i(
                "XiaoHeiTV",
                "preReady[${slot.index}] ${slot.channel?.name} +${SystemClock.uptimeMillis() - slot.startedAt}ms"
            )
            slot.startedAt = 0L
        }
        val ch = currentChannel ?: return
        // 只比台名：预播可能已经自己换过线路，拿旧的 urlIndex 去比会误判成「没命中」
        if (slot.channel?.name != ch.name || slot.failed) return
        // 同名时不能一律跳过。
        //
        // playDirectNow（直接起播）会在 prepare 前就把 activeChannel 设成目标台，
        // 但那一刻主播放器还在缓冲慢线路、画面根本没出来（playStartedAt > 0）。
        // 若此时预播槽先 READY，旧的「同名即已切过去」判断会把它拦掉，
        // 用户只能干等慢线路，而手边明明有一份缓冲好的数据——实测这就是
        // preWait 1000~1900ms 的主要来源。
        //
        // 唯一该跳过的情况是：主播放器里这个台已经真正 READY（正常切换已完成）。
        // swap 完成后 slot.channel 会被清空，下一行就能拦住重复回调，不会来回换。
        if (activeChannel?.name == ch.name && player?.playbackState == Player.STATE_READY) return
        syncUrlIndexFromPre(slot, ch)
        swapToPre(slot)
    }

    /** 预播可能换过线路，落地时把线路索引跟上，免得后续换源与日志指错人 */
    private fun syncUrlIndexFromPre(slot: PreSlot, ch: Channel) {
        val u = slot.url ?: return
        val i = ch.urls.indexOfFirst { it == u }
        if (i >= 0) urlIndex = i
    }

    /**
     * 把某个预播槽换到台前。
     *
     * 只换播放器实例和画面归属，不重新建流、不重新缓冲——
     * 数据早就在内存里，所以是「切过去立刻有画面」而不是「切过去开始等」。
     * allowBuffering=true 用于超时兜底：宁可先把还在缓冲的画面接过来，
     * 也不要把已经下了两三秒的数据丢掉、再从头冷启动一次。
     */
    private fun swapToPre(slot: PreSlot, allowBuffering: Boolean = false) {
        if (destroyed) return
        CrashGuard.notePhase("swap")
        val np = slot.player
        val old = player ?: return
        if (!allowBuffering && np.playbackState != Player.STATE_READY) return
        val ch = slot.channel ?: return
        // 同名时只在「主播放器已真正 READY」才跳过（正常切换已完成）。
        // 直接起播还在缓冲慢线路时，预播槽抢先 READY 正是要接管的场景，不能拦。
        if (activeChannel?.name == ch.name && old.playbackState == Player.STATE_READY) return
        Log.i(
            "XiaoHeiTV",
            (if (allowBuffering) "swap 提前接管 ${ch.name}（仍在缓冲）"
            else "swap 预播命中[${slot.index}] ${ch.name}，省掉整趟网络") + " heap=${heapMb()}MB"
        )
        // 从按键到「终于把画面换过去」等了多久，和首帧耗时分开量
        if (zapStartedAt > 0L) {
            Log.i("XiaoHeiTV", "preWait +${SystemClock.uptimeMillis() - zapStartedAt}ms（按键→换画面）")
        }

        // 换画面这几步一旦抛异常，必须还能回到「在老播放器上重新起播」，
        // 否则会留下一个黑屏且什么都不播的死局
        runCatching {
            slot.player = old
            player = np
            activeChannel = ch
            // 「卡不卡」是「这条线在这个台上」的属性：换台必须清账，
            // 否则上一台的卡顿计时会算到新台头上（实测虚报过 29 秒）
            stutterStart = 0L
            settledChannel = null
            slot.url?.let { rememberGoodLine(ch.name, it) }
            slot.tries = 0
            swapAt = SystemClock.uptimeMillis()
            old.volume = 0f
            setAudioEnabled(old, false)
            // 先把旧播放器从画面上摘下来：stop() 是异步的，旧解码器还没真正释放时
            // 新播放器就绑上同一个 Surface，部分固件会出现「新台只有声音、画面停在旧台
            // 最后一帧」——这正是「切台后画面不动」的典型现场。
            runCatching { old.clearVideoSurface() }
            // 顺序很关键：先把旧解码器连同它占着的 Surface 一起还回去，再把新播放器接到画面。
            // 原来是先 playerView.player = np 再 stop 旧播放器——在 Android 8 厂商固件上，
            // 这一瞬间两个 MediaCodec 同时绑同一个 Surface，会抛 CodecException / native crash。
            // 这正是 TCL 75T6 这类老电视「换台闪退」最典型的现场。
            old.stop()
            runCatching { old.clearMediaItems() }
            // 预播槽是关掉音轨跑的：画面已经往前走了，换上来才把音频打开。
            // 部分 HLS 源的音视频分片边界并不一致，音轨会从所在分片的起点开始，
            // 而画面已经在前方，结果就是声画差几秒（CCTV-1 这类 1080p 源最容易碰到）。
            // 记下当前位置，换完画面后 seek 一次：seek 会同时 flush 音视频渲染器，
            // 两条轨从同一个锚点重新起播，声画就对齐了。
            val resyncAt = if (np.playbackState == Player.STATE_READY) np.currentPosition else -1L
            setAudioEnabled(np, true)
            np.volume = 1f
            playerView.player = np
            np.playWhenReady = true
            slot.channel = null
            slot.url = null
            slot.failed = false
            errorHint.visibility = View.GONE
            playStartedAt = 0L
            handler.removeCallbacks(prebufferTimeout)
            disarmFirstFrameWatchdog()
            // 预播槽是「没画面」缓冲的：换上来之后视频帧可能要等关键帧，兜底盯一下
            armVideoWatchdog()
            // 先上弦再 seek：seek 后的第一帧会重新置 videoFrameSeen，避免兜底误判
            if (resyncAt >= 0L) runCatching { np.seekTo(resyncAt) }
        }.onFailure {
            Log.w("XiaoHeiTV", "swap 失败，回退直接起播 ${it.javaClass.simpleName}")
            swapAt = 0L
            currentChannel?.let { c -> playDirect(c, c.urls.getOrElse(urlIndex) { "" }) }
            return
        }

        // 换完马上重新排流水线：另一个槽里可能已经备好了「下一次要切的台」
        schedulePrebufferNext()
    }

    /**
     * 预播播放器只留视频轨、彻底关掉音频。
     *
     * 只把音量设 0 是不够的：解码器照样在往扬声器写静音，两个播放器同时写同一个
     * AudioTrack，在廉价电视上很容易听到爆音或者出现声音断断续续。
     * 干脆让它连音频轨都不选，既没这问题，也省一份解码开销。
     */
    private fun setAudioEnabled(p: ExoPlayer, enabled: Boolean) {
        runCatching {
            p.trackSelectionParameters = p.trackSelectionParameters
                .buildUpon()
                .setTrackTypeDisabled(C.TRACK_TYPE_AUDIO, !enabled)
                .build()
        }
    }

    /** 在某个预播槽上把某条线路拉起来（静音、无画面，不会打扰正在看的节目） */
    private fun startPrebuffer(
        slot: PreSlot,
        ch: Channel,
        url: String,
        resetTries: Boolean = true,
        /** true＝无视「同台同址正在缓冲」的早退，强制重起（用于救卡死的僵尸槽） */
        force: Boolean = false
    ) {
        if (destroyed || !resumed) return
        // 所有预播都必须经过这里，统一在内存吃紧时拦掉：
        // 少一路预播最多是切台慢一点，多一路却可能把进程顶到 OOM。
        if (MemoryGuard.shedPreload()) {
            Log.i("XiaoHeiTV", "prebuffer 跳过 ${ch.name}：内存吃紧（${MemoryGuard.describe()}）")
            return
        }
        val p = slot.player
        if (!force && slot.channel?.name == ch.name && slot.url == url && p.playbackState != Player.STATE_IDLE) return
        // 预播是「加分项」，任何异常都不该把正在看的节目带下水
        runCatching {
            if (resetTries) slot.tries = 0
            slot.channel = ch
            slot.url = url
            slot.failed = false
            slot.startedAt = SystemClock.uptimeMillis()
            p.stop()
            p.volume = 0f
            setAudioEnabled(p, false)
            p.playWhenReady = true
            p.setMediaItem(mediaItemOf(url), true)
            p.prepare()
            Log.i("XiaoHeiTV", "prebuffer[${slot.index}] ${ch.name} = $url")
        }.onFailure {
            Log.w("XiaoHeiTV", "prebuffer 启动失败 ${it.javaClass.simpleName}")
            slot.failed = true
            slot.channel = null
            slot.url = null
        }
    }

    private fun stopSlot(slot: PreSlot) {
        slot.channel = null
        slot.url = null
        slot.failed = false
        slot.tries = 0
        // 停一个已经 release 的播放器会抛 IllegalStateException，不能让它冒到切台主线程
        runCatching { slot.player.stop() }
    }

    /** 手动换源后作废该台的所有预播槽，避免旧线路被热切回来 */
    private fun dropPrebufferFor(name: String) {
        preSlots.forEach { slot ->
            if (slot.channel?.name == name) {
                pendingPrebufferStarts.remove(slot.index)?.let { handler.removeCallbacks(it) }
                stopSlot(slot)
            }
        }
    }

    private fun cancelPrebuffer() {
        handler.removeCallbacks(prebufferTimeout)
        pendingPrebufferStarts.values.forEach { handler.removeCallbacks(it) }
        pendingPrebufferStarts.clear()
        preSlots.forEach(::stopSlot)
    }

    private val prebufferTimeout = Runnable {
        if (destroyed || !resumed) return@Runnable
        // 预播迟迟不就绪（多半是死线路），别让用户一直盯着静帧。
        // 判断依据必须是「主播放器里装的还是不是这个台」：等待预播时主播放器可是
        // STATE_READY 的（它还在放旧台），拿它做条件会让这个兜底永远不触发。
        val ch = currentChannel ?: return@Runnable
        if (activeChannel?.name == ch.name) return@Runnable
        val slot = preSlots.firstOrNull { !it.failed && it.channel?.name == ch.name }
        if (slot != null && slot.player.playbackState == Player.STATE_READY) {
            Log.i("XiaoHeiTV", "prebuffer 超时但已就绪，直接接管 ${ch.name}")
            syncUrlIndexFromPre(slot, ch)
            swapToPre(slot)
        } else {
            Log.i("XiaoHeiTV", "prebuffer 超时，改为直接起播 ${ch.name}")
            playDirect(ch, primaryUrl(ch) ?: return@Runnable)
        }
    }

    // 画面稳了之后，按最近一次切台方向提前备好「未来两个台」。
    // 全屏连续按同一个方向时，流水线从第 2 次切台起就能一路命中。
    private val prebufferNextTask = Runnable { prebufferNext() }

    /** 槽位 → 错峰启动任务；切台/暂停时一次全撤掉，避免给旧目标乱装流 */
    private val pendingPrebufferStarts = HashMap<Int, Runnable>()

    private fun schedulePrebufferNext() {
        if (destroyed || !resumed) return
        handler.removeCallbacks(prebufferNextTask)
        // 不在这里清错峰任务：swap 与 STATE_READY 会连着调度两次，
        // 清掉会让第二次把第二槽当成「第一个要启动的」而立刻冷启动两路流。
        // 原来是出图后 300ms 才启动；实测用户 1.3 秒就切台，这 300ms 也得抠出来。
        handler.post(prebufferNextTask)
    }

    private fun prebufferNext() {
        if (destroyed || !resumed) return
        // 内存闸门：预播是纯加分项，但任何时刻都可能多挂两路解码 + 两份缓冲，
        // 是内存吃紧时最该先丢掉的开销。闸门带滞回（见 MemoryGuard），
        // 压下去之后会自动恢复，不会在阈值附近反复开关。
        if (MemoryGuard.shedPreload()) {
            if (preSlots.any { it.channel != null }) {
                cancelPrebuffer()
                Log.w("XiaoHeiTV", "内存吃紧（${MemoryGuard.describe()}），暂停预播以降低闪退风险")
            }
            return
        }
        val cur = currentChannel ?: return
        // 听广播时不开预播：槽里禁用了音轨，而且广播不需要「秒切画面」，
        // 多开两路流只是白吃带宽和解码器。
        if (cur.isAudio) {
            if (preSlots.any { it.channel != null }) cancelPrebuffer()
            return
        }
        if (preSlots.isEmpty()) return
        runCatching {
            // 弱网档把预播预算压到 2 路：总带宽 1.5Mbps 时 4 路并发谁也喂不饱
            // （基线实测第三槽永远等不到 READY），少一路并发把带宽让给正在看的画面。
            // 快网档 budget = preSlots.size，行为与 v2.18.1 完全一致。
            val budget =
                if (NetProbe.ENABLED && NetProbe.tier() == NetProbe.Tier.SLOW) minOf(2, preSlots.size)
                else preSlots.size
            val flat = prebufferSequence()
            val n = flat.size
            if (n < 2) return
            val found = flat.indexOfFirst { it.name == cur.name }
            // 当前播放台不在本组（刚从别的组切过来看一眼）：从本组第一台开始备，
            // 别因为找不到索引就整条流水线停摆。
            val i = if (found >= 0) found else if (!fullscreen) 0 else return
            // 预测顺序见 ZapPredict：同方向下一台 → 来时的上一台 → 同方向再下一台。
            // 把「来时那个台」提到第二位是为「广告时间切走、广告结束切回」准备的——
            // 这个动作在电视上比连按同向常见得多，而老顺序会让它每次都冷启动 4 秒起步。
            val targets = ZapPredict.targets(i, n, lastZapDir, budget).map { flat[it] }
            if (targets.isEmpty()) return

            // 已经在缓冲目标台的槽一律原样保留：停一下就得重新冷启动 2.5 秒，太亏。
            // 这正是流水线能生效的关键——swap 后另一个槽里装的恰好是新的第一目标。
            val used = HashSet<Int>()
            val covered = HashSet<String>()
            preSlots.forEach { s ->
                val c = s.channel
                if (c == null || s.failed) return@forEach
                if (targets.any { it.name == c.name }) {
                    used += s.index
                    covered += c.name
                } else if (c.name == cur.name && activeChannel?.name != cur.name) {
                    // 这是「用户已经按键、正在为他缓冲的目标台」，绝不能被流水线重排停掉
                    used += s.index
                }
            }

            for (target in targets) {
                if (target.name in covered) continue
                // 弱网档降级：只用前 budget 个槽，多余的槽由末尾的 stopSlot 停掉让路
                val slot = preSlots.firstOrNull { it.index < budget && it.index !in used } ?: break
                val url = primaryUrl(target) ?: continue
                used += slot.index
                // 两路流别同时冷启动：错峰固定在槽位上，
                // 即便被重复调度也只会「替换」第二槽的任务，不会把它提前。
                val delay = staggerMs() * slot.index
                if (delay == 0L) {
                    startPrebuffer(slot, target, url)
                } else {
                    pendingPrebufferStarts[slot.index]?.let { handler.removeCallbacks(it) }
                    val task = Runnable { startPrebuffer(slot, target, url) }
                    pendingPrebufferStarts[slot.index] = task
                    handler.postDelayed(task, delay)
                }
            }
            preSlots.filter { it.index !in used }.forEach(::stopSlot)
        }.onFailure { Log.d("XiaoHeiTV", "prebufferNext 跳过 ${it.javaClass.simpleName}") }
    }

    /**
     * 预播预测用的频道序列。
     *
     * 全屏上下键是跨组连切（央视最后一台 → 卫视第一台），必须用全台序列；
     * 但列表里按 OK 播台时，用户接下来几乎一定还在当前分组里挑，
     * 这时候拿全台序列去猜，预播槽装的常常是隔壁组的台，命中率白丢一半。
     */
    private fun prebufferSequence(): List<Channel> {
        if (!fullscreen) {
            val inGroup = groups.getOrNull(groupIndex)?.channels.orEmpty()
            if (inGroup.size >= 2) return inGroup.filterNot { skipPrebuffer(it) }
        }
        // 电影轮播的 metshop 源对同 IP 短时间重复请求会 302 限流，
        // 提前占住两个预播槽只会彼此踩踏。不预缓冲它，按 OK / 切台直接起播即可
        // （实测首帧 <1s）。切台序列本身仍包含这些台，全屏上下键照常能切到。
        return zapChannels().filterNot { skipPrebuffer(it) }
    }

    /** 电影轮播 / 少儿轮播的 metshop 源不适合提前预缓冲（限流），只在用户真正点时直接起播 */
    private fun skipPrebuffer(ch: Channel): Boolean =
        ch.group == ChannelGroups.MOVIE_ROTATION || ch.group == ChannelGroups.KIDS

    /**
     * 全屏上下键与预播预测共用的频道序列。
     *
     * 看电视时只循环视频台，听广播时只循环电台：按一下 ↓ 不会从电视掉进
     * 黑屏有声的广播，听广播时也不会偷偷预播两路视频。
     *
     */
    private fun zapChannels(): List<Channel> {
        val all = groups.flatMap { it.channels }
            .distinctBy { "${it.isAudio}:${it.name}" }
        if (all.isEmpty()) return emptyList()
        return ChannelGroups.zapList(all, currentChannel?.isAudio == true)
    }

    private fun mediaItemOf(url: String): MediaItem =
        MediaItem.Builder()
            .setUri(url)
            // 明确告诉播放器这是 HLS：否则它要靠嗅探去猜格式，猜错还要重来一遍，
            // 这一来一回就是起播里最冤的那几百毫秒。
            // hlsRetryUrl 是「嗅探已经猜错一次」的地址，这里直接强指 HLS，不再走嗅探。
            .apply { if (isHls(url) || url == hlsRetryUrl) setMimeType(MimeTypes.APPLICATION_M3U8) }
            .build()


    private fun playChannel(channel: Channel) {
        if (destroyed) return
        // 省份导航项不是真频道：误触（如数字键、触摸）时下钻或忽略，绝不当直播起播
        if (isProvinceEntry(channel)) {
            drillProvince(channel.name)
            return
        }
        // 播客节目行本身没有音频地址：按 OK 是「打开这一档的分集」，不是起播
        if (channel.isPodcast) {
            openEpisodePanel(channel)
            return
        }
        if (channel.urls.isEmpty()) {
            errorHint.visibility = View.VISIBLE
            errorHint.text = "该频道没有可用线路：${channel.name}"
            return
        }
        CrashGuard.noteChannel(channel.name)
        CrashGuard.notePhase("zap")
        // 同一个台再点一次（比如手滑连按 OK）不该重新连一遍流：
        // 网络重连动辄两三秒，画面还会黑一下，纯粹是负优化。
        // 注意这里看的是「主播放器里真正装着谁」，不是「用户想看谁」——
        // 新台还在预播缓冲时两者不一样，此时再按一次应该继续等它，而不是当成已经在播。
        val same = activeChannel?.name == channel.name && currentChannel?.name == channel.name
        val state = player?.playbackState
        if (same && (state == Player.STATE_READY || state == Player.STATE_BUFFERING)) {
            channelAdapter.setPlaying(channel.name)
            pendingChannelPos = -1
            errorHint.visibility = View.GONE
            showInfo()
            return
        }

        currentChannel = channel
        // 从播客切回直播：先把这一集的进度落盘，再清掉分集上下文
        if (currentEpisode != null) savePodcastPosition()
        currentEpisode = null
        radioMode = channel.isAudio
        autoTries = 0
        playStartedAt = SystemClock.uptimeMillis()
        zapStartedAt = playStartedAt
        buildLineOrder(channel)
        store.lastChannelName = channel.name
        channelAdapter.setPlaying(channel.name)
        pendingChannelPos = -1
        // 换台是用户主动的：顺手清掉上一台残留的错误提示
        errorHint.visibility = View.GONE
        val pos = channelAdapter.positionOf(channel.name)
        if (pos >= 0) channelList.smoothScrollToPosition(pos)
        showInfo()
        playCurrentUrl()
        // setPlaying 会整列重绘，把焦点找回来（不打断用户当前所在栏）。
        // 全屏时列表是 GONE，别再去抢焦点，否则会打断正在进行的切台。
        if (!fullscreen) {
            when {
                laneNow() == 0 ->
                    handler.postDelayed({ if (!destroyed) focusGroupAt(groupIndex) }, 60)
                laneNow() == 1 ->
                    handler.postDelayed({ if (!destroyed) focusProvinceAt(provinceCursor) }, 60)
                pos >= 0 ->
                    handler.postDelayed({ if (!destroyed) focusChannelAt(pos) }, 60)
            }
        }
    }

    /**
     * 放宽 TLS 校验。
     *
     * 免费直播源里大量 HTTPS 线路用的是自签证书、过期证书，或者证书链在电视的旧
     * CA 库里不全（实测 CCTV-5 的 6 条线路里有 2 条就死在
     * `SSLHandshakeException: Chain validation failed`）。这些线路内容本身是公开
     * 的直播流，不做任何账号、支付等敏感传输，因此对它们跳过证书校验是合理的取舍：
     * 换来的是可用线路数量成倍增加——而「有足够多的线路可换」正是去广告的前提。
     *
     * 规则放在 [TlsRelax] 里共用：预热线程走的是 HttpURLConnection，
     * 两条路必须用同一套规则，否则会出现「播放器能连、预热连不上」。
     */
    private fun relaxTls() = TlsRelax.apply()

    /** 部分厂商 TV 的 Toast 在 Activity 收尾时会抛 BadTokenException，提示类操作不值得让它崩 */
    private fun safeToast(msg: String) {
        if (destroyed || isFinishing) return
        runCatching { Toast.makeText(this, msg, Toast.LENGTH_SHORT).show() }
    }

    // ---------------------------------------------------------------- 线路顺序
    // 不再记录「哪条线路广告多 / 老失败」——那是上一版的换源避坑逻辑，已按需求移除。
    // 现在只保留一条纯静态的排序规则：IPv6 字面量地址在多数家庭网络根本连不通，
    // 排到最后，免得每次点台都先在它身上耗掉一个连接超时。

    /**
     * 线路的尝试顺序：上次成功过的那条排第一 → 其余保持源里的原始顺序 → IPv6 沉底。
     * 纯函数，不改成员变量，预播换线路时也用它（不会把正在播的台的顺序搞乱）。
     */
    /**
     * 线路优先顺序：好线置顶 → 其余按源里顺序 → 卡过的线垫底 → IPv6 最后。
     *
     * 慢线不删除、只是排到最后：免费源本来就少，一条能出图的线就算会卡也留着兜底，
     * 但不再让它挡在第一条，省得每次打开都先卡一遍。
     */
    private fun lineOrderFor(ch: Channel): List<Int> = LineOrder.order(
        urls = ch.urls,
        goodUrl = goodUrlFor(ch.name),
        slowUrl = slowUrlFor(ch.name),
        isDead = { store.isDeadLine(it) }
    )

    private fun buildLineOrder(ch: Channel) {
        lineOrder = lineOrderFor(ch)
        orderPos = 0
        urlIndex = lineOrder.getOrElse(0) { 0 }
    }

    /** 起播门槛：库默认按点播调（缓冲够 2.5 秒才开播），直播切台时这几秒就白等了 */
    private fun buildLoadControl(forPrebuffer: Boolean): LoadControl {
        val inner = DefaultLoadControl.Builder()
            .setBufferDurationsMs(
                MIN_BUFFER_MS,          // 8s  最低缓冲（所有播放器共用，max 不得小于它）
                // 预播槽只负责把下个台预备好，囤太多（原 22s）既占内存又跟主播抢带宽；
                // 收紧到 8s 与保守档看齐。主播放器仍是 22s，正在看的画面一点不受影响。
                // 注意 max 不能低于 MIN_BUFFER_MS=8s，否则 DefaultLoadControl 直接抛异常。
                if (forPrebuffer) PRE_MAX_BUFFER_MS else MAX_BUFFER_MS,
                BUFFER_FOR_START_MS,    // 0.3s 够就开播
                BUFFER_AFTER_REBUFFER_MS // 1s  卡顿后恢复的门槛
            )
            // 时间优先于字节数：网速一般时先凑够「能出图的时长」，而不是非等够字节量
            .setPrioritizeTimeOverSizeThresholds(true)
            .build()
        if (!NetProbe.ENABLED) return inner
        // 弱网自适应包装：快网档行为与 v2.18.1 一字不差（直接委托 inner），
        // MED/SLOW 档只会要求更多缓冲才起播，不会比现状更快出画。
        return AdaptiveLoadControl(inner)
    }

    private fun playCurrentUrl(immediate: Boolean = false) {
        val ch = currentChannel ?: return
        if (urlIndex < 0 || urlIndex >= ch.urls.size) return
        val url = ch.urls[urlIndex]
        if (player == null) return
        Log.i("XiaoHeiTV", "play ${ch.name} line[${urlIndex + 1}/${ch.urls.size}] = $url")

        infoMeta.text = lineLabel(ch)
        applyRadioUi(ch)

        // 音频台（以及刚从音频台切回视频）一律直接起播：
        // 预播槽把音轨整个禁用了，纯音频流进去会没有轨可播；而电台只有几十 KB
        // 的清单和 64k 分片，冷启动本来就在 1 秒内，不需要秒切流水线。
        if (ch.isAudio || activeChannel?.isAudio == true) {
            playDirect(ch, url)
            return
        }

        // ① 有槽已经把这个台缓冲好了：直接换画面，这是「秒切」的那条路。
        //    流水线里两个槽都可能命中，谁先 READY 用谁。
        val ready = preSlots.firstOrNull { s ->
            !s.failed && s.channel?.name == ch.name && s.player.playbackState == Player.STATE_READY
        }
        if (ready != null) {
            syncUrlIndexFromPre(ready, ch)
            swapToPre(ready)
            return
        }

        // ①b 槽里正在缓冲这个台、而且已经攒到数据，只是还没过 1.2s 起播门槛。
        //
        // 以前这种情况算「未命中」：去主播放器上再建一条一模一样的流。结果是两条
        // 同源流平分带宽，两条都变慢——等于自己拖自己 2~3 秒，还白占一个解码器。
        // 而那个槽只差最后几百毫秒就能出图，直接接管才是最快的。
        // 这一步覆盖的正是「连按两次方向键」这种最常见的场景：预测猜对了，
        // 但按下时槽还没 READY，于是每次都退化成冷启动。
        val warming = preSlots.firstOrNull { s ->
            !s.failed && s.channel?.name == ch.name &&
                s.player.playbackState == Player.STATE_BUFFERING &&
                // 直播的 timeline 是绝对值（十几位数），只能靠「缓冲点是否已越过播放点」
                // 判断是否真的下到数据；没数据的死槽不接管，交给下面直接起播换线。
                s.player.bufferedPosition > s.player.currentPosition
        }
        if (warming != null) {
            syncUrlIndexFromPre(warming, ch)
            showZapPending(ch)
            swapToPre(warming, allowBuffering = true)
            // 接管的是还在缓冲的播放器：必须上弦。它可能是条卡死的线，
            // 没有看门狗就会一直黑着没人管。
            if (player?.playbackState != Player.STATE_READY) armFirstFrameWatchdog(ch)
            return
        }

        // ② 没有现成画面可换：直接在主播放器上起播，不再「停下来等预播」。
        //
        // 原做法是把旧画面冻住、等预播槽变 READY（最多 3.5 秒）。实测这笔等待基本是白等：
        // 12 次切台里 3~4 次等到超时也没等到画面，超时后接管一个仍在缓冲的播放器还是黑的，
        // 用户要么盯着静帧、要么再按一次键。改成直接起播后，一次冷启动约 2.4~3 秒就有画面，
        // 最坏情况反而更短、而且结果确定（不再出现「切过去是黑的」）。
        //
        // 预播槽继续留在后台跑：它一旦就绪，onPreState 会在用户还没按下一键时把画面热切过去，
        // 所以慢源台也能在 1~2 秒后自动「补」成秒切。
        // 刚启动 / 上一个台彻底失败时也走这条路：主播放器直接起播，槽照旧留在后台。
        playDirect(ch, url, keepPrebuffer = true, immediate = immediate)
    }

    /**
     * 直接在主播放器上起播：没有可保留的旧画面时的兜底路径。
     *
     * [keepPrebuffer] true 时保留预播槽：切台未命中后直接起播，槽里那条正在缓冲的同一路流
     * 一旦 READY，onPreState 会立刻把画面热切过去（用户等 1~2 秒后自动「补」成秒切）。
     * 若这里把槽全停掉，下一次切台必然又没命中，形成「一 miss 到底」的连锁。
     */
    private fun playDirect(
        ch: Channel,
        url: String,
        keepPrebuffer: Boolean = false,
        /** 手动换源等明确操作跳过连按合并延迟，避免白等一个 coalesce 窗口 */
        immediate: Boolean = false
    ) {
        if (destroyed) return
        // 极快连按（间隔 <120ms）时把「需要冷启动」的请求合并成最后一次：
        // 实测 1 秒内连按 40 次会建 40 条流，老盒子的解码器实例和内存直接被打满。
        // 预播命中的热切换不经过这里；正常速度的切台（间隔 >120ms）也完全不受影响。
        val now = SystemClock.uptimeMillis()
        val wait = coalesceMs() - (now - lastDirectAt)
        if (!immediate && lastDirectAt > 0L && wait > 0L) {
            pendingDirect?.let { handler.removeCallbacks(it) }
            val task = Runnable { playDirectNow(ch, url, keepPrebuffer) }
            pendingDirect = task
            handler.postDelayed(task, wait)
            if (zapStartedAt > 0L) showZapPending(ch)
            return
        }
        if (immediate) {
            // 之前排队的合并任务若还挂着，稍后会用旧线路覆盖这次手动选择
            pendingDirect?.let { handler.removeCallbacks(it) }
            pendingDirect = null
        }
        playDirectNow(ch, url, keepPrebuffer)
    }

    private fun playDirectNow(ch: Channel, url: String, keepPrebuffer: Boolean = false) {
        // 合并任务可能在 onPause 之后才到期；后台绝不重新起流
        if (destroyed || !resumed) return
        val p = player ?: return
        lastDirectAt = SystemClock.uptimeMillis()
        pendingDirect = null
        Log.i("XiaoHeiTV", "directStart ${ch.name}（冷启动一次）")
        if (!keepPrebuffer) cancelPrebuffer()
        if (zapStartedAt > 0L) showZapPending(ch)
        // 这是所有切台路径的最后一道兜底：解码器或播放器状态异常时只记日志、不让它冒到主线程
        runCatching {
            activeChannel = ch
            stutterStart = 0L
            settledChannel = null
            p.volume = 1f
            setAudioEnabled(p, true)
            // playWhenReady 先置位，prepare 一完成立刻出画面，不用再等一次 play() 的回调
            p.playWhenReady = true
            p.setMediaItem(mediaItemOf(url), true)
            p.prepare()
            // 起播即上弦：正常 2~3s 出图会 disarm；「连上不给数据」的死线靠它兜底
            armFirstFrameWatchdog(ch)
            // 另一条兜底线：音频在走但视频帧一直不来（等关键帧/视频轨坏）时把画面拉回来
            armVideoWatchdog()
        }.onFailure {
            Log.w("XiaoHeiTV", "direct 起播失败 ${it.javaClass.simpleName}:${it.message}")
            CrashGuard.notePhase("directError")
            if (!destroyed) {
                errorHint.visibility = View.VISIBLE
                errorHint.text = "播放出错，请再按一次切台"
            }
        }
    }

    /** 地址里带 m3u8 就按 HLS 处理；没有后缀的（罕见）留给播放器自己判断 */
    private fun isHls(url: String): Boolean {
        val path = url.substringBefore('?').lowercase()
        // rtmp:// 是 FLV 流，交给提取器嗅探即可；绝不能套 HLS 的 MIME，
        // 否则播放器会按 m3u8 去解，直接报格式错误。
        if (path.startsWith("rtmp://") || path.startsWith("rtmps://")) return false
        // 电影轮播那批源是 live.metshop.top 的虎牙/YY 直播转流，路径 /huya/23734246
        // 是纯数字、没有扩展名，但返回的是 video/x-flv（渐进式流，不是 HLS）。
        // 套 HLS MIME 会让 ExoPlayer 按 m3u8 去解，直接 UnrecognizedInputFormat；
        // 交给 MediaParser/提取器嗅探 FLV 头才能正常起播。
        if (path.contains("live.metshop.top/")) return false
        if (path.endsWith(".m3u8") || path.endsWith(".m3u")) return true
        // 少数台（翡翠台 https://…/163189/fct/）清单地址是目录形式，没有扩展名。
        // 不给 MIME 提示时 ExoPlayer 会用提取器逐个嗅探，最后一个都对不上，
        // 直接抛 UnrecognizedInputFormatException —— 实测就是「翡翠台永远黑屏」。
        // 渐进式流（mp4/ts/flv/mkv）一定带扩展名，所以「末段没有点」判为 HLS 是安全的；
        // 内置清单里目前只有翡翠台命中这一条。
        val last = path.trimEnd('/').substringAfterLast('/')
        return !last.contains('.')
    }

    /**
     * 新台还在预播里缓冲时，屏幕放的仍是上一个台。
     * 这里立刻给出明确的「已经切了」反馈：OSD 与加载圈马上出现，出图后自动收起。
     * 画面不黑、旧台继续播，但用户不会再以为遥控没响应。
     */
    private fun showZapPending(ch: Channel) {
        if (fullscreen) {
            infoBar.visibility = View.VISIBLE
            infoName.text = ch.name
            infoMeta.text = "切换中…"
            handler.removeCallbacks(hideInfo)
        }
        loadingBar.visibility = View.VISIBLE
    }

    private fun clearZapPending() {
        loadingBar.visibility = View.GONE
        // 画面稳住了才开始盯节目单：切台过程中节目名本来就不可信
        handler.removeCallbacks(programTick)
        handler.postDelayed(programTick, PROGRAM_TICK_MS)
        val ch = currentChannel ?: return
        infoMeta.text = lineLabel(ch)
    }

    private fun lineLabel(ch: Channel): String = when {
        // 播客/有声书没有「线路」，只有「这一档一共多少集（章）」
        ch.isPodcast && isAudiobook(ch) ->
            if (currentEpisode != null && panelEpisodes.isNotEmpty()) "有声书 · 共 ${panelEpisodes.size} 章"
            else "有声书 · 点播"
        ch.isPodcast -> if (currentEpisode != null && panelEpisodes.isNotEmpty()) {
            "播客 · 共 ${panelEpisodes.size} 集"
        } else {
            "播客 · 点播"
        }
        ch.isAudio -> "网络电台 · 线路 ${orderPos + 1}/${ch.urls.size.coerceAtLeast(1)}"
        else -> "${ch.group} · 线路 ${orderPos + 1}/${ch.urls.size.coerceAtLeast(1)}"
    }

    /** 电台没有画面：动态壁纸铺底 + 台名居中，避免黑屏被误认为「没播出来」 */
    /** 流里报上来的曲目；null 表示这个台还没给出（多数台本来就不发） */
    private var nowPlayingTitle: String? = null

    /** 等了 [NOW_PLAYING_WAIT_MS] 还没有曲目就别一直空着——大多数台确实没有这个信息 */
    private val nowPlayingFallback = Runnable {
        if (!destroyed && radioMode && nowPlayingTitle == null) {
            radioNowPlaying.text = "直播中 · 该台未提供曲目信息"
            radioNowPlaying.visibility = View.VISIBLE
        }
    }

    /**
     * ICY 曲目回调。注意它跑在播放器的**加载线程**上：
     * 一是必须切回主线程改界面，二是绝不能往上抛异常（会把电台直接打断）。
     */
    private fun onRadioTitle(title: String) {
        handler.post {
            if (destroyed || !radioMode) return@post
            handler.removeCallbacks(nowPlayingFallback)
            nowPlayingTitle = title
            // 后台核对用：曲目来自流内元数据，不是猜的
            Log.d("XiaoHeiTV", "曲目 ${currentChannel?.name}: $title")
            radioNowPlaying.text = title
            radioNowPlaying.visibility = View.VISIBLE
        }
    }

    private fun applyRadioUi(ch: Channel) {
        val audio = ch.isAudio
        radioOverlay.visibility = if (audio) View.VISIBLE else View.GONE
        if (audio) {
            val ep = currentEpisode
            val podcast = ch.isPodcast && ep != null
            val book = podcast && isAudiobook(ch)
            radioKicker.text = when {
                book -> "有声书 · 正在播放"
                podcast -> "播客 · 正在播放"
                else -> "网络电台 · 正在播放"
            }
            if (podcast) {
                if (book) {
                    // 听书时屏幕中间放书名：章节名下面单独一行，两者都不至于挤成两行半
                    radioName.text = ch.name
                    radioName.setTextSize(android.util.TypedValue.COMPLEX_UNIT_SP, 30f)
                    radioName.maxLines = 1
                    radioName.ellipsize = android.text.TextUtils.TruncateAt.END
                    radioName.maxWidth = (resources.displayMetrics.widthPixels * 0.62f).toInt()
                } else {
                    // 分集标题普遍很长：小一号、最多两行、限宽，避免横穿整个屏幕
                    radioName.text = ep!!.title
                    radioName.setTextSize(android.util.TypedValue.COMPLEX_UNIT_SP, 24f)
                    radioName.maxLines = 2
                    radioName.ellipsize = android.text.TextUtils.TruncateAt.END
                    radioName.maxWidth = (resources.displayMetrics.widthPixels * 0.62f).toInt()
                }
                podcastProgress.visibility = View.VISIBLE
                playPauseBtn.visibility = View.VISIBLE
                refreshPlayPauseIcon()
                updatePodcastProgress()
            } else {
                radioName.text = ch.name
                radioName.setTextSize(android.util.TypedValue.COMPLEX_UNIT_SP, 34f)
                radioName.maxLines = 1
                radioName.ellipsize = null
                radioName.maxWidth = Int.MAX_VALUE
                podcastProgress.visibility = View.GONE
                playPauseBtn.visibility = View.GONE
                // 从播客切到普通电台：字幕和上一集一起退场
                transcriptSeq++
                clearSubtitle()
            }
            // 换台换配色，同一个台永远同一套
            radioBackdrop.setStation(ch.name)

            // 上一台的曲目必须先清掉，否则「中国之声」下面会挂着上海台的歌
            nowPlayingTitle = null
            handler.removeCallbacks(nowPlayingFallback)
            if (podcast) {
                if (book) {
                    // 书：中间是书名，这行正好放「第几回」，听长书时很有用
                    radioNowPlaying.text = ep!!.title
                    radioNowPlaying.visibility = View.VISIBLE
                } else {
                    // 播客的标题上面已经写了这一集的名字，这行留着只是占位
                    radioNowPlaying.visibility = View.GONE
                }
            } else {
                radioNowPlaying.text = ""
                // 占位而不是 GONE：曲目一到就填字，布局不会跟着跳一下
                radioNowPlaying.visibility = View.INVISIBLE
                handler.postDelayed(nowPlayingFallback, NOW_PLAYING_WAIT_MS)
            }
        } else {
            nowPlayingTitle = null
            handler.removeCallbacks(nowPlayingFallback)
            podcastProgress.visibility = View.GONE
            playPauseBtn.visibility = View.GONE
            stopPodcastTick()
        }
        // 视频态一帧都不画；退后台（resumed=false）同样停表
        radioBackdrop.setAnimating(audio && resumed)
    }

    private fun showInfo() {
        // 列表模式下顶部 OSD 会压在面板标题上，且面板本身就写了频道名，没必要重复
        if (!fullscreen) {
            handler.removeCallbacks(hideInfo)
            infoBar.visibility = View.GONE
            return
        }
        infoBar.visibility = View.VISIBLE
        infoName.text = currentChannel?.name ?: ""
        updateInfoProgram()
        handler.removeCallbacks(hideInfo)
        // 带节目名时多停 2 秒：「正在播 XXX　·　接下来 YYY」一行读完需要的时间比单看台名长
        handler.postDelayed(
            hideInfo,
            if (infoProgram.visibility == View.VISIBLE) INFO_HOLD_PROGRAM_MS else INFO_HOLD_MS
        )
    }

    private fun loadEpg() {
        if (epgLoading) return
        epgLoading = true
        Thread {
            val map = try {
                EpgRepository.load(this)
            } catch (_: Exception) {
                emptyMap()
            }
            runOnUiThread {
                epgLoading = false
                if (destroyed || isFinishing || map.isEmpty()) return@runOnUiThread
                epgMap = map
                channelAdapter.setEpg(map)
                updateInfoProgram()
                if (!fullscreen) {
                    when {
                        laneNow() == 0 -> focusGroupAt(groupIndex)
                        laneNow() == 1 -> focusProvinceAt(provinceCursor)
                        else -> focusChannelAt(focusedChannelPosition())
                    }
                }
            }
        }.start()
    }

    private fun updateInfoProgram() {
        val ch = currentChannel
        val entry = if (ch != null) epgMap[EpgRepository.normalize(ch.name)] else null
        val cur = entry?.current?.title
        val nx = entry?.next?.title
        val text = when {
            !cur.isNullOrEmpty() && !nx.isNullOrEmpty() -> "正在播 $cur　·　接下来 $nx"
            !cur.isNullOrEmpty() -> "正在播 $cur"
            !nx.isNullOrEmpty() -> "接下来 $nx"
            else -> ""
        }
        // 记下已经露过面的节目名，换档提示才知道「这个用户已经知道了吗」
        if (!cur.isNullOrEmpty()) programTitleShown = cur
        infoProgram.text = text
        infoProgram.visibility = if (text.isEmpty()) View.GONE else View.VISIBLE
    }

    /**
     * 节目换档提示。
     *
     * 全屏看直播时没人会主动按遥控器去查「现在到底在播什么」，而节目单每半小时就会翻一页。
     * 这里每 30 秒对一次表，发现节目名变了就把顶部信息浮出来 6 秒（台名 + 新节目 + 接下来），
     * 然后自己收起来。只有节目真的换了才打扰，没换就一直安静。
     */
    private val programTick = object : Runnable {
        override fun run() {
            handler.removeCallbacks(this)
            if (destroyed || !resumed) return
            val ch = currentChannel ?: return
            if (ch.isAudio || ch.isPodcast) return
            handler.postDelayed(this, PROGRAM_TICK_MS)
            val cur = epgMap[EpgRepository.normalize(ch.name)]?.current?.title
            if (cur.isNullOrEmpty() || cur == programTitleShown) return
            programTitleShown = cur
            if (fullscreen) showInfo()
        }
    }

    /** 长按 OK：收藏 / 取消收藏 */
    private fun toggleFavorite(ch: Channel, force: Boolean = false) {
        // 焦点在分组栏时，长按 OK 不应该收藏「当前正在播的台」（那是误触）；
        // 地区项是伪频道（urls 为空），本来就不该进收藏
        if (laneNow() == 0 && !force) return
        if (isProvinceEntry(ch)) return
        store.toggleFavorite(ch.name)
        val added = ch.name in store.favorites
        // 收藏变化会影响「收藏」分组的成员，需要重建分组再恢复选中项
        val keepGroup = if (groups.getOrNull(groupIndex)?.name == ChannelGroups.FAVORITE) {
            ChannelGroups.FAVORITE
        } else {
            groups.getOrNull(groupIndex)?.name
        }
        buildGroups(store.favorites)
        val idx = groups.indexOfFirst { it.name == keepGroup }
        selectGroup(if (idx >= 0) idx else 0)
        channelAdapter.updateFavorites(store.favorites)
        safeToast(if (added) "已收藏：${ch.name}" else "已取消收藏：${ch.name}")
        handler.postDelayed({
            if (destroyed) return@postDelayed
            val pos = channelAdapter.positionOf(ch.name)
            if (pos >= 0) focusChannelAt(pos)
        }, 60)
    }

    // ---------------------------------------------------------------- 有声书

    /** 播客与有声书都是点播内容：统一排在视频源之后，切台序列里会被排除 */
    private fun catalogChannels(): List<Channel> =
        PodcastCatalog.shows.map { PodcastCatalog.asChannel(it) } +
            AudiobookCatalog.books.map { AudiobookCatalog.asChannel(it) }

    /** 这本书（频道行）是不是有声书 */
    private fun isAudiobook(ch: Channel?): Boolean =
        ch != null && ch.group == ChannelGroups.AUDIOBOOK

    /**
     * 打开书架。
     *
     * 有声书和播客共用这一层：都是「一档 RSS 专辑 = 一个封面」，
     * 区别只在数据源与文案，所以合成一个入口，靠 [kind] 分。
     * 书架是全屏的一层，和分集面板同级：右栏只有屏宽 1/3，摆不下封面墙。
     * 记住刚才在听的是哪一档，焦点直接落在它上面。
     */
    private fun openShelf(kind: String = ChannelGroups.AUDIOBOOK) {
        if (destroyed || shelfOpen) return
        shelfOpen = true
        shelfKind = kind
        setListPanelVisible(false)
        handler.removeCallbacks(hideInfo)
        infoBar.visibility = View.GONE
        shelfPanel.visibility = View.VISIBLE

        val isBook = kind == ChannelGroups.AUDIOBOOK
        val playing = currentChannel?.takeIf {
            if (isBook) isAudiobook(it) else it.isPodcast && !isAudiobook(it)
        }?.name

        if (isBook) {
            shelfTitle.text = "有声书"
            shelfAdapter.submitSections(
                sectionsOf(AudiobookCatalog.CATEGORIES, AudiobookCatalog.shelf),
                playing
            ) { it.author }
            shelfMeta.text = "${AudiobookCatalog.shelf.size} 本 · " +
                AudiobookCatalog.CATEGORIES.joinToString(" · ")
            shelfHint.text = "↑↓←→ 选书　OK 打开章节目录　返回键 回分组"
        } else {
            shelfTitle.text = "播客"
            shelfAdapter.submitSections(
                sectionsOf(PodcastCatalog.CATEGORIES, PodcastCatalog.shelf),
                playing
            ) { it.author }
            shelfMeta.text = "${PodcastCatalog.shelf.size} 档 · " +
                PodcastCatalog.CATEGORIES.joinToString(" · ")
            shelfHint.text = "↑↓←→ 选节目　OK 查看分集　返回键 回分组"
        }
        val idx = (if (playing != null) shelfAdapter.positionOf(playing) else -1).coerceAtLeast(0)
        focusBookAt(idx)
    }

    /**
     * 把清单按分类切成「分节」。
     *
     * 分类顺序按传入的固定表，不按字符串排（中文按 Unicode 排出来是乱的）；
     * 远端目录里没写分类或写了个不认识的，统一落到最后一节「其他」，一档都不丢。
     */
    private fun sectionsOf(
        categories: List<String>,
        items: List<PodcastShow>
    ): List<Pair<String, List<PodcastShow>>> {
        val byCategory = items.groupBy { it.category }
        val ordered = categories.map { it to byCategory[it].orEmpty() } +
            ("其他" to items.filter { it.category !in categories })
        return ordered.filter { it.second.isNotEmpty() }
    }

    /** 关掉书架：回到打开它的那个分组（有声书 / 播客） */
    private fun closeShelf() {
        if (!shelfOpen) return
        val kind = shelfKind
        shelfOpen = false
        shelfPanel.visibility = View.GONE
        applyFullscreen(false, persist = false)
        val gi = groups.indexOfFirst { it.name == kind }
        if (gi >= 0) {
            selectGroup(gi)
            backToGroups()
        }
    }

    private fun focusBookAt(index: Int) {
        // 分类标题不可聚焦：要落的位置正好是个标题，就往下挪到本节第一张卡片
        var i = index.coerceAtLeast(0)
        while (i < shelfAdapter.size() && shelfAdapter.isHeader(i)) i++
        if (i >= shelfAdapter.size()) return
        val target = i
        // 直接滚到卡片会把上一行的分类标题顶出屏幕，打开书架第一眼就看不到「故事纪实」这类分段。
        // 上面紧挨着标题时，按标题对齐，标题连同卡片一起露出来。
        if (i - 1 >= 0 && shelfAdapter.isHeader(i - 1)) {
            (shelfGrid.layoutManager as? GridLayoutManager)
                ?.scrollToPositionWithOffset(i - 1, 0)
                ?: shelfGrid.scrollToPosition(target)
        } else {
            shelfGrid.scrollToPosition(target)
        }
        // 书架刚从 GONE 变 VISIBLE，同一帧里还没有 ViewHolder，直接 requestFocus 会落空。
        // 这里重试几轮，最坏退回「把焦点给网格」——至少方向键还能用。
        var tries = 0
        val task = object : Runnable {
            override fun run() {
                if (destroyed || !shelfOpen || panelOpen) return
                val view = shelfGrid.findViewHolderForAdapterPosition(target)?.itemView
                if (view != null && view.requestFocus()) return
                if (++tries >= 6) {
                    shelfGrid.requestFocus()
                    return
                }
                handler.postDelayed(this, 50L)
            }
        }
        handler.postDelayed(task, 30L)
    }

    private fun bookFocusPosition(): Int {
        val focused = shelfGrid.focusedChild ?: return -1
        return shelfGrid.getChildAdapterPosition(focused)
    }

    private fun openFocusedBook() {
        val pos = bookFocusPosition()
        // 焦点理论上不会停在分类标题上（它不可聚焦），保险还是兜一层：跳过标题找第一档
        val show = shelfAdapter.itemAt(if (pos >= 0) pos else 0)
            ?: shelfAdapter.firstBook()
            ?: return
        openBook(show)
    }

    private fun openBook(show: PodcastShow) {
        val kind = shelfKind
        // 只在自己这一层里找：书和播客可能有同名条目，跨层取会打开错的东西
        val ch = allChannels.firstOrNull { it.isPodcast && it.group == kind && it.name == show.name }
            ?: if (kind == ChannelGroups.PODCAST) PodcastCatalog.asChannel(show)
            else AudiobookCatalog.asChannel(show)
        openEpisodePanel(ch)
    }

    // ---------------------------------------------------------------- 播客

    /**
     * 打开某一档的分集面板。
     *
     * 内存里有缓存就直接画（切换档目 0 延迟），没有就先转圈再去拉 RSS：
     * 单档 RSS 常有几百 KB 到几 MB，放在主线程解析会直接把界面卡住。
     */
    private fun openEpisodePanel(ch: Channel) {
        if (destroyed) return
        val show = PodcastCatalog.byName(ch.name) ?: return
        // 从书架点进来：返回时回书架。从两栏列表点进来：返回时回列表
        panelFromShelf = shelfOpen
        panelShow = show
        panelOpen = true
        episodePanel.visibility = View.VISIBLE
        setListPanelVisible(false)
        handler.removeCallbacks(hideInfo)
        infoBar.visibility = View.GONE
        episodeShowName.text = show.name
        episodeShowMeta.text = showMetaText(show, 0)
        applyEpisodeCover(show)

        val cached = podcastStore.memory(show.id)
        if (cached != null) {
            submitEpisodes(cached)
        } else {
            panelEpisodes = emptyList()
            episodeAdapter.submit(
                emptyList(), currentEpisode?.id,
                book = show.isBook
            )
            episodeEmpty.visibility = View.GONE
            episodeLoading.visibility = View.VISIBLE
            episodeShowMeta.text = showMetaText(show, 0) +
                (if (show.isBook) " · 正在获取章节…" else " · 正在获取分集…")
            loadEpisodes(show)
        }
        handler.postDelayed({
            if (destroyed || !panelOpen) return@postDelayed
            val pos = episodeAdapter.positionOf(currentEpisode?.id)
            focusEpisodeAt(if (pos >= 0) pos else 0)
        }, 80)
    }

    private fun loadEpisodes(show: PodcastShow) {
        val seq = ++podcastLoadSeq
        Thread {
            val list = runCatching { podcastStore.episodes(show) }.getOrElse { emptyList() }
            runOnUiThread {
                if (destroyed || isFinishing) return@runOnUiThread
                // 用户可能已经退出或者换了一档：回来的是旧结果就丢掉
                if (!panelOpen || panelShow?.id != show.id || seq != podcastLoadSeq) return@runOnUiThread
                submitEpisodes(list)
            }
        }.start()
    }

    private fun submitEpisodes(list: List<PodcastEpisode>) {
        panelEpisodes = list
        episodeLoading.visibility = View.GONE
        episodeAdapter.submit(
            list, currentEpisode?.id,
            book = panelShow?.isBook == true
        )
        val show = panelShow
        episodeShowMeta.text = if (show == null) "" else showMetaText(show, list.size)
        if (list.isEmpty()) {
            val book = show?.isBook == true
            episodeEmpty.text = if (book) "这本书暂时取不到章节\n检查网络后再进来试试"
            else "这一档暂时取不到分集\n检查网络后再进来试试"
            episodeEmpty.visibility = View.VISIBLE
            return
        }
        episodeEmpty.visibility = View.GONE
        val pos = episodeAdapter.positionOf(currentEpisode?.id)
        focusEpisodeAt(if (pos >= 0) pos else 0)
    }

    /** 章节面板的副标题：书用「分类 · 播讲 · 共 N 章」，播客用「分类 · 作者 · 共 N 集」 */
    private fun showMetaText(show: PodcastShow, count: Int): String {
        val head = listOf(show.category, show.author).filter { it.isNotEmpty() }.joinToString(" · ")
        val unit = if (show.isBook) "章" else "集"
        return when {
            count <= 0 -> head
            head.isEmpty() -> "共 $count $unit"
            else -> "$head · 共 $count $unit"
        }
    }

    /** 封面只给书：播客没有封面字段，这排留 GONE，标题照旧贴着顶边 */
    private fun applyEpisodeCover(show: PodcastShow) {
        if (show.cover.isEmpty()) {
            episodeCover.visibility = View.GONE
            episodeCover.setImageDrawable(null)
            return
        }
        episodeCover.visibility = View.VISIBLE
        val radius = (resources.displayMetrics.density * 10f).toInt()
        Glide.with(episodeCover)
            .load(show.cover)
            .apply(RequestOptions.bitmapTransform(RoundedCorners(radius)))
            .into(episodeCover)
    }

    private fun focusEpisodeAt(index: Int) {
        if (index < 0 || index >= episodeAdapter.size()) return
        (episodeList.layoutManager as? LinearLayoutManager)?.scrollToPositionWithOffset(
            index, episodeList.height / 3
        )
        handler.postDelayed({
            if (destroyed || !panelOpen) return@postDelayed
            episodeList.findViewHolderForAdapterPosition(index)?.itemView?.requestFocus()
        }, 40)
    }

    /** 关掉分集面板：回书架（如果是从书架进来的），否则回两栏列表 */
    private fun closeEpisodePanel() {
        if (!panelOpen) return
        panelOpen = false
        episodePanel.visibility = View.GONE
        if (panelFromShelf && shelfOpen) {
            panelFromShelf = false
            shelfPanel.visibility = View.VISIBLE
            val idx = shelfAdapter.positionOf(panelShow?.name ?: "")
            focusBookAt(if (idx >= 0) idx else 0)
            return
        }
        panelFromShelf = false
        applyFullscreen(false, persist = false)
        // 播客和书都可能不在当前分组里（听了一本书，列表却停在央视）：先把组切过去
        val group = allChannels.firstOrNull { it.isPodcast && it.name == panelShow?.name }?.group
        val gi = groups.indexOfFirst { it.name == group }
        if (gi >= 0 && gi != groupIndex) selectGroup(gi)
        val pos = channelAdapter.positionOf(panelShow?.name ?: "")
        if (pos >= 0) {
            focusInGroups = false
            channelList.requestFocus()
            focusChannelAt(pos)
        }
    }

    /**
     * 分集面板按 OK：
     *   焦点就在正在播的那一集 → 暂停 / 继续（不再从头播一遍）
     *   焦点在别的集         → 起播那一集
     */
    private fun playFocusedEpisode() {
        val show = panelShow ?: return
        val pos = episodeList.focusedChild?.let { episodeList.getChildAdapterPosition(it) } ?: -1
        val ep = episodeAdapter.itemAt(if (pos >= 0) pos else 0) ?: return
        if (ep.id == currentEpisode?.id && panelShow?.name == currentChannel?.name) {
            togglePodcastPlayback()
        } else {
            playEpisode(show, ep)
        }
    }

    /** 播客播放 / 暂停：只翻 playWhenReady，不重建播放器，进度和字幕原地停住 */
    private fun togglePodcastPlayback() {
        val p = player
        if (p == null || currentEpisode == null) return
        // IDLE（比如刚从后台回来还没起播）时 playWhenReady 翻了也没用，重新起播
        if (p.playbackState == Player.STATE_IDLE) {
            val ch = currentChannel ?: return
            val ep = currentEpisode ?: return
            val show = PodcastCatalog.byName(ch.name) ?: return
            playEpisode(show, ep)
            return
        }
        val play = !p.playWhenReady
        podcastPaused = !play
        runCatching { p.playWhenReady = play }
        episodeAdapter.setPlaying(currentEpisode?.id, paused = !play)
        refreshPlayPauseIcon()
        updatePodcastProgress()
        if (!play) savePodcastPosition()
        showInfo()
    }

    /**
     * 播一集。
     *
     * 和电台共用同一条「纯音频直通」的起播路径：不走预播双槽（槽里音轨是禁用的），
     * 也不做清单广告过滤（m4a/mp3 不是 HLS，过滤器本来也帮不上忙）。
     * 视频台的切台流水线一行没动。
     */
    private fun playEpisode(show: PodcastShow, ep: PodcastEpisode) {
        if (destroyed) return
        val ch = allChannels.firstOrNull { it.isPodcast && it.name == show.name }
            ?: PodcastCatalog.asChannel(show)
        CrashGuard.noteChannel(ch.name)
        CrashGuard.notePhase("podcast")
        // 换到另一集之前先把上一集的进度存下来，不然最多会丢 5 秒
        if (currentEpisode != null) savePodcastPosition()
        currentChannel = ch
        currentEpisode = ep
        podcastPaused = false
        radioMode = true
        autoTries = 0
        playStartedAt = SystemClock.uptimeMillis()
        zapStartedAt = 0L
        store.lastChannelName = ch.name
        channelAdapter.setPlaying(ch.name)
        errorHint.visibility = View.GONE
        panelOpen = false
        episodePanel.visibility = View.GONE
        // 开始播放就退出书架/章节这两层：全屏看的是播放页，书架留在后面会挡住画面
        panelFromShelf = false
        shelfOpen = false
        shelfPanel.visibility = View.GONE
        infoMeta.text = lineLabel(ch)
        applyFullscreen(true, persist = true)
        applyRadioUi(ch)
        showInfo()
        // 续播：听到一半的集接着上次的位置；只听了几秒、或已经快听完了就从头开始
        val saved = store.podcastPosition(ep.id)
        val dur = ep.durationMs
        pendingSeekMs = if (saved > RESUME_MIN_MS && (dur <= 0 || saved < dur - RESUME_TAIL_MS)) saved else 0L
        episodeAdapter.setPlaying(ep.id)
        playDirect(ch, ep.url)
        schedulePodcastTick()
        loadTranscript(ep)
    }

    /**
     * 字幕加载：下载 VTT 可能要几百毫秒，绝不能卡住起播。
     * 先清掉上一集的字幕，加载完再按当前播放位置立即对上一句。
     */
    private fun loadTranscript(ep: PodcastEpisode) {
        val seq = ++transcriptSeq
        clearSubtitle()
        val url = ep.transcriptUrl
        if (url.isEmpty()) return
        Thread {
            val cues = runCatching { transcriptStore.cues(url) }.getOrDefault(emptyList())
            handler.post {
                if (destroyed || seq != transcriptSeq || currentEpisode?.id != ep.id) return@post
                activeCues = cues
                if (cues.isEmpty()) clearSubtitle() else updateSubtitle(player?.currentPosition ?: 0L)
            }
        }.start()
    }

    /** 每一秒的进度刷新顺带对一句字幕；快进、续播 seek 后也会立刻走到这里 */
    private fun updateSubtitle(posMs: Long) {
        val cue = PodcastTranscript.cueAt(activeCues, posMs)
        if (cue == null || !radioMode) {
            podcastSubtitle.visibility = View.GONE
            return
        }
        if (podcastSubtitle.text.toString() != cue.text) podcastSubtitle.text = cue.text
        podcastSubtitle.visibility = View.VISIBLE
    }

    private fun clearSubtitle() {
        activeCues = emptyList()
        podcastSubtitle.text = ""
        podcastSubtitle.visibility = View.GONE
    }

    /** 全屏上下键：上一集 / 下一集 */
    private fun stepEpisode(dir: Int) {
        val show = panelShow ?: PodcastCatalog.byName(currentChannel?.name ?: "") ?: return
        val cur = currentEpisode ?: return
        val list = panelEpisodes
        if (list.size < 2) {
            safeToast("这一档只取到一集")
            return
        }
        val idx = list.indexOfFirst { it.id == cur.id }
        val next = if (idx < 0) 0 else ((idx + dir) % list.size + list.size) % list.size
        playEpisode(show, list[next])
    }

    /** 全屏左右键：快退 / 快进 */
    private fun seekBy(deltaMs: Long) {
        val p = player ?: return
        val dur = p.duration.takeIf { it > 0L } ?: currentEpisode?.durationMs ?: 0L
        if (dur <= 0L) return
        val target = (p.currentPosition + deltaMs).coerceIn(0L, dur)
        runCatching { p.seekTo(target) }
        updatePodcastProgress()
        safeToast(if (deltaMs > 0) "快进 15 秒" else "快退 15 秒")
        showInfo()
    }

    private fun updatePodcastProgress() {
        val p = player ?: return
        val ep = currentEpisode ?: return
        val pos = p.currentPosition.coerceAtLeast(0L)
        val dur = p.duration.takeIf { it > 0L } ?: ep.durationMs
        podcastBar.progress = if (dur > 0L) ((pos * 1000) / dur).toInt().coerceIn(0, 1000) else 0
        podcastTime.text = fmtTime(pos) + " / " + (if (dur > 0L) fmtTime(dur) else "--:--") +
            if (p.playWhenReady) "　← → 前后 15 秒" else "　已暂停 · OK 继续"
        refreshPlayPauseIcon()
        updateSubtitle(pos)
    }

    /**
     * 播放页按钮图标跟随播放状态：播放中显示「暂停」图标，暂停时显示「播放」图标。
     * 触屏点它 = 开关；电视端按 OK 键走同一条 [togglePodcastPlayback]，图标同样会变。
     */
    private fun refreshPlayPauseIcon() {
        if (!::playPauseBtn.isInitialized) return
        val playing = player?.playWhenReady == true
        val res = if (playing) R.drawable.ic_episode_pause else R.drawable.ic_episode_play
        if (res != playPauseIconRes) {
            playPauseIconRes = res
            playPauseBtn.setImageResource(res)
            playPauseBtn.contentDescription = if (playing) "暂停" else "播放"
        }
    }

    private val podcastTick = object : Runnable {
        override fun run() {
            if (destroyed || !resumed || currentEpisode == null) return
            updatePodcastProgress()
            if (++tickSaveCounter >= 5) {
                tickSaveCounter = 0
                savePodcastPosition()
            }
            handler.postDelayed(this, 1000L)
        }
    }

    private fun schedulePodcastTick() {
        handler.removeCallbacks(podcastTick)
        handler.postDelayed(podcastTick, 1000L)
    }

    private fun stopPodcastTick() {
        handler.removeCallbacks(podcastTick)
        transcriptSeq++
        clearSubtitle()
        savePodcastPosition()
    }

    private fun savePodcastPosition() {
        val ep = currentEpisode ?: return
        val pos = runCatching { player?.currentPosition ?: 0L }.getOrDefault(0L)
        if (pos > 0L) store.setPodcastPosition(ep.id, pos)
    }

    private fun fmtTime(ms: Long): String {
        val s = (ms / 1000).coerceAtLeast(0L)
        val h = s / 3600
        val m = (s % 3600) / 60
        val sec = s % 60
        return if (h > 0) String.format(Locale.US, "%d:%02d:%02d", h, m, sec)
        else String.format(Locale.US, "%02d:%02d", m, sec)
    }

    // ---------------------------------------------------------------- 按键

    private fun handleOkShort() {
        // 书架里 OK＝打开这本书的章节目录
        if (shelfOpen) {
            openFocusedBook()
            return
        }
        if (fullscreen) {
            // 播客全屏按 OK＝播放 / 暂停（和遥控器上的播放键一个心智）；
            // 想回分集用返回键，逐层退出更稳，不会在「暂停」和「回列表」之间反复横跳
            if (currentEpisode != null) {
                togglePodcastPlayback()
                return
            }
            showListOnCurrentChannel()
            return
        }
        if (laneNow() == 0) {
            // 停在「有声书」/「播客」上按 OK：直接铺开封面墙（右栏太窄，摆不下书架）
            val g = groups.getOrNull(groupIndex)?.name
            if (g == movieGroupName) openMovie()
            else if (g == ChannelGroups.AUDIOBOOK || g == ChannelGroups.PODCAST) openShelf(g)
            else enterChannels()
            return
        }
        // 焦点在地区列：OK＝进这一省的频道。发版里这一步是「下钻、右栏换成该省频道」，
        // 现在第三列本来就并排在右边，所以动作不变、只是地区列不再消失。
        if (laneNow() == 1) {
            val prov = localProvinces.getOrNull(focusedProvincePosition())
            if (prov != null) drillProvince(prov)
            return
        }
        val ch = focusedChannel() ?: return
        if (ch.isPodcast) {
            openEpisodePanel(ch)
            return
        }
        if (ch.name == currentChannel?.name) toggleFullscreen() else playChannel(ch)
    }

    override fun dispatchKeyEvent(event: KeyEvent): Boolean {
        // 部分蓝牙遥控 / 投影仪把「返回」送成 ESCAPE 而非 BACK，归一到 BACK，
        // 让下面所有逐层回退逻辑（全屏→列表→退出）自动覆盖，无需改每一处判断。
        val rawCode = event.keyCode
        val code = if (RemoteKeys.isBack(rawCode) && rawCode != RemoteKeys.BACK)
            RemoteKeys.BACK else rawCode
        val isOk = isOkKey(code)

        // 手动换源 / 投屏对话框自己处理方向 / OK / 返回，别被下面的全局按键逻辑抢走
        if (sourceDialog?.isShowing == true || castDialog?.isShowing == true) return super.dispatchKeyEvent(event)

        // 启动后 1 秒内吞掉方向键与 OK，避免系统残留事件误触
        if (justLaunched() && (isOk || code == KeyEvent.KEYCODE_DPAD_UP ||
                code == KeyEvent.KEYCODE_DPAD_DOWN || code == KeyEvent.KEYCODE_DPAD_LEFT ||
                code == KeyEvent.KEYCODE_DPAD_RIGHT)
        ) {
            return true
        }

        // ---- 「菜单 / 设置」键：统一作为手动换源 ----
        // 任何页面（频道列表、全屏、分组列、地区列、分集、书架）按菜单键都弹换源：
        // 优先取焦点所在频道，拿不到就用正在播的台；确实没有线路时才回退到设置。
        if (isSettingsKey(code)) {
            if (event.action == KeyEvent.ACTION_DOWN && event.repeatCount == 0) {
                val ch = focusedChannel()?.takeIf { it.urls.isNotEmpty() }
                    ?: currentChannel?.takeIf { it.urls.isNotEmpty() }
                if (ch != null) openSourcePicker(ch) else openSettings()
            }
            return true
        }


        // ---- 分集面板：上下键交给 RecyclerView 自己挪焦点，其余按键在这里判 ----
        if (panelOpen) {
            if (isOk) {
                if (event.action == KeyEvent.ACTION_DOWN && event.repeatCount == 0) playFocusedEpisode()
                return true
            }
            when (code) {
                KeyEvent.KEYCODE_BACK, KeyEvent.KEYCODE_DPAD_LEFT -> {
                    if (event.action == KeyEvent.ACTION_DOWN) closeEpisodePanel()
                    return true
                }
                KeyEvent.KEYCODE_DPAD_UP, KeyEvent.KEYCODE_DPAD_DOWN ->
                    return super.dispatchKeyEvent(event)
                else -> return true
            }
        }

        // ---- 书架：四向键交给网格自己挪焦点，返回键退出 ----
        if (shelfOpen) {
            if (isOk) {
                if (event.action == KeyEvent.ACTION_DOWN && event.repeatCount == 0) openFocusedBook()
                return true
            }
            when (code) {
                KeyEvent.KEYCODE_BACK -> {
                    if (event.action == KeyEvent.ACTION_DOWN) closeShelf()
                    return true
                }
                KeyEvent.KEYCODE_DPAD_LEFT -> {
                    // 已经在最左一列：再按左就退出书架，和列表里「左键收起」一致
                    if (event.action == KeyEvent.ACTION_DOWN) {
                        val pos = bookFocusPosition()
                        if (pos < 0 || pos % BOOK_COLUMNS == 0) {
                            closeShelf()
                            return true
                        }
                    }
                    return super.dispatchKeyEvent(event)
                }
                KeyEvent.KEYCODE_DPAD_UP, KeyEvent.KEYCODE_DPAD_DOWN,
                KeyEvent.KEYCODE_DPAD_RIGHT -> return super.dispatchKeyEvent(event)
                else -> return true
            }
        }

        // ---- 播放页按钮持有焦点时，OK 就是按这个按钮（触屏页转电视遥控时的兜底）----
        if (isOk && ::playPauseBtn.isInitialized && playPauseBtn.hasFocus()) {
            if (event.action == KeyEvent.ACTION_UP) togglePodcastPlayback()
            return true
        }

        // ---- OK / ENTER：短按与长按分开处理 ----
        if (isOk) {
            // 焦点在猫头上：OK ＝ 进设置（这里没有「长按收藏」的语义，按住也算短按）
            if (brandLogo.hasFocus()) {
                if (event.action == KeyEvent.ACTION_UP) openSettings()
                return true
            }
            if (event.action == KeyEvent.ACTION_DOWN) {
                if (event.repeatCount == 0) {
                    longPressFired = false
                    okDownTime = event.eventTime
                    // 按住 450ms 立即收藏（即时反馈）；即使这个计时器被主线程拖延，
                    // 抬起时还会用「按住时长」再判一次，双保险
                    handler.postDelayed(longPressRunnable, 450)
                }
                return true
            }
            if (event.action == KeyEvent.ACTION_UP) {
                handler.removeCallbacks(longPressRunnable)
                val held = event.eventTime - okDownTime
                if (held >= longPressThreshold) {
                    // 长按：若计时器没来得及跑，这里补一次
                    if (!longPressFired) {
                        longPressFired = true
                        focusedChannel()?.let {
                            if (laneNow() != 0) toggleFavorite(it)
                        }
                    }
                } else if (!longPressFired) {
                    handleOkShort()
                }
                longPressFired = false
                return true
            }
        }

        if (event.action != KeyEvent.ACTION_DOWN) {
            // 已处理过的按键，抬起事件一并吞掉，避免重复触发
            return when (code) {
                KeyEvent.KEYCODE_BACK,
                KeyEvent.KEYCODE_DPAD_UP, KeyEvent.KEYCODE_DPAD_DOWN,
                KeyEvent.KEYCODE_DPAD_LEFT, KeyEvent.KEYCODE_DPAD_RIGHT -> true
                else -> super.dispatchKeyEvent(event)
            }
        }

        when (code) {
            KeyEvent.KEYCODE_BACK -> {
                // 返回键逐层回退：
                //   全屏 → 唤出频道列表（播客全屏 → 回这一档的分集）
                //   焦点在右栏 → 回到左栏
                //   最外层（列表 + 焦点在左栏）→ 隐藏列表进入纯播放；
                //                                 紧接着 2 秒内再按一次才退出应用
                // 过滤长按产生的 repeat，避免一次长按被当成两次点击。
                if (event.repeatCount == 0) {
                    val now = SystemClock.uptimeMillis()
                    if (lastBackExitAt != 0L && now - lastBackExitAt < exitDoubleTapMs) {
                        finish()
                        return true
                    }
                }
                if (fullscreen) {
                    // 播客全屏按返回＝回到这一档的分集，而不是跑去频道列表
                    val show = currentChannel
                    if (currentEpisode != null && show != null) {
                        openEpisodePanel(show)
                        return true
                    }
                    showListOnCurrentChannel()
                    return true
                }
                if (!focusInGroups) {
                    // 地方台两级：在第三列（频道）按返回＝退回第二列（地区），地区列不消失；
                    // 在第二列再按＝回分组列。与发版的逐级回退完全一致。
                    if (laneNow() == 2 && inLocalGroup() && localProvince != null) {
                        drillProvince(null)
                        return true
                    }
                    backToGroups()
                    return true
                }
                // 最外层：把列表面板连同压暗层一起收掉，只留正在播的画面。
                // 这一步不写进偏好，重启应用仍是带列表进入；再按一次返回才真正退出。
                if (event.repeatCount == 0) {
                    applyFullscreen(true, persist = false)
                    lastBackExitAt = SystemClock.uptimeMillis()
                    safeToast("已隐藏列表，再按一次返回键退出应用")
                }
                return true
            }
            KeyEvent.KEYCODE_DPAD_UP, KeyEvent.KEYCODE_DPAD_DOWN -> {
                val up = code == KeyEvent.KEYCODE_DPAD_UP
                if (fullscreen) {
                    // 播客是点播：上下键＝下一集 / 上一集（↑ 往下走），比在空频道里切台有用
                    if (currentEpisode != null) {
                        stepEpisode(if (up) 1 else -1)
                        return true
                    }
                    // 全屏时上下键＝下一个 / 上一个频道（按用户要求：↑ 指向下换台），
                    // 不唤出列表，只弹一条顶部 OSD 说明切到了哪个台
                    zapChannel(if (up) 1 else -1)
                    return true
                }
                if (focusInGroups) {
                    // 分组栏最上面再按 ↑ ＝ 焦点移到左上角猫头（设置入口）；猫头上按 ↓ 回到分组栏。
                    // 猫头上再按 ↑ 依然循环到最后一组——循环没丢，只是顶部多了一站。
                    if (brandLogo.hasFocus()) {
                        if (up) moveGroupFocus(-1) else focusGroupAt(groupIndex)
                        return true
                    }
                    if (up && groupIndex == 0) {
                        brandLogo.requestFocus()
                        return true
                    }
                    moveGroupFocus(if (up) -1 else 1)
                } else if (laneNow() == 1) {
                    // 地区列上下移动：第三列实时跟着换（这就是「主动弹出第三列」）
                    moveProvinceFocus(if (up) -1 else 1)
                } else {
                    moveChannelFocus(if (up) -1 else 1)
                }
                return true
            }
            KeyEvent.KEYCODE_DPAD_RIGHT -> {
                if (fullscreen) {
                    // 播客全屏：左右键是快退/快进，不是唤出列表（返回键依然唤列表）
                    if (currentEpisode != null) {
                        seekBy(SEEK_STEP_MS)
                        return true
                    }
                    showListOnCurrentChannel()
                    return true
                }
                // 右键＝展开：分组栏 → 地区列 → 频道列，一列一列往右走
                // （有声书进的是「一本一行」的列表，想看书架墙按 OK——两条路都能到目录）
                when {
                    focusInGroups -> enterChannels()
                    laneNow() == 1 -> {
                        val prov = localProvinces.getOrNull(focusedProvincePosition())
                        if (prov != null) drillProvince(prov)
                    }
                }
                return true
            }
            KeyEvent.KEYCODE_DPAD_LEFT -> {
                if (fullscreen) {
                    if (currentEpisode != null) {
                        seekBy(-SEEK_STEP_MS)
                        return true
                    }
                    showListOnCurrentChannel()
                    return true
                }
                // 左键＝往左退一列：频道列 → 地区列（地方台）或分组列；地区列 → 分组列
                if (!focusInGroups) {
                    if (laneNow() == 2 && inLocalGroup() && localProvince != null) {
                        drillProvince(null)
                    } else {
                        backToGroups()
                    }
                }
                return true
            }
            // ---- 物理换台键 CH+/-（机顶盒遥控器最常见的 P+/P-）----
            // 这是明确的「换台」语义，和上下方向键一样：全屏直接切台，列表里也切台，
            // 不用先展开列表再按 OK。播客场景下换成上一集 / 下一集。
            in setOf(RemoteKeys.CHANNEL_UP, RemoteKeys.CHANNEL_DOWN) -> {
                val step = RemoteKeys.channelStep(code)
                if (currentEpisode != null) stepEpisode(step) else zapChannel(step)
                return true
            }
            // ---- 媒体上一 / 下一键：语义同 CH+/-，部分蓝牙遥控 / 盒子 / 投影仪用这几组 ----
            // 含翻页键（PGUP/PGDN）与快进快退键——没认就会「按了没反应」
            in setOf(
                RemoteKeys.MEDIA_NEXT, RemoteKeys.MEDIA_PREVIOUS,
                RemoteKeys.MEDIA_FAST_FORWARD, RemoteKeys.MEDIA_REWIND,
                RemoteKeys.PAGE_DOWN, RemoteKeys.PAGE_UP
            ) -> {
                val step = RemoteKeys.mediaSkip(code)
                if (currentEpisode != null) stepEpisode(step) else zapChannel(step)
                return true
            }
            // ---- 播放 / 暂停物理键：只对播客有意义（直播流无法暂停）----
            // 命中就吞掉，避免落到系统默认行为；直播时给个轻提示说明为何无反应。
            in setOf(RemoteKeys.MEDIA_PLAY_PAUSE, RemoteKeys.MEDIA_PLAY, RemoteKeys.MEDIA_PAUSE) -> {
                if (currentEpisode != null) togglePodcastPlayback()
                else safeToast("直播频道不支持暂停")
                return true
            }
            // ---- 数字键：主键盘区 0..9 与小键盘区（机顶盒常见）都认 ----
            in (RemoteKeys.DIGIT_0..RemoteKeys.DIGIT_9),
            in (RemoteKeys.NUMPAD_0..RemoteKeys.NUMPAD_9) -> {
                val d = RemoteKeys.digit(code)
                if (d >= 0) {
                    digitBuffer += d.toString()
                    handler.removeCallbacks(digitTimeout)
                    handler.postDelayed(digitTimeout, 3000)
                    val n = digitBuffer.toIntOrNull()
                    if (n != null && n in 1..channelAdapter.size()) {
                        val ch = channelAdapter.channelAt(n - 1)
                        if (ch != null) {
                            focusInGroups = false
                            playChannel(ch)
                        }
                    }
                }
                return true
            }
        }
        return super.dispatchKeyEvent(event)
    }

    // ---------------------------------------------------------------- 生命周期

    override fun onStart() {
        super.onStart()
        resumed = true
        CrashGuard.notePhase("onStart")
    }

    override fun onPause() {
        super.onPause()
        resumed = false
        pausedAt = SystemClock.uptimeMillis()
        // 不做后台播放：一旦不可交互就暂停，回到前台再继续。
        // 注意这里只「暂停」不「拆台」——播放器里留着的清单和缓冲就是回来时秒出图的根本，
        // 拆掉就得重新冷启动 2.4~3 秒，屏幕还要黑一下。
        handler.removeCallbacks(prebufferNextTask)
        handler.removeCallbacks(prebufferTimeout)
        handler.removeCallbacks(warmTask)
        handler.removeCallbacks(programTick)
        pendingPrebufferStarts.values.forEach { handler.removeCallbacks(it) }
        pendingPrebufferStarts.clear()
        pendingDirect?.let { handler.removeCallbacks(it) }
        pendingDirect = null
        // 退后台不再等首帧：回来时重新起播会重新上弦，别在后台误判死线
        disarmFirstFrameWatchdog()
        runCatching { player?.pause() }
        // 预播槽照样收摊：它们 playWhenReady 恒为 true 且不接画面，
        // 留在后台会一路刷新直播清单，白吃带宽。
        cancelPrebuffer()
        // 播客进度落盘 + 停表：退后台绝不继续跑 1 秒一跳的进度刷新
        stopPodcastTick()
        // 壁纸动画只在前台播电台时存在，退后台绝不空转
        radioBackdrop.setAnimating(false)
        runCatching { loadingBar.visibility = View.GONE }
    }

    /**
     * 系统内存紧张时的主动回收。预播槽是「加分项」——释放它们最多损失切台秒切，
     * 而保住主播放器就能保住用户正在看的画面。低内存盒子上若不主动收，系统
     * lowmemorykiller 会直接杀整个进程，用户看到的就是「看着看着闪退」。
     * 槽位实例保留（只是 stop + 清空媒体），内存恢复后下次切台能重新预热。
     */
    override fun onTrimMemory(level: Int) {
        super.onTrimMemory(level)
        // TRIM_MEMORY_RUNNING_LOW=10：后台进程已偏多，系统开始考虑回收。
        // 用数值而非已弃用的常量引用（各 API 版本该数值稳定不变）。
        if (level >= 10) {
            cancelPrebuffer()
            preSlots.forEach { slot ->
                runCatching { slot.player.stop() }
                runCatching { slot.player.clearMediaItems() }
            }
            if (::radioBackdrop.isInitialized) runCatching { radioBackdrop.setAnimating(false) }
            Log.i("XiaoHeiTV", "onTrimMemory level=$level：已释放 ${preSlots.size} 个预播槽解码资源 heap=${heapMb()}MB")
        }
    }

    /**
     * 顺手记一笔 Java 堆占用。现场崩过两次 OutOfMemoryError（一次在字幕渲染、
     * 一次在清单写入），只有堆栈看不出「从什么时候开始涨的」；挂到每次换台和
     * 内存回收的日志上，拿一份 logcat 就能看出是缓慢泄漏还是一次性峰值。
     */
    private fun heapMb(): Long {
        val rt = Runtime.getRuntime()
        return (rt.totalMemory() - rt.freeMemory()) / (1024 * 1024)
    }

    override fun onStop() {
        super.onStop()
        resumed = false
        // 只有真正要离开（Activity 正在结束）时才释放解码器、清空媒体。
        //
        // 被自家设置页盖住时不能拆：拆了回来就是「重新拉流 + 黑屏 2~3 秒」，
        // 而用户只是去改了个设置。播放器保持 prepared、画面留最后一帧，
        // 回来置一下 playWhenReady 就有画面。
        if (isFinishing || destroyed) {
            runCatching {
                player?.stop()
                player?.clearMediaItems()
            }
        }
        preSlots.forEach { s -> runCatching { s.player.stop(); s.player.clearMediaItems() } }
        cancelPrebuffer()
        stopPodcastTick()
        radioBackdrop.setAnimating(false)
    }

    override fun onResume() {
        super.onResume()
        resumed = true
        CrashGuard.notePhase("onResume")
        if (loadedKey != store.sourceKey) {
            loadChannels()
            return
        }
        val ch = currentChannel
        val ep = currentEpisode
        if (ch != null && ch.isPodcast && ep != null) {
            // 播客：重新起播这一集，并按上次听到的位置续播
            if (player?.playbackState == Player.STATE_IDLE) {
                pendingSeekMs = store.podcastPosition(ep.id)
                playDirect(ch, ep.url)
                // playDirect 会置 playWhenReady=true；用户暂停过的要立刻按回去
                if (podcastPaused) runCatching { player?.playWhenReady = false }
            } else if (!podcastPaused) {
                runCatching { player?.playWhenReady = true }
            }
            episodeAdapter.setPlaying(ep.id, paused = podcastPaused)
            schedulePodcastTick()
            // 退后台时字幕被清掉了；回来重新挂上（VTT 已在内存/磁盘，命中极快）
            loadTranscript(ep)
        } else if (ch != null && ch.urls.isNotEmpty() && player?.playbackState == Player.STATE_IDLE) {
            // 播放器确实被打回 IDLE（首次启动 / 已被释放）：只能重新起播
            buildLineOrder(ch)
            val url = ch.urls.getOrElse(urlIndex) { "" }
            if (url.isNotEmpty()) playDirect(ch, url)
        } else if (ch != null && player != null) {
            // 播放器里还装着这条流：直接续播，不用重新拉清单。
            // 离开久了（>3s）直播已经落后，先跳回直播点再看，别让用户看几分钟前的画面。
            val away = if (pausedAt > 0L) SystemClock.uptimeMillis() - pausedAt else 0L
            if (away > LIVE_RESEEK_AFTER_MS) {
                runCatching { player?.seekToDefaultPosition() }
                Log.i("XiaoHeiTV", "resume 离开 ${away}ms，跳回直播点续播 ${ch.name}")
            } else {
                Log.i("XiaoHeiTV", "resume 直接续播 ${ch.name}（离开 ${away}ms，画面保留）")
            }
            runCatching { player?.playWhenReady = true }
        } else {
            runCatching { player?.playWhenReady = true }
        }
        // 回到前台时恢复壁纸（电台态才开，视频态保持关闭）
        radioBackdrop.setAnimating(radioMode)
        schedulePrebufferNext()
        // 从设置页 / 后台返回：列表可见时把焦点拉回当前播放的频道。
        // 全屏、播客分集、书架面板是各自独立的焦点区，不在这里抢，避免打断用户当前操作。
        if (!fullscreen && !panelOpen && !shelfOpen && currentChannel != null) {
            focusOnPlayingChannel()
        }
    }

    override fun onDestroy() {
        // 先立标志再动手：释放播放器会同步回调监听，此时绝不能再碰 View
        destroyed = true
        resumed = false
        stopPodcastTick()
        radioBackdrop.setAnimating(false)
        handler.removeCallbacksAndMessages(null)
        castHandler.removeCallbacksAndMessages(null)
        runCatching { castDialog?.dismiss() }
        castDialog = null
        pendingDirect = null
        pendingPrebufferStarts.clear()
        runCatching { playerView.player = null }
        runCatching { player?.release() }
        player = null
        preSlots.forEach { s -> runCatching { s.player.release() } }
        preSlots.clear()
        super.onDestroy()
    }

    // 保守档把「同一时刻并存两路流」的窗口压到最短：更早接管、更宽的连按合并、
    // 更长的错峰，减少 2GB 老电视上解码器反复申请/释放的次数。预播命中仍是热切换。
    private fun staggerMs(): Long = if (conservative) 1_200L else SLOT_STAGGER_MS
    private fun coalesceMs(): Long = if (conservative) 200L else DIRECT_COALESCE_MS
    private fun prebufferTimeoutMs(): Long = if (conservative) 2_800L else PREBUFFER_TIMEOUT_MS

    private companion object {
        /** 书架列数：6 列刚好把 15 本书排成三行，一屏能看全 */
        const val BOOK_COLUMNS = 6

        /** 分组列占面板的百分比：与布局里的 weight 一致，用来钉死左栏绝对宽度 */
        const val GROUP_COLUMN_WEIGHT = 36f

        /** 10s：等这么久还没有曲目，就当这个台不发元数据 */
        const val NOW_PLAYING_WAIT_MS = 10_000L

        /** 30s：节目单的最小粒度是分钟级，30 秒对一次表足够，再密就是白白唤醒主线程 */
        const val PROGRAM_TICK_MS = 30_000L

        /** 顶部信息默认停留 4s */
        const val INFO_HOLD_MS = 4_000L

        /** 带节目名时多停 2s：一行「正在播 X · 接下来 Y」比单看台名要多花时间 */
        const val INFO_HOLD_PROGRAM_MS = 6_000L

        /** 5s：低于这个量再出图，网一抖就卡 */
        const val MIN_BUFFER_MS = 8_000

        /** 22s：直播多囤一点抗抖动；免费源抖动频繁，7 秒余量能挡掉大部分「看两秒卡一下」 */
        const val MAX_BUFFER_MS = 22_000

        /**
         * 1.2s：凑够 1.2 秒才出图（原 300ms）。
         *
         * 300ms 连半个分片都不到，很多时候画面刚出来就立刻断粮，用户看到的就是「一开播就卡」。
         * 抬到 1.2 秒，起播大约慢 0.9 秒，但换来的是出图之后能连续播，体感明显更顺。
         * 预播流水线已经提前缓存，真正切台时这 0.9 秒基本感觉不到。
         */
        const val BUFFER_FOR_START_MS = 1_200

        /** 2.5s：卡过之后多补一点再恢复，避免「恢复—立刻再卡」的抽风循环 */
        const val BUFFER_AFTER_REBUFFER_MS = 2_500

        /**
         * 2.5s：音频已经在走、画面还没出视频帧，就判「只出声不出画」并开始补救。
         *
         * 正常换台音频一响，视频帧 0.3~1s 内就到；留 2.5s 是给关键帧间隔的余量，
         * 再久基本可以确定是等 IDR 或视频轨本身有问题。
         */
        const val VIDEO_FIRST_FRAME_MS = 2_500L

        /**
         * 首帧看门狗：prepare 之后这么久还没出图，就判这条线坏了。
         *
         * 免费源里有一类「TCP 能连上、握手成功、但一个分片都不给」的死线：不抛错、
         * 不进 STATE_READY，也没有任何回调——实测能黑着卡一分多钟。启动时命中的往往
         * 就是这种线（记忆里的「好线」隔天变死线），用户感知就是「开 app 特别慢」。
         * 6s 覆盖正常冷启动（2.4~3s）并留出 2 倍余量；弱网档按 2 倍放宽。
         */
        const val FIRST_FRAME_TIMEOUT_MS = 6_000L

        /** 弱网/中速档的放宽值：1.5Mbps 实测冷启动可达 8s 以上，不能用快网阈值误判好线 */
        const val FIRST_FRAME_TIMEOUT_WEAK_MS = 12_000L

        /**
         * 4s：连一个数据加载都没完成的死线判定点。
         *
         * 正常网络清单 0.2~1s 回来，弱网也很少超过 4s；超过这个点仍然零加载，
         * 基本就是「TCP 连上但一个字节不给」，没必要再等满档位预算。
         */
        const val MANIFEST_STALL_MS = 4_000L

        /**
         * RTMP 专用首帧预算 15s。
         *
         * RTMP 要先完成握手再等服务器推来一个关键帧，台湾那批源实测常态 3~8s，
         * 用 HLS 的 6s 预算会把好线误判成死线；15s 只对 rtmp:// 生效，不影响其它源。
         */
        const val RTMP_FIRST_FRAME_TIMEOUT_MS = 15_000L

        /**
         * 3s：从设置页/后台回来，离开超过这个时长就当作「直播已经落后」，
         * 续播前先跳回直播点，否则回来看到的是几分钟前的画面。
         * 短于此值说明只是切了一下窗口，接着播最自然（画面本来就还是那一帧）。
         */
        const val LIVE_RESEEK_AFTER_MS = 3_000L

        /** 3.5s：预播迟迟不就绪就别让用户盯着静帧了（超时改为提前接管，不丢弃已缓冲数据） */
        const val PREBUFFER_TIMEOUT_MS = 3_500L

        /**
         * 预播缓冲上限：标准档与保守档统一 8s（原标准档跟主播放器一样是 22s）。
         * 预播只备下一个台，囤太满白占内存/带宽；8s 是 min 下限，再低会触发 LoadControl 断言。
         * 主播放器仍用 MAX_BUFFER_MS=22s，不受影响。
         */
        const val PRE_MAX_BUFFER_MS = 8_000

        /** 第二槽错峰启动，避免两路流同时冷启动互相抢带宽 */
        const val SLOT_STAGGER_MS = 700L

        /** 极快连按时冷启动合并窗口：只影响 <120ms 的连按，预播命中不经过这里 */
        const val DIRECT_COALESCE_MS = 120L

        /** 播客左右键一次跳 15 秒：一集动辄 40 分钟，跳太短等于没跳 */
        const val SEEK_STEP_MS = 15_000L

        /** 续播门槛：只听了不到 5 秒就当中途没听过，从头开始 */
        const val RESUME_MIN_MS = 5_000L

        /** 离结尾不到 10 秒也当成听完了，下次从头放（否则一进来就结束） */
        const val RESUME_TAIL_MS = 10_000L
    }
}

