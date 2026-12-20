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
        val calls = java.util.Collections.synchronizedList(mutableListOf<String>())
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
        assertEquals("the working source goes first", "https://c.com/1", calls.first())
    }

    @Test fun sourcesFollowTheServersOfTheSubscription() {
        // The phone once learnt x.com; the subscription now consists of c.com and b.com only.
        val http = HttpGet { url -> if ("c.com" in url) HttpReply(200, b64(reality), mapOf("x-panks-mirrors" to "https://b.com/1")) else throw java.io.IOException() }
        val sub = Subscription("s", "t", listOf("https://c.com/1", "https://x.com/1", "https://b.com/1"))
        assertEquals(listOf("https://c.com/1", "https://b.com/1"), SubscriptionUpdater(http).update(sub).urls)
        // A panel that does not name its mirrors leaves the list alone.
        val old = SubscriptionUpdater({ HttpReply(200, b64(reality), emptyMap()) }).update(sub)
        assertEquals(sub.urls, old.urls)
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

    private fun geo(vararg names: String): ByteArray {
        val out = java.io.ByteArrayOutputStream()
        names.forEach { name ->
            val code = name.toByteArray()
            val entry = byteArrayOf(0x0A, code.size.toByte()) + code + byteArrayOf(0x12, 0x03, 0x08, 0x02, 0x00)
            out.write(0x0A); out.write(entry.size); out.write(entry)
        }
        return out.toByteArray()
    }

    private val happ = """{"Name":"RU","GlobalProxy":"true","RouteOrder":"block-direct-proxy","DomainStrategy":"IPIfNonMatch",
        "DirectSites":["geosite:category-ru","domain:ru","geosite:missing","bad entry"],"DirectIp":["geoip:direct","10.1.0.0/16"],
        "BlockSites":["geosite:category-ads-all"],"ProxySites":[],"ProxyIp":[],"BlockIp":[],
        "Geositeurl":"https://example.com/site.dat","Geoipurl":"http://insecure.example.com/ip.dat"}"""

    @Test fun routingHeaderIsRead() {
        val link = "happ://routing/onadd/" + b64(happ)
        val p = RoutingProfile.parseHeader(link)!!
        assertEquals("RU", p.name); assertEquals(listOf("block", "direct", "proxy"), p.routeOrder)
        assertEquals("IPIfNonMatch", p.domainStrategy)
        assertEquals("https://example.com/site.dat", p.geositeUrl); assertEquals("only https lists are downloaded", "", p.geoipUrl)
        assertEquals(p, RoutingProfile.parseJson(p.toJson()))
        assertNull(RoutingProfile.parseHeader("happ://routing/off")); assertNull(RoutingProfile.parseHeader("garbage"))
        assertEquals(p.toJson(), SubscriptionUpdater.routingOf(mapOf("routing" to link, "routing-enable" to "true")))
        assertEquals("rules without Routing-Enable are dropped", "", SubscriptionUpdater.routingOf(mapOf("routing" to link)))
    }

    @Test fun routingRulesSkipWhatIsMissing() {
        val p = RoutingProfile.parseJson(happ)
        val site = GeoFile("site.dat", GeoData.categories(geo("CATEGORY-RU", "CATEGORY-ADS-ALL").inputStream()))
        assertEquals(setOf("CATEGORY-RU", "CATEGORY-ADS-ALL"), site.categories)
        val r = RoutingRules.build(p, site, null)
        assertEquals(3, r.rules.length())
        val block = r.rules.getJSONObject(0)
        assertEquals("block", block.getString("outboundTag")); assertEquals("ext:site.dat:category-ads-all", block.getJSONArray("domain").getString(0))
        val direct = r.rules.getJSONObject(1).getJSONArray("domain")
        assertEquals(listOf("ext:site.dat:category-ru", "domain:ru"), (0 until direct.length()).map { direct.getString(it) })
        assertEquals("10.1.0.0/16", r.rules.getJSONObject(2).getJSONArray("ip").getString(0))
        assertEquals("missing category, unknown entry and the absent geoip list", 3, r.dropped)
        val config = JSONObject(XrayConfig.build(reality, RoutingRules.Result.fromJson(r.toJson())))
        val rules = config.getJSONObject("routing").getJSONArray("rules")
        assertEquals("LAN first, then the server rules", 4, rules.length()); assertEquals("IPIfNonMatch", config.getJSONObject("routing").getString("domainStrategy"))
        val direct2 = RoutingRules.build(p.copy(globalProxy = false), site, null).rules
        assertEquals("direct", direct2.getJSONObject(direct2.length() - 1).getString("outboundTag"))
    }

    @Test fun brokenGeoFileIsRefused() {
        assertTrue(runCatching { GeoData.categories(byteArrayOf(0x12, 0x7F, 0x01).inputStream()) }.isFailure)
        assertEquals(emptySet<String>(), GeoData.categories(ByteArray(0).inputStream()))
    }

    @Test fun expiryReminders() {
        val h = Reminders.HOUR; val now = 1_000_000_000_000L
        val sub = Subscription("s", "Мой VPN", listOf("https://a.example.com/s/1"), expiresAt = now + 80 * h)
        assertEquals(emptyList<Reminders.Reminder>(), Reminders.due(listOf(sub), now, emptySet()))
        assertEquals(now + 8 * h, Reminders.next(listOf(sub), now))
        val first = Reminders.due(listOf(sub), now + 9 * h, emptySet()).single()
        assertEquals(72 * h, first.lead); assertTrue("3 дня" in Reminders.text(first))
        val shown = Reminders.covered(first).toSet()
        assertEquals(emptyList<Reminders.Reminder>(), Reminders.due(listOf(sub), now + 10 * h, shown))
        val late = Reminders.due(listOf(sub), now + 70 * h, shown).single()
        assertEquals("a phone that was off gets only the nearest warning", 12 * h, late.lead)
        assertEquals(emptyList<Reminders.Reminder>(), Reminders.due(listOf(sub), now + 70 * h, shown + Reminders.covered(late)))
        assertEquals("renewal starts the warnings over", 1, Reminders.due(listOf(sub.copy(expiresAt = now + 80 * h + 30 * 24 * h)), now + 80 * h + 28 * 24 * h, shown + Reminders.covered(late)).size)
        assertNull("no warnings after the end", Reminders.next(listOf(sub), now + 81 * h))
        assertNull("unlimited subscriptions are quiet", Reminders.next(listOf(sub.copy(expiresAt = 0)), now))
    }

    @Test fun serverRoutingIsStored() {
        val sub = Subscription("s", "t", listOf("https://a.example.com/s/1"), nodes = listOf(ShareLink.parseNode(reality)!!), routing = RoutingProfile.parseJson(happ).toJson())
        val state = ClientState(subscriptions = listOf(sub), serverRouting = false)
        val back = StateCodec.decode(StateCodec.encode(state))
        assertEquals(sub.routing, back.subscriptions.single().routing); assertFalse(back.serverRouting)
        assertNull("the user turned the rules off", back.routingFor(sub.nodes.single()))
        assertEquals("RU", back.copy(serverRouting = true).routingFor(sub.nodes.single())?.name)
    }

    /** CI runs this with the real lists and then starts Xray with the result, see the workflow. */
    @Test fun writeConfigForXray() {
        val dir = System.getenv("PANKS_GEO_DIR") ?: return
        val profile = RoutingProfile.parseJson("""{"Name":"RU","GlobalProxy":"true","RouteOrder":"block-direct-proxy","DomainStrategy":"AsIs",
            "DirectSites":["geosite:private","geosite:category-ru","domain:ru","domain:su","domain:xn--p1ai"],"DirectIp":["geoip:private","geoip:direct"],
            "BlockSites":["geosite:category-ads-all"],"Geositeurl":"https://github.com/v2fly/domain-list-community/releases/latest/download/dlc.dat",
            "Geoipurl":"https://github.com/hydraponique/roscomvpn-geoip/releases/latest/download/geoip.dat"}""")
        fun geo(url: String) = java.io.File(dir, GeoData.fileName(url)).let { GeoFile(it.name, GeoData.categories(it)) }
        val rules = RoutingRules.build(profile, geo(profile.geositeUrl), geo(profile.geoipUrl))
        assertEquals("every entry of the preset exists in the real lists", 0, rules.dropped)
        // A server address nobody answers on, so traffic that should go to the server visibly does not leave directly.
        val config = JSONObject(XrayConfig.build("vless://$id@192.0.2.1:443?type=tcp&security=tls&sni=nowhere.example.com&encryption=none#Nowhere", rules))
        config.put("inbounds", org.json.JSONArray().put(JSONObject().put("tag", "socks").put("protocol", "socks").put("listen", "127.0.0.1").put("port", 10999)
            .put("settings", JSONObject().put("udp", false))
            .put("sniffing", JSONObject().put("enabled", true).put("routeOnly", true).put("destOverride", org.json.JSONArray(listOf("http", "tls"))))))
        config.put("log", JSONObject().put("loglevel", "warning").put("access", "$dir/access.log"))
        java.io.File(dir, "config.json").writeText(config.toString(2))
    }

    @Test fun flags() {
        assertEquals("🇫🇮" to "Finland", Flags.split("🇫🇮 Finland"))
        assertEquals("🇵🇱" to "Poland - ⏳∞D", Flags.split("Poland - ⏳∞D").let { it.first to it.second })
        assertEquals("🇳🇱", Flags.split("Нидерланды (БС)").first)
        assertNull("no country in the name", Flags.split("Test-Negr").first)
        assertNull("a word that only starts like a country", Flags.split("Скорее сервер").first)
        assertEquals("🇩🇪" to "Германия (БС)", Flags.split("🇩🇪 Германия (БС)"))
    }

    @Test fun subscriptionIdAndAnnounce() {
        val sub = Subscription("s", "t", listOf("https://a.example.com:2096/sub/b98vpxlth2ojg3y8"))
        assertEquals("b98vpxlth2ojg3y8", sub.clientId)
        assertEquals("Продление до 24 числа", SubscriptionParser.text("base64:" + b64("Продление до 24 числа")))
        assertEquals("plain", SubscriptionParser.text(" plain "))
        val back = StateCodec.decode(StateCodec.encode(ClientState(subscriptions = listOf(sub.copy(announce = "hi", updateHours = 3, hoursByUser = true)))))
        assertEquals("hi", back.subscriptions[0].announce); assertTrue(back.subscriptions[0].hoursByUser); assertEquals(3, back.subscriptions[0].updateHours)
    }

    @Test fun updateChoice() {
        assertTrue(com.panksvpn.ui.Updates.newer("1.10.0", "1.9.2")); assertFalse(com.panksvpn.ui.Updates.newer("v1.2.0", "1.2.0"))
        assertFalse(com.panksvpn.ui.Updates.newer("1.2.0-beta", "1.3.0"))
        val names = listOf("PanksVPN-client-arm64-v8a.apk", "PanksVPN-client-universal.apk", "PanksVPN-admin-arm64-v8a.apk")
        assertEquals("PanksVPN-client-arm64-v8a.apk", com.panksvpn.ui.Updates.pickApk(names, "client", listOf("arm64-v8a", "armeabi-v7a")))
        assertEquals("PanksVPN-client-universal.apk", com.panksvpn.ui.Updates.pickApk(names, "client", listOf("x86_64")))
        assertNull(com.panksvpn.ui.Updates.pickApk(names, "admin", listOf("x86")))
        val sha = "a".repeat(64)
        val json = """[{"tag_name":"v1.3.0","body":"notes","html_url":"https://github.com/PanksNotDead/PanksVPN/releases/tag/v1.3.0","assets":[
            {"name":"PanksVPN-client-arm64-v8a.apk","browser_download_url":"https://github.com/PanksNotDead/PanksVPN/releases/download/v1.3.0/PanksVPN-client-arm64-v8a.apk"},
            {"name":"SHA256SUMS","browser_download_url":"https://github.com/PanksNotDead/PanksVPN/releases/download/v1.3.0/SHA256SUMS"}]},
            {"tag_name":"v1.2.0","assets":[]},
            {"tag_name":"v9.0.0","draft":true,"assets":[]}]"""
        val r = com.panksvpn.ui.Updates.parse(json, "client", listOf("arm64-v8a")) { "$sha  PanksVPN-client-arm64-v8a.apk\n" }!!
        assertEquals("1.3.0", r.version); assertEquals(sha, r.sha256)
        assertNull("a file from somewhere else is refused", com.panksvpn.ui.Updates.parse(json.replace("github.com/PanksNotDead", "evil.example.com/x"), "client", listOf("arm64-v8a")) { "" })
    }

    @Test fun directTrafficUsesIpv4Names() {
        val plain = JSONObject(XrayConfig.build(reality))
        assertFalse("no rules, nothing changes", plain.has("dns"))
        assertTrue(plain.getJSONArray("inbounds").getJSONObject(0).getJSONObject("sniffing").getBoolean("routeOnly"))
        val rules = RoutingRules.build(RoutingProfile(directIp = listOf("10.1.0.0/16"), directSites = listOf("domain:ru")), null, null)
        val c = JSONObject(XrayConfig.build(reality, rules))
        assertEquals("UseIPv4", c.getJSONObject("dns").getString("queryStrategy"))
        assertFalse(c.getJSONArray("inbounds").getJSONObject(0).getJSONObject("sniffing").getBoolean("routeOnly"))
        val direct = (0 until c.getJSONArray("outbounds").length()).map { c.getJSONArray("outbounds").getJSONObject(it) }.first { it.getString("tag") == "direct" }
        assertEquals("UseIPv4", direct.getJSONObject("settings").getString("domainStrategy"))
        assertEquals("address rules still apply to named sites", "IPIfNonMatch", c.getJSONObject("routing").getString("domainStrategy"))
    }

    @Test fun trafficOfAllServersIsAdded() {
        val http = HttpGet { url ->
            val n = when { "a.com" in url -> "upload=100; download=200"; "b.com" in url -> "upload=1000; download=2000"; else -> throw java.io.IOException() }
            HttpReply(200, b64(reality), mapOf("subscription-userinfo" to "$n; total=0; expire=0"))
        }
        val sub = Subscription("s", "t", listOf("https://a.com/s/1", "https://b.com/s/1", "https://c.com/s/1"))
        assertEquals("a dead server adds nothing", 3300, SubscriptionUpdater(http).update(sub).used)
    }
}
