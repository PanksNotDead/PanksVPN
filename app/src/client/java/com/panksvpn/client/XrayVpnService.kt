package com.panksvpn.client

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.ServiceInfo
import android.net.VpnService
import android.os.Build
import android.os.ParcelFileDescriptor
import android.os.PowerManager
import android.os.SystemClock
import android.system.Os
import android.util.Log
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat
import androidx.core.content.ContextCompat
import com.panksvpn.core.AppMode
import com.panksvpn.core.AppRouting
import com.panksvpn.core.Failover
import com.panksvpn.core.LinkException
import com.panksvpn.core.RoutingRules
import com.panksvpn.core.ShareLink
import com.panksvpn.core.XrayConfig
import com.wdtt.plus.R
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import libv2ray.CoreCallbackHandler
import libv2ray.CoreController
import libv2ray.Libv2ray

/** Runs in the ":xray" process, so its Go runtime never shares a process with the WireGuard one. */
class XrayVpnService : VpnService() {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO.limitedParallelism(1))
    private var session: Job? = null
    private val power by lazy { getSystemService(PowerManager::class.java) }
    @Volatile private var core: CoreController? = null
    private var tun: ParcelFileDescriptor? = null
    @Volatile private var last = Status()
    @Volatile private var lastStartId = 0
    @Volatile private var routing = AppRouting()
    @Volatile private var rules: RoutingRules.Result? = null
    @Volatile private var rulesNote = ""
    private var lastShown = ""

    private val query = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) = publish(last)
    }

    override fun onCreate() {
        // Read by the Go runtime when the core library loads, so it must be set before the first Libv2ray call.
        runCatching { Os.setenv("GOMEMLIMIT", "96MiB", false); Os.setenv("GOGC", "60", false) }
        super.onCreate()
        ContextCompat.registerReceiver(this, query, IntentFilter(packageName + QUERY), ContextCompat.RECEIVER_NOT_EXPORTED)
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_PING) {
            // The button in the notification: one check through the tunnel, the answer in a short notification.
            scope.launch {
                val ms = runCatching { core?.measureDelay(CHECK_URL) ?: -1L }.getOrDefault(-1L)
                PingResult.show(this@XrayVpnService, last.name, ms)
            }
            return START_NOT_STICKY
        }
        lastStartId = startId
        val links = intent?.getStringArrayListExtra(EXTRA_LINKS).orEmpty()
        if (intent?.action == ACTION_STOP || links.isEmpty()) {
            session?.cancel()
            interrupt()
            scope.launch { shutdown("", startId) }
            return START_NOT_STICKY
        }
        routing = AppRouting(AppMode.entries.firstOrNull { it.name == intent?.getStringExtra(EXTRA_MODE) } ?: AppMode.ALL,
            intent?.getStringArrayListExtra(EXTRA_APPS).orEmpty().toSet(), intent?.getStringArrayListExtra(EXTRA_APPS).orEmpty().toSet())
        rules = RoutingRules.Result.fromJson(intent?.getStringExtra(EXTRA_RULES))
        foreground(getString(R.string.status_connecting))
        val previous = session
        previous?.cancel()
        if (previous?.isActive == false) interrupt()
        session = scope.launch {
            previous?.join()
            run(links, startId)
        }
        return START_REDELIVER_INTENT
    }

    private suspend fun run(links: List<String>, startId: Int) {
        val failover = Failover(links.size)
        // Each server gets a second chance before the app gives up on the first connection.
        var startAttempts = 0
        var everConnected = false
        while (scope.isActive) {
            val node = ShareLink.parseNode(links[failover.index]) ?: return shutdown(getString(R.string.error_bad_link), startId)
            publish(Status(CONNECTING, node.id, node.name))
            foreground(getString(R.string.status_connecting_to, node.name))
            val failure = runCatching { start(node.link) }.exceptionOrNull()
            if (failure is kotlinx.coroutines.CancellationException) throw failure
            if (failure != null) Log.w(TAG, "Core start failed: ${failure.javaClass.simpleName}")
            if (failure is LinkException) return shutdown(failure.message.orEmpty(), startId)
            if (failure is NoPermission) return shutdown(getString(R.string.error_no_permission), startId)

            var moved = false
            var up = 0L; var down = 0L
            if (failure == null) {
                // Checks wake the radio, so with the screen off they are rare; turning the screen on brings them back at once.
                var nextCheck = 0L; var awake = power.isInteractive; var lastStats = 0L
                while (scope.isActive && !moved) {
                    val now = SystemClock.elapsedRealtime()
                    val interactive = power.isInteractive
                    if (interactive && !awake) nextCheck = minOf(nextCheck, now)
                    awake = interactive
                    if (now >= nextCheck) {
                        val ms = runCatching { core?.measureDelay(CHECK_URL) ?: -1L }.getOrDefault(-1L)
                        if (ms >= 0) {
                            everConnected = true; startAttempts = 0; failover.success()
                            // The notification is redrawn only when its text changes.
                            if (last.state != CONNECTED || lastShown != node.id) { foreground(getString(R.string.status_connected_to, node.name)); lastShown = node.id }
                            publish(Status(CONNECTED, node.id, node.name, ms, up, down))
                            nextCheck = SystemClock.elapsedRealtime() + if (interactive) CHECK_EVERY_MS else IDLE_CHECK_EVERY_MS
                        } else {
                            publish(last.copy(state = if (last.state == CONNECTED) UNSTABLE else last.state, delay = -1))
                            // Before the first success there is no reason to wait for three checks.
                            if (last.state == CONNECTING) break
                            moved = failover.failure()
                            nextCheck = SystemClock.elapsedRealtime() + RECHECK_AFTER_MS
                        }
                    }
                    delay(if (interactive) 1_000 else 5_000)
                    // Nobody sees the counters with the screen off; the core keeps them, so nothing is lost.
                    val t = SystemClock.elapsedRealtime()
                    if (!power.isInteractive && t - lastStats < IDLE_STATS_MS) continue
                    lastStats = t
                    core?.queryAllOutboundTrafficStats().orEmpty().split(';').forEach {
                        val f = it.split(',')
                        if (f.size == 3 && f[0] == "proxy") { val n = f[2].toLongOrNull() ?: 0; if (f[1] == "uplink") up += n else down += n }
                    }
                    if (last.state == CONNECTED && power.isInteractive) publish(last.copy(up = up, down = down))
                }
            }
            if (!moved) {
                startAttempts++
                if (!everConnected && startAttempts >= links.size * 2) return shutdown(getString(R.string.error_unreachable), startId)
                failover.failure(fatal = true)
                delay(1_000L * startAttempts.coerceAtMost(15))
            }
        }
    }

    private class NoPermission : Exception()

    private fun start(link: String) {
        stopCore()
        if (prepare(this) != null) throw NoPermission()
        val old = tun
        // establish() replaces the old interface in place: traffic never leaves outside the VPN while switching.
        tun = Builder().setSession(getString(R.string.app_brand)).setMtu(XrayConfig.MTU)
            .addAddress("10.77.0.2", 30).addRoute("0.0.0.0", 0)
            .addAddress("fd77::2", 126).addRoute("::", 0)
            .addDnsServer("1.1.1.1").addDnsServer("8.8.8.8")
            .apply {
                val installed = packageManager.getInstalledPackages(0).mapTo(HashSet()) { it.packageName }
                val (allowed, disallowed) = routing.resolve(installed, packageName)
                allowed.forEach(::addAllowedApplication); disallowed.forEach(::addDisallowedApplication)
            }
            .setConfigureIntent(openApp())
            .apply { if (Build.VERSION.SDK_INT >= 29) setMetered(false) }
            .establish() ?: throw NoPermission()
        old?.close()
        Libv2ray.initCoreEnv(filesDir.absolutePath, "")
        val controller = Libv2ray.newCoreController(object : CoreCallbackHandler {
            override fun startup(): Long = 0
            override fun shutdown(): Long = 0
            override fun onEmitStatus(code: Long, message: String?): Long = 0
        })
        core = controller
        val custom = rules
        try {
            controller.startLoop(XrayConfig.build(link, custom), tun!!.fd)
            rulesNote = if (custom == null) "" else "Применены правила сервера: ${custom.rules.length()}"
        } catch (e: Exception) {
            if (custom == null) throw e
            // Broken rules must not take the connection down: connect without them.
            Log.w(TAG, "Core rejected the routing rules, connecting without them: ${e.message?.take(300)}")
            rules = null
            rulesNote = "Ядро не приняло правила сервера, подключено без них: ${e.message?.take(160)}"
            controller.startLoop(XrayConfig.build(link), tun!!.fd)
        }
    }

    /** Stopping the core cancels a running check, which would otherwise hold the worker for seconds. */
    private fun interrupt() { val running = core ?: return; Thread { runCatching { running.stopLoop() } }.start() }

    private fun stopCore() { runCatching { core?.stopLoop() }; core = null }

    private fun shutdown(message: String, startId: Int) {
        stopCore()
        runCatching { tun?.close() }; tun = null
        publish(Status(message = message))
        ServiceCompat.stopForeground(this, ServiceCompat.STOP_FOREGROUND_REMOVE)
        // A newer start command must not be killed by this older shutdown.
        stopSelfResult(startId)
    }

    /** Another VPN app took the slot, or the user switched the VPN off in Android settings. */
    override fun onRevoke() { session?.cancel(); interrupt(); scope.launch { shutdown(getString(R.string.error_revoked), lastStartId) } }

    override fun onDestroy() {
        unregisterReceiver(query)
        session?.cancel()
        stopCore()
        runBlocking { session?.join() }
        stopCore(); runCatching { tun?.close() }
        if (last.state != DISCONNECTED) publish(Status())
        scope.cancel()
        super.onDestroy()
    }

    private fun publish(status: Status) {
        last = status
        sendBroadcast(Intent(packageName + STATUS).setPackage(packageName).putExtra("state", status.state)
            .putExtra("node", status.nodeId).putExtra("name", status.name).putExtra("delay", status.delay)
            .putExtra("up", status.up).putExtra("down", status.down).putExtra("message", status.message)
            .putExtra("rules", if (status.state == DISCONNECTED) "" else rulesNote))
    }

    private fun openApp() = PendingIntent.getActivity(this, 1, Intent(this, ClientActivity::class.java), PendingIntent.FLAG_IMMUTABLE)

    private fun foreground(text: String) {
        lastShown = ""
        getSystemService(NotificationManager::class.java)
            .createNotificationChannel(NotificationChannel(CHANNEL, getString(R.string.channel_vpn), NotificationManager.IMPORTANCE_LOW))
        val stop = PendingIntent.getService(this, 2, Intent(this, javaClass).setAction(ACTION_STOP), PendingIntent.FLAG_IMMUTABLE)
        val notification: Notification = NotificationCompat.Builder(this, CHANNEL)
            .setSmallIcon(R.drawable.ic_panks_status).setContentTitle(getString(R.string.app_brand)).setContentText(text)
            .setContentIntent(openApp()).setOngoing(true).setOnlyAlertOnce(true)
            .addAction(0, getString(R.string.ping), PendingIntent.getService(this, 3, Intent(this, javaClass).setAction(ACTION_PING), PendingIntent.FLAG_IMMUTABLE))
            .addAction(0, getString(R.string.disconnect), stop).build()
        ServiceCompat.startForeground(this, NOTIFICATION, notification,
            if (Build.VERSION.SDK_INT >= 34) ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE else 0)
    }

    data class Status(
        val state: String = DISCONNECTED, val nodeId: String = "", val name: String = "",
        val delay: Long = -1, val up: Long = 0, val down: Long = 0, val message: String = "",
        /** What became of the server's routing rules, for the settings screen. */
        val rules: String = "",
    )

    companion object {
        private const val TAG = "PanksXray"
        private const val CHANNEL = "panks_vpn"
        private const val NOTIFICATION = 7701
        private const val CHECK_EVERY_MS = 20_000L
        private const val IDLE_CHECK_EVERY_MS = 300_000L
        private const val RECHECK_AFTER_MS = 4_000L
        private const val IDLE_STATS_MS = 60_000L
        private const val CHECK_URL = "https://www.gstatic.com/generate_204"
        private const val EXTRA_LINKS = "links"
        private const val EXTRA_MODE = "mode"
        private const val EXTRA_APPS = "apps"
        private const val EXTRA_RULES = "rules"
        private const val ACTION_PING = "com.panksvpn.PING"
        private const val ACTION_STOP = "com.panksvpn.STOP"
        const val STATUS = ".XRAY_STATUS"
        const val QUERY = ".XRAY_QUERY"
        const val DISCONNECTED = "disconnected"
        const val CONNECTING = "connecting"
        const val CONNECTED = "connected"
        const val UNSTABLE = "unstable"

        fun start(context: Context, links: List<String>, routing: AppRouting, rules: RoutingRules.Result? = null) = ContextCompat.startForegroundService(context,
            Intent(context, XrayVpnService::class.java).putStringArrayListExtra(EXTRA_LINKS, ArrayList(links.take(24)))
                .putExtra(EXTRA_MODE, routing.mode.name).putStringArrayListExtra(EXTRA_APPS, ArrayList(routing.selected))
                .putExtra(EXTRA_RULES, rules?.toJson()))

        fun stop(context: Context) { context.startService(Intent(context, XrayVpnService::class.java).setAction(ACTION_STOP)) }

        fun read(intent: Intent) = Status(intent.getStringExtra("state") ?: DISCONNECTED, intent.getStringExtra("node").orEmpty(),
            intent.getStringExtra("name").orEmpty(), intent.getLongExtra("delay", -1), intent.getLongExtra("up", 0),
            intent.getLongExtra("down", 0), intent.getStringExtra("message").orEmpty(), intent.getStringExtra("rules").orEmpty())
    }
}
