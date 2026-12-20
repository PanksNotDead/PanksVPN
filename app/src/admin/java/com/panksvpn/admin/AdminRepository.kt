package com.panksvpn.admin

import android.content.Context
import android.util.AtomicFile
import android.util.Log
import com.jcraft.jsch.ChannelExec
import com.jcraft.jsch.ChannelSftp
import com.jcraft.jsch.HostKey
import com.jcraft.jsch.HostKeyRepository
import com.jcraft.jsch.JSch
import com.jcraft.jsch.JSchException
import com.jcraft.jsch.Session
import com.jcraft.jsch.UserInfo
import com.panksvpn.admin.core.Access
import com.panksvpn.admin.core.AdminCodec
import com.panksvpn.admin.core.Backup
import com.panksvpn.admin.core.TrafficHistory
import java.time.LocalDate
import com.panksvpn.admin.core.Countries
import com.panksvpn.admin.core.AdminState
import com.panksvpn.admin.core.Fleet
import com.panksvpn.admin.core.InstallForm
import com.panksvpn.admin.core.InstallOutput
import com.panksvpn.admin.core.InstallResult
import com.panksvpn.admin.core.PanelApi
import com.panksvpn.admin.core.PanelClient
import com.panksvpn.admin.core.PanelException
import com.panksvpn.admin.core.PanelHttp
import com.panksvpn.admin.core.PanelStatus
import com.panksvpn.admin.core.Server
import com.panksvpn.admin.core.RoutingPresets
import com.panksvpn.admin.core.shellEnv
import com.panksvpn.admin.core.SyncReport
import com.panksvpn.admin.core.User
import com.wdtt.plus.SecureStringStore
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONObject
import java.io.File
import java.io.IOException
import java.security.MessageDigest
import java.util.Base64
import java.util.Properties
import java.util.UUID
import java.util.concurrent.TimeUnit

/** What is known about a server right now. A null [status] with an [error] means it does not work. */
class Live(val status: PanelStatus? = null, val clients: List<PanelClient>? = null, val error: String = "")

/** The server's key is new or changed; the person has to compare it before a password is sent. */
class UnknownHostKey(val fingerprint: String, val changed: Boolean) : Exception()

class AdminRepository private constructor(private val context: Context) {
    private val secure = SecureStringStore(context)
    private val file = AtomicFile(File(context.noBackupFilesDir, "panks-admin.enc"))
    private val lock = Mutex()
    private val fleetLock = Mutex()
    private var loaded = false
    private val stored = MutableStateFlow(AdminState())
    val state: StateFlow<AdminState> = stored
    val live = MutableStateFlow<Map<String, Live>>(emptyMap())
    val loadError = MutableStateFlow(false)

    suspend fun load() = lock.withLock { loadLocked() }

    private suspend fun loadLocked() = withContext(Dispatchers.IO) {
        if (loaded) return@withContext
        if (file.baseFile.exists()) {
            val parsed = runCatching { AdminCodec.decode(secure.decrypt(file.readFully().toString(Charsets.UTF_8))!!) }.getOrNull()
            if (parsed == null) { file.baseFile.renameTo(File(file.baseFile.path + ".broken")); loadError.value = true } else stored.value = parsed
        }
        loaded = true
    }

    private suspend fun edit(change: (AdminState) -> AdminState) = lock.withLock {
        loadLocked()
        val next = change(stored.value)
        withContext(Dispatchers.IO) {
            val out = file.startWrite()
            try { out.write(secure.encrypt(AdminCodec.encode(next)).toByteArray()); file.finishWrite(out) } catch (e: Exception) { file.failWrite(out); throw e }
        }
        stored.value = next
        runCatching { PaymentReminders.schedule(context, next) }
    }

    /** Until when the server is paid at the hosting company; reminders come 3 days, 1 day and 12 hours before. */
    suspend fun setPaid(id: String, until: Long) = edit { s -> s.copy(servers = s.servers.map { if (it.id == id) it.copy(paidUntil = until) else it }) }

    private val client = OkHttpClient.Builder().connectTimeout(8, TimeUnit.SECONDS).readTimeout(40, TimeUnit.SECONDS).callTimeout(60, TimeUnit.SECONDS)
        .followRedirects(false).build()

    fun api(server: Server) = PanelApi(PanelHttp { method, path, body ->
        val request = Request.Builder().url(server.panelUrl + path).header("Authorization", "Bearer ${server.token}").header("Accept", "application/json")
            .method(method, body?.toRequestBody("application/json".toMediaType()) ?: if (method == "POST") ByteArray(0).toRequestBody() else null).build()
        client.newCall(request).execute().use { r ->
            when (r.code) {
                200 -> r.body!!.string()
                401, 403 -> throw PanelException("Ключ управления не подошёл")
                404 -> throw PanelException("Панель не знает этот запрос. Проверьте адрес и версию")
                else -> throw PanelException("Ответ ${r.code}")
            }
        }
    })

    private fun explain(e: Throwable): String = when (e) {
        is PanelException -> e.message.orEmpty()
        is javax.net.ssl.SSLException -> "Сертификат сервера не прошёл проверку"
        is java.net.UnknownHostException -> "Домен не найден"
        else -> "Не отвечает"
    }

    /** Asks the panels themselves over HTTPS; no ICMP ping is involved. */
    suspend fun refresh() {
        load()
        val servers = stored.value.servers
        val results = coroutineScope {
            servers.map { s -> async(Dispatchers.IO) { s.id to runCatching { api(s).let { Live(it.status(), it.clients()) } }.getOrElse { Live(error = explain(it)) } } }.awaitAll()
        }.toMap()
        // Clients of a server that went down are kept from the last answer, so people do not vanish from the list.
        live.value = results.mapValues { (id, new) -> if (new.clients == null) Live(null, live.value[id]?.clients, new.error) else new }
        runCatching { recordTraffic(servers, results) }
        // Once per run every reachable server gets the current names and routing rules, without waiting for «Синхронизировать».
        val fresh = servers.filter { it.id !in settled && it.pendingCert.isEmpty() && results[it.id]?.status != null }
        if (fresh.isNotEmpty()) withContext(Dispatchers.IO) {
            fresh.forEach { server ->
                val ok = runCatching { api(server).setNaming(Countries.label(server), server.resetDay); api(server).setRouting(stored.value.routing) }.isSuccess
                if (ok) settled += server.id
            }
        }
    }

    private val settled = java.util.Collections.synchronizedSet(HashSet<String>())

    // ---- Traffic per day ----

    private val historyFile = AtomicFile(File(context.noBackupFilesDir, "panks-traffic.json"))
    private val historyLock = Mutex()
    private var historyLoaded = false
    /** Traffic per day of servers and people; a new object after every change, so screens redraw. */
    val history = MutableStateFlow(TrafficHistory())

    private suspend fun recordTraffic(servers: List<Server>, results: Map<String, Live>) = historyLock.withLock {
        withContext(Dispatchers.IO) {
            val h = if (historyLoaded) history.value else runCatching { TrafficHistory.decode(historyFile.readFully().decodeToString()) }.getOrElse { TrafficHistory() }
            historyLoaded = true
            val day = LocalDate.now(); val alive = HashSet<String>()
            servers.forEach { server ->
                val live = results[server.id] ?: return@forEach
                live.status?.let { st -> TrafficHistory.server(server.id).also { alive += it; h.record(day, it, st.sent + st.received) } }
                live.clients?.forEach { c -> TrafficHistory.user(c.email, server.id).also { alive += it; h.record(day, it, c.used) } }
            }
            // Servers that did not answer keep their counters for the next reading.
            servers.filter { results[it.id]?.status == null }.forEach { s -> alive += TrafficHistory.server(s.id); live.value[s.id]?.clients?.forEach { alive += TrafficHistory.user(it.email, s.id) } }
            h.trim(day, alive = alive)
            val out = historyFile.startWrite()
            try { out.write(h.encode().toByteArray()); historyFile.finishWrite(out) } catch (e: Exception) { historyFile.failWrite(out); throw e }
            history.value = TrafficHistory.decode(h.encode())
        }
    }

    // ---- Backup ----

    /** Everything the app knows about the servers, locked with [password]. */
    suspend fun exportBackup(password: String): ByteArray { load(); return withContext(Dispatchers.Default) { Backup.encrypt(AdminCodec.encode(stored.value), password) } }

    /** Replaces the app's servers and settings with the backup's. Throws [Backup.WrongPassword]. */
    suspend fun importBackup(data: ByteArray, password: String): Int {
        val restored = withContext(Dispatchers.Default) { AdminCodec.decode(Backup.decrypt(data, password)) }
        edit { restored }
        loadError.value = false; settled.clear(); live.value = emptyMap()
        runCatching { refresh() }
        return restored.servers.size
    }

    // ---- Replacing a server ----

    /**
     * Server [newId] takes over from [oldId]: people limited to the old server get the new one instead,
     * everyone else already has every server. With [removeOld] the old server leaves the app.
     */
    suspend fun replaceServer(oldId: String, newId: String, removeOld: Boolean): SyncReport {
        refresh()
        val old = stored.value.servers.first { it.id == oldId }; val new = stored.value.servers.first { it.id == newId }
        if (old.domain == new.domain) throw PanelException("Выберите другой сервер")
        val users = users(stored.value, live.value).map { u ->
            if (old.domain !in u.access.domains) u else u.copy(access = u.access.copy(domains = u.access.domains - old.domain + new.domain))
        }
        if (removeOld) { edit { it.copy(servers = it.servers.filter { s -> s.id != oldId }) }; live.value = live.value - oldId }
        return sync(users)
    }

    private fun fleet(s: AdminState = stored.value) = Fleet(s.vpn, s.deleted, ::api)

    fun users(s: AdminState, l: Map<String, Live>): List<User> =
        Fleet(s.vpn, s.deleted, ::api).users(s.vpn.mapNotNull { x -> l[x.id]?.clients?.let { x to it } }.toMap())

    private suspend fun sync(users: List<User>, skip: (User, Server) -> Boolean = { _, _ -> false }): SyncReport = fleetLock.withLock {
        withContext(Dispatchers.IO) { fleet().sync(users, skip) }.also { refresh() }
    }

    suspend fun syncAll(): SyncReport {
        load()
        withContext(Dispatchers.IO) {
            stored.value.servers.filter { it.pendingCert.isNotEmpty() }.forEach { finishSetup(it) }
            // A server added by hand or reinstalled gets the same rules and naming as the others.
            stored.value.servers.forEach {
                runCatching { api(it).setRouting(stored.value.routing) }
                runCatching { api(it).setNaming(Countries.label(it), it.resetDay) }
            }
        }
        refresh(); return sync(users(stored.value, live.value))
    }

    /** Saves the routing profile and hands it to every server; returns the servers that could not take it. */
    suspend fun applyRouting(json: String): List<String> {
        val normalized = RoutingPresets.normalize(json)
        edit { it.copy(routing = normalized) }
        return withContext(Dispatchers.IO) {
            stored.value.servers.filter { it.pendingCert.isEmpty() }.mapNotNull { server ->
                runCatching { retry { api(server).setRouting(normalized) } }.exceptionOrNull()?.let { "${server.name}: ${explain(it)}" }
            }
        }
    }

    suspend fun addUsers(names: List<String>, expiry: Long, group: String, access: Access = Access(), resetDay: Int = 0, limitGb: Int = 0): SyncReport {
        if (stored.value.servers.isEmpty()) throw PanelException("Сначала добавьте сервер")
        refresh()
        val known = users(stored.value, live.value)
        names.firstOrNull { n -> known.any { it.email.equals(n, true) } }?.let { throw PanelException("Пользователь «$it» уже есть") }
        val fresh = names.distinct().map { fleet().newUser(it, expiry, group, access, resetDay).copy(limitGb = limitGb.coerceAtLeast(0)) }
        edit { it.copy(deleted = it.deleted - names.toSet()) }
        return sync(known + fresh)
    }

    suspend fun change(changed: List<User>): SyncReport {
        refresh()
        val byName = changed.associateBy { it.email }
        return sync(users(stored.value, live.value).map { byName[it.email]?.let { c -> it.copy(expiry = c.expiry, enable = c.enable, group = c.group, access = c.access, resetDay = c.resetDay, limitGb = c.limitGb) } ?: it })
    }

    /** Name, country and reset day of a server; clients see the new name after the next subscription update. */
    suspend fun editServer(id: String, name: String, country: String, resetDay: Int): SyncReport {
        if (name.isBlank()) throw PanelException("Введите название сервера")
        edit { s -> s.copy(servers = s.servers.map { if (it.id == id) it.copy(name = name.trim().take(40), country = country, resetDay = resetDay.coerceIn(0, 31)) else it }) }
        val server = stored.value.servers.first { it.id == id }
        withContext(Dispatchers.IO) { retry { api(server).setNaming(Countries.label(server), server.resetDay) } }
        refresh()
        return sync(users(stored.value, live.value))
    }

    suspend fun extendGroup(emails: Set<String>): SyncReport {
        refresh()
        val all = users(stored.value, live.value); val now = System.currentTimeMillis()
        val longer = Fleet.extend(all.filter { it.email in emails }, now).associateBy { it.email }
        return sync(all.map { longer[it.email] ?: it })
    }

    suspend fun deleteUser(email: String): SyncReport = deleteUsers(setOf(email))

    suspend fun deleteUsers(emails: Set<String>): SyncReport { edit { it.copy(deleted = it.deleted + emails) }; refresh(); return sync(users(stored.value, live.value)) }

    suspend fun addExisting(name: String, url: String, token: String): Server {
        val clean = Fleet.cleanPanelUrl(url)
        if (token.isBlank()) throw PanelException("Вставьте ключ API из настроек панели")
        val draft = Server(UUID.randomUUID().toString(), name.trim().ifBlank { java.net.URI(clean).host }, clean, token.trim())
        if (stored.value.servers.any { it.domain == draft.domain }) throw PanelException("Этот сервер уже добавлен")
        val settings = withContext(Dispatchers.IO) { runCatching { api(draft).apply { status() }.settings() }.getOrElse { throw PanelException(explain(it)) } }
        val ready = draft.copy(subBase = subBase(draft, settings))
        edit { it.copy(servers = it.servers + ready) }
        refresh()
        return ready
    }

    private fun subBase(server: Server, s: JSONObject): String {
        if (!s.optBoolean("subEnable")) return ""
        s.optString("subURI").takeIf { it.startsWith("https://") }?.let { return it.trimEnd('/') + "/" }
        if (s.optString("subCertFile").isBlank()) return ""
        return "https://${s.optString("subDomain").ifBlank { server.domain }}:${s.optInt("subPort", 2096)}/${s.optString("subPath").trim('/')}/".replace(Regex("(?<!:)//+"), "/")
    }

    suspend fun removeServer(id: String) { edit { it.copy(servers = it.servers.filter { s -> s.id != id }) }; live.value = live.value - id }
    suspend fun restart(server: Server, panel: Boolean) = withContext(Dispatchers.IO) { if (panel) api(server).restartPanel() else api(server).restartXray() }

    // ---- SSH ----

    private class KeyCheck(private val expected: String) : HostKeyRepository {
        var seen = ""
        override fun check(host: String, key: ByteArray): Int {
            seen = "SHA256:" + Base64.getEncoder().withoutPadding().encodeToString(MessageDigest.getInstance("SHA-256").digest(key))
            return if (seen == expected) HostKeyRepository.OK else if (expected.isEmpty()) HostKeyRepository.NOT_INCLUDED else HostKeyRepository.CHANGED
        }
        override fun add(hostkey: HostKey, ui: UserInfo?) = Unit
        override fun remove(host: String, type: String?) = Unit
        override fun remove(host: String, type: String?, key: ByteArray?) = Unit
        override fun getKnownHostsRepositoryID() = "panksvpn"
        override fun getHostKey(): Array<HostKey> = emptyArray()
        override fun getHostKey(host: String?, type: String?): Array<HostKey> = emptyArray()
    }

    /** The host key is checked before authentication, so an impostor never receives the password. */
    private fun connect(host: String, port: Int, user: String, password: String, hostKey: String): Session {
        val check = KeyCheck(hostKey)
        val session = JSch().apply { hostKeyRepository = check }.getSession(user, host, port)
        session.setPassword(password)
        session.setConfig(Properties().apply {
            put("StrictHostKeyChecking", "yes"); put("PreferredAuthentications", "password,keyboard-interactive")
        })
        session.serverAliveInterval = 15_000; session.serverAliveCountMax = 8
        try { session.connect(20_000) } catch (e: JSchException) {
            if (check.seen.isNotEmpty() && check.seen != hostKey) throw UnknownHostKey(check.seen, hostKey.isNotEmpty())
            val text = e.message.orEmpty()
            throw PanelException(when {
                "Auth" in text -> "Сервер не принял логин или пароль"
                else -> "Не удалось подключиться по SSH. Проверьте адрес, порт и интернет"
            })
        }
        return session
    }

    private fun quote(v: String) = "'" + v.replace("'", "'\\''") + "'"

    private fun runInstaller(session: Session, form: InstallForm, config: String, files: Map<String, () -> java.io.InputStream>, onStep: (Int, String) -> Unit, script: String = "install-server.sh"): InstallOutput {
        val dir = "/tmp/panksvpn-" + UUID.randomUUID()
        onStep(1, "Загружаю файлы на сервер")
        val sftp = session.openChannel("sftp") as ChannelSftp
        try {
            sftp.connect(20_000); sftp.mkdir(dir); sftp.chmod(448, dir) // 0700
            sftp.put(config.byteInputStream(), "$dir/config.env")
            files.forEach { (name, open) -> open().use { sftp.put(it, "$dir/$name") } }
        } catch (e: com.jcraft.jsch.SftpException) {
            Log.w(TAG, "SFTP failed, code ${e.id}", e)
            throw PanelException("Сервер не принял файлы установки. Проверьте, есть ли место в /tmp")
        } catch (e: JSchException) {
            Log.w(TAG, "SFTP channel failed", e)
            throw PanelException("На сервере выключена передача файлов по SSH (SFTP). Включите её в настройках sshd")
        } finally { sftp.disconnect() }
        val output = InstallOutput(onStep)
        val channel = session.openChannel("exec") as ChannelExec
        // The sudo password goes through standard input: a command line is visible to every user of the server.
        val run = "bash ${quote("$dir/$script")}"
        channel.setCommand(if (form.user == "root") run else "sudo -S -p '' $run")
        val input = channel.inputStream; val stdin = channel.outputStream
        // What bash itself prints when it stops: without it a failure has no reason.
        val errors = java.io.ByteArrayOutputStream()
        channel.setErrStream(errors, true)
        try {
            channel.connect(20_000)
            if (form.user != "root") stdin.write((form.password + "\n").toByteArray())
            stdin.close()
            input.bufferedReader().forEachLine { output.line(it) }
            while (!channel.isClosed) Thread.sleep(100)
            if (output.error == null && channel.exitStatus < 0) {
                // The connection broke, not the installer: it keeps working on the server.
                output.line("PANKS_ERROR|Связь с сервером прервалась, но установка продолжается на сервере сама. Подождите пару минут и нажмите «Синхронизировать». " +
                    "Так бывает, если телефон подключён к VPN через этот же сервер.")
            } else if (output.error == null && channel.exitStatus != 0) {
                val said = errors.toString(Charsets.UTF_8).lines().map { it.trim() }.filter { it.isNotEmpty() && !it.startsWith("[sudo]") }.takeLast(3).joinToString(" / ").take(400)
                Log.w(TAG, "Installer exit ${channel.exitStatus}: $said")
                output.line("PANKS_ERROR|" + when {
                    form.user != "root" && said.contains("sudo", true) -> "Нет прав sudo или пароль sudo не подошёл"
                    said.isNotEmpty() -> "Установка прервалась (код ${channel.exitStatus}): $said"
                    else -> "Установка прервалась (код ${channel.exitStatus}). Подробности на сервере: /var/log/panksvpn-install.log"
                })
            }
        } finally { channel.disconnect() }
        return output
    }

    private class Package(val url: String, val sha: String)
    private fun panelPackage(): Package = JSONObject(context.assets.open("panel.json").use { it.readBytes().decodeToString() })
        .let { Package(it.getString("url"), it.getString("sha256")) }

    suspend fun install(form: InstallForm, hostKey: String, skipUsers: Set<String>, onStep: (Int, String) -> Unit, asExit: Boolean = false): SyncReport = withContext(Dispatchers.IO) {
        form.problem()?.let { throw PanelException(it) }
        val domain = form.domain.trim().lowercase()
        if (stored.value.servers.any { it.domain == domain }) throw PanelException("Сервер с этим доменом уже добавлен")
        val pack = panelPackage()
        val session = connect(form.host.trim(), form.sshPort.trim().toInt(), form.user.trim(), form.password, hostKey)
        val result: InstallResult = try {
            val output = runInstaller(session, form, form.config(pack.url, pack.sha), mapOf(
                "install-server.sh" to { context.assets.open("install-server.sh") }, "deploy.sh" to { context.assets.open("deploy.sh") },
                "wdtt-server" to { context.assets.open("server") }, "index.html" to { if (form.html.isBlank() && asExit) context.assets.open("ru-site.html") else form.html.ifBlank { InstallForm.DEFAULT_HTML }.byteInputStream() },
            ), onStep)
            output.error?.let { throw PanelException(it) }
            output.result ?: throw PanelException("Связь с сервером прервалась. Проверьте его и повторите")
        } catch (e: IOException) { Log.w(TAG, "Install failed", e); throw PanelException("Связь с сервером прервалась во время установки") }
        catch (e: JSchException) { Log.w(TAG, "Install failed", e); throw PanelException("SSH-сервер не запустил установку") }
        finally { session.disconnect() }

        val subPath = "/" + UUID.randomUUID().toString().take(8) + "/"
        val server = Server(UUID.randomUUID().toString(), form.name.trim(), result.panelUrl, result.token, "https://$domain:${form.subPort.trim()}$subPath",
            result.username, result.password, form.host.trim(), form.sshPort.trim().toInt(), form.user.trim(), hostKey, result.cert, form.country, exit = asExit)
        // Saved before the next steps: the panel's key is shown only once and must not be lost.
        edit { it.copy(servers = it.servers + server) }
        onStep(100, "Настраиваю панель")
        finishSetup(server)
        if (asExit) { refresh(); return@withContext SyncReport(0, emptyList()) }
        onStep(100, "Переношу пользователей")
        refresh()
        val moving = skipUsers
        sync(users(stored.value, live.value)) { user, target -> target.id == server.id && user.email in moving }
    }

    private suspend fun finishSetup(server: Server) {
        val sub = java.net.URI(server.subBase)
        retry { api(server).configure(server.domain, Countries.label(server), server.pendingCert, sub.port, sub.path, UUID.randomUUID().toString().replace("-", "").take(8), stored.value.routing) }
        edit { s -> s.copy(servers = s.servers.map { if (it.id == server.id) it.copy(pendingCert = "") else it }) }
        delay(6_000); retry { api(server).status() }
    }

    suspend fun updatePanel(server: Server, password: String, hostKey: String, onStep: (Int, String) -> Unit) = withContext(Dispatchers.IO) {
        val pack = panelPackage()
        val form = InstallForm(host = server.sshHost, user = server.sshUser, password = password, domain = server.domain)
        val session = connect(server.sshHost, server.sshPort, server.sshUser, password, hostKey)
        try {
            val output = runInstaller(session, form, form.config(pack.url, pack.sha, "update"), mapOf("install-server.sh" to { context.assets.open("install-server.sh") }), onStep)
            output.error?.let { throw PanelException(it) }
        } catch (e: IOException) { throw PanelException("Связь с сервером прервалась, но обновление продолжается на сервере само. Подождите пару минут и нажмите «Синхронизировать»") }
        catch (e: JSchException) { throw PanelException("SSH-сервер не запустил обновление") } finally { session.disconnect() }
    }

    // ---- Russian exit ----

    private fun ruScript(session: Session, user: String, password: String, config: String, onStep: (Int, String) -> Unit): JSONObject {
        val output = runInstaller(session, InstallForm(user = user, password = password), config, mapOf("ru-exit.sh" to { context.assets.open("ru-exit.sh") }), onStep, "ru-exit.sh")
        output.error?.let { throw PanelException(it) }
        return output.json ?: throw PanelException("Сервер не сообщил результат. Подробности на сервере: /var/log/panksvpn-install.log")
    }

    /** The exit's own client for [server]: one per linked server, so its traffic shows in the exit's panel. */
    private fun exitEmail(server: Server) = "exit-" + server.id.filter(Char::isLetterOrDigit).take(12)

    /**
     * Russian sites from this server's WDTT clients go out through the Russian exit, inside VLESS Reality on 443:
     * to anyone watching, the server is one more visitor of the exit's site.
     */
    suspend fun linkExit(server: Server, exitId: String, password: String, hostKey: String, onStep: (Int, String) -> Unit) = withContext(Dispatchers.IO) {
        val exit = stored.value.servers.firstOrNull { it.id == exitId && it.exit } ?: throw PanelException("РФ-сервер не найден")
        onStep(10, "Готовлю РФ-сервер")
        val panel = api(exit)
        val endpoint = retry { panel.reality() }
        val email = exitEmail(server)
        val client = retry { panel.clients() }.firstOrNull { it.email == email } ?: PanelClient(email, UUID.randomUUID().toString(), UUID.randomUUID().toString().take(16), 0, true, "РФ-выход", 0, 0).also { c ->
            retry { panel.create(c) }
        }
        if (!client.enable) retry { panel.update(client.copy(enable = true)) }
        val session = connect(server.sshHost, server.sshPort, server.sshUser, password, hostKey)
        try {
            ruScript(session, server.sshUser, password, shellEnv("ROLE" to "link", "MODE" to "link", "EXIT_HOST" to exit.domain, "EXIT_PORT" to endpoint.port.toString(),
                "EXIT_ID" to client.uuid, "EXIT_PBK" to endpoint.publicKey, "EXIT_SID" to endpoint.shortId, "EXIT_SNI" to endpoint.serverName, "EXIT_FP" to endpoint.fingerprint), onStep)
        } catch (e: IOException) { throw PanelException("Связь с сервером прервалась. Попробуйте ещё раз") } finally { session.disconnect() }
        edit { s -> s.copy(servers = s.servers.map { if (it.id == server.id) it.copy(ruExit = exit.id, hostKey = hostKey) else it }) }
    }

    /** Russian sites leave from the server itself again. */
    suspend fun unlinkExit(server: Server, password: String, hostKey: String, onStep: (Int, String) -> Unit) = withContext(Dispatchers.IO) {
        val session = connect(server.sshHost, server.sshPort, server.sshUser, password, hostKey)
        try { ruScript(session, server.sshUser, password, shellEnv("ROLE" to "link", "MODE" to "unlink"), onStep) }
        catch (e: IOException) { throw PanelException("Связь с сервером прервалась. Попробуйте ещё раз") } finally { session.disconnect() }
        stored.value.servers.firstOrNull { it.id == server.ruExit }?.let { exit -> runCatching { api(exit).delete(exitEmail(server)) } }
        edit { s -> s.copy(servers = s.servers.map { if (it.id == server.id) it.copy(ruExit = "", hostKey = hostKey) else it }) }
    }

    /**
     * A server becomes a Russian exit or an ordinary one again. An exit carries no people: their access to it is removed,
     * and the next sync gives it back if it becomes ordinary.
     */
    suspend fun setExit(serverId: String, exit: Boolean): SyncReport {
        val server = stored.value.servers.first { it.id == serverId }
        if (!exit && stored.value.servers.any { it.ruExit == serverId }) throw PanelException("Сначала отключите от него серверы, которые через него работают")
        if (exit && server.ruExit.isNotEmpty()) throw PanelException("Этот сервер сам отправляет русские сайты через выход. Сначала отключите это")
        edit { s -> s.copy(servers = s.servers.map { if (it.id == serverId) it.copy(exit = exit) else it }) }
        if (exit) withContext(Dispatchers.IO) {
            val panel = api(server)
            retry { panel.clients() }.filterNot { it.email.startsWith("exit-") }.forEach { c -> runCatching { panel.wdttDelete(c.email) }; retry { panel.delete(c.email) } }
        }
        refresh()
        return if (exit) SyncReport(0, emptyList()) else sync(users(stored.value, live.value))
    }

    suspend fun rememberKey(server: Server, key: String) = edit { s -> s.copy(servers = s.servers.map { if (it.id == server.id) it.copy(hostKey = key) else it }) }

    private suspend fun <T> retry(block: () -> T): T {
        repeat(8) { runCatching(block).onSuccess { return it }; delay(3_000) }
        return try { block() } catch (e: Exception) { throw PanelException("Сервер установлен, но панель пока не отвечает: ${explain(e)}. Откройте её порт у провайдера и нажмите «Синхронизировать»") }
    }

    companion object {
        private const val TAG = "PanksAdmin"
        @Volatile private var instance: AdminRepository? = null
        fun get(context: Context): AdminRepository = instance ?: synchronized(this) { instance ?: AdminRepository(context.applicationContext).also { instance = it } }
    }
}
