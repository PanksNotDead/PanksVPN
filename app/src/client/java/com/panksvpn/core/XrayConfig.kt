package com.panksvpn.core

import org.json.JSONArray
import org.json.JSONObject

object XrayConfig {
    const val MTU = 1500

    /** The VPN interface descriptor is handed to Xray separately, so no local proxy port is opened. */
    fun build(link: String, routing: RoutingRules.Result? = null): String {
        val direct = JSONObject().put("tag", "direct").put("protocol", "freedom")
        val block = JSONObject().put("tag", "block").put("protocol", "blackhole")
        val lan = JSONArray(listOf("10.0.0.0/8", "172.16.0.0/12", "192.168.0.0/16", "169.254.0.0/16", "fe80::/10", "fc00::/7"))
        return JSONObject()
            .put("log", JSONObject().put("loglevel", "error").put("access", "none").put("dnsLog", false))
            .put("stats", JSONObject())
            .put("policy", JSONObject().put("system", JSONObject().put("statsOutboundUplink", true).put("statsOutboundDownlink", true)))
            .put("inbounds", JSONArray().put(JSONObject().put("tag", "tun").put("protocol", "tun")
                .put("settings", JSONObject().put("name", "xray0").put("MTU", MTU))
                .put("sniffing", JSONObject().put("enabled", true).put("routeOnly", true).put("destOverride", JSONArray(listOf("http", "tls", "quic"))))))
            .put("outbounds", JSONArray().put(ShareLink.outbound(link)).put(direct).put(block))
            .put("routing", JSONObject().put("domainStrategy", routing?.domainStrategy ?: "AsIs").put("rules", JSONArray()
                .put(JSONObject().put("type", "field").put("ip", lan).put("outboundTag", "direct"))
                .also { rules -> routing?.rules?.let { for (i in 0 until it.length()) rules.put(it.get(i)) } }))
            .toString()
    }
}

/** Decides when the current server is considered dead and which one is next. */
class Failover(private val size: Int, private val limit: Int = 3) {
    var index = 0; private set
    private var failures = 0

    init { require(size > 0) }

    fun success() { failures = 0 }

    /** Returns true when it is time to move to the next server. */
    fun failure(fatal: Boolean = false): Boolean {
        failures++
        if (size == 1 || (!fatal && failures < limit)) return false
        failures = 0; index = (index + 1) % size
        return true
    }
}
