package com.panksvpn.client

import android.app.job.JobInfo
import android.app.job.JobParameters
import android.app.job.JobScheduler
import android.app.job.JobService
import android.content.ComponentName
import android.content.Context
import android.os.Build
import android.util.AtomicFile
import com.panksvpn.core.ClientState
import com.panksvpn.core.HttpGet
import com.panksvpn.core.HttpReply
import com.panksvpn.core.LinkException
import com.panksvpn.core.Node
import com.panksvpn.core.NodeKind
import com.panksvpn.core.ShareLink
import com.panksvpn.core.StateCodec
import com.panksvpn.core.Subscription
import com.panksvpn.core.SubscriptionParser
import com.panksvpn.core.SubscriptionUpdater
import com.panksvpn.core.stableId
import com.wdtt.plus.BuildConfig
import com.wdtt.plus.SecureStringStore
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.File
import java.io.IOException
import java.net.InetSocketAddress
import java.net.Socket
import java.util.UUID
import java.util.concurrent.TimeUnit

class ClientRepository private constructor(private val context: Context) {
    private val secure = SecureStringStore(context)
    private val file = AtomicFile(File(context.noBackupFilesDir, "panks-state.enc"))
    private val mutex = Mutex()
    private val current = MutableStateFlow(ClientState())
    val state: StateFlow<ClientState> = current
    val loadError = MutableStateFlow(false)
    private var loaded = false

    suspend fun load() = mutex.withLock { loadLocked() }

    private suspend fun loadLocked() = withContext(Dispatchers.IO) {
        if (loaded) return@withContext
        if (file.baseFile.exists()) {
            val text = runCatching { secure.decrypt(file.readFully().toString(Charsets.UTF_8)) }.getOrNull()
            val parsed = text?.let { runCatching { StateCodec.decode(it) }.getOrNull() }
            if (parsed == null) {
                // Keep the unreadable file for diagnosis instead of silently overwriting the user's servers.
                file.baseFile.renameTo(File(file.baseFile.path + ".broken")); loadError.value = true
            } else current.value = parsed
        }
        loaded = true
    }

    suspend fun edit(change: (ClientState) -> ClientState) = mutex.withLock {
        loadLocked()
        val next = change(current.value)
        withContext(Dispatchers.IO) {
            val out = file.startWrite()
            try { out.write(secure.encrypt(StateCodec.encode(next)).toByteArray()); file.finishWrite(out) }
            catch (e: Exception) { file.failWrite(out); throw e }
        }
        current.value = next
    }

    /** Accepts subscription addresses (several lines are sources of one subscription) and server links. */
    suspend fun add(input: String): String {
        val lines = input.trim().lines().map { unwrap(it.trim()) }.filter { it.isNotEmpty() }
        if (lines.isEmpty()) throw LinkException("Буфер обмена пуст")
        val urls = lines.filter { it.startsWith("http", true) }
        if (urls.any { SubscriptionParser.cleanUrl(it) == null })
            throw LinkException("Подписка должна начинаться с https://, иначе ключи доступа можно перехватить")
        if (urls.isNotEmpty()) {
            val draft = Subscription(stableId(urls.first()), java.net.URI(urls.first()).host.orEmpty(), urls.distinct())
            val result = withContext(Dispatchers.IO) { updater.update(draft) }
            if (result.nodes.isEmpty()) throw LinkException("Не удалось загрузить подписку. ${result.error}")
            edit { s -> s.copy(subscriptions = s.subscriptions.filter { it.id != result.id } + result,
                selectedId = if (s.selected == null) result.nodes.first().id else s.selectedId) }
            afterRefresh()
            return "Добавлена подписка «${result.title}», серверов: ${result.nodes.size}"
        }
        val nodes = lines.mapNotNull(ShareLink::parseNode)
        if (nodes.isEmpty()) throw LinkException("Не найдено ни подписки, ни ссылки на сервер")
        edit { s -> s.copy(manual = (s.manual + nodes).distinctBy { it.id }, selectedId = nodes.first().id) }
        return if (nodes.size == 1) "Добавлен сервер «${nodes.first().name}»" else "Добавлено серверов: ${nodes.size}"
    }

    private fun unwrap(value: String): String =
        if (value.startsWith("panksvpn://", true)) android.net.Uri.parse(value).getQueryParameter("url").orEmpty() else value

    /** Returns the refreshed subscriptions, so the screen can say how it went. */
    suspend fun refresh(id: String? = null, onlyStale: Boolean = false): List<Subscription> {
        load()
        val now = System.currentTimeMillis()
        val before = current.value
        val targets = before.subscriptions.filter { (id == null || it.id == id) && (!onlyStale || it.isStale(now)) }
        if (targets.isEmpty()) { afterRefresh(); return emptyList() }
        val results = coroutineScope { targets.map { async(Dispatchers.IO) { updater.update(it) } }.awaitAll() }.associateBy { it.id }
        edit { s -> s.copy(subscriptions = s.subscriptions.map { results[it.id] ?: it }) }
        afterRefresh()
        applyNewRules(before)
        return results.values.toList()
    }

    /** New rules from the server take effect at once: a running Xray connection is restarted with them. */
    private suspend fun applyNewRules(before: ClientState) {
        val after = current.value
        val ui = Connection.ui.first()
        if (ui.phase == Phase.OFF) return
        val node = after.allNodes.firstOrNull { it.id == ui.nodeId } ?: return
        if (node.kind != NodeKind.XRAY || before.routingFor(node) == after.routingFor(node)) return
        runCatching { Connection.connect(context, node, after) }
    }

    suspend fun setHours(subscriptionId: String, hours: Int) = edit { s ->
        s.copy(subscriptions = s.subscriptions.map { if (it.id == subscriptionId) it.copy(updateHours = hours.coerceIn(1, 168), hoursByUser = true) else it })
    }

    /** Geo lists for the servers' routing rules and the expiry reminders follow every refresh. */
    private suspend fun afterRefresh() = withContext(Dispatchers.IO) {
        runCatching { GeoStore(context).update(current.value, client) }
        runCatching { ExpiryReminders.schedule(context, current.value) }
    }

    suspend fun remove(subscriptionId: String? = null, nodeId: String? = null) {
        edit { s -> s.copy(subscriptions = s.subscriptions.filter { it.id != subscriptionId }, manual = s.manual.filter { it.id != nodeId }) }
        if (subscriptionId != null) afterRefresh()
    }

    private val deviceId: String by lazy {
        val prefs = context.getSharedPreferences("panks-device", Context.MODE_PRIVATE)
        prefs.getString("id", null) ?: UUID.randomUUID().toString().also { prefs.edit().putString("id", it).apply() }
    }

    private val client = OkHttpClient.Builder().connectTimeout(8, TimeUnit.SECONDS).readTimeout(15, TimeUnit.SECONDS)
        .callTimeout(25, TimeUnit.SECONDS).followSslRedirects(false).build()

    private val updater = SubscriptionUpdater(HttpGet { url ->
        // The panel uses these headers for its device limit. The id is random, not a hardware number.
        val request = Request.Builder().url(url).header("User-Agent", "PanksVPN/${BuildConfig.VERSION_NAME}")
            .header("Accept", "text/plain, */*").header("X-HWID", deviceId).header("X-Device-OS", "Android")
            .header("X-Ver-OS", Build.VERSION.RELEASE).header("X-Device-Model", Build.MODEL.filter { it.code in 32..126 }).build()
        client.newCall(request).execute().use { r ->
            val source = r.body!!.source()
            source.request(MAX_BODY + 1)
            if (source.buffer.size > MAX_BODY) throw IOException("Subscription is too large")
            HttpReply(r.code, source.buffer.readUtf8(), r.headers.toMultimap().mapKeys { it.key.lowercase() }.mapValues { it.value.joinToString(",") })
        }
    })

    /** Time to open a TCP connection; no ICMP ping. Null for WDTT, whose UDP port does not answer strangers. */
    suspend fun latency(node: Node): Long? = withContext(Dispatchers.IO) {
        if (node.kind == NodeKind.WDTT) return@withContext null
        runCatching {
            val address = InetSocketAddress(node.host, node.port); val start = System.nanoTime()
            Socket().use { it.connect(address, 4_000) }
            (System.nanoTime() - start) / 1_000_000
        }.getOrDefault(-1L)
    }

    companion object {
        private const val MAX_BODY = 4L * 1024 * 1024
        @Volatile private var instance: ClientRepository? = null
        fun get(context: Context): ClientRepository = instance ?: synchronized(this) {
            SubscriptionParser.allowEmulatorHttp = BuildConfig.DEBUG
            com.wdtt.plus.TunnelService.extraNotificationAction = PingResult::wdttAction
            instance ?: ClientRepository(context.applicationContext).also { instance = it }
        }
    }
}

/** Keeps subscriptions fresh even when the app is not opened. */
class RefreshJobService : JobService() {
    override fun onStartJob(params: JobParameters): Boolean {
        CoroutineScope(Dispatchers.IO).launch {
            runCatching { ClientRepository.get(applicationContext).refresh(onlyStale = true) }
            jobFinished(params, false)
        }
        return true
    }
    override fun onStopJob(params: JobParameters) = true

    companion object {
        fun schedule(context: Context) {
            val scheduler = context.getSystemService(JobScheduler::class.java)
            // Every hour each subscription is checked against its own interval (the one the server suggests or the person chose).
            scheduler.cancel(77)
            if (scheduler.getPendingJob(78) != null) return
            scheduler.schedule(JobInfo.Builder(78, ComponentName(context, RefreshJobService::class.java))
                .setRequiredNetworkType(JobInfo.NETWORK_TYPE_ANY).setPeriodic(3_600_000L).setPersisted(true).build())
        }
    }
}
