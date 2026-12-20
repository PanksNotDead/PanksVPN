package com.panksvpn.admin.core

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import java.io.File
import java.net.HttpURLConnection
import java.net.URL
import java.security.cert.X509Certificate
import java.util.Base64
import javax.net.ssl.HttpsURLConnection
import javax.net.ssl.SSLContext
import javax.net.ssl.X509TrustManager

/** Runs only in scripts/server-test.sh, against a panel that the installer has just set up. */
class RealPanelTest {
    private val trustAll = SSLContext.getInstance("TLS").apply {
        init(null, arrayOf(object : X509TrustManager {
            override fun checkClientTrusted(c: Array<X509Certificate>, a: String) = Unit
            override fun checkServerTrusted(c: Array<X509Certificate>, a: String) = Unit
            override fun getAcceptedIssuers() = emptyArray<X509Certificate>()
        }), null)
    }

    private fun open(url: String) = (URL(url).openConnection() as HttpsURLConnection).apply {
        sslSocketFactory = trustAll.socketFactory; setHostnameVerifier { _, _ -> true }; connectTimeout = 5_000; readTimeout = 40_000
    }

    private fun <T> eventually(what: String, block: () -> T): T {
        var last: Throwable? = null
        repeat(30) { try { return block() } catch (e: Throwable) { last = e; Thread.sleep(1_000) } }
        throw AssertionError("$what: ${last?.message}", last)
    }

    @Test fun wholeLife() {
        val encoded = System.getenv("PANKS_RESULT"); assumeTrue(!encoded.isNullOrBlank())
        val result = JSONObject(String(Base64.getDecoder().decode(encoded)))
        val server = Server("1", "Тест", result.getString("panelUrl"), result.getString("token"), "https://vpn.panks.test:2096/subtest/", country = "FI")
        val api = PanelApi { method, path, body ->
            val c = open(server.panelUrl + path); c.requestMethod = method; c.setRequestProperty("Authorization", "Bearer ${server.token}")
            if (method == "POST") { c.doOutput = true; c.setRequestProperty("Content-Type", "application/json"); c.outputStream.use { it.write((body ?: "{}").toByteArray()) } }
            if (c.responseCode != HttpURLConnection.HTTP_OK) throw PanelException("HTTP ${c.responseCode} $path")
            c.inputStream.use { it.readBytes().decodeToString() }
        }
        api.configure(server.domain, Countries.label(server), result.getString("cert"), 2096, "/subtest/", "0123abcd", RoutingPresets.RUSSIA)
        eventually("panel restarts") { Thread.sleep(2_000); assertTrue(api.status().xrayRunning) }
        assertTrue("WDTT is visible to the panel", api.status().wdttRunning)
        assertEquals(listOf(true), api.vlessInbounds().map { it.second })

        val fleet = Fleet(listOf(server)) { api }
        val soon = System.currentTimeMillis() + 5 * 86_400_000L
        val people = listOf(fleet.newUser("Иван", 0, "семья", resetDay = 24).copy(limitGb = 40), fleet.newUser("bob_1", soon, "друзья"))
        assertEquals(emptyList<String>(), fleet.sync(people).problems)
        val seen = fleet.users(mapOf(server to api.clients()))
        assertEquals(setOf("Иван", "bob_1"), seen.mapTo(HashSet()) { it.email })
        assertEquals(people[0].uuid, seen.first { it.email == "Иван" }.uuid); assertEquals("друзья", seen.first { it.email == "bob_1" }.group)
        assertEquals("a second run changes nothing", 0, fleet.sync(seen).changed)

        api.setMirrors(listOf("https://other.example.com:2096/s/"))
        val sub = eventually("subscription") {
            val c = open(server.subBase + people[1].subId); c.setRequestProperty("User-Agent", "PanksVPN/1.1"); c.setRequestProperty("Accept", "text/plain, */*")
            assertEquals(200, c.responseCode)
            assertEquals("https://other.example.com:2096/s/" + people[1].subId, c.getHeaderField("X-Panks-Mirrors"))
            assertEquals("the routing rules reach clients", "true", c.getHeaderField("Routing-Enable"))
            assertEquals(RoutingPresets.link(RoutingPresets.RUSSIA), c.getHeaderField("Routing"))
            c.inputStream.use { it.readBytes().decodeToString() }.trim().let { if ("://" in it) it else String(Base64.getMimeDecoder().decode(it)) }
        }
        val vless = sub.lines().first { it.startsWith("vless://") }; val wdtt = sub.lines().first { it.startsWith("wdtt://") }
        assertEquals("vpn.panks.test", Fleet.linkHost(vless)); assertTrue("flow=xtls-rprx-vision" in vless)
        assertEquals("vpn.panks.test", Fleet.linkHost(wdtt)); assertFalse("a fragment would break the link", '#' in wdtt)
        assertEquals("the connection name is the server, not the person", "🇫🇮 Тест", java.net.URLDecoder.decode(vless.substringAfter('#'), "UTF-8"))
        assertEquals("🇫🇮 Тест (БС)", java.net.URLDecoder.decode(wdtt.substringAfter("name=").substringBefore('&'), "UTF-8"))
        assertEquals(24, api.clients().first { it.email == "Иван" }.resetDay)
        assertEquals("the limit reaches the panel", 40 * GIB, api.clients().first { it.email == "Иван" }.limit)
        assertEquals(40, fleet.users(mapOf(server to api.clients())).first { it.email == "Иван" }.limitGb)
        assertFalse("the naming template is already set", api.setNaming(Countries.label(server), 24))
        File(System.getenv("PANKS_LINK_FILE")).writeText(vless)
        assertFalse("the same rules do not restart the panel", api.setRouting(RoutingPresets.RUSSIA))

        val longer = Fleet.extend(seen, System.currentTimeMillis())
        assertEquals(emptyList<String>(), fleet.sync(longer).problems)
        val after = fleet.users(mapOf(server to api.clients()))
        assertEquals(0, after.first { it.email == "Иван" }.expiry); assertEquals(longer.first { it.email == "bob_1" }.expiry, after.first { it.email == "bob_1" }.expiry)

        val gone = Fleet(listOf(server), setOf("Иван")) { api }
        gone.sync(gone.users(mapOf(server to api.clients())))
        assertEquals(listOf("bob_1"), api.clients().map { it.email })
        // The subscription shows the name the app gave; the access itself is the same.
        fun unnamed(link: String) = link.split('&').filterNot { it.startsWith("name=") }.joinToString("&")
        assertEquals("the access and its link are still one", unnamed(wdtt), unnamed(api.wdttCreate("bob_1")))
    }
}
