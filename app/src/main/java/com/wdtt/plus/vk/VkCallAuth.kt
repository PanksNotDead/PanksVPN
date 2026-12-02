package com.wdtt.plus.vk

import android.content.Context
import com.wdtt.plus.SecureStringStore
import org.json.JSONObject

/**
 * Вход в VK-звонок от аккаунта пользователя.
 *
 * VK запретил анонимный вход в звонки (ошибка 9005 «anonymous calls are
 * disabled»). Поэтому пользователь входит в VK в приложении, а Go-клиент
 * получает TURN-доступ как участник звонка от его аккаунта. Для этого нужны
 * cookies веб-сессии VK: remixsid (сессия vk.ru) и p (login.vk.ru).
 *
 * Cookies — полный доступ к аккаунту, поэтому они хранятся зашифрованными
 * ключом Android Keystore, передаются Go-клиенту только в закрытой стартовой
 * строке и отправляются только на login.vk.ru и api.vk.ru. Рекомендуется
 * отдельный (не основной) аккаунт VK: он виден в звонке как участник.
 */
internal object VkCallCookies {
    private const val MAX_HEADER = 8192

    /** Разбор строки CookieManager.getCookie: "a=1; b=2". */
    fun parse(raw: String?): Map<String, String> {
        if (raw.isNullOrBlank()) return emptyMap()
        val result = linkedMapOf<String, String>()
        raw.split(';').forEach { part ->
            val pair = part.trim().split('=', limit = 2)
            if (pair.size == 2 && pair[0].isNotBlank() && pair[1].isNotBlank()) {
                result.putIfAbsent(pair[0].trim(), pair[1].trim())
            }
        }
        return result
    }

    /**
     * Заголовок Cookie для Go-клиента. remixsid обязателен, p желателен:
     * без него VK может не выдать web_token, и клиент попросит войти заново.
     */
    fun header(vkRu: String?, loginVkRu: String?): String? {
        val site = parse(vkRu)
        val login = parse(loginVkRu)
        val remixsid = site["remixsid"] ?: login["remixsid"] ?: return null
        val p = login["p"]
        val header = buildString {
            append("remixsid=").append(remixsid)
            if (p != null) append("; p=").append(p)
        }
        return header.takeIf(::isSafeHeader)
    }

    fun hasLoginCookie(loginVkRu: String?): Boolean = parse(loginVkRu).containsKey("p")

    fun isSafeHeader(header: String): Boolean =
        header.length in 1..MAX_HEADER &&
            header.all { it.code in 0x20..0x7e } &&
            header.split(';').all { part ->
                val pair = part.trim().split('=', limit = 2)
                pair.size == 2 && pair[0].isNotBlank() && pair[1].isNotBlank()
            } &&
            header.startsWith("remixsid=")
}

/** Сохранённая сессия VK для входа в звонки. */
internal class VkCallSessionStore(context: Context) {
    private val prefs = context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
    private val secure = SecureStringStore(context.applicationContext)

    fun header(): String {
        val raw = runCatching { secure.decrypt(prefs.getString(KEY_SESSION, null)) }.getOrNull() ?: return ""
        val json = runCatching { JSONObject(raw) }.getOrNull() ?: return ""
        return json.optString("cookie").takeIf(VkCallCookies::isSafeHeader).orEmpty()
    }

    fun isLoggedIn(): Boolean = header().isNotEmpty()

    fun savedAtMs(): Long = prefs.getLong(KEY_SAVED_AT, 0L)

    fun save(header: String) {
        require(VkCallCookies.isSafeHeader(header))
        val now = System.currentTimeMillis()
        val encrypted = secure.encrypt(JSONObject().put("cookie", header).put("saved_at", now).toString())
        check(prefs.edit().putString(KEY_SESSION, encrypted).putLong(KEY_SAVED_AT, now).commit()) {
            "VK_CALL_SESSION_SAVE"
        }
    }

    fun clear() {
        prefs.edit().remove(KEY_SESSION).remove(KEY_SAVED_AT).apply()
    }

    companion object {
        private const val PREFS = "vk-call-session"
        private const val KEY_SESSION = "session"
        private const val KEY_SAVED_AT = "saved_at"

        /** Маркер Go-клиента: нужен (повторный) вход в VK для звонков. */
        const val LOGIN_REQUIRED_MARKER = "VK_CALL_LOGIN_REQUIRED"
    }
}
