package com.panksvpn.client

import android.content.Context
import android.util.Log
import com.panksvpn.core.ClientState
import com.panksvpn.core.GeoData
import com.panksvpn.core.GeoFile
import com.panksvpn.core.RoutingProfile
import com.panksvpn.core.RoutingRules
import com.wdtt.plus.BuildConfig
import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.File
import java.util.concurrent.TimeUnit

/**
 * Keeps the geoip/geosite lists that the servers' routing rules point to.
 * They live in the app's files folder, which is Xray's asset folder.
 */
class GeoStore(context: Context) {
    private val dir = context.filesDir

    fun file(url: String) = File(dir, GeoData.fileName(url))

    /** Downloads lists that are missing or older than a day; leaves the old copy when the download fails. */
    fun update(state: ClientState, client: OkHttpClient) {
        val urls = state.subscriptions.mapNotNull { it.routingProfile }.flatMap { it.geoUrls }.toSet()
        val now = System.currentTimeMillis()
        urls.forEach { url ->
            val target = file(url)
            if (target.exists() && now - target.lastModified() in 0 until MAX_AGE) return@forEach
            runCatching { download(url, target, client) }
                .onFailure { Log.w(TAG, "Geo list ${target.name} not updated: ${it.javaClass.simpleName}") }
        }
        // Lists no server mentions any more only take space.
        val wanted = urls.map { GeoData.fileName(it) }.toSet()
        dir.listFiles { f -> f.name.startsWith("panks-geo-") && f.name !in wanted }?.forEach { it.delete() }
    }

    private fun download(url: String, target: File, client: OkHttpClient) {
        val request = Request.Builder().url(url).header("User-Agent", "PanksVPN/${BuildConfig.VERSION_NAME}").build()
        val temp = File(dir, target.name + ".part")
        client.newBuilder().readTimeout(60, TimeUnit.SECONDS).callTimeout(180, TimeUnit.SECONDS).followSslRedirects(true).build()
            .newCall(request).execute().use { reply ->
                if (reply.code != 200) throw IllegalStateException("HTTP ${reply.code}")
                if (!reply.request.url.isHttps) throw IllegalStateException("not https")
                val body = reply.body ?: throw IllegalStateException("empty")
                if (body.contentLength() > GeoData.MAX_BYTES) throw IllegalStateException("too large")
                temp.outputStream().use { out ->
                    val input = body.byteStream(); val buffer = ByteArray(64 * 1024); var total = 0L
                    while (true) {
                        val n = input.read(buffer); if (n < 0) break
                        total += n; if (total > GeoData.MAX_BYTES) throw IllegalStateException("too large")
                        out.write(buffer, 0, n)
                    }
                }
            }
        try {
            if (GeoData.categories(temp).isEmpty()) throw IllegalStateException("no categories")
            if (!temp.renameTo(target)) throw IllegalStateException("rename failed")
        } finally { temp.delete() }
    }

    private fun geo(url: String): GeoFile? {
        if (url.isBlank()) return null
        val f = file(url)
        if (!f.exists()) return null
        return runCatching { GeoFile(f.name, GeoData.categories(f)) }.getOrNull()
    }

    /** Rules ready for Xray; categories from lists that are not downloaded yet are skipped. */
    fun rules(profile: RoutingProfile?): RoutingRules.Result? {
        profile ?: return null
        return RoutingRules.build(profile, geo(profile.geositeUrl), geo(profile.geoipUrl))
            .also { if (it.dropped > 0) Log.i(TAG, "Routing: skipped ${it.dropped} entries") }
    }

    companion object {
        private const val TAG = "PanksGeo"
        private const val MAX_AGE = 24L * 3_600_000
    }
}
