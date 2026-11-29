package com.xiaohei.tv.player

import android.net.Uri
import androidx.media3.common.C
import androidx.media3.datasource.BaseDataSource
import androidx.media3.datasource.DataSource
import androidx.media3.datasource.DataSpec
import androidx.media3.datasource.rtmp.RtmpDataSource
import java.io.IOException

/**
 * 按 scheme 分流的数据源：`rtmp://` 交给 RTMP 数据源，其余原样走既有链路
 * （HTTP → 去广告 → ICY 曲目）。
 *
 * 为什么要单独一层：上面那串 HTTP 数据源全部基于 [androidx.media3.datasource.DefaultHttpDataSource]，
 * 拿 RTMP 地址会直接连不上。分流放在最外层，非 RTMP 请求只多一次 `scheme` 字符串比较，
 * 不额外拷贝、不额外缓冲，对现网 HLS/电台零影响。
 */
class RtmpRoutingDataSourceFactory(
    private val fallback: DataSource.Factory
) : DataSource.Factory {

    override fun createDataSource(): DataSource =
        RoutingDataSource(fallback.createDataSource())
}

private class RoutingDataSource(
    private val fallback: DataSource
) : BaseDataSource(/* isNetwork= */ true) {

    /** RTMP 连接用完即弃（下次重建），避免复用已被服务器关闭的 socket */
    private var rtmp: DataSource? = null
    private var active: DataSource = fallback
    private var opened = false

    override fun open(dataSpec: DataSpec): Long {
        transferInitializing(dataSpec)
        active = if (isRtmp(dataSpec.uri)) {
            rtmp ?: RtmpDataSource().also { rtmp = it }
        } else {
            fallback
        }
        val length = active.open(dataSpec)
        opened = true
        transferStarted(dataSpec)
        return length
    }

    override fun read(buffer: ByteArray, offset: Int, length: Int): Int {
        val read = active.read(buffer, offset, length)
        if (read == C.RESULT_END_OF_INPUT) {
            if (opened) {
                opened = false
                transferEnded()
            }
        } else {
            bytesTransferred(read)
        }
        return read
    }

    override fun getUri(): Uri? = active.uri

    override fun getResponseHeaders(): Map<String, List<String>> = active.responseHeaders

    @Throws(IOException::class)
    override fun close() {
        try {
            if (opened) {
                opened = false
                transferEnded()
            }
        } finally {
            active.close()
            if (active === rtmp) rtmp = null
        }
    }

    private fun isRtmp(uri: Uri): Boolean =
        uri.scheme?.equals("rtmp", ignoreCase = true) == true
}
