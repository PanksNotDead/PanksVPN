package com.panksvpn.admin.core

import org.json.JSONArray
import org.json.JSONObject
import java.net.URI
import java.net.URLDecoder
import java.security.SecureRandom
import java.time.Instant
import java.time.ZoneId
import java.util.Base64
import java.util.UUID

data class Server(
    val id: String, val name: String, val panelUrl: String, val token: String,
    val subBase: String = "", val username: String = "", val password: String = "",
    val sshHost: String = "", val sshPort: Int = 22, val sshUser: String = "", val hostKey: String = "",
    /** Certificate folder of a server whose panel is installed but not configured yet. */
    val pendingCert: String = "",
    /** ISO code of the country, for the flag in connection names. */
    val country: String = "",
    /** Day of the month when the server's traffic counters start over, 0 for never. */
    val resetDay: Int = 0,
    /** Until when the server itself is paid at the hosting company, 0 when unknown. */
    val paidUntil: Long = 0,
    /** This server's address in the tunnel to the Russian exit; empty when Russian sites leave from here. */
    val ruIp: String = "",
) {
    val domain: String get() = runCatching { URI(panelUrl).host }.getOrNull().orEmpty().lowercase()
    override fun toString() = "Server($name)"
}

enum class Protocols(val code: String, val title: String) {
    BOTH("both", "VLESS и WDTT"), VLESS("vless", "Только VLESS"), WDTT("wdtt", "Только WDTT");
    val vless get() = this != WDTT
    val wdtt get() = this != VLESS
    companion object { fun of(code: String) = entries.firstOrNull { it.code == code } ?: BOTH }
}

/**
 * What a person may use, kept in the client's comment on every panel, so any copy of the app
 * and any server knows it: `panks:p=wdtt;s=a.example.com,b.example.com`.
 */
data class Access(val protocols: Protocols = Protocols.BOTH, val domains: Set<String> = emptySet()) {
    fun allows(server: Server) = domains.isEmpty() || server.domain in domains

    fun encode(): String = if (this == Access()) "" else
        "panks:p=${protocols.code}" + if (domains.isEmpty()) "" else ";s=" + domains.sorted().joinToString(",")

    companion object {
        fun decode(comment: String): Access {
            val tag = comment.substringAfter("panks:", "").takeIf { comment.contains("panks:") } ?: return Access()
            val parts = tag.split(';').associate { it.substringBefore('=').trim() to it.substringAfter('=', "").trim() }
            return Access(Protocols.of(parts["p"].orEmpty()), parts["s"].orEmpty().split(',').map { it.trim().lowercase() }.filter { it.isNotEmpty() }.toSet())
        }
    }
}

/** One person on all servers. [servers] are the ids of the servers that already know this person. */
data class User(
    val email: String, val uuid: String, val subId: String, val expiry: Long, val enable: Boolean, val group: String,
    val used: Long = 0, val servers: Set<String> = emptySet(),
    val access: Access = Access(),
    /** Day of the month when the traffic counter starts over, 0 for never. */
    val resetDay: Int = 0,
    /** Traffic per server id. */
    val usage: Map<String, Long> = emptyMap(),
    /** Monthly traffic limit on each server in GB, 0 for none. */
    val limitGb: Int = 0,
) {
    val limitBytes: Long get() = limitGb.toLong() * GIB
    /** Servers where the person has used up the limit until the next reset. */
    fun overLimit(): Set<String> = if (limitGb <= 0) emptySet() else usage.filterValues { it >= limitBytes }.keys
    fun expired(now: Long) = expiry in 1..now
}

const val GIB = 1024L * 1024 * 1024

/**
 * A server in Russia without a panel: Russian sites opened through WDTT leave from it, so they see a Russian address.
 * [publicKey] and [port] are its WireGuard endpoint.
 */
data class RuExit(val host: String, val sshPort: Int = 22, val sshUser: String = "root", val hostKey: String = "", val publicKey: String = "", val port: Int = 0) {
    val ready get() = publicKey.isNotEmpty() && port > 0
}

data class AdminState(
    val servers: List<Server> = emptyList(), val deleted: Set<String> = emptySet(), val routing: String = RoutingPresets.RUSSIA,
    val exit: RuExit? = null,
) {
    /** The next free address in the tunnel to the Russian exit: .1 is the exit itself. */
    fun nextRuIp(): String {
        val used = servers.mapNotNull { it.ruIp.substringAfterLast('.', "").toIntOrNull() }.toSet()
        return "10.77.77." + (2..254).first { it !in used }
    }
}

object AdminCodec {
    fun encode(s: AdminState): String = JSONObject().put("v", 1).put("deleted", JSONArray(s.deleted.sorted())).put("routing", s.routing)
        .put("servers", JSONArray(s.servers.map { x ->
            JSONObject().put("id", x.id).put("name", x.name).put("url", x.panelUrl).put("token", x.token).put("sub", x.subBase)
                .put("user", x.username).put("pass", x.password).put("ssh", x.sshHost).put("sshPort", x.sshPort).put("sshUser", x.sshUser).put("key", x.hostKey).put("pending", x.pendingCert).put("country", x.country).put("resetDay", x.resetDay).put("paidUntil", x.paidUntil).put("ruIp", x.ruIp)
        })).also { root ->
            s.exit?.let { e -> root.put("exit", JSONObject().put("host", e.host).put("sshPort", e.sshPort).put("sshUser", e.sshUser).put("key", e.hostKey).put("publicKey", e.publicKey).put("port", e.port)) }
        }.toString()

    fun decode(text: String): AdminState = JSONObject(text).let { root ->
        AdminState(PanelApi.objects(root.optJSONArray("servers")).map { x ->
            Server(x.getString("id"), x.optString("name"), x.getString("url"), x.getString("token"), x.optString("sub"), x.optString("user"), x.optString("pass"),
                x.optString("ssh"), x.optInt("sshPort", 22), x.optString("sshUser"), x.optString("key"), x.optString("pending"), x.optString("country"), x.optInt("resetDay"), x.optLong("paidUntil"), x.optString("ruIp"))
        }, PanelApi.strings(root.optJSONArray("deleted")).toSet(), if (root.has("routing")) root.optString("routing") else RoutingPresets.RUSSIA,
            root.optJSONObject("exit")?.let { e -> RuExit(e.getString("host"), e.optInt("sshPort", 22), e.optString("sshUser", "root"), e.optString("key"), e.optString("publicKey"), e.optInt("port")) })
    }
}

class SyncReport(val changed: Int, val problems: List<String>)

/**
 * There is no main server. Every server holds every person with the same key and the same subscription id,
 * and its subscription lists the connections of all servers. Any one server is enough to rebuild the rest.
 */
class Fleet(private val servers: List<Server>, private val deleted: Set<String> = emptySet(), private val api: (Server) -> PanelApi) {
    private val random = SecureRandom()

    fun users(clients: Map<Server, List<PanelClient>>): List<User> =
        clients.flatMap { (server, list) -> list.map { server.id to it } }.groupBy { it.second.email }
            .filterKeys { it !in deleted }.map { (email, found) ->
                // The newest edit wins, wherever it was made: in this app or in one of the panels.
                val c = found.maxBy { it.second.updatedAt }.second
                // A panel switches a person off when the limit runs out; that is not the administrator's switch.
                val enable = found.filterNot { it.second.depleted }.maxByOrNull { it.second.updatedAt }?.second?.enable ?: true
                User(email, c.uuid, c.subId, c.expiry, enable, c.group, found.sumOf { it.second.used }, found.mapTo(HashSet()) { it.first },
                    Access.decode(c.comment), c.resetDay, found.associate { it.first to it.second.used }, (c.limit / GIB).toInt())
            }.sortedBy { it.email.lowercase() }

    fun newUser(email: String, expiry: Long, group: String, access: Access = Access(), resetDay: Int = 0): User {
        requireName(email)
        val sub = ByteArray(16).also(random::nextBytes).joinToString("") { "%02x".format(it) }
        return User(email, UUID.randomUUID().toString(), sub, expiry, true, group.trim(), access = access, resetDay = resetDay)
    }

    /** Copies [users] to every server, repairs differences and rebuilds the shared subscriptions. */
    fun sync(users: List<User>, skip: (User, Server) -> Boolean = { _, _ -> false }): SyncReport {
        val problems = mutableListOf<String>(); var changed = 0
        val known = LinkedHashMap<Server, MutableMap<String, PanelClient>>()
        servers.forEach { s -> attempt(s, "не отвечает", problems) { known[s] = api(s).clients().associateByTo(HashMap()) { it.email } } }
        val wdtt = HashMap<Pair<Server, String>, String>()
        for ((server, existing) in known) {
            val panel = api(server)
            deleted.filter { it in existing }.forEach { email -> attempt(server, email, problems) { panel.delete(email); existing.remove(email); changed++ } }
            users.filter { it.email !in deleted }.forEach { u ->
                val want = PanelClient(u.email, u.uuid, u.subId, u.expiry, u.enable, u.group, 0, 0, u.access.encode(), u.resetDay, u.limitBytes); val have = existing[u.email]
                if (!u.access.allows(server)) {
                    // The person may not use this server any more.
                    if (have != null) attempt(server, u.email, problems) { panel.delete(u.email); existing.remove(u.email); changed++ }
                } else if (have == null) { if (!skip(u, server)) attempt(server, u.email, problems) { panel.create(want); existing[u.email] = want; changed++ } }
                else if (have.expiry != u.expiry || (have.enable != u.enable && !(have.depleted && u.enable && have.limit == want.limit)) || have.group != u.group ||
                    have.comment != want.comment || have.resetDay != u.resetDay || have.limit != want.limit) {
                    // A depleted person stays off until the reset, unless the limit itself changed.
                    val send = if (have.depleted && u.enable && have.limit == want.limit) want.copy(enable = false) else want
                    attempt(server, u.email, problems) { panel.update(send); existing[u.email] = send.copy(used = have.used); changed++ }
                }
            }
            val hasWdtt = runCatching { panel.status().wdttRunning }.getOrDefault(false)
            if (hasWdtt) {
                users.filter { it.email in existing }.forEach { u ->
                    if (u.access.protocols.wdtt) attempt(server, "WDTT, ${u.email}", problems) { wdtt[server to u.email] = panel.wdttCreate(u.email) }
                    else runCatching { panel.wdttDelete(u.email) }
                }
                attempt(server, "WDTT", problems) { panel.wdttSync() }
            }
        }
        val fleetHosts = servers.mapTo(HashSet()) { it.domain }
        for (u in users) {
            val own = LinkedHashMap<Server, List<String>>()
            for ((server, existing) in known) if (u.email in existing) attempt(server, u.email, problems) {
                own[server] = (if (u.access.protocols.vless) api(server).ownLinks(u.email) else emptyList()) + listOfNotNull(wdtt[server to u.email])
            }
            for ((server, existing) in known) if (u.email in existing) attempt(server, "подписка ${u.email}", problems) {
                val panel = api(server); val current = panel.externalLinks(u.email)
                // A server that is down now must not disappear from the others' subscriptions.
                val silent = fleetHosts - own.keys.mapTo(HashSet()) { it.domain }
                val keep = current.filter { linkHost(it.value) !in fleetHosts || linkHost(it.value) in silent }.map { it.raw }
                val fresh = own.filterKeys { it != server }.flatMap { (other, links) -> links.map { link -> row(link, if (link.startsWith("wdtt:")) Countries.wdttLabel(other) else Countries.label(other)) } } +
                    listOfNotNull(wdtt[server to u.email]?.let { row(it, Countries.wdttLabel(server)) })
                val names = current.associate { it.value to it.remark }
                val next = keep + fresh
                // A renamed server or a new flag changes only the names, which must reach the clients too.
                val renamed = fresh.any { names[it.optString("value")] != null && names[it.optString("value")] != it.optString("remark") }
                if (renamed || next.map { it.optString("value") }.toSet() != current.map { it.value }.toSet()) { panel.setExternalLinks(u.email, next); changed++ }
            }
        }
        val bases = servers.filter { it.subBase.isNotBlank() }
        known.keys.forEach { s -> runCatching { api(s).setMirrors(bases.filter { it.id != s.id }.map { it.subBase }) }
            .onFailure { if (bases.size > 1) problems += "${s.name}: панель старой сборки не сообщает клиентам об остальных серверах" } }
        return SyncReport(changed, problems)
    }

    private fun row(link: String, remark: String) = JSONObject().put("kind", "link").put("value", link).put("remark", remark)

    private inline fun attempt(server: Server, what: String, problems: MutableList<String>, block: () -> Unit) {
        try { block() } catch (e: Exception) {
            problems += "${server.name}: $what" + if (e is PanelException) " (${e.message})" else ""
        }
    }

    companion object {
        private val NAME = Regex("[\\p{L}\\p{N}][\\p{L}\\p{N}._-]{0,31}")
        fun requireName(name: String) { if (!NAME.matches(name)) throw PanelException("Имя «${name.take(40)}» не подходит: до 32 букв, цифр и знаков . _ -") }

        /** One calendar month from the end of the paid term, or from today when it is already over. */
        /**
         * One month more, keeping the renewal day: access that ends on the 24th ends on the 24th next time too,
         * even when it is renewed late. Months are added until the date is in the future.
         */
        fun plusMonth(expiry: Long, now: Long, zone: ZoneId = ZoneId.systemDefault()): Long {
            val base = Instant.ofEpochMilli(expiry).atZone(zone)
            var months = 1L
            while (base.plusMonths(months).toInstant().toEpochMilli() <= now && months < 1200) months++
            return base.plusMonths(months).toInstant().toEpochMilli()
        }

        /** A term starting today. */
        fun monthsFromNow(months: Int, now: Long, zone: ZoneId = ZoneId.systemDefault()): Long =
            if (months <= 0) 0 else Instant.ofEpochMilli(now).atZone(zone).plusMonths(months.toLong()).toInstant().toEpochMilli()

        /** The end of the chosen day: access lasts through the whole renewal day. */
        fun endOfDay(epochDay: Long, zone: ZoneId = ZoneId.systemDefault()): Long =
            java.time.LocalDate.ofEpochDay(epochDay).atTime(23, 59, 59).atZone(zone).toInstant().toEpochMilli()

        /** Unlimited people keep their unlimited access. */
        fun extend(users: List<User>, now: Long, zone: ZoneId = ZoneId.systemDefault()): List<User> =
            users.map { if (it.expiry <= 0) it else it.copy(expiry = plusMonth(it.expiry, now, zone), enable = true) }

        /** Every address on its own line: the client treats them as equal sources of one subscription. */
        fun shareText(user: User, servers: List<Server>): String =
            servers.filter { it.subBase.isNotBlank() && (user.servers.isEmpty() || it.id in user.servers) }.joinToString("\n") { it.subBase + user.subId }

        /** Everyone in a group with their subscription links, ready to paste into a chat. */
        fun groupText(users: List<User>, servers: List<Server>): String =
            users.sortedBy { it.email.lowercase() }.joinToString("\n\n") { it.email + ":\n" + shareText(it, servers) }

        fun linkHost(link: String): String = runCatching {
            when {
                link.startsWith("wdtt://") -> link.substringAfter('?').split('&').first { it.startsWith("host=") }.drop(5).let { URLDecoder.decode(it, "UTF-8") }
                link.startsWith("vmess://") -> JSONObject(String(Base64.getDecoder().decode(link.drop(8).substringBefore('#').let { it + "=".repeat((4 - it.length % 4) % 4) }))).getString("add")
                else -> link.substringAfter("://").substringBefore('#').substringBefore('?').substringBefore('/').substringAfterLast('@').let {
                    if (it.startsWith("[")) it.substringAfter('[').substringBefore(']') else it.substringBeforeLast(':')
                }
            }.lowercase()
        }.getOrDefault("")

        /** The address is taken from the browser's bar, so anything after the panel's own path is cut off. */
        fun cleanPanelUrl(raw: String): String {
            val uri = runCatching { URI(raw.trim()) }.getOrNull()
            if (uri == null || !uri.scheme.equals("https", true) || uri.host.isNullOrBlank() || uri.userInfo != null)
                throw PanelException("Адрес панели должен начинаться с https://, иначе ключ управления можно перехватить")
            val path = uri.rawPath.orEmpty().substringBefore("/panel").trimEnd('/')
            return "https://${uri.host}" + (if (uri.port > 0) ":${uri.port}" else "") + path
        }
    }
}
