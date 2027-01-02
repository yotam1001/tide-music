package tide.data

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import tide.model.*

/** How to ask for the next part: YouTube Music uses two styles side by side. */
internal class Next(val token: String, val inBody: Boolean)

/** The token in an older `continuations` list, or in a trailing continuationItemRenderer. */
internal fun nextOf(container: JsonElement?, items: JsonElement? = container["contents"] ?: container["items"]): Next? {
    val older = container["continuations"].at(0)
    (older["nextContinuationData"] ?: older["nextRadioContinuationData"])["continuation"].string
        ?.let(::continuationToken)?.let { return Next(it, inBody = false) }
    val last = items.items.lastOrNull()["continuationItemRenderer"]["continuationEndpoint"] ?: return null
    val token = last["continuationCommand"]["token"].string
        ?: last["commandExecutorCommand"]["commands"].items.firstNotNullOfOrNull {
            it["continuationCommand"]?.takeIf { c -> c["request"].string == "CONTINUATION_REQUEST_TYPE_BROWSE" }?.get("token").string
        }
    return continuationToken(token)?.let { Next(it, inBody = true) }
}

/** The list inside a continuation reply: its items and the container holding the next token. */
internal class More(val items: JsonElement?, val next: Next?)

internal fun moreOf(reply: JsonElement?): More {
    val older = (reply["continuationContents"] as? JsonObject)?.values?.firstOrNull()
    if (older != null) return More(older["contents"] ?: older["items"], nextOf(older))
    val newer = reply["onResponseReceivedActions"].items.firstNotNullOfOrNull {
        (it["appendContinuationItemsAction"] ?: it["reloadContinuationItemsCommand"])?.get("continuationItems")
    }
    return More(newer, nextOf(null, newer))
}

/** The section list of a page in either the one- or two-column layout. */
internal fun sectionList(reply: JsonElement?): JsonElement? {
    val contents = reply["contents"]
    val columns = contents["singleColumnBrowseResultsRenderer"] ?: contents["twoColumnBrowseResultsRenderer"]
        ?: contents["tabbedSearchResultsRenderer"]
    val tabs = columns["tabs"].items.map { it["tabRenderer"] }
    return (tabs.filter { it["selected"].flag == true } + tabs)
        .firstNotNullOfOrNull { it["content"]["sectionListRenderer"] }
        ?: contents["sectionListRenderer"]
}

internal class Section(val title: String, val items: JsonElement?, val browseId: String?, val renderer: JsonElement)

private val SHELF_RENDERERS = listOf(
    "musicCarouselShelfRenderer", "musicImmersiveCarouselShelfRenderer", "musicShelfRenderer",
    "musicPlaylistShelfRenderer", "gridRenderer",
)

/** Every list on a page that has a shape this app knows; other sections are passed over. */
internal fun sections(contents: JsonElement?): List<Section> = contents.items.flatMap { section ->
    section["itemSectionRenderer"]?.let {
        // It wraps either whole shelves or, in search results, single rows.
        return@flatMap sections(it["contents"]).ifEmpty { listOf(Section("", it["contents"], null, it)) }
    }
    val renderer = SHELF_RENDERERS.firstNotNullOfOrNull { section[it] } ?: return@flatMap emptyList()
    val header = (renderer["header"] as? JsonObject)?.values?.firstOrNull { it is JsonObject }
    val title = header["title"] ?: renderer["title"]
    listOf(
        Section(
            title = title.text ?: header["strapline"].text.orEmpty(),
            items = renderer["contents"] ?: renderer["items"],
            browseId = browseId(title["runs"].at(0)) ?: renderer["bottomEndpoint"]["browseEndpoint"]["browseId"].string,
            renderer = renderer,
        ),
    )
}

internal fun shelves(contents: JsonElement?): List<Shelf> = sections(contents).mapNotNull { section ->
    entries(section.items).cards().takeIf { it.isNotEmpty() }?.let { Shelf(section.title, it) }
}

internal fun categories(contents: JsonElement?): List<MoodCategory> = sections(contents).flatMap { section ->
    section.items.items.mapNotNull { item ->
        val button = item["musicNavigationButtonRenderer"] ?: return@mapNotNull null
        val target = button["clickCommand"]["browseEndpoint"]
        if (target["browseId"].string != "FEmusic_moods_and_genres_category") return@mapNotNull null
        MoodCategory(button["buttonText"].text ?: return@mapNotNull null, section.title, browseParams(target["params"].string) ?: return@mapNotNull null)
    }
}.distinctBy { it.params }

/** The heading of an album or playlist, in any of its four known places. */
internal class Heading(val renderer: JsonElement, val owned: Boolean) {
    val title = renderer["title"].text.orEmpty()
    val artworkUrl = artwork(renderer)
    val explicit = isExplicit(renderer)

    val description: String = cleanLines(
        (renderer["description"].path("musicDescriptionShelfRenderer", "description") ?: renderer["description"])["runs"].items
            .joinToString("") { it["text"].string.orEmpty() },
    )

    val facts = readFacts(listOf(renderer["subtitle"]["runs"].items))

    /** Artist line of the current layout. */
    val strapline = readFacts(listOf(renderer["straplineTextOne"]["runs"].items))

    private val facepile = renderer["facepile"]["avatarStackViewModel"]
    val author: String = facepile["text"]["content"].string?.let(::clean) ?: strapline.artistText.ifEmpty { facts.artistText }

    /** "150 songs", without views or length. */
    val count: String? = renderer["secondSubtitle"]["runs"].items.mapNotNull { it["text"].string?.let(::clean) }
        .firstOrNull { COUNT_OF_SONGS.matches(it) }

    private val buttons = renderer["buttons"].items + renderer["menu"]["menuRenderer"]["topLevelButtons"].items

    val playlistId: String? = buttons.firstNotNullOfOrNull { button ->
        val play = button["musicPlayButtonRenderer"]["playNavigationEndpoint"] ?: button["buttonRenderer"]["navigationEndpoint"]
        playlistId(play["watchPlaylistEndpoint"]["playlistId"].string ?: play["watchEndpoint"]["playlistId"].string)
    }

    /** Null when signed out: the save button then only offers the sign-in page. */
    val saved: Boolean? = buttons.firstNotNullOfOrNull { button ->
        val toggle = button["toggleButtonRenderer"] ?: button["buttonRenderer"]
        val offered = toggle["defaultServiceEndpoint"]["likeEndpoint"]["status"].string ?: return@firstNotNullOfOrNull null
        (offered == "INDIFFERENT") != (toggle["isToggled"].flag == true)
    }
}

private val COUNT_OF_SONGS = Regex("[\\d.,]+\\+? (?:songs?|tracks?|videos?|episodes?)")

internal fun heading(reply: JsonElement?): Heading? {
    val places = sequence {
        yield(reply["header"])
        for (section in sectionList(reply)["contents"].items) yield(section)
    }
    for (place in places) {
        val editable = place["musicEditablePlaylistDetailHeaderRenderer"]
        val holder = editable["header"] ?: place
        val renderer = holder["musicResponsiveHeaderRenderer"] ?: holder["musicDetailHeaderRenderer"] ?: continue
        return Heading(renderer, owned = editable != null)
    }
    return null
}

/** The song list of an album or playlist: beside the heading in two columns, under it in one. */
internal fun songList(reply: JsonElement?): Section? {
    val beside = reply["contents"]["twoColumnBrowseResultsRenderer"]["secondaryContents"]["sectionListRenderer"]
    return sequenceOf(beside, sectionList(reply)).firstNotNullOfOrNull { list ->
        sections(list["contents"]).firstOrNull { section ->
            section.items.items.any { it["musicResponsiveListItemRenderer"] != null }
        }
    }
}

internal fun tracks(items: JsonElement?): List<Track> = entries(items).mapNotNull { it.track() }

internal fun parseAlbum(id: String, reply: JsonElement?): AlbumPage? {
    val heading = heading(reply) ?: return null
    if (heading.title.isEmpty()) return null
    val credit = heading.strapline.takeIf { it.artistText.isNotEmpty() } ?: heading.facts
    val card = Card(
        CardKind.Album, id, heading.title,
        subtitle = listOf(credit.artistText, heading.facts.year.orEmpty()).filter { it.isNotEmpty() }.joinToString(" • "),
        artworkUrl = heading.artworkUrl, artists = credit.artists, explicit = heading.explicit,
    )
    val tracks = tracks(songList(reply)?.items).map {
        it.copy(
            artist = it.artist.ifEmpty { credit.artistText },
            artists = if (it.artist.isEmpty()) credit.artists else it.artists,
            album = heading.title, albumId = id, artworkUrl = it.artworkUrl ?: heading.artworkUrl, setVideoId = null,
        )
    }
    return AlbumPage(card, heading.facts.year.orEmpty(), tracks, heading.saved, heading.playlistId)
}

internal class PlaylistParts(val page: PlaylistPage, val next: Next?)

internal fun parsePlaylist(id: String, reply: JsonElement?): PlaylistParts? {
    val heading = heading(reply)
    val list = songList(reply)
    val tracks = tracks(list?.items)
    if (heading == null && list == null) return null
    // An album's audio playlist can arrive without a heading.
    val title = heading?.title?.takeIf { it.isNotEmpty() } ?: tracks.firstOrNull()?.album.orEmpty().ifEmpty { "Playlist" }
    val card = Card(
        CardKind.Playlist, id, title,
        subtitle = listOfNotNull(heading?.author?.takeIf { it.isNotEmpty() }, heading?.count).joinToString(" • "),
        artworkUrl = heading?.artworkUrl ?: tracks.firstOrNull()?.artworkUrl,
    )
    val owned = heading?.owned == true
    val page = PlaylistPage(card, heading?.description.orEmpty(), owned, heading?.saved.takeIf { !owned }, Page(tracks))
    return PlaylistParts(page, list?.let { nextOf(it.renderer) })
}

internal class ArtistParts(val page: ArtistPage, val channelId: String?)

internal fun parseArtist(id: String, reply: JsonElement?, signedIn: Boolean): ArtistParts? {
    val header = (reply["header"] as? JsonObject)?.values?.firstOrNull { it is JsonObject && it["title"] != null }
        ?: heading(reply)?.renderer ?: return null
    val name = header["title"].text ?: return null
    val contents = sectionList(reply)["contents"]
    val about = contents.items.firstNotNullOfOrNull { it["musicDescriptionShelfRenderer"] }
    val description = (header["description"] ?: about["description"])["runs"].items.joinToString("") { it["text"].string.orEmpty() }
    val subscribe = header["subscriptionButton"]["subscribeButtonRenderer"]
    val card = Card(
        CardKind.Artist, id, name,
        subtitle = header["monthlyListenerCount"].text
            ?: subscribe["subscriberCountText"].text?.let { if (it.last().isLetter() && ' ' in it) it else "$it subscribers" }.orEmpty(),
        artworkUrl = artwork(header),
    )
    val sections = sections(contents)
    val songs = sections.firstOrNull { section -> section.renderer["contents"].items.any { it["musicResponsiveListItemRenderer"] != null } }
    val top = tracks(songs?.items).map {
        if (it.artist.isEmpty()) it.copy(artist = name, artists = listOf(ArtistRef(id, name))) else it
    }
    val page = ArtistPage(
        card, cleanLines(description),
        subscribed = subscribe["subscribed"].flag.takeIf { signedIn },
        topSongs = top,
        songsPlaylistId = songs?.browseId?.takeIf { it.startsWith("VL") }?.let(::playlistId),
        shelves = sections.filter { it !== songs }.mapNotNull { section ->
            entries(section.items).cards().takeIf { it.isNotEmpty() }?.let { Shelf(section.title, it) }
        },
    )
    return ArtistParts(page, subscribe["channelId"].string?.let(::artistId))
}

private val GROUPS = mapOf(
    SearchFilter.Songs to "Songs", SearchFilter.Videos to "Videos", SearchFilter.Albums to "Albums",
    SearchFilter.Artists to "Artists", SearchFilter.Playlists to "Playlists",
)

internal fun searchTitle(filter: SearchFilter) = GROUPS[filter] ?: "Results"

private fun groupOf(entry: Entry) = when (entry.kind) {
    CardKind.Song -> if (entry.isVideo) SearchFilter.Videos else SearchFilter.Songs
    CardKind.Album -> SearchFilter.Albums
    CardKind.Artist -> SearchFilter.Artists
    CardKind.Playlist -> SearchFilter.Playlists
}

private fun fits(entry: Entry, filter: SearchFilter) = when (filter) {
    SearchFilter.All -> true
    // Songs without a stated type exist, so the kind decides and the server's filter is trusted for the rest.
    SearchFilter.Songs, SearchFilter.Videos -> entry.kind == CardKind.Song
    else -> groupOf(entry) == filter
}

/** Keeps YouTube Music's ranking: the top result, then a shelf per kind in the order each kind first appears. */
internal fun parseSearch(contents: JsonElement?): List<Shelf> {
    val order = LinkedHashMap<String, MutableList<Card>>()
    val seen = HashSet<Pair<CardKind, String>>()
    fun add(title: String, entry: Entry?) {
        if (entry == null || entry.profile || entry.facts.type == "Profile") return
        val card = entry.card()
        if (seen.add(card.kind to card.id)) order.getOrPut(title) { mutableListOf() } += card
    }
    for (section in contents.items) {
        val top = section["musicCardShelfRenderer"]
        if (top != null) {
            add("Top result", topResult(top))
            // Rows after a heading such as "More from YouTube" no longer describe the top result.
            val rows = top["contents"].items
            val related = rows.takeWhile { it["messageRenderer"] == null }
            related.forEach { add("Top result", entry(it)) }
            rows.drop(related.size).forEach { row -> entry(row)?.let { add(searchTitle(groupOf(it)), it) } }
            continue
        }
        for (shelf in sections(JsonArray(listOf(section)))) {
            for (entry in entries(shelf.items)) add(shelf.title.ifEmpty { searchTitle(groupOf(entry)) }, entry)
        }
    }
    return order.map { (title, cards) -> Shelf(title, cards) }
}

/** musicCardShelfRenderer: the large card above the results. */
private fun topResult(card: JsonElement): Entry? {
    val title = card["title"].text ?: return null
    val facts = readFacts(listOf(card["subtitle"]["runs"].items))
    val artwork = artwork(card)
    val tap = card["onTap"]
    val run = card["title"]["runs"].at(0)
    val target = browseTarget(tap["browseEndpoint"]["browseId"].string ?: browseId(run))
    if (target != null) return Entry(target.first, target.second, title, facts, artwork, isExplicit(card))
    val watch = tap["watchEndpoint"] ?: run["navigationEndpoint"]["watchEndpoint"]
    val type = videoType(watch)
    val id = videoId(watch["videoId"].string)
    if (type == TYPE_EPISODE) return null
    if (id != null) return Entry(CardKind.Song, id, title, facts, artwork, isExplicit(card), videoType = type)
    val list = playlistId((tap["watchPlaylistEndpoint"] ?: card.first("watchPlaylistEndpoint"))["playlistId"].string) ?: return null
    return Entry(CardKind.Playlist, list, title, facts, artwork, explicit = false)
}

/** One filtered list. YouTube Music may pad it with a shelf of another kind, which is left out. */
internal fun parseFilteredSearch(contents: JsonElement?, filter: SearchFilter): Pair<List<Card>, Next?> {
    var next: Next? = null
    val cards = sections(contents)
        .filter { it.title.isEmpty() || it.title.contains(searchTitle(filter), ignoreCase = true) }
        .flatMap { section ->
            next = next ?: nextOf(section.renderer)
            entries(section.items).filter { fits(it, filter) && !it.profile }
        }.cards()
    return cards to next
}

internal fun parseSuggestions(reply: JsonElement?): Suggestions {
    val all = reply["contents"].items.flatMap { it["searchSuggestionsSectionRenderer"]["contents"].items }
    val words = all.mapNotNull {
        (it["searchSuggestionRenderer"] ?: it["historySuggestionRenderer"])
            .path("navigationEndpoint", "searchEndpoint", "query").string?.let { q -> clean(q, 120) }?.takeIf(String::isNotEmpty)
    }.distinct().take(8)
    return Suggestions(words, all.mapNotNull(::entry).filterNot { it.profile }.cards().take(4))
}
