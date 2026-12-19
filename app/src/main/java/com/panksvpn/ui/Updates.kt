package com.panksvpn.ui

import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import androidx.core.content.FileProvider
import com.wdtt.plus.BuildConfig
import org.json.JSONArray
import java.io.File
import java.net.HttpURLConnection
import java.net.URL
import java.security.MessageDigest

/** New versions of PanksVPN and PanksVPN Admin come from the project's GitHub releases. */
object Updates {
    const val REPO = "PanksNotDead/PanksVPN"
    private const val API = "https://api.github.com/repos/$REPO/releases?per_page=10"
    private const val MAX_APK = 200L * 1024 * 1024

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

    /** Downloads and checks the file: the checksum of the release and the same signature as this app. */
    fun download(context: Context, release: Release, progress: (Int) -> Unit): File {
        val dir = File(context.cacheDir, "updates").apply { mkdirs(); listFiles()?.forEach { it.delete() } }
        val file = File(dir, release.apkName)
        var url = URL(release.apkUrl)
        var c: HttpURLConnection
        var hops = 0
        while (true) {
            c = url.openConnection() as HttpURLConnection
            c.instanceFollowRedirects = false; c.connectTimeout = 15_000; c.readTimeout = 30_000
            c.setRequestProperty("User-Agent", "PanksVPN/${BuildConfig.VERSION_NAME}")
            val code = c.responseCode
            if (code in 300..399 && hops++ < 5) {
                val next = URL(url, c.getHeaderField("Location")); c.disconnect()
                if (next.protocol != "https") throw IllegalStateException("Небезопасная ссылка на файл")
                url = next; continue
            }
            if (code != 200) throw IllegalStateException("Файл не скачался: $code")
            break
        }
        val total = c.contentLengthLong
        if (total > MAX_APK) throw IllegalStateException("Файл слишком большой")
        val digest = MessageDigest.getInstance("SHA-256")
        c.inputStream.use { input ->
            file.outputStream().use { out ->
                val buffer = ByteArray(64 * 1024); var done = 0L; var shown = -1
                while (true) {
                    val n = input.read(buffer); if (n < 0) break
                    done += n; if (done > MAX_APK) throw IllegalStateException("Файл слишком большой")
                    digest.update(buffer, 0, n); out.write(buffer, 0, n)
                    if (total > 0) { val p = (done * 100 / total).toInt(); if (p != shown) { shown = p; progress(p) } }
                }
            }
        }
        c.disconnect()
        val sha = digest.digest().joinToString("") { "%02x".format(it) }
        if (sha != release.sha256) { file.delete(); throw IllegalStateException("Файл повреждён: контрольная сумма не совпала") }
        if (!sameSigner(context, file)) { file.delete(); throw IllegalStateException("Файл подписан другим ключом. Установите его вручную со страницы релиза") }
        return file
    }

    @Suppress("DEPRECATION")
    private fun sameSigner(context: Context, file: File): Boolean {
        val pm = context.packageManager
        val flags = if (Build.VERSION.SDK_INT >= 28) PackageManager.GET_SIGNING_CERTIFICATES else PackageManager.GET_SIGNATURES
        val archive = pm.getPackageArchiveInfo(file.absolutePath, flags) ?: return false
        if (archive.packageName != context.packageName) return false
        val installed = pm.getPackageInfo(context.packageName, flags)
        fun signers(info: android.content.pm.PackageInfo) = (if (Build.VERSION.SDK_INT >= 28) info.signingInfo?.apkContentsSigners else info.signatures)
            .orEmpty().map { MessageDigest.getInstance("SHA-256").digest(it.toByteArray()).toList() }.toSet()
        val a = signers(archive)
        return a.isNotEmpty() && a == signers(installed)
    }

    fun canInstall(context: Context) = context.packageManager.canRequestPackageInstalls()

    fun permissionIntent(context: Context) =
        Intent(android.provider.Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES, android.net.Uri.parse("package:${context.packageName}"))

    fun install(context: Context, file: File) {
        val uri = FileProvider.getUriForFile(context, "${context.packageName}.files", file)
        context.startActivity(Intent(Intent.ACTION_VIEW).setDataAndType(uri, "application/vnd.android.package-archive")
            .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_ACTIVITY_NEW_TASK))
    }
}
