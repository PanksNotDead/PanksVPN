package com.panksvpn.ui

/** Warnings 3 days, 1 day and 12 hours before a date; only the nearest overdue one is shown. */
object Deadlines {
    const val HOUR = 3_600_000L
    val LEADS = listOf(72 * HOUR, 24 * HOUR, 12 * HOUR)

    data class Item(val id: String, val title: String, val at: Long)
    data class Warning(val item: Item, val lead: Long) {
        /** A new date (paid again) starts the warnings over. */
        val key: String get() = "${item.id}:${item.at}:${lead / HOUR}"
    }

    fun due(items: List<Item>, now: Long, shown: Set<String>): List<Warning> = items.mapNotNull { item ->
        if (item.at <= now) return@mapNotNull null
        LEADS.filter { item.at - it <= now }.minOrNull()?.let { Warning(item, it) }?.takeIf { it.key !in shown }
    }

    /** Keys made pointless by a shown warning: the longer ones for the same date. */
    fun covered(w: Warning): List<String> = LEADS.filter { it >= w.lead }.map { w.copy(lead = it).key }

    fun next(items: List<Item>, now: Long): Long? = items.filter { it.at > now }.flatMap { i -> LEADS.map { i.at - it } }.filter { it > now }.minOrNull()

    fun left(lead: Long): String = when { lead >= 72 * HOUR -> "3 дня"; lead >= 24 * HOUR -> "1 день"; else -> "12 часов" }
}
