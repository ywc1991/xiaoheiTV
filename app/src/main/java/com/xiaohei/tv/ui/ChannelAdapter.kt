package com.xiaohei.tv.ui

import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.ImageView
import android.widget.TextView
import androidx.recyclerview.widget.RecyclerView
import com.bumptech.glide.Glide
import com.bumptech.glide.load.resource.bitmap.RoundedCorners
import com.bumptech.glide.request.RequestOptions
import com.xiaohei.tv.R
import com.xiaohei.tv.data.EpgEntry
import com.xiaohei.tv.data.EpgRepository
import com.xiaohei.tv.model.Channel

/**
 * 右栏「频道」列表：只承载**当前选中分组**下的频道，平铺一层，不再内联展开。
 *
 * 点击与长按由 MainActivity 的按键逻辑统一处理（OK 键被 Activity 拦截），
 * 这里的 OnClickListener 只作为触摸/兜底路径保留，不会与 D-pad 冲突。
 */
class ChannelAdapter(
    private val onClick: (Channel) -> Unit,
    private val onLongClick: (Channel) -> Unit = {},
    /**
     * 列表项获得焦点时回调。手机触摸第一次点击只会让项聚焦（focusableInTouchMode），
     * 不触发 onClick——地区列靠这个回调在「焦点落到地区上」的那一刻就切换第三列。
     */
    private val onFocus: (Channel) -> Unit = {},
    /** 该频道当前选中的线路下标（0 起）。用于第二行标出「线路几」。 */
    private val selectedLineOf: (Channel) -> Int = { 0 }
) : RecyclerView.Adapter<ChannelAdapter.ChannelVH>() {

    private val items = mutableListOf<Channel>()
    private var playingName: String? = null
    private var favorites: Set<String> = emptySet()
    private var epg: Map<String, EpgEntry> = emptyMap()

    /**
     * 当前分组是否不显示台标。
     * 「电影轮播」和「地方台」的频道名/台标来源太杂——轮播源多是虎牙/YY 转流，
     * 地方台大量频道压根没有台标或是错的台标，一列摆下来又空又乱；
     * 这两组直接只留文字，行首不留空位，看着更整齐。
     */
    private var hideLogo = false

    fun submit(
        channels: List<Channel>,
        favoriteNames: Set<String> = emptySet(),
        hideLogo: Boolean = false
    ) {
        // 按台名去重：同一频道在主源里常有多个镜像条目
        val next = channels.distinctBy { it.name }
        // 内容一模一样就别 notifyDataSetChanged：地方台的地区列会在切分组、
        // 点频道、返回等多条路径里被重复渲染，每次全量重刷都会重建列表项、
        // 把焦点丢掉（系统随后就近塞回分组列，表现为「焦点偏到收藏」）。
        // 只有内容真的变了才重刷；只是收藏态变化时用范围刷新，不动列表结构。
        val sameContent = next.size == items.size &&
            next.indices.all { i ->
                items[i].name == next[i].name && items[i].subtitle == next[i].subtitle
            } && this.hideLogo == hideLogo
        if (sameContent) {
            val favChanged = favorites != favoriteNames
            favorites = favoriteNames
            if (favChanged) {
                notifyItemRangeChanged(0, items.size)
            }
            return
        }
        items.clear()
        items.addAll(next)
        favorites = favoriteNames
        this.hideLogo = hideLogo
        notifyDataSetChanged()
    }

    fun updateFavorites(favoriteNames: Set<String>) {
        favorites = favoriteNames
        notifyDataSetChanged()
    }

    fun setPlaying(name: String?) {
        playingName = name
        notifyDataSetChanged()
    }

    fun setEpg(map: Map<String, EpgEntry>) {
        epg = map
        notifyDataSetChanged()
    }

    fun size(): Int = items.size

    fun channelAt(position: Int): Channel? = items.getOrNull(position)

    fun positionOf(channelName: String): Int =
        items.indexOfFirst { it.name == channelName }

    fun channels(): List<Channel> = items.toList()

    fun isFavorite(name: String): Boolean = name in favorites

    override fun getItemCount(): Int = items.size

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): ChannelVH =
        ChannelVH(LayoutInflater.from(parent.context).inflate(R.layout.item_channel, parent, false))

    override fun onBindViewHolder(holder: ChannelVH, position: Int) {
        holder.bind(items[position])
    }

    inner class ChannelVH(view: View) : RecyclerView.ViewHolder(view) {
        private val logo: ImageView = view.findViewById(R.id.channelLogo)
        private val textBlock: View = view.findViewById(R.id.channelText)
        private val name: TextView = view.findViewById(R.id.channelName)
        private val meta: TextView = view.findViewById(R.id.channelMeta)
        private val badge: TextView = view.findViewById(R.id.playingBadge)
        private val star: TextView = view.findViewById(R.id.channelStar)

        init {
            // 焦点小字变白：直接用代码控制，比 XML 状态列表更可靠
            itemView.setOnFocusChangeListener { _, hasFocus ->
                meta.setTextColor(metaColor(hasFocus))
                if (hasFocus) {
                    val pos = bindingAdapterPosition
                    if (pos != RecyclerView.NO_POSITION) onFocus(items[pos])
                }
            }
        }

        private fun metaColor(focused: Boolean): Int =
            if (focused) androidx.core.content.ContextCompat.getColor(meta.context, R.color.text_primary)
            else androidx.core.content.ContextCompat.getColor(meta.context, R.color.text_tertiary)

        fun bind(c: Channel) {
            val isFav = c.name in favorites
            star.visibility = if (isFav) View.VISIBLE else View.GONE
            name.text = c.displayName.ifEmpty { c.name }
            // 第二行只放「有用的信息」：优先节目名，其次线路数；都没有就整行隐藏，别留空占位
            val epgTitle = epg[EpgRepository.normalize(c.name)]?.current?.title
            // 多线路频道始终把「线路几」带在第二行上，节目名只拼在前面，不把线路号顶掉
            val lineTag = if (c.urls.size > 1)
                " · 线路 ${selectedLineOf(c).coerceIn(0, c.urls.size - 1) + 1}" else ""
            val metaText = when {
                // 播客节目行：第二行放作者，比「几条线路」有用得多
                c.isPodcast -> c.subtitle.ifEmpty { "播客" }
                // 导航/入口项（如地方频道的省份）：无线路但有副标题，显示「N 个频道」
                c.urls.isEmpty() && c.subtitle.isNotEmpty() -> c.subtitle
                !epgTitle.isNullOrEmpty() -> epgTitle + lineTag
                c.isAudio -> "网络电台$lineTag"
                c.urls.size > 1 -> "${c.urls.size} 条线路$lineTag"
                else -> ""
            }
            meta.text = metaText
            meta.visibility = if (metaText.isEmpty()) View.GONE else View.VISIBLE
            // 重绘后按当前焦点状态恢复颜色（重绘不会触发 FocusChangeListener）
            meta.setTextColor(metaColor(itemView.isFocused))
            // 省份等导航项不是直播台，不显示「● 直播」角标
            val isNavEntry = c.urls.isEmpty() && c.subtitle.isNotEmpty()
            badge.text = if (c.isPodcast) "● 播放中" else "● 直播"
            badge.visibility = if (!isNavEntry && c.name == playingName) View.VISIBLE else View.GONE
            itemView.isActivated = c.name == playingName
            // 优先使用打包的高清台标，未命中则回退 M3U 里的网络台标
            // 「电影轮播」「地方台」两组不显示台标（见 hideLogo 注释）
            val src = if (hideLogo) "" else LogoAssets.logoPath(logo.context, c.name) ?: c.logo
            // 隐藏台标时把文字区的起始间距一起收掉（台标位空出来了），
            // 让频道名顶到卡片左缘，长名字能多显示一两个字符；显示台标时恢复 12dp。
            val textLp = textBlock.layoutParams as? android.view.ViewGroup.MarginLayoutParams
            if (textLp != null) {
                val gap = if (hideLogo) 0
                else (12f * logo.resources.displayMetrics.density).toInt()
                if (textLp.marginStart != gap) {
                    textLp.marginStart = gap
                    textBlock.layoutParams = textLp
                }
            }
            if (src.isNotEmpty()) {
                logo.visibility = View.VISIBLE
                val req = Glide.with(logo).load(src)
                if (c.isPodcast) {
                    // 播客封面是满色块的方图，直角会和圆角卡片打架；切 6dp 圆角，
                    // 看起来才像一张「专辑卡」而不是贴上去的贴纸。台标是透明底，不用处理。
                    val r = (logo.resources.displayMetrics.density * 6f).toInt()
                    req.apply(RequestOptions.bitmapTransform(RoundedCorners(r))).into(logo)
                } else {
                    req.into(logo)
                }
            } else {
                logo.visibility = View.GONE
            }
            itemView.setOnClickListener { onClick(c) }
            itemView.setOnLongClickListener {
                onLongClick(c)
                true
            }
        }
    }
}
