package com.panksvpn.core

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.Base64

class CoreTest {
    private val id = "b831381d-6324-4d53-ad4f-8cda48b30811"
    private val reality = "vless://$id@nl.example.com:443?type=tcp&security=reality&pbk=AbC-_1&fp=firefox&sni=ya.ru&sid=ab12&spx=%2F&flow=xtls-rprx-vision&encryption=none#NL%20%D0%A1%D0%B5%D1%80%D0%B2%D0%B5%D1%80"
    private val wdtt = "wdtt://connect?v=1&host=de.example.com&dtls=56000&wg=56001&local=9000&password=p%3Aw&hashes="
    private fun b64(s: String) = Base64.getEncoder().encodeToString(s.toByteArray())
    private fun out(link: String) = JSONObject(XrayConfig.build(link)).getJSONArray("outbounds").getJSONObject(0)

    @Test fun vlessReality() {
        val n = ShareLink.parse(reality)
        assertEquals("NL Сервер", n.name); assertEquals("nl.example.com", n.host); assertEquals(443, n.port)
        val o = out(reality)
        val user = o.getJSONObject("settings").getJSONArray("vnext").getJSONObject(0).getJSONArray("users").getJSONObject(0)
        assertEquals(id, user.getString("id")); assertEquals("xtls-rprx-vision", user.getString("flow"))
        val r = o.getJSONObject("streamSettings").getJSONObject("realitySettings")
        assertEquals("AbC-_1", r.getString("publicKey")); assertEquals("/", r.getString("spiderX")); assertEquals("ya.ru", r.getString("serverName"))
    }

    @Test fun realityWithoutKeyIsRejected() = assertNull(ShareLink.parseNode("vless://$id@a.com:443?security=reality#x"))

    @Test fun transports() {
        val ws = out("vless://$id@a.com:443?type=ws&security=tls&path=%2Fws%3Fed%3D2048&host=h.com&allowInsecure=1#x").getJSONObject("streamSettings")
        assertEquals("/ws?ed=2048", ws.getJSONObject("wsSettings").getString("path"))
        assertEquals("h.com", ws.getJSONObject("tlsSettings").getString("serverName"))
        assertFalse(ws.toString().contains("allowInsecure"))
        val x = out("vless://$id@a.com:443?type=xhttp&security=tls&mode=packet-up&extra=%7B%22a%22%3A1%7D#x").getJSONObject("streamSettings").getJSONObject("xhttpSettings")
        assertEquals("packet-up", x.getString("mode")); assertEquals(1, x.getJSONObject("extra").getInt("a"))
        val g = out("vless://$id@a.com:443?type=grpc&serviceName=s&mode=multi#x").getJSONObject("streamSettings").getJSONObject("grpcSettings")
        assertTrue(g.getBoolean("multiMode"))
        assertNull(ShareLink.parseNode("vless://$id@a.com:443?type=unknown#x"))
    }

    @Test fun ipv6AndTrojanPlus() {
        assertEquals("2001:db8::1", ShareLink.parse("vless://$id@[2001:db8::1]:8443?type=tcp#v6").host)
        val t = out("trojan://a+b%40c@t.com:443#T")
        assertEquals("a+b@c", t.getJSONObject("settings").getJSONArray("servers").getJSONObject(0).getString("password"))
        assertEquals("tls", t.getJSONObject("streamSettings").getString("security"))
    }

    @Test fun shadowsocksForms() {
        listOf("ss://${b64("aes-256-gcm:p@ss:1")}@s.com:8388#S", "ss://${b64("aes-256-gcm:p@ss:1@s.com:8388")}#S").forEach {
            val s = out(it).getJSONObject("settings").getJSONArray("servers").getJSONObject(0)
            assertEquals("aes-256-gcm", s.getString("method")); assertEquals("p@ss:1", s.getString("password")); assertEquals("s.com", s.getString("address"))
        }
    }

    @Test fun vmess() {
        val link = "vmess://" + b64("""{"v":"2","ps":"VM","add":"v.com","port":"443","id":"$id","net":"ws","host":"h","path":"/p","tls":"tls"}""")
        assertEquals("VM", ShareLink.parse(link).name)
        assertEquals("/p", out(link).getJSONObject("streamSettings").getJSONObject("wsSettings").getString("path"))
    }

    @Test fun wdttForms() {
        assertEquals(NodeKind.WDTT, ShareLink.parse(wdtt).kind)
        assertEquals("1.2.3.4", ShareLink.parse("wdtt://1.2.3.4:56000:56001:9000:pass:hash").host)
        assertNull(ShareLink.parseNode("wdtt://connect?v=1&host=a.com&dtls=1"))
    }

    @Test fun badInputNeverThrows() = listOf("", "vless://", "vmess://%%%", "ss://", "ss://!@a:1", "http://a", "trojan://@:0", "wdtt://", "://").forEach { assertNull(it, ShareLink.parseNode(it)) }

    @Test fun subscriptionFormats() {
        val text = "$reality\n$wdtt\nbroken\n#panks-mirrors: https://b.com/sub/1, http://plain.com/x"
        listOf(text, b64(text)).forEach {
            val p = SubscriptionParser.parse(it, mapOf("profile-title" to "base64:" + b64("Мой VPN"), "x-panks-mirrors" to "https://c.com/sub/1"))
            assertEquals(2, p.nodes.size); assertEquals(1, p.skipped); assertEquals("Мой VPN", p.title)
            assertEquals(listOf("https://b.com/sub/1", "https://c.com/sub/1"), p.mirrors)
        }
    }

    @Test fun deadServersDoNotBreakUpdate() {
        val calls = mutableListOf<String>()
        val http = HttpGet { url ->
            calls += url
            when {
                "a.com" in url -> throw java.io.IOException("down")
                "b.com" in url -> HttpReply(502, "", emptyMap())
                else -> HttpReply(200, b64(reality), mapOf("subscription-userinfo" to "upload=1; download=2; total=10; expire=100", "profile-update-interval" to "6"))
            }
        }
        val sub = Subscription("s", "t", listOf("https://a.com/1", "https://b.com/1", "https://c.com/1"))
        val updated = SubscriptionUpdater(http) { 5_000 }.update(sub)
        assertEquals("https://c.com/1", updated.lastGoodUrl); assertEquals(1, updated.nodes.size); assertEquals("", updated.error)
        assertEquals(3, updated.used); assertEquals(10, updated.total); assertEquals(100_000, updated.expiresAt); assertEquals(6, updated.updateHours)
        calls.clear(); SubscriptionUpdater(http).update(updated)
        assertEquals(listOf("https://c.com/1"), calls)
    }

    @Test fun savedServersSurviveWhenAllSourcesFail() {
        val old = Subscription("s", "t", listOf("https://a.com/1"), nodes = listOf(ShareLink.parse(reality)), updatedAt = 1)
        val r = SubscriptionUpdater({ throw java.io.IOException() }).update(old)
        assertEquals(1, r.nodes.size); assertEquals(1, r.updatedAt); assertTrue("a.com" in r.error)
        val empty = SubscriptionUpdater({ HttpReply(200, "<html>", emptyMap()) }).update(old)
        assertEquals(1, empty.nodes.size); assertTrue(empty.error.isNotBlank())
    }

    @Test fun stateRoundTrip() {
        val s = ClientState(listOf(Subscription("s", "t", listOf("https://a.com/1"), listOf(ShareLink.parse(reality)), updatedAt = 7)), listOf(ShareLink.parse(wdtt)), "zz", false)
        assertEquals(s, StateCodec.decode(StateCodec.encode(s)))
        assertNotNull(s.selected)
    }

    @Test fun failover() {
        val f = Failover(2)
        assertFalse(f.failure()); assertFalse(f.failure()); f.success()
        assertFalse(f.failure()); assertFalse(f.failure()); assertTrue(f.failure()); assertEquals(1, f.index)
        assertTrue(f.failure(fatal = true)); assertEquals(0, f.index)
        assertFalse(Failover(1).failure(fatal = true))
        val a = ShareLink.parse(reality); val b = ShareLink.parse(reality.replace("nl.", "fi."))
        val st = ClientState(listOf(Subscription("s", "t", listOf("https://a.com/1"), listOf(a, b, ShareLink.parse(wdtt)))))
        assertEquals(listOf(b, a), st.failoverOrder(b))
        assertEquals(listOf(b), st.copy(autoFailover = false).failoverOrder(b))
    }

    @Test fun appRouting() {
        val installed = setOf("me", "bank", "chat")
        assertEquals(emptySet<String>() to setOf("me"), AppRouting().resolve(installed, "me"))
        val except = AppRouting(AppMode.EXCEPT).toggle("bank").toggle("gone")
        assertEquals(emptySet<String>() to setOf("bank", "me"), except.resolve(installed, "me"))
        val only = except.copy(mode = AppMode.ONLY).toggle("chat").toggle("me")
        assertEquals(setOf("chat") to emptySet<String>(), only.resolve(installed, "me"))
        assertEquals(setOf("bank", "gone"), only.except)
        // An empty "only" list must never silently become "all apps".
        assertTrue(runCatching { AppRouting(AppMode.ONLY, only = setOf("gone", "me")).resolve(installed, "me") }.exceptionOrNull() is LinkException)
        val s = ClientState(routing = only)
        assertEquals(only, StateCodec.decode(StateCodec.encode(s)).routing)
        assertEquals(AppRouting(), StateCodec.decode("{\"v\":1}").routing)
    }

    @Test fun linksAreNotPrinted() = assertFalse(id in ShareLink.parse(reality).toString())
}
