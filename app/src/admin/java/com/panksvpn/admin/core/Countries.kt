package com.panksvpn.admin.core

/** Countries a server can stand in; the flag goes into every connection name the clients see. */
object Countries {
    val ALL: List<Pair<String, String>> = listOf(
        "FI" to "Финляндия", "NL" to "Нидерланды", "DE" to "Германия", "PL" to "Польша", "SE" to "Швеция", "EE" to "Эстония",
        "LV" to "Латвия", "LT" to "Литва", "FR" to "Франция", "GB" to "Великобритания", "CH" to "Швейцария", "AT" to "Австрия",
        "CZ" to "Чехия", "IT" to "Италия", "ES" to "Испания", "PT" to "Португалия", "NO" to "Норвегия", "DK" to "Дания",
        "RO" to "Румыния", "BG" to "Болгария", "MD" to "Молдова", "RS" to "Сербия", "TR" to "Турция", "GE" to "Грузия",
        "AM" to "Армения", "KZ" to "Казахстан", "AE" to "ОАЭ", "IL" to "Израиль", "US" to "США", "CA" to "Канада",
        "JP" to "Япония", "SG" to "Сингапур", "HK" to "Гонконг", "RU" to "Россия",
    )

    fun flag(code: String): String {
        val c = code.trim().uppercase()
        if (c.length != 2 || !c.all { it in 'A'..'Z' }) return ""
        return String(Character.toChars(0x1F1E6 + (c[0] - 'A'))) + String(Character.toChars(0x1F1E6 + (c[1] - 'A')))
    }

    fun name(code: String): String = ALL.firstOrNull { it.first == code.uppercase() }?.second.orEmpty()

    /** What clients see for a server: its flag and the name given in the app. */
    fun label(server: Server): String = listOf(flag(server.country), server.name).filter { it.isNotBlank() }.joinToString(" ")

    /** WDTT is the way through the white lists, hence the mark. */
    fun wdttLabel(server: Server): String = label(server) + " (БС)"
}
