package com.panksvpn.admin.core

import org.json.JSONObject
import java.util.Base64

data class InstallForm(
    val name: String = "", val host: String = "", val sshPort: String = "22", val user: String = "root", val password: String = "",
    val domain: String = "", val panelPort: String = "2053", val subPort: String = "2096", val wdttPort: String = "56000",
    val html: String = "", val acceptTerms: Boolean = false, val country: String = "",
) {
    /** The first problem in plain words, or null when the installation may start. */
    fun problem(): String? {
        fun port(v: String) = v.toIntOrNull()?.takeIf { it in 1..65535 }
        val ports = listOf(panelPort, subPort).map(::port)
        return when {
            name.isBlank() -> "Придумайте название сервера"
            !HOST.matches(host.trim()) -> "Укажите IP-адрес сервера"
            port(sshPort) == null -> "Неверный порт SSH"
            user.isBlank() || password.isEmpty() -> "Укажите логин и пароль сервера"
            !DOMAIN.matches(domain.trim().lowercase()) -> "Укажите домен, например vpn.example.com"
            ports.any { it == null } || port(wdttPort) == null -> "Порты должны быть числами от 1 до 65535"
            ports.toSet().size != 2 || ports.any { it in RESERVED || it == port(sshPort) } -> "Порты панели и подписок должны отличаться друг от друга, от порта SSH и от 80, 443, 8443"
            html.length > 2_000_000 -> "Файл сайта больше 2 МБ"
            !acceptTerms -> "Подтвердите условия Let’s Encrypt: без них сертификат не выдадут"
            else -> null
        }
    }

    fun config(panelUrl: String, panelSha: String, mode: String = "install"): String = listOf(
        "MODE" to mode, "DOMAIN" to domain.trim().lowercase(), "PANEL_PORT" to panelPort.trim(), "SUB_PORT" to subPort.trim(), "WDTT_PORT" to wdttPort.trim(),
        "SSH_PORT" to sshPort.trim(), "PANEL_URL" to panelUrl, "PANEL_SHA256" to panelSha,
    ).joinToString("\n", postfix = "\n") { (k, v) -> "$k='" + v.replace("'", "'\\''") + "'" }

    override fun toString() = "InstallForm($domain)"


    companion object {
        private val RESERVED = setOf(80, 443, 8443)
        private val HOST = Regex("[A-Za-z0-9.:-]{3,253}")
        private val DOMAIN = Regex("([a-z0-9]([a-z0-9-]*[a-z0-9])?\\.)+[a-z0-9-]{2,}")
        const val DEFAULT_HTML = "<!doctype html><html lang=\"en\"><meta charset=\"utf-8\"><meta name=\"viewport\" content=\"width=device-width\"><title>Welcome</title><body style=\"font-family:sans-serif;display:grid;place-items:center;min-height:90vh\"><h1>Site under construction</h1></body></html>"
    }
}

/** Shell variables for config.env, each value quoted so that nothing in it is run. */
fun shellEnv(vararg pairs: Pair<String, String>): String = pairs.joinToString("\n", postfix = "\n") { (k, v) -> "$k='" + v.replace("'", "'\\''") + "'" }

class InstallResult(val panelUrl: String, val token: String, val username: String, val password: String, val cert: String)

/** Reads the installer's output line by line. */
class InstallOutput(private val onStep: (Int, String) -> Unit) {
    var error: String? = null; private set
    var result: InstallResult? = null; private set
    /** The result line as it came, for scripts other than the installer. */
    var json: JSONObject? = null; private set

    fun line(raw: String) {
        val line = raw.trim()
        when {
            line.startsWith("PANKS|") -> line.split('|', limit = 3).let { if (it.size == 3) onStep(it[1].toIntOrNull() ?: 0, it[2]) }
            line.startsWith("PANKS_ERROR|") -> if (error == null) error = line.substringAfter('|')
            line.startsWith("PANKS_RESULT|") -> result = runCatching {
                val j = JSONObject(String(Base64.getDecoder().decode(line.substringAfter('|'))))
                json = j
                InstallResult(j.optString("panelUrl"), j.optString("token"), j.optString("username"), j.optString("password"), j.optString("cert"))
            }.getOrNull()
        }
    }
}
