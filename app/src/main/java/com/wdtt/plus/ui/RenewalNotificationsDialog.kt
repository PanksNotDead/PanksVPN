package com.wdtt.plus.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.Remove
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Checkbox
import androidx.compose.material3.DatePicker
import androidx.compose.material3.DatePickerDialog
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.rememberDatePickerState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.wdtt.plus.ServerClientInfo
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import java.time.ZoneOffset
import java.time.format.DateTimeFormatter

private val renewalDateFormat = DateTimeFormatter.ofPattern("dd.MM.yyyy")

internal fun formatRenewalDate(unixSeconds: Long): String =
    if (unixSeconds <= 0) "не задана"
    else Instant.ofEpochSecond(unixSeconds).atZone(ZoneId.systemDefault()).toLocalDate().format(renewalDateFormat)

/** Дата из DatePicker (полночь UTC) → полдень этого дня по местному времени, unix-секунды. */
internal fun renewalUnixFromPickerMillis(millis: Long): Long =
    Instant.ofEpochMilli(millis).atZone(ZoneOffset.UTC).toLocalDate()
        .atTime(12, 0).atZone(ZoneId.systemDefault()).toEpochSecond()

private fun pickerMillisFromRenewal(unixSeconds: Long): Long? =
    unixSeconds.takeIf { it > 0 }?.let {
        Instant.ofEpochSecond(it).atZone(ZoneId.systemDefault()).toLocalDate()
            .atStartOfDay(ZoneOffset.UTC).toInstant().toEpochMilli()
    }

/**
 * PanksVPN: админ задаёт дату продления каждому клиенту, выбирает, кому
 * приходит уведомление, и за сколько дней до продления (для всех).
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun RenewalNotificationsDialog(
    clients: List<ServerClientInfo>,
    notifyDays: Int,
    busy: Boolean,
    onSaveDays: (Int) -> Unit,
    onSaveClient: (client: ServerClientInfo, renewalAt: Long, notify: Boolean) -> Unit,
    onDismiss: () -> Unit,
) {
    var days by remember(notifyDays) { mutableIntStateOf(notifyDays.coerceIn(1, 60)) }
    var pickerFor by remember { mutableStateOf<ServerClientInfo?>(null) }

    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("Уведомления о продлении") },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text(
                    "Дату продления клиент видит в приложении — она обновляется при каждом подключении к VPN. " +
                        "Отмеченные галочкой клиенты ещё и получат уведомление за выбранное число дней. " +
                        "Главный пароль сервера дату не получает — проверяйте на пароле клиента.",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text("Уведомлять за", modifier = Modifier.weight(1f))
                    IconButton(onClick = { days = (days - 1).coerceAtLeast(1) }, enabled = !busy && days > 1) {
                        Icon(Icons.Default.Remove, contentDescription = "Меньше дней")
                    }
                    Text("$days дн.", fontWeight = FontWeight.Bold)
                    IconButton(onClick = { days = (days + 1).coerceAtMost(60) }, enabled = !busy && days < 60) {
                        Icon(Icons.Default.Add, contentDescription = "Больше дней")
                    }
                }
                if (days != notifyDays) {
                    OutlinedButton(onClick = { onSaveDays(days) }, enabled = !busy, modifier = Modifier.fillMaxWidth()) {
                        Text("Сохранить: за $days дн.")
                    }
                }
                HorizontalDivider()
                if (clients.isEmpty()) {
                    Text("Клиентов пока нет.", style = MaterialTheme.typography.bodySmall)
                }
                LazyColumn(
                    modifier = Modifier.fillMaxWidth().heightIn(max = 360.dp),
                    verticalArrangement = Arrangement.spacedBy(2.dp),
                ) {
                    items(clients, key = { it.password }) { client ->
                        Row(
                            modifier = Modifier.fillMaxWidth().padding(vertical = 2.dp),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Checkbox(
                                checked = client.renewalNotify,
                                enabled = !busy,
                                onCheckedChange = { checked ->
                                    if (checked && client.renewalAt <= 0) {
                                        pickerFor = client
                                    } else {
                                        onSaveClient(client, client.renewalAt, checked)
                                    }
                                },
                            )
                            Column(modifier = Modifier.weight(1f)) {
                                Text(
                                    client.displayName(),
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                    fontWeight = FontWeight.SemiBold,
                                )
                                Text(
                                    "Продление: ${formatRenewalDate(client.renewalAt)}" +
                                        if (client.status == "deactivated") " · приостановлен" else "",
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                )
                            }
                            TextButton(onClick = { pickerFor = client }, enabled = !busy) {
                                Text("Дата")
                            }
                        }
                    }
                }
            }
        },
        confirmButton = { TextButton(onClick = onDismiss) { Text("Готово") } },
    )

    pickerFor?.let { client ->
        val pickerState = rememberDatePickerState(
            initialSelectedDateMillis = pickerMillisFromRenewal(client.renewalAt)
                ?: LocalDate.now().plusDays(30).atStartOfDay(ZoneOffset.UTC).toInstant().toEpochMilli(),
        )
        DatePickerDialog(
            onDismissRequest = { pickerFor = null },
            confirmButton = {
                TextButton(
                    onClick = {
                        val millis = pickerState.selectedDateMillis
                        pickerFor = null
                        if (millis != null) onSaveClient(client, renewalUnixFromPickerMillis(millis), true)
                    },
                ) { Text("Сохранить") }
            },
            dismissButton = {
                Row {
                    if (client.renewalAt > 0) {
                        TextButton(onClick = {
                            pickerFor = null
                            onSaveClient(client, 0, false)
                        }) { Text("Убрать дату") }
                    }
                    TextButton(onClick = { pickerFor = null }) { Text("Отмена") }
                }
            },
        ) {
            DatePicker(state = pickerState)
        }
    }
}
