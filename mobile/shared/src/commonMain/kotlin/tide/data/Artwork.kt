package tide.data

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement

internal const val ARTWORK_SIDE = 544

private val HOSTS = listOf("ytimg.com", "ggpht.com", "googleusercontent.com")
private val RESIZABLE = listOf("ggpht.com", "googleusercontent.com")
private val WIDTH_HEIGHT = Regex("=w(\\d{1,4})-h(\\d{1,4})(?=-|$)")
private val SQUARE = Regex("=s\\d{1,4}(?=-|$)")

private fun host(url: String): String? {
    if (!url.startsWith("https://") || url.length > 2048 || url.any { it.code <= 32 || it.code >= 127 }) return null
    val authority = url.substring(8).takeWhile { it != '/' && it != '?' && it != '#' }
    // A port or user name has no place in an artwork address.
    return authority.lowercase().takeIf { it.isNotEmpty() && ':' !in it && '@' !in it }
}

/** Generated covers of personal mixes, served publicly by YouTube Music itself. */
private const val MIX_ART = "https://music.youtube.com/image/"

private fun String.within(domains: List<String>) = domains.any { this == it || endsWith(".$it") }

/** True for the public image addresses that Tide itself finds in YouTube's answers. */
internal fun isArtwork(url: String) = host(url)?.let { it.within(HOSTS) || url.startsWith(MIX_ART) } == true

/** Asks Google's image host for about [ARTWORK_SIDE] pixels on the shorter side, keeping the shape and crop. */
internal fun resizedArtwork(url: String): String {
    if (host(url)?.within(RESIZABLE) != true) return url
    WIDTH_HEIGHT.find(url)?.let { match ->
        val width = match.groupValues[1].toInt()
        val height = match.groupValues[2].toInt()
        if (width == 0 || height == 0) return url
        val short = minOf(width, height)
        return url.replaceRange(match.range, "=w${width * ARTWORK_SIDE / short}-h${height * ARTWORK_SIDE / short}")
    }
    return SQUARE.replace(url, "=s$ARTWORK_SIDE")
}

/** The best public image in a list of `{url, width, height}`; unknown hosts are ignored. */
internal fun bestArtwork(thumbnails: JsonElement?): String? {
    val best = thumbnails.items.take(32).mapNotNull { item ->
        val url = item["url"].string?.let { if (it.startsWith("//")) "https:$it" else it } ?: return@mapNotNull null
        if (!isArtwork(url)) return@mapNotNull null
        url to (item["width"].long ?: 0)
    }.maxByOrNull { it.second } ?: return null
    return resizedArtwork(best.first)
}

/** Artwork of any renderer, whichever of the known thumbnail wrappers it uses. */
internal fun artwork(renderer: JsonElement?): String? {
    for (key in listOf("thumbnailRenderer", "thumbnail", "foregroundThumbnail")) {
        val holder = renderer[key] ?: continue
        val list = holder["thumbnails"] as? JsonArray ?: holder.first("thumbnails")
        bestArtwork(list)?.let { return it }
    }
    return null
}
