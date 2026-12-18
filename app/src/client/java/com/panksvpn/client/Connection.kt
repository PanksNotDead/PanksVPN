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

enum class Phase { OFF, CONNECTING, ON, UNSTABLE }
data class ConnectionUi(
    val phase: Phase = Phase.OFF, val nodeId: String = "", val detail: String = "",
    val delay: Long = -1, val up: Long = 0, val down: Long = 0, val error: String = "",
)

class NeedsVkSetup(message: String) : Exception(message)

/** One switch for two engines: Xray for VLESS and friends, the WDTT engine for tunnels through VK. */
object Connection {
    const val WDTT_PROFILE = 0
    private val xray = MutableStateFlow(XrayVpnService.Status())
    private val wdttNode = MutableStateFlow("")
    private val mutex = Mutex()
    private var registered = false

    fun attach(context: Context) {
        val app = context.applicationContext
        if (!registered) {
            registered = true
            ContextCompat.registerReceiver(app, object : BroadcastReceiver() {
                override fun onReceive(c: Context, intent: Intent) { xray.value = XrayVpnService.read(intent) }
            }, IntentFilter(app.packageName + XrayVpnService.STATUS), ContextCompat.RECEIVER_NOT_EXPORTED)
            wdttNode.value = app.getSharedPreferences("panks-connection", Context.MODE_PRIVATE).getString("wdtt", "").orEmpty()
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

    private val wdtt: Flow<ConnectionUi> = combine(wdttBase, TunnelManager.handshakeRttMs) { w, rtt ->
        if (w.phase == Phase.ON && rtt != null) w.copy(delay = rtt) else w
    }

    val ui: Flow<ConnectionUi> = combine(wdtt, xray, wdttNode) { w, x, node ->
        when {
            w.phase != Phase.OFF -> w.copy(nodeId = node)
            x.state == XrayVpnService.DISCONNECTED -> w.copy(error = x.message.ifBlank { w.error })
            else -> ConnectionUi(when (x.state) {
                XrayVpnService.CONNECTED -> Phase.ON
                XrayVpnService.UNSTABLE -> Phase.UNSTABLE
                else -> Phase.CONNECTING
            }, x.nodeId, x.name, x.delay, x.up, x.down)
        }
    }

    suspend fun connect(context: Context, node: Node, state: ClientState) = mutex.withLock {
        val app = context.applicationContext
        val routing = state.routing
        if (node.kind == NodeKind.XRAY) {
            val rules = withContext(Dispatchers.IO) { GeoStore(app).rules(state.routingFor(node)) }
            stopWdtt(app)
            XrayVpnService.start(app, state.failoverOrder(node).map { it.link }, routing, rules)
        } else {
            val intent = prepareWdtt(app, node, routing)
            stopXray(app); stopWdtt(app)
            ContextCompat.startForegroundService(app, intent)
        }
    }

    suspend fun disconnect(context: Context) = mutex.withLock {
        val app = context.applicationContext
        stopXray(app); stopWdtt(app)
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
