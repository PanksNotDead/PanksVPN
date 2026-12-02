package com.wdtt.plus.vk

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class VkServerAuthProtocolTest {
    private val state = "A".repeat(40)

    @Test
    fun `server denial markers from Go client are recognised`() {
        val required = VkServerAuthProtocol.parseSignal(
            "[ВОРКЕР #1] FATAL_AUTH: VK_AUTH_REQUIRED app_id=51234567: сервер требует вход через VK"
        )
        assertEquals(VkServerAuthSignal(VkServerAuthFailure.REQUIRED, 51234567L), required)

        val invalid = VkServerAuthProtocol.parseSignal("FATAL_AUTH: VK_AUTH_INVALID app_id=42: ...")
        assertEquals(VkServerAuthFailure.INVALID, invalid?.failure)
        assertEquals(42L, invalid?.appId)

        val owner = VkServerAuthProtocol.parseSignal("FATAL_AUTH: VK_NOT_ALLOWED: этот VK-аккаунт ...")
        assertEquals(VkServerAuthSignal(VkServerAuthFailure.NOT_ALLOWED, null), owner)

        assertNull(VkServerAuthProtocol.parseSignal("FATAL_AUTH: неверный пароль подключения"))
        assertNull(VkServerAuthProtocol.parseSignal("VK_AUTH_UNAVAILABLE: сервер временно не может проверить вход"))
    }

    @Test
    fun `login is offered only where a new VK login helps`() {
        assertTrue(VkServerAuthProtocol.canLogin(VkServerAuthFailure.REQUIRED))
        assertTrue(VkServerAuthProtocol.canLogin(VkServerAuthFailure.INVALID))
        assertTrue(VkServerAuthProtocol.canLogin(VkServerAuthFailure.NOT_ALLOWED))
        assertFalse(VkServerAuthProtocol.canLogin(VkServerAuthFailure.SERVER_MISCONFIGURED))
    }

    @Test
    fun `authorize url targets the server app without scopes`() {
        val url = VkServerAuthProtocol.authorizeUrl(51234567L, state, chooseAccount = true)
        assertTrue(url.startsWith("https://oauth.vk.ru/authorize?"))
        assertTrue(url.contains("client_id=51234567"))
        assertTrue(url.contains("response_type=token"))
        assertTrue(url.contains("revoke=1"))
        assertFalse(url.contains("scope="))
        assertFalse(VkServerAuthProtocol.authorizeUrl(1L, state, chooseAccount = false).contains("revoke"))
    }

    @Test
    fun `callback yields session bound to the requested app`() {
        val now = 1_800_000_000_000L
        val session = VkServerAuthProtocol.callback(
            "https://oauth.vk.ru/blank.html#access_token=vk1.a.token&expires_in=3600&user_id=100&state=$state",
            state,
            appId = 51234567L,
            nowMs = now,
        )
        assertEquals(51234567L, session.appId)
        assertEquals(100L, session.userId)
        assertEquals("vk1.a.token", session.token)
        assertEquals(now + 3_600_000L, session.expiresAtMs)
        assertTrue(session.isValid(now))
        assertFalse(session.isValid(now + 3_600_000L))
    }

    @Test(expected = VkOAuthProtocol.Rejected::class)
    fun `callback with foreign state is rejected`() {
        VkServerAuthProtocol.callback(
            "https://oauth.vk.ru/blank.html#access_token=t&expires_in=0&user_id=1&state=${"B".repeat(40)}",
            state,
            appId = 1L,
            nowMs = 0L,
        )
    }

    @Test
    fun `session survives encode and decode`() {
        val session = VkServerAuthSession(appId = 7L, userId = 8L, token = "vk1.a.t", expiresAtMs = 9L)
        assertEquals(session, VkServerAuthProtocol.decode(VkServerAuthProtocol.encode(session)))
        assertNull(VkServerAuthProtocol.decode("not json"))
        assertNull(VkServerAuthProtocol.decode(null))
    }

    @Test
    fun `app id parsing rejects junk`() {
        assertEquals(51234567L, VkServerAuthProtocol.parseAppId(" 51234567 "))
        assertNull(VkServerAuthProtocol.parseAppId("0"))
        assertNull(VkServerAuthProtocol.parseAppId("12a"))
        assertNull(VkServerAuthProtocol.parseAppId(""))
    }

    @Test
    fun `signal carries flow and redirect announced by the server`() {
        val redirect = "https://example.org/vk/callback"
        val encoded = java.util.Base64.getUrlEncoder().withoutPadding().encodeToString(redirect.toByteArray())
        val signal = VkServerAuthProtocol.parseSignal(
            "FATAL_AUTH: VK_AUTH_REQUIRED app_id=51234567 flow=vkid redirect=$encoded: сервер требует вход через VK"
        )!!
        assertEquals(VkServerAuthFlow.VK_ID, signal.flow)
        assertEquals(redirect, signal.app?.effectiveRedirectUri)

        val legacy = VkServerAuthProtocol.parseSignal("FATAL_AUTH: VK_AUTH_REQUIRED app_id=7 flow=legacy: ...")!!
        assertEquals(VkServerAuthFlow.LEGACY, legacy.flow)
        assertEquals(VkOAuthProtocol.REDIRECT, legacy.app?.effectiveRedirectUri)

        val unsafe = java.util.Base64.getUrlEncoder().withoutPadding().encodeToString("http://evil/".toByteArray())
        val rejected = VkServerAuthProtocol.parseSignal("FATAL_AUTH: VK_AUTH_REQUIRED app_id=7 flow=vkid redirect=$unsafe: ...")!!
        assertEquals("vk7://vk.ru/blank.html", rejected.app?.effectiveRedirectUri)
    }

    @Test
    fun `vk id authorize url uses pkce and the app redirect`() {
        val app = VkServerAuthApp(51234567L)
        val challenge = VkApiProtocol.AuthAttempt("v".repeat(43), state).challenge
        val url = VkServerAuthProtocol.vkIdAuthorizeUrl(app, state, challenge)
        assertTrue(url.startsWith("https://id.vk.ru/authorize?"))
        assertTrue(url.contains("response_type=code"))
        assertTrue(url.contains("client_id=51234567"))
        assertTrue(url.contains("code_challenge_method=S256"))
        assertTrue(url.contains("redirect_uri=vk51234567%3A%2F%2Fvk.ru%2Fblank.html"))
    }

    @Test
    fun `vk id callback and token exchange produce a refreshable session`() {
        val app = VkServerAuthApp(51234567L)
        val code = VkServerAuthProtocol.vkIdCallback(
            "vk51234567://vk.ru/blank.html?code=c0de&state=$state&device_id=dev-1&type=code_v2",
            app,
            state,
        )
        assertEquals("c0de", code.code)
        assertEquals("dev-1", code.deviceId)
        val request = VkServerAuthProtocol.vkIdTokenRequest(app, code, "verifier", state)
        assertEquals("authorization_code", request["grant_type"])
        assertEquals("verifier", request["code_verifier"])
        assertEquals("dev-1", request["device_id"])

        val now = 1_000_000L
        val session = VkServerAuthProtocol.vkIdTokenResponse(
            JSONObject("""{"access_token":"vk2.a.tok","refresh_token":"vk2.r.ref","expires_in":3600,"user_id":100,"state":"$state"}"""),
            app, state, code.deviceId, now,
        )
        assertEquals(100L, session.userId)
        assertEquals(now + 3_600_000L, session.expiresAtMs)
        assertTrue(session.canRefresh)
        assertFalse(session.toString().contains("vk2.a.tok"))

        val refresh = VkServerAuthProtocol.vkIdRefreshRequest(app, session, state)
        assertEquals("refresh_token", refresh["grant_type"])
        assertEquals("vk2.r.ref", refresh["refresh_token"])
        val renewed = VkServerAuthProtocol.vkIdTokenResponse(
            JSONObject("""{"access_token":"vk2.a.new","expires_in":3600}"""),
            app, state, session.deviceId, now, previous = session,
        )
        assertEquals(100L, renewed.userId)
        assertEquals("vk2.r.ref", renewed.refreshToken)
    }

    @Test(expected = VkOAuthProtocol.Rejected::class)
    fun `vk id callback from another attempt is rejected`() {
        VkServerAuthProtocol.vkIdCallback(
            "vk51234567://vk.ru/blank.html?code=c&state=${"B".repeat(40)}&device_id=d",
            VkServerAuthApp(51234567L),
            state,
        )
    }

    @Test
    fun `redirect validation matches the server rules`() {
        assertTrue(VkServerAuthProtocol.validRedirectUri("vk51234567://vk.ru/blank.html"))
        assertTrue(VkServerAuthProtocol.validRedirectUri("https://example.org/cb"))
        assertFalse(VkServerAuthProtocol.validRedirectUri("http://example.org/cb"))
        assertFalse(VkServerAuthProtocol.validRedirectUri("vkabc://vk.ru/blank.html"))
        assertFalse(VkServerAuthProtocol.validRedirectUri("https://example.org/cb?x=1"))
        assertTrue(VkServerAuthProtocol.isRedirect("https://example.org/cb?code=1", "https://example.org/cb"))
        assertFalse(VkServerAuthProtocol.isRedirect("https://example.org/other?code=1", "https://example.org/cb"))
    }
}
