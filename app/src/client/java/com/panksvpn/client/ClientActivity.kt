package com.panksvpn.client

import android.Manifest
import android.content.ClipboardManager
import android.content.Intent
import android.net.VpnService
import android.os.Build
import android.os.Bundle
import android.text.format.Formatter
import androidx.activity.ComponentActivity
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.animateColorAsState
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.automirrored.filled.KeyboardArrowRight
import androidx.compose.material.icons.automirrored.filled.Send
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.ContentPaste
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material.icons.filled.Edit
import androidx.compose.material.icons.filled.PowerSettingsNew
import androidx.compose.material.icons.filled.QrCodeScanner
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material.icons.filled.Settings
import androidx.compose.material.icons.filled.Speed
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.lifecycleScope
import com.journeyapps.barcodescanner.ScanContract
import com.journeyapps.barcodescanner.ScanOptions
import com.panksvpn.core.AppRouting
import com.panksvpn.ui.UpdateCard
import com.panksvpn.ui.UpdateState
import com.panksvpn.ui.UpdateDialog
import com.panksvpn.ui.UpdateJobService
import com.panksvpn.core.Flags
import androidx.compose.ui.unit.sp
import androidx.compose.material3.RadioButton
import androidx.compose.material.icons.filled.MoreVert
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.runtime.mutableStateListOf
import com.panksvpn.ui.Good
import com.panksvpn.ui.Indigo
import com.panksvpn.ui.PanksTheme
import com.panksvpn.ui.Violet
import com.panksvpn.ui.Warn
import com.panksvpn.core.LinkException
import com.panksvpn.core.Node
import com.panksvpn.core.NodeKind
import com.panksvpn.core.Subscription
import com.wdtt.plus.BuildConfig
import com.wdtt.plus.ManlCaptchaWebViewManager
import com.wdtt.plus.QrCaptureActivity
import com.wdtt.plus.SettingsStore
import com.wdtt.plus.TunnelManager
import com.wdtt.plus.VkJoinLink
import com.wdtt.plus.ui.VkAuthorizedSettings
import com.wdtt.plus.vk.VkAuthorizedGateway
import kotlinx.coroutines.launch
import java.text.DateFormat
import java.util.Date

class ClientActivity : ComponentActivity() {
    private val incoming = kotlinx.coroutines.flow.MutableStateFlow<String?>(null)

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        TunnelManager.initObservers(this)
        RefreshJobService.schedule(this)
        UpdateJobService.schedule(this)
        enableEdgeToEdge()
        if (savedInstanceState == null) incoming.value = intent?.dataString
        setContent {
            PanksTheme {
                val link by incoming.collectAsStateWithLifecycle()
                App(link) { incoming.value = null }
            }
        }
    }

    override fun onNewIntent(intent: Intent) { super.onNewIntent(intent); intent.dataString?.let { incoming.value = it } }

    override fun onStart() {
        super.onStart()
        Connection.attach(this)
        ManlCaptchaWebViewManager.checkAndShowPendingCaptcha(this)
        lifecycleScope.launch {
            runCatching { VkAuthorizedGateway.recoverPublishedLinks(this@ClientActivity) }
            runCatching { ClientRepository.get(this@ClientActivity).refresh(onlyStale = true) }
        }
    }
}

@Composable
private fun App(incoming: String?, onIncomingHandled: () -> Unit) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val repo = remember { ClientRepository.get(context) }
    val state by repo.state.collectAsStateWithLifecycle()
    val broken by repo.loadError.collectAsStateWithLifecycle()
    val link by Connection.ui.collectAsStateWithLifecycle(ConnectionUi())
    val wdttNotice by Connection.wdttNotice.collectAsStateWithLifecycle()
    val snackbar = remember { SnackbarHostState() }
    val latency = remember { mutableStateMapOf<String, Long?>() }
    var settings by rememberSaveable { mutableStateOf(false) }
    var apps by rememberSaveable { mutableStateOf(false) }
    var logs by rememberSaveable { mutableStateOf(false) }
    var busy by remember { mutableStateOf(false) }
    var appliedRouting by remember { mutableStateOf<AppRouting?>(null) }
    var manualInput by rememberSaveable { mutableStateOf<String?>(null) }
    var confirmAdd by remember { mutableStateOf<String?>(null) }
    var pending by remember { mutableStateOf<Node?>(null) }
    val refreshing = remember { mutableStateListOf<String>() }

    fun work(block: suspend () -> Unit) {
        if (busy) return
        busy = true
        scope.launch {
            val message = try { block(); null }
            catch (e: kotlinx.coroutines.CancellationException) { throw e }
            catch (e: LinkException) { e.message }
            catch (e: NeedsVkSetup) { settings = true; e.message }
            catch (_: Exception) { "Не получилось. Попробуйте ещё раз." }
            finally { busy = false }
            message?.let { snackbar.showSnackbar(it) }
        }
    }
    fun add(text: String) = work { val done = repo.add(text); scope.launch { snackbar.showSnackbar(done) } }
    fun connect(node: Node) = work { Connection.connect(context, node, state) }

    val permission = rememberLauncherForActivityResult(ActivityResultContracts.StartActivityForResult()) {
        val node = pending; pending = null
        if (node != null) {
            if (VpnService.prepare(context) == null) connect(node)
            else scope.launch { snackbar.showSnackbar("Без разрешения Android не даст создать VPN") }
        }
    }
    fun requestConnect(node: Node) {
        val ask = VpnService.prepare(context)
        if (ask == null) connect(node) else { pending = node; permission.launch(ask) }
    }
    val notifications = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) {}
    val scanner = rememberLauncherForActivityResult(ScanContract()) { result -> result.contents?.let { confirmAdd = it } }

    LaunchedEffect(Unit) {
        repo.load()
        // Opening the app brings subscriptions whose interval has passed up to date.
        scope.launch { runCatching { repo.refresh(onlyStale = true) } }
        if (Build.VERSION.SDK_INT >= 33) notifications.launch(Manifest.permission.POST_NOTIFICATIONS)
    }
    // A link opened from a browser or a message is added only after the person agrees.
    LaunchedEffect(incoming) { if (incoming != null) { confirmAdd = incoming; onIncomingHandled() } }
    /** Leaving the list applies it: a running VPN is restarted with the new rules. */
    fun leaveApps() {
        apps = false
        val now = repo.state.value
        val node = now.allNodes.firstOrNull { it.id == link.nodeId }
        if (link.phase != Phase.OFF && node != null && now.routing != appliedRouting) {
            appliedRouting = now.routing
            work { Connection.connect(context, node, now) }
        }
    }
    BackHandler(settings && !apps && !logs) { settings = false }
    BackHandler(apps) { leaveApps() }
    BackHandler(logs) { logs = false }

    Scaffold(containerColor = MaterialTheme.colorScheme.background, snackbarHost = { SnackbarHost(snackbar) }, topBar = {
        Row(Modifier.fillMaxWidth().statusBarsPadding().padding(horizontal = 16.dp, vertical = 8.dp), verticalAlignment = Alignment.CenterVertically) {
            if (apps) IconButton({ leaveApps() }) { Icon(Icons.AutoMirrored.Filled.ArrowBack, "Назад") }
            else if (logs) IconButton({ logs = false }) { Icon(Icons.AutoMirrored.Filled.ArrowBack, "Назад") }
            else if (settings) IconButton({ settings = false }) { Icon(Icons.AutoMirrored.Filled.ArrowBack, "Назад") }
            Text(if (apps) "Приложения" else if (logs) "Журнал WDTT" else if (settings) "Настройки" else "PanksVPN", style = MaterialTheme.typography.titleLarge, modifier = Modifier.weight(1f).padding(start = 4.dp))
            if (!settings) {
                var menu by remember { mutableStateOf(false) }
                Box {
                    IconButton({ menu = true }, Modifier.testTag("add")) { Icon(Icons.Filled.Add, "Добавить") }
                    DropdownMenu(menu, { menu = false }) {
                        DropdownMenuItem({ Text("Вставить из буфера") }, {
                            menu = false
                            val text = context.getSystemService(ClipboardManager::class.java).primaryClip?.getItemAt(0)?.coerceToText(context)?.toString()
                            add(text.orEmpty())
                        }, leadingIcon = { Icon(Icons.Filled.ContentPaste, null) })
                        DropdownMenuItem({ Text("Сканировать QR-код") }, {
                            menu = false
                            scanner.launch(ScanOptions().setDesiredBarcodeFormats(ScanOptions.QR_CODE).setBeepEnabled(false)
                                .setOrientationLocked(false).setCaptureActivity(QrCaptureActivity::class.java))
                        }, leadingIcon = { Icon(Icons.Filled.QrCodeScanner, null) })
                        DropdownMenuItem({ Text("Ввести вручную") }, { menu = false; manualInput = "" }, leadingIcon = { Icon(Icons.Filled.Edit, null) })
                    }
                }
                IconButton({ settings = true }, Modifier.testTag("settings")) { Icon(Icons.Filled.Settings, "Настройки") }
            }
        }
    }) { inner ->
        if (apps) AppsScreen(Modifier.padding(inner), state.routing) { next -> scope.launch { repo.edit { it.copy(routing = next) } } }
        // The engine's own log screen: the same one as in WDTT, with copying and the error filter.
        else if (logs) Box(Modifier.padding(inner).testTag("logs")) { com.wdtt.plus.ui.LogsTab() }
        else if (settings) SettingsScreen(Modifier.padding(inner), link.phase != Phase.OFF, state.autoFailover, state.routing,
            serverRouting = state.serverRouting, serverRules = state.subscriptions.mapNotNull { it.routingProfile }.firstOrNull()?.let { it.name.ifBlank { "без названия" } },
            onServerRouting = { on -> work { repo.edit { it.copy(serverRouting = on) } } },
            onApps = { if (link.phase != Phase.OFF) appliedRouting = state.routing; apps = true },
            onFailover = { on -> work { repo.edit { it.copy(autoFailover = on) } } }, rulesNote = link.rules, onLogs = { logs = true },
            onReport = { Report.share(context, Report.text(context, state, link)) },
            onWdtt = link.phase != Phase.OFF && state.allNodes.firstOrNull { it.id == link.nodeId }?.kind == NodeKind.WDTT)
        else LazyColumn(Modifier.fillMaxSize().padding(inner), contentPadding = PaddingValues(16.dp, 0.dp, 16.dp, 32.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
            item {
                PowerPanel(link, state.allNodes.firstOrNull { it.id == link.nodeId } ?: state.selected, busy) {
                    val target = state.selected
                    when {
                        link.phase != Phase.OFF -> { scope.launch { Connection.disconnect(context) } }
                        target != null -> requestConnect(target)
                        else -> manualInput = ""
                    }
                }
            }
            if (wdttNotice.isNotBlank()) item { Notice(wdttNotice) }
            if (broken) item { Notice("Сохранённые серверы не удалось прочитать. Добавьте подписку заново.") }
            if (state.allNodes.isEmpty()) item {
                Notice("Серверов пока нет. Добавьте ссылку подписки или отсканируйте QR-код через «+».")
            }
            fun choose(node: Node) {
                if (node.id == link.nodeId && link.phase != Phase.OFF) return
                work {
                    repo.edit { it.copy(selectedId = node.id) }
                    if (link.phase != Phase.OFF) Connection.connect(context, node, repo.state.value)
                }
            }
            fun ping(nodes: List<Node>) = nodes.forEach { n ->
                latency.remove(n.id)
                scope.launch {
                    latency[n.id] = if (n.kind == NodeKind.WDTT) {
                        // The app itself bypasses the WDTT tunnel; the delay comes from the engine's last WireGuard handshake.
                        if (link.nodeId == n.id && link.phase == Phase.ON) TunnelManager.handshakeRttMs.value ?: MEASURING else NEEDS_CONNECTION
                    } else repo.latency(n)
                }
            }
            fun refresh(sub: Subscription) {
                if (sub.id in refreshing) return
                refreshing += sub.id
                scope.launch {
                    val message = try {
                        val done = repo.refresh(sub.id).firstOrNull()
                        when {
                            done == null -> "Подписка не найдена"
                            done.error.isNotBlank() -> "Не обновлено: ${done.error}"
                            else -> "«${done.title}» обновлена: серверов ${done.nodes.size}"
                        }
                    } catch (e: kotlinx.coroutines.CancellationException) { throw e } catch (_: Exception) { "Не получилось обновить. Попробуйте ещё раз." }
                    finally { refreshing -= sub.id }
                    snackbar.showSnackbar(message)
                }
            }
            item { UpdateCard() }
            items(state.subscriptions, key = { "s" + it.id }) { sub ->
                Group(sub.title, sub, sub.nodes, state.selected?.id, link, latency, ::choose,
                    onPing = { ping(sub.nodes) }, onRefresh = { refresh(sub) }, refreshing = sub.id in refreshing,
                    onDelete = { work { repo.remove(subscriptionId = sub.id) } }, onHours = { h -> scope.launch { repo.setHours(sub.id, h) } })
            }
            if (state.manual.isNotEmpty()) item {
                Group("Добавленные вручную", null, state.manual, state.selected?.id, link, latency, ::choose, onPing = { ping(state.manual) },
                    onRefresh = null, refreshing = false, onDelete = null, onDeleteNode = { n -> work { repo.remove(nodeId = n.id) } })
            }
        }
    }

    manualInput?.let { text ->
        AlertDialog({ manualInput = null }, title = { Text("Добавить подключение") }, text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text("Вставьте ссылку подписки или сервера. Если у подписки несколько серверов-источников, вставьте каждый адрес с новой строки.", style = MaterialTheme.typography.bodyMedium)
                OutlinedTextField(text, { manualInput = it }, Modifier.fillMaxWidth().testTag("link-input"), minLines = 3, maxLines = 8, placeholder = { Text("https://…") })
            }
        }, confirmButton = { Button({ manualInput = null; add(text) }, enabled = text.isNotBlank()) { Text("Добавить") } },
            dismissButton = { TextButton({ manualInput = null }) { Text("Отмена") } })
    }
    confirmAdd?.let { text ->
        AlertDialog({ confirmAdd = null }, title = { Text("Добавить подключение?") },
            text = { Text("Добавляйте только ссылки от того, кому доверяете: владелец сервера может видеть, к каким адресам вы подключаетесь.") },
            confirmButton = { Button({ confirmAdd = null; add(text) }) { Text("Добавить") } },
            dismissButton = { TextButton({ confirmAdd = null }) { Text("Отмена") } })
    }
}


private fun phaseText(phase: Phase): String = when (phase) {
    Phase.OFF -> "Отключено"
    Phase.CONNECTING -> "Подключение…"
    Phase.ON -> "Подключено"
    Phase.UNSTABLE -> "Сервер не отвечает"
}

private fun phaseColor(phase: Phase): Color = when (phase) {
    Phase.ON -> Good
    Phase.UNSTABLE -> Warn
    else -> Violet
}

@Composable
private fun PowerPanel(link: ConnectionUi, node: Node?, busy: Boolean, onClick: () -> Unit) {
    val context = LocalContext.current
    val color by animateColorAsState(phaseColor(link.phase), label = "power")
    Column(Modifier.fillMaxWidth().padding(vertical = 20.dp), horizontalAlignment = Alignment.CenterHorizontally) {
        Box(Modifier.size(176.dp).clip(CircleShape).background(color.copy(alpha = 0.14f)).testTag("power")
            .clickable(enabled = !busy || link.phase != Phase.OFF, role = Role.Button, onClick = onClick), contentAlignment = Alignment.Center) {
            if (link.phase == Phase.CONNECTING) CircularProgressIndicator(Modifier.size(172.dp), color = Violet, strokeWidth = 3.dp)
            Box(Modifier.size(136.dp).clip(CircleShape).background(if (link.phase == Phase.ON) Brush.linearGradient(listOf(Good, Color(0xFF1F9D78)))
                else Brush.linearGradient(listOf(Violet, Indigo))), contentAlignment = Alignment.Center) {
                Icon(Icons.Filled.PowerSettingsNew, if (link.phase == Phase.OFF) "Подключить" else "Отключить", Modifier.size(60.dp), tint = Color.White)
            }
        }
        Spacer(Modifier.height(16.dp))
        Text(phaseText(link.phase),
            style = MaterialTheme.typography.titleLarge, modifier = Modifier.testTag("status"))
        Text(link.detail.ifBlank { node?.name ?: "Сервер не выбран" }, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant,
            maxLines = 1, overflow = TextOverflow.Ellipsis)
        if (link.phase == Phase.ON && link.delay >= 0) Text("${link.delay} мс   ↓ ${Formatter.formatShortFileSize(context, link.down)}   ↑ ${Formatter.formatShortFileSize(context, link.up)}",
            style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant, modifier = Modifier.padding(top = 4.dp))
        if (link.error.isNotBlank()) Text(link.error, color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodyMedium,
            textAlign = TextAlign.Center, modifier = Modifier.padding(top = 8.dp).testTag("error"))
    }
}

@Composable
private fun Notice(text: String) = Surface(color = MaterialTheme.colorScheme.surfaceVariant, shape = RoundedCornerShape(18.dp), modifier = Modifier.fillMaxWidth()) {
    Text(text, Modifier.padding(16.dp), style = MaterialTheme.typography.bodyMedium)
}

@Composable
private fun Group(
    title: String, sub: Subscription?, nodes: List<Node>, selected: String?, link: ConnectionUi, latency: Map<String, Long?>,
    onChoose: (Node) -> Unit, onPing: () -> Unit, onRefresh: (() -> Unit)?, refreshing: Boolean, onDelete: (() -> Unit)?,
    onHours: ((Int) -> Unit)? = null, onDeleteNode: ((Node) -> Unit)? = null,
) {
    val context = LocalContext.current
    var confirm by remember { mutableStateOf(false) }
    var menu by remember { mutableStateOf(false) }
    var hours by remember { mutableStateOf(false) }
    Surface(color = MaterialTheme.colorScheme.surface, shape = RoundedCornerShape(22.dp), modifier = Modifier.fillMaxWidth()) {
        Column {
            Row(Modifier.padding(start = 18.dp, end = 4.dp, top = 8.dp, bottom = 4.dp), verticalAlignment = Alignment.CenterVertically) {
                Column(Modifier.weight(1f)) {
                    Text(title, style = MaterialTheme.typography.titleMedium, maxLines = 1, overflow = TextOverflow.Ellipsis)
                    if (sub != null) Text(updatedLine(sub), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant, modifier = Modifier.testTag("updated"))
                }
                IconButton(onPing) { Icon(Icons.Filled.Speed, "Проверить доступность") }
                onRefresh?.let { refresh ->
                    IconButton(refresh, enabled = !refreshing, modifier = Modifier.testTag("refresh")) {
                        if (refreshing) CircularProgressIndicator(Modifier.size(20.dp), strokeWidth = 2.dp) else Icon(Icons.Filled.Refresh, "Обновить подписку")
                    }
                }
                if (onDelete != null) Box {
                    IconButton({ menu = true }) { Icon(Icons.Filled.MoreVert, "Ещё") }
                    DropdownMenu(menu, { menu = false }) {
                        if (onHours != null) DropdownMenuItem({ Text("Автообновление: каждые ${sub?.updateHours ?: 12} ч") }, { menu = false; hours = true })
                        DropdownMenuItem({ Text("Удалить подписку", color = MaterialTheme.colorScheme.error) }, { menu = false; confirm = true })
                    }
                }
            }
            if (sub != null) SubscriptionInfo(sub)
            nodes.forEach { node ->
                HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
                val active = link.phase != Phase.OFF && link.nodeId == node.id
                val (flag, name) = remember(node.name) { Flags.split(node.name) }
                Row(Modifier.fillMaxWidth().background(if (node.id == selected) MaterialTheme.colorScheme.secondaryContainer.copy(alpha = 0.55f) else Color.Transparent)
                    .selectable(node.id == selected, role = Role.RadioButton) { onChoose(node) }.padding(horizontal = 18.dp, vertical = 11.dp), verticalAlignment = Alignment.CenterVertically) {
                    val dot = when { active && link.phase == Phase.ON -> Good; active -> Warn; node.id == selected -> Violet; else -> MaterialTheme.colorScheme.outline }
                    Box(Modifier.size(38.dp), contentAlignment = Alignment.Center) {
                        if (flag != null) Text(flag, fontSize = 26.sp) else Box(Modifier.size(10.dp).clip(CircleShape).background(dot))
                        if (flag != null) Box(Modifier.align(Alignment.BottomEnd).size(10.dp).clip(CircleShape).background(MaterialTheme.colorScheme.surface).padding(2.dp).clip(CircleShape).background(dot))
                    }
                    Spacer(Modifier.width(12.dp))
                    Column(Modifier.weight(1f)) {
                        Text(name, maxLines = 1, overflow = TextOverflow.Ellipsis, fontWeight = FontWeight.Medium)
                        Text(if (node.kind == NodeKind.WDTT) "WDTT через VK" else node.protocol.uppercase(), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    }
                    latencyLabel(node, latency)?.let { (text, ms) ->
                        Text(text, style = MaterialTheme.typography.bodySmall, modifier = Modifier.testTag("latency"), color = when {
                            ms == null -> MaterialTheme.colorScheme.onSurfaceVariant; ms < 0 -> MaterialTheme.colorScheme.error; ms > 300 -> Warn; else -> Good })
                    }
                    onDeleteNode?.let { IconButton({ it(node) }, enabled = !active) { Icon(Icons.Filled.Delete, "Удалить сервер") } }
                }
            }
        }
    }
    if (confirm) AlertDialog({ confirm = false }, title = { Text("Удалить подписку?") }, text = { Text("«$title» и её серверы исчезнут с этого устройства. Вернуть их можно по той же ссылке.") },
        confirmButton = { Button({ confirm = false; onDelete?.invoke() }) { Text("Удалить") } }, dismissButton = { TextButton({ confirm = false }) { Text("Отмена") } })
    if (hours && onHours != null) AlertDialog({ hours = false }, title = { Text("Автообновление") }, text = {
        Column {
            Text("Как часто обновлять подписку, даже когда приложение закрыто.", style = MaterialTheme.typography.bodyMedium)
            listOf(1, 3, 6, 12, 24).forEach { h ->
                Row(Modifier.fillMaxWidth().selectable(sub?.updateHours == h, role = Role.RadioButton) { hours = false; onHours(h) }.padding(vertical = 8.dp), verticalAlignment = Alignment.CenterVertically) {
                    RadioButton(sub?.updateHours == h, null); Spacer(Modifier.width(10.dp)); Text(if (h == 1) "Каждый час" else "Каждые $h ч")
                }
            }
        }
    }, confirmButton = { TextButton({ hours = false }) { Text("Закрыть") } })
}

private fun updatedLine(sub: Subscription): String {
    val updated = if (sub.updatedAt > 0) DateFormat.getDateTimeInstance(DateFormat.SHORT, DateFormat.SHORT).format(Date(sub.updatedAt)) else "ещё не обновлялась"
    return "$updated · автообновление ${sub.updateHours} ч"
}

/** Traffic, the client id and the owner's message, as Happ shows them. */
@Composable
private fun SubscriptionInfo(sub: Subscription) {
    val context = LocalContext.current
    Column(Modifier.fillMaxWidth().padding(horizontal = 18.dp, vertical = 6.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
        Box(Modifier.fillMaxWidth().height(26.dp).clip(RoundedCornerShape(13.dp)).background(MaterialTheme.colorScheme.surfaceVariant), contentAlignment = Alignment.CenterStart) {
            if (sub.total > 0) Box(Modifier.fillMaxHeight().fillMaxWidth((sub.used.toFloat() / sub.total).coerceIn(0f, 1f)).background(Violet.copy(alpha = 0.55f)))
            Text("${Formatter.formatShortFileSize(context, sub.used)} / ${if (sub.total > 0) Formatter.formatShortFileSize(context, sub.total) else "∞"}",
                Modifier.fillMaxWidth().testTag("traffic"), textAlign = TextAlign.Center, style = MaterialTheme.typography.labelLarge)
        }
        val expiry = when { sub.expiresAt <= 0 -> "Бессрочно"; sub.expiresAt < System.currentTimeMillis() -> "Закончилась " + DateFormat.getDateInstance(DateFormat.MEDIUM).format(Date(sub.expiresAt))
            else -> "Действует до " + DateFormat.getDateInstance(DateFormat.MEDIUM).format(Date(sub.expiresAt)) }
        Text(expiry, style = MaterialTheme.typography.bodySmall, color = if (sub.expiresAt in 1 until System.currentTimeMillis()) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurfaceVariant)
        if (sub.clientId.isNotBlank()) Text("ID ${sub.clientId}", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.testTag("client-id").clickable {
                context.getSystemService(ClipboardManager::class.java).setPrimaryClip(android.content.ClipData.newPlainText("ID", sub.clientId))
            })
        if (sub.announce.isNotBlank()) Text(sub.announce, style = MaterialTheme.typography.bodySmall)
        if (sub.urls.size > 1) Text("Источников подписки: ${sub.urls.size}", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        if (sub.error.isNotBlank()) Text("Не обновлено: ${sub.error}", color = Warn, style = MaterialTheme.typography.bodySmall)
    }
}

/** Codes for a WDTT server that was asked: its delay is known only while it is connected. */
internal const val NEEDS_CONNECTION = -2L
internal const val MEASURING = -3L

/** Shown only after the ping button: nothing is measured behind the person's back. */
internal fun latencyLabel(node: Node, latency: Map<String, Long?>): Pair<String, Long?>? {
    if (node.id !in latency) return null
    val ms = latency[node.id]
    return when {
        ms == NEEDS_CONNECTION -> "только при подключении" to null
        ms == MEASURING -> "измеряю…" to null
        ms == null || ms < 0 -> "нет ответа" to -1L
        else -> "$ms мс" to ms
    }
}

@Composable
private fun SettingsScreen(
    modifier: Modifier, connected: Boolean, failover: Boolean, routing: AppRouting,
    serverRouting: Boolean, serverRules: String?, onServerRouting: (Boolean) -> Unit,
    onApps: () -> Unit, onFailover: (Boolean) -> Unit, rulesNote: String = "", onWdtt: Boolean = false, onLogs: () -> Unit = {},
    onReport: () -> Unit = {},
) {
    val context = LocalContext.current
    val store = remember { SettingsStore(context) }
    val scope = rememberCoroutineScope()
    val hashFlow = remember { store.vkHashesForProfile(Connection.WDTT_PROFILE) }
    val hashes by hashFlow.collectAsStateWithLifecycle(emptyList())
    val guestFlow = remember { store.teamsEnabledForProfile(Connection.WDTT_PROFILE) }
    val guest by guestFlow.collectAsStateWithLifecycle(true)
    var editing by rememberSaveable { mutableStateOf<String?>(null) }
    Column(modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(horizontal = 16.dp), verticalArrangement = Arrangement.spacedBy(14.dp)) {
        Surface(color = MaterialTheme.colorScheme.surface, shape = RoundedCornerShape(22.dp)) {
            Row(Modifier.padding(18.dp), verticalAlignment = Alignment.CenterVertically) {
                Column(Modifier.weight(1f)) {
                    Text("Переходить на другой сервер", style = MaterialTheme.typography.titleMedium)
                    Text("Если выбранный сервер перестал отвечать, приложение подключится к следующему из той же подписки: VLESS к VLESS, WDTT к WDTT.",
                        style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
                Spacer(Modifier.width(12.dp)); Switch(failover, onFailover)
            }
        }
        Text("Что идёт через VPN", style = MaterialTheme.typography.titleMedium, modifier = Modifier.padding(top = 6.dp))
        Text("Два независимых фильтра. Приложения: какие программы вообще пользуются VPN — выбираете вы. Сайты: что из этого трафика " +
            "открыть напрямую (например, российские сайты) или заблокировать (рекламу) — решает сервер.",
            style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        Surface(onClick = onApps, color = MaterialTheme.colorScheme.surface, shape = RoundedCornerShape(22.dp), modifier = Modifier.testTag("apps")) {
            Row(Modifier.fillMaxWidth().padding(18.dp), verticalAlignment = Alignment.CenterVertically) {
                Column(Modifier.weight(1f)) {
                    Text("Приложения через VPN", style = MaterialTheme.typography.titleMedium)
                    Text(routingSummary(routing) + ". Для VLESS и WDTT.", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
                Icon(Icons.AutoMirrored.Filled.KeyboardArrowRight, null)
            }
        }
        Surface(color = MaterialTheme.colorScheme.surface, shape = RoundedCornerShape(22.dp)) {
            Row(Modifier.padding(18.dp), verticalAlignment = Alignment.CenterVertically) {
                Column(Modifier.weight(1f)) {
                    Text("Сайты по правилам сервера", style = MaterialTheme.typography.titleMedium)
                    Text(when {
                        serverRules == null -> "Сервер пока не прислал правил. Они загрузятся вместе с подпиской."
                        else -> "Профиль «$serverRules». Обновляется вместе с подпиской. Только для VLESS: WDTT пропускает через туннель всё."
                    }, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    val now = when {
                        onWdtt && serverRules != null -> "Сейчас подключён WDTT: он передаёт весь трафик через туннель, правила на него не действуют."
                        else -> rulesNote
                    }
                    if (now.isNotBlank()) Text(now, style = MaterialTheme.typography.bodySmall, modifier = Modifier.padding(top = 6.dp).testTag("rules-note"),
                        color = if (now.startsWith("Ядро")) MaterialTheme.colorScheme.error else Good)
                }
                Spacer(Modifier.width(12.dp)); Switch(serverRouting, onServerRouting, modifier = Modifier.testTag("server-routing"))
            }
        }
        Text("Доступ через VK для серверов WDTT", style = MaterialTheme.typography.titleMedium, modifier = Modifier.padding(top = 6.dp))
        VkAuthorizedSettings(store, Connection.WDTT_PROFILE, connected, hashes)
        if (!guest) TextButton({ editing = hashes.joinToString("\n") }, enabled = !connected) { Text(if (hashes.isEmpty()) "Добавить ВК-хеши" else "Изменить ВК-хеши (${hashes.size})") }
        Surface(onClick = onLogs, color = MaterialTheme.colorScheme.surface, shape = RoundedCornerShape(22.dp), modifier = Modifier.testTag("open-logs")) {
            Row(Modifier.fillMaxWidth().padding(18.dp), verticalAlignment = Alignment.CenterVertically) {
                Column(Modifier.weight(1f)) {
                    Text("Журнал WDTT", style = MaterialTheme.typography.titleMedium)
                    Text("Что происходит при подключении к серверам «(БС)». Если WDTT не работает, скопируйте журнал и отправьте администратору.",
                        style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
                Icon(Icons.AutoMirrored.Filled.KeyboardArrowRight, null)
            }
        }
        Surface(onClick = onReport, color = MaterialTheme.colorScheme.surface, shape = RoundedCornerShape(22.dp), modifier = Modifier.testTag("report")) {
            Row(Modifier.fillMaxWidth().padding(18.dp), verticalAlignment = Alignment.CenterVertically) {
                Column(Modifier.weight(1f)) {
                    Text("Отправить отчёт", style = MaterialTheme.typography.titleMedium)
                    Text("Версия, модель телефона, состояние подключения и журнал WDTT одним сообщением — в чат или на почту администратору. Ключи и ссылки скрыты.",
                        style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
                Icon(Icons.AutoMirrored.Filled.Send, null)
            }
        }
        UpdateCard()
        TextButton({ scope.launch { UpdateState.check(context, manual = true) } }) { Text("Проверить обновления") }
        UpdateDialog()
        Text("PanksVPN ${BuildConfig.VERSION_NAME}. Свободная программа по лицензии GPL-3.0, основана на WDTT-Plus (TARVIS) и Xray-core.",
            style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant, modifier = Modifier.padding(vertical = 12.dp))
    }
    editing?.let { text ->
        AlertDialog({ editing = null }, title = { Text("ВК-хеши") }, text = {
            OutlinedTextField(text, { editing = it }, Modifier.fillMaxWidth(), minLines = 2, maxLines = 4, supportingText = { Text("Ссылка на VK-звонок или хеш, по одному в строке, до четырёх") })
        }, confirmButton = {
            val clean = text.lines().filter(VkJoinLink::isValidInput).map(VkJoinLink::extractHash).distinct().take(4)
            Button({ editing = null; scope.launch { store.saveVkHashesForProfile(Connection.WDTT_PROFILE, clean) } }, enabled = clean.isNotEmpty()) { Text("Сохранить") }
        }, dismissButton = { TextButton({ editing = null }) { Text("Отмена") } })
    }
}
