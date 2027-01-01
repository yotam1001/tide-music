package tide.data

import kotlin.time.Clock

internal const val SIGNING_COOKIE = "__Secure-3PAPISID"

private val NAME = Regex("[A-Za-z0-9_-]{1,128}")
private val ACCOUNT_COOKIES = setOf("SID", "HSID", "SSID", "APISID", "SAPISID", "SIDCC", "LOGIN_INFO")
private const val MAX_COOKIE_HEADER = 32_768

private fun identifiesAccount(name: String) = name.startsWith("__Secure-") || name in ACCOUNT_COOKIES

private fun safeValue(value: String) =
    value.length in 1..4096 && ';' !in value && value.all { it.code in 32..126 }

/** Reads a Cookie header. Null when it is unusable or names two different accounts. */
internal fun parseCookieHeader(header: String): Map<String, String>? {
    if (header.length > MAX_COOKIE_HEADER) return null
    val cookies = LinkedHashMap<String, String>()
    for (part in header.split(';')) {
        val name = part.substringBefore('=').trim()
        val value = part.substringAfter('=', "").trim()
        if (!NAME.matches(name) || !safeValue(value)) continue
        val known = cookies[name]
        if (known == null) cookies[name] = value
        else if (known != value && identifiesAccount(name)) return null
    }
    return cookies
}

internal fun cookieHeader(cookies: Map<String, String>) = cookies.entries.joinToString("; ") { "${it.key}=${it.value}" }

/** iOS joins repeated Set-Cookie headers with commas; the comma inside an Expires date is not a boundary. */
private val JOINED = Regex(",(?=\\s*[A-Za-z0-9_-]{1,128}=)")

private val COOKIE_DATE = Regex("(\\d{1,2})[ -]([A-Za-z]{3})[ -](\\d{2,4})\\s+(\\d{1,2}):(\\d{2}):(\\d{2})")
private val MONTHS = listOf("jan", "feb", "mar", "apr", "may", "jun", "jul", "aug", "sep", "oct", "nov", "dec")

/** Seconds since 1970, or null for an unreadable date. */
internal fun cookieDate(value: String): Long? {
    val (day, month, year, hour, minute, second) = COOKIE_DATE.find(value)?.destructured ?: return null
    val m = MONTHS.indexOf(month.lowercase()) + 1
    if (m == 0) return null
    val y = year.toInt().let { if (it < 70) it + 2000 else if (it < 100) it + 1900 else it }
    // Days from civil date (Gregorian), counting years from March.
    val shifted = if (m <= 2) y - 1 else y
    val era = shifted.floorDiv(400)
    val yearOfEra = shifted - era * 400
    val dayOfYear = (153 * (m + (if (m > 2) -3 else 9)) + 2) / 5 + day.toInt() - 1
    val dayOfEra = yearOfEra * 365 + yearOfEra / 4 - yearOfEra / 100 + dayOfYear
    val days = era * 146_097L + dayOfEra - 719_468
    return days * 86_400 + hour.toInt() * 3600 + minute.toInt() * 60 + second.toInt()
}

/**
 * The cookies after applying a youtube.com reply's Set-Cookie headers, or null when nothing usable changed.
 * Only cookies a browser would send to music.youtube.com count, and a reply may never remove the signing cookie.
 */
internal fun mergeCookies(
    current: Map<String, String>,
    setCookies: List<String>,
    now: Long = Clock.System.now().epochSeconds,
): Map<String, String>? {
    val merged = LinkedHashMap(current)
    val received = HashMap<String, String>()
    for (line in setCookies.flatMap { it.split(JOINED) }) {
        val parts = line.split(';')
        val name = parts[0].substringBefore('=').trim()
        val value = parts[0].substringAfter('=', "").trim()
        if (!NAME.matches(name)) continue
        val attributes = parts.drop(1).associate {
            it.substringBefore('=').trim().lowercase() to it.substringAfter('=', "").trim()
        }
        val domain = attributes["domain"]?.removePrefix(".")?.lowercase()
        if (!domain.isNullOrEmpty() && domain != "youtube.com" && domain != "music.youtube.com") continue
        val path = attributes["path"]
        if (!path.isNullOrEmpty() && path != "/") continue
        val maxAge = attributes["max-age"]?.toLongOrNull()
        val expires = attributes["expires"]?.let(::cookieDate)
        if (if (maxAge != null) maxAge <= 0 else expires != null && expires <= now) {
            merged.remove(name)
        } else if (safeValue(value)) {
            // A reply naming two accounts must not replace the known session.
            if (identifiesAccount(name) && received.put(name, value).let { it != null && it != value }) return null
            merged[name] = value
        }
    }
    if (merged == current || merged[SIGNING_COOKIE] == null) return null
    return merged.takeIf { cookieHeader(it).length <= MAX_COOKIE_HEADER }
}
