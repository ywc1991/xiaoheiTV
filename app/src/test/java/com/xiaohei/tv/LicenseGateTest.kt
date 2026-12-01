package com.xiaohei.tv

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 授权码比对。只覆盖纯逻辑部分（[LicenseGate.matches]），
 * 落盘与读取依赖 Context，交给真机验证——那里的行为由 Android 框架保证，
 * 用 Robolectric 模拟出来反而证明不了「覆盖安装不清数据」这件事。
 */
class LicenseGateTest {

    @Test
    fun `正确授权码通过`() {
        assertTrue(LicenseGate.matches("1314"))
    }

    @Test
    fun `位数不对一律拒绝`() {
        assertFalse(LicenseGate.matches("131"))    // 少一位
        assertFalse(LicenseGate.matches("13140"))  // 多一位
        assertFalse(LicenseGate.matches(""))
    }

    @Test
    fun `单个数字不同即拒绝`() {
        assertFalse(LicenseGate.matches("1315"))
        assertFalse(LicenseGate.matches("2314"))
        assertFalse(LicenseGate.matches("1313"))
        assertFalse(LicenseGate.matches("0314"))
    }

    @Test
    fun `数字顺序不同即拒绝`() {
        assertFalse(LicenseGate.matches("4131"))
        assertFalse(LicenseGate.matches("1431"))
    }

    @Test
    fun `非数字输入拒绝`() {
        assertFalse(LicenseGate.matches("13a4"))
        assertFalse(LicenseGate.matches(" 1314"))
        assertFalse(LicenseGate.matches("1314 "))
    }

    @Test
    fun `授权码长度与格子数一致`() {
        assertEquals(4, LicenseGate.LENGTH)
    }
}
