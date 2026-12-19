package com.panksvpn.core

/** A flag for each server, so the country is clear at a glance. */
object Flags {
    private val NAMES: Map<String, String> = mapOf(
        "FI" to "finland|финлянд", "NL" to "netherlands|holland|нидерланд|голланд", "DE" to "germany|герман", "PL" to "poland|польш",
        "SE" to "sweden|швеци", "EE" to "estonia|эстони", "LV" to "latvia|латви", "LT" to "lithuania|литв", "FR" to "france|франци",
        "GB" to "united kingdom|britain|england|london|великобритан|англи|лондон", "CH" to "switzerland|швейцар", "AT" to "austria|австри",
        "CZ" to "czech|чехи", "IT" to "italy|итали", "ES" to "spain|испани", "PT" to "portugal|португал", "NO" to "norway|норвеги",
        "DK" to "denmark|дания|дании", "RO" to "romania|румыни", "BG" to "bulgaria|болгари", "MD" to "moldova|молдов", "RS" to "serbia|серби",
        "TR" to "turkey|türkiye|турци", "GE" to "georgia|грузи", "AM" to "armenia|армени", "KZ" to "kazakhstan|казахстан",
        "AE" to "emirates|uae|dubai|оаэ|эмират|дубай", "IL" to "israel|израил", "US" to "usa|united states|america|сша|америк",
        "CA" to "canada|канад", "JP" to "japan|япони", "SG" to "singapore|сингапур", "HK" to "hong kong|гонконг", "RU" to "russia|росси|москв",
        "UA" to "ukraine|украин", "BY" to "belarus|беларус", "HU" to "hungary|венгри", "SK" to "slovakia|словаки", "IS" to "iceland|исланди",
        "IE" to "ireland|ирланди", "BE" to "belgium|бельги", "LU" to "luxembourg|люксембург", "CY" to "cyprus|кипр|кипре", "GR" to "greece|греци",
        "IN" to "india|индия|индии", "KR" to "korea|корея|кореи", "BR" to "brazil|бразил", "AU" to "australia|австрали", "AZ" to "azerbaijan|азербайджан",
        "UZ" to "uzbekistan|узбекистан", "KG" to "kyrgyzstan|киргиз", "VN" to "vietnam|вьетнам", "TH" to "thailand|таиланд",
    )

    fun of(code: String): String {
        val c = code.uppercase()
        return String(Character.toChars(0x1F1E6 + (c[0] - 'A'))) + String(Character.toChars(0x1F1E6 + (c[1] - 'A')))
    }

    private fun isIndicator(cp: Int) = cp in 0x1F1E6..0x1F1FF

    /** The flag of a server and its name without it; the flag is guessed from the name when the server sends none. */
    fun split(name: String): Pair<String?, String> {
        val cps = name.codePoints().toArray()
        for (i in 0 until cps.size - 1) if (isIndicator(cps[i]) && isIndicator(cps[i + 1])) {
            val flag = String(cps, i, 2)
            val rest = (String(cps, 0, i) + String(cps, i + 2, cps.size - i - 2)).trim().trim('|', '-', '·').trim()
            return flag to rest.ifBlank { name.trim() }
        }
        val lower = name.lowercase()
        val tokens = lower.split(Regex("[^\\p{L}]+")).filter { it.isNotEmpty() }
        // Words must start with the stem, so "скорее" is not Korea and "задание" is not Denmark.
        fun hit(stem: String) = if (' ' in stem) lower.contains(stem) else tokens.any { it.startsWith(stem) && (stem.length >= 4 || it == stem) }
        val code = NAMES.entries.firstOrNull { (_, words) -> words.split('|').any(::hit) }?.key
        return code?.let { of(it) } to name.trim()
    }
}
