package com.wdtt.plus.vk

import android.annotation.SuppressLint
import android.app.Activity
import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.net.http.SslError
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.view.Gravity
import android.view.ViewGroup
import android.webkit.CookieManager
import android.webkit.SslErrorHandler
import android.webkit.WebResourceRequest
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.OnBackPressedCallback

/**
 * Вход в VK для звонков: обычная страница vk.ru, на которой пользователь сам
 * вводит логин, пароль и код подтверждения. Приложение их не видит и не
 * сохраняет — после входа из хранилища WebView берутся только cookies сессии
 * (remixsid и p). Затем cookies WebView очищаются, чтобы сессия хранилась
 * только в зашифрованном виде.
 */
class VkCallLoginActivity : ComponentActivity() {
    companion object {
        private const val START_URL = "https://vk.ru/"
        private const val POLL_MS = 1_200L
        // remixsid появляется раньше p; ждём p ещё немного, затем сохраняем как есть.
        private const val WAIT_FOR_P_MS = 8_000L

        fun intent(context: Context): Intent = Intent(context, VkCallLoginActivity::class.java)
    }

    private val handler = Handler(Looper.getMainLooper())
    private var webView: WebView? = null
    private var status: TextView? = null
    private var finished = false
    private var remixsidSeenAt = 0L

    private val poll = object : Runnable {
        override fun run() {
            if (finished) return
            tryHarvest()
            handler.postDelayed(this, POLL_MS)
        }
    }

    @SuppressLint("SetJavaScriptEnabled")
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        title = "Вход в VK для звонков"

        val note = TextView(this).apply {
            text = "Войдите в аккаунт VK. Лучше использовать отдельный аккаунт: он будет виден в звонке как участник."
            setPadding(32, 24, 32, 8)
        }
        val statusView = TextView(this).apply {
            text = "Ожидаю входа…"
            gravity = Gravity.CENTER
            setPadding(32, 8, 32, 24)
        }
        status = statusView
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
        val cookies = CookieManager.getInstance()
        cookies.setAcceptCookie(true)
        cookies.setAcceptThirdPartyCookies(view, true)
        view.webViewClient = object : WebViewClient() {
            override fun shouldOverrideUrlLoading(v: WebView, r: WebResourceRequest): Boolean =
                r.url.scheme != "https" // intent://, vk:// и прочее в WebView не открываем

            override fun onPageStarted(v: WebView, url: String?, favicon: Bitmap?) {
                tryHarvest()
            }

            override fun onPageFinished(v: WebView, url: String?) {
                tryHarvest()
            }

            override fun onReceivedSslError(v: WebView, h: SslErrorHandler, e: SslError) {
                h.cancel()
            }
        }
        setContentView(LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            addView(note, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
            addView(view, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f))
            addView(statusView, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
        })
        onBackPressedDispatcher.addCallback(this, object : OnBackPressedCallback(true) {
            override fun handleOnBackPressed() {
                val current = webView
                if (current != null && current.canGoBack()) current.goBack() else cancel()
            }
        })

        if (savedInstanceState == null) {
            // Чистый вход: прежние cookies не должны подставить чужой аккаунт.
            cookies.removeAllCookies {
                view.loadUrl(START_URL)
                handler.postDelayed(poll, POLL_MS)
            }
        } else {
            view.loadUrl(START_URL)
            handler.postDelayed(poll, POLL_MS)
        }
    }

    private fun tryHarvest() {
        if (finished) return
        val cookies = CookieManager.getInstance()
        val site = cookies.getCookie("https://vk.ru")
        val login = cookies.getCookie("https://login.vk.ru")
        val header = VkCallCookies.header(site, login) ?: run {
            status?.text = "Ожидаю входа…"
            return
        }
        val now = System.currentTimeMillis()
        if (!VkCallCookies.hasLoginCookie(login)) {
            if (remixsidSeenAt == 0L) remixsidSeenAt = now
            if (now - remixsidSeenAt < WAIT_FOR_P_MS) {
                status?.text = "Завершаю вход…"
                return
            }
        }
        finished = true
        handler.removeCallbacks(poll)
        try {
            VkCallSessionStore(this).save(header)
            Toast.makeText(this, "Вход в VK выполнен", Toast.LENGTH_SHORT).show()
            setResult(Activity.RESULT_OK)
        } catch (_: Exception) {
            Toast.makeText(this, "Не удалось сохранить вход в VK", Toast.LENGTH_LONG).show()
            setResult(Activity.RESULT_CANCELED)
        }
        // Сессия остаётся только в зашифрованном хранилище.
        cookies.removeAllCookies(null)
        cookies.flush()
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
        handler.removeCallbacks(poll)
        webView?.apply {
            stopLoading()
            webViewClient = WebViewClient()
            destroy()
        }
        webView = null
        super.onDestroy()
    }
}
