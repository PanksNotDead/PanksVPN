package com.panksvpn.core

import java.net.URI

class HttpReply(val code: Int, val body: String, val headers: Map<String, String>)
fun interface HttpGet { fun get(url: String): HttpReply }

class ParsedSubscription(val nodes: List<Node>, val mirrors: List<String>, val title: String, val skipped: Int)

object SubscriptionParser {
    const val MIRROR_HEADER = "x-panks-mirrors"
    private const val MIRROR_COMMENT = "#panks-mirrors:"

    fun parse(body: String, headers: Map<String, String>): ParsedSubscription {
        val trimmed = body.trim()
        val text = if ("://" in trimmed) trimmed else runCatching { ShareLink.base64(trimmed) }.getOrDefault(trimmed)
        val nodes = LinkedHashMap<String, Node>(); val mirrors = mutableListOf<String>(); var skipped = 0
        text.lineSequence().map { it.trim() }.filter { it.isNotEmpty() }.forEach { line ->
            when {
                line.startsWith(MIRROR_COMMENT, true) -> mirrors += line.drop(MIRROR_COMMENT.length).split(',')
                line.startsWith("#") || line.startsWith("//") -> Unit
                else -> ShareLink.parseNode(line)?.let { nodes[it.id] = it } ?: run { skipped++ }
            }
        }
        headers[MIRROR_HEADER]?.let { mirrors += it.split(',') }
        val title = text(headers["profile-title"])
        return ParsedSubscription(nodes.values.toList(), mirrors.mapNotNull(::cleanUrl).distinct(), title.trim().take(80), skipped)
    }

    /** Header text, plain or as "base64:…" the way 3x-ui and Happ send it. */
    fun text(raw: String?): String = raw.orEmpty().trim().let {
        if (it.startsWith("base64:")) runCatching { ShareLink.base64(it.drop(7)) }.getOrDefault("") else it
    }.trim()

    /** Only HTTPS: a subscription carries access keys. */
    fun cleanUrl(raw: String): String? = raw.trim().takeIf { value ->
        runCatching { URI(value).let { (it.scheme.equals("https", true) || testHttp(it)) && !it.host.isNullOrBlank() && it.userInfo == null } }.getOrDefault(false)
    }

    /** Test builds only: the emulator reaches the test machine over plain HTTP. */
    @Volatile var allowEmulatorHttp = false
    private fun testHttp(uri: URI) = allowEmulatorHttp && uri.scheme.equals("http", true) && uri.host == "10.0.2.2"
}

class SubscriptionUpdater(private val http: HttpGet, private val clock: () -> Long = System::currentTimeMillis) {
    /**
     * Asks every source in turn until one returns servers. The last working one goes first.
     * If all fail, the saved servers stay untouched so the user can still connect.
     */
    fun update(sub: Subscription): Subscription {
        val problems = mutableListOf<String>()
        val order = (listOf(sub.lastGoodUrl) + sub.urls).filter { it in sub.urls }.distinct()
        for (url in order) {
            val host = runCatching { URI(url).host }.getOrNull() ?: "источник"
            try {
                val reply = http.get(url)
                if (reply.code != 200) { problems += "$host: ответ ${reply.code}"; continue }
                val parsed = SubscriptionParser.parse(reply.body, reply.headers)
                if (parsed.nodes.isEmpty()) { problems += "$host: нет серверов"; continue }
                val info = userInfo(reply.headers)
                // A panel that names its mirrors lists every server of the subscription: servers that left it go away here.
                // An older panel without the list keeps what the phone already knows.
                val sources = (if (parsed.mirrors.isNotEmpty()) listOf(url) + parsed.mirrors else sub.urls + parsed.mirrors).distinct().take(MAX_SOURCES)
                return sub.copy(
                    title = parsed.title.ifBlank { sub.title }, nodes = parsed.nodes, lastGoodUrl = url, updatedAt = clock(),
                    urls = sources,
                    updateHours = if (sub.hoursByUser) sub.updateHours else reply.headers["profile-update-interval"]?.trim()?.toIntOrNull()?.coerceIn(1, 168) ?: sub.updateHours,
                    announce = SubscriptionParser.text(reply.headers["announce"]).take(500),
                    used = (info["upload"] ?: 0) + (info["download"] ?: 0) + otherServersUsage(url, sources), total = info["total"] ?: 0,
                    expiresAt = (info["expire"] ?: 0) * 1000, error = "",
                    routing = routingOf(reply.headers),
                )
            } catch (_: Exception) { problems += "$host: не отвечает" }
        }
        return sub.copy(error = problems.joinToString("; ").ifBlank { "Нет адресов подписки" })
    }

    /**
     * Each server counts only the traffic that went through it, so the others are asked too and the sum is shown,
     * the same figure the admin app sees. A server that does not answer simply adds nothing.
     */
    private fun otherServersUsage(used: String, sources: List<String>): Long {
        val host = runCatching { URI(used).host }.getOrNull()
        val others = sources.filter { runCatching { URI(it).host }.getOrNull().let { h -> h != null && h != host } }
            .distinctBy { runCatching { URI(it).host }.getOrNull() }
        if (others.isEmpty()) return 0
        val pool = java.util.concurrent.Executors.newFixedThreadPool(minOf(others.size, 6))
        return try {
            others.map { u -> pool.submit<Long> {
                runCatching { http.get(u).takeIf { it.code == 200 }?.let { r -> userInfo(r.headers).let { (it["upload"] ?: 0) + (it["download"] ?: 0) } } ?: 0L }.getOrDefault(0L)
            } }.sumOf { f -> runCatching { f.get(15, java.util.concurrent.TimeUnit.SECONDS) }.getOrDefault(0L) }
        } finally { pool.shutdownNow() }
    }

    companion object {
        const val MAX_SOURCES = 32

        fun userInfo(headers: Map<String, String>): Map<String, Long> = headers["subscription-userinfo"].orEmpty().split(';').mapNotNull {
            val value = it.substringAfter('=', "").trim().toLongOrNull() ?: return@mapNotNull null
            it.substringBefore('=').trim().lowercase() to value
        }.toMap()

        /** The server switches its rules on with `Routing-Enable`; without it the rules are dropped. */
        fun routingOf(headers: Map<String, String>): String {
            val enabled = headers["routing-enable"]?.trim()?.lowercase() in setOf("true", "1")
            return if (enabled) RoutingProfile.parseHeader(headers["routing"])?.toJson().orEmpty() else ""
        }
    }
}
