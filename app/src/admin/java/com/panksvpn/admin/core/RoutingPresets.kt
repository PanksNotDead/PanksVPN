package com.panksvpn.admin.core

import org.json.JSONArray
import org.json.JSONObject
import java.util.Base64

/**
 * Routing profiles the servers hand to clients (the Happ format, read by PanksVPN and Happ).
 * Stored as JSON; an empty string means "no rules, everything through the VPN".
 */
object RoutingPresets {
    /** Russian sites and addresses go direct, ads are blocked, the rest goes through the VPN. */
    val RUSSIA: String = JSONObject()
        .put("Name", "Россия напрямую + блок рекламы")
        .put("GlobalProxy", "true")
        .put("RouteOrder", "block-direct-proxy")
        .put("DomainStrategy", "AsIs")
        .put("DirectSites", JSONArray(listOf("geosite:private", "geosite:category-ru", "domain:ru", "domain:su", "domain:xn--p1ai")))
        .put("DirectIp", JSONArray(listOf("geoip:private", "geoip:direct")))
        .put("ProxySites", JSONArray()).put("ProxyIp", JSONArray())
        .put("BlockSites", JSONArray(listOf("geosite:category-ads-all")))
        .put("BlockIp", JSONArray())
        .put("Geositeurl", "https://github.com/v2fly/domain-list-community/releases/latest/download/dlc.dat")
        .put("Geoipurl", "https://github.com/hydraponique/roscomvpn-geoip/releases/latest/download/geoip.dat")
        .put("RemoteDNSType", "DoH").put("RemoteDNSDomain", "https://cloudflare-dns.com/dns-query").put("RemoteDNSIP", "1.1.1.1")
        .put("DomesticDNSType", "DoU").put("DomesticDNSDomain", "").put("DomesticDNSIP", "77.88.8.8")
        .put("FakeDNS", "false")
        .toString()

    /** Checks a profile typed by hand and returns it compact, or an error in plain words. */
    fun normalize(text: String): String {
        val trimmed = text.trim()
        if (trimmed.isEmpty()) return ""
        val json = runCatching { JSONObject(trimmed) }.getOrNull() ?: throw PanelException("Профиль должен быть JSON-объектом в формате Happ")
        val lists = listOf("DirectSites", "DirectIp", "ProxySites", "ProxyIp", "BlockSites", "BlockIp")
        if (lists.none { json.has(it) }) throw PanelException("В профиле нет ни одного списка: DirectSites, ProxySites, BlockSites…")
        lists.forEach { if (json.has(it) && json.optJSONArray(it) == null) throw PanelException("$it должен быть списком") }
        return json.toString()
    }

    /** What the panel stores in subRoutingRules: a Happ link, so the header is one line. */
    fun link(json: String): String =
        if (json.isBlank()) "" else "happ://routing/onadd/" + Base64.getEncoder().encodeToString(json.toByteArray(Charsets.UTF_8))

    fun title(json: String): String = when {
        json.isBlank() -> "Без правил: всё через VPN"
        else -> runCatching { JSONObject(json).optString("Name") }.getOrNull()?.ifBlank { null } ?: "Свой профиль"
    }
}
