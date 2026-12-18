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
    val snackbar = remember { SnackbarHostState() }
    val latency = remember { mutableStateMapOf<String, Long?>() }
    var settings by rememberSaveable { mutableStateOf(false) }
    var apps by rememberSaveable { mutableStateOf(false) }
    var busy by remember { mutableStateOf(false) }
    var appliedRouting by remember { mutableStateOf<AppRouting?>(null) }
    var manualInput by rememberSaveable { mutableStateOf<String?>(null) }
    var confirmAdd by remember { mutableStateOf<String?>(null) }
    var pending by remember { mutableStateOf<Node?>(null) }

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
    BackHandler(settings && !apps) { settings = false }
    BackHandler(apps) { leaveApps() }

    Scaffold(containerColor = MaterialTheme.colorScheme.background, snackbarHost = { SnackbarHost(snackbar) }, topBar = {
        Row(Modifier.fillMaxWidth().statusBarsPadding().padding(horizontal = 16.dp, vertical = 8.dp), verticalAlignment = Alignment.CenterVertically) {
            if (apps) IconButton({ leaveApps() }) { Icon(Icons.AutoMirrored.Filled.ArrowBack, "Назад") }
            else if (settings) IconButton({ settings = false }) { Icon(Icons.AutoMirrored.Filled.ArrowBack, "Назад") }
            Text(if (apps) "Приложения" else if (settings) "Настройки" else "PanksVPN", style = MaterialTheme.typography.titleLarge, modifier = Modifier.weight(1f).padding(start = 4.dp))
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
        else if (settings) SettingsScreen(Modifier.padding(inner), link.phase != Phase.OFF, state.autoFailover, state.routing,
            serverRouting = state.serverRouting, serverRules = state.subscriptions.mapNotNull { it.routingProfile }.firstOrNull()?.let { it.name.ifBlank { "без названия" } },
            onServerRouting = { on -> work { repo.edit { it.copy(serverRouting = on) } } },
            onApps = { if (link.phase != Phase.OFF) appliedRouting = state.routing; apps = true }) { on -> work { repo.edit { it.copy(autoFailover = on) } } }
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
            fun ping(nodes: List<Node>) = nodes.forEach { n -> scope.launch { latency[n.id] = repo.latency(n) } }
            items(state.subscriptions, key = { "s" + it.id }) { sub ->
                Group(sub.title, subtitle(sub, context), sub.error, sub.nodes, state.selected?.id, link, latency, ::choose,
                    onPing = { ping(sub.nodes) }, onRefresh = { work { repo.refresh(sub.id) } }, onDelete = { work { repo.remove(subscriptionId = sub.id) } },
                    usage = if (sub.total > 0) (sub.used.toFloat() / sub.total).coerceIn(0f, 1f) else null)
            }
            if (state.manual.isNotEmpty()) item {
                Group("Добавленные вручную", "", "", state.manual, state.selected?.id, link, latency, ::choose, onPing = { ping(state.manual) },
                    onRefresh = null, onDelete = null, usage = null, onDeleteNode = { n -> work { repo.remove(nodeId = n.id) } })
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


private fun subtitle(sub: Subscription, context: android.content.Context): String = buildList {
    if (sub.total > 0) add("${Formatter.formatShortFileSize(context, sub.used)} из ${Formatter.formatShortFileSize(context, sub.total)}")
    if (sub.expiresAt > 0) add((if (sub.expiresAt < System.currentTimeMillis()) "закончилась " else "до ") +
        DateFormat.getDateInstance(DateFormat.MEDIUM).format(Date(sub.expiresAt)))
    if (sub.urls.size > 1) add("источников: ${sub.urls.size}")
}.joinToString(" · ")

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
    title: String, subtitle: String, error: String, nodes: List<Node>, selected: String?, link: ConnectionUi, latency: Map<String, Long?>,
    onChoose: (Node) -> Unit, onPing: () -> Unit, onRefresh: (() -> Unit)?, onDelete: (() -> Unit)?, usage: Float?, onDeleteNode: ((Node) -> Unit)? = null,
) {
    var confirm by remember { mutableStateOf(false) }
    Surface(color = MaterialTheme.colorScheme.surface, shape = RoundedCornerShape(22.dp), modifier = Modifier.fillMaxWidth()) {
        Column {
            Row(Modifier.padding(start = 18.dp, end = 6.dp, top = 8.dp, bottom = 4.dp), verticalAlignment = Alignment.CenterVertically) {
                Column(Modifier.weight(1f)) {
                    Text(title, style = MaterialTheme.typography.titleMedium, maxLines = 1, overflow = TextOverflow.Ellipsis)
                    if (subtitle.isNotBlank()) Text(subtitle, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
                IconButton(onPing) { Icon(Icons.Filled.Speed, "Проверить доступность") }
                onRefresh?.let { IconButton(it) { Icon(Icons.Filled.Refresh, "Обновить подписку") } }
                onDelete?.let { IconButton({ confirm = true }) { Icon(Icons.Filled.Delete, "Удалить подписку") } }
            }
            usage?.let { used -> LinearProgressIndicator(progress = { used }, modifier = Modifier.fillMaxWidth().padding(horizontal = 18.dp, vertical = 4.dp)) }
            if (error.isNotBlank()) Text("Не обновлено: $error", Modifier.padding(horizontal = 18.dp, vertical = 4.dp), color = Warn, style = MaterialTheme.typography.bodySmall)
            nodes.forEach { node ->
                HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
                val active = link.phase != Phase.OFF && link.nodeId == node.id
                Row(Modifier.fillMaxWidth().background(if (node.id == selected) MaterialTheme.colorScheme.secondaryContainer.copy(alpha = 0.55f) else Color.Transparent)
                    .selectable(node.id == selected, role = Role.RadioButton) { onChoose(node) }.padding(horizontal = 18.dp, vertical = 13.dp), verticalAlignment = Alignment.CenterVertically) {
                    Box(Modifier.size(8.dp).clip(CircleShape).background(when {
                        active && link.phase == Phase.ON -> Good; active -> Warn; node.id == selected -> Violet; else -> MaterialTheme.colorScheme.outline
                    }))
                    Spacer(Modifier.width(14.dp))
                    Column(Modifier.weight(1f)) {
                        Text(node.name, maxLines = 1, overflow = TextOverflow.Ellipsis, fontWeight = FontWeight.Medium)
                        Text(if (node.kind == NodeKind.WDTT) "WDTT через VK" else node.protocol.uppercase(), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    }
                    latencyLabel(node, active, link, latency)?.let { (text, ms) ->
                        Text(text, style = MaterialTheme.typography.bodySmall, color = when {
                            ms == null -> MaterialTheme.colorScheme.onSurfaceVariant; ms < 0 -> MaterialTheme.colorScheme.error; ms > 300 -> Warn; else -> Good })
                    }
                    onDeleteNode?.let { IconButton({ it(node) }, enabled = !active) { Icon(Icons.Filled.Delete, "Удалить сервер") } }
                }
            }
        }
    }
    if (confirm) AlertDialog({ confirm = false }, title = { Text("Удалить подписку?") }, text = { Text("«$title» и её серверы исчезнут с этого устройства. Вернуть их можно по той же ссылке.") },
        confirmButton = { Button({ confirm = false; onDelete?.invoke() }) { Text("Удалить") } }, dismissButton = { TextButton({ confirm = false }) { Text("Отмена") } })
}

/**
 * The connected server shows the delay measured inside the tunnel. WDTT has no
 * other honest number: its UDP port ignores strangers and the app itself bypasses
 * the WDTT tunnel, so it is measured from the engine's WireGuard handshakes.
 */
internal fun latencyLabel(node: Node, active: Boolean, link: ConnectionUi, latency: Map<String, Long?>): Pair<String, Long?>? {
    if (active && link.phase != Phase.OFF && link.delay >= 0) return "${link.delay} мс" to link.delay
    if (node.kind == NodeKind.WDTT) return when {
        active && link.phase != Phase.OFF -> "измеряю…" to null
        node.id in latency -> "при подключении" to null
        else -> null
    }
    if (node.id !in latency) return null
    val ms = latency[node.id]
    return when { ms == null || ms < 0 -> "нет ответа" to -1L; else -> "$ms мс" to ms }
}

@Composable
private fun SettingsScreen(
    modifier: Modifier, connected: Boolean, failover: Boolean, routing: AppRouting,
    serverRouting: Boolean, serverRules: String?, onServerRouting: (Boolean) -> Unit,
    onApps: () -> Unit, onFailover: (Boolean) -> Unit,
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
                    Text("Если выбранный сервер перестал отвечать, приложение подключится к следующему из той же подписки. Для VLESS и других протоколов Xray.",
                        style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
                Spacer(Modifier.width(12.dp)); Switch(failover, onFailover)
            }
        }
        Surface(color = MaterialTheme.colorScheme.surface, shape = RoundedCornerShape(22.dp)) {
            Row(Modifier.padding(18.dp), verticalAlignment = Alignment.CenterVertically) {
                Column(Modifier.weight(1f)) {
                    Text("Правила маршрутизации с сервера", style = MaterialTheme.typography.titleMedium)
                    Text(when {
                        serverRules == null -> "Сервер пока не прислал правил. Они загрузятся вместе с подпиской."
                        else -> "Профиль «$serverRules»: какие сайты открывать напрямую, через VPN или блокировать. Обновляется вместе с подпиской. Действует для VLESS и других протоколов Xray после переподключения."
                    }, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
                Spacer(Modifier.width(12.dp)); Switch(serverRouting, onServerRouting, modifier = Modifier.testTag("server-routing"))
            }
        }
        Surface(onClick = onApps, color = MaterialTheme.colorScheme.surface, shape = RoundedCornerShape(22.dp), modifier = Modifier.testTag("apps")) {
            Row(Modifier.fillMaxWidth().padding(18.dp), verticalAlignment = Alignment.CenterVertically) {
                Column(Modifier.weight(1f)) {
                    Text("Приложения через VPN", style = MaterialTheme.typography.titleMedium)
                    Text(routingSummary(routing), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
                Icon(Icons.AutoMirrored.Filled.KeyboardArrowRight, null)
            }
        }
        Text("Доступ через VK для серверов WDTT", style = MaterialTheme.typography.titleMedium, modifier = Modifier.padding(top = 6.dp))
        VkAuthorizedSettings(store, Connection.WDTT_PROFILE, connected, hashes)
        if (!guest) TextButton({ editing = hashes.joinToString("\n") }, enabled = !connected) { Text(if (hashes.isEmpty()) "Добавить ВК-хеши" else "Изменить ВК-хеши (${hashes.size})") }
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
