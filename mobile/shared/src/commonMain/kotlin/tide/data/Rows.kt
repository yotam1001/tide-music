package tide.data

import kotlinx.serialization.json.JsonElement
import tide.model.*

/** What a list row or tile turned out to be. */
internal class Entry(
    val kind: CardKind,
    val id: String,
    val title: String,
    val facts: Facts,
    val artworkUrl: String?,
    val explicit: Boolean,
    val setVideoId: String? = null,
    val videoType: String? = null,
    /** A listener's own channel rather than an artist. */
    val profile: Boolean = false,
) {
    val isVideo get() = kind == CardKind.Song && videoType != null && videoType != TYPE_SONG

    fun card() = Card(
        kind, id, title,
        subtitle = when (kind) {
            CardKind.Song -> facts.artistText
            CardKind.Album -> facts.artistText.ifEmpty { listOfNotNull(facts.type, facts.year).joinToString(" • ") }
            CardKind.Playlist, CardKind.Artist -> facts.plainText
        },
        artworkUrl, facts.artists, facts.duration.takeIf { kind == CardKind.Song }, explicit,
    )

    fun track(): Track? = if (kind != CardKind.Song) null else Track(
        videoId = id, title = title, artist = facts.artistText, artists = facts.artists,
        album = facts.album.orEmpty(), albumId = facts.albumId, durationSeconds = facts.duration,
        artworkUrl = artworkUrl, explicit = explicit, setVideoId = setVideoId,
    )
}

internal const val TYPE_SONG = "MUSIC_VIDEO_TYPE_ATV"
internal const val TYPE_EPISODE = "MUSIC_VIDEO_TYPE_PODCAST_EPISODE"

private val DURATION = Regex("(?:\\d{1,3}:)?\\d{1,3}:[0-5]\\d")
private val YEAR = Regex("\\d{4}")
private val COUNT = Regex("(?:No|[\\d.,]+\\s?[KMB]?) (?:views?|plays?|likes?|subscribers?|songs?|tracks?|episodes?|monthly (?:audience|listeners)|watching)", RegexOption.IGNORE_CASE)
// Requests always ask for English, so these labels are fixed.
private val TYPE_LABELS = setOf("Song", "Video", "Album", "Single", "EP", "Audiobook", "Artist", "Playlist", "Episode", "Podcast", "Profile", "Station", "Channel")
private val RELEASE_LABELS = setOf("Album", "Single", "EP")
private val SEPARATORS = setOf("•", "·", ",", "&", "and", "x", "")

internal fun durationSeconds(text: String?): Int? {
    val value = text?.trim()?.takeIf(DURATION::matches) ?: return null
    return value.split(':').fold(0) { total, part -> total * 60 + part.toInt() }.takeIf { it > 0 }
}

/** What the small print beside a title says, read by link targets first and by wording second. */
internal class Facts(
    val artists: List<ArtistRef>, val artistText: String, val album: String?, val albumId: String?,
    val duration: Int?, val year: String?, val type: String?,
    /** All of it without the leading "Playlist" or "Artist" label. */
    val plainText: String,
)

/** [columns] holds the text runs of each column after the title. */
internal fun readFacts(columns: List<List<JsonElement>>, duration: Int? = null): Facts {
    val names = mutableListOf<String>()
    val artists = mutableListOf<ArtistRef>()
    var album: String? = null
    var albumId: String? = null
    var seconds = duration
    var year: String? = null
    var type: String? = null
    val plain = mutableListOf<String>()
    var artistGroup = false

    columns.forEachIndexed { column, runs ->
        val groups = mutableListOf(mutableListOf<JsonElement>())
        for (run in runs) if (run["text"].string?.trim() == "•") groups.add(mutableListOf()) else groups.last().add(run)
        groups.forEachIndexed { position, group ->
            val text = clean(group.joinToString("") { it["text"].string.orEmpty() })
            if (text.isEmpty()) return@forEachIndexed
            val leadsWithLabel = column == 0 && position == 0 && text in TYPE_LABELS &&
                (groups.size > 1 || text in RELEASE_LABELS) && group.none { browseId(it) != null }
            if (leadsWithLabel) { type = text; return@forEachIndexed }
            plain += text
            val albumRun = group.firstOrNull { albumId(browseId(it)) != null || pageType(it) in ALBUM_PAGES || browseId(it)?.contains("release_detail") == true }
            when {
                albumRun != null -> { album = clean(albumRun["text"].string.orEmpty()); albumId = albumId(browseId(albumRun)) }
                group.any { browseId(it) != null } -> {
                    artistGroup = true
                    group.forEachIndexed { index, run ->
                        val name = clean(run["text"].string.orEmpty())
                        if (browseId(run) == null && (index % 2 == 1 || name.lowercase() in SEPARATORS)) return@forEachIndexed
                        if (name.isEmpty()) return@forEachIndexed
                        names += name
                        artistId(browseId(run))?.let { id -> if (artists.none { it.id == id }) artists += ArtistRef(id, name) }
                    }
                }
                DURATION.matches(text) -> seconds = seconds ?: durationSeconds(text)
                YEAR.matches(text) -> year = text
                COUNT.matches(text) -> Unit
                // Unlinked text: the artist if none is known yet, then the album of a list row.
                !artistGroup && names.isEmpty() -> names += group.map { clean(it["text"].string.orEmpty()) }.filter { it.lowercase() !in SEPARATORS }
                album == null && column > 0 -> album = text
            }
        }
    }
    return Facts(
        artists.take(5), clean(names.distinct().joinToString(", ")), album, albumId, seconds, year, type,
        clean(plain.joinToString(" • ")),
    )
}

private val ALBUM_PAGES = setOf("MUSIC_PAGE_TYPE_ALBUM", "MUSIC_PAGE_TYPE_AUDIOBOOK")

private fun browseEndpoint(holder: JsonElement?) = holder["navigationEndpoint"]["browseEndpoint"]
internal fun browseId(holder: JsonElement?): String? = browseEndpoint(holder)["browseId"].string
internal fun pageType(holder: JsonElement?): String? =
    browseEndpoint(holder).path("browseEndpointContextSupportedConfigs", "browseEndpointContextMusicConfig", "pageType").string

internal fun videoType(watch: JsonElement?): String? =
    watch.path("watchEndpointMusicSupportedConfigs", "watchEndpointMusicConfig", "musicVideoType").string

/** The kind and id behind a browse address, or null for podcasts and anything unknown. */
internal fun browseTarget(browseId: String?): Pair<CardKind, String>? = when {
    browseId == null -> null
    browseId.startsWith("UC") || browseId.startsWith("MPLAUC") -> artistId(browseId)?.let { CardKind.Artist to it }
    browseId.startsWith("MPRE") -> albumId(browseId)?.let { CardKind.Album to it }
    browseId.startsWith("VL") || browseId.startsWith("RD") -> playlistId(browseId)?.let { CardKind.Playlist to it }
    else -> null
}

internal fun isExplicit(renderer: JsonElement?): Boolean =
    (renderer["badges"].items + renderer["subtitleBadges"].items).any {
        val badge = it["musicInlineBadgeRenderer"]
        badge["icon"]["iconType"].string == "MUSIC_EXPLICIT_BADGE" ||
            badge.path("accessibilityData", "accessibilityData", "label").string == "Explicit"
    }

private fun playEndpoint(renderer: JsonElement?, overlay: String) =
    renderer.path(overlay, "musicItemThumbnailOverlayRenderer", "content", "musicPlayButtonRenderer", "playNavigationEndpoint")

/** musicResponsiveListItemRenderer: a row in search, playlists, albums, charts and the library. */
internal fun listEntry(row: JsonElement?): Entry? {
    if (row == null || row["musicItemRendererDisplayPolicy"].string == "MUSIC_ITEM_RENDERER_DISPLAY_POLICY_GREY_OUT") return null
    val columns = row["flexColumns"].items.map { it["musicResponsiveListItemFlexColumnRenderer"]["text"]["runs"].items }
    val titleRun = columns.firstOrNull()?.firstOrNull() ?: return null
    val title = clean(columns.first().joinToString("") { it["text"].string.orEmpty() })
    if (title.isEmpty() || title == "Song deleted") return null
    val artwork = artwork(row)
    val explicit = isExplicit(row)

    if (browseId(row) != null) {
        val (kind, id) = browseTarget(browseId(row)) ?: return null
        return Entry(kind, id, title, readFacts(columns.drop(1)), artwork, explicit, profile = pageType(row) == "MUSIC_PAGE_TYPE_USER_CHANNEL")
    }

    val edit = row["menu"]["menuRenderer"]["items"].items.firstNotNullOfOrNull {
        it["menuServiceItemRenderer"]["serviceEndpoint"]["playlistEditEndpoint"]["actions"].at(0)
            ?.takeIf { action -> action["setVideoId"] != null }
    }
    val play = playEndpoint(row, "overlay")["watchEndpoint"]
    val linked = titleRun["navigationEndpoint"]["watchEndpoint"]
    val id = videoId(play["videoId"].string) ?: videoId(linked["videoId"].string)
        ?: videoId(row["playlistItemData"]["videoId"].string) ?: videoId(edit["removedVideoId"].string) ?: return null
    val type = videoType(play) ?: videoType(linked)
    if (type == TYPE_EPISODE) return null
    val fixed = row["fixedColumns"].at(0)["musicResponsiveListItemFixedColumnRenderer"]["text"].text
    return Entry(
        CardKind.Song, id, title, readFacts(columns.drop(1), durationSeconds(fixed)), artwork, explicit,
        setVideoId = entryId(edit["setVideoId"].string), videoType = type,
    )
}

/** musicTwoRowItemRenderer: a tile on Home, Explore, artist pages and library grids. */
internal fun tileEntry(tile: JsonElement?): Entry? {
    if (tile == null) return null
    val title = tile["title"].text ?: return null
    val facts = readFacts(listOf(tile["subtitle"]["runs"].items))
    val artwork = artwork(tile)
    val explicit = isExplicit(tile)
    val titleRun = tile["title"]["runs"].at(0)
    val browse = browseId(titleRun) ?: browseId(tile)
    if (browse != null) {
        val (kind, id) = browseTarget(browse) ?: return null
        return Entry(kind, id, title, facts, artwork, explicit)
    }
    val endpoint = tile["navigationEndpoint"]
    val watch = endpoint["watchEndpoint"]
    val type = videoType(watch)
    if (type == TYPE_EPISODE) return null
    videoId(watch["videoId"].string)?.let { return Entry(CardKind.Song, it, title, facts, artwork, explicit, videoType = type) }
    val list = playlistId(endpoint["watchPlaylistEndpoint"]["playlistId"].string ?: watch["playlistId"].string) ?: return null
    return Entry(CardKind.Playlist, list, title, facts, artwork, explicit)
}

/** Any item of a shelf, or null for a renderer this app doesn't show. */
internal fun entry(item: JsonElement?): Entry? =
    item["musicTwoRowItemRenderer"]?.let(::tileEntry) ?: item["musicResponsiveListItemRenderer"]?.let(::listEntry)

internal fun entries(items: JsonElement?): List<Entry> = items.items.mapNotNull(::entry)

internal fun List<Entry>.cards(): List<Card> = map { it.card() }.distinctBy { it.kind to it.id }

/** One song of the Up next queue. */
internal class QueueItem(val track: Track, val like: String?, val videoType: String?, val counterpart: QueueItem? = null)

internal fun queueItems(contents: JsonElement?): List<QueueItem> = contents.items.mapNotNull { item ->
    val wrapper = item["playlistPanelVideoWrapperRenderer"]
    val primary = (wrapper["primaryRenderer"] ?: item)["playlistPanelVideoRenderer"]
    val other = wrapper["counterpart"].at(0)["counterpartRenderer"]["playlistPanelVideoRenderer"]
    queueItem(primary, queueItem(other, null))
}

private fun queueItem(video: JsonElement?, counterpart: QueueItem?): QueueItem? {
    if (video == null || video["unplayableText"] != null) return null
    val id = videoId(video["videoId"].string) ?: return null
    val title = video["title"].text ?: return null
    val byline = (video["longBylineText"] ?: video["shortBylineText"])["runs"].items
    val facts = readFacts(listOf(byline), durationSeconds(video["lengthText"].text))
    val track = Entry(CardKind.Song, id, title, facts, artwork(video), isExplicit(video)).track() ?: return null
    return QueueItem(track, likeStatus(video["menu"]), videoType(video["navigationEndpoint"]["watchEndpoint"]), counterpart)
}

/** LIKE, DISLIKE or INDIFFERENT, or null when the menu doesn't say (signed out). */
internal fun likeStatus(menu: JsonElement?): String? {
    menu.first("likeButtonRenderer")["likeStatus"].string?.let { return it }
    var status: String? = null
    for (toggle in menu.all("toggleMenuServiceItemRenderer")) {
        // The default action is the opposite of the current state, unless the item is marked as toggled.
        val offered = toggle["defaultServiceEndpoint"]["likeEndpoint"]["status"].string ?: continue
        val toggled = toggle["isToggled"].flag == true
        when (offered) {
            "LIKE" -> if (toggled) return "LIKE" else status = status ?: "INDIFFERENT"
            "DISLIKE" -> if (toggled) return "DISLIKE" else status = status ?: "INDIFFERENT"
            "INDIFFERENT" -> return if (toggled) "INDIFFERENT" else "LIKE"
        }
    }
    return status
}
