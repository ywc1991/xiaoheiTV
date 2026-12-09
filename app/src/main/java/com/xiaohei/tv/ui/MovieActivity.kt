package com.xiaohei.tv.ui

import android.os.Bundle
import android.os.Build
import android.app.Activity
import android.content.Context
import android.os.Handler
import android.os.Looper
import android.view.Gravity
import android.view.KeyEvent
import android.view.View
import android.view.ViewGroup
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.TextView
import android.widget.Toast
import androidx.media3.common.AudioAttributes
import androidx.media3.common.MediaItem
import androidx.media3.common.Player
import androidx.media3.common.util.UnstableApi
import androidx.core.content.ContextCompat
import androidx.media3.datasource.DefaultDataSource
import androidx.media3.exoplayer.DefaultLoadControl
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.source.DefaultMediaSourceFactory
import androidx.media3.exoplayer.upstream.DefaultLoadErrorHandlingPolicy
import androidx.media3.ui.PlayerView
import androidx.recyclerview.widget.GridLayoutManager
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import com.bumptech.glide.Glide
import com.bumptech.glide.load.resource.bitmap.RoundedCorners
import com.bumptech.glide.request.RequestOptions
import com.xiaohei.tv.DeviceProfile
import com.xiaohei.tv.DisplayCompat
import com.xiaohei.tv.HarmonyCompat
import com.xiaohei.tv.R
import com.xiaohei.tv.RemoteKeys
import com.xiaohei.tv.data.CmsClient
import com.xiaohei.tv.data.ConfigSource
import com.xiaohei.tv.data.MovieCatalog
import com.xiaohei.tv.data.MovieStore
import com.xiaohei.tv.data.OnlineSite
import com.xiaohei.tv.data.OnlineSource
import com.xiaohei.tv.data.QrServer
import com.xiaohei.tv.data.SourceImporter
import com.xiaohei.tv.model.Movie
import com.xiaohei.tv.model.MovieEpisode
import com.xiaohei.tv.player.TlsRelax

/**
 * 影视模块。
 *
 * 版式参考影视仓 / FongMi（OK影视）这类成熟 TV 点播壳：
 * 首页只有「片名 + 搜索」和一行分类，下面是铺满屏的海报墙，一屏能看到十几部；
 * 不再用大 Hero 图占掉半屏——那套更适合片库很小的演示场景，真用起来反而碍事。
 *
 * 完全独立于直播的 MainActivity：自带一个 ExoPlayer，自己的遥控器导航，
 * 片库来自用户自己填的 movies.json（见 [MovieStore]），应用不内置任何采集源。
 *
 * 层级（同一时间只显示一层）：
 *   browseLayer 浏览（分类 + 海报墙） → detailLayer 详情（选集/线路） → playerLayer 播放
 *   sourceLayer 片源说明（菜单键打开，任意层可进）
 */
@UnstableApi
class MovieActivity : Activity() {

    /**
     * 与 MainActivity / SettingsActivity 一致：先把系统「大字体」钳到安全区间再 inflate。
     *
     * 影视页的片名、简介、选集行列高都是按固定 dp 排的，电视上 fontScale 被固件拉到
     * 1.5~2.0 时（老人模式）文字会直接撑破卡片、压到下一行。其他页面早就做了这层收敛，
     * 只有影视页漏了——补上后各页面观感也统一了。
     */
    override fun attachBaseContext(newBase: Context) {
        super.attachBaseContext(DisplayCompat.wrap(newBase))
    }

    private lateinit var store: MovieStore
    private var library = com.xiaohei.tv.model.MovieLibrary(emptyList())

    // 浏览层：海报墙（影视仓 / FongMi 那种铺满屏的网格）
    private lateinit var browseLayer: FrameLayout
    private lateinit var movieSourceLabel: TextView
    private lateinit var gridRecycler: RecyclerView
    private lateinit var gridAdapter: MovieGridAdapter
    private lateinit var gridEmpty: TextView

    // 分类导航
    private lateinit var tabsRecycler: RecyclerView
    private lateinit var tabAdapter: MovieTabAdapter
    private var currentCategory = MovieCatalog.Category.ALL
    /** 本地模式的分类列表，与分类条下标一一对应 */
    private var localCats: List<MovieCatalog.Category> = listOf(MovieCatalog.Category.ALL)

    // 搜索层
    private lateinit var searchLayer: LinearLayout
    private lateinit var searchInput: TextView
    private lateinit var searchResults: RecyclerView
    private lateinit var searchEmpty: TextView
    private lateinit var searchKeyboard: RecyclerView
    private lateinit var searchBtn: TextView
    private lateinit var searchClear: TextView
    private lateinit var searchClose: TextView
    private lateinit var searchResultAdapter: MovieGridAdapter
    private lateinit var keyAdapter: SearchKeyAdapter
    private val searchQuery = StringBuilder()

    // 详情层
    private lateinit var detailLayer: FrameLayout
    private lateinit var detailBackdrop: ImageView
    private lateinit var detailPoster: ImageView
    private lateinit var detailPosterBg: View
    private lateinit var detailTitle: TextView
    private lateinit var detailMeta: TextView
    private lateinit var detailDesc: TextView
    private lateinit var detailEpisodes: RecyclerView
    private lateinit var detailLineBar: LinearLayout
    private lateinit var detailLines: LinearLayout
    private lateinit var detailEpisodesLabel: TextView
    private lateinit var episodeAdapter: MovieEpisodeAdapter
    /** 当前选中的线路下标（多线路时用上面的 chip 行切） */
    private var detailLine = 0

    // 播放层
    private lateinit var playerLayer: FrameLayout
    private lateinit var playerView: PlayerView
    private lateinit var movieLoading: ProgressBar
    private lateinit var movieError: TextView
    private var player: ExoPlayer? = null
    private var playingMovie: Movie? = null
    private var playingEpisode: MovieEpisode? = null
    private var playingLine = 0

    // 片源说明层
    private lateinit var sourceLayer: FrameLayout
    private lateinit var sourceHelp: TextView
    private lateinit var sourceActions: TextView
    private lateinit var sourceScan: TextView
    private lateinit var sourceClose: TextView

    // 扫码层
    private lateinit var scanLayer: FrameLayout
    private lateinit var scanQr: ImageView
    private lateinit var scanAddress: TextView
    private lateinit var scanStatus: TextView
    private lateinit var scanClose: TextView
    private var qrServer: QrServer? = null

    // 片源选择层（本地片库 / 线上采集源）
    private lateinit var onlineLayer: FrameLayout
    private lateinit var onlineTitle: TextView
    private lateinit var onlineHint: TextView
    private lateinit var onlineList: RecyclerView
    private lateinit var pickAdapter: SourcePickAdapter

    /** true 表示当前看的是某个在线采集站点，false 是本地 movies.json */
    private var onlineMode = false
    private var activeSite: OnlineSite? = null
    private var onlineTabs: List<CmsClient.Tab> = emptyList()
    private var onlinePage = 0
    private var onlinePageCount = 1
    private var onlineLoading = false
    /** 0 = 全部，其余对应 onlineTabs[index-1] */
    private var onlineTabIndex = 0
    /** 片源层当前展示的是哪一级：0 配置源列表，非 0 表示这份配置的站点 */
    private var pickerSource: ConfigSource? = null

    /** 手动搬焦点（网格↔分类条↔片源标签）时，配对的那次 UP 要吞掉，否则会点到刚聚焦的控件 */
    private var swallowUp = false

    private val handler = Handler(Looper.getMainLooper())
    private var destroyed = false
    private var startedAt = 0L

    /** 海报墙当前焦点下标；进详情再返回时用它把焦点放回原处 */
    private var focusIndex = 0
    private var focusEpisode = 0
    private var currentMovie: Movie? = null

    private var forceSyncCodec = false

    /** 是否跑在纯血鸿蒙的卓易通容器里，策略与 MainActivity 保持一致 */
    private var zhuoyi = false

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_movie)
        startedAt = android.os.SystemClock.uptimeMillis()
        store = MovieStore(this)

        zhuoyi = HarmonyCompat.isZhuoyiContainer(this)
        forceSyncCodec = DeviceProfile.isConservative(this) ||
            ((HarmonyCompat.needsSyncCodec || zhuoyi) && DeviceProfile.forced(this) != 0)

        bindViews()
        wireBrowse()
        wireDetail()
        wirePlayer()
        loadLibrary()
        // 首帧稳定后再抢焦点，避免 RecyclerView 还没 layout 时 requestFocus 落空
        handler.postDelayed({ focusFirstCard() }, 120)
    }

    private fun bindViews() {
        browseLayer = findViewById(R.id.browseLayer)
        movieSourceLabel = findViewById(R.id.movieSourceLabel)
        gridRecycler = findViewById(R.id.movieGrid)
        gridEmpty = findViewById(R.id.movieEmpty)
        tabsRecycler = findViewById(R.id.movieTabs)
        searchBtn = findViewById(R.id.movieSearchBtn)

        searchLayer = findViewById(R.id.searchLayer)
        searchInput = findViewById(R.id.searchInput)
        searchResults = findViewById(R.id.searchResults)
        searchEmpty = findViewById(R.id.searchEmpty)
        searchKeyboard = findViewById(R.id.searchKeyboard)
        searchClear = findViewById(R.id.searchClear)
        searchClose = findViewById(R.id.searchClose)

        detailLayer = findViewById(R.id.detailLayer)
        detailBackdrop = findViewById(R.id.detailBackdrop)
        detailPoster = findViewById(R.id.detailPoster)
        detailPosterBg = findViewById(R.id.detailPosterBg)
        detailTitle = findViewById(R.id.detailTitle)
        detailMeta = findViewById(R.id.detailMeta)
        detailDesc = findViewById(R.id.detailDesc)
        detailEpisodes = findViewById(R.id.detailEpisodes)
        detailLineBar = findViewById(R.id.detailLineBar)
        detailLines = findViewById(R.id.detailLines)
        detailEpisodesLabel = findViewById(R.id.detailEpisodesLabel)

        playerLayer = findViewById(R.id.playerLayer)
        playerView = findViewById(R.id.moviePlayerView)
        movieLoading = findViewById(R.id.movieLoading)
        movieError = findViewById(R.id.movieError)

        sourceLayer = findViewById(R.id.sourceLayer)
        sourceHelp = findViewById(R.id.sourceHelp)
        sourceActions = findViewById(R.id.sourceActions)
        sourceScan = findViewById(R.id.sourceScan)
        sourceClose = findViewById(R.id.sourceClose)

        scanLayer = findViewById(R.id.scanLayer)
        scanQr = findViewById(R.id.scanQr)
        scanAddress = findViewById(R.id.scanAddress)
        scanStatus = findViewById(R.id.scanStatus)
        scanClose = findViewById(R.id.scanClose)

        onlineLayer = findViewById(R.id.onlineLayer)
        onlineTitle = findViewById(R.id.onlineTitle)
        onlineHint = findViewById(R.id.onlineHint)
        onlineList = findViewById(R.id.onlineList)
    }

    private fun wireBrowse() {
        val span = spanCount()
        gridAdapter = MovieGridAdapter(span) { movie -> openDetail(movie) }
        gridRecycler.layoutManager = GridLayoutManager(this, span)
        gridRecycler.adapter = gridAdapter
        gridRecycler.itemAnimator = null
        gridRecycler.clipChildren = false
        gridRecycler.clipToPadding = false
        // 焦点要落在卡片上，而不是 RecyclerView 自己
        gridRecycler.isFocusable = false

        sourceScan.setOnClickListener { showScan() }
        sourceClose.setOnClickListener { closeSource() }
        scanClose.setOnClickListener { closeScan() }

        // 顶部「片源标签」：点一下换源（本地片库 / 在线采集站）
        movieSourceLabel.setOnClickListener { showPicker() }

        // 在线片源列表滚到底自动加载下一页：遥控器一路按↓也会触发 onScrolled
        gridRecycler.addOnScrollListener(object : RecyclerView.OnScrollListener() {
            override fun onScrolled(rv: RecyclerView, dx: Int, dy: Int) {
                if (!onlineMode || onlineLoading) return
                val lm = rv.layoutManager as? GridLayoutManager ?: return
                if (lm.findLastVisibleItemPosition() >= gridAdapter.size() - span) {
                    loadNextOnlinePage()
                }
            }
        })

        wirePicker()
        wireTabs()
        wireSearch()
    }

    private fun wirePicker() {
        pickAdapter = SourcePickAdapter { row -> onPickRow(row) }
        onlineList.layoutManager = LinearLayoutManager(this)
        onlineList.adapter = pickAdapter
        onlineList.itemAnimator = null
        onlineList.isFocusable = false
    }

    /**
     * 海报墙列数：按屏宽算，保证每张卡不低于 ~170dp。
     * 1280dp 屏 6 列、960dp 屏 5 列，老 720p 盒子也能一屏看到一整行。
     */
    private fun spanCount(): Int {
        val dm = resources.displayMetrics
        val w = dm.widthPixels / dm.density
        return (w / 190f).toInt().coerceIn(4, 7)
    }

    // ==================== 分类导航 ====================

    private fun wireTabs() {
        tabAdapter = MovieTabAdapter(onPick = { index -> onTabPicked(index) })
        tabsRecycler.layoutManager =
            LinearLayoutManager(this, LinearLayoutManager.HORIZONTAL, false)
        tabsRecycler.adapter = tabAdapter
        tabsRecycler.itemAnimator = null
        tabsRecycler.clipChildren = false
        tabsRecycler.clipToPadding = false
        // 搜索按钮：点击打开搜索层
        searchBtn.isFocusable = true
        searchBtn.isFocusableInTouchMode = true
        searchBtn.setOnClickListener { showSearch() }
    }

    /** 分类条点选：在线模式换分类要重新请求，本地模式只是过滤内存里的片库 */
    private fun onTabPicked(index: Int) {
        if (onlineMode) {
            if (index == onlineTabIndex) return
            onlineTabIndex = index
            tabAdapter.selectIndex(index)
            val tid = if (index == 0) "" else onlineTabs.getOrNull(index - 1)?.id.orEmpty()
            loadOnline(tid, 1, append = false)
            return
        }
        val cat = localCats.getOrNull(index) ?: MovieCatalog.Category.ALL
        switchCategory(cat)
    }

    private fun switchCategory(cat: MovieCatalog.Category) {
        currentCategory = cat
        tabAdapter.selectIndex(localCats.indexOf(cat).coerceAtLeast(0))
        val filtered = MovieCatalog.filter(library, cat)
        val list = wallList(filtered.allMovies)
        gridAdapter.submit(list)
        focusIndex = 0
        list.firstOrNull()?.let { currentMovie = it }
        showGridEmpty(list.isEmpty())
        handler.postDelayed({ focusGrid(0) }, 40)
    }

    // ==================== 搜索 ====================

    private fun wireSearch() {
        // 搜索结果比主墙多几列：键盘占了下半屏，卡片要小到片名能露出来
        val searchSpan = (spanCount() + 5).coerceAtMost(11)
        searchResultAdapter = MovieGridAdapter(searchSpan) { movie -> openDetail(movie) }
        searchResults.layoutManager = GridLayoutManager(this, searchSpan)
        searchResults.adapter = searchResultAdapter
        searchResults.itemAnimator = null
        searchResults.clipChildren = false
        searchResults.clipToPadding = false

        keyAdapter = SearchKeyAdapter { key -> onKeyPress(key) }
        searchKeyboard.layoutManager = GridLayoutManager(this, 10)
        searchKeyboard.adapter = keyAdapter
        searchKeyboard.itemAnimator = null

        searchClear.setOnClickListener { clearQuery() }
        searchClose.setOnClickListener { closeSearch() }
    }

    private fun showSearch() {
        searchQuery.setLength(0)
        searchInput.text = ""
        searchInput.hint = "输入关键字"
        searchResultAdapter.submit(emptyList())
        searchEmpty.visibility = View.VISIBLE
        searchEmpty.text = "输入关键字开始搜索"
        searchLayer.visibility = View.VISIBLE
        handler.postDelayed({ focusFirstKey() }, 60)
    }

    private fun closeSearch() {
        searchLayer.visibility = View.GONE
        focusGrid(focusIndex)
    }

    private fun focusFirstKey() {
        // 聚焦键盘第一个按键
        (searchKeyboard.layoutManager as? LinearLayoutManager)?.findViewByPosition(0)?.requestFocus()
            ?: handler.postDelayed({ focusFirstKey() }, 60)
    }

    private fun onKeyPress(key: String) {
        if (key == "⌫") {
            if (searchQuery.isNotEmpty()) {
                searchQuery.deleteCharAt(searchQuery.length - 1)
            }
        } else if (searchQuery.length < 24) {
            searchQuery.append(key.lowercase())
        }
        applyQuery()
    }

    private fun clearQuery() {
        searchQuery.setLength(0)
        applyQuery()
        focusFirstKey()
    }

    private fun focusSearchResult() {
        val v = (searchResults.layoutManager)?.findViewByPosition(0)
        if (v != null) v.requestFocus()
        else handler.postDelayed({ searchResults.layoutManager?.findViewByPosition(0)?.requestFocus() }, 60)
    }

    private fun applyQuery() {
        val q = searchQuery.toString()
        searchInput.text = q
        if (q.isEmpty()) {
            searchResultAdapter.submit(emptyList())
            searchEmpty.visibility = View.VISIBLE
            searchEmpty.text = "输入关键字开始搜索"
            return
        }
        if (onlineMode) {
            searchOnline(q)
            return
        }
        val res = MovieCatalog.search(library, q)
        searchResultAdapter.submit(wallList(res.allMovies))
        if (res.allMovies.isEmpty()) {
            searchEmpty.visibility = View.VISIBLE
            searchEmpty.text = "没有找到「$q」相关的片子"
        } else {
            searchEmpty.visibility = View.GONE
        }
    }

    /** 在线片源的搜索走采集接口的 wd 参数，服务器那边搜，不用把整库拉下来 */
    private fun searchOnline(q: String) {
        val site = activeSite ?: return
        searchEmpty.visibility = View.VISIBLE
        searchEmpty.text = "正在「${site.name}」里找「$q」…"
        searchResultAdapter.submit(emptyList())
        Thread {
            val data = runCatching { CmsClient.search(site.api, q, 1) }.getOrNull()
            handler.post {
                if (destroyed || activeSite?.api != site.api) return@post
                if (searchQuery.toString() != q) return@post
                val list = data?.movies?.let { wallList(it) } ?: emptyList()
                searchResultAdapter.submit(list)
                if (list.isEmpty()) {
                    searchEmpty.visibility = View.VISIBLE
                    searchEmpty.text = "「${site.name}」里没找到「$q」"
                } else {
                    searchEmpty.visibility = View.GONE
                }
            }
        }.start()
    }

    private fun wireDetail() {
        episodeAdapter = MovieEpisodeAdapter { ep, pos ->
            openDetail(currentMovie ?: return@MovieEpisodeAdapter)
            focusEpisode = pos
            focusEpisodeView()
            play(currentMovie ?: return@MovieEpisodeAdapter, ep, episodeAdapter.currentLine(pos))
        }
        detailEpisodes.layoutManager = GridLayoutManager(this, 6)
        detailEpisodes.adapter = episodeAdapter
        detailEpisodes.itemAnimator = null
        detailEpisodes.clipChildren = false
        detailEpisodes.clipToPadding = false
    }

    private fun wirePlayer() {
        playerView.useController = true
        playerView.setShowBuffering(PlayerView.SHOW_BUFFERING_NEVER)
    }

    private fun loadLibrary() {
        onlineMode = false
        activeSite = null
        when (val r = store.load()) {
            is MovieStore.Result.Success -> {
                library = r.library
                // 分类导航：只显示片库里实际有的分类；当前分类若不存在则回落到「全部」
                localCats = MovieCatalog.availableCategories(library)
                if (currentCategory !in localCats) currentCategory = MovieCatalog.Category.ALL
                tabAdapter.submitLabels(
                    localCats.map { it.label },
                    localCats.indexOf(currentCategory).coerceAtLeast(0)
                )
                val filtered = MovieCatalog.filter(library, currentCategory)
                val list = wallList(filtered.allMovies)
                gridAdapter.submit(list)
                movieSourceLabel.text = (if (store.isDemo()) "示例片库" else "自定义片库") + " ▾"
                list.firstOrNull()?.let { currentMovie = it }
                showGridEmpty(list.isEmpty())
            }
            is MovieStore.Result.Error -> {
                movieSourceLabel.text = "片库读取失败"
                Toast.makeText(this, "片库读取失败：${r.message}", Toast.LENGTH_LONG).show()
            }
        }
    }

    // ==================== 在线片源（TVBox 配置 / 苹果CMS 采集） ====================

    private fun showPicker() {
        pickerSource = null
        onlineTitle.text = "选择片源"
        showPickerRoot()
        onlineLayer.visibility = View.VISIBLE
        handler.postDelayed({ focusPicker(0) }, 60)
    }

    private fun showPickerRoot() {
        val rows = ArrayList<SourcePickAdapter.Row>()
        rows.add(
            SourcePickAdapter.Row.Local(
                title = "本地片库（示例 / 自定义）",
                note = if (store.isDemo()) "当前：示例片库" else "当前：自定义片库"
            )
        )
        OnlineSource.BUILT_IN.forEach { cfg ->
            rows.add(
                SourcePickAdapter.Row.Config(
                    source = cfg,
                    title = cfg.name,
                    note = if (cfg.web) "网页入口，非配置" else "点开看可用站点"
                )
            )
        }
        onlineHint.text = "选一份配置展开站点；只列能直接播放的采集接口（苹果CMS），TVBox 爬虫站点需要 jar，跑不了"
        pickAdapter.submit(rows)
    }

    private fun onPickRow(row: SourcePickAdapter.Row) {
        when (row) {
            is SourcePickAdapter.Row.Local -> {
                closePicker()
                if (onlineMode) {
                    loadLibrary()
                    handler.postDelayed({ focusGrid(0) }, 80)
                }
            }
            is SourcePickAdapter.Row.Config -> openConfig(row.source)
            is SourcePickAdapter.Row.Site -> {
                closePicker()
                enterSite(row.site)
            }
            is SourcePickAdapter.Row.Back -> {
                pickerSource = null
                onlineTitle.text = "选择片源"
                showPickerRoot()
                handler.postDelayed({ focusPicker(0) }, 40)
            }
        }
    }

    /** 拉一份配置，解析出可用站点 */
    private fun openConfig(cfg: ConfigSource) {
        if (cfg.web) {
            onlineHint.text = "「${cfg.name}」是网页入口，不是 TVBox 配置 JSON，没法直接当源用"
            return
        }
        onlineTitle.text = cfg.name
        onlineHint.text = "正在读取「${cfg.name}」…"
        val loading = ArrayList<SourcePickAdapter.Row>()
        loading.add(SourcePickAdapter.Row.Back(title = "← 返回", note = "读取中…"))
        pickAdapter.submit(loading)
        focusPicker(0)
        Thread {
            val text = CmsClient.get(cfg.url, 15_000)
            val sites = if (text.isNullOrBlank()) emptyList() else OnlineSource.parseSites(text, cfg.name)
            handler.post {
                if (destroyed) return@post
                when {
                    text == null -> onlineHint.text = "「${cfg.name}」读取失败（网络不通或地址已失效）"
                    sites.isEmpty() -> onlineHint.text =
                        "「${cfg.name}」里没有可直接使用的采集接口（可能全是需要 jar 的爬虫站点）"
                    else -> {
                        pickerSource = cfg
                        val rows = ArrayList<SourcePickAdapter.Row>()
                        rows.add(
                            SourcePickAdapter.Row.Back(
                                title = "← 返回配置列表",
                                note = "共 ${sites.size} 个可用站点"
                            )
                        )
                        sites.forEach { s ->
                            rows.add(SourcePickAdapter.Row.Site(s, s.name, "点击进入"))
                        }
                        onlineHint.text = "「${cfg.name}」可用 ${sites.size} 个站点"
                        pickAdapter.submit(rows)
                        handler.postDelayed({ focusPicker(0) }, 40)
                    }
                }
            }
        }.start()
    }

    /** 进入一个站点：先拿分类，再铺第一页海报 */
    private fun enterSite(site: OnlineSite) {
        activeSite = site
        onlineMode = true
        onlineTabIndex = 0
        onlineTabs = emptyList()
        onlinePage = 0
        onlinePageCount = 1
        onlineLoading = true
        movieSourceLabel.text = site.name.take(14) + " ▾"
        gridAdapter.submit(emptyList())
        tabAdapter.submitLabels(listOf("全部"), 0)
        gridEmpty.visibility = View.VISIBLE
        gridEmpty.text = "正在加载「${site.name}」…"
        Thread {
            val home = runCatching { CmsClient.home(site.api) }.getOrNull()
            handler.post {
                onlineLoading = false
                if (destroyed || activeSite?.api != site.api) return@post
                if (home == null) {
                    gridEmpty.visibility = View.VISIBLE
                    gridEmpty.text = "「${site.name}」打不开\n按「片源」换一个站点"
                    return@post
                }
                onlineTabs = home.tabs
                onlinePage = 1
                onlinePageCount = home.pageCount
                val labels = ArrayList<String>()
                labels.add("全部")
                home.tabs.forEach { labels.add(it.name) }
                tabAdapter.submitLabels(labels, 0)
                val list = wallList(home.movies)
                gridAdapter.submit(list)
                showGridEmpty(list.isEmpty())
                handler.postDelayed({ focusGrid(0) }, 60)
            }
        }.start()
    }

    private fun currentTabId(): String =
        if (onlineTabIndex == 0) "" else onlineTabs.getOrNull(onlineTabIndex - 1)?.id.orEmpty()

    private fun loadOnline(tid: String, page: Int, append: Boolean) {
        val site = activeSite ?: return
        if (onlineLoading) return
        onlineLoading = true
        if (!append) {
            gridEmpty.visibility = View.VISIBLE
            gridEmpty.text = "正在加载…"
        }
        Thread {
            val data = runCatching { CmsClient.list(site.api, tid, page) }.getOrNull()
            handler.post {
                onlineLoading = false
                if (destroyed || activeSite?.api != site.api) return@post
                if (data == null) {
                    if (!append) {
                        gridAdapter.submit(emptyList())
                        gridEmpty.visibility = View.VISIBLE
                        gridEmpty.text = "这个分类没取到内容\n换个分类或换一个站点"
                    }
                    return@post
                }
                onlinePage = page
                onlinePageCount = data.pageCount
                val movies = wallList(data.movies)
                if (append) gridAdapter.append(movies) else gridAdapter.submit(movies)
                showGridEmpty(gridAdapter.size() == 0)
                if (!append) handler.postDelayed({ focusGrid(0) }, 50)
            }
        }.start()
    }

    private fun loadNextOnlinePage() {
        if (!onlineMode || onlineLoading) return
        if (onlinePage >= onlinePageCount) return
        loadOnline(currentTabId(), onlinePage + 1, append = true)
    }

    private fun closePicker() {
        onlineLayer.visibility = View.GONE
        handler.postDelayed({
            if (detailLayer.isShown) focusEpisodeView() else focusGrid(focusIndex)
        }, 60)
    }

    private fun focusPicker(index: Int) {
        val lm = onlineList.layoutManager as? LinearLayoutManager ?: return
        val v = lm.findViewByPosition(index)
        if (v != null) v.requestFocus()
        else {
            onlineList.scrollToPosition(index)
            handler.postDelayed({ lm.findViewByPosition(index)?.requestFocus() }, 60)
        }
    }

    // ==================== Hero / 详情 ====================

    /**
     * 示例片库里有一条「在这里填你的片源」，那是给旧版说明用的占位条目，
     * 铺成海报墙会很突兀，所以只在上海报墙时剔掉。
     */
    private fun wallList(movies: List<Movie>): List<Movie> =
        movies.filterNot { it.id == "my-slot" }

    /** 片库为空时的提示（分类切过去没内容也能看懂为什么） */
    private fun showGridEmpty(empty: Boolean) {
        gridEmpty.visibility = if (empty) View.VISIBLE else View.GONE
        gridEmpty.text = if (store.isDemo()) {
            "这个分类还没有片子\n按菜单键可导入自己的片库"
        } else {
            "这个分类还没有片子"
        }
    }

    private fun openDetail(movie: Movie) {
        focusIndex = focusedGridIndex()
        currentMovie = movie
        loadDetailBackdrop(movie)
        detailTitle.text = movie.title
        detailMeta.text = buildString {
            append(movie.year)
            if (movie.duration.isNotBlank()) append("  ·  ").append(movie.duration)
            if (movie.rating.isNotBlank() && movie.rating != "—") append("  ·  ★ ").append(movie.rating)
        }
        detailDesc.text = movie.description
        episodeAdapter.submit(movie.episodes)
        detailLine = 0
        buildLineChips(movie)
        focusEpisode = 0

        val local = MovieCardAdapter.localPoster(movie.poster)
        if (local != 0) {
            detailPoster.visibility = View.GONE
            detailPosterBg.visibility = View.VISIBLE
            detailPosterBg.setBackgroundResource(local)
        } else if (movie.poster.isNotBlank()) {
            detailPoster.visibility = View.VISIBLE
            detailPosterBg.visibility = View.GONE
            val radius = (resources.displayMetrics.density * 10f).toInt()
            Glide.with(detailPoster).load(movie.poster)
                .apply(RequestOptions.bitmapTransform(RoundedCorners(radius)))
                .into(detailPoster)
        } else {
            detailPoster.visibility = View.GONE
            detailPosterBg.visibility = View.VISIBLE
            detailPosterBg.setBackgroundResource(R.drawable.movie_poster_6)
        }

        browseLayer.visibility = View.GONE
        detailLayer.visibility = View.VISIBLE
        playerLayer.visibility = View.GONE
        sourceLayer.visibility = View.GONE
        handler.postDelayed({ focusEpisodeView() }, 60)

        // 在线源的海报项只有基本信息，播放地址要再拉一次详情
        if (onlineMode && movie.episodes.isEmpty()) loadOnlineDetail(movie)
    }

    /** 拉详情补齐「线路 + 选集」，拉到之前详情页先显示占位文案 */
    private fun loadOnlineDetail(movie: Movie) {
        val site = activeSite ?: return
        val vodId = movie.id.substringAfter('|', movie.id)
        detailEpisodesLabel.text = "正在读取选集…"
        episodeAdapter.submit(emptyList())
        detailLineBar.visibility = View.GONE
        Thread {
            val full = runCatching { CmsClient.detail(site.api, vodId) }.getOrNull()
            handler.post {
                if (destroyed || currentMovie?.id != movie.id) return@post
                if (full == null || full.episodes.isEmpty()) {
                    detailEpisodesLabel.text = "没有播放地址"
                    detailDesc.text = "这个站点没返回可播放地址\n返回换一部，或在「片源」里换个站点"
                    return@post
                }
                currentMovie = full
                if (full.description.isNotBlank()) detailDesc.text = full.description
                detailMeta.text = buildString {
                    append(full.year)
                    if (full.duration.isNotBlank()) append("  ·  ").append(full.duration)
                    if (full.rating.isNotBlank() && full.rating != "—") {
                        append("  ·  ★ ").append(full.rating)
                    }
                    if (full.episodes.isNotEmpty()) append("  ·  共 ").append(full.episodes.size).append(" 集")
                }
                episodeAdapter.submit(full.episodes)
                detailLine = 0
                buildLineChips(full)
                detailEpisodesLabel.text = "选集"
                handler.postDelayed({ focusEpisodeView() }, 60)
            }
        }.start()
    }

    /**
     * 线路条：只有一条线路时就藏起来（大部分片子都是单线路，摆一行「线路1」纯属噪音）。
     * chip 用普通 TextView，靠 focus 状态自己出白边。
     */
    private fun buildLineChips(movie: Movie) {
        detailLines.removeAllViews()
        val count = episodeAdapter.lineCount()
        detailLineBar.visibility = if (count > 1) View.VISIBLE else View.GONE
        if (count <= 1) return
        for (i in 0 until count) {
            val chip = TextView(this).apply {
                text = "线路 ${i + 1}"
                textSize = 13f
                gravity = Gravity.CENTER
                setTextColor(ContextCompat.getColor(this@MovieActivity, R.color.text_primary))
                background = ContextCompat.getDrawable(this@MovieActivity, R.drawable.movie_ghost_bg)
                isFocusable = true
                isFocusableInTouchMode = true
                setPadding(dp(18), dp(8), dp(18), dp(8))
                val lp = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.WRAP_CONTENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT
                )
                // marginEnd 是 API 17 才有的属性；4.1 上退回 rightMargin（此时也没有 RTL 概念）
                if (Build.VERSION.SDK_INT >= 17) lp.marginEnd = dp(10) else lp.rightMargin = dp(10)
                layoutParams = lp
                setOnClickListener { selectLine(i) }
            }
            detailLines.addView(chip)
        }
        updateChipStyles()
    }

    private fun selectLine(index: Int) {
        detailLine = index
        episodeAdapter.selectLine(index)
        updateChipStyles()
        detailEpisodesLabel.text = "选集"
    }

    /** 选中的线路 chip 用实心红底，其余保持半透明 */
    private fun updateChipStyles() {
        for (i in 0 until detailLines.childCount) {
            val chip = detailLines.getChildAt(i) as? TextView ?: continue
            val selected = i == detailLine
            chip.background = ContextCompat.getDrawable(
                this,
                if (selected) R.drawable.movie_play_bg else R.drawable.movie_ghost_bg
            )
            chip.alpha = if (selected) 1f else 0.85f
        }
    }

    private fun dp(v: Int): Int = (resources.displayMetrics.density * v).toInt()

    /** 详情页背景剧照：本地渐变就直接铺，网络图淡入，加载失败保持纯黑不突兀 */
    private fun loadDetailBackdrop(movie: Movie) {
        val local = MovieCardAdapter.localPoster(movie.backdrop.ifBlank { movie.poster })
        if (local != 0) {
            detailBackdrop.setImageResource(local)
            return
        }
        val url = movie.backdrop.ifBlank { movie.poster }
        if (url.isBlank()) {
            detailBackdrop.setImageDrawable(null)
            return
        }
        Glide.with(detailBackdrop)
            .load(url)
            .apply(RequestOptions().error(android.R.color.transparent))
            .into(detailBackdrop)
    }

    private fun closeDetail() {
        detailLayer.visibility = View.GONE
        browseLayer.visibility = View.VISIBLE
        handler.postDelayed({ focusGrid(focusIndex) }, 60)
    }

    // ==================== 播放 ====================

    private fun newPlayer(): ExoPlayer? {
        val full = runCatching {
            ExoPlayer.Builder(
                this,
                androidx.media3.exoplayer.DefaultRenderersFactory(this)
                    .setEnableDecoderFallback(true)
                    // 音频软解兜底，与 MainActivity.newPlayer 一致（需 Android 5.0+）
                    .setExtensionRendererMode(
                        if (android.os.Build.VERSION.SDK_INT >= 21) {
                            // 卓易通容器：音频FFmpeg软解优先，避免容器MediaCodec 假成功真静音
                            if (zhuoyi)
                                androidx.media3.exoplayer.DefaultRenderersFactory.EXTENSION_RENDERER_MODE_PREFER
                            else
                                androidx.media3.exoplayer.DefaultRenderersFactory.EXTENSION_RENDERER_MODE_ON
                        } else {
                            androidx.media3.exoplayer.DefaultRenderersFactory.EXTENSION_RENDERER_MODE_OFF
                        }
                    )
                    .apply { if (forceSyncCodec) forceDisableMediaCodecAsynchronousQueueing() }
            )
                .setAudioAttributes(AudioAttributes.DEFAULT, false)
                .setLoadControl(
                    DefaultLoadControl.Builder()
                        .setBufferDurationsMs(5000, 20000, 500, 1000)
                        .setPrioritizeTimeOverSizeThresholds(true)
                        .build()
                )
                .setMediaSourceFactory(
                    DefaultMediaSourceFactory(
                        androidx.media3.datasource.DefaultDataSource.Factory(this)
                    ).setLoadErrorHandlingPolicy(DefaultLoadErrorHandlingPolicy(0))
                )
                .build()
        }.getOrNull()
        if (full != null) return full
        return runCatching {
            ExoPlayer.Builder(this)
                .setMediaSourceFactory(
                    DefaultMediaSourceFactory(this).setLoadErrorHandlingPolicy(
                        DefaultLoadErrorHandlingPolicy(0)
                    )
                )
                .build()
        }.getOrNull()
    }

    private fun play(movie: Movie, ep: MovieEpisode, line: Int) {
        val url = ep.urls.getOrNull(line) ?: return
        playingMovie = movie
        playingEpisode = ep
        playingLine = line

        if (player == null) player = newPlayer()
        val p = player
        if (p == null) {
            Toast.makeText(this, "本机无法创建播放器", Toast.LENGTH_LONG).show()
            return
        }

        playerView.player = p
        p.addListener(object : Player.Listener {
            override fun onPlayerError(error: androidx.media3.common.PlaybackException) {
                android.util.Log.w("XiaoHeiMovie", "播放失败 line=$playingLine", error)
                val next = playingLine + 1
                val total = playingEpisode?.urls?.size ?: 1
                if (next < total) {
                    Toast.makeText(this@MovieActivity, "线路 ${playingLine + 1} 失败，切换线路 ${next + 1}", Toast.LENGTH_SHORT).show()
                    play(movie, ep, next)
                } else {
                    movieError.text = "全部线路播放失败\n返回 换一集或检查片源地址"
                    movieError.visibility = View.VISIBLE
                    movieLoading.visibility = View.GONE
                }
            }

            override fun onIsPlayingChanged(isPlaying: Boolean) {
                if (isPlaying) {
                    movieLoading.visibility = View.GONE
                    movieError.visibility = View.GONE
                }
            }

            override fun onPlaybackStateChanged(state: Int) {
                movieLoading.visibility = if (state == Player.STATE_BUFFERING) View.VISIBLE else View.GONE
            }
        })

        movieError.visibility = View.GONE
        movieLoading.visibility = View.VISIBLE
        browseLayer.visibility = View.GONE
        detailLayer.visibility = View.GONE
        sourceLayer.visibility = View.GONE
        playerLayer.visibility = View.VISIBLE

        val mediaItem = MediaItem.Builder().setUri(url).build()
        p.setMediaItem(mediaItem)
        p.playWhenReady = true
        p.prepare()
        playerView.requestFocus()
        // 播放器抢焦点后，遥控器播放/暂停键交给 PlayerView 默认控制器
    }

    private fun stopPlayback() {
        player?.let {
            it.playWhenReady = false
            it.stop()
            it.clearMediaItems()
        }
        playerView.player = null
    }

    // ==================== 片源说明 ====================

    private fun showSource() {
        val path = store.externalFile().absolutePath
        sourceHelp.text = buildString {
            append("换源：点顶部「片源标签」，可以切到在线采集站点，或回到本地片库。")
            append("\n\n")
            append("当前片库：")
            append(if (store.isDemo()) "示例片库（assets/movies_demo.json）" else store.activeFile()?.absolutePath)
            append("\n\n")
            append("换成你自己的片子：把 movies.json 放到\n")
            append(path)
            append("\n")
            append("（U 盘拷贝、文件管理、或 adb push 均可），然后重新进入影视页。\n\n")
            append("每部片子的结构：\n")
            append("title 片名，poster/backdrop 海报与大图\n")
            append("（支持 local://1..6 内置图，或 http 图片地址）\n")
            append("episodes 是剧集列表，每集的 urls 可以放多条线路，播放失败会自动换下一条。")
        }
        sourceActions.text = buildString {
            append("• 最快：按「扫码添加源」，手机扫码后在网页粘贴采集接口 / 播放地址 / 整份 JSON\n")
            append("• 手动：poster 用 local://1，episodes[].urls 填你的 m3u8/mp4 地址\n")
            append("• 想恢复示例片库：删除上面那个 movies.json 即可")
        }
        sourceLayer.visibility = View.VISIBLE
        sourceScan.requestFocus()
    }

    private fun closeSource() {
        sourceLayer.visibility = View.GONE
        if (!playerLayer.isShown) {
            if (detailLayer.isShown) focusEpisodeView() else focusGrid(focusIndex)
        }
    }

    // ==================== 扫码添加源 ====================

    private fun showScan() {
        sourceLayer.visibility = View.GONE
        scanLayer.visibility = View.VISIBLE
        scanStatus.text = "正在启动服务…"
        scanAddress.text = ""
        scanQr.setImageDrawable(null)

        if (qrServer == null) {
            qrServer = QrServer(object : QrServer.Listener {
                override fun onSubmit(type: String, text: String): QrServer.SubmitResult =
                    handleScanSubmit(type, text)
            })
        }
        val server = qrServer
        if (server == null || !server.start()) {
            scanStatus.text = "服务启动失败（端口被占用），请退出影视页重试"
            scanClose.requestFocus()
            return
        }

        val ips = QrServer.localIps()
        if (ips.isEmpty()) {
            scanStatus.text = "没找到局域网地址，请确认电视已连 Wi-Fi / 网线"
            scanClose.requestFocus()
            return
        }
        val ip = ips.first()
        val url = server.urlFor(ip)
        scanAddress.text = url
        val bmp = QrCode.encode(url, 512)
        if (bmp != null) {
            scanQr.setImageBitmap(bmp)
            scanStatus.text = "扫描二维码，或在手机浏览器打开上方地址"
        } else {
            scanStatus.text = "二维码生成失败，请在手机浏览器打开上方地址"
        }
        scanClose.requestFocus()
    }

    private fun closeScan() {
        qrServer?.stop()
        scanLayer.visibility = View.GONE
        showSource()
    }

    /** 在服务器线程执行：拉取/解析 → 合并进片库 → 保存 → 通知主线程刷新 */
    private fun handleScanSubmit(type: String, text: String): QrServer.SubmitResult {
        if (text.isBlank()) return QrServer.SubmitResult(false, "内容为空")

        // type=cms 时，手机给的是采集接口网址，电视端去 GET 内容
        val payload = if (type == "cms" &&
            (text.startsWith("http://", true) || text.startsWith("https://", true))
        ) {
            fetchUrl(text) ?: return QrServer.SubmitResult(false, "读取采集接口失败，检查地址或网络")
        } else {
            text
        }

        val parsed = SourceImporter.parse(payload)
        if (parsed !is SourceImporter.ParseResult.Ok) {
            val msg = (parsed as? SourceImporter.ParseResult.Fail)?.message ?: "解析失败"
            return QrServer.SubmitResult(false, msg)
        }

        return try {
            val merged = SourceImporter.merge(store.readText(), parsed.library)
            store.save(merged)
            handler.post {
                runCatching { loadLibrary() }
                scanStatus.text = "已添加 ${parsed.movieCount} 部，片库已刷新"
                Toast.makeText(this, "已添加 ${parsed.movieCount} 部影片", Toast.LENGTH_SHORT).show()
            }
            QrServer.SubmitResult(true, "已添加 ${parsed.movieCount} 部影片", parsed.movieCount)
        } catch (e: Exception) {
            QrServer.SubmitResult(false, "保存失败：${e.message ?: "未知错误"}")
        }
    }

    /** 同步 GET 一个文本地址（采集接口），带 TLS 兜底；在服务器线程调用 */
    private fun fetchUrl(url: String): String? {
        TlsRelax.apply()
        var conn: java.net.HttpURLConnection? = null
        return try {
            conn = java.net.URL(url).openConnection() as java.net.HttpURLConnection
            conn.connectTimeout = 12000
            conn.readTimeout = 12000
            conn.setRequestProperty("User-Agent", "Mozilla/5.0 XiaoHeiTV")
            conn.instanceFollowRedirects = true
            val code = conn.responseCode
            if (code !in 200..299) return null
            conn.inputStream.bufferedReader(Charsets.UTF_8).use { it.readText() }
        } catch (_: Throwable) {
            null
        } finally {
            conn?.disconnect()
        }
    }

    // ==================== 遥控器导航 ====================

    private fun focusFirstCard() {
        focusGrid(0)
    }

    /** 焦点所在卡片的 adapter 下标；焦点不在卡片上时退回上次记录 */
    private fun focusedGridIndex(): Int {
        val focused = gridRecycler.findFocus() ?: return focusIndex
        return gridRecycler.getChildAdapterPosition(focused).takeIf { it >= 0 } ?: focusIndex
    }

    /**
     * 把焦点放到海报墙第 [index] 张卡上。
     * 卡片可能还没渲染（刚切分类 / 从详情返回滚出屏幕），所以先滚过去再补一次 requestFocus。
     */
    private fun focusGrid(index: Int) {
        val n = index.coerceIn(0, (gridAdapter.size() - 1).coerceAtLeast(0))
        focusIndex = n
        val lm = gridRecycler.layoutManager
        val v = lm?.findViewByPosition(n)
        if (v != null) {
            v.requestFocus()
        } else {
            gridRecycler.scrollToPosition(n)
            handler.postDelayed({ lm?.findViewByPosition(n)?.requestFocus() }, 60)
        }
        gridAdapter.movieAt(n)?.let { currentMovie = it }
    }

    /** 当前获得焦点的 Tab 下标；-1 表示焦点不在任何 Tab 上 */
    private fun focusedTabIndex(): Int {
        val lm = tabsRecycler.layoutManager as? LinearLayoutManager ?: return -1
        for (i in 0 until tabsRecycler.childCount) {
            val child = tabsRecycler.getChildAt(i) ?: continue
            if (child.isFocused) return lm.getPosition(child)
        }
        return -1
    }

    private fun focusTab(index: Int) {
        val v = (tabsRecycler.layoutManager as? LinearLayoutManager)?.findViewByPosition(index)
        if (v != null) v.requestFocus()
        else {
            tabsRecycler.scrollToPosition(index)
            handler.postDelayed({
                (tabsRecycler.layoutManager as? LinearLayoutManager)?.findViewByPosition(index)?.requestFocus()
            }, 50)
        }
    }

    /** 焦点移到分类条：优先当前选中的分类 */
    private fun focusTabs() {
        val idx = if (onlineMode) onlineTabIndex else
            tabAdapter.indexOfLabel(currentCategory.label).coerceAtLeast(0)
        val v = (tabsRecycler.layoutManager as? LinearLayoutManager)?.findViewByPosition(idx)
        if (v != null) {
            v.requestFocus()
        } else {
            tabsRecycler.scrollToPosition(idx)
            handler.postDelayed({
                (tabsRecycler.layoutManager as? LinearLayoutManager)?.findViewByPosition(idx)?.requestFocus()
            }, 60)
        }
    }

    private fun focusLastTab() {
        val idx = (tabAdapter.itemCount - 1).coerceAtLeast(0)
        val v = (tabsRecycler.layoutManager as? LinearLayoutManager)?.findViewByPosition(idx)
        if (v != null) v.requestFocus()
        else {
            tabsRecycler.scrollToPosition(idx)
            handler.postDelayed({
                (tabsRecycler.layoutManager as? LinearLayoutManager)?.findViewByPosition(idx)?.requestFocus()
            }, 60)
        }
    }

    /** 当前焦点落在第几集；焦点不在选集上（比如在线路条）就退回上次记录 */
    private fun focusedEpisodeIndex(): Int {
        val f = detailEpisodes.findFocus() ?: return focusEpisode
        return detailEpisodes.getChildAdapterPosition(f).takeIf { it >= 0 } ?: focusEpisode
    }

    private fun focusEpisodeView() {
        val lm = detailEpisodes.layoutManager
        val v = lm?.findViewByPosition(focusEpisode)
        if (v != null) {
            v.requestFocus()
        } else {
            detailEpisodes.scrollToPosition(focusEpisode)
            handler.postDelayed({ lm?.findViewByPosition(focusEpisode)?.requestFocus() }, 80)
        }
    }

    override fun dispatchKeyEvent(event: KeyEvent): Boolean {
        if (destroyed) return super.dispatchKeyEvent(event)
        val code = event.keyCode
        val down = event.action == KeyEvent.ACTION_DOWN

        // 菜单键：任意层打开片源说明；扫码层按菜单直接关掉扫码
        // 只处理 DOWN，UP 落到下面各层的吞掉逻辑，避免触发刚聚焦按钮的 onClick
        if (down && RemoteKeys.isSettings(code)) {
            when {
                onlineLayer.isShown -> closePicker()
                scanLayer.isShown -> closeScan()
                sourceLayer.isShown -> closeSource()
                else -> showSource()
            }
            return true
        }

        // 片源选择层：最上层，先拦。返回关闭；OK 手动 click（UP 被吞了，靠系统 click 点不动）
        if (onlineLayer.isShown) {
            if (!down) return true
            if (RemoteKeys.isBack(code)) {
                closePicker()
                return true
            }
            if (RemoteKeys.isOk(code)) {
                onlineList.findFocus()?.performClick()
                return true
            }
            return super.dispatchKeyEvent(event)
        }

        // 搜索层：返回关闭；上下左右交给键盘/结果自身的 Grid/Linear 导航。
        // 只吞 DOWN，UP 交给系统，避免刚打开就误触。
        if (searchLayer.isShown) {
            // 按键的点击是「抬起」时触发的，这里不能把 UP 吞掉，
            // 否则键盘按键永远点不动（之前就是这个坑：聚焦能走，按 OK 没反应）
            if (!down) return super.dispatchKeyEvent(event)
            when {
                RemoteKeys.isBack(code) -> { closeSearch(); return true }
                RemoteKeys.isSettings(code) -> { searchLayer.visibility = View.GONE; showSource(); return true }
                // 结果区在最下层键盘之上：从键盘首行继续按 ↑ 落到结果第一行
                code == KeyEvent.KEYCODE_DPAD_UP -> {
                    if (searchKeyboard.hasFocus() && searchResultAdapter.size() > 0) {
                        focusSearchResult()
                        return true
                    }
                    return super.dispatchKeyEvent(event)
                }
                code == KeyEvent.KEYCODE_DPAD_DOWN -> {
                    if (searchResults.hasFocus()) {
                        focusFirstKey(); return true
                    }
                    return super.dispatchKeyEvent(event)
                }
                else -> return super.dispatchKeyEvent(event)
            }
        }

        // 扫码层：任意键关闭（避免误触提交，这里只做关闭）。
        // 整个层吞掉所有 action——包括 OK 的 UP，否则 UP 会落到刚聚焦的「关闭」按钮
        // 触发其 onClick，导致刚打开就立刻关闭。触摸点击仍由按钮 onClick 处理。
        if (scanLayer.isShown) {
            if (down && (RemoteKeys.isBack(code) || RemoteKeys.isOk(code) ||
                    code == KeyEvent.KEYCODE_DPAD_CENTER || code == KeyEvent.KEYCODE_ENTER)
            ) {
                closeScan()
            }
            return true
        }

        // 片源说明层：上下切换「扫码 / 关闭」，OK 触发，返回关闭。同样吞掉所有 action。
        if (sourceLayer.isShown) {
            if (!down) return true
            when (code) {
                KeyEvent.KEYCODE_DPAD_UP, KeyEvent.KEYCODE_DPAD_LEFT -> {
                    sourceScan.requestFocus(); return true
                }
                KeyEvent.KEYCODE_DPAD_DOWN, KeyEvent.KEYCODE_DPAD_RIGHT -> {
                    sourceClose.requestFocus(); return true
                }
            }
            if (RemoteKeys.isBack(code)) { closeSource(); return true }
            if (RemoteKeys.isOk(code)) {
                if (sourceClose.isFocused) closeSource() else showScan()
                return true
            }
            return true
        }

        // 层刚切过来时，同一个 OK 的「抬起」会落到刚获得焦点的选集上，直接开始播放，
        // 表现就是按一下 OK 越过详情页——详情/播放层里把抬起事件吞掉。
        if (!down) {
            if (swallowUp) {
                swallowUp = false
                return true
            }
            if (detailLayer.isShown || playerLayer.isShown) return true
            return super.dispatchKeyEvent(event)
        }

        // 播放层：返回退出播放；其它交给播放器控制器
        if (playerLayer.isShown) {
            if (RemoteKeys.isBack(code)) {
                stopPlayback()
                playerLayer.visibility = View.GONE
                openDetail(playingMovie ?: currentMovie ?: return true)
                return true
            }
            if (RemoteKeys.isOk(code)) {
                // OK 播放/暂停（PlayerView 控制器有时抢不到，这里兜底）
                player?.let { if (it.isPlaying) it.pause() else it.play() }
                return true
            }
            return super.dispatchKeyEvent(event)
        }

        // 详情层：方向键交给系统（选集 6 列网格、线路 chip 的正常焦点搜索），
        // 这里只接管「返回」和「OK 播放」——OK 必须在按下时就播，
        // 否则抬起事件会被吞掉，靠 onClick 反而点不动。
        if (detailLayer.isShown) {
            when {
                RemoteKeys.isBack(code) -> { closeDetail(); return true }
                RemoteKeys.isOk(code) -> {
                    val idx = focusedEpisodeIndex()
                    val ep = episodeAdapter.episodeAt(idx) ?: return true
                    val movie = currentMovie ?: return true
                    focusEpisode = idx
                    play(movie, ep, episodeAdapter.currentLine(idx))
                    return true
                }
            }
            return super.dispatchKeyEvent(event)
        }

        // 浏览层：左右上下全部交给 RecyclerView 和分类条自己算落点
        // （网格里「下移一行」「行尾换行」这种位置计算，系统比手写下标更准）
        if (RemoteKeys.isBack(code)) {
            finish()
            return true
        }

        // 海报墙第一行再按 ↑：系统在网格里找不到上一个落点会原地不动，
        // 这里把它上提到分类条，否则在线源（一屏十几部）永远回不到顶部换分类
        if (code == KeyEvent.KEYCODE_DPAD_UP) {
            if (tabsRecycler.hasFocus()) {
                // 分类条再往上就是「片源 / 搜索」那一行
                movieSourceLabel.requestFocus()
                swallowUp = true
                return true
            }
            val focused = gridRecycler.findFocus()
            if (focused != null) {
                val pos = gridRecycler.getChildAdapterPosition(focused)
                if (pos in 0 until spanCount()) {
                    focusTabs()
                    swallowUp = true
                    return true
                }
            }
        }
        if (code == KeyEvent.KEYCODE_DPAD_DOWN && movieSourceLabel.isFocused) {
            focusTabs()
            swallowUp = true
            return true
        }
        return super.dispatchKeyEvent(event)
    }

    override fun onResume() {
        super.onResume()
        // 在线源模式下别把片源刷回本地（否则从播放器/设置回来就丢了正在看的站点）
        if (!onlineMode && android.os.SystemClock.uptimeMillis() - startedAt > 800) {
            // 从设置/后台回来时片库可能变了，重新读一次
            loadLibrary()
        }
    }

    override fun onDestroy() {
        destroyed = true
        handler.removeCallbacksAndMessages(null)
        qrServer?.stop()
        qrServer = null
        stopPlayback()
        player?.release()
        player = null
        super.onDestroy()
    }
}
