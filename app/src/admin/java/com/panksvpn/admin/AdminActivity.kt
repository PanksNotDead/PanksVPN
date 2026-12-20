package com.panksvpn.admin

import android.content.ClipData
import android.content.ClipDescription
import android.content.ClipboardManager
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.PersistableBundle
import android.text.format.Formatter
import androidx.fragment.app.FragmentActivity
import androidx.biometric.BiometricManager
import androidx.biometric.BiometricPrompt
import androidx.core.content.ContextCompat
import com.panksvpn.admin.core.Backup
import com.panksvpn.admin.core.TrafficHistory
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.Dns
import androidx.compose.material.icons.filled.MoreVert
import androidx.compose.material.icons.filled.People
import androidx.compose.material.icons.filled.Sync
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.Checkbox
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.FilterChip
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.NavigationBar
import androidx.compose.material3.NavigationBarItem
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.repeatOnLifecycle
import com.google.zxing.BarcodeFormat
import com.google.zxing.qrcode.QRCodeWriter
import com.panksvpn.admin.core.Fleet
import com.panksvpn.admin.core.InstallForm
import com.panksvpn.admin.core.PanelException
import com.panksvpn.admin.core.Server
import com.panksvpn.admin.core.RoutingPresets
import com.panksvpn.admin.core.SyncReport
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.rememberDatePickerState
import androidx.compose.material3.DatePickerDialog
import androidx.compose.material3.DatePicker
import androidx.compose.ui.platform.testTag
import androidx.compose.material3.OutlinedButton
import com.panksvpn.ui.UpdateState
import com.panksvpn.ui.UpdateDialog
import com.panksvpn.ui.UpdateJobService
import com.panksvpn.ui.UpdateCard
import com.panksvpn.admin.core.Protocols
import com.panksvpn.admin.core.Countries
import com.panksvpn.admin.core.Access
import com.panksvpn.admin.core.User
import com.panksvpn.ui.Good
import com.panksvpn.ui.PanksTheme
import com.panksvpn.ui.Violet
import com.panksvpn.ui.Warn
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import com.wdtt.plus.BuildConfig
import java.text.DateFormat
import java.util.Date

class AdminActivity : FragmentActivity() {
    private val locked = mutableStateOf(false)
    private var leftAt = 0L
    private var prompting = false

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        // Keys and passwords of servers are shown here: keep them out of screenshots of the recent apps list.
        if (Build.VERSION.SDK_INT >= 33) setRecentsScreenshotEnabled(false)
        enableEdgeToEdge()
        locked.value = AdminPrefs.lock(this) && savedInstanceState?.getBoolean("unlocked") != true
        runCatching { Alerts.schedule(this) }
        UpdateJobService.schedule(this)
        setContent { PanksTheme { if (locked.value) LockScreen(::unlock) else AdminApp(::askToLock) } }
    }

    override fun onSaveInstanceState(outState: Bundle) { super.onSaveInstanceState(outState); outState.putBoolean("unlocked", !locked.value) }

    override fun onStart() {
        super.onStart()
        // Back after more than half a minute away: lock again.
        if (AdminPrefs.lock(this) && leftAt > 0 && System.currentTimeMillis() - leftAt > 30_000) locked.value = true
        leftAt = 0
        if (locked.value) unlock()
    }

    override fun onStop() { super.onStop(); if (!isChangingConfigurations) leftAt = System.currentTimeMillis() }

    private fun unlock() = authenticate("Подтвердите, что это вы") { locked.value = false }

    /** Turning the lock on is confirmed the same way it will be opened, so it cannot lock the person out. */
    private fun askToLock(on: Boolean, done: (String) -> Unit) {
        if (!on) { authenticate("Выключить блокировку") { AdminPrefs.setLock(this, false); done("Блокировка выключена") }; return }
        if (BiometricManager.from(this).canAuthenticate(AUTHENTICATORS) != BiometricManager.BIOMETRIC_SUCCESS) {
            done("Сначала включите блокировку экрана телефона (отпечаток или PIN-код)"); return
        }
        authenticate("Включить блокировку") { AdminPrefs.setLock(this, true); done("Приложение будет открываться по отпечатку или PIN-коду") }
    }

    private fun authenticate(title: String, onSuccess: () -> Unit) {
        if (prompting) return
        if (BiometricManager.from(this).canAuthenticate(AUTHENTICATORS) != BiometricManager.BIOMETRIC_SUCCESS) {
            // The phone lost its screen lock: the app cannot ask, so it does not stay locked forever.
            onSuccess(); return
        }
        prompting = true
        BiometricPrompt(this, ContextCompat.getMainExecutor(this), object : BiometricPrompt.AuthenticationCallback() {
            override fun onAuthenticationSucceeded(result: BiometricPrompt.AuthenticationResult) { prompting = false; onSuccess() }
            override fun onAuthenticationError(errorCode: Int, errString: CharSequence) { prompting = false }
        }).authenticate(BiometricPrompt.PromptInfo.Builder().setTitle("PanksVPN Admin").setSubtitle(title).setAllowedAuthenticators(AUTHENTICATORS).build())
    }

    private companion object { const val AUTHENTICATORS = BiometricManager.Authenticators.BIOMETRIC_WEAK or BiometricManager.Authenticators.DEVICE_CREDENTIAL }
}

private enum class Page { SERVERS, USERS, INSTALL, EXISTING }

@Composable
private fun AdminApp(onLock: (Boolean, (String) -> Unit) -> Unit = { _, _ -> }) {
    val context = LocalContext.current
    val repo = remember { AdminRepository.get(context) }
    val scope = rememberCoroutineScope()
    val state by repo.state.collectAsStateWithLifecycle()
    val live by repo.live.collectAsStateWithLifecycle()
    val broken by repo.loadError.collectAsStateWithLifecycle()
    val users = remember(state, live) { repo.users(state, live) }
    val snackbar = remember { SnackbarHostState() }
    var page by rememberSaveable { mutableStateOf(Page.SERVERS) }
    var busy by remember { mutableStateOf("") }
    var installing by remember { mutableStateOf<Pair<Int, String>?>(null) }
    var report by remember { mutableStateOf<List<String>>(emptyList()) }
    var keyQuestion by remember { mutableStateOf<Pair<UnknownHostKey, (String) -> Unit>?>(null) }
    var lockOn by remember { mutableStateOf(AdminPrefs.lock(context)) }
    var alertsOn by remember { mutableStateOf(AdminPrefs.alerts(context)) }
    var backupAsk by remember { mutableStateOf("") }
    var backupPassword by remember { mutableStateOf("") }
    var restoreData by remember { mutableStateOf<ByteArray?>(null) }

    fun say(text: String) { scope.launch { snackbar.showSnackbar(text) } }
    /** One operation at a time: two parallel changes of the same servers would undo each other. */
    fun work(title: String, done: String? = null, block: suspend () -> Any?) {
        if (busy.isNotEmpty()) return
        busy = title
        scope.launch {
            try {
                val result = block()
                val problems = (result as? SyncReport)?.problems.orEmpty()
                if (problems.isNotEmpty()) report = problems else if (done != null) say(done)
            } catch (e: CancellationException) { throw e }
            catch (e: PanelException) { report = listOf(e.message.orEmpty()) }
            catch (e: UnknownHostKey) { throw e }
            catch (e: Exception) {
                // The kind of failure only: messages of libraries may contain addresses.
                android.util.Log.w("PanksAdmin", title, e)
                report = listOf("Не получилось: $title. Попробуйте ещё раз. Если повторится, сообщите код ${e.javaClass.simpleName}")
            }
            finally { busy = ""; installing = null }
        }
    }
    /** Runs [block] with the confirmed server key; asks the person first when the key is not confirmed yet. */
    fun withKey(title: String, done: String, known: String, block: suspend (String) -> Any?) {
        work(title, done) {
            try { block(known) } catch (unknown: UnknownHostKey) {
                keyQuestion = unknown to { key -> withKey(title, done, key, block) }
                throw PanelPause
            }
        }
    }

    val saveBackup = rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument("application/octet-stream")) { uri ->
        val password = backupPassword; backupPassword = ""
        if (uri != null) work("Резервная копия", "Копия сохранена. Храните файл и пароль отдельно") {
            val data = repo.exportBackup(password)
            withContext(Dispatchers.IO) { context.contentResolver.openOutputStream(uri, "wt")!!.use { it.write(data) } }
        }
    }
    val openBackup = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri != null) {
            val data = runCatching { context.contentResolver.openInputStream(uri)!!.use { it.readNBytesCompat(5_000_001) } }.getOrNull()
            if (data == null || data.size > 5_000_000) say("Файл не подошёл") else { restoreData = data; backupAsk = "restore" }
        }
    }
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    // Reminders to pay for servers come as notifications.
    val askNotifications = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { }
    LaunchedEffect(Unit) {
        if (android.os.Build.VERSION.SDK_INT >= 33 && androidx.core.content.ContextCompat.checkSelfPermission(context, android.Manifest.permission.POST_NOTIFICATIONS) != android.content.pm.PackageManager.PERMISSION_GRANTED)
            askNotifications.launch(android.Manifest.permission.POST_NOTIFICATIONS)
    }
    LaunchedEffect(Unit) {
        lifecycle.repeatOnLifecycle(Lifecycle.State.STARTED) { while (true) { if (busy.isEmpty()) runCatching { repo.refresh() }; delay(15_000) } }
    }
    val view = LocalView.current
    LaunchedEffect(installing != null) { view.keepScreenOn = installing != null }
    BackHandler(page != Page.SERVERS) { page = Page.SERVERS }

    val form = page == Page.INSTALL || page == Page.EXISTING
    Scaffold(containerColor = MaterialTheme.colorScheme.background, snackbarHost = { SnackbarHost(snackbar) }, topBar = {
        Column(Modifier.statusBarsPadding()) {
            Row(Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 8.dp), verticalAlignment = Alignment.CenterVertically) {
                if (form) IconButton({ page = Page.SERVERS }) { Icon(Icons.AutoMirrored.Filled.ArrowBack, "Назад") }
                Text(when (page) { Page.SERVERS -> "Серверы"; Page.USERS -> "Пользователи"; Page.INSTALL -> "Новый сервер"; else -> "Существующий сервер" },
                    Modifier.weight(1f).padding(start = 4.dp), style = MaterialTheme.typography.titleLarge)
                if (!form && state.servers.isNotEmpty()) IconButton({ work("Синхронизация", "Все серверы одинаковы") { repo.syncAll() } }, enabled = busy.isEmpty()) {
                    Icon(Icons.Filled.Sync, "Синхронизировать")
                }
                if (!form) Box {
                    var more by remember { mutableStateOf(false) }
                    IconButton({ more = true }, Modifier.testTag("more")) { Icon(Icons.Filled.MoreVert, "Ещё") }
                    DropdownMenu(more, { more = false }) {
                        DropdownMenuItem({ Text("Сохранить резервную копию") }, { more = false; backupAsk = "save" }, enabled = busy.isEmpty() && state.servers.isNotEmpty())
                        DropdownMenuItem({ Text("Восстановить из копии") }, { more = false; openBackup.launch(arrayOf("*/*")) }, enabled = busy.isEmpty())
                        DropdownMenuItem({ Text("Вход по отпечатку или PIN") }, { more = false; onLock(!lockOn) { message -> lockOn = AdminPrefs.lock(context); say(message) } },
                            trailingIcon = { Checkbox(lockOn, null) })
                        DropdownMenuItem({ Text("Уведомлять о проблемах серверов") }, { more = false; alertsOn = !alertsOn; AdminPrefs.setAlerts(context, alertsOn) },
                            trailingIcon = { Checkbox(alertsOn, null) })
                    }
                }
            }
            if (busy.isNotEmpty() && installing == null) {
                LinearProgressIndicator(Modifier.fillMaxWidth())
                Text(busy, Modifier.padding(horizontal = 20.dp, vertical = 4.dp), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
        }
    }, bottomBar = {
        if (!form) NavigationBar(containerColor = MaterialTheme.colorScheme.surface) {
            NavigationBarItem(page == Page.SERVERS, { page = Page.SERVERS }, { Icon(Icons.Filled.Dns, null) }, label = { Text("Серверы") })
            NavigationBarItem(page == Page.USERS, { page = Page.USERS }, { Icon(Icons.Filled.People, null) }, label = { Text("Пользователи") })
        }
    }) { inner ->
        val modifier = Modifier.padding(inner)
        when (page) {
            Page.SERVERS -> ServersPage(modifier, state.servers, live, broken, busy.isEmpty(), state.routing,
                onRouting = { json -> work("Правила маршрутизации", "Правила отправлены на серверы. Клиенты получат их при обновлении подписки") { SyncReport(0, repo.applyRouting(json)) } },
                onInstall = { page = Page.INSTALL }, onExisting = { page = Page.EXISTING },
                onRestart = { s, panel -> work("Перезапуск", "Перезапущено") { repo.restart(s, panel); delay(3_000); repo.refresh() } },
                onUpdate = { s, password -> withKey("Обновление панели", "Панель обновлена", s.hostKey) { key -> repo.updatePanel(s, password, key) { p, t -> installing = p to t }; repo.rememberKey(s, key) } },
                onRemove = { s -> work("Удаление", "Сервер убран из приложения") { repo.removeServer(s.id) } },
                onPaid = { s, until -> scope.launch { runCatching { repo.setPaid(s.id, until) } } },
                onEdit = { s, name, country, day -> work("Сохранение сервера", "Сохранено. Клиенты увидят новое название после обновления подписки") { repo.editServer(s.id, name, country, day) } },
                onExit = { s, exitId, password ->
                    if (exitId.isNotEmpty()) withKey("Подключение к РФ-выходу", "Русские сайты через WDTT пойдут через РФ-сервер", s.hostKey) { key -> repo.linkExit(s, exitId, password, key) { p, t -> installing = p to t } }
                    else withKey("Отключение РФ-выхода", "Русские сайты снова выходят с сервера", s.hostKey) { key -> repo.unlinkExit(s, password, key) { p, t -> installing = p to t } }
                },
                onRole = { s, exit -> work(if (exit) "Перевод в РФ-выход" else "Перевод в обычный сервер", if (exit) "«${s.name}» теперь РФ-выход" else "«${s.name}» снова обычный сервер") { repo.setExit(s.id, exit) } },
                onReplace = { old, new, remove -> work("Замена сервера", "«${new.name}» заменил «${old.name}»") { repo.replaceServer(old.id, new.id, remove) } })
            Page.USERS -> UsersPage(modifier, users, state.vpn, live, busy.isEmpty(),
                onAdd = { names, expiry, group, access, day, limit -> work("Создание пользователей", "Готово") { repo.addUsers(names, expiry, group, access, day, limit) } },
                onExtend = { emails -> work("Продление", "Продлено на месяц") { repo.extendGroup(emails) } },
                onChange = { u -> work("Сохранение", "Сохранено") { repo.change(listOf(u)) } },
                onDelete = { u -> work("Удаление", "Пользователь удалён") { repo.deleteUser(u.email) } },
                onChangeMany = { list, done -> work("Сохранение группы", done) { repo.change(list) } },
                onDeleteMany = { emails -> work("Удаление группы", "Удалено: ${emails.size}") { repo.deleteUsers(emails) } })
            Page.INSTALL -> InstallPage(modifier, users, busy.isEmpty()) { data, skip, asExit ->
                withKey("Установка сервера", if (asExit) "РФ-выход установлен. Подключите к нему серверы в их меню" else "Сервер установлен", "") { key ->
                    repo.install(data, key, skip, { p, t -> installing = p to t }, asExit).also { page = Page.SERVERS }
                }
            }
            Page.EXISTING -> ExistingPage(modifier, busy.isEmpty()) { name, url, token ->
                work("Подключение к панели", "Сервер добавлен. Нажмите «Синхронизировать», чтобы перенести пользователей") { repo.addExisting(name, url, token); page = Page.SERVERS }
            }
        }
    }

    installing?.let { (percent, text) ->
        AlertDialog({}, confirmButton = {}, title = { Text(busy.ifBlank { "Установка" }) }, text = {
            Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                LinearProgressIndicator({ percent / 100f }, Modifier.fillMaxWidth())
                Text(text)
                Text("Обычно это занимает 5–10 минут. Не закрывайте приложение.", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
        })
    }
    if (backupAsk.isNotEmpty()) BackupPasswordDialog(backupAsk == "save", { backupAsk = ""; restoreData = null }) { password ->
        if (backupAsk == "save") {
            backupAsk = ""; backupPassword = password
            saveBackup.launch("panksvpn-admin-${java.time.LocalDate.now()}.panksbackup")
        } else {
            val data = restoreData; backupAsk = ""; restoreData = null
            if (data != null) work("Восстановление", null) {
                val count = try { repo.importBackup(data, password) } catch (e: Backup.WrongPassword) { throw PanelException(e.message.orEmpty()) }
                say("Восстановлено серверов: $count")
            }
        }
    }
    keyQuestion?.let { (key, next) ->
        AlertDialog({ keyQuestion = null }, title = { Text(if (key.changed) "Ключ сервера изменился" else "Это ваш сервер?") }, text = {
            Text((if (key.changed) "Так бывает после переустановки системы. Если вы её не переустанавливали, не продолжайте: пароль может получить чужой сервер.\n\n"
                else "Пароль ещё не отправлен. Отпечаток можно сверить в консоли хостинга командой ssh-keyscan localhost | ssh-keygen -lf -\n\n") + key.fingerprint)
        }, confirmButton = { Button({ keyQuestion = null; next(key.fingerprint) }) { Text("Доверять и продолжить") } }, dismissButton = { TextButton({ keyQuestion = null }) { Text("Отмена") } })
    }
    if (report.isNotEmpty()) AlertDialog({ report = emptyList() }, title = { Text("Не всё получилось") }, text = {
        Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(6.dp)) { report.take(30).forEach { Text(it) } }
    }, confirmButton = { Button({ report = emptyList() }) { Text("Понятно") } })
}

/** Ends the current operation quietly while the person decides about the server key. */
private object PanelPause : CancellationException("host key question") { private fun readResolve(): Any = PanelPause }

@Composable
internal fun Card(modifier: Modifier = Modifier, content: @Composable ColumnScope.() -> Unit) =
    Surface(modifier.fillMaxWidth(), color = MaterialTheme.colorScheme.surface, shape = RoundedCornerShape(22.dp)) { Column(Modifier.padding(18.dp), content = content) }

@Composable
internal fun Hint(text: String, modifier: Modifier = Modifier, color: Color = MaterialTheme.colorScheme.onSurfaceVariant) = Text(text, modifier, color = color, style = MaterialTheme.typography.bodySmall)

@Composable
internal fun Field(label: String, value: String, modifier: Modifier = Modifier, secret: Boolean = false, number: Boolean = false, hint: String? = null, onChange: (String) -> Unit) =
    OutlinedTextField(value, onChange, modifier.fillMaxWidth(), label = { Text(label) }, singleLine = true, shape = RoundedCornerShape(16.dp),
        visualTransformation = if (secret) PasswordVisualTransformation() else VisualTransformation.None, supportingText = hint?.let { { Text(it) } },
        keyboardOptions = KeyboardOptions(autoCorrectEnabled = false, keyboardType = when { secret -> KeyboardType.Password; number -> KeyboardType.Number; else -> KeyboardType.Uri }))

@Composable
private fun ServersPage(
    modifier: Modifier, servers: List<Server>, live: Map<String, Live>, broken: Boolean, idle: Boolean, routing: String, onRouting: (String) -> Unit,
    onInstall: () -> Unit, onExisting: () -> Unit,
    onRestart: (Server, Boolean) -> Unit, onUpdate: (Server, String) -> Unit, onRemove: (Server) -> Unit,
    onEdit: (Server, String, String, Int) -> Unit = { _, _, _, _ -> }, onPaid: (Server, Long) -> Unit = { _, _ -> },
    onExit: (Server, String, String) -> Unit = { _, _, _ -> }, onReplace: (Server, Server, Boolean) -> Unit = { _, _, _ -> },
    onRole: (Server, Boolean) -> Unit = { _, _ -> },
) {
    val context = LocalContext.current
    var editRouting by remember { mutableStateOf(false) }
    var showOnline by remember { mutableStateOf(false) }
    if (showOnline) AlertDialog({ showOnline = false }, title = { Text("Сейчас в сети") }, text = {
        val rows = servers.flatMap { s -> live[s.id]?.status?.online.orEmpty().map { it to Countries.label(s) } }.groupBy({ it.first }, { it.second }).toSortedMap()
        Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(10.dp)) {
            if (rows.isEmpty()) Text("Никого нет в сети")
            rows.forEach { (email, where) -> Column { Text(email, fontWeight = FontWeight.Medium); Hint(where.joinToString(", ")) } }
        }
    }, confirmButton = { TextButton({ showOnline = false }) { Text("Закрыть") } })
    LazyColumn(modifier.fillMaxSize(), contentPadding = PaddingValues(16.dp, 8.dp, 16.dp, 32.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
        if (broken) item { Card { Text("Сохранённые серверы не удалось прочитать. Добавьте их заново.") } }
        if (servers.isNotEmpty()) item {
            val working = servers.count { live[it.id]?.status?.xrayRunning == true }
            val online = live.values.flatMap { it.status?.online.orEmpty() }.toSet().size
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                Card(Modifier.weight(1f)) { Text("$working из ${servers.size}", style = MaterialTheme.typography.headlineSmall, color = if (working == servers.size) Good else Warn); Hint("серверов работает") }
                Card(Modifier.weight(1f).clickable { showOnline = true }.testTag("online")) { Text("$online", style = MaterialTheme.typography.headlineSmall); Hint("пользователей в сети ›") }
            }
        }
        item { UpdateCard() }
        items(servers, key = { it.id }) {
            ServerCard(it, live[it.id], idle, onRestart, onUpdate, onRemove, onEdit, onPaid,
                ServerExtra(servers.filter { s -> s.exit && s.id != it.id }, servers.filter { s -> s.id != it.id && !s.exit }, servers.count { s -> s.ruExit == it.id }, onExit, onReplace, onRole))
        }
        if (servers.isNotEmpty() && servers.none { it.exit }) item { ExitCard() }
        if (servers.isNotEmpty()) item {
            Card {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Column(Modifier.weight(1f)) {
                        Text("Маршрутизация у клиентов", style = MaterialTheme.typography.titleMedium)
                        Hint(RoutingPresets.title(routing) + ". Сервер отдаёт правила вместе с подпиской, PanksVPN и Happ применяют их сами.")
                    }
                    TextButton({ editRouting = true }, enabled = idle) { Text("Изменить") }
                }
            }
        }
        item {
            if (servers.isEmpty()) Card { Text("Серверов пока нет", style = MaterialTheme.typography.titleMedium); Hint("Приложение само установит 3x-ui, WDTT, сертификат и сайт-заглушку на чистый сервер. Главного сервера не будет: каждый раздаёт подписку и знает об остальных.", Modifier.padding(top = 4.dp)) }
            Button(onInstall, Modifier.fillMaxWidth().padding(top = 12.dp).height(52.dp), enabled = idle) { Icon(Icons.Filled.Add, null); Spacer(Modifier.width(8.dp)); Text("Установить новый сервер") }
            TextButton(onExisting, Modifier.fillMaxWidth(), enabled = idle) { Text("Добавить существующую панель 3x-ui") }
            val scope = rememberCoroutineScope()
            TextButton({ scope.launch { UpdateState.check(context, manual = true) } }, Modifier.fillMaxWidth()) { Text("Проверить обновления · версия ${BuildConfig.VERSION_NAME}") }
            UpdateDialog()
        }
    }
    if (editRouting) RoutingDialog(routing, { editRouting = false }) { editRouting = false; onRouting(it) }
}

@Composable
private fun RoutingDialog(current: String, onDismiss: () -> Unit, onSave: (String) -> Unit) {
    val custom = current.isNotBlank() && current != RoutingPresets.RUSSIA
    var choice by remember { mutableStateOf(when { current.isBlank() -> 1; custom -> 2; else -> 0 }) }
    var text by remember { mutableStateOf(if (custom) current else "") }
    AlertDialog(onDismiss, title = { Text("Правила маршрутизации") }, text = {
        Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(4.dp)) {
            listOf("Россия напрямую + блок рекламы" to "Российские сайты и адреса открываются напрямую, реклама блокируется, остальное через VPN.",
                "Всё через VPN" to "Правил нет, весь трафик идёт через сервер.",
                "Свой профиль Happ" to "Вставьте JSON-профиль маршрутизации в формате Happ.").forEachIndexed { index, (title, hint) ->
                Row(Modifier.fillMaxWidth().selectable(choice == index, role = Role.RadioButton) { choice = index }.padding(vertical = 6.dp), verticalAlignment = Alignment.CenterVertically) {
                    RadioButton(choice == index, null)
                    Column(Modifier.padding(start = 10.dp)) { Text(title); Hint(hint) }
                }
            }
            if (choice == 2) OutlinedTextField(text, { text = it }, Modifier.fillMaxWidth().heightIn(min = 120.dp), label = { Text("JSON профиля") },
                shape = RoundedCornerShape(16.dp), keyboardOptions = KeyboardOptions(autoCorrectEnabled = false, keyboardType = KeyboardType.Ascii))
        }
    }, confirmButton = {
        Button({ onSave(when (choice) { 0 -> RoutingPresets.RUSSIA; 1 -> ""; else -> text }) }, enabled = choice != 2 || text.isNotBlank()) { Text("Отправить на серверы") }
    }, dismissButton = { TextButton(onDismiss) { Text("Отмена") } })
}

@Composable
private fun CountryPicker(code: String, onPick: (String) -> Unit) {
    var open by remember { mutableStateOf(false) }
    Box {
        OutlinedButton({ open = true }, Modifier.fillMaxWidth()) {
            Text(if (code.isBlank()) "Страна: не выбрана" else "Страна: ${Countries.flag(code)} ${Countries.name(code)}")
        }
        DropdownMenu(open, { open = false }, Modifier.heightIn(max = 360.dp)) {
            DropdownMenuItem({ Text("Без флага") }, { open = false; onPick("") })
            Countries.ALL.forEach { (c, n) -> DropdownMenuItem({ Text("${Countries.flag(c)}  $n") }, { open = false; onPick(c) }) }
        }
    }
}

@Composable
private fun ResetDayField(day: Int, label: String, onChange: (Int) -> Unit) {
    Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
        Text(label, style = MaterialTheme.typography.titleSmall)
        Row(verticalAlignment = Alignment.CenterVertically) {
            FilterChip(day == 0, { onChange(0) }, { Text("Не сбрасывать") })
            Spacer(Modifier.width(8.dp))
            OutlinedTextField(if (day == 0) "" else day.toString(), { v -> onChange(v.filter(Char::isDigit).take(2).toIntOrNull()?.coerceIn(1, 31) ?: 0) },
                Modifier.width(150.dp), label = { Text("Число месяца") }, singleLine = true, keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number))
        }
        if (day > 0) Hint("Счётчик трафика обнулится $day-го числа каждого месяца" + if (day > 28) " (в коротких месяцах — в последний день)" else "")
    }
}

@Composable
private fun EditServerDialog(server: Server, onClose: () -> Unit, onSave: (String, String, Int) -> Unit) {
    var name by remember { mutableStateOf(server.name) }
    var country by remember { mutableStateOf(server.country) }
    var day by remember { mutableStateOf(server.resetDay) }
    AlertDialog(onClose, title = { Text("Сервер") }, text = {
        Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(12.dp)) {
            OutlinedTextField(name, { name = it.take(40) }, Modifier.fillMaxWidth(), label = { Text("Название") }, singleLine = true)
            CountryPicker(country) { country = it }
            Hint("Так подключения увидят пользователи: «${Countries.label(server.copy(name = name.trim(), country = country))}» для VLESS и «${Countries.wdttLabel(server.copy(name = name.trim(), country = country))}» для WDTT.")
            ResetDayField(day, "Сброс трафика сервера") { day = it }
        }
    }, confirmButton = { Button({ onSave(name, country, day) }, enabled = name.isNotBlank()) { Text("Сохранить") } }, dismissButton = { TextButton(onClose) { Text("Отмена") } })
}

/** Which protocols and servers a person may use, and when their traffic starts over. */
@Composable
private fun AccessFields(access: Access, resetDay: Int, servers: List<Server>, onAccess: (Access) -> Unit, onResetDay: (Int) -> Unit,
    limitGb: Int = 0, onLimit: (Int) -> Unit = {}) {
    Text("Подключения", style = MaterialTheme.typography.titleSmall)
    Row(Modifier.horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
        Protocols.entries.forEach { p -> FilterChip(access.protocols == p, { onAccess(access.copy(protocols = p)) }, { Text(p.title) }) }
    }
    Text("Серверы", style = MaterialTheme.typography.titleSmall)
    Check("Все серверы, и новые тоже", access.domains.isEmpty()) { all -> onAccess(access.copy(domains = if (all) emptySet() else servers.mapTo(HashSet()) { it.domain })) }
    if (access.domains.isNotEmpty()) servers.forEach { server ->
        Check(Countries.label(server), server.domain in access.domains) { on ->
            val next = if (on) access.domains + server.domain else access.domains - server.domain
            if (next.isNotEmpty()) onAccess(access.copy(domains = next))
        }
    }
    ResetDayField(resetDay, "Сброс трафика пользователя", onResetDay)
    var limitText by remember { mutableStateOf(if (limitGb > 0) limitGb.toString() else "") }
    Field("Лимит трафика в месяц, ГБ", limitText, Modifier.testTag("limit"), number = true,
        hint = when {
            limitGb <= 0 -> "Пусто — без лимита. Считается на каждом сервере отдельно, VLESS и WDTT вместе"
            resetDay == 0 -> "Без дня сброса лимит не обнулится: после ${limitGb} ГБ доступ выключится до продления лимита"
            else -> "После ${limitGb} ГБ на сервере доступ к нему выключится до ${resetDay}-го числа"
        }) { t -> limitText = t.filter(Char::isDigit).take(5); onLimit(limitText.toIntOrNull() ?: 0) }
}

@Composable
private fun ServerCard(server: Server, live: Live?, idle: Boolean, onRestart: (Server, Boolean) -> Unit, onUpdate: (Server, String) -> Unit, onRemove: (Server) -> Unit,
    onEdit: (Server, String, String, Int) -> Unit, onPaid: (Server, Long) -> Unit = { _, _ -> }, extra: ServerExtra = ServerExtra()) {
    val context = LocalContext.current
    val history by remember { AdminRepository.get(context).history }.collectAsStateWithLifecycle()
    var menu by remember { mutableStateOf(false) }
    var dialog by remember { mutableStateOf("") }
    var details by remember { mutableStateOf(false) }
    val status = live?.status
    val now = System.currentTimeMillis()
    val color = when { live == null -> MaterialTheme.colorScheme.outline; status == null -> MaterialTheme.colorScheme.error; status.xrayRunning -> Good; else -> Warn }
    Card {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Box(Modifier.size(12.dp).clip(CircleShape).background(color))
            Column(Modifier.weight(1f).padding(start = 14.dp)) {
                Text(Countries.label(server), style = MaterialTheme.typography.titleMedium, maxLines = 1, overflow = TextOverflow.Ellipsis)
                Hint(server.domain)
            }
            Box {
                IconButton({ menu = true }) { Icon(Icons.Filled.MoreVert, "Действия с сервером ${server.name}") }
                DropdownMenu(menu, { menu = false }) {
                    DropdownMenuItem({ Text("Изменить сервер") }, { menu = false; dialog = "edit" }, enabled = idle)
                    DropdownMenuItem({ Text("Панель 3x-ui: вход") }, { menu = false; dialog = "panel" })
                    if (server.sshHost.isNotBlank()) DropdownMenuItem({ Text("Обновить панель") }, { menu = false; dialog = "update" }, enabled = idle)
                    if (!server.exit && server.sshHost.isNotBlank()) {
                        if (server.ruExit.isNotEmpty()) DropdownMenuItem({ Text("Русские сайты напрямую") }, { menu = false; dialog = "unlink" }, enabled = idle)
                        else if (extra.exits.isNotEmpty()) DropdownMenuItem({ Text("Русские сайты через РФ-выход") }, { menu = false; dialog = "link" }, enabled = idle)
                    }
                    if (!server.exit) DropdownMenuItem({ Text("Заменить на другой сервер…") }, { menu = false; dialog = "replace" }, enabled = idle)
                    DropdownMenuItem({ Text(if (server.exit) "Сделать обычным сервером" else "Сделать РФ-выходом") }, { menu = false; dialog = "role" }, enabled = idle)
                    DropdownMenuItem({ Text("Перезапустить VPN (Xray)") }, { menu = false; onRestart(server, false) }, enabled = idle)
                    DropdownMenuItem({ Text("Перезапустить панель") }, { menu = false; onRestart(server, true) }, enabled = idle)
                    DropdownMenuItem({ Text("Убрать из приложения", color = MaterialTheme.colorScheme.error) }, { menu = false; dialog = "remove" }, enabled = idle)
                }
            }
        }
        Spacer(Modifier.height(10.dp))
        when {
            live == null -> Hint("Проверяю…")
            status == null -> Text(live.error, color = MaterialTheme.colorScheme.error)
            else -> {
                val problems = listOfNotNull(if (!status.xrayRunning) "VLESS остановлен" else null, if (status.wdttInstalled && !status.wdttRunning) "WDTT остановлен" else null,
                    if (server.pendingCert.isNotEmpty()) "настройка не закончена, нажмите «Синхронизировать»" else null)
                Text(if (problems.isEmpty()) "Работает · " + (if (status.wdttInstalled) "VLESS и WDTT" else "VLESS") else problems.joinToString(" · "),
                    color = if (problems.isEmpty()) Good else Warn, style = MaterialTheme.typography.bodyMedium)
                if (status.disk >= Alerts.DISK_FULL) Text("Диск заполнен на ${status.disk}%", color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodySmall)
                if (server.ruExit.isNotEmpty()) Hint("Русские сайты через WDTT выходят через РФ-сервер")
                if (server.exit) Hint("РФ-выход: без пользователей, через него работают серверов: ${extra.linked}")
                Row(Modifier.fillMaxWidth().padding(top = 10.dp)) {
                    Metric("В сети", "${status.online.size}")
                    Metric("Трафик", Formatter.formatShortFileSize(context, status.vpnUp + status.vpnDown))
                    Metric("Нагрузка", "${maxOf(status.cpu, status.memory)}%")
                }
                if (details) {
                    Hint("Процессор ${status.cpu}% · память ${status.memory}% · диск ${status.disk}%", Modifier.padding(top = 8.dp))
                    Hint("Сейчас ↓ ${Formatter.formatShortFileSize(context, status.down)}/с  ↑ ${Formatter.formatShortFileSize(context, status.up)}/с · работает ${uptime(status.uptime)}")
                    Hint("Трафик с последнего сброса: ↓ ${Formatter.formatShortFileSize(context, status.vpnDown)}  ↑ ${Formatter.formatShortFileSize(context, status.vpnUp)}" +
                        (if (server.resetDay > 0) " · сброс ${server.resetDay}-го" else ""), Modifier.testTag("server-traffic"))
                    Hint("Трафик сервера по дням (VLESS и WDTT вместе)", Modifier.padding(top = 8.dp))
                    TrafficChart(remember(history, server.id) { history.series(TrafficHistory.server(server.id), java.time.LocalDate.now()) })
                }
                TextButton({ details = !details }, contentPadding = PaddingValues(0.dp)) { Text(if (details) "Скрыть подробности" else "Подробнее") }
            }
        }
        // When the server itself has to be paid for at the hosting company.
        val days = if (server.paidUntil > 0) ((server.paidUntil - now) / 86_400_000L) else null
        Row(Modifier.fillMaxWidth().clip(RoundedCornerShape(12.dp)).clickable(enabled = idle) { dialog = "paid" }.padding(vertical = 6.dp).testTag("paid"), verticalAlignment = Alignment.CenterVertically) {
            Text(when {
                server.paidUntil <= 0 -> "Дата оплаты сервера не указана"
                server.paidUntil < now -> "Оплата сервера просрочена с ${shortDate(server.paidUntil)}"
                else -> "Оплачен до ${shortDate(server.paidUntil)} · " + if (days == 0L) "меньше суток" else "ещё $days дн."
            }, color = when { server.paidUntil <= 0 -> MaterialTheme.colorScheme.onSurfaceVariant; days != null && days < 3 -> MaterialTheme.colorScheme.error; else -> MaterialTheme.colorScheme.onSurface },
                style = MaterialTheme.typography.bodySmall, modifier = Modifier.weight(1f))
            Text(if (server.paidUntil > 0) "Изменить" else "Указать", color = MaterialTheme.colorScheme.primary, style = MaterialTheme.typography.labelLarge)
        }
    }
    if (dialog == "paid") AlertDialog({ dialog = "" }, title = { Text("Оплата сервера") }, text = {
        Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Text("До какого дня сервер оплачен у хостера. Напомню за 3 дня, за 1 день и за 12 часов.")
            if (server.paidUntil > 0) Hint("Сейчас: до ${shortDate(server.paidUntil)}")
        }
    }, confirmButton = {
        Column(horizontalAlignment = Alignment.End) {
            if (server.paidUntil > 0) TextButton({ dialog = ""; onPaid(server, Fleet.plusMonth(server.paidUntil, now)) }) { Text("Оплатил ещё месяц → ${shortDate(Fleet.plusMonth(server.paidUntil, now))}") }
            TextButton({ dialog = "paidDate" }) { Text("Выбрать дату…") }
            if (server.paidUntil > 0) TextButton({ dialog = ""; onPaid(server, 0) }) { Text("Не напоминать") }
            TextButton({ dialog = "" }) { Text("Отмена") }
        }
    })
    if (dialog == "paidDate") DatePick(server.paidUntil, { dialog = "" }) { dialog = ""; onPaid(server, it) }
    when (dialog) {
        "panel" -> AlertDialog({ dialog = "" }, title = { Text("Панель ${server.name}") }, text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text(if (server.username.isBlank()) "Войдите со своим логином и паролем." else "Логин: ${server.username}")
                if (server.username.isNotBlank()) TextButton({ copy(context, server.username, false) }) { Text("Скопировать логин") }
                if (server.password.isNotBlank()) TextButton({ copy(context, server.password, true) }) { Text("Скопировать пароль") }
                TextButton({ copy(context, server.panelUrl + "/", false) }) { Text("Скопировать адрес панели") }
            }
        }, confirmButton = { Button({ dialog = ""; runCatching { context.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(server.panelUrl + "/"))) } }) { Text("Открыть в браузере") } },
            dismissButton = { TextButton({ dialog = "" }) { Text("Закрыть") } })
        "update" -> {
            var password by remember { mutableStateOf("") }
            AlertDialog({ dialog = "" }, title = { Text("Обновить панель?") }, text = {
                Column { Text("Пользователи и настройки останутся. На время обновления сервер отключится примерно на минуту."); Spacer(Modifier.height(10.dp)); Field("Пароль ${server.sshUser}@${server.sshHost}", password, secret = true) { password = it } }
            }, confirmButton = { Button({ dialog = ""; onUpdate(server, password) }, enabled = password.isNotEmpty()) { Text("Обновить") } }, dismissButton = { TextButton({ dialog = "" }) { Text("Отмена") } })
        }
        "edit" -> EditServerDialog(server, { dialog = "" }) { name, country, day -> dialog = ""; onEdit(server, name, country, day) }
        "link", "unlink" -> ExitLinkDialog(server, if (dialog == "link") extra.exits else emptyList(), { dialog = "" }) { exitId, p -> dialog = ""; extra.onExit(server, exitId, p) }
        "role" -> AlertDialog({ dialog = "" }, title = { Text(if (server.exit) "Сделать обычным сервером?" else "Сделать РФ-выходом?") }, text = {
            Text(if (server.exit) "Пользователи снова получат доступ к «${server.name}» и увидят его в подписках."
                else "«${server.name}» будет только выпускать в интернет российские сайты для других серверов. Пользователи с него будут удалены и исчезнут из подписок на нём; на других серверах всё останется.")
        }, confirmButton = { Button({ dialog = ""; extra.onRole(server, !server.exit) }) { Text("Да") } }, dismissButton = { TextButton({ dialog = "" }) { Text("Отмена") } })
        "replace" -> ReplaceDialog(server, extra.others, { dialog = "" }) { target, remove -> dialog = ""; extra.onReplace(server, target, remove) }
        "remove" -> AlertDialog({ dialog = "" }, title = { Text("Убрать «${server.name}»?") }, text = { Text("Сам сервер продолжит работать, но приложение забудет его и ключ управления. Чтобы он исчез из подписок, нажмите потом «Синхронизировать».") },
            confirmButton = { Button({ dialog = ""; onRemove(server) }) { Text("Убрать") } }, dismissButton = { TextButton({ dialog = "" }) { Text("Отмена") } })
    }
}

@Composable
private fun androidx.compose.foundation.layout.RowScope.Metric(label: String, value: String) = Column(Modifier.weight(1f)) { Text(value, style = MaterialTheme.typography.titleMedium); Hint(label) }

private fun uptime(seconds: Long): String = when { seconds >= 86_400 -> "${seconds / 86_400} дн."; seconds >= 3600 -> "${seconds / 3600} ч."; else -> "${seconds / 60} мин." }
private fun date(time: Long): String = DateFormat.getDateInstance(DateFormat.MEDIUM).format(Date(time))

private fun copy(context: android.content.Context, text: String, secret: Boolean) {
    val clip = ClipData.newPlainText("PanksVPN", text)
    if (secret && Build.VERSION.SDK_INT >= 33) clip.description.extras = PersistableBundle().apply { putBoolean(ClipDescription.EXTRA_IS_SENSITIVE, true) }
    context.getSystemService(ClipboardManager::class.java).setPrimaryClip(clip)
}

@Composable
private fun UsersPage(
    modifier: Modifier, users: List<User>, servers: List<Server>, live: Map<String, Live>, idle: Boolean,
    onAdd: (List<String>, Long, String, Access, Int, Int) -> Unit, onExtend: (Set<String>) -> Unit, onChange: (User) -> Unit, onDelete: (User) -> Unit,
    onChangeMany: (List<User>, String) -> Unit = { _, _ -> }, onDeleteMany: (Set<String>) -> Unit = {},
) {
    var groupDate by remember { mutableStateOf(false) }
    var groupDelete by remember { mutableStateOf(false) }
    // The one shared link goes to a server that works now.
    val sharing = remember(servers, live) { servers.sortedByDescending { live[it.id]?.status?.xrayRunning == true } }
    val context = LocalContext.current
    var group by rememberSaveable { mutableStateOf<String?>(null) }
    var search by rememberSaveable { mutableStateOf("") }
    var adding by rememberSaveable { mutableStateOf(false) }
    var extending by remember { mutableStateOf(false) }
    var open by remember { mutableStateOf<String?>(null) }
    val groups = remember(users) { users.map { it.group }.filter { it.isNotBlank() }.distinct().sorted() }
    if (group != null && group !in groups) group = null
    val shown = users.filter { (group == null || it.group == group) && it.email.contains(search.trim(), true) }
    val online = live.values.flatMap { it.status?.online.orEmpty() }.toSet()
    val now = System.currentTimeMillis()
    LazyColumn(modifier.fillMaxSize(), contentPadding = PaddingValues(16.dp, 8.dp, 16.dp, 32.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        item {
            Button({ adding = true }, Modifier.fillMaxWidth().height(52.dp), enabled = idle && servers.isNotEmpty()) { Icon(Icons.Filled.Add, null); Spacer(Modifier.width(8.dp)); Text("Добавить пользователей") }
            if (servers.isEmpty()) Hint("Сначала добавьте сервер", Modifier.padding(8.dp))
        }
        if (users.size > 8) item { Field("Поиск", search) { search = it } }
        if (groups.isNotEmpty()) item {
            Row(Modifier.horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                FilterChip(group == null, { group = null }, { Text("Все") })
                groups.forEach { g -> FilterChip(group == g, { group = g }, { Text("$g · ${users.count { it.group == g }}") }) }
            }
        }
        group?.let { g -> item {
            val members = users.filter { it.group == g }
            var actions by remember { mutableStateOf(false) }
            Box {
                Button({ actions = true }, Modifier.fillMaxWidth().testTag("group-actions"), enabled = idle) { Text("Действия с группой «$g» · ${members.size}") }
                DropdownMenu(actions, { actions = false }) {
                    DropdownMenuItem({ Text("Продлить всем на месяц") }, { actions = false; extending = true })
                    DropdownMenuItem({ Text("Одна дата окончания для всех…") }, { actions = false; groupDate = true })
                    DropdownMenuItem({ Text("Скопировать подписки всех") }, { actions = false; copy(context, Fleet.groupText(members, sharing), false) }, modifier = Modifier.testTag("copy-group"))
                    if (members.any { it.enable }) DropdownMenuItem({ Text("Приостановить подписки") }, { actions = false; onChangeMany(members.map { it.copy(enable = false) }, "Подписки группы «$g» приостановлены") })
                    else DropdownMenuItem({ Text("Возобновить подписки") }, { actions = false; onChangeMany(members.map { it.copy(enable = true) }, "Подписки группы «$g» снова работают") })
                    DropdownMenuItem({ Text("Удалить группу", color = MaterialTheme.colorScheme.error) }, { actions = false; groupDelete = true })
                }
            }
        } }
        items(shown, key = { it.email }) { u ->
            Surface(Modifier.fillMaxWidth().clip(RoundedCornerShape(18.dp)).clickable { open = u.email }, color = MaterialTheme.colorScheme.surface) {
                Row(Modifier.padding(horizontal = 18.dp, vertical = 13.dp), verticalAlignment = Alignment.CenterVertically) {
                    Box(Modifier.size(9.dp).clip(CircleShape).background(if (u.email in online) Good else MaterialTheme.colorScheme.outline))
                    Column(Modifier.weight(1f).padding(start = 14.dp)) {
                        Text(u.email, fontWeight = FontWeight.Medium, maxLines = 1, overflow = TextOverflow.Ellipsis)
                        Hint(term(u, now), color = if (!u.enable || u.expired(now)) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurfaceVariant)
                    }
                    Column(horizontalAlignment = Alignment.End) {
                        Text(Formatter.formatShortFileSize(context, u.used), style = MaterialTheme.typography.labelLarge, modifier = Modifier.testTag("user-traffic"))
                        val want = servers.count { u.access.allows(it) }
                        if (u.servers.size < want) Hint("${u.servers.size} из $want", color = Warn)
                        else if (u.access.protocols != Protocols.BOTH) Hint(if (u.access.protocols == Protocols.VLESS) "VLESS" else "WDTT")
                    }
                }
            }
        }
    }
    if (adding) AddUsers(groups, servers, { adding = false }) { names, expiry, g, access, day, limit -> adding = false; onAdd(names, expiry, g, access, day, limit) }
    if (extending) {
        val timed = shown.filter { it.expiry > 0 }
        AlertDialog({ extending = false }, title = { Text("Продлить на месяц?") }, text = { Text(if (timed.isEmpty()) "В группе у всех бессрочный доступ, продлевать нечего." else "Срок увеличится на один месяц у ${timed.size} из ${shown.size}. День продления сохраняется: если доступ заканчивался 24-го, он и дальше будет заканчиваться 24-го. Закончившиеся доступы снова включатся. Бессрочные не изменятся.") },
            confirmButton = { Button({ extending = false; onExtend(timed.mapTo(HashSet()) { it.email }) }, enabled = timed.isNotEmpty()) { Text("Продлить") } }, dismissButton = { TextButton({ extending = false }) { Text("Отмена") } })
    }
    group?.let { g ->
        val members = users.filter { it.group == g }
        if (groupDate) DatePick(members.maxOfOrNull { it.expiry } ?: 0L, { groupDate = false }) { d ->
            groupDate = false; onChangeMany(members.map { it.copy(expiry = d, enable = true) }, "У группы «$g» новая дата окончания: ${shortDate(d)}")
        }
        if (groupDelete) AlertDialog({ groupDelete = false }, title = { Text("Удалить группу «$g»?") },
            text = { Text("Пользователи группы (${members.size}) будут удалены со всех серверов, их подписки перестанут работать. Вернуть их нельзя, только создать заново с новыми ссылками.") },
            confirmButton = { Button({ groupDelete = false; onDeleteMany(members.mapTo(HashSet()) { it.email }) }, colors = ButtonDefaults.buttonColors(containerColor = MaterialTheme.colorScheme.error)) { Text("Удалить: ${members.size}") } },
            dismissButton = { TextButton({ groupDelete = false }) { Text("Отмена") } })
    }
    users.firstOrNull { it.email == open }?.let { UserDialog(it, servers, idle, { open = null }, onExtend, onChange, onDelete, sharing) }
}

private fun term(u: User, now: Long): String = listOfNotNull(
    when { !u.enable && !u.expired(now) -> "Выключен"; u.expiry == 0L -> "Бессрочно"; u.expiry < 0 -> "Срок пойдёт с первого входа"; u.expired(now) -> "Закончился ${date(u.expiry)}"; else -> "до ${date(u.expiry)}" },
    u.group.ifBlank { null }).joinToString(" · ")

@Composable
internal fun Section(title: String) = Text(title, style = MaterialTheme.typography.titleSmall, color = MaterialTheme.colorScheme.primary, modifier = Modifier.padding(top = 4.dp))

@Composable
private fun SmallAction(label: String, modifier: Modifier = Modifier, enabled: Boolean = true, onClick: () -> Unit) =
    OutlinedButton(onClick, modifier, enabled = enabled, contentPadding = PaddingValues(horizontal = 8.dp, vertical = 6.dp)) { Text(label, maxLines = 1, overflow = TextOverflow.Ellipsis) }

internal fun shortDate(ms: Long): String = java.text.DateFormat.getDateInstance(java.text.DateFormat.MEDIUM).format(java.util.Date(ms))

/** Picks a day; the access lasts through its end. */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun DatePick(current: Long, onClose: () -> Unit, onPick: (Long) -> Unit) {
    val zone = java.time.ZoneId.systemDefault()
    val start = (if (current > 0) java.time.Instant.ofEpochMilli(current).atZone(zone).toLocalDate() else java.time.LocalDate.now(zone))
        .atStartOfDay(java.time.ZoneOffset.UTC).toInstant().toEpochMilli()
    val state = rememberDatePickerState(initialSelectedDateMillis = start)
    DatePickerDialog(onClose, confirmButton = {
        TextButton({ state.selectedDateMillis?.let { onPick(Fleet.endOfDay(it / 86_400_000L, zone)) } }, enabled = state.selectedDateMillis != null) { Text("Выбрать") }
    }, dismissButton = { TextButton(onClose) { Text("Отмена") } }) { DatePicker(state) }
}

@Composable
private fun AddUsers(groups: List<String>, servers: List<Server>, onClose: () -> Unit, onDone: (List<String>, Long, String, Access, Int, Int) -> Unit) {
    var access by remember { mutableStateOf(Access()) }
    var limit by remember { mutableStateOf(0) }
    var day by remember { mutableStateOf(0) }
    var text by rememberSaveable { mutableStateOf("") }
    var group by rememberSaveable { mutableStateOf("") }
    var months by rememberSaveable { mutableStateOf(0) }
    var until by rememberSaveable { mutableStateOf(0L) }
    var picking by remember { mutableStateOf(false) }
    if (picking) DatePick(until, { picking = false }) { until = it; months = -1; picking = false }
    val names = text.split('\n', ',', ';').map { it.trim() }.filter { it.isNotEmpty() }.distinct()
    val bad = names.firstNotNullOfOrNull { n -> runCatching { Fleet.requireName(n) }.exceptionOrNull()?.message }
    AlertDialog(onClose, title = { Text("Новые пользователи") }, text = {
        Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(10.dp)) {
            OutlinedTextField(text, { text = it }, Modifier.fillMaxWidth(), label = { Text("Имена, каждое с новой строки") }, minLines = 3, maxLines = 8, isError = bad != null, supportingText = bad?.let { { Text(it) } })
            OutlinedTextField(group, { group = it.take(32) }, Modifier.fillMaxWidth(), label = { Text("Группа, если нужна") }, singleLine = true)
            if (groups.isNotEmpty()) Row(Modifier.horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(6.dp)) { groups.forEach { g -> FilterChip(group == g, { group = g }, { Text(g) }) } }
            Text("Срок для всех", style = MaterialTheme.typography.titleSmall)
            Row(Modifier.horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                listOf(0 to "Бессрочно", 1 to "1 месяц", 3 to "3 месяца", 6 to "Полгода", 12 to "Год").forEach { (m, label) -> FilterChip(months == m, { months = m }, { Text(label) }) }
                FilterChip(months == -1, { picking = true }, { Text(if (months == -1 && until > 0) "До " + shortDate(until) else "Своя дата…") })
            }
            if (months == -1 && until > 0) Hint("Доступ до конца ${shortDate(until)}. Дальше «Продлить на месяц» сохраняет этот день: каждое ${java.time.Instant.ofEpochMilli(until).atZone(java.time.ZoneId.systemDefault()).dayOfMonth}-е число.")
            AccessFields(access, day, servers, { access = it }, { day = it }, limit, { limit = it })
        }
    }, confirmButton = {
        Button({
            val expiry = if (months == -1) until else Fleet.monthsFromNow(months, System.currentTimeMillis())
            onDone(names, expiry, group.trim(), access, day, limit)
        }, enabled = names.isNotEmpty() && bad == null && (months != -1 || until > 0)) { Text(if (names.size > 1) "Добавить: ${names.size}" else "Добавить") }
    }, dismissButton = { TextButton(onClose) { Text("Отмена") } })
}

@Composable
private fun UserDialog(user: User, servers: List<Server>, idle: Boolean, onClose: () -> Unit, onExtend: (Set<String>) -> Unit, onChange: (User) -> Unit, onDelete: (User) -> Unit,
    sharing: List<Server> = servers) {
    val context = LocalContext.current
    val history by remember { AdminRepository.get(context).history }.collectAsStateWithLifecycle()
    val share = Fleet.shareText(user, sharing)
    var qr by remember { mutableStateOf(false) }
    var delete by remember { mutableStateOf(false) }
    var access by remember { mutableStateOf(false) }
    var picking by remember { mutableStateOf(false) }
    if (picking) DatePick(user.expiry, { picking = false }) { picking = false; onClose(); onChange(user.copy(expiry = it, enable = true)) }
    if (access) {
        var a by remember { mutableStateOf(user.access) }
        var day by remember { mutableStateOf(user.resetDay) }
        var limit by remember { mutableStateOf(user.limitGb) }
        AlertDialog({ access = false }, title = { Text(user.email) }, text = {
            Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(8.dp)) { AccessFields(a, day, servers, { a = it }, { day = it }, limit, { limit = it }) }
        }, confirmButton = { Button({ access = false; onClose(); onChange(user.copy(access = a, resetDay = day, limitGb = limit)) }) { Text("Сохранить") } },
            dismissButton = { TextButton({ access = false }) { Text("Отмена") } })
    } else if (delete) AlertDialog({ delete = false }, title = { Text("Удалить «${user.email}»?") }, text = { Text("Доступ пропадёт на всех серверах, включая WDTT. Вернуть эту же ссылку не получится.") },
        confirmButton = { Button({ delete = false; onClose(); onDelete(user) }) { Text("Удалить") } }, dismissButton = { TextButton({ delete = false }) { Text("Отмена") } })
    else AlertDialog(onClose, title = { Text(user.email) }, text = {
        val now = System.currentTimeMillis()
        Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(10.dp)) {
            Text(term(user, now), color = if (!user.enable || user.expired(now)) MaterialTheme.colorScheme.error else Good, fontWeight = FontWeight.Medium)
            Hint("Трафик: ${Formatter.formatShortFileSize(context, user.used)}" + servers.filter { it.id in user.servers && (user.usage[it.id] ?: 0) > 0 }
                .joinToString("") { s -> "\n· ${Countries.label(s)}: ${Formatter.formatShortFileSize(context, user.usage[s.id] ?: 0)}" } +
                (if (user.limitGb > 0) "\nЛимит: ${user.limitGb} ГБ в месяц на сервер" + user.overLimit().let { over -> if (over.isEmpty()) "" else " · исчерпан: " + servers.filter { it.id in over }.joinToString(", ") { it.name } } else ""))
            Section("Трафик по дням")
            TrafficChart(remember(history, user.email) { history.seriesOf(TrafficHistory.userPrefix(user.email), java.time.LocalDate.now()) })
            Section("Подписка")
            if (share.isEmpty()) Hint("Подписка появится, когда на сервере включены подписки по HTTPS", color = Warn) else {
                Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    SmallAction("Отправить", Modifier.weight(1f)) { context.startActivity(Intent.createChooser(Intent(Intent.ACTION_SEND).setType("text/plain").putExtra(Intent.EXTRA_TEXT, share), "Отправить подписку")) }
                    SmallAction("Копировать", Modifier.weight(1f)) { copy(context, share, true) }
                    SmallAction(if (qr) "Скрыть QR" else "QR-код", Modifier.weight(1f)) { qr = !qr }
                }
                if (qr) remember(share) { qrCode(share) }?.let { Image(it.asImageBitmap(), "QR-код подписки", Modifier.size(240.dp).align(Alignment.CenterHorizontally)) }
            }
            Section("Срок")
            Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                if (user.expiry > 0) SmallAction("+1 месяц", Modifier.weight(1f), idle) { onClose(); onExtend(setOf(user.email)) }
                SmallAction("Дата…", Modifier.weight(1f), idle) { picking = true }
                SmallAction(if (user.expiry == 0L) "На месяц" else "Бессрочно", Modifier.weight(1f), idle) {
                    onClose(); onChange(if (user.expiry == 0L) user.copy(expiry = Fleet.monthsFromNow(1, System.currentTimeMillis())) else user.copy(expiry = 0, enable = true))
                }
            }
            Section("Доступ")
            Hint(user.access.protocols.title + (if (user.access.domains.isEmpty()) " · все серверы" else " · " + servers.filter { user.access.allows(it) }.joinToString(", ") { Countries.label(it) }) +
                (if (user.resetDay > 0) " · сброс трафика ${user.resetDay}-го" else "") + (if (user.limitGb > 0) " · лимит ${user.limitGb} ГБ" else ""))
            SmallAction("Изменить доступ", Modifier.fillMaxWidth(), idle) { access = true }
            HorizontalDivider()
            Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                SmallAction(if (user.enable) "Приостановить" else "Включить", Modifier.weight(1f), idle) { onClose(); onChange(user.copy(enable = !user.enable)) }
                OutlinedButton({ delete = true }, Modifier.weight(1f), enabled = idle) { Text("Удалить", color = MaterialTheme.colorScheme.error, maxLines = 1) }
            }
        }
    }, confirmButton = { Button(onClose) { Text("Закрыть") } })
}

private fun qrCode(text: String): android.graphics.Bitmap? = runCatching {
    val m = QRCodeWriter().encode(text, BarcodeFormat.QR_CODE, 720, 720)
    val pixels = IntArray(m.width * m.height) { if (m.get(it % m.width, it / m.width)) android.graphics.Color.BLACK else android.graphics.Color.WHITE }
    android.graphics.Bitmap.createBitmap(pixels, m.width, m.height, android.graphics.Bitmap.Config.ARGB_8888)
}.getOrNull()

@Composable
private fun InstallPage(modifier: Modifier, users: List<User>, idle: Boolean, onInstall: (InstallForm, Set<String>, Boolean) -> Unit) {
    var asExit by remember { mutableStateOf(false) }
    val context = LocalContext.current
    var form by remember { mutableStateOf(InstallForm()) }
    var file by remember { mutableStateOf("") }
    var skip by remember { mutableStateOf(emptySet<String>()) }
    var showProblem by remember { mutableStateOf(false) }
    val picker = rememberLauncherForActivityResult(ActivityResultContracts.GetContent()) { uri ->
        if (uri != null) {
            val bytes = runCatching { context.contentResolver.openInputStream(uri)!!.use { input -> input.readNBytesCompat(2_000_001) } }.getOrNull()
            if (bytes == null || bytes.size > 2_000_000) file = "Файл не подошёл: нужен HTML до 2 МБ" else { form = form.copy(html = bytes.decodeToString()); file = "Выбран файл, ${Formatter.formatShortFileSize(context, bytes.size.toLong())}" }
        }
    }
    Column(modifier.fillMaxSize().imePadding().verticalScroll(rememberScrollState()).padding(16.dp, 8.dp, 16.dp, 32.dp), verticalArrangement = Arrangement.spacedBy(14.dp)) {
        Hint("Нужен чистый VPS с Debian 11+ или Ubuntu 20.04+ (amd64). Домен должен уже вести на него.")
        Card {
            Check("Это РФ-выход для WDTT", asExit) { asExit = it }
            Hint("Сервер в России без пользователей. Другие серверы будут отправлять через него российские сайты из WDTT внутри VLESS Reality на 443: со стороны это посетители его сайта. Без своего файла поставится заглушка интернет-магазина.")
        }
        Card {
            Text("Доступ к серверу", style = MaterialTheme.typography.titleMedium)
            Field("Название, его увидят пользователи", form.name) { form = form.copy(name = it.take(40)) }
            CountryPicker(form.country) { form = form.copy(country = it) }
            Field("IP-адрес", form.host) { form = form.copy(host = it) }
            Field("Порт SSH", form.sshPort, number = true) { form = form.copy(sshPort = it) }
            Field("Логин", form.user) { form = form.copy(user = it) }
            Field("Пароль", form.password, secret = true, hint = "Нужен только сейчас и не сохраняется") { form = form.copy(password = it) }
        }
        Card {
            Text("Панель 3x-ui", style = MaterialTheme.typography.titleMedium)
            Field("Домен", form.domain, hint = "На него выпустят сертификат") { form = form.copy(domain = it) }
            Field("Порт панели", form.panelPort, number = true) { form = form.copy(panelPort = it) }
            Field("Порт подписок", form.subPort, number = true) { form = form.copy(subPort = it) }
            Field("UDP-порт WDTT", form.wdttPort, number = true) { form = form.copy(wdttPort = it) }
        }
        Card {
            Text("Сайт-заглушка", style = MaterialTheme.typography.titleMedium)
            Hint("Его увидит каждый, кто откроет домен в браузере. Без файла будет простая страница «Site under construction».", Modifier.padding(vertical = 4.dp))
            TextButton({ picker.launch("text/html") }) { Text("Выбрать HTML-файл") }
            if (file.isNotEmpty()) Hint(file)
        }
        if (users.isNotEmpty() && !asExit) Card {
            Text("Перенести пользователей", style = MaterialTheme.typography.titleMedium)
            Check("Всех", skip.isEmpty()) { skip = if (it) emptySet() else users.mapTo(HashSet()) { u -> u.email } }
            users.forEach { u -> Check(u.email, u.email !in skip) { on -> skip = if (on) skip - u.email else skip + u.email } }
        } else if (!asExit) Hint("Пользователей добавите после установки на вкладке «Пользователи».")
        Check("Принимаю условия Let’s Encrypt, чтобы получить сертификат", form.acceptTerms) { form = form.copy(acceptTerms = it) }
        TextButton({ runCatching { context.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse("https://letsencrypt.org/repository/"))) } }) { Text("Прочитать условия") }
        if (showProblem) form.problem()?.let { Text(it, color = MaterialTheme.colorScheme.error) }
        Button({ showProblem = true; if (form.problem() == null) onInstall(form, skip, asExit) }, Modifier.fillMaxWidth().height(52.dp), enabled = idle) { Text("Установить") }
    }
}

private fun java.io.InputStream.readNBytesCompat(limit: Int): ByteArray {
    val out = java.io.ByteArrayOutputStream(); val buffer = ByteArray(16_384)
    while (out.size() < limit) { val n = read(buffer); if (n < 0) break; out.write(buffer, 0, n) }
    return out.toByteArray()
}

@Composable
private fun Check(label: String, checked: Boolean, onChange: (Boolean) -> Unit) =
    Row(Modifier.fillMaxWidth().toggleable(checked, role = Role.Checkbox, onValueChange = onChange).padding(vertical = 8.dp), verticalAlignment = Alignment.CenterVertically) {
        Checkbox(checked, null); Spacer(Modifier.width(12.dp)); Text(label)
    }

@Composable
private fun ExistingPage(modifier: Modifier, idle: Boolean, onAdd: (String, String, String) -> Unit) {
    var name by rememberSaveable { mutableStateOf("") }
    var url by rememberSaveable { mutableStateOf("") }
    var token by remember { mutableStateOf("") }
    Column(modifier.fillMaxSize().imePadding().verticalScroll(rememberScrollState()).padding(16.dp, 8.dp, 16.dp, 32.dp), verticalArrangement = Arrangement.spacedBy(14.dp)) {
        Card {
            Field("Название", name) { name = it.take(40) }
            Field("Адрес панели", url, hint = "Скопируйте из браузера, начинается с https://") { url = it }
            Field("Ключ API", token, secret = true, hint = "В панели: Настройки → API-токены") { token = it }
        }
        Hint("Подойдёт 3x-ui версии 3. В обычной сборке не будет раздела WDTT, а клиенты не узнают от неё об остальных серверах.")
        Button({ onAdd(name, url, token) }, Modifier.fillMaxWidth().height(52.dp), enabled = idle && url.isNotBlank() && token.isNotBlank()) { Text("Добавить") }
    }
}
