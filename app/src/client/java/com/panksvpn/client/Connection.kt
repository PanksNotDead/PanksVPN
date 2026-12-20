package com.panksvpn.client

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import androidx.core.content.ContextCompat
import com.panksvpn.core.AppMode
import com.panksvpn.core.AppRouting
import com.panksvpn.core.ClientState
import com.panksvpn.core.Node
import com.panksvpn.core.NodeKind
import com.wdtt.plus.SettingsStore
import com.wdtt.plus.TunnelManager
import com.wdtt.plus.TunnelService
import com.wdtt.plus.TunnelTransition
import com.wdtt.plus.WdttDeepLink
import com.wdtt.plus.WdttDeepLinkApplyPlan
import com.wdtt.plus.buildTunnelStartIntentFromSettings
import com.wdtt.plus.vk.VkAuthorizedGateway
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.withContext
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import com.wdtt.plus.ConnectionIssueKind
import com.wdtt.plus.TunnelStopReason

enum class Phase { OFF, CONNECTING, ON, UNSTABLE }
data class ConnectionUi(
    val phase: Phase = Phase.OFF, val nodeId: String = "", val detail: String = "",
    val delay: Long = -1, val up: Long = 0, val down: Long = 0, val error: String = "",
    val rules: String = "",
)

class NeedsVkSetup(message: String) : Exception(message)

/** One switch for two engines: Xray for VLESS and friends, the WDTT engine for tunnels through VK. */
object Connection {
    const val WDTT_PROFILE = 0
    private val xray = MutableStateFlow(XrayVpnService.Status())
    private val wdttNode = MutableStateFlow("")
    private val mutex = Mutex()
    private var registered = false
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    @Volatile private var watchdog: Job? = null
    /** What the automatic switch between WDTT servers did last, for the main screen. */
    val wdttNotice = MutableStateFlow("")

    fun attach(context: Context) {
        val app = context.applicationContext
        if (!registered) {
            registered = true
            ContextCompat.registerReceiver(app, object : BroadcastReceiver() {
                override fun onReceive(c: Context, intent: Intent) { xray.value = XrayVpnService.read(intent) }
            }, IntentFilter(app.packageName + XrayVpnService.STATUS), ContextCompat.RECEIVER_NOT_EXPORTED)
            wdttNode.value = app.getSharedPreferences("panks-connection", Context.MODE_PRIVATE).getString("wdtt", "").orEmpty()
            QuickToggle.watch(app)
        }
        // The service may have been running longer than this screen; ask it for the current state.
        app.sendBroadcast(Intent(app.packageName + XrayVpnService.QUERY).setPackage(app.packageName))
    }

    private val wdttBase: Flow<ConnectionUi> = combine(
        TunnelManager.running, TunnelManager.transition, TunnelManager.vpnInterfaceUp, TunnelManager.activeWorkers, TunnelManager.connectionIssue,
    ) { running, transition, up, workers, issue ->
        val phase = when {
            running && up && workers > 0 -> Phase.ON
            transition == TunnelTransition.STOPPING -> Phase.OFF
            running || transition == TunnelTransition.STARTING -> Phase.CONNECTING
            else -> Phase.OFF
        }
        ConnectionUi(phase, detail = if (phase == Phase.ON) "WDTT, каналов: $workers" else "",
            error = if (phase == Phase.OFF) issue?.let { "${it.title}. ${it.action}" }.orEmpty() else "")
    }

    /** WDTT's delay is shown only when the person presses the ping button. */
    private val wdtt: Flow<ConnectionUi> = wdttBase

    val ui: Flow<ConnectionUi> = combine(wdtt, xray, wdttNode) { w, x, node ->
        when {
            w.phase != Phase.OFF -> w.copy(nodeId = node)
            x.state == XrayVpnService.DISCONNECTED -> w.copy(error = x.message.ifBlank { w.error })
            else -> ConnectionUi(when (x.state) {
                XrayVpnService.CONNECTED -> Phase.ON
                XrayVpnService.UNSTABLE -> Phase.UNSTABLE
                else -> Phase.CONNECTING
            }, x.nodeId, x.name, x.delay, x.up, x.down, rules = x.rules)
        }
    }

    suspend fun connect(context: Context, node: Node, state: ClientState) = mutex.withLock {
        val app = context.applicationContext
        val routing = state.routing
        watchdog?.cancel(); wdttNotice.value = ""
        if (node.kind == NodeKind.XRAY) {
            val rules = withContext(Dispatchers.IO) { GeoStore(app).rules(state.routingFor(node)) }
            stopWdtt(app)
            XrayVpnService.start(app, state.failoverOrder(node).map { it.link }, routing, rules)
        } else {
            val intent = prepareWdtt(app, node, routing)
            stopXray(app); stopWdtt(app)
            ContextCompat.startForegroundService(app, intent)
            watch(app, state.failoverOrder(node), state.routing)
        }
    }

    suspend fun disconnect(context: Context) {
        watchdog?.cancel(); wdttNotice.value = ""
        mutex.withLock {
            val app = context.applicationContext
            stopXray(app); stopWdtt(app)
        }
    }

    /**
     * WDTT has no failover of its own: when the server stops answering, the next WDTT server of the same
     * subscription takes over. Problems on the VK side are the same for every server, so they never cause a switch.
     */
    private fun watch(app: Context, plan: List<Node>, routing: AppRouting) {
        if (plan.size < 2) return
        watchdog = scope.launch {
            var index = 0
            while (isActive) {
                if (!failed(app)) return@launch
                index++
                if (index >= plan.size) {
                    wdttNotice.value = "Ни один сервер WDTT не ответил"
                    return@launch
                }
                val next = plan[index]
                wdttNotice.value = "Сервер не отвечал, переключено на ${next.name}"
                mutex.withLock {
                    val intent = runCatching { prepareWdtt(app, next, routing) }.getOrElse { return@launch }
                    stopWdtt(app)
                    ContextCompat.startForegroundService(app, intent)
                }
            }
        }
    }

    private val vkSide = setOf(ConnectionIssueKind.ACCESS, ConnectionIssueKind.VK_GUEST_AUTH_REQUIRED, ConnectionIssueKind.VK_MODE_SETTINGS, ConnectionIssueKind.PROXY_PORT_IN_USE)
    private val serverFailures = setOf(TunnelStopReason.CriticalError, TunnelStopReason.NetworkRecoveryFailed, TunnelStopReason.RestoreFailed)

    /** Waits until the current WDTT server looks dead (true), or until watching makes no sense any more (false). */
    private suspend fun failed(app: Context): Boolean {
        delay(5_000) // The engine needs a moment to report that it started.
        var badSince = 0L; var upSince = 0L
        while (true) {
            val now = System.currentTimeMillis()
            val issue = TunnelManager.connectionIssue.value
            val stopped = !TunnelManager.running.value && TunnelManager.transition.value == TunnelTransition.IDLE
            if (stopped) {
                val reason = TunnelManager.lastStopReason.value
                return reason in serverFailures && issue?.kind !in vkSide
            }
            val up = TunnelManager.vpnInterfaceUp.value && TunnelManager.activeWorkers.value > 0
            when {
                // The server answered; from now on only the engine giving up counts.
                TunnelManager.lastHandshakeAt.value > 0 -> { badSince = 0; upSince = 0 }
                issue?.kind in vkSide || !online(app) -> { badSince = 0; upSince = 0 }
                !up -> { upSince = 0; if (badSince == 0L) badSince = now else if (now - badSince > 60_000) return true }
                else -> { badSince = 0; if (upSince == 0L) upSince = now else if (now - upSince > 90_000) return true }
            }
            delay(5_000)
        }
    }

    private fun online(app: Context): Boolean {
        val cm = app.getSystemService(ConnectivityManager::class.java) ?: return true
        @Suppress("DEPRECATION")
        return cm.allNetworks.any { n ->
            cm.getNetworkCapabilities(n)?.let { it.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED) && !it.hasTransport(NetworkCapabilities.TRANSPORT_VPN) } == true
        }
    }

    private suspend fun prepareWdtt(app: Context, node: Node, routing: AppRouting): Intent {
        val store = SettingsStore(app)
        val parts = WdttDeepLink.validate(node.link, allowMissingHashes = true).parts
            ?: throw NeedsVkSetup("Ссылка WDTT повреждена")
        // The VK sign-in belongs to this slot, so it survives switching between servers.
        store.applyWdttDeepLink(WdttDeepLinkApplyPlan(node.link, WDTT_PROFILE, requiresConfirmation = false, storeAsLink = false),
            preserveVkHashes = parts.hashes.isBlank())
        store.saveCaptchaPreference(autoEnabled = false, profileIndex = WDTT_PROFILE)
        val guest = store.teamsEnabledForProfile(WDTT_PROFILE).first()
        val hashes = store.vkHashesForProfile(WDTT_PROFILE).first()
        if (!guest && hashes.isEmpty()) {
            val account = VkAuthorizedGateway.enabled(app, store.localContinuationProfile(WDTT_PROFILE))
            throw NeedsVkSetup(if (account) "Войдите в ВК и получите хеши" else "Для анонимного режима нужны ВК-хеши")
        }
        val installed = app.packageManager.getInstalledPackages(0).mapTo(HashSet()) { it.packageName }
        routing.resolve(installed, app.packageName) // Same refusal of an empty list as for Xray.
        store.replaceVpnApps(WDTT_PROFILE, routing.mode == AppMode.ONLY, routing.selected)
        wdttNode.value = node.id
        app.getSharedPreferences("panks-connection", Context.MODE_PRIVATE).edit().putString("wdtt", node.id).apply()
        TunnelManager.clearConnectionIssue()
        return buildTunnelStartIntentFromSettings(app, WDTT_PROFILE) ?: throw NeedsVkSetup("Не хватает параметров WDTT")
    }

    private suspend fun stopXray(app: Context) {
        if (xray.value.state == XrayVpnService.DISCONNECTED) { xray.value = XrayVpnService.Status(); return }
        XrayVpnService.stop(app)
        withTimeoutOrNull(8_000) { xray.first { it.state == XrayVpnService.DISCONNECTED } }
    }

    private suspend fun stopWdtt(app: Context) {
        TunnelManager.clearConnectionIssue()
        if (!TunnelManager.running.value && TunnelManager.transition.value != TunnelTransition.STARTING) return
        app.startService(Intent(app, TunnelService::class.java).setAction("STOP"))
        withTimeoutOrNull(15_000) {
            combine(TunnelManager.running, TunnelManager.transition) { r, t -> !r && t == TunnelTransition.IDLE }.first { it }
        }
    }
}
