package com.xiaohei.tv.data

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * token 生成曾因把字符表长度写死成 32（实际 31）而在真机上 StringIndexOutOfBounds 崩溃。
 * 这里反复生成，确保不再越界、且只含预期字符。
 */
class QrServerTokenTest {
    @Test
    fun `token 反复生成不越界且字符合法`() {
        val server = QrServer(object : QrServer.Listener {
            override fun onSubmit(type: String, text: String) = QrServer.SubmitResult(true, "")
        })
        // 通过反射调用私有 newToken，反复采样覆盖随机边界
        val m = QrServer::class.java.getDeclaredMethod("newToken").apply { isAccessible = true }
        val allowed = setOf('a','b','c','d','e','f','g','h','j','k','m','n','p','q','r','s','t','u','v','w','x','y','z','2','3','4','5','6','7','8','9')
        repeat(2000) {
            val token = m.invoke(server) as String
            assertEquals(8, token.length)
            assertTrue(token.all { it in allowed })
        }
    }
}
