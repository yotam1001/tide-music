package tide.data

/** What a YouTube or YouTube Music link leads to. Ids only, each of the shape YouTube uses; the rest of the link is dropped. */
sealed interface LinkTarget {
    /** [playlistId] is the list the song was shared from, when the link names one. */
    data class Song(val videoId: String, val playlistId: String? = null) : LinkTarget
    /** For [MusicService.playlist]. A shared album can come as one too: its id then starts with OLAK5uy_. */
    data class Playlist(val id: String) : LinkTarget
    /** For [MusicService.album]. */
    data class Album(val id: String) : LinkTarget
    /** For [MusicService.artist]. */
    data class Artist(val id: String) : LinkTarget
}

private val SITES = setOf("music.youtube.com", "www.youtube.com", "m.youtube.com", "youtube.com")
private const val SHORT = "youtu.be"
private val ADDRESS = Regex("https?://[^\\s<>\"\\\\]+", RegexOption.IGNORE_CASE)
private const val MAX_TEXT = 8_192
private const val MAX_LINKS = 8

/**
 * The first link in [text] that Tide can open, or null. [text] is a link, or a shared message with one
 * in it, and comes from other apps, so nothing in it is trusted: only known hosts, paths and ids count.
 */
fun parseLink(text: String): LinkTarget? =
    ADDRESS.findAll(text.take(MAX_TEXT)).take(MAX_LINKS).firstNotNullOfOrNull { target(it.value.trimEnd(*".,;:!?)]}'*".toCharArray())) }

private fun target(link: String): LinkTarget? {
    val rest = link.substringAfter("://").substringBefore('#')
    // A port or a user name makes this a different host, so it matches none.
    val host = rest.takeWhile { it != '/' && it != '?' }.lowercase()
    val address = rest.drop(host.length)
    val path = address.substringBefore('?').split('/').filter { it.isNotEmpty() }
    val query = address.substringAfter('?', "").split('&')
    fun value(name: String) = query.firstOrNull { it.startsWith("$name=") }?.substring(name.length + 1)
    fun song(id: String?) = videoId(id)?.let { LinkTarget.Song(it, playlistId(value("list"))) }

    if (host == SHORT) return path.singleOrNull()?.let(::song)
    if (host !in SITES) return null
    val id = path.getOrNull(1)
    return when {
        path.size == 1 -> when (path[0]) {
            "watch" -> song(value("v"))
            "playlist" -> playlistId(value("list"))?.let(LinkTarget::Playlist)
            else -> null
        }
        path.size != 2 || id == null -> null
        path[0] == "shorts" || path[0] == "live" -> song(id)
        path[0] == "channel" -> artistId(id)?.let(LinkTarget::Artist)
        path[0] == "browse" -> albumId(id)?.let(LinkTarget::Album)
            ?: artistId(id)?.let(LinkTarget::Artist)
            ?: id.takeIf { it.startsWith("VL") }?.let(::playlistId)?.let(LinkTarget::Playlist)
        else -> null
    }
}
