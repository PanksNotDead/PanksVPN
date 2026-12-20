package com.panksvpn.admin

import android.text.format.Formatter
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Lock
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.Checkbox
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.unit.dp
import com.panksvpn.admin.core.Backup
import com.panksvpn.admin.core.Countries
import com.panksvpn.admin.core.RuExit
import com.panksvpn.admin.core.Server
import java.time.LocalDate
import java.time.format.DateTimeFormatter

/** Bars of traffic per day, the newest on the right, with the busiest day and the total underneath. */
@Composable
internal fun TrafficChart(series: List<Pair<LocalDate, Long>>, modifier: Modifier = Modifier) {
    val context = LocalContext.current
    val max = series.maxOfOrNull { it.second } ?: 0L
    val bar = MaterialTheme.colorScheme.primary
    val empty = MaterialTheme.colorScheme.surfaceVariant
    var picked by remember(series) { mutableStateOf(series.lastIndex) }
    Column(modifier.fillMaxWidth().testTag("traffic-chart")) {
        Canvas(Modifier.fillMaxWidth().height(72.dp).clickable { picked = (picked + 1).coerceAtMost(series.lastIndex) }) {
            if (series.isEmpty()) return@Canvas
            val step = size.width / series.size
            series.forEachIndexed { i, (_, v) ->
                val h = if (max > 0) (v.toFloat() / max * size.height).coerceAtLeast(if (v > 0) 3f else 0f) else 0f
                drawRoundRect(empty, Offset(i * step + step * 0.15f, 0f), Size(step * 0.7f, size.height), CornerRadius(3f))
                if (h > 0) drawRoundRect(bar.copy(alpha = if (i == picked) 1f else 0.7f), Offset(i * step + step * 0.15f, size.height - h), Size(step * 0.7f, h), CornerRadius(3f))
            }
        }
        val total = series.sumOf { it.second }
        val day = DateTimeFormatter.ofPattern("d MMM")
        val today = series.lastOrNull()
        Hint(if (total == 0L) "Пока нет данных: приложение считает трафик, пока открыто, и при фоновой проверке каждые полчаса"
            else "За ${series.size} дн.: ${Formatter.formatShortFileSize(context, total)} · сегодня ${Formatter.formatShortFileSize(context, today?.second ?: 0)}" +
                (series.maxByOrNull { it.second }?.let { " · больше всего ${it.first.format(day)}: ${Formatter.formatShortFileSize(context, it.second)}" } ?: ""),
            Modifier.padding(top = 4.dp))
    }
}

/** The server in Russia for Russian sites over WDTT. */
@Composable
internal fun ExitCard(exit: RuExit?, linked: Int, idle: Boolean, onInstall: () -> Unit, onForget: () -> Unit) {
    var forget by remember { mutableStateOf(false) }
    Card(Modifier.testTag("ru-exit")) {
        Text("РФ-выход для WDTT", style = MaterialTheme.typography.titleMedium)
        if (exit == null || !exit.ready) {
            Hint("Отдельный сервер в России. Российские сайты, открытые через WDTT, выйдут с него и увидят российский адрес; остальное по-прежнему идёт за границу. Нужен чистый сервер Debian или Ubuntu с доступом по SSH.", Modifier.padding(top = 4.dp))
            Button(onInstall, Modifier.fillMaxWidth().padding(top = 10.dp), enabled = idle) { Text("Установить РФ-сервер") }
        } else {
            Hint("${exit.host} · подключено серверов: $linked. Подключите сервер в его меню: «Русские сайты через РФ-выход».", Modifier.padding(top = 4.dp))
            Row(Modifier.padding(top = 6.dp)) {
                TextButton(onInstall, enabled = idle) { Text("Переустановить") }
                TextButton({ forget = true }, enabled = idle && linked == 0) { Text("Забыть") }
            }
        }
    }
    if (forget) AlertDialog({ forget = false }, title = { Text("Забыть РФ-сервер?") }, text = { Text("Приложение забудет его адрес и ключ. Сам сервер не изменится.") },
        confirmButton = { Button({ forget = false; onForget() }) { Text("Забыть") } }, dismissButton = { TextButton({ forget = false }) { Text("Отмена") } })
}

@Composable
internal fun ExitInstallDialog(exit: RuExit?, onDismiss: () -> Unit, onInstall: (host: String, port: Int, user: String, password: String) -> Unit) {
    var host by remember { mutableStateOf(exit?.host.orEmpty()) }
    var port by remember { mutableStateOf((exit?.sshPort ?: 22).toString()) }
    var user by remember { mutableStateOf(exit?.sshUser ?: "root") }
    var password by remember { mutableStateOf("") }
    val ok = host.trim().matches(Regex("[A-Za-z0-9.:-]{3,253}")) && port.toIntOrNull() in 1..65535 && user.isNotBlank() && password.isNotEmpty()
    AlertDialog(onDismiss, title = { Text("РФ-сервер") }, text = {
        Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Hint("Установится только WireGuard, без панели. Сервер перестанет отвечать на ping, как остальные.")
            Field("IP-адрес", host) { host = it }
            Field("Порт SSH", port, number = true) { port = it }
            Field("Логин", user) { user = it }
            Field("Пароль", password, secret = true) { password = it }
        }
    }, confirmButton = { Button({ onInstall(host.trim(), port.toInt(), user.trim(), password) }, enabled = ok) { Text("Установить") } },
        dismissButton = { TextButton(onDismiss) { Text("Отмена") } })
}

/** Turning the exit on or off for one server needs both servers' passwords; nothing is stored. */
@Composable
internal fun ExitLinkDialog(server: Server, exit: RuExit, link: Boolean, onDismiss: () -> Unit, onDone: (password: String, exitPassword: String) -> Unit) {
    var password by remember { mutableStateOf("") }
    var exitPassword by remember { mutableStateOf("") }
    AlertDialog(onDismiss, title = { Text(if (link) "Русские сайты через РФ-выход" else "Русские сайты напрямую") }, text = {
        Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Text(if (link) "Клиенты WDTT сервера «${server.name}» будут открывать российские сайты через ${exit.host}. Остальной трафик не изменится. Если РФ-сервер упадёт, российские сайты через WDTT на это время перестанут открываться."
                else "Российские сайты снова будут выходить с сервера «${server.name}».")
            Field("Пароль ${server.sshUser}@${server.sshHost}", password, secret = true) { password = it }
            Field("Пароль ${exit.sshUser}@${exit.host}", exitPassword, secret = true, hint = if (link) null else "Можно оставить пустым, если РФ-сервер недоступен") { exitPassword = it }
        }
    }, confirmButton = { Button({ onDone(password, exitPassword) }, enabled = password.isNotEmpty() && (exitPassword.isNotEmpty() || !link)) { Text(if (link) "Подключить" else "Отключить") } },
        dismissButton = { TextButton(onDismiss) { Text("Отмена") } })
}

/** "Server A is replaced by B" in one step. */
@Composable
internal fun ReplaceDialog(server: Server, others: List<Server>, onDismiss: () -> Unit, onReplace: (target: Server, removeOld: Boolean) -> Unit) {
    var target by remember { mutableStateOf(others.firstOrNull()) }
    var remove by remember { mutableStateOf(true) }
    AlertDialog(onDismiss, title = { Text("Заменить «${server.name}»") }, text = {
        Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(6.dp)) {
            if (others.isEmpty()) Text("Сначала установите или добавьте новый сервер, потом замените им этот.")
            else {
                Text("Пользователи, которым был разрешён только этот сервер, получат новый вместо него. Остальные и так видят все серверы.")
                others.forEach { s ->
                    Row(Modifier.fillMaxWidth().clickable { target = s }, verticalAlignment = Alignment.CenterVertically) {
                        RadioButton(target?.id == s.id, { target = s }); Text(Countries.label(s))
                    }
                }
                Row(Modifier.fillMaxWidth().clickable { remove = !remove }, verticalAlignment = Alignment.CenterVertically) {
                    Checkbox(remove, { remove = it }); Text("Убрать «${server.name}» из приложения и подписок")
                }
            }
        }
    }, confirmButton = { Button({ target?.let { onReplace(it, remove) } }, enabled = target != null) { Text("Заменить") } },
        dismissButton = { TextButton(onDismiss) { Text("Отмена") } })
}

/** Asks for a password for the backup file, twice when saving. */
@Composable
internal fun BackupPasswordDialog(saving: Boolean, onDismiss: () -> Unit, onDone: (String) -> Unit) {
    var password by remember { mutableStateOf("") }
    var again by remember { mutableStateOf("") }
    val ok = password.length >= Backup.MIN_PASSWORD && (!saving || password == again)
    AlertDialog(onDismiss, title = { Text(if (saving) "Резервная копия" else "Восстановление") }, text = {
        Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Text(if (saving) "В файле будут все серверы, ключи управления и пароли панелей. Он зашифрован этим паролем; без пароля восстановить его нельзя."
                else "Серверы и настройки в приложении заменятся теми, что в копии.")
            Field("Пароль копии", password, secret = true, hint = "Не короче ${Backup.MIN_PASSWORD} символов") { password = it }
            if (saving) Field("Пароль ещё раз", again, secret = true) { again = it }
        }
    }, confirmButton = { Button({ onDone(password) }, enabled = ok) { Text(if (saving) "Сохранить файл" else "Восстановить") } },
        dismissButton = { TextButton(onDismiss) { Text("Отмена") } })
}

@Composable
internal fun LockScreen(onUnlock: () -> Unit) {
    Column(Modifier.fillMaxSize().padding(32.dp), verticalArrangement = Arrangement.Center, horizontalAlignment = Alignment.CenterHorizontally) {
        Icon(Icons.Filled.Lock, null, tint = MaterialTheme.colorScheme.primary)
        Spacer(Modifier.height(16.dp))
        Text("PanksVPN Admin заблокирован", style = MaterialTheme.typography.titleMedium)
        Hint("Подтвердите отпечатком или PIN-кодом телефона", Modifier.padding(top = 6.dp))
        Button(onUnlock, Modifier.padding(top = 20.dp)) { Text("Разблокировать") }
    }
}

/** What a server card needs beyond its own server: the Russian exit and the other servers. */
internal class ServerExtra(
    val exit: RuExit? = null, val others: List<Server> = emptyList(),
    val onExit: (Server, Boolean, String, String) -> Unit = { _, _, _, _ -> },
    val onReplace: (Server, Server, Boolean) -> Unit = { _, _, _ -> },
)
