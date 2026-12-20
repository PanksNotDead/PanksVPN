package com.panksvpn.admin.core

import org.json.JSONObject
import java.time.LocalDate

/**
 * Traffic per day, built from counters that only grow until they start over (a reboot, a monthly reset).
 * Every reading adds what the counter grew since the previous one to the day of the reading.
 */
class TrafficHistory(private val last: MutableMap<String, Long> = HashMap(), private val days: MutableMap<String, MutableMap<String, Long>> = HashMap()) {

    fun record(day: LocalDate, key: String, value: Long) {
        if (value < 0) return
        val before = last[key]
        last[key] = value
        if (before == null) return // The first reading only sets the starting point.
        val grew = if (value >= before) value - before else value
        if (grew <= 0) return
        val today = days.getOrPut(day.toString()) { HashMap() }
        today[key] = (today[key] ?: 0) + grew
    }

    /** Bytes per day for [key], oldest first, [count] days up to and including [until]. */
    fun series(key: String, until: LocalDate, count: Int = 30): List<Pair<LocalDate, Long>> =
        (count - 1 downTo 0).map { back -> until.minusDays(back.toLong()).let { d -> d to (days[d.toString()]?.get(key) ?: 0L) } }

    /** The same, summed over every key that starts with [prefix]: a person's traffic on all servers. */
    fun seriesOf(prefix: String, until: LocalDate, count: Int = 30): List<Pair<LocalDate, Long>> =
        (count - 1 downTo 0).map { back -> until.minusDays(back.toLong()).let { d -> d to (days[d.toString()]?.filterKeys { it.startsWith(prefix) }?.values?.sum() ?: 0L) } }

    /** Keeps [keep] days and forgets counters of servers and people that are gone. */
    fun trim(until: LocalDate, keep: Int = 62, alive: Set<String>? = null) {
        val oldest = until.minusDays(keep.toLong()).toString()
        days.keys.removeAll { it < oldest }
        if (alive != null) { last.keys.retainAll(alive); days.values.forEach { it.keys.retainAll(alive) } }
    }

    fun encode(): String = JSONObject().put("last", JSONObject(last as Map<*, *>))
        .put("days", JSONObject().also { o -> days.forEach { (d, m) -> o.put(d, JSONObject(m as Map<*, *>)) } }).toString()

    companion object {
        fun server(id: String) = "s:$id"
        /** Each server counts separately: one server's monthly reset must not look like a drop of the total. */
        fun user(email: String, serverId: String) = "u:$email|$serverId"
        fun userPrefix(email: String) = "u:$email|"

        fun decode(text: String): TrafficHistory = runCatching {
            val root = JSONObject(text)
            fun longs(o: JSONObject?): MutableMap<String, Long> = HashMap<String, Long>().also { m -> o?.keys()?.forEach { k -> m[k] = o.optLong(k) } }
            val days = HashMap<String, MutableMap<String, Long>>()
            root.optJSONObject("days")?.let { o -> o.keys().forEach { d -> days[d] = longs(o.optJSONObject(d)) } }
            TrafficHistory(longs(root.optJSONObject("last")), days)
        }.getOrElse { TrafficHistory() }
    }
}
