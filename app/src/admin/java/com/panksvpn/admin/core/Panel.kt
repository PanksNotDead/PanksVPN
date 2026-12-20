package com.panksvpn.admin.core

import org.json.JSONArray
import org.json.JSONObject
import java.net.URLEncoder

class PanelException(message: String) : Exception(message)

/** Sends one request to a panel and returns the body. Any transport failure is an exception. */
fun interface PanelHttp { fun call(method: String, path: String, body: String?): String }

data class PanelStatus(
    val cpu: Int = 0, val memory: Int = 0, val disk: Int = 0, val uptime: Long = 0,
    val up: Long = 0, val down: Long = 0, val xrayRunning: Boolean = false, val version: String = "",
    val online: List<String> = emptyList(), val wdttInstalled: Boolean = false, val wdttRunning: Boolean = false, val wdttConnections: Int = 0,
    /** Bytes through the network card since the server started. */
    val sent: Long = 0, val received: Long = 0,
    /** Bytes of all VLESS connections since their last reset. */
    val vpnUp: Long = 0, val vpnDown: Long = 0,
)

data class PanelClient(
    val email: String, val uuid: String, val subId: String, val expiry: Long, val enable: Boolean,
    val group: String, val updatedAt: Long, val used: Long,
    val comment: String = "", val resetDay: Int = 0,
    /** Traffic allowed until the next reset, in bytes; 0 for no limit. The panel switches the person off past it. */
    val limit: Long = 0,
) {
    /** Switched off by the panel for using up the limit, not by the administrator. */
    val depleted: Boolean get() = !enable && limit > 0 && used >= limit
}

class ExternalLink(val kind: String, val value: String, val remark: String, val raw: JSONObject)

class RealityEndpoint(val port: Int, val publicKey: String, val shortId: String, val serverName: String, val fingerprint: String)

class PanelApi(private val http: PanelHttp) {
    private fun request(method: String, path: String, body: JSONObject? = null): Any? {
        val text = http.call(method, path, body?.toString())
        val json = runCatching { JSONObject(text) }.getOrNull() ?: throw PanelException("Сервер ответил не как панель 3x-ui")
        if (!json.optBoolean("success")) throw PanelException(json.optString("msg").ifBlank { "Панель отклонила запрос" }.take(300))
        return json.opt("obj").takeUnless { it == JSONObject.NULL }
    }
    private fun get(path: String) = request("GET", "/panel/api$path")
    private fun post(path: String, body: JSONObject = JSONObject()) = request("POST", "/panel/api$path", body)
    private fun enc(value: String) = URLEncoder.encode(value, "UTF-8").replace("+", "%20")

    fun status(): PanelStatus {
        val s = get("/server/status") as? JSONObject ?: throw PanelException("Нет данных о сервере")
        fun percent(key: String): Int = s.optJSONObject(key)?.let { m ->
            val total = m.optDouble("total"); if (total > 0) (m.optDouble("current") / total * 100).toInt().coerceIn(0, 100) else 0
        } ?: 0
        val wdtt = runCatching { get("/wdtt/status") as? JSONObject }.getOrNull()
        val inbounds = runCatching { objects(get("/inbounds/list") as? JSONArray) }.getOrDefault(emptyList())
        return PanelStatus(
            cpu = s.optDouble("cpu", 0.0).toInt().coerceIn(0, 100), memory = percent("mem"), disk = percent("disk"), uptime = s.optLong("uptime"),
            up = s.optJSONObject("netIO")?.optLong("up") ?: 0, down = s.optJSONObject("netIO")?.optLong("down") ?: 0,
            xrayRunning = s.optJSONObject("xray")?.optString("state") == "running", version = s.optString("panelVersion"),
            online = strings(post("/clients/onlines") as? JSONArray),
            wdttInstalled = wdtt?.optBoolean("installed") == true, wdttRunning = wdtt?.optBoolean("running") == true,
            wdttConnections = wdtt?.optInt("activeConnections") ?: 0,
            sent = s.optJSONObject("netTraffic")?.optLong("sent") ?: 0, received = s.optJSONObject("netTraffic")?.optLong("recv") ?: 0,
            vpnUp = inbounds.sumOf { it.optLong("up") }, vpnDown = inbounds.sumOf { it.optLong("down") },
        )
    }

    fun clients(): List<PanelClient> = objects(get("/clients/list") as? JSONArray).map { c ->
        val t = c.optJSONObject("traffic")
        PanelClient(c.optString("email"), c.optString("uuid"), c.optString("subId"), c.optLong("expiryTime"), c.optBoolean("enable", true),
            c.optString("group"), c.optLong("updatedAt"), (t?.optLong("up") ?: 0) + (t?.optLong("down") ?: 0),
            c.optString("comment"), if (c.optString("trafficReset") == "monthly") c.optInt("trafficResetDay", 0) else 0, c.optLong("totalGB"))
    }

    fun vlessInbounds(): List<Pair<Int, Boolean>> = objects(get("/inbounds/list") as? JSONArray)
        .filter { it.optString("protocol") == "vless" && it.optBoolean("enable") }
        .map { inbound ->
            val stream = runCatching { inbound.optJSONObject("streamSettings") ?: JSONObject(inbound.optString("streamSettings")) }.getOrDefault(JSONObject())
            inbound.getInt("id") to (stream.optString("network") in setOf("tcp", "raw") && stream.optString("security") in setOf("tls", "reality"))
        }

    /** How another server reaches this one over VLESS Reality on 443, the way the apps do. */
    fun reality(): RealityEndpoint = objects(get("/inbounds/list") as? JSONArray)
        .filter { it.optString("protocol") == "vless" && it.optBoolean("enable") }
        .firstNotNullOfOrNull { inbound ->
            val stream = runCatching { inbound.optJSONObject("streamSettings") ?: JSONObject(inbound.optString("streamSettings")) }.getOrNull()
            val r = stream?.optJSONObject("realitySettings")
            if (stream == null || r == null || stream.optString("security") != "reality" || stream.optString("network") !in setOf("tcp", "raw")) null
            else RealityEndpoint(inbound.getInt("port"), r.optJSONObject("settings")?.optString("publicKey").orEmpty(),
                strings(r.optJSONArray("shortIds")).firstOrNull().orEmpty(), strings(r.optJSONArray("serverNames")).firstOrNull().orEmpty(),
                r.optJSONObject("settings")?.optString("fingerprint").orEmpty().ifBlank { "chrome" })
        }?.takeIf { it.publicKey.isNotEmpty() && it.serverName.isNotEmpty() } ?: throw PanelException("На РФ-сервере нет подключения VLESS Reality")

    fun create(client: PanelClient) {
        val inbounds = vlessInbounds()
        if (inbounds.isEmpty()) throw PanelException("На сервере нет включённого подключения VLESS")
        post("/clients/add", JSONObject().put("inboundIds", JSONArray(inbounds.map { it.first })).put("client", JSONObject()
            .put("id", client.uuid).put("email", client.email).put("subId", client.subId).put("expiryTime", client.expiry).put("enable", client.enable)
            .put("group", client.group).put("flow", if (inbounds.all { it.second }) "xtls-rprx-vision" else "").put("totalGB", client.limit).put("limitIp", 0)
            .put("comment", client.comment).put("trafficReset", reset(client.resetDay)).put("trafficResetDay", client.resetDay.coerceAtLeast(1))))
    }

    fun update(client: PanelClient) {
        post("/clients/update/${enc(client.email)}", JSONObject().put("email", client.email).put("expiryTime", client.expiry)
            .put("enable", client.enable).put("group", client.group).put("comment", client.comment).put("totalGB", client.limit)
            .put("trafficReset", reset(client.resetDay)).put("trafficResetDay", client.resetDay.coerceAtLeast(1)))
    }

    private fun reset(day: Int) = if (day in 1..31) "monthly" else "never"

    /**
     * Connection names show only the server: its flag and name, never the person's name or days left.
     * Returns true when something changed.
     */
    fun setNaming(remark: String, resetDay: Int): Boolean {
        post("/panks/inbounds", JSONObject().put("remark", remark).put("resetDay", resetDay))
        val settings = settings()
        if (settings.optString("remarkTemplate") == NAME_TEMPLATE) return false
        settings.put("remarkTemplate", NAME_TEMPLATE)
        post("/setting/update", settings)
        // The subscription server reads the template when it starts.
        restartPanel()
        return true
    }

    fun wdttDelete(email: String) { post("/wdtt/del", JSONObject().put("email", email)) }

    fun delete(email: String) { post("/clients/del/${enc(email)}") }
    fun ownLinks(email: String): List<String> = strings(get("/clients/links/${enc(email)}") as? JSONArray)
    fun externalLinks(email: String): List<ExternalLink> = objects((get("/clients/get/${enc(email)}") as? JSONObject)?.optJSONArray("externalLinks"))
        .map { ExternalLink(it.optString("kind"), it.optString("value"), it.optString("remark"), it) }
    fun setExternalLinks(email: String, links: List<JSONObject>) { post("/clients/${enc(email)}/externalLinks", JSONObject().put("externalLinks", JSONArray(links))) }

    fun wdttCreate(email: String): String = post("/wdtt/create", JSONObject().put("email", email)) as? String ?: throw PanelException("WDTT не вернул ссылку")
    fun wdttSync() { post("/wdtt/sync") }
    fun setMirrors(list: List<String>) { post("/mirrors/set", JSONObject().put("mirrors", JSONArray(list))) }
    fun restartXray() { post("/server/restartXrayService") }
    fun restartPanel() { post("/setting/restartPanel") }
    fun settings(): JSONObject = post("/setting/all") as? JSONObject ?: throw PanelException("Панель не отдала настройки")

    /** Hands the routing profile to clients through the subscription. Returns false when it was already set. */
    fun setRouting(routing: String): Boolean {
        val link = RoutingPresets.link(routing)
        val settings = settings()
        if (settings.optString("subRoutingRules") == link && settings.optBoolean("subEnableRouting") == link.isNotEmpty()) return false
        settings.put("subEnableRouting", link.isNotEmpty()).put("subRoutingRules", link)
        post("/setting/update", settings)
        // The subscription server reads these settings when it starts.
        restartPanel()
        return true
    }

    /** First configuration after installation: subscriptions over HTTPS and one VLESS Reality connection on 443. */
    fun configure(domain: String, name: String, cert: String, subPort: Int, subPath: String, shortId: String, routing: String = "") {
        val settings = settings()
        val link = RoutingPresets.link(routing)
        settings.put("subEnableRouting", link.isNotEmpty()).put("subRoutingRules", link).put("remarkTemplate", NAME_TEMPLATE)
        settings.put("subEnable", true).put("subPort", subPort).put("subPath", subPath).put("subDomain", "").put("subListen", "")
            .put("subCertFile", "$cert/fullchain.pem").put("subKeyFile", "$cert/privkey.pem").put("subTitle", "PanksVPN").put("subUpdates", 6)
        post("/setting/update", settings)
        if (vlessInbounds().isEmpty()) {
            val keys = get("/server/getNewX25519Cert") as? JSONObject ?: throw PanelException("Панель не создала ключи")
            val stream = JSONObject().put("network", "tcp").put("security", "reality").put("externalProxy", JSONArray())
                .put("tcpSettings", JSONObject().put("acceptProxyProtocol", false).put("header", JSONObject().put("type", "none")))
                .put("realitySettings", JSONObject().put("show", false).put("xver", 0).put("target", "127.0.0.1:8443").put("serverNames", JSONArray(listOf(domain)))
                    .put("privateKey", keys.getString("privateKey")).put("minClientVer", "").put("maxClientVer", "").put("maxTimediff", 0)
                    .put("shortIds", JSONArray(listOf(shortId)))
                    .put("settings", JSONObject().put("publicKey", keys.getString("publicKey")).put("fingerprint", "chrome").put("serverName", "").put("spiderX", "/")))
            post("/inbounds/add", JSONObject().put("enable", true).put("remark", name).put("listen", "").put("port", 443).put("protocol", "vless")
                .put("expiryTime", 0).put("total", 0).put("tag", "panksvpn-443")
                .put("settings", JSONObject().put("clients", JSONArray()).put("decryption", "none").put("encryption", "none").put("fallbacks", JSONArray()).toString())
                .put("streamSettings", stream.toString())
                .put("sniffing", JSONObject().put("enabled", true).put("destOverride", JSONArray(listOf("http", "tls", "quic"))).toString()))
        }
        restartPanel()
    }

    companion object {
        /** Connection names: only the server's own name (its flag and country), set per inbound. */
        const val NAME_TEMPLATE = "{{INBOUND}}"
        fun strings(a: JSONArray?): List<String> = (0 until (a?.length() ?: 0)).mapNotNull { a!!.opt(it) as? String }
        fun objects(a: JSONArray?): List<JSONObject> = (0 until (a?.length() ?: 0)).mapNotNull { a!!.optJSONObject(it) }
    }
}
