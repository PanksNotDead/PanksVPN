package com.wdtt.plus.vk

import okhttp3.FormBody
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONObject

/**
 * PanksVPN: пользователь, вошедший в VK, сам создаёт себе звонок и получает
 * его хеш — админу больше не нужно раздавать хеши вручную.
 *
 * Цепочка та же, что у Go-клиента при входе в звонок:
 *   cookies → login.vk.ru/?act=web_token → access_token веб-клиента VK
 *   access_token → api.vk.ru/method/calls.start → join_link → хеш.
 *
 * Cookies отправляются только на login.vk.ru, токен — только на api.vk.ru.
 */
internal object VkCallHashCreator {
    private const val WEB_TOKEN_URL = "https://login.vk.ru/?act=web_token"
    private const val WEB_APP_ID = "6287487"
    private const val ORIGIN = "https://vk.ru"
    private const val USER_AGENT =
        "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/146.0.0.0 Safari/537.36"

    class LoginRequired : Exception("Сессия VK истекла. Войдите в VK заново.")

    /** Создаёт новый звонок от имени пользователя и возвращает его хеш. Блокирующий вызов. */
    fun create(cookieHeader: String, client: OkHttpClient = VkHttp.builder().build()): String {
        if (!VkCallCookies.isSafeHeader(cookieHeader)) throw LoginRequired()
        val web = post(
            client,
            WEB_TOKEN_URL,
            mapOf("version" to "1", "app_id" to WEB_APP_ID),
            cookie = cookieHeader,
        )
        val accessToken = web.optJSONObject("data")?.optString("access_token").orEmpty()
        if (accessToken.isBlank()) throw LoginRequired()

        val started = post(
            client,
            VkApiProtocol.START_ENDPOINT,
            mapOf("access_token" to accessToken, "v" to "5.199"),
            cookie = null,
        )
        val code = started.optJSONObject("error")?.optInt("error_code", -1)
        if (code == 5) throw LoginRequired()
        if (code == 14) throw IllegalStateException("VK запросил капчу. Попробуйте позже или создайте звонок вручную.")
        return NativeVkProtocol.hash(started)
    }

    private fun post(client: OkHttpClient, url: String, fields: Map<String, String>, cookie: String?): JSONObject {
        val body = FormBody.Builder().apply { fields.forEach { (k, v) -> add(k, v) } }.build()
        val request = Request.Builder().url(url).post(body)
            .header("User-Agent", USER_AGENT)
            .header("Accept", "*/*")
            .header("Accept-Language", "ru-RU,ru;q=0.9,en;q=0.8")
            .header("Origin", ORIGIN)
            .header("Referer", "$ORIGIN/")
            .header("Cache-Control", "no-store")
            .apply { if (cookie != null) header("Cookie", cookie) }
            .build()
        client.newCall(request).execute().use { response ->
            if (!response.isSuccessful) throw VkHttpFailure(response.code)
            val text = response.body?.string() ?: throw IllegalStateException("Пустой ответ VK")
            require(text.length <= 65_536) { "Слишком большой ответ VK" }
            return JSONObject(text)
        }
    }
}
