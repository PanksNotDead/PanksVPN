package com.panksvpn.client

import android.content.Context
import android.content.Intent
import android.os.Build
import com.panksvpn.core.ClientState
import com.wdtt.plus.BuildConfig
import com.wdtt.plus.TunnelManager
import com.wdtt.plus.supportJournalForReport
import java.time.ZoneId
import java.time.ZonedDateTime
import java.time.format.DateTimeFormatter

/** One button for "it does not work": what the administrator needs, without keys or full links. */
object Report {
    fun text(context: Context, state: ClientState, link: ConnectionUi): String {
        val node = state.allNodes.firstOrNull { it.id == link.nodeId } ?: state.selected
        val ids = state.subscriptions.mapNotNull { it.clientId.takeIf(String::isNotBlank) }.distinct()
        return buildString {
            appendLine("Отчёт PanksVPN")
            appendLine("Время: " + ZonedDateTime.now(ZoneId.systemDefault()).format(DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss xxx")))
            appendLine("Версия: ${BuildConfig.VERSION_NAME} (${BuildConfig.VERSION_CODE})")
            appendLine("Телефон: ${Build.MANUFACTURER} ${Build.MODEL}, Android ${Build.VERSION.RELEASE} (API ${Build.VERSION.SDK_INT})")
            if (ids.isNotEmpty()) appendLine("ID: " + ids.joinToString(", "))
            appendLine("Сервер: ${node?.name ?: "не выбран"} (${node?.protocol ?: "-"})")
            appendLine("Состояние: ${link.phase}" + link.detail.takeIf { it.isNotBlank() }?.let { ", $it" }.orEmpty())
            if (link.error.isNotBlank()) appendLine("Ошибка: ${link.error}")
            Connection.wdttNotice.value.takeIf { it.isNotBlank() }?.let { appendLine("Переключение: $it") }
            if (link.rules.isNotBlank()) appendLine("Правила: ${link.rules}")
            appendLine("Подписок: ${state.subscriptions.size}, серверов: ${state.allNodes.size}")
            state.subscriptions.filter { it.error.isNotBlank() }.forEach { appendLine("Подписка «${it.title}»: ${it.error}") }
            appendLine()
            appendLine("Журнал WDTT:")
            append(supportJournalForReport(TunnelManager.logs.value, loggingEnabled = true))
        }
    }

    fun share(context: Context, text: String) {
        val send = Intent(Intent.ACTION_SEND).setType("text/plain")
            .putExtra(Intent.EXTRA_SUBJECT, "PanksVPN: отчёт")
            .putExtra(Intent.EXTRA_TEXT, text)
        context.startActivity(Intent.createChooser(send, "Отправить отчёт").addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
    }
}
