package com.xiaohei.tv

import android.app.Activity
import android.content.Context
import android.graphics.Color
import android.graphics.Typeface
import android.os.Bundle
import android.view.Gravity
import android.view.KeyEvent
import android.widget.FrameLayout
import android.widget.Button
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView

/**
 * 崩溃报告页：老电视连不上电脑抓日志，崩溃后下次打开直接把堆栈显示在屏幕上。
 * 用户只要拍一张照发回来，就能定位是哪一个类、哪一个 API 挂的。
 */
class CrashReportActivity : Activity() {

    private companion object {
        /** 屏幕上最多渲染这么多字符，够看清崩溃点；完整文件保留在 crashes/ 下可导出 */
        const val MAX_DISPLAY_CHARS = 12_000
    }

    private lateinit var scroll: ScrollView

    /** 崩在「大字模式」的电视上时，堆栈页自己也不能被放大的字撑爆，同样钳一下 */
    override fun attachBaseContext(newBase: Context) {
        super.attachBaseContext(DisplayCompat.wrap(newBase))
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(Color.rgb(14, 16, 24))
        }

        val title = TextView(this).apply {
            text = "小黑TV 崩溃报告\n请拍照发给开发者"
            textSize = 20f
            setTextColor(Color.WHITE)
            gravity = Gravity.CENTER
            setPadding(24, 30, 24, 14)
        }

        scroll = ScrollView(this).apply {
            setBackgroundColor(Color.rgb(24, 28, 38))
            isFillViewport = true
        }
        val body = TextView(this).apply {
            val full = CrashGuard.dump(this@CrashReportActivity).trim()
            // 堆栈常有几万字符，老电视的 TextView 一次排版这么长会卡住好几秒，
            // 屏幕上只需要看清「哪个类、哪一行」，超长部分截断，完整内容仍可用广播导出。
            val shown = if (full.length > MAX_DISPLAY_CHARS) {
                full.take(MAX_DISPLAY_CHARS) + "\n\n……（以下省略，完整内容请用后台广播导出）"
            } else {
                full
            }
            text = shown.ifEmpty { "暂无崩溃记录" }
            textSize = 16f
            typeface = Typeface.MONOSPACE
            setTextColor(Color.rgb(210, 228, 255))
            setPadding(32, 26, 32, 44)
            setLineSpacing(6f, 1.0f)
        }
        scroll.addView(
            body,
            FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.WRAP_CONTENT
            )
        )

        val close = Button(this).apply {
            text = "关闭并继续使用"
            textSize = 16f
            setOnClickListener { finish() }
        }

        root.addView(
            title,
            LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            )
        )
        root.addView(
            scroll,
            // 注意：竖直 LinearLayout 里 weight 只作用于高度，宽度必须显式写 MATCH_PARENT。
            // 之前写的是 (0, 0, 1f)，宽度被算成 0，整块堆栈区实际不可见，
            // 屏幕上就只剩标题和底部按钮（用户拍照反馈的正是这个现象）。
            LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, 0, 1f)
        )
        root.addView(
            close,
            LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            )
        )
        setContentView(root)
    }

    /**
     * 电视只有遥控器：方向键用来滚动堆栈。原来的 ScrollView 没有焦点、
     * 下方按钮一抢焦点就再也滚不动，长堆栈只能看到第一屏。
     * 这里直接把上/下/翻页键接到滚动上，长按会连续触发 ACTION_DOWN，可一直翻到底。
     */
    override fun dispatchKeyEvent(event: KeyEvent): Boolean {
        val down = event.action == KeyEvent.ACTION_DOWN
        when (event.keyCode) {
            KeyEvent.KEYCODE_BACK, KeyEvent.KEYCODE_DPAD_CENTER -> {
                if (down) {
                    finish()
                    return true
                }
            }
            KeyEvent.KEYCODE_DPAD_UP, KeyEvent.KEYCODE_PAGE_UP -> {
                if (down) scrollByStep(-1)
                return true
            }
            KeyEvent.KEYCODE_DPAD_DOWN, KeyEvent.KEYCODE_PAGE_DOWN -> {
                if (down) scrollByStep(1)
                return true
            }
        }
        return super.dispatchKeyEvent(event)
    }

    private fun scrollByStep(direction: Int) {
        if (!::scroll.isInitialized) return
        val page = if (scroll.height > 0) scroll.height else 480
        val step = (page / 4).coerceAtLeast(60)
        // 用 scrollBy 而不是 smoothScrollBy：长按会连发 ACTION_DOWN，
        // 平滑动画会层层排队，反而拖住不跟手。
        scroll.scrollBy(0, if (direction > 0) step else -step)
    }
}
