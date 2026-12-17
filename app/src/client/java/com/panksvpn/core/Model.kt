package com.panksvpn.core

import org.json.JSONArray
import org.json.JSONObject
import java.security.MessageDigest

enum class NodeKind { XRAY, WDTT }

/** One server the user can connect to. [link] is the original share link and may contain secrets. */
data class Node(
    val id: String,
    val name: String,
    val kind: NodeKind,
    val protocol: String,
    val host: String,
    val port: Int,
    val link: String,
) {
    override fun toString(): String = "Node($name, $protocol)"
}

/**
 * A subscription has no main server: every address in [urls] is an equal source
 * of the same configuration, and any one of them is enough to refresh it.
 */
data class Subscription(
    val id: String,
    val title: String,
    val urls: List<String>,
    val nodes: List<Node> = emptyList(),
    val lastGoodUrl: String = "",
    val updatedAt: Long = 0,
    val updateHours: Int = 12,
    val used: Long = 0,
    val total: Long = 0,
    val expiresAt: Long = 0,
    val error: String = "",
) {
    fun isStale(now: Long): Boolean = now - updatedAt >= updateHours * 3_600_000L || now < updatedAt
    override fun toString(): String = "Subscription($title, sources=${urls.size}, nodes=${nodes.size})"
}

data class ClientState(
    val subscriptions: List<Subscription> = emptyList(),
    val manual: List<Node> = emptyList(),
    val selectedId: String = "",
    val autoFailover: Boolean = true,
) {
    val allNodes: List<Node> get() = subscriptions.flatMap { it.nodes } + manual
    val selected: Node? get() = allNodes.firstOrNull { it.id == selectedId } ?: allNodes.firstOrNull()

    /** The chosen server first, then the other servers of the same group. */
    fun failoverOrder(first: Node): List<Node> {
        if (!autoFailover) return listOf(first)
        val group = subscriptions.firstOrNull { sub -> sub.nodes.any { it.id == first.id } }?.nodes ?: manual
        return listOf(first) + group.filter { it.id != first.id && it.kind == first.kind }
    }
}

fun stableId(value: String): String =
    MessageDigest.getInstance("SHA-256").digest(value.toByteArray(Charsets.UTF_8))
        .take(12).joinToString("") { "%02x".format(it) }

object StateCodec {
    fun encode(state: ClientState): String = JSONObject()
        .put("v", 1)
        .put("selected", state.selectedId)
        .put("failover", state.autoFailover)
        .put("manual", nodes(state.manual))
        .put("subs", JSONArray().also { out ->
            state.subscriptions.forEach { s ->
                out.put(JSONObject().put("id", s.id).put("title", s.title).put("urls", JSONArray(s.urls))
                    .put("nodes", nodes(s.nodes)).put("good", s.lastGoodUrl).put("updated", s.updatedAt)
                    .put("hours", s.updateHours).put("used", s.used).put("total", s.total)
                    .put("expires", s.expiresAt).put("error", s.error))
            }
        }).toString()

    fun decode(text: String): ClientState {
        val root = JSONObject(text)
        return ClientState(
            subscriptions = root.optJSONArray("subs").objects().map { s ->
                val urls = s.optJSONArray("urls")
                Subscription(
                    id = s.getString("id"), title = s.optString("title"),
                    urls = (0 until (urls?.length() ?: 0)).map { urls!!.getString(it) },
                    nodes = readNodes(s.optJSONArray("nodes")), lastGoodUrl = s.optString("good"),
                    updatedAt = s.optLong("updated"), updateHours = s.optInt("hours", 12).coerceIn(1, 168),
                    used = s.optLong("used"), total = s.optLong("total"), expiresAt = s.optLong("expires"),
                    error = s.optString("error"),
                )
            },
            manual = readNodes(root.optJSONArray("manual")),
            selectedId = root.optString("selected"),
            autoFailover = root.optBoolean("failover", true),
        )
    }

    /** Links are the source of truth, so a stored node is always re-parsed. */
    private fun nodes(list: List<Node>) = JSONArray(list.map { it.link })
    private fun readNodes(array: JSONArray?): List<Node> =
        (0 until (array?.length() ?: 0)).mapNotNull { ShareLink.parseNode(array!!.optString(it)) }

    private fun JSONArray?.objects(): List<JSONObject> =
        (0 until (this?.length() ?: 0)).mapNotNull { this!!.optJSONObject(it) }
}
