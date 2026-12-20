package com.panksvpn.admin.core

import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.net.URLDecoder
import java.time.ZoneId
import java.util.Base64

/** A small stand-in for a panel with the same routes and answers. */
private class FakePanel(val domain: String, val wdtt: Boolean = true) : PanelHttp {
    val clients = LinkedHashMap<String, JSONObject>(); val links = HashMap<String, JSONArray>()
    var mirrors = JSONArray(); var down = false; var clock = 1L; val wdttDeleted = mutableListOf<String>()
    override fun call(method: String, path: String, body: String?): String {
        if (down) throw java.io.IOException("down")
        val p = URLDecoder.decode(path.removePrefix("/panel/api"), "UTF-8"); val b = body?.let(::JSONObject)
        val obj: Any? = when {
            p == "/clients/list" -> JSONArray(clients.values.map { JSONObject(it.toString()) })
            p == "/clients/onlines" -> JSONArray()
            p == "/server/status" -> JSONObject().put("cpu", 12.7).put("mem", JSONObject().put("current", 50).put("total", 100)).put("xray", JSONObject().put("state", "running"))
            p == "/wdtt/status" -> JSONObject().put("installed", wdtt).put("running", wdtt)
            p == "/wdtt/create" -> "wdtt://connect?v=1&host=$domain&dtls=56000&wg=56001&local=9000&password=${b!!.getString("email")}&hashes="
            p == "/wdtt/sync" -> ""
            p == "/wdtt/del" -> { wdttDeleted += b!!.getString("email"); null }
            p == "/inbounds/list" -> JSONArray().put(JSONObject().put("id", 1).put("protocol", "vless").put("enable", true).put("streamSettings", "{\"network\":\"tcp\",\"security\":\"reality\"}"))
            p == "/clients/add" -> { val c = b!!.getJSONObject("client"); clients[c.getString("email")] = c.put("uuid", c.getString("id")).put("updatedAt", clock); null }
            p.startsWith("/clients/update/") -> { val c = clients.getValue(p.substringAfterLast('/')); b!!.keys().forEach { c.put(it, b.get(it)) }; c.put("updatedAt", clock); null }
            p.startsWith("/clients/del/") -> { clients.remove(p.substringAfterLast('/')); null }
            p.startsWith("/clients/links/") -> JSONArray().put("vless://${clients.getValue(p.substringAfterLast('/')).getString("uuid")}@$domain:443?security=reality#x")
            p.startsWith("/clients/get/") -> JSONObject().put("externalLinks", links[p.substringAfterLast('/')] ?: JSONArray())
            p.endsWith("/externalLinks") -> { links[p.split('/')[2]] = b!!.getJSONArray("externalLinks"); null }
            p == "/mirrors/set" -> { mirrors = b!!.getJSONArray("mirrors"); null }
            else -> return JSONObject().put("success", false).put("msg", "no route $p").toString()
        }
        return JSONObject().put("success", true).put("obj", obj ?: JSONObject.NULL).toString()
    }
    fun hosts(email: String) = PanelApi.objects(links[email]).map { Fleet.linkHost(it.getString("value")) to it.getString("value").substringBefore(':') }.toSet()
}

class FleetTest {
    private val a = FakePanel("a.com"); private val b = FakePanel("b.com"); private val c = FakePanel("c.com", wdtt = false)
    private val panels = listOf(a, b, c)
    private val servers = panels.mapIndexed { i, p -> Server("$i", "S$i", "https://${p.domain}:2053/x", "t", "https://${p.domain}:2096/s/") }
    private fun fleet(list: List<Server> = servers, deleted: Set<String> = emptySet()) = Fleet(list, deleted) { PanelApi(panels[it.id.toInt()]) }
    private fun load(list: List<Server> = servers) = list.associateWith { runCatching { PanelApi(panels[it.id.toInt()]).clients() }.getOrDefault(emptyList()) }

    @Test fun everyServerKnowsEveryoneAndListsAllServers() {
        val users = listOf(fleet().newUser("Иван", 0, "семья"), fleet().newUser("bob_1", 5000, ""))
        val report = fleet().sync(users)
        assertEquals(emptyList<String>(), report.problems)
        panels.forEach { assertEquals(setOf("Иван", "bob_1"), it.clients.keys); assertEquals(users[0].uuid, it.clients.getValue("Иван").getString("uuid")) }
        assertEquals(setOf("b.com" to "vless", "c.com" to "vless", "a.com" to "wdtt", "b.com" to "wdtt"), a.hosts("Иван"))
        assertEquals(listOf("https://b.com:2096/s/", "https://c.com:2096/s/"), PanelApi.strings(a.mirrors))
        assertEquals(0, fleet().sync(fleet().users(load())).changed)
        assertEquals("one link for any app", servers[0].subBase + users[0].subId, Fleet.shareText(fleet().users(load()).first { it.email == "Иван" }, servers))
    }

    @Test fun aDeadServerDoesNotBlockOthersAndIsCaughtUpLater() {
        val u = fleet().newUser("ann", 0, ""); fleet().sync(listOf(u))
        b.down = true
        val second = fleet().newUser("new", 0, "")
        val report = fleet().sync(listOf(u, second))
        assertEquals(1, report.problems.count { it.startsWith("S1") }); assertTrue("new" in a.clients && "new" in c.clients)
        assertTrue("the silent server stays in subscriptions", ("b.com" to "vless") in a.hosts("ann"))
        b.down = false
        fleet().sync(fleet().users(load()))
        assertEquals(second.uuid, b.clients.getValue("new").getString("uuid")); assertTrue(("b.com" to "vless") in a.hosts("new"))
    }

    @Test fun deletedPeopleDoNotComeBackFromAServerThatWasDown() {
        fleet().sync(listOf(fleet().newUser("ann", 0, "")))
        b.down = true; fleet(deleted = setOf("ann")).sync(emptyList()); assertTrue("ann" in b.clients)
        b.down = false
        val f = fleet(deleted = setOf("ann")); assertEquals(emptyList<User>(), f.users(load())); f.sync(f.users(load()))
        panels.forEach { assertTrue(it.clients.isEmpty()) }
    }

    @Test fun newestEditWinsAndForeignLinksStay() {
        fleet().sync(listOf(fleet().newUser("ann", 1000, "")))
        a.links["ann"]!!.put(JSONObject().put("kind", "link").put("value", "trojan://p@other.org:443").put("remark", "mine"))
        b.clients.getValue("ann").put("expiryTime", 9000).put("updatedAt", 50)
        fleet().sync(fleet().users(load()))
        assertEquals(9000, a.clients.getValue("ann").getLong("expiryTime")); assertTrue(("other.org" to "trojan") in a.hosts("ann"))
    }

    @Test fun someoneMayBeLeftOutOfANewServer() {
        val users = listOf(fleet().newUser("ann", 0, ""), fleet().newUser("bob", 0, "")); fleet(servers.take(2)).sync(users)
        fleet().sync(users) { u, s -> s.id == "2" && u.email == "bob" }
        assertEquals(setOf("ann"), c.clients.keys)
        assertFalse("bob must not be offered a server that does not know him", a.hosts("bob").any { it.first == "c.com" })
    }

    @Test fun monthExtension() {
        val z = ZoneId.of("UTC"); fun t(s: String) = java.time.Instant.parse(s).toEpochMilli()
        val now = t("2026-12-17T10:00:00Z")
        assertEquals(t("2027-02-28T09:00:00Z"), Fleet.plusMonth(t("2027-01-31T09:00:00Z"), now, z))
        assertEquals("the renewal day stays the 1st", t("2027-01-01T00:00:00Z"), Fleet.plusMonth(t("2026-01-01T00:00:00Z"), now, z))
        assertEquals("renewed late, still the 24th", t("2026-12-24T20:59:59Z"), Fleet.plusMonth(t("2026-11-24T20:59:59Z"), now, z))
        assertEquals(t("2027-01-24T20:59:59Z"), Fleet.plusMonth(t("2026-12-24T20:59:59Z"), now, z))
        assertEquals(t("2027-01-24T23:59:59Z"), Fleet.endOfDay(java.time.LocalDate.of(2027, 1, 24).toEpochDay(), z))
        val r = Fleet.extend(listOf(User("a", "", "", 0, true, ""), User("b", "", "", 1, false, "")), now, z)
        assertEquals(0, r[0].expiry); assertTrue(r[1].enable && r[1].expiry > now)
    }

    @Test fun namesAndAddresses() {
        listOf("", "a b", "../x", "a/b", "-a", "x".repeat(33)).forEach { assertTrue(it, runCatching { Fleet.requireName(it) }.isFailure) }
        assertEquals("https://p.com:2053/abc", Fleet.cleanPanelUrl(" https://p.com:2053/abc/panel/clients "))
        listOf("http://p.com", "p.com", "https://u:p@p.com").forEach { assertTrue(it, runCatching { Fleet.cleanPanelUrl(it) }.isFailure) }
        assertEquals("2001:db8::1", Fleet.linkHost("vless://id@[2001:db8::1]:443?x=1#n"))
        assertEquals("v.com", Fleet.linkHost("vmess://" + Base64.getEncoder().encodeToString("{\"add\":\"V.com\"}".toByteArray()).trimEnd('=')))
    }

    @Test fun installForm() {
        val ok = InstallForm("NL", "1.2.3.4", password = "x'; rm -rf /", domain = "vpn.example.com", acceptTerms = true)
        assertNull(ok.problem()); assertNotNull(ok.copy(panelPort = "443").problem()); assertNotNull(ok.copy(subPort = "2053").problem())
        assertNotNull(ok.copy(domain = "a.com'; reboot #").problem()); assertNotNull(ok.copy(acceptTerms = false).problem())
        assertFalse("the SSH password never reaches the server's files", "rm -rf" in ok.config("u", "s"))
        assertTrue("PANEL_URL='a'\\''b'" in ok.config("a'b", "s"))
        val steps = mutableListOf<Int>(); val out = InstallOutput { p, _ -> steps += p }
        listOf("PANKS|5|a", "noise", "PANKS_ERROR|плохо", "PANKS_RESULT|" + Base64.getEncoder().encodeToString("{\"token\":\"T\"}".toByteArray())).forEach(out::line)
        assertEquals(listOf(5), steps); assertEquals("плохо", out.error); assertEquals("T", out.result!!.token)
    }

    @Test fun stateRoundTrip() { val s = AdminState(servers, setOf("x")); assertEquals(s, AdminCodec.decode(AdminCodec.encode(s))); assertFalse("t\"" in servers[0].toString()) }

    @Test fun routingPresets() {
        assertEquals("the Russia preset is the default", RoutingPresets.RUSSIA, AdminCodec.decode("{\"servers\":[]}").routing)
        val off = AdminState(servers, routing = ""); assertEquals("", AdminCodec.decode(AdminCodec.encode(off)).routing)
        val link = RoutingPresets.link(RoutingPresets.RUSSIA)
        assertTrue(link.startsWith("happ://routing/onadd/")); assertFalse('\n' in link)
        assertEquals(RoutingPresets.RUSSIA, String(Base64.getDecoder().decode(link.removePrefix("happ://routing/onadd/"))))
        assertEquals("", RoutingPresets.link(""))
        assertEquals("Россия напрямую + блок рекламы", RoutingPresets.title(RoutingPresets.RUSSIA))
        assertTrue(runCatching { RoutingPresets.normalize("not json") }.isFailure)
        assertTrue(runCatching { RoutingPresets.normalize("{\"Name\":\"x\"}") }.isFailure)
        assertTrue(runCatching { RoutingPresets.normalize("{\"DirectSites\":\"ru\"}") }.isFailure)
        assertEquals("{\"DirectSites\":[\"domain:ru\"]}", RoutingPresets.normalize(" {\"DirectSites\": [\"domain:ru\"]} "))
    }

    @Test fun accessIsKeptInTheComment() {
        val x = Access(Protocols.WDTT, setOf("b.com", "a.com"))
        assertEquals("panks:p=wdtt;s=a.com,b.com", x.encode()); assertEquals(x, Access.decode(x.encode()))
        assertEquals("", Access().encode()); assertEquals(Access(), Access.decode("любой комментарий"))
        assertEquals(Access(Protocols.VLESS), Access.decode("заметка panks:p=vless"))
    }

    @Test fun protocolsServersAndResetDay() {
        val onlyWdtt = fleet().newUser("w", 0, "", Access(Protocols.WDTT))
        val onlyVless = fleet().newUser("v", 0, "", Access(Protocols.VLESS), resetDay = 24)
        val twoServers = fleet().newUser("t", 0, "", Access(domains = setOf("a.com", "b.com")))
        assertEquals(emptyList<String>(), fleet().sync(listOf(onlyWdtt, onlyVless, twoServers)).problems)
        assertEquals("only WDTT rows", setOf("a.com" to "wdtt", "b.com" to "wdtt"), a.hosts("w"))
        assertEquals("panks:p=wdtt", a.clients.getValue("w").getString("comment"))
        assertEquals("no WDTT for a VLESS-only person", setOf("b.com" to "vless", "c.com" to "vless"), a.hosts("v"))
        assertTrue("v" in a.wdttDeleted)
        assertEquals("monthly", a.clients.getValue("v").getString("trafficReset")); assertEquals(24, a.clients.getValue("v").getInt("trafficResetDay"))
        assertFalse("t" in c.clients); assertFalse(a.hosts("t").any { it.first == "c.com" })
        val back = fleet().users(load()).associateBy { it.email }
        assertEquals(onlyWdtt.access, back.getValue("w").access); assertEquals(24, back.getValue("v").resetDay); assertEquals(twoServers.access, back.getValue("t").access)
        assertEquals(0, fleet().sync(back.values.toList()).changed)
        // Taking a server away removes the person there.
        fleet().sync(back.values.map { if (it.email == "t") it.copy(access = Access(domains = setOf("a.com"))) else it })
        assertFalse("t" in b.clients); assertTrue("t" in a.clients)
    }

    @Test fun namesShowFlagAndCountryOnly() {
        val named = servers.mapIndexed { i, s -> if (i == 1) s.copy(name = "Финляндия", country = "FI") else s }
        fleet(named).sync(listOf(fleet().newUser("ann", 0, "")))
        val remarks = PanelApi.objects(a.links["ann"]).map { it.getString("remark") }.toSet()
        assertTrue(remarks.toString(), "🇫🇮 Финляндия" in remarks && "🇫🇮 Финляндия (БС)" in remarks && "S0 (БС)" in remarks)
        assertTrue(remarks.none { "ann" in it })
        // Renaming reaches the subscriptions that already list the server.
        val renamed = named.map { if (it.id == "1") it.copy(name = "Хельсинки") else it }
        fleet(renamed).sync(fleet(renamed).users(load(renamed)))
        assertTrue(PanelApi.objects(a.links["ann"]).any { it.getString("remark") == "🇫🇮 Хельсинки" })
        assertEquals("", Countries.flag("x")); assertEquals("🇳🇱", Countries.flag("nl"))
    }

    @Test fun groupLinksForAChat() {
        val users = listOf(User("Боб", "u2", "s2", 0, true, "g", servers = setOf("0")), User("ann", "u1", "s1", 0, true, "g", servers = setOf("0", "1")))
        val text = Fleet.groupText(users, servers)
        assertEquals("ann:\n" + servers[0].subBase + "s1\n\nБоб:\n" + servers[0].subBase + "s2", text)
        // A person without the first server gets a link on one of theirs.
        assertEquals(servers[1].subBase + "s3", Fleet.shareText(User("c", "u3", "s3", 0, true, "g", servers = setOf("1")), servers))
    }

    @Test fun serverPaymentReminders() {
        val h = com.panksvpn.ui.Deadlines.HOUR; val now = 1_000_000_000_000L
        val item = com.panksvpn.ui.Deadlines.Item("1", "Finland", now + 80 * h)
        assertEquals(now + 8 * h, com.panksvpn.ui.Deadlines.next(listOf(item), now))
        val w = com.panksvpn.ui.Deadlines.due(listOf(item), now + 70 * h, emptySet()).single()
        assertEquals("only the nearest warning", 12 * h, w.lead); assertEquals("12 часов", com.panksvpn.ui.Deadlines.left(w.lead))
        assertTrue(com.panksvpn.ui.Deadlines.due(listOf(item), now + 71 * h, com.panksvpn.ui.Deadlines.covered(w).toSet()).isEmpty())
        val back = AdminCodec.decode(AdminCodec.encode(AdminState(servers.map { it.copy(paidUntil = 123) })))
        assertEquals(123, back.servers[0].paidUntil)
    }
}

class LimitAndExitTest {
    private val a = FakePanel("a.com"); private val b = FakePanel("b.com")
    private val panels = listOf(a, b)
    private val servers = panels.mapIndexed { i, p -> Server("$i", "S$i", "https://${p.domain}:2053/x", "t", "https://${p.domain}:2096/s/") }
    private fun fleet(list: List<Server> = servers) = Fleet(list) { PanelApi(panels[it.id.toInt()]) }
    private fun load() = servers.associateWith { PanelApi(panels[it.id.toInt()]).clients() }

    @Test fun theLimitReachesEveryPanelAndADepletedPersonStaysOffUntilTheReset() {
        val u = fleet().newUser("ann", 0, "").copy(limitGb = 50, resetDay = 24)
        fleet().sync(listOf(u))
        panels.forEach { assertEquals(50 * GIB, it.clients.getValue("ann").getLong("totalGB")) }
        // Panel a switched ann off for using up the limit; that is newer than anything else.
        a.clock = 99
        a.clients.getValue("ann").put("enable", false).put("updatedAt", 99L).put("traffic", JSONObject().put("up", 10L).put("down", 51 * GIB))
        val users = fleet().users(load())
        assertTrue("the administrator did not switch ann off", users.single().enable)
        assertEquals(setOf("0"), users.single().overLimit())
        assertEquals(50, users.single().limitGb)
        assertEquals("nothing to repair", 0, fleet().sync(users).changed)
        assertFalse("still off on the depleted panel", a.clients.getValue("ann").getBoolean("enable"))
        assertTrue("still on elsewhere", b.clients.getValue("ann").getBoolean("enable"))
        // A bigger limit lets her back in.
        fleet().sync(listOf(users.single().copy(limitGb = 100)))
        assertTrue(a.clients.getValue("ann").getBoolean("enable")); assertEquals(100 * GIB, a.clients.getValue("ann").getLong("totalGB"))
    }

    @Test fun theAdministratorsSwitchStillWins() {
        val u = fleet().newUser("bob", 0, "").copy(limitGb = 1)
        fleet().sync(listOf(u))
        fleet().sync(listOf(u.copy(enable = false)))
        panels.forEach { assertFalse(it.clients.getValue("bob").getBoolean("enable")) }
        assertFalse(fleet().users(load()).single().enable)
    }

    @Test fun anExitIsSavedAndKeptOutOfTheFleet() {
        val exit = servers[1].copy(exit = true)
        val state = AdminState(listOf(servers[0].copy(ruExit = exit.id), exit))
        val back = AdminCodec.decode(AdminCodec.encode(state))
        assertEquals(listOf(exit.id, ""), back.servers.map { it.ruExit }); assertEquals(listOf(false, true), back.servers.map { it.exit })
        assertEquals(listOf(servers[0].id), back.vpn.map { it.id }); assertEquals(listOf(exit.id), back.exits.map { it.id })
        // An old save from 1.6.0 with a WireGuard exit still loads.
        val old = AdminCodec.encode(AdminState(servers)).replace("\"servers\":", "\"exit\":{\"host\":\"5.5.5.5\"},\"servers\":")
        assertEquals(2, AdminCodec.decode(old).servers.size)
    }
}

class BackupTest {
    @Test fun roundTripAndWrongPassword() {
        val text = "{\"servers\":[{\"token\":\"секрет\"}]}"
        val data = Backup.encrypt(text, "correct horse", iterations = 20_000)
        assertFalse(String(data, Charsets.ISO_8859_1).contains("секрет"))
        assertEquals(text, Backup.decrypt(data, "correct horse"))
        assertTrue(runCatching { Backup.decrypt(data, "wrong password") }.exceptionOrNull() is Backup.WrongPassword)
        val broken = data.copyOf().also { it[it.size - 1] = (it[it.size - 1] + 1).toByte() }
        assertTrue(runCatching { Backup.decrypt(broken, "correct horse") }.exceptionOrNull() is Backup.WrongPassword)
        assertTrue(runCatching { Backup.decrypt("hello".toByteArray(), "correct horse") }.exceptionOrNull() is Backup.WrongPassword)
        assertTrue(runCatching { Backup.encrypt(text, "short") }.isFailure)
        assertFalse("a new salt every time", Backup.encrypt(text, "correct horse", 20_000).contentEquals(data))
    }
}

class TrafficHistoryTest {
    @Test fun countersThatStartOverDoNotLoseOrInventTraffic() {
        val h = TrafficHistory(); val d1 = java.time.LocalDate.of(2026, 12, 1); val d2 = d1.plusDays(1)
        h.record(d1, "s:1", 1_000)      // starting point only
        h.record(d1, "s:1", 1_500)
        h.record(d2, "s:1", 2_500)
        h.record(d2, "s:1", 300)        // reboot: the counter started over
        assertEquals(listOf(500L, 1_300L), h.series("s:1", d2, 2).map { it.second })
        h.record(d2, TrafficHistory.user("ann", "1"), 10); h.record(d2, TrafficHistory.user("ann", "1"), 30)
        h.record(d2, TrafficHistory.user("ann", "2"), 5); h.record(d2, TrafficHistory.user("ann", "2"), 105)
        h.record(d2, TrafficHistory.user("anna", "1"), 0); h.record(d2, TrafficHistory.user("anna", "1"), 7)
        assertEquals(120L, h.seriesOf(TrafficHistory.userPrefix("ann"), d2, 1).single().second)
        val back = TrafficHistory.decode(h.encode())
        assertEquals(h.series("s:1", d2, 3), back.series("s:1", d2, 3))
        back.record(d2, "s:1", 400); assertEquals(1_400L, back.series("s:1", d2, 1).single().second)
        back.trim(d2.plusDays(100)); assertEquals(0L, back.series("s:1", d2, 1).single().second)
        assertEquals(0L, TrafficHistory.decode("not json").series("s:1", d2, 1).single().second)
    }
}
