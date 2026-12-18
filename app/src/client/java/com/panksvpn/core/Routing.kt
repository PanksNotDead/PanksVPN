package com.panksvpn.core

import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.InputStream

/**
 * Routing rules a 3x-ui server hands out in the Happ format (the `Routing` header).
 * Only the parts Xray can apply on its own are kept; DNS settings are left to the system.
 */
data class RoutingProfile(
    val name: String = "",
    val globalProxy: Boolean = true,
    val routeOrder: List<String> = listOf("block", "proxy", "direct"),
    val directSites: List<String> = emptyList(),
    val directIp: List<String> = emptyList(),
    val proxySites: List<String> = emptyList(),
    val proxyIp: List<String> = emptyList(),
    val blockSites: List<String> = emptyList(),
    val blockIp: List<String> = emptyList(),
    val domainStrategy: String = "AsIs",
    val geoipUrl: String = "",
    val geositeUrl: String = "",
) {
    fun toJson(): String = JSONObject()
        .put("Name", name).put("GlobalProxy", globalProxy.toString()).put("RouteOrder", routeOrder.joinToString("-"))
        .put("DirectSites", JSONArray(directSites)).put("DirectIp", JSONArray(directIp))
        .put("ProxySites", JSONArray(proxySites)).put("ProxyIp", JSONArray(proxyIp))
        .put("BlockSites", JSONArray(blockSites)).put("BlockIp", JSONArray(blockIp))
        .put("DomainStrategy", domainStrategy).put("Geoipurl", geoipUrl).put("Geositeurl", geositeUrl)
        .toString()

    val geoUrls: List<String> get() = listOf(geoipUrl, geositeUrl).filter { it.isNotBlank() }

    companion object {
        const val OFF = "happ://routing/off"
        private val PREFIXES = listOf("happ://routing/onadd/", "happ://routing/add/")
        private val STRATEGIES = setOf("AsIs", "IPIfNonMatch", "IPOnDemand")
        private const val MAX_ENTRIES = 2_000

        /** Null when the header says nothing usable, including the explicit "off". */
        fun parseHeader(raw: String?): RoutingProfile? {
            val value = raw?.trim().orEmpty()
            if (value.isEmpty() || value == OFF) return null
            val json = PREFIXES.firstOrNull { value.startsWith(it, ignoreCase = true) }
                ?.let { runCatching { ShareLink.base64(value.substring(it.length)) }.getOrNull() ?: return null }
                ?: value
            return runCatching { parseJson(json) }.getOrNull()
        }

        fun parseJson(text: String): RoutingProfile {
            val o = JSONObject(text.trim())
            fun list(key: String): List<String> {
                val a = o.optJSONArray(key) ?: return emptyList()
                return (0 until minOf(a.length(), MAX_ENTRIES)).map { a.optString(it).trim() }.filter { it.isNotEmpty() && it.length < 300 }
            }
            val order = o.optString("RouteOrder").lowercase().split('-').filter { it in setOf("block", "proxy", "direct") }.distinct()
            return RoutingProfile(
                name = o.optString("Name").take(60),
                globalProxy = o.opt("GlobalProxy").toString().trim().lowercase() != "false",
                routeOrder = (order + listOf("block", "proxy", "direct")).distinct(),
                directSites = list("DirectSites"), directIp = list("DirectIp"),
                proxySites = list("ProxySites"), proxyIp = list("ProxyIp"),
                blockSites = list("BlockSites"), blockIp = list("BlockIp"),
                domainStrategy = o.optString("DomainStrategy").takeIf { it in STRATEGIES } ?: "AsIs",
                geoipUrl = SubscriptionParser.cleanUrl(o.optString("Geoipurl")).orEmpty(),
                geositeUrl = SubscriptionParser.cleanUrl(o.optString("Geositeurl")).orEmpty(),
            )
        }
    }
}

/** A downloaded geo file and the categories inside it, so a missing one never breaks Xray. */
data class GeoFile(val name: String, val categories: Set<String>)

object GeoData {
    const val MAX_BYTES = 40L * 1024 * 1024

    /** Each URL gets its own file name, so two servers with different lists never overwrite each other. */
    fun fileName(url: String): String = "panks-geo-" + stableId(url) + ".dat"

    /**
     * Category names of a geoip.dat or geosite.dat: both are a repeated message whose
     * first field is the name. Only the top level is read, the entries are skipped.
     */
    fun categories(input: InputStream): Set<String> {
        val result = HashSet<String>()
        val stream = input.buffered()
        while (true) {
            val tag = varint(stream) ?: break
            val length = varint(stream) ?: throw IllegalArgumentException("broken geo file")
            if (tag != 0x0AL || length < 0 || length > MAX_BYTES) throw IllegalArgumentException("not a geo file")
            val entry = ByteArray(length.toInt())
            var read = 0
            while (read < entry.size) { val n = stream.read(entry, read, entry.size - read); if (n < 0) throw IllegalArgumentException("short geo file"); read += n }
            if (entry.size < 2 || entry[0] != 0x0A.toByte()) continue
            var i = 1; var nameLength = 0L; var shift = 0
            while (i < entry.size) { val b = entry[i++].toInt() and 0xFF; nameLength = nameLength or ((b and 0x7F).toLong() shl shift); shift += 7; if (b < 0x80) break }
            if (nameLength in 1..200 && i + nameLength <= entry.size) result += String(entry, i, nameLength.toInt(), Charsets.UTF_8).uppercase()
        }
        return result
    }

    fun categories(file: File): Set<String> = file.inputStream().use(::categories)

    private fun varint(input: InputStream): Long? {
        var result = 0L; var shift = 0
        while (true) {
            val b = input.read()
            if (b < 0) return if (shift == 0) null else throw IllegalArgumentException("broken varint")
            result = result or ((b and 0x7F).toLong() shl shift)
            if (b < 0x80) return result
            shift += 7
            if (shift > 63) throw IllegalArgumentException("broken varint")
        }
    }
}

/** Turns a profile into Xray routing rules, dropping whatever the device cannot honour. */
object RoutingRules {
    private val SITE_PREFIXES = listOf("domain:", "full:", "regexp:", "keyword:")
    private val IP_CHARS = Regex("^[0-9a-fA-F:.]+(/\\d{1,3})?$")
    private val PLAIN_DOMAIN = Regex("^[a-z0-9_*.-]+\\.[a-z0-9-]+$", RegexOption.IGNORE_CASE)

    class Result(val domainStrategy: String, val rules: JSONArray, val dropped: Int = 0) {
        fun toJson(): String = JSONObject().put("domainStrategy", domainStrategy).put("rules", rules).toString()

        companion object {
            fun fromJson(text: String?): Result? = text?.takeIf { it.isNotBlank() }?.let {
                runCatching { JSONObject(it).let { o -> Result(o.optString("domainStrategy", "AsIs"), o.getJSONArray("rules")) } }.getOrNull()
            }
        }
    }

    fun build(profile: RoutingProfile, geosite: GeoFile?, geoip: GeoFile?): Result {
        var dropped = 0
        fun sites(list: List<String>) = list.mapNotNull { entry ->
            val lower = entry.lowercase()
            when {
                lower.startsWith("geosite:") -> {
                    // Attributes and negations are left out: not every Xray build reads them from external files.
                    val category = entry.substring(8)
                    if (geosite != null && category.uppercase() in geosite.categories) "ext:${geosite.name}:$category" else null
                }
                SITE_PREFIXES.any { lower.startsWith(it) } -> entry
                PLAIN_DOMAIN.matches(entry) -> "domain:" + entry.removePrefix("*.")
                else -> null
            }.also { if (it == null) dropped++ }
        }.distinct()
        fun ips(list: List<String>) = list.mapNotNull { entry ->
            when {
                entry.lowercase().startsWith("geoip:") -> {
                    val category = entry.substring(6)
                    if (geoip != null && category.uppercase() in geoip.categories) "ext:${geoip.name}:$category" else null
                }
                IP_CHARS.matches(entry) -> entry
                else -> null
            }.also { if (it == null) dropped++ }
        }.distinct()
        val rules = JSONArray()
        fun add(tag: String, domains: List<String>, ip: List<String>) {
            if (domains.isNotEmpty()) rules.put(JSONObject().put("type", "field").put("domain", JSONArray(domains)).put("outboundTag", tag))
            if (ip.isNotEmpty()) rules.put(JSONObject().put("type", "field").put("ip", JSONArray(ip)).put("outboundTag", tag))
        }
        profile.routeOrder.forEach { group ->
            when (group) {
                "block" -> add("block", sites(profile.blockSites), ips(profile.blockIp))
                "proxy" -> add("proxy", sites(profile.proxySites), ips(profile.proxyIp))
                "direct" -> add("direct", sites(profile.directSites), ips(profile.directIp))
            }
        }
        if (!profile.globalProxy) rules.put(JSONObject().put("type", "field").put("network", "tcp,udp").put("outboundTag", "direct"))
        return Result(profile.domainStrategy, rules, dropped)
    }
}
