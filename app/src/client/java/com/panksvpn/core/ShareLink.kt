package com.panksvpn.core

import org.json.JSONArray
import org.json.JSONObject
import java.net.URLDecoder
import java.util.Base64

class LinkException(message: String) : Exception(message)

/** Parses share links into nodes and Xray outbounds. Never logs the link itself. */
object ShareLink {
    private val XRAY = setOf("vless", "vmess", "trojan", "ss")

    private class Parts(val user: String, val host: String, val port: Int, val query: Map<String, String>, val name: String)

    fun parseNode(raw: String): Node? = runCatching { parse(raw) }.getOrNull()

    fun parse(raw: String): Node {
        val link = raw.trim()
        val scheme = link.substringBefore("://", "").lowercase()
        if (scheme == "wdtt") return wdtt(link)
        if (scheme !in XRAY) throw LinkException("Неподдерживаемая ссылка")
        val (host, port, name) = if (scheme == "vmess") {
            vmessJson(link).let { Triple(it.optString("add"), it.optString("port").toIntOrNull() ?: 0, it.optString("ps")) }
        } else {
            split(if (scheme == "ss") normalizeSs(link) else link).let { Triple(it.host, it.port, it.name) }
        }
        if (host.isBlank() || port !in 1..65535) throw LinkException("В ссылке нет адреса или порта")
        val node = Node(stableId(link.substringBeforeLast('#').ifBlank { link }), name.ifBlank { "$host:$port" },
            NodeKind.XRAY, if (scheme == "ss") "shadowsocks" else scheme, host, port, link)
        outbound(link) // A node that cannot be turned into a config is not offered to the user.
        return node
    }

    private fun wdtt(link: String): Node {
        val body = link.substringAfter("://")
        val host: String; val port: Int; val name: String; val password: String
        if (body.startsWith("connect?", ignoreCase = true)) {
            val q = query(body.substringAfter('?').substringBefore('#'))
            host = q["host"].orEmpty(); port = q["dtls"]?.toIntOrNull() ?: 56000
            name = q["name"].orEmpty().replace('+', ' ').trim().ifBlank { decode(body.substringAfter('#', "")) }; password = q["password"].orEmpty()
        } else {
            val f = body.split(":")
            if (f.size != 6) throw LinkException("Неверная ссылка WDTT")
            host = f[0]; port = f[1].toIntOrNull() ?: 0; name = ""; password = f[4]
        }
        if (host.isBlank() || port !in 1..65535 || password.isBlank()) throw LinkException("Неверная ссылка WDTT")
        return Node(stableId(link), name.ifBlank { "WDTT $host" }, NodeKind.WDTT, "wdtt", host, port, link)
    }

    fun outbound(link: String): JSONObject = when (link.substringBefore("://").lowercase()) {
        "vless" -> split(link).let { p ->
            if (p.user.isBlank()) throw LinkException("В ссылке VLESS нет идентификатора")
            val user = JSONObject().put("id", p.user).put("encryption", p.query["encryption"].orEmpty().ifBlank { "none" })
            p.query["flow"]?.takeIf { it.isNotBlank() }?.let { user.put("flow", it) }
            proxy("vless", JSONObject().put("vnext", JSONArray().put(server(p).put("users", JSONArray().put(user)))), stream(p, "none"))
        }
        "trojan" -> split(link).let { p ->
            if (p.user.isBlank()) throw LinkException("В ссылке Trojan нет пароля")
            proxy("trojan", JSONObject().put("servers", JSONArray().put(server(p).put("password", p.user))), stream(p, "tls"))
        }
        "ss" -> split(normalizeSs(link)).let { p ->
            if (p.query["plugin"]?.isNotBlank() == true) throw LinkException("Плагины Shadowsocks не поддерживаются")
            val method = p.user.substringBefore(':', ""); val password = p.user.substringAfter(':', "")
            if (method.isBlank() || password.isBlank()) throw LinkException("В ссылке Shadowsocks нет метода или пароля")
            proxy("shadowsocks", JSONObject().put("servers", JSONArray().put(server(p).put("method", method).put("password", password))), stream(p, "none"))
        }
        "vmess" -> vmess(link)
        else -> throw LinkException("Неподдерживаемая ссылка")
    }

    private fun server(p: Parts) = JSONObject().put("address", p.host).put("port", p.port)

    private fun proxy(protocol: String, settings: JSONObject, stream: JSONObject) = JSONObject()
        .put("tag", "proxy").put("protocol", protocol).put("settings", settings).put("streamSettings", stream)

    private fun vmess(link: String): JSONObject {
        val j = vmessJson(link)
        val q = mutableMapOf("type" to j.optString("net"), "host" to j.optString("host"), "path" to j.optString("path"),
            "security" to j.optString("tls"), "sni" to j.optString("sni"), "fp" to j.optString("fp"), "alpn" to j.optString("alpn"))
        if (q["type"] == "grpc") { q["serviceName"] = j.optString("path"); q["mode"] = j.optString("type") }
        else q["headerType"] = j.optString("type")
        val p = Parts(j.optString("id"), j.optString("add"), j.optString("port").toIntOrNull() ?: 0, q, "")
        if (p.user.isBlank()) throw LinkException("В ссылке VMess нет идентификатора")
        val user = JSONObject().put("id", p.user).put("security", j.optString("scy").ifBlank { "auto" })
        return proxy("vmess", JSONObject().put("vnext", JSONArray().put(server(p).put("users", JSONArray().put(user)))), stream(p, "none"))
    }

    private fun vmessJson(link: String): JSONObject = try { JSONObject(base64(link.substringAfter("://").substringBefore('#'))) }
        catch (_: Exception) { throw LinkException("Повреждённая ссылка VMess") }

    private fun stream(p: Parts, defaultSecurity: String): JSONObject {
        val q = p.query
        fun v(key: String) = q[key].orEmpty().trim()
        val network = when (val type = v("type").lowercase()) {
            "", "tcp", "raw" -> "tcp"
            "ws", "websocket" -> "ws"
            "splithttp", "xhttp" -> "xhttp"
            "grpc", "httpupgrade", "kcp" -> type
            else -> throw LinkException("Транспорт «$type» не поддерживается")
        }
        val out = JSONObject().put("network", network)
        fun hostPath() = JSONObject().put("path", v("path").ifBlank { "/" }).also { if (v("host").isNotBlank()) it.put("host", v("host")) }
        when (network) {
            "tcp" -> if (v("headerType") == "http") out.put("tcpSettings", JSONObject().put("header", JSONObject().put("type", "http")
                .put("request", JSONObject().put("path", JSONArray(v("path").ifBlank { "/" }.split(",")))
                    .put("headers", JSONObject().put("Host", JSONArray(v("host").split(",").filter { it.isNotBlank() }))))))
            "ws" -> out.put("wsSettings", hostPath())
            "httpupgrade" -> out.put("httpupgradeSettings", hostPath())
            "xhttp" -> out.put("xhttpSettings", hostPath().put("mode", v("mode").ifBlank { "auto" }).also { x ->
                if (v("extra").isNotBlank()) x.put("extra", runCatching { JSONObject(v("extra")) }
                    .getOrElse { throw LinkException("Повреждены параметры XHTTP") })
            })
            "grpc" -> out.put("grpcSettings", JSONObject().put("serviceName", v("serviceName")).put("multiMode", v("mode") == "multi")
                .also { if (v("authority").isNotBlank()) it.put("authority", v("authority")) })
            "kcp" -> out.put("kcpSettings", JSONObject())
        }
        if (v("fm").isNotBlank()) out.put("finalmask", runCatching { JSONObject(v("fm")) }
            .getOrElse { throw LinkException("Повреждены параметры маскировки") })
        val sni = v("sni").ifBlank { v("peer").ifBlank { v("host").substringBefore(',').ifBlank { p.host } } }
        // allowInsecure from the link is deliberately ignored: it would let anyone on the path read the traffic.
        when (val security = v("security").lowercase().ifBlank { defaultSecurity }) {
            "none" -> out.put("security", "none")
            "tls" -> out.put("security", "tls").put("tlsSettings", JSONObject().put("serverName", sni)
                .put("fingerprint", v("fp").ifBlank { "chrome" }).also { t ->
                    if (v("alpn").isNotBlank()) t.put("alpn", JSONArray(v("alpn").split(",").map { it.trim() }.filter { it.isNotEmpty() }))
                    if (v("ech").isNotBlank()) t.put("echConfigList", v("ech"))
                    if (v("pcs").isNotBlank()) t.put("pinnedPeerCertSha256", v("pcs"))
                    if (v("vcn").isNotBlank()) t.put("verifyPeerCertByName", v("vcn"))
                })
            "reality" -> {
                if (v("pbk").isBlank()) throw LinkException("В ссылке Reality нет публичного ключа")
                out.put("security", "reality").put("realitySettings", JSONObject().put("serverName", sni)
                    .put("fingerprint", v("fp").ifBlank { "chrome" }).put("publicKey", v("pbk")).put("shortId", v("sid"))
                    .put("spiderX", v("spx")).also { if (v("pqv").isNotBlank()) it.put("mldsa65Verify", v("pqv")) })
            }
            else -> throw LinkException("Защита «$security» не поддерживается")
        }
        return out
    }

    /** Both `ss://base64(method:pass)@host:port` and legacy `ss://base64(all)`, rewritten with a plain user part. */
    private fun normalizeSs(link: String): String {
        val body = link.substringAfter("://"); val fragment = body.substringAfter('#', "")
        var main = body.substringBefore('#')
        if ('@' !in main) main = base64(main.substringBefore('?')) + main.substringAfter('?', "").let { if (it.isEmpty()) "" else "?$it" }
        val at = main.lastIndexOf('@')
        if (at < 0) throw LinkException("Повреждённая ссылка Shadowsocks")
        val user = decode(main.substring(0, at)).let { if (':' in it) it else base64(it) }
        return "ss://" + java.net.URLEncoder.encode(user, "UTF-8") + main.substring(at) + "#" + fragment
    }

    private fun split(link: String): Parts {
        val body = link.substringAfter("://"); val name = decode(body.substringAfter('#', ""))
        val main = body.substringBefore('#'); val authority = main.substringBefore('?').substringBefore('/')
        val at = authority.lastIndexOf('@')
        val address = authority.substring(at + 1)
        val host: String; val port: String
        if (address.startsWith("[")) { host = address.substringAfter('[').substringBefore(']'); port = address.substringAfter("]:", "") }
        else { host = address.substringBeforeLast(':', address); port = address.substringAfterLast(':', "") }
        return Parts(if (at < 0) "" else decode(authority.substring(0, at)), host, port.toIntOrNull() ?: 0, query(main.substringAfter('?', "")), name.trim())
    }

    private fun query(raw: String): Map<String, String> = raw.split('&').filter { '=' in it }
        .associate { it.substringBefore('=') to decode(it.substringAfter('=')) }

    /** `+` is a literal in share links (base64 keys), unlike in HTML forms. */
    private fun decode(value: String): String =
        runCatching { URLDecoder.decode(value.replace("+", "%2B"), "UTF-8") }.getOrDefault(value)

    fun base64(value: String): String {
        val clean = value.filterNot { it.isWhitespace() }.trimEnd('=').replace('-', '+').replace('_', '/')
        return String(Base64.getDecoder().decode(clean + "=".repeat((4 - clean.length % 4) % 4)), Charsets.UTF_8)
    }
}
