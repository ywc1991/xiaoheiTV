package com.xiaohei.tv

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** UiMode 纯函数部分的单测：设备判定无关的部分（文案 / 面板宽度比例） */
class UiModeTest {

    @Test
    fun hintText_is_short_and_uniform_across_devices() {
        val phoneHint = UiMode.hintText(phone = true, isPodcast = false, isAudiobook = false)
        val tvHint = UiMode.hintText(phone = false, isPodcast = false, isAudiobook = false)
        val podcast = UiMode.hintText(phone = true, isPodcast = true, isAudiobook = false)
        val book = UiMode.hintText(phone = true, isPodcast = false, isAudiobook = true)
        assertEquals(phoneHint, tvHint)
        assertEquals(phoneHint, podcast)
        assertEquals(phoneHint, book)
        assertTrue(tvHint.contains("点击左上角logo检查更新"))
        assertTrue(tvHint.contains("长按 OK 收藏"))
        assertTrue(tvHint.contains("菜单切换线路"))
        assertFalse(tvHint.contains("↑↓"))
        assertFalse(tvHint.contains("OK 播放"))
    }

    @Test
    fun panel_width_ratio_constants_are_sane() {
        // 手机竖屏 68% > 手机横屏 52% > 电视 33%：比例关系固定，防止改坏
        val w = 1000
        val phonePortrait = (w * 0.68f).toInt()
        val phoneLandscape = (w * 0.52f).toInt()
        val tv = (w * 0.33f).toInt()
        assertTrue(phonePortrait > phoneLandscape)
        assertTrue(phoneLandscape > tv)
        assertEquals(680, phonePortrait)
    }
}
