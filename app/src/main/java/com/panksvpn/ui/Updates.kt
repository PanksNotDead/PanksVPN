package com.panksvpn.ui

import android.content.Context
import android.content.Intent
import android.os.Build
import com.wdtt.plus.BuildConfig
import org.json.JSONArray
import java.net.HttpURLConnection
import java.net.URL

/** New versions of PanksVPN and PanksVPN Admin come from the project's GitHub releases. */
object Updates {
    const val REPO = "PanksNotDead/PanksVPN"
    private const val API = "https://api.github.com/repos/$REPO/releases?per_page=10"

    data class Release(val version: String, val notes: String, val apkUrl: String, val apkName: String, val sha256: String, val page: String)

    /** "1.10.0" is newer than "1.9.2"; suffixes such as "-beta" are ignored. */
    fun newer(remote: String, local: String): Boolean {
        fun parts(v: String) = v.trim().removePrefix("v").substringBefore('-').split('.').map { it.toIntOrNull() ?: 0 }
        val a = parts(remote); val b = parts(local)
        for (i in 0 until maxOf(a.size, b.size)) {
            val x = a.getOrElse(i) { 0 }; val y = b.getOrElse(i) { 0 }
            if (x != y) return x > y
        }
        return false
    }

    /** The file for this phone: its processor first, the universal file when there is none. */
    fun pickApk(names: List<String>, role: String, abis: List<String>): String? =
        abis.map { "PanksVPN-$role-$it.apk" }.firstOrNull { it in names } ?: "PanksVPN-$role-universal.apk".takeIf { it in names }

    fun parseSums(text: String): Map<String, String> = text.lines().mapNotNull { line ->
        val parts = line.trim().split(Regex("\\s+"), limit = 2)
        if (parts.size == 2 && parts[0].length == 64) parts[1].trimStart('*') to parts[0].lowercase() else null
    }.toMap()

    /** Picks the newest release that has a file for this app. */
    fun parse(json: String, role: String, abis: List<String>, sums: (String) -> String): Release? {
        val list = JSONArray(json)
        return (0 until list.length()).map { list.getJSONObject(it) }.filter { !it.optBoolean("draft") }.mapNotNull { r ->
            val assets = r.optJSONArray("assets") ?: return@mapNotNull null
            val byName = (0 until assets.length()).map { assets.getJSONObject(it) }.associateBy { it.optString("name") }
            val name = pickApk(byName.keys.toList(), role, abis) ?: return@mapNotNull null
            val url = byName.getValue(name).optString("browser_download_url")
            if (!url.startsWith("https://github.com/$REPO/releases/download/")) return@mapNotNull null
            Triple(r, name, url) to byName["SHA256SUMS"]?.optString("browser_download_url")
        }.maxWithOrNull { x, y -> if (newer(x.first.first.optString("tag_name"), y.first.first.optString("tag_name"))) 1 else -1 }?.let { (found, sumsUrl) ->
            val (r, name, url) = found
            val sha = sumsUrl?.let { parseSums(sums(it))[name] } ?: return null
            Release(r.optString("tag_name").removePrefix("v"), r.optString("body").take(3000), url, name, sha, r.optString("html_url"))
        }
    }

    private fun get(url: String): String {
        val c = URL(url).openConnection() as HttpURLConnection
        c.connectTimeout = 15_000; c.readTimeout = 20_000
        c.setRequestProperty("Accept", "application/vnd.github+json")
        c.setRequestProperty("User-Agent", "PanksVPN/${BuildConfig.VERSION_NAME}")
        try {
            if (c.responseCode != 200) throw IllegalStateException("GitHub ответил ${c.responseCode}")
            return c.inputStream.bufferedReader().use { it.readText() }
        } finally { c.disconnect() }
    }

    /** Null when this is the newest version. Runs on a background thread. */
    fun check(): Release? {
        val release = parse(get(API), BuildConfig.FLAVOR, Build.SUPPORTED_ABIS.toList()) { get(it) } ?: return null
        return release.takeIf { newer(it.version, BuildConfig.VERSION_NAME) }
    }

    /**
     * The file is downloaded by the browser, straight from the release on GitHub. The app itself never installs
     * other apps: an app that downloads and installs packages looks like malware to Play Protect.
     */
    fun downloadIntent(release: Release): Intent = Intent(Intent.ACTION_VIEW, android.net.Uri.parse(release.apkUrl)).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
}
