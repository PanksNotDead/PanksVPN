package com.wdtt.plus.vk

import android.annotation.SuppressLint
import android.app.Activity
import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.net.http.SslError
import android.os.Bundle
import android.view.ViewGroup
import android.webkit.CookieManager
import android.webkit.SslErrorHandler
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.FrameLayout
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.OnBackPressedCallback
import androidx.lifecycle.lifecycleScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.ByteArrayInputStream

/**
 * Вход через VK для авторизации на сервере WDTT.
 *
 * flow=vkid   — VK ID OAuth 2.1 с PKCE: id.vk.ru/authorize → code на адрес
 *               возврата → обмен кода на токен без секрета (публичный клиент);
 * flow=legacy — implicit OAuth 2.0 на oauth.vk.ru с токеном во фрагменте.
 *
 * Ответ с кодом или токеном перехватывается и никогда не загружается в WebView.
 * Токен сохраняется в зашифрованном хранилище. Результат: RESULT_OK при успехе.
 */
class VkServerLoginActivity : ComponentActivity() {
    companion object {
        const val EXTRA_APP_ID = "com.wdtt.plus.vk.extra.APP_ID"
        const val EXTRA_FLOW = "com.wdtt.plus.vk.extra.FLOW"
        const val EXTRA_REDIRECT = "com.wdtt.plus.vk.extra.REDIRECT"
        const val EXTRA_CHOOSE_ACCOUNT = "com.wdtt.plus.vk.extra.CHOOSE_ACCOUNT"
        const val EXTRA_USER_ID = "com.wdtt.plus.vk.extra.USER_ID"
        private const val STATE_KEY = "oauth_state"
        private const val VERIFIER_KEY = "oauth_verifier"

        internal fun intent(context: Context, app: VkServerAuthApp, chooseAccount: Boolean = false): Intent =
            Intent(context, VkServerLoginActivity::class.java)
                .putExtra(EXTRA_APP_ID, app.appId)
                .putExtra(EXTRA_FLOW, app.flow.wire)
                .putExtra(EXTRA_REDIRECT, app.redirectUri)
                .putExtra(EXTRA_CHOOSE_ACCOUNT, chooseAccount)
    }

    private var webView: WebView? = null
    private lateinit var app: VkServerAuthApp
    private var state = ""
    private var verifier = ""
    private var finished = false

    @SuppressLint("SetJavaScriptEnabled")
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val appId = intent.getLongExtra(EXTRA_APP_ID, 0L)
        val redirect = intent.getStringExtra(EXTRA_REDIRECT).orEmpty()
        if (!VkServerAuthProtocol.validAppId(appId) ||
            (redirect.isNotEmpty() && !VkServerAuthProtocol.validRedirectUri(redirect))
        ) {
            Toast.makeText(this, "Сервер не сообщил корректное VK-приложение.", Toast.LENGTH_LONG).show()
            setResult(Activity.RESULT_CANCELED)
            finish()
            return
        }
        app = VkServerAuthApp(appId, VkServerAuthFlow.fromWire(intent.getStringExtra(EXTRA_FLOW)), redirect)
        // Новая попытка — новый state и verifier: ответ прежней попытки будет отклонён.
        val attempt = VkApiProtocol.newAttempt()
        state = savedInstanceState?.getString(STATE_KEY) ?: attempt.state
        verifier = savedInstanceState?.getString(VERIFIER_KEY) ?: attempt.verifier
        title = "Вход через VK"

        val view = WebView(this)
        webView = view
        view.settings.apply {
            javaScriptEnabled = true
            domStorageEnabled = true
            allowFileAccess = false
            allowContentAccess = false
            mixedContentMode = WebSettings.MIXED_CONTENT_NEVER_ALLOW
            saveFormData = false
            javaScriptCanOpenWindowsAutomatically = false
            setSupportMultipleWindows(false)
        }
        CookieManager.getInstance().setAcceptCookie(true)
        view.webViewClient = object : WebViewClient() {
            override fun shouldOverrideUrlLoading(v: WebView, r: WebResourceRequest): Boolean =
                if (r.isForMainFrame) handleNavigation(r.url.toString()) else false

            override fun onPageStarted(v: WebView, url: String?, favicon: Bitmap?) {
                if (handleNavigation(url.orEmpty())) v.stopLoading()
            }

            override fun shouldInterceptRequest(v: WebView, r: WebResourceRequest): WebResourceResponse? {
                val url = r.url.toString()
                // Адрес возврата с кодом/токеном никогда не загружаем: ответ разбирается локально.
                val blocked = r.url.scheme != "https" ||
                    VkServerAuthProtocol.isRedirect(url, app.effectiveRedirectUri) ||
                    VkOAuthProtocol.blockResource(url, r.isForMainFrame)
                if (!blocked) return null
                return WebResourceResponse("text/plain", "UTF-8", ByteArrayInputStream(ByteArray(0)))
            }

            override fun onReceivedSslError(v: WebView, handler: SslErrorHandler, error: SslError) {
                handler.cancel()
            }
        }
        setContentView(FrameLayout(this).apply {
            addView(view, FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT,
            ))
        })
        onBackPressedDispatcher.addCallback(this, object : OnBackPressedCallback(true) {
            override fun handleOnBackPressed() {
                val current = webView
                if (current != null && current.canGoBack()) current.goBack() else cancel()
            }
        })

        val chooseAccount = intent.getBooleanExtra(EXTRA_CHOOSE_ACCOUNT, false)
        val load = {
            view.loadUrl(
                when (app.flow) {
                    VkServerAuthFlow.LEGACY -> VkServerAuthProtocol.authorizeUrl(app.appId, state, chooseAccount)
                    VkServerAuthFlow.VK_ID -> VkServerAuthProtocol.vkIdAuthorizeUrl(
                        app,
                        state,
                        VkApiProtocol.AuthAttempt(verifier, state).challenge,
                    )
                }
            )
        }
        if (chooseAccount && app.flow == VkServerAuthFlow.VK_ID && savedInstanceState == null) {
            // У VK ID нет revoke=1: чтобы выбрать другой аккаунт, сбрасываем куки
            // WebView основного процесса перед открытием страницы входа.
            CookieManager.getInstance().removeAllCookies { load() }
        } else {
            load()
        }
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        outState.putString(STATE_KEY, state)
        outState.putString(VERIFIER_KEY, verifier)
    }

    /** true — навигация перехвачена и не должна продолжаться в WebView. */
    private fun handleNavigation(url: String): Boolean {
        val callback = when (app.flow) {
            VkServerAuthFlow.LEGACY -> VkOAuthProtocol.isCallback(url)
            VkServerAuthFlow.VK_ID -> VkServerAuthProtocol.isRedirect(url, app.effectiveRedirectUri)
        }
        if (!callback) {
            // Любая другая страница с токеном в query/fragment — не наш ответ.
            return VkOAuthProtocol.containsCredential(url)
        }
        if (finished) return true
        finished = true
        when (app.flow) {
            VkServerAuthFlow.LEGACY -> complete {
                VkServerAuthProtocol.callback(url, state, app.appId, System.currentTimeMillis())
            }
            VkServerAuthFlow.VK_ID -> {
                val code = try {
                    VkServerAuthProtocol.vkIdCallback(url, app, state)
                } catch (error: VkOAuthProtocol.Rejected) {
                    fail(error)
                    return true
                }
                webView?.visibility = android.view.View.INVISIBLE
                lifecycleScope.launch {
                    val result = withContext(Dispatchers.IO) {
                        runCatching { VkServerAuthNetwork.exchangeCode(app, code, verifier, state) }
                    }
                    complete { result.getOrThrow() }
                }
            }
        }
        return true
    }

    private fun complete(produce: () -> VkServerAuthSession) {
        try {
            val session = produce()
            VkServerAuthStore(this).save(session)
            Toast.makeText(this, "Вход через VK выполнен (id${session.userId})", Toast.LENGTH_SHORT).show()
            setResult(Activity.RESULT_OK, Intent().putExtra(EXTRA_USER_ID, session.userId))
            finish()
        } catch (error: VkOAuthProtocol.Rejected) {
            fail(error)
        } catch (_: VkHttpFailure) {
            Toast.makeText(this, "VK ID отклонил вход. Проверьте настройки VK-приложения сервера.", Toast.LENGTH_LONG).show()
            setResult(Activity.RESULT_CANCELED)
            finish()
        } catch (_: Exception) {
            Toast.makeText(this, "Не удалось завершить вход через VK.", Toast.LENGTH_LONG).show()
            setResult(Activity.RESULT_CANCELED)
            finish()
        }
    }

    private fun fail(error: VkOAuthProtocol.Rejected) {
        val message = when (error.reason) {
            VkOAuthProtocol.Rejection.DENIED -> "Вход через VK отменён."
            VkOAuthProtocol.Rejection.STATE_MISMATCH,
            VkOAuthProtocol.Rejection.MISSING_STATE -> "Ответ VK относится к другой попытке входа."
            else -> "Ответ VK не прошёл проверку."
        }
        Toast.makeText(this, message, Toast.LENGTH_LONG).show()
        setResult(Activity.RESULT_CANCELED)
        finish()
    }

    private fun cancel() {
        if (!finished) {
            finished = true
            setResult(Activity.RESULT_CANCELED)
        }
        finish()
    }

    override fun onDestroy() {
        webView?.apply {
            stopLoading()
            webViewClient = WebViewClient()
            destroy()
        }
        webView = null
        super.onDestroy()
    }
}
