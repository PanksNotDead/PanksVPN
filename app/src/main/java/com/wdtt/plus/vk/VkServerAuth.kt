package com.wdtt.plus.vk

import android.content.Context
import com.wdtt.plus.SecureStringStore
import org.json.JSONObject
import java.net.URI
import java.net.URLDecoder
import java.security.MessageDigest

/**
 * VK-авторизация доступа к серверу WDTT («пароль + VK»).
 *
 * Сервер администратора сообщает ID своего VK-приложения и способ входа в отказе
 * GETCONF (`VK_AUTH_REQUIRED app_id=... flow=vkid|legacy [redirect=...]`).
 * Приложение получает пользовательский токен этого VK-приложения через
 * официальный OAuth и передаёт его Go-клиенту только в закрытой стартовой
 * строке. Сервер проверяет, что токен выдан его приложению (VK ID user_info или
 * secure.checkToken), и привязывает к VK ID сессию туннеля.
 *
 * flow=vkid   — VK ID OAuth 2.1 + PKCE (id.vk.ru), для новых приложений VK ID;
 * flow=legacy — implicit OAuth 2.0 (oauth.vk.ru), для старых Standalone-приложений.
 *
 * Этот вход не связан с входом для создания VK-звонков (VkOAuthProtocol.CLIENT_ID):
 * у них разные приложения, разные токены и раздельное хранение.
 */
internal class VkServerAuthSession(
    val appId: Long,
    val userId: Long,
    val token: String,
    val expiresAtMs: Long,
    /** VK ID: refresh_token и device_id для продления без повторного входа. */
    val refreshToken: String = "",
    val deviceId: String = "",
) {
    fun isValid(nowMs: Long = System.currentTimeMillis()): Boolean =
        appId > 0 && userId > 0 && token.isNotEmpty() && expiresAtMs > nowMs + EXPIRY_MARGIN_MS

    val canRefresh: Boolean get() = refreshToken.isNotEmpty() && deviceId.isNotEmpty()

    // Не data class: toString() не должен раскрывать токены.
    override fun toString(): String = "VkServerAuthSession(appId=$appId, userId=$userId)"
    override fun equals(other: Any?): Boolean = other is VkServerAuthSession &&
        other.appId == appId && other.userId == userId && other.token == token &&
        other.expiresAtMs == expiresAtMs && other.refreshToken == refreshToken && other.deviceId == deviceId
    override fun hashCode(): Int = listOf(appId, userId, token, expiresAtMs, refreshToken, deviceId).hashCode()

    companion object {
        // Не отправляем токен, который истечёт прямо во время подключения.
        const val EXPIRY_MARGIN_MS = 2 * 60_000L
    }
}

internal enum class VkServerAuthFailure {
    /** Сервер требует вход через VK, а токена нет. */
    REQUIRED,
    /** Токен отклонён VK или выдан другому приложению. */
    INVALID,
    /** Аккаунт подтверждён, но для главного пароля нужен VK ID владельца. */
    NOT_ALLOWED,
    /** Внутри сессии туннеля сменился VK-аккаунт. */
    SESSION_MISMATCH,
    /** На сервере неверно настроены app_id или сервисный ключ. */
    SERVER_MISCONFIGURED,
}

internal enum class VkServerAuthFlow(val wire: String) {
    VK_ID("vkid"),
    LEGACY("legacy");

    companion object {
        fun fromWire(value: String?): VkServerAuthFlow = entries.firstOrNull { it.wire == value } ?: VK_ID
    }
}

/** Как входить в VK-приложение конкретного сервера. */
internal data class VkServerAuthApp(
    val appId: Long,
    val flow: VkServerAuthFlow = VkServerAuthFlow.VK_ID,
    /** Пусто — адрес по умолчанию для способа входа. */
    val redirectUri: String = "",
) {
    val effectiveRedirectUri: String
        get() = when (flow) {
            VkServerAuthFlow.LEGACY -> VkOAuthProtocol.REDIRECT
            VkServerAuthFlow.VK_ID -> redirectUri.ifBlank { "vk$appId://vk.ru/blank.html" }
        }
}

internal data class VkServerAuthSignal(
    val failure: VkServerAuthFailure,
    val appId: Long?,
    val flow: VkServerAuthFlow = VkServerAuthFlow.VK_ID,
    val redirectUri: String = "",
) {
    val app: VkServerAuthApp? get() = appId?.let { VkServerAuthApp(it, flow, redirectUri) }
}

/** Результат VK ID: code + device_id для обмена на токен (PKCE). */
internal class VkIdAuthCode(val code: String, val deviceId: String)

internal object VkServerAuthProtocol {
    const val REDIRECT = VkOAuthProtocol.REDIRECT
    private const val API_VERSION = "5.199"
    // Локальный верхний предел: VK может выдать бессрочный токен (expires_in=0).
    private const val MAX_LOCAL_TOKEN_SECONDS = 7L * 24 * 60 * 60
    private val appIdPattern = Regex("[1-9][0-9]{0,11}")
    private val markerPattern = Regex(
        "\\b(VK_AUTH_REQUIRED|VK_AUTH_INVALID|VK_NOT_ALLOWED|VK_SESSION_MISMATCH|VK_SERVER_MISCONFIGURED)\\b" +
            "(?:\\s+app_id=([0-9]{1,12}))?(?:\\s+flow=(vkid|legacy))?(?:\\s+redirect=([A-Za-z0-9_-]{1,512}))?"
    )

    fun validAppId(value: Long): Boolean = value > 0 && appIdPattern.matches(value.toString())

    fun parseAppId(raw: String): Long? =
        raw.trim().takeIf { appIdPattern.matches(it) }?.toLongOrNull()?.takeIf(::validAppId)

    /** Проверка адреса возврата так же, как на сервере: https или vk<app_id>://. */
    fun validRedirectUri(raw: String): Boolean = runCatching {
        if (raw.length !in 1..256) return false
        val uri = URI(raw)
        val scheme = uri.scheme ?: return false
        val customScheme = scheme.length > 2 && scheme.startsWith("vk") && scheme.drop(2).all(Char::isDigit)
        (scheme == "https" || customScheme) && !uri.host.isNullOrEmpty() &&
            uri.rawUserInfo == null && uri.rawQuery == null && uri.rawFragment == null
    }.getOrDefault(false)

    /** Совпадает ли адрес навигации с адресом возврата (без учёта query). */
    fun isRedirect(raw: String, redirectUri: String): Boolean = runCatching {
        if (raw.length > 16_384) return false
        val target = URI(raw)
        val expected = URI(redirectUri)
        target.scheme.equals(expected.scheme, ignoreCase = true) &&
            target.host.equals(expected.host, ignoreCase = true) &&
            target.port == expected.port && target.rawUserInfo == null &&
            (target.rawPath ?: "").ifEmpty { "/" } == (expected.rawPath ?: "").ifEmpty { "/" }
    }.getOrDefault(false)

    /** VK ID OAuth 2.1 с PKCE (S256). */
    fun vkIdAuthorizeUrl(app: VkServerAuthApp, state: String, challenge: String): String {
        require(validAppId(app.appId) && app.flow == VkServerAuthFlow.VK_ID)
        require(state.matches(Regex("[A-Za-z0-9_-]{32,128}")))
        require(challenge.matches(Regex("[A-Za-z0-9_-]{43}")))
        return "https://id.vk.ru/authorize?" + VkApiProtocol.encode(linkedMapOf(
            "response_type" to "code",
            "client_id" to app.appId.toString(),
            "redirect_uri" to app.effectiveRedirectUri,
            "scope" to "vkid.personal_info",
            "state" to state,
            "code_challenge" to challenge,
            "code_challenge_method" to "S256",
        ))
    }

    /** Разбор возврата VK ID: ?code=...&state=...&device_id=... */
    fun vkIdCallback(raw: String, app: VkServerAuthApp, expectedState: String): VkIdAuthCode {
        try {
            require(isRedirect(raw, app.effectiveRedirectUri))
            val uri = URI(raw)
            val fields = mutableMapOf<String, String>()
            uri.rawQuery.orEmpty().split('&').filter { it.isNotEmpty() }.forEach {
                val pair = it.split('=', limit = 2)
                val key = URLDecoder.decode(pair[0], "UTF-8")
                require(key.isNotEmpty() && !fields.containsKey(key))
                fields[key] = URLDecoder.decode(pair.getOrElse(1) { "" }, "UTF-8")
            }
            val state = fields["state"].orEmpty()
            if (state.isEmpty()) throw VkOAuthProtocol.Rejected(VkOAuthProtocol.Rejection.MISSING_STATE)
            if (!java.security.MessageDigest.isEqual(state.toByteArray(), expectedState.toByteArray())) {
                throw VkOAuthProtocol.Rejected(VkOAuthProtocol.Rejection.STATE_MISMATCH)
            }
            if (fields.containsKey("error")) throw VkOAuthProtocol.Rejected(VkOAuthProtocol.Rejection.DENIED)
            val code = fields["code"].orEmpty()
            val device = fields["device_id"].orEmpty()
            require(code.length in 1..4096 && device.length in 1..4096)
            return VkIdAuthCode(code, device)
        } catch (error: VkOAuthProtocol.Rejected) {
            throw error
        } catch (_: Exception) {
            throw VkOAuthProtocol.Rejected(VkOAuthProtocol.Rejection.MALFORMED)
        }
    }

    /** Поля запроса обмена кода на токен (публичный клиент, без секрета). */
    fun vkIdTokenRequest(app: VkServerAuthApp, code: VkIdAuthCode, verifier: String, state: String): Map<String, String> =
        linkedMapOf(
            "grant_type" to "authorization_code",
            "code" to code.code,
            "code_verifier" to verifier,
            "client_id" to app.appId.toString(),
            "device_id" to code.deviceId,
            "redirect_uri" to app.effectiveRedirectUri,
            "state" to state,
        )

    /** Продление токена VK ID по refresh_token. */
    fun vkIdRefreshRequest(app: VkServerAuthApp, session: VkServerAuthSession, state: String): Map<String, String> {
        require(session.canRefresh && session.appId == app.appId)
        return linkedMapOf(
            "grant_type" to "refresh_token",
            "refresh_token" to session.refreshToken,
            "client_id" to app.appId.toString(),
            "device_id" to session.deviceId,
            "state" to state,
        )
    }

    fun vkIdTokenResponse(
        json: JSONObject,
        app: VkServerAuthApp,
        expectedState: String,
        deviceId: String,
        nowMs: Long,
        previous: VkServerAuthSession? = null,
    ): VkServerAuthSession {
        if (json.has("error")) throw VkOAuthProtocol.Rejected(VkOAuthProtocol.Rejection.DENIED)
        json.optString("state").takeIf { it.isNotEmpty() }?.let {
            if (!java.security.MessageDigest.isEqual(it.toByteArray(), expectedState.toByteArray())) {
                throw VkOAuthProtocol.Rejected(VkOAuthProtocol.Rejection.STATE_MISMATCH)
            }
        }
        val token = json.optString("access_token")
        if (token.length !in 1..8192 || !token.matches(Regex("[A-Za-z0-9._~+/-]+=*"))) {
            throw VkOAuthProtocol.Rejected(VkOAuthProtocol.Rejection.MALFORMED)
        }
        val userId = json.opt("user_id")?.toString()?.toLongOrNull()?.takeIf { it > 0 }
            ?: previous?.userId
            ?: throw VkOAuthProtocol.Rejected(VkOAuthProtocol.Rejection.MALFORMED)
        if (previous != null && previous.userId != userId) {
            throw VkOAuthProtocol.Rejected(VkOAuthProtocol.Rejection.MALFORMED)
        }
        val refresh = json.optString("refresh_token").takeIf { it.length in 1..8192 }
            ?: previous?.refreshToken.orEmpty()
        val seconds = json.optLong("expires_in", 0L)
        val localSeconds = if (seconds <= 0L) MAX_LOCAL_TOKEN_SECONDS else minOf(seconds, MAX_LOCAL_TOKEN_SECONDS)
        return VkServerAuthSession(
            appId = app.appId,
            userId = userId,
            token = token,
            expiresAtMs = Math.addExact(nowMs, localSeconds * 1000),
            refreshToken = refresh,
            deviceId = deviceId,
        )
    }

    /**
     * Implicit-flow OAuth VK-приложения администратора (способ legacy). scope не запрашивается:
     * серверу нужен только факт входа и VK ID. revoke=1 заставляет VK заново
     * показать выбор аккаунта (нужно для смены аккаунта).
     */
    fun authorizeUrl(appId: Long, state: String, chooseAccount: Boolean): String {
        require(validAppId(appId))
        require(state.matches(Regex("[A-Za-z0-9_-]{32,128}")))
        val fields = linkedMapOf(
            "client_id" to appId.toString(),
            "redirect_uri" to REDIRECT,
            "display" to "mobile",
            "response_type" to "token",
            "v" to API_VERSION,
            "state" to state,
        )
        if (chooseAccount) fields["revoke"] = "1"
        return "https://oauth.vk.ru/authorize?" + VkApiProtocol.encode(fields)
    }

    /**
     * Проверка ответа делегирована VkOAuthProtocol.callback: адрес redirect,
     * state, отсутствие query и формат токена. Здесь дополнительно читается user_id,
     * который тот же метод уже проверил.
     */
    fun callback(raw: String, expectedState: String, appId: Long, nowMs: Long): VkServerAuthSession {
        val token = VkOAuthProtocol.callback(raw, expectedState, nowMs)
        val fragment = URI(raw).rawFragment.orEmpty()
        val fields = fragment.split('&').associate {
            val pair = it.split('=', limit = 2)
            URLDecoder.decode(pair[0], "UTF-8") to URLDecoder.decode(pair.getOrElse(1) { "" }, "UTF-8")
        }
        val userId = fields["user_id"]?.toLongOrNull()
            ?: throw VkOAuthProtocol.Rejected(VkOAuthProtocol.Rejection.MALFORMED)
        val seconds = fields["expires_in"]?.toLongOrNull() ?: 0L
        val localSeconds = if (seconds <= 0L) MAX_LOCAL_TOKEN_SECONDS else minOf(seconds, MAX_LOCAL_TOKEN_SECONDS)
        val expiresAt = minOf(token.expiresAt, Math.addExact(nowMs, localSeconds * 1000))
        return VkServerAuthSession(appId = appId, userId = userId, token = token.value, expiresAtMs = expiresAt)
    }

    /** Разбор строки журнала Go-клиента с FATAL_AUTH. */
    fun parseSignal(line: String): VkServerAuthSignal? {
        if (!line.contains("FATAL_AUTH")) return null
        val match = markerPattern.find(line) ?: return null
        val failure = when (match.groupValues[1]) {
            "VK_AUTH_REQUIRED" -> VkServerAuthFailure.REQUIRED
            "VK_AUTH_INVALID" -> VkServerAuthFailure.INVALID
            "VK_NOT_ALLOWED" -> VkServerAuthFailure.NOT_ALLOWED
            "VK_SESSION_MISMATCH" -> VkServerAuthFailure.SESSION_MISMATCH
            else -> VkServerAuthFailure.SERVER_MISCONFIGURED
        }
        val redirect = match.groupValues[4].takeIf { it.isNotEmpty() }?.let {
            runCatching { String(java.util.Base64.getUrlDecoder().decode(it), Charsets.UTF_8) }.getOrNull()
        }?.takeIf(::validRedirectUri).orEmpty()
        return VkServerAuthSignal(
            failure = failure,
            appId = parseAppId(match.groupValues[2]),
            flow = VkServerAuthFlow.fromWire(match.groupValues[3].ifEmpty { null }),
            redirectUri = redirect,
        )
    }

    fun issueTitle(failure: VkServerAuthFailure): String = when (failure) {
        VkServerAuthFailure.REQUIRED -> "Нужен вход через VK"
        VkServerAuthFailure.INVALID -> "Вход через VK устарел"
        VkServerAuthFailure.NOT_ALLOWED -> "VK-аккаунт не владелец сервера"
        VkServerAuthFailure.SESSION_MISMATCH -> "Сменился VK-аккаунт"
        VkServerAuthFailure.SERVER_MISCONFIGURED -> "VK-авторизация сервера не настроена"
    }

    fun issueAction(failure: VkServerAuthFailure): String = when (failure) {
        VkServerAuthFailure.REQUIRED ->
            "Сервер пускает только после входа через VK. Нажмите «Войти через VK», затем подключитесь снова."
        VkServerAuthFailure.INVALID ->
            "VK не подтвердил прежний вход. Нажмите «Войти через VK» и подключитесь снова."
        VkServerAuthFailure.NOT_ALLOWED ->
            "Главный пароль сервера работает только с VK-аккаунтом владельца. Войдите в VK под аккаунтом владельца."
        VkServerAuthFailure.SESSION_MISMATCH ->
            "Подключитесь заново: сессия туннеля привязана к одному VK-аккаунту."
        VkServerAuthFailure.SERVER_MISCONFIGURED ->
            "Администратору нужно проверить ID VK-приложения, сервисный ключ и VK ID владельца на сервере."
    }

    fun canLogin(failure: VkServerAuthFailure): Boolean = failure in setOf(
        VkServerAuthFailure.REQUIRED,
        VkServerAuthFailure.INVALID,
        VkServerAuthFailure.NOT_ALLOWED,
    )

    fun encode(session: VkServerAuthSession): String = JSONObject()
        .put("app_id", session.appId)
        .put("user_id", session.userId)
        .put("token", session.token)
        .put("expires_at", session.expiresAtMs)
        .put("refresh_token", session.refreshToken)
        .put("device_id", session.deviceId)
        .toString()

    fun decode(raw: String?): VkServerAuthSession? = runCatching {
        val json = JSONObject(raw ?: return null)
        VkServerAuthSession(
            appId = json.getLong("app_id"),
            userId = json.getLong("user_id"),
            token = json.getString("token"),
            expiresAtMs = json.getLong("expires_at"),
            refreshToken = json.optString("refresh_token"),
            deviceId = json.optString("device_id"),
        )
    }.getOrNull()
}

/**
 * Токены хранятся зашифрованными ключом Android Keystore, как и другие секреты
 * приложения: отдельно для каждого VK-приложения сервера.
 *
 * Токен отправляется только тем серверам, которые сами потребовали вход через VK
 * (связка «адрес сервера → app_id» запоминается по отказу VK_AUTH_REQUIRED).
 * Серверы без VK-авторизации токен не получают.
 */
internal class VkServerAuthStore(context: Context) {
    private val appContext = context.applicationContext
    private val prefs = appContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
    private val secure = SecureStringStore(appContext)

    fun session(appId: Long? = appId()): VkServerAuthSession? {
        val id = appId?.takeIf(VkServerAuthProtocol::validAppId) ?: return null
        val raw = runCatching { secure.decrypt(prefs.getString(sessionKey(id), null)) }.getOrNull()
        return VkServerAuthProtocol.decode(raw)?.takeIf { it.appId == id }
    }

    /** Токен для запуска к серверу [peer], если этот сервер требует VK и вход действителен. */
    fun tokenForConnection(peer: String, nowMs: Long = System.currentTimeMillis()): String {
        val appId = serverAppId(peer) ?: return ""
        return session(appId)?.takeIf { it.isValid(nowMs) }?.token.orEmpty()
    }

    /** Приложение VK, которое требует сервер [peer], и сохранённый вход в него. */
    fun forServer(peer: String): Pair<VkServerAuthApp, VkServerAuthSession?>? {
        val app = app(serverAppId(peer) ?: return null) ?: return null
        return app to session(app.appId)
    }

    fun save(session: VkServerAuthSession) {
        check(prefs.edit()
            .putString(sessionKey(session.appId), secure.encrypt(VkServerAuthProtocol.encode(session)))
            .putLong(KEY_APP_ID, session.appId)
            .commit()) { "VK_SERVER_AUTH_SAVE" }
    }

    fun clearToken(appId: Long? = appId()) {
        val id = appId?.takeIf(VkServerAuthProtocol::validAppId) ?: return
        prefs.edit().remove(sessionKey(id)).apply()
    }

    /** ID VK-приложения, которое последним запросил сервер. */
    fun appId(): Long? = prefs.getLong(KEY_APP_ID, 0L).takeIf(VkServerAuthProtocol::validAppId)

    /** Способ входа для приложения [appId], как его последний раз сообщил сервер. */
    fun app(appId: Long? = appId()): VkServerAuthApp? {
        val id = appId?.takeIf(VkServerAuthProtocol::validAppId) ?: return null
        val flow = VkServerAuthFlow.fromWire(prefs.getString("app_${id}_flow", null))
        val redirect = prefs.getString("app_${id}_redirect", null).orEmpty()
            .takeIf(VkServerAuthProtocol::validRedirectUri).orEmpty()
        return VkServerAuthApp(id, flow, redirect)
    }

    fun rememberServer(peer: String?, app: VkServerAuthApp) {
        if (!VkServerAuthProtocol.validAppId(app.appId)) return
        val editor = prefs.edit()
            .putLong(KEY_APP_ID, app.appId)
            .putString("app_${app.appId}_flow", app.flow.wire)
            .putString("app_${app.appId}_redirect", app.redirectUri)
        serverKey(peer)?.let { editor.putLong(it, app.appId) }
        editor.apply()
    }

    private fun serverAppId(peer: String): Long? =
        serverKey(peer)?.let { prefs.getLong(it, 0L) }?.takeIf(VkServerAuthProtocol::validAppId)

    private fun sessionKey(appId: Long) = "session_$appId"

    private fun serverKey(peer: String?): String? {
        val normalized = peer?.trim()?.lowercase()?.takeIf { it.isNotEmpty() } ?: return null
        val digest = MessageDigest.getInstance("SHA-256").digest(normalized.toByteArray(Charsets.UTF_8))
        return "server_" + digest.take(12).joinToString("") { "%02x".format(it) }
    }

    companion object {
        private const val PREFS = "vk-server-auth"
        private const val KEY_APP_ID = "app_id"
    }
}

/** Сетевые шаги VK ID: обмен кода и продление токена. Только с фонового потока. */
internal object VkServerAuthNetwork {
    private const val TOKEN_ENDPOINT = "https://id.vk.ru/oauth2/auth"

    fun exchangeCode(app: VkServerAuthApp, code: VkIdAuthCode, verifier: String, state: String): VkServerAuthSession {
        val client = VkHttp.builder().build()
        val json = VkHttp.request(client, TOKEN_ENDPOINT, VkServerAuthProtocol.vkIdTokenRequest(app, code, verifier, state))
        return VkServerAuthProtocol.vkIdTokenResponse(json, app, state, code.deviceId, System.currentTimeMillis())
    }

    /**
     * Токен для подключения к серверу [peer]. Просроченный вход VK ID продлевается
     * по refresh_token; при ошибке возвращается пустая строка, и сервер попросит
     * войти заново.
     */
    fun tokenForConnection(context: android.content.Context, peer: String): String {
        val store = VkServerAuthStore(context)
        val (app, session) = store.forServer(peer) ?: return ""
        session ?: return ""
        if (session.isValid()) return session.token
        if (app.flow != VkServerAuthFlow.VK_ID || !session.canRefresh) return ""
        return runCatching {
            val state = VkApiProtocol.newAttempt().state
            val client = VkHttp.builder().build()
            val json = VkHttp.request(client, TOKEN_ENDPOINT, VkServerAuthProtocol.vkIdRefreshRequest(app, session, state))
            val renewed = VkServerAuthProtocol.vkIdTokenResponse(
                json, app, state, session.deviceId, System.currentTimeMillis(), previous = session,
            )
            store.save(renewed)
            renewed.token
        }.getOrDefault("")
    }
}
