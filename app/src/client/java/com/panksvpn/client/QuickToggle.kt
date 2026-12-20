package com.panksvpn.client

import android.app.PendingIntent
import android.appwidget.AppWidgetManager
import android.appwidget.AppWidgetProvider
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.net.VpnService
import android.os.Build
import android.os.Bundle
import android.service.quicksettings.Tile
import android.service.quicksettings.TileService
import android.widget.RemoteViews
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.result.contract.ActivityResultContracts
import androidx.lifecycle.lifecycleScope
import com.wdtt.plus.R
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch

/** The one-tap switch behind the quick-settings tile, the home-screen widget and the launcher shortcuts. */
object QuickToggle {
    const val TOGGLE = "com.panksvpn.action.TOGGLE"
    const val CONNECT = "com.wdtt.plus.action.CONNECT"
    const val DISCONNECT = "com.wdtt.plus.action.DISCONNECT"
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
    private var watching: Job? = null

    /** Whether a connection is on; asks the VPN process first, since it may outlive this one. */
    suspend fun isOn(context: Context): Boolean {
        Connection.attach(context)
        delay(300)
        return Connection.ui.first().phase != Phase.OFF
    }

    /** Runs in the app's own scope, so closing the invisible activity does not cut the connection short. */
    fun run(context: Context, connect: Boolean) {
        val app = context.applicationContext
        scope.launch {
            val message = try {
                if (!connect) { Connection.disconnect(app); null }
                else {
                    val repo = ClientRepository.get(app)
                    repo.load()
                    val state = repo.state.value
                    val node = state.selected
                    if (node == null) "Сначала добавьте сервер в PanksVPN"
                    else { Connection.connect(app, node, state); null }
                }
            } catch (e: kotlinx.coroutines.CancellationException) { throw e }
            catch (e: NeedsVkSetup) { open(app); e.message }
            catch (e: Exception) { "Не удалось подключиться. Откройте PanksVPN" }
            message?.let { Toast.makeText(app, it, Toast.LENGTH_LONG).show() }
            refresh(app)
        }
    }

    private fun open(app: Context) = app.startActivity(Intent(app, ClientActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))

    /** Keeps the tile and the widgets in step with the connection while the app's process lives. */
    fun watch(context: Context) {
        if (watching != null) return
        val app = context.applicationContext
        watching = scope.launch {
            Connection.ui.map { it.phase to it.nodeId }.distinctUntilChanged().collect { refresh(app) }
        }
    }

    fun refresh(context: Context) {
        runCatching { TileService.requestListeningState(context, ComponentName(context, PanksTileService::class.java)) }
        PanksWidget.update(context)
    }

    fun intent(context: Context, action: String): Intent =
        Intent(context, PanksControlActivity::class.java).setAction(action)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_NO_ANIMATION or Intent.FLAG_ACTIVITY_EXCLUDE_FROM_RECENTS)
}

/** Invisible: asks Android for the VPN permission when needed, then switches and closes. */
class PanksControlActivity : ComponentActivity() {
    private val permission = registerForActivityResult(ActivityResultContracts.StartActivityForResult()) {
        if (VpnService.prepare(this) == null) QuickToggle.run(this, connect = true)
        else Toast.makeText(this, "Без разрешения Android не даст создать VPN", Toast.LENGTH_LONG).show()
        finish()
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        if (savedInstanceState != null) return
        lifecycleScope.launch {
            val connect = when (intent?.action) {
                QuickToggle.CONNECT -> true
                QuickToggle.DISCONNECT -> false
                else -> !QuickToggle.isOn(this@PanksControlActivity)
            }
            val ask = if (connect) VpnService.prepare(this@PanksControlActivity) else null
            if (ask != null) permission.launch(ask)
            else { QuickToggle.run(this@PanksControlActivity, connect); finish() }
        }
    }
}

class PanksTileService : TileService() {
    private var job: Job? = null

    override fun onStartListening() {
        super.onStartListening()
        job?.cancel()
        Connection.attach(this)
        job = CoroutineScope(Dispatchers.Main).launch {
            Connection.ui.collect { ui ->
                val tile = qsTile ?: return@collect
                tile.state = if (ui.phase == Phase.OFF) Tile.STATE_INACTIVE else Tile.STATE_ACTIVE
                tile.label = "PanksVPN"
                if (Build.VERSION.SDK_INT >= 29) tile.subtitle = when (ui.phase) {
                    Phase.OFF -> "Выключен"; Phase.CONNECTING -> "Подключение…"; else -> "Включён"
                }
                tile.updateTile()
            }
        }
    }

    @Suppress("DEPRECATION")
    private fun collapseTo(intent: Intent) = startActivityAndCollapse(intent)

    override fun onStopListening() { job?.cancel(); job = null; super.onStopListening() }

    override fun onClick() {
        super.onClick()
        val on = qsTile?.state == Tile.STATE_ACTIVE
        if (on || VpnService.prepare(this) == null) { QuickToggle.run(this, connect = !on); return }
        // The VPN permission needs an activity.
        val intent = QuickToggle.intent(this, QuickToggle.CONNECT)
        if (Build.VERSION.SDK_INT >= 34) startActivityAndCollapse(PendingIntent.getActivity(this, 7, intent, PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT))
        else collapseTo(intent)
    }
}

class PanksWidget : AppWidgetProvider() {
    override fun onUpdate(context: Context, manager: AppWidgetManager, ids: IntArray) {
        val app = context.applicationContext
        val pending = goAsync()
        CoroutineScope(Dispatchers.Main).launch {
            try {
                val on = runCatching { QuickToggle.isOn(app) }.getOrDefault(false)
                val name = runCatching { ClientRepository.get(app).also { it.load() }.state.value.selected?.name }.getOrNull()
                ids.forEach { manager.updateAppWidget(it, views(app, on, name)) }
            } finally { pending.finish() }
        }
    }

    companion object {
        fun update(context: Context) {
            val manager = AppWidgetManager.getInstance(context) ?: return
            val ids = runCatching { manager.getAppWidgetIds(ComponentName(context, PanksWidget::class.java)) }.getOrNull() ?: return
            if (ids.isEmpty()) return
            context.sendBroadcast(Intent(context, PanksWidget::class.java).setAction(AppWidgetManager.ACTION_APPWIDGET_UPDATE)
                .putExtra(AppWidgetManager.EXTRA_APPWIDGET_IDS, ids))
        }

        private fun views(context: Context, on: Boolean, name: String?) = RemoteViews(context.packageName, R.layout.panks_widget).apply {
            setInt(R.id.panks_widget_toggle, "setBackgroundResource", if (on) R.drawable.bg_widget_button_active else R.drawable.bg_widget_button_inactive)
            setTextViewText(R.id.panks_widget_state, if (on) "Включён" else "Выключен")
            setTextViewText(R.id.panks_widget_name, name ?: "PanksVPN")
            val tap = PendingIntent.getActivity(context, 8, QuickToggle.intent(context, QuickToggle.TOGGLE), PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
            setOnClickPendingIntent(R.id.panks_widget_container, tap)
        }
    }
}
