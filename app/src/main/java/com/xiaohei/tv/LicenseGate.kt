package com.xiaohei.tv

import android.content.Context

/**
 * 首次安装的授权门。
 *
 * 为什么用 SharedPreferences 存标记：覆盖安装（同包名、同签名）不会清 `/data/data/<pkg>`，
 * 所以第一次输对之后，后续任何版本的升级安装都不再询问；只有卸载重装、或在系统设置里
 * 手动「清除数据」才会重置。这正是需要的语义——授权跟着这台电视上的这次安装走，
 * 换了设备、重装了系统自然要重新输一次。
 *
 * 注意不能用 BOOT/临时文件之类做标记：那些在进程退出后就没了，每次冷启动都会问一遍。
 *
 * 授权码不存明文，逐位异或后放 int 数组，`strings` / `grep 1314` 扫不出来。
 * 这挡不住刻意反编译，但本地自用包不需要更强的方案，也不该为它引入网络校验。
 */
object LicenseGate {

    private const val PREFS = "license_gate"
    private const val KEY_GRANTED = "granted"
    private const val KEY_AT = "granted_at"
    private const val KEY_TRIES = "tries"

    private const val XOR = 0x21
    /** 逐位异或 XOR 后的授权码；不要在别处写明文 */
    private val CODE = intArrayOf(0x10, 0x12, 0x10, 0x15)

    /** 授权码长度，UI 据此决定格子数与自动提交时机 */
    val LENGTH: Int get() = CODE.size

    private fun prefs(ctx: Context) =
        ctx.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    /** 已授权？读失败一律当作未授权，宁可多问一次也不放行。 */
    fun isGranted(ctx: Context): Boolean =
        runCatching { prefs(ctx).getBoolean(KEY_GRANTED, false) }.getOrDefault(false)

    /** 授权通过的时间戳，0 表示没有记录 */
    fun grantedAt(ctx: Context): Long =
        runCatching { prefs(ctx).getLong(KEY_AT, 0L) }.getOrDefault(0L)

    /** 输错次数，仅用于提示，不做锁定 */
    fun tries(ctx: Context): Int =
        runCatching { prefs(ctx).getInt(KEY_TRIES, 0) }.getOrDefault(0)

    private fun expected(): String {
        val sb = StringBuilder(CODE.size)
        for (v in CODE) sb.append((v xor XOR).toChar())
        return sb.toString()
    }

    /**
     * 纯比对，不写盘、不碰 Context。
     * 拆出来是为了能在 JVM 单测里直接验证，不必为了测一个字符串比较去引 Robolectric。
     */
    fun matches(input: String): Boolean =
        input.length == CODE.size && input == expected()

    /**
     * 校验输入。通过则落盘授权标记并返回 true。
     *
     * 用 commit() 而不是 apply()：输入完的那一刻用户可能马上就退出或断电，
     * 异步写有极小概率没落盘，下次启动又要输一遍——这个代价不值得省那几毫秒。
     */
    fun verify(ctx: Context, input: String): Boolean {
        val ok = matches(input)
        if (ok) {
            runCatching {
                prefs(ctx).edit()
                    .putBoolean(KEY_GRANTED, true)
                    .putLong(KEY_AT, System.currentTimeMillis())
                    .putInt(KEY_TRIES, 0)
                    .commit()
            }
        } else {
            runCatching { prefs(ctx).edit().putInt(KEY_TRIES, tries(ctx) + 1).apply() }
        }
        return ok
    }
}
