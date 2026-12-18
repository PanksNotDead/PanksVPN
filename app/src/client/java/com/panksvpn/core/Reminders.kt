package com.panksvpn.core

/** When to warn that a subscription runs out: 3 days, 1 day and 12 hours before. */
object Reminders {
    const val HOUR = 3_600_000L
    val LEADS = listOf(72 * HOUR, 24 * HOUR, 12 * HOUR)

    data class Reminder(val subscriptionId: String, val title: String, val expiresAt: Long, val lead: Long) {
        /** Renewing the subscription changes the date, so the warnings start over. */
        val key: String get() = "$subscriptionId:$expiresAt:${lead / HOUR}"
    }

    /**
     * Reminders to show now. Of several overdue ones only the closest to the end is shown,
     * so a phone that was off for days gets one message, not three.
     */
    fun due(subs: List<Subscription>, now: Long, shown: Set<String>): List<Reminder> = subs.mapNotNull { sub ->
        if (sub.expiresAt <= now) return@mapNotNull null
        val overdue = LEADS.filter { sub.expiresAt - it <= now }.map { Reminder(sub.id, sub.title, sub.expiresAt, it) }
        overdue.minByOrNull { it.lead }?.takeIf { it.key !in shown }
    }

    /** Keys covered by showing [shown]: the longer warnings it made pointless are marked too. */
    fun covered(shown: Reminder): List<String> =
        LEADS.filter { it >= shown.lead }.map { shown.copy(lead = it).key }

    /** The next moment a reminder becomes due, or null when nothing is ahead. */
    fun next(subs: List<Subscription>, now: Long): Long? = subs.flatMap { sub ->
        LEADS.map { sub.expiresAt - it }.filter { it > now && sub.expiresAt > now }
    }.minOrNull()

    fun text(reminder: Reminder): String {
        val hours = reminder.lead / HOUR
        val left = when { hours >= 72 -> "3 дня"; hours >= 24 -> "1 день"; else -> "12 часов" }
        return "Подписка «${reminder.title}» закончится через $left. Продлите её, чтобы VPN не отключился."
    }
}
