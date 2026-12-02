package com.wdtt.plus.vk

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class VkCallCookiesTest {
    @Test
    fun `header takes session and login cookies only`() {
        val header = VkCallCookies.header(
            vkRu = "remixlang=0; remixsid=SESSION; remixstid=1",
            loginVkRu = "p=LOGIN; h=1",
        )
        assertEquals("remixsid=SESSION; p=LOGIN", header)
        assertTrue(VkCallCookies.hasLoginCookie("p=LOGIN; h=1"))
    }

    @Test
    fun `session cookie is required`() {
        assertNull(VkCallCookies.header("remixlang=0", "p=LOGIN"))
        assertNull(VkCallCookies.header(null, null))
        assertEquals("remixsid=S", VkCallCookies.header("remixsid=S", null))
    }

    @Test
    fun `unsafe header is rejected`() {
        assertFalse(VkCallCookies.isSafeHeader("remixsid=a\r\nX: y"))
        assertFalse(VkCallCookies.isSafeHeader("p=only"))
        assertFalse(VkCallCookies.isSafeHeader("remixsid=ы"))
        assertTrue(VkCallCookies.isSafeHeader("remixsid=a; p=b"))
    }
}
