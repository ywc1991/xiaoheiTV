package com.xiaohei.tv.ui

import android.app.Activity
import android.content.Context
import android.content.Intent
import android.content.res.Configuration
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.os.Bundle
import android.util.TypedValue
import android.view.Gravity
import android.view.KeyEvent
import android.view.View
import android.view.ViewGroup
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import com.xiaohei.tv.DisplayCompat
import com.xiaohei.tv.LicenseGate
import com.xiaohei.tv.MainActivity

/**
 * 首次安装的授权页。
 *
 * 这是启动入口（LAUNCHER + LEANBACK_LAUNCHER），已授权时不在这一页停留，
 * 立刻转进 [MainActivity] 并结束自己——老用户看不到任何变化。
 *
 * 为什么把入口换成它、而不是在 MainActivity 里弹一层：MainActivity 是 singleTask，
 * 若在它 onCreate 里跳走再 finish，整个 task 会被系统回收，授权页跟着一起消失。
 * 让授权页当 root 就没有这个问题。
 *
 * 界面全部用代码构建（不写 layout XML）：这里只有按钮和文字，代码构建更容易
 * 精确控制低版本行为，也避免为它新增布局资源。焦点由本页自己管，不依赖
 * 系统的 focus 搜索——电视遥控器的方向键走法要完全确定，不能随厂商固件变。
 */
class LicenseActivity : Activity() {

    /** 与主界面一致：钳制系统超大字体，防止大字号电视把键盘撑出屏幕 */
    override fun attachBaseContext(newBase: Context) {
        super.attachBaseContext(DisplayCompat.wrap(newBase))
    }

    private val input = StringBuilder(LicenseGate.LENGTH)
    private val cells = ArrayList<TextView>(LicenseGate.LENGTH)
    private val keys = ArrayList<TextView>(12)

    private lateinit var errorView: TextView

    /** 当前焦点落在第几个按键（0~11），-1 表示尚未建立 */
    private var focusIndex = 0

    /** 防止「已授权自动跳转」与「授权成功跳转」重复启动 */
    private var leaving = false

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        // 已授权：不停留，直接进主界面。绝大多数启动都走这条路。
        if (LicenseGate.isGranted(this)) {
            enterMain()
            return
        }
        setContentView(buildUi())
        refreshFocus()
        refreshCells()
    }

    /**
     * 屏幕方向 / 尺寸变化时重绘。Manifest 已声明 configChanges 含 orientation|screenSize，
     * 系统不会重建 Activity，这里必须自己换布局，否则横竖屏切换后仍是旧排布、会被裁。
     */
    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
        if (leaving || LicenseGate.isGranted(this)) return
        setContentView(buildUi())
        refreshFocus()
        refreshCells()
    }

    // ---------------------------------------------------------------- 界面

    /**
     * 按可用高度选布局：
     * - 横屏手机可用高度通常只有 320~411dp，纵向排布（原约 586dp）必然被裁，
     *   改为左右两栏：左侧标题/格子，右侧 3×4 键盘，高度压到 ~300dp 以内。
     * - 竖屏手机与电视走原纵向排布。
     * 两种都套 ScrollView 兜底，任何极端尺寸都能滚到、不会永久遮挡。
     */
    private fun buildUi(): View {
        val dm = resources.displayMetrics
        val heightDp = dm.heightPixels / dm.density
        val widthDp = dm.widthPixels / dm.density
        // 横屏且矮：走紧凑两栏；阈值留余量，覆盖 720p/1080p 横屏手机
        val compact = heightDp < 540f && widthDp > heightDp

        // 重建时清空旧引用，避免旋转后 refresh 指向已移除的 View
        cells.clear()
        keys.clear()

        val content = if (compact) buildLandscape() else buildPortrait()

        return ScrollView(this).apply {
            setBackgroundColor(COLOR_BG)
            isFillViewport = true
            addView(content, LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ))
        }
    }

    /** 竖屏 / 电视：原纵向排布 */
    private fun buildPortrait(): View = LinearLayout(this).apply {
        orientation = LinearLayout.VERTICAL
        gravity = Gravity.CENTER_HORIZONTAL
        setPadding(dp(48), dp(36), dp(48), dp(36))

        addView(text("小黑TV", 30f, COLOR_TITLE, true).apply { gravity = Gravity.CENTER })
        addView(text("首次使用请输入授权码", 16f, COLOR_DIM, false).apply {
            gravity = Gravity.CENTER
            setPadding(0, dp(10), 0, dp(28))
        })
        addView(buildCells(56, 68, 14, 30f))
        errorView = text("", 14f, COLOR_ERR, false).apply {
            gravity = Gravity.CENTER
            setPadding(0, dp(14), 0, dp(20))
            minHeight = dp(22)
        }
        addView(errorView)
        addView(buildKeypad(84, 56, 6, 10, 22f, 15f))
        addView(text("方向键选择 · OK 确认 · 也可直接用遥控器数字键", 13f, COLOR_DIM, false).apply {
            gravity = Gravity.CENTER
            setPadding(0, dp(24), 0, 0)
        })
    }

    /** 横屏手机：左信息 / 右键盘两栏，整体高度压到可用范围内 */
    private fun buildLandscape(): View = LinearLayout(this).apply {
        orientation = LinearLayout.HORIZONTAL
        gravity = Gravity.CENTER
        setPadding(dp(20), dp(10), dp(20), dp(10))

        // 左栏：标题 + 副标题 + 四位格子 + 错误提示
        val info = LinearLayout(this@LicenseActivity).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_HORIZONTAL
        }
        info.addView(text("小黑TV", 22f, COLOR_TITLE, true).apply { gravity = Gravity.CENTER })
        info.addView(text("首次使用请输入授权码", 13f, COLOR_DIM, false).apply {
            gravity = Gravity.CENTER
            setPadding(0, dp(6), 0, dp(18))
        })
        info.addView(buildCells(42, 52, 8, 24f))
        errorView = text("", 12f, COLOR_ERR, false).apply {
            gravity = Gravity.CENTER
            setPadding(0, dp(10), 0, dp(6))
            minHeight = dp(20)
        }
        info.addView(errorView)
        addView(info, LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.WRAP_CONTENT,
            ViewGroup.LayoutParams.WRAP_CONTENT
        ).apply { gravity = Gravity.CENTER_VERTICAL })

        // 右栏：紧凑键盘，每键 62×42dp，4 行合计约 180dp
        addView(buildKeypad(62, 42, 3, 6, 20f, 13f), LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.WRAP_CONTENT,
            ViewGroup.LayoutParams.WRAP_CONTENT
        ).apply {
            gravity = Gravity.CENTER_VERTICAL
            leftMargin = dp(24)
        })
    }

    /** 四位密码格子（只显示，不参与焦点） */
    private fun buildCells(w: Int, h: Int, gap: Int, textSp: Float): View =
        LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER
            for (i in 0 until LicenseGate.LENGTH) {
                val cell = TextView(this@LicenseActivity).apply {
                    gravity = Gravity.CENTER
                    setTextSize(TypedValue.COMPLEX_UNIT_SP, textSp)
                    setTextColor(COLOR_TITLE)
                    typeface = Typeface.create(Typeface.MONOSPACE, Typeface.BOLD)
                    isFocusable = false
                    background = cellBg(false)
                }
                cells.add(cell)
                addView(cell, LinearLayout.LayoutParams(dp(w), dp(h)).apply {
                    if (i > 0) leftMargin = dp(gap)
                })
            }
        }

    /** 3 列 × 4 行数字键盘：1~9、清除、0、退格 */
    private fun buildKeypad(
        w: Int, h: Int, rowGap: Int, colGap: Int, bigSp: Float, smallSp: Float
    ): View =
        LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_HORIZONTAL
            val labels = arrayOf("1", "2", "3", "4", "5", "6", "7", "8", "9", "清除", "0", "退格")
            var board: LinearLayout? = null
            for (i in labels.indices) {
                if (i % 3 == 0) {
                    board = LinearLayout(this@LicenseActivity).apply {
                        orientation = LinearLayout.HORIZONTAL
                        gravity = Gravity.CENTER
                    }
                    addView(board, LinearLayout.LayoutParams(
                        ViewGroup.LayoutParams.WRAP_CONTENT,
                        ViewGroup.LayoutParams.WRAP_CONTENT
                    ).apply { topMargin = dp(rowGap) })
                }
                val idx = i
                val label = labels[i]
                val key = TextView(this@LicenseActivity).apply {
                    gravity = Gravity.CENTER
                    text = label
                    setTextSize(TypedValue.COMPLEX_UNIT_SP,
                        if (label.length > 1) smallSp else bigSp)
                    setTextColor(COLOR_TITLE)
                    isFocusable = false
                    background = keyBg(false)
                    setOnClickListener { press(idx) }
                }
                keys.add(key)
                board!!.addView(key, LinearLayout.LayoutParams(dp(w), dp(h)).apply {
                    if (i % 3 > 0) leftMargin = dp(colGap)
                })
            }
        }

    private fun text(s: String, size: Float, color: Int, bold: Boolean): TextView =
        TextView(this).apply {
            text = s
            setTextSize(TypedValue.COMPLEX_UNIT_SP, size)
            setTextColor(color)
            if (bold) typeface = Typeface.DEFAULT_BOLD
            isFocusable = false
            includeFontPadding = false
        }

    private fun cellBg(filled: Boolean): GradientDrawable = GradientDrawable().apply {
        cornerRadius = dp(10).toFloat()
        setColor(if (filled) COLOR_CELL_ON else COLOR_CELL)
        setStroke(dp(if (filled) 2 else 1), if (filled) COLOR_STROKE_ON else COLOR_STROKE)
    }

    private fun keyBg(focused: Boolean): GradientDrawable = GradientDrawable().apply {
        cornerRadius = dp(12).toFloat()
        setColor(if (focused) COLOR_KEY_FOCUS else COLOR_KEY)
        setStroke(dp(if (focused) 2 else 1), if (focused) COLOR_STROKE_ON else COLOR_KEY_LINE)
    }

    // ---------------------------------------------------------------- 焦点

    private fun moveFocus(delta: Int) {
        val next = focusIndex + delta
        if (next in keys.indices) {
            focusIndex = next
            refreshFocus()
        }
    }

    private fun refreshFocus() {
        for (i in keys.indices) {
            keys[i].background = keyBg(i == focusIndex)
        }
    }

    private fun refreshCells() {
        for (i in cells.indices) {
            val filled = i < input.length
            cells[i].text = if (filled) input[i].toString() else ""
            cells[i].background = cellBg(filled)
        }
    }

    // ---------------------------------------------------------------- 输入

    private fun press(index: Int) {
        when (index) {
            in 0..8 -> onDigit(('1' + index))
            9 -> {
                input.setLength(0)
                errorView.text = ""
                refreshCells()
            }
            10 -> onDigit('0')
            11 -> {
                if (input.isNotEmpty()) {
                    input.setLength(input.length - 1)
                    errorView.text = ""
                    refreshCells()
                }
            }
        }
    }

    private fun onDigit(d: Char) {
        if (input.length >= LicenseGate.LENGTH) return
        input.append(d)
        errorView.text = ""
        refreshCells()
        // 输满立刻校验；留 140ms 让用户看清最后一位再跳转
        if (input.length == LicenseGate.LENGTH) {
            window.decorView.postDelayed({ submit() }, 140L)
        }
    }

    private fun submit() {
        if (leaving) return
        if (LicenseGate.verify(this, input.toString())) {
            errorView.text = "授权成功"
            errorView.setTextColor(COLOR_OK)
            enterMain()
        } else {
            input.setLength(0)
            refreshCells()
            errorView.setTextColor(COLOR_ERR)
            errorView.text = "授权码不正确，请重新输入"
            errorView.animate()?.cancel()
            // 横向抖一下，比单纯变红更容易被注意到
            errorView.translationX = 0f
            errorView.animate()?.translationX(dp(8).toFloat())?.setDuration(60)?.withEndAction {
                errorView.animate()?.translationX(0f)?.setDuration(90)?.start()
            }?.start()
        }
    }

    private fun enterMain() {
        if (leaving) return
        leaving = true
        startActivity(Intent(this, MainActivity::class.java))
        finish()
        // 已授权时这一步是「看不见的转场」，配深色背景 + 无动画最顺
        @Suppress("DEPRECATION")
        overridePendingTransition(0, 0)
    }

    // ---------------------------------------------------------------- 按键

    override fun dispatchKeyEvent(event: KeyEvent): Boolean {
        if (event.action != KeyEvent.ACTION_DOWN) return super.dispatchKeyEvent(event)
        when (event.keyCode) {
            KeyEvent.KEYCODE_DPAD_UP -> { moveFocus(-3); return true }
            KeyEvent.KEYCODE_DPAD_DOWN -> { moveFocus(3); return true }
            KeyEvent.KEYCODE_DPAD_LEFT -> {
                // 只在同一行内左右移动，绕到上一行末尾会让人迷路
                if (focusIndex % 3 != 0) moveFocus(-1)
                return true
            }
            KeyEvent.KEYCODE_DPAD_RIGHT -> {
                if (focusIndex % 3 != 2) moveFocus(1)
                return true
            }
            KeyEvent.KEYCODE_DPAD_CENTER,
            KeyEvent.KEYCODE_ENTER,
            KeyEvent.KEYCODE_NUMPAD_ENTER -> { press(focusIndex); return true }
            // 遥控器自带数字键时直接输入，不用先挪焦点
            in KeyEvent.KEYCODE_0..KeyEvent.KEYCODE_9 -> {
                onDigit(('0' + (event.keyCode - KeyEvent.KEYCODE_0)))
                return true
            }
        }
        return super.dispatchKeyEvent(event)
    }

    private fun dp(v: Int): Int =
        (v * resources.displayMetrics.density + 0.5f).toInt()

    private companion object {
        const val COLOR_BG = 0xFF000000.toInt()
        const val COLOR_TITLE = 0xFFF2F6FF.toInt()
        const val COLOR_DIM = 0xFF8A93A6.toInt()
        const val COLOR_ERR = 0xFFFF6B6B.toInt()
        const val COLOR_OK = 0xFF4ADE80.toInt()

        const val COLOR_CELL = 0xFF14161C.toInt()
        const val COLOR_CELL_ON = 0xFF1C2333.toInt()
        const val COLOR_STROKE = 0x33FFFFFF.toInt()
        const val COLOR_STROKE_ON = 0xCCFFFFFF.toInt()

        const val COLOR_KEY = 0xFF15181F.toInt()
        const val COLOR_KEY_FOCUS = 0xFF2B3550.toInt()
        const val COLOR_KEY_LINE = 0x1FFFFFFF.toInt()
    }
}
