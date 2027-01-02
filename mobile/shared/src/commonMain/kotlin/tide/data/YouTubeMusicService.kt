package tide.data

import kotlinx.coroutines.awaitAll
import io.ktor.client.HttpClient
import kotlin.random.Random
import kotlin.time.Clock
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.*
import tide.model.*
import kotlin.time.Duration.Companion.minutes
import kotlin.time.TimeSource

/**
 * YouTube Music through its web client's own requests.
 *
 * [client] should be a plain client: no cookie storage, no logging of headers, and no retry plugin
 * (an account change must never be sent twice). [externalLyrics] is read on every lyrics request.
 * Lyrics in [saved] are used as they are, without a request.
 */
class YouTubeMusicService(
    client: HttpClient,
    private val session: SessionHeaders,
    /** Artists never offered by [radio] and [autoplay]. */
    private val blocked: () -> List<ArtistRef> = { emptyList() },
    private val saved: LyricsStore? = null,
    private val externalLyrics: () -> Boolean,
) : MusicService {
    private val tube = InnerTube(client)
    private val lrclib = Lrclib(client)

    /** Subscribing needs the channel behind an artist page, whose id differs from the page's. */
    private val channels = HashMap<String, String>()
    private val channelLock = Mutex()

    /** When YouTube last confirmed the account after a doubtful reply, and for which one. */
    private var confirmed: Pair<String, TimeSource.Monotonic.ValueTimeMark>? = null

    // region Requests

    private class Answer(val json: JsonObject, val signedIn: Boolean)

    private suspend fun request(
        endpoint: String,
        body: JsonObject,
        unavailable: String = "This isn't available",
        continuation: String? = null,
        needsAccount: Boolean = false,
        mobile: Boolean = false,
        write: Boolean = false,
    ): Answer {
        val auth = session.authenticated(MUSIC_ORIGIN)
        if (auth == null && needsAccount) throw MusicError.NeedsSignIn()
        val visitor = session.visitorData()
        val reply = tube.post(endpoint, body, auth, visitor, continuation, mobile, write)
        if (auth != null && reply.setCookies.isNotEmpty()) session.renewed(reply.setCookies, auth)
        if (reply.busy) throw MusicError.RateLimited(reply.retryAfter)
        // A refusal can concern only this page. Ask who is signed in before blaming the account.
        if (auth != null && rejectsAccount(reply)) confirmAccount(auth, visitor, denied = reply.status != 200)
        val json = reply.json
        when {
            reply.status == 200 && json != null && json["error"] == null -> return Answer(json, auth != null && reply.loggedIn != false)
            reply.status == 401 && auth == null -> throw MusicError.NeedsSignIn()
            reply.status in listOf(400, 401, 403, 404, 410) -> throw MusicError.Unavailable(unavailable)
            write -> throw MusicError.Unexpected(UNCONFIRMED)
            reply.status >= 500 -> throw MusicError.Unexpected("YouTube Music had a problem")
            else -> throw MusicError.Unexpected("YouTube Music sent an unexpected answer")
        }
    }

    private suspend fun confirmAccount(auth: Map<String, String>, visitor: String?, denied: Boolean) {
        val who = sessionIdentity(auth)
        if (!denied && confirmed?.let { it.first == who && it.second.elapsedNow() < 10.minutes } == true) return
        val check = try {
            tube.post("account/account_menu", JsonObject(emptyMap()), auth, visitor)
        } catch (_: MusicError) {
            return // No proof either way.
        }
        if (accountIdentity(check) != null) {
            confirmed = who to TimeSource.Monotonic.markNow()
            if (check.setCookies.isNotEmpty()) session.renewed(check.setCookies, auth)
        } else if (rejectsAccount(check)) {
            session.reportRejected(auth)
            throw MusicError.SignedOut()
        }
    }

    private suspend fun browse(
        id: String, unavailable: String = "This page isn't available", params: String? = null, needsAccount: Boolean = false,
    ) = request("browse", buildJsonObject { put("browseId", id); if (params != null) put("params", params) }, unavailable, needsAccount = needsAccount)

    private suspend fun browseMore(id: String, next: Next, needsAccount: Boolean = false): JsonObject =
        if (next.inBody) request("browse", buildJsonObject { put("continuation", next.token) }, needsAccount = needsAccount).json
        else request("browse", buildJsonObject { put("browseId", id) }, continuation = next.token, needsAccount = needsAccount).json

    private suspend fun <T> parse(block: () -> T): T = withContext(Dispatchers.Default) { block() }

    /** What a page's continuation string holds. The interface treats it as opaque. */
    @Serializable
    private data class Cursor(
        val token: String? = null, val inBody: Boolean = false, val listening: Boolean = false,
        val query: String? = null, val filter: SearchFilter? = null, val page: String? = null,
    ) {
        val next get() = token?.let { Next(it, inBody) }
    }

    private fun Next?.cursor(listening: Boolean = false, query: String? = null, filter: SearchFilter? = null, page: String? = null): String? =
        if (this == null && !listening) null
        else LenientJson.encodeToString(Cursor(this?.token, this?.inBody == true, listening, query, filter, page))

    private fun cursor(value: String): Cursor {
        val cursor = try { LenientJson.decodeFromString<Cursor>(value) } catch (_: IllegalArgumentException) { null }
        if (cursor == null || (cursor.token != null && continuationToken(cursor.token) == null)) throw MusicError.Unavailable("There is nothing more to show")
        return cursor
    }

    // endregion
    // region Home and Explore

    /**
     * The first page is YouTube Music's own. For a signed-in listener the next one is a single shelf,
     * "Based on your recent listening", fetched apart so it never delays the opening screen.
     */
    override suspend fun home(continuation: String?): Page<Shelf> {
        if (continuation == null) {
            val answer = browse("FEmusic_home")
            return parse {
                val list = sectionList(answer.json)
                Page(shelves(list["contents"]), nextOf(list).cursor(listening = answer.signedIn))
            }
        }
        val cursor = cursor(continuation)
        // Tide's own shelf takes several requests, so the rest of the page comes along instead of waiting behind it.
        return coroutineScope {
            val own = if (cursor.listening) async { listeningShelf() } else null
            val rest = cursor.next?.let { next -> browseMore("FEmusic_home", next).let { json -> parse { moreOf(json).let { Page(shelves(it.items), it.next.cursor()) } } } }
            Page(listOfNotNull(own?.await()) + rest?.items.orEmpty(), rest?.continuation)
        }
    }

    /** Continues three different recent songs, mixed, with at most two songs per artist. Optional: null on any failure. */
    private suspend fun listeningShelf(): Shelf? {
        try {
            val recent = history().flatMap { it.second }.distinctBy { it.videoId }.take(8)
            if (recent.isEmpty()) return null
            val shuffled = recent.shuffled()
            val seeds = (shuffled.distinctBy { it.artist } + shuffled).distinctBy { it.videoId }.take(3)
            val played = recent.map { it.videoId }.toSet()
            val lists = coroutineScope { seeds.map { seed -> async { pickTracks(watch(seed.videoId).items, seed.videoId, played) } }.awaitAll() }
            val perArtist = HashMap<String, Int>()
            val picks = LinkedHashMap<String, Card>()
            for (round in 0 until MAX_RADIO) for (list in lists) {
                val track = list.getOrNull(round) ?: continue
                val artist = track.artist.lowercase()
                if (picks.size >= 12 || track.videoId in picks || (perArtist[artist] ?: 0) >= 2) continue
                perArtist[artist] = (perArtist[artist] ?: 0) + 1
                picks[track.videoId] = Card(
                    CardKind.Song, track.videoId, track.title, track.artist, track.artworkUrl, track.artists,
                    track.durationSeconds, track.explicit,
                )
            }
            return picks.values.toList().takeIf { it.isNotEmpty() }?.let { Shelf("Based on your recent listening", it) }
        } catch (error: MusicError.SignedOut) {
            throw error
        } catch (_: MusicError) {
            return null
        }
    }

    override suspend fun explore(): ExplorePage {
        var failure: MusicError? = null
        val page = try { browse("FEmusic_explore").json } catch (error: MusicError.SignedOut) { throw error } catch (error: MusicError) { failure = error; null }
        val catalogue = try { browse("FEmusic_moods_and_genres").json } catch (error: MusicError.SignedOut) { throw error } catch (_: MusicError) { null }
        return parse {
            val contents = sectionList(page)["contents"]
            // The Explore page's own links stand in when the full catalogue is unavailable.
            val categories = categories(sectionList(catalogue)["contents"]).ifEmpty { categories(contents) }
            val shelves = shelves(contents)
            if (shelves.isEmpty() && categories.isEmpty()) throw failure ?: MusicError.Unexpected("Explore is unavailable right now")
            ExplorePage(shelves, categories)
        }
    }

    override suspend fun mood(params: String): List<Shelf> {
        val safe = browseParams(params) ?: throw MusicError.Unavailable("This page isn't available")
        val json = browse("FEmusic_moods_and_genres_category", params = safe).json
        return parse { shelves(sectionList(json)["contents"]) }
    }

    // endregion
    // region Search

    override suspend fun suggestions(query: String): Suggestions {
        val input = clean(query, 120)
        if (input.length < 2) return Suggestions()
        val json = request("music/get_search_suggestions", buildJsonObject { put("input", input) }).json
        return parse { parseSuggestions(json) }
    }

    private fun searchBody(query: String, filter: SearchFilter) = buildJsonObject {
        put("query", query)
        SEARCH_PARAMS[filter]?.let { put("params", it) }
    }

    override suspend fun search(query: String, filter: SearchFilter): Page<Shelf> {
        val text = clean(query, 200)
        if (text.isEmpty()) return Page(emptyList())
        val json = request("search", searchBody(text, filter), "Search is unavailable right now").json
        return parse {
            val contents = sectionList(json)["contents"]
            if (filter == SearchFilter.All) Page(parseSearch(contents))
            else {
                val (cards, next) = parseFilteredSearch(contents, filter)
                Page(shelf(filter, cards), next.cursor(query = text, filter = filter))
            }
        }
    }

    private fun shelf(filter: SearchFilter, cards: List<Card>) =
        if (cards.isEmpty()) emptyList() else listOf(Shelf(searchTitle(filter), cards))

    override suspend fun searchMore(continuation: String): Page<Shelf> {
        val cursor = cursor(continuation)
        val next = cursor.next
        val filter = cursor.filter
        if (next == null || filter == null) return Page(emptyList())
        val json = if (next.inBody) request("search", buildJsonObject { put("continuation", next.token) }).json
        else request("search", searchBody(cursor.query.orEmpty(), filter), continuation = next.token).json
        return parse {
            val more = moreOf(json)
            Page(shelf(filter, entries(more.items).filter { !it.profile }.cards()), more.next.cursor(query = cursor.query, filter = filter))
        }
    }

    // endregion
    // region Pages

    override suspend fun album(id: String): AlbumPage {
        val album = albumId(id) ?: throw MusicError.Unavailable("This album isn't available")
        val json = browse(album, "This album isn't available").json
        return parse { parseAlbum(album, json) } ?: throw MusicError.Unavailable("This album isn't available")
    }

    override suspend fun playlist(id: String): PlaylistPage {
        val missing = "This playlist isn't available"
        val playlist = playlistId(id) ?: throw MusicError.Unavailable(missing)
        if (playlist == "LM" && session.authenticated(MUSIC_ORIGIN) == null) throw MusicError.NeedsSignIn()
        if (QUEUE_ONLY.none(playlist::startsWith)) {
            val parts = try {
                val json = browse("VL$playlist", missing).json
                parse { parsePlaylist(playlist, json) }
            } catch (error: MusicError.Unavailable) {
                // Mixes made for the listener don't always have a page of their own.
                if (!isMix(playlist)) throw error
                null
            }
            if (parts != null) return parts.page.copy(tracks = Page(parts.page.tracks.items, parts.next.cursor(page = playlist)))
            if (!isMix(playlist)) throw MusicError.Unavailable(missing)
        }
        val tracks = watch(null, playlist).items.map { it.track }.distinctBy { it.videoId }
        if (tracks.isEmpty()) throw MusicError.Unavailable(missing)
        val card = Card(CardKind.Playlist, playlist, "Mix", "YouTube Music", tracks.first().artworkUrl)
        return PlaylistPage(card, "", owned = false, saved = null, tracks = Page(tracks))
    }

    private fun isMix(id: String) = id.startsWith("RD") && !id.startsWith("RDCLAK")

    override suspend fun playlistMore(continuation: String): Page<Track> {
        val cursor = cursor(continuation)
        val next = cursor.next ?: return Page(emptyList())
        val json = browseMore("VL${playlistId(cursor.page) ?: return Page(emptyList())}", next)
        return parse { moreOf(json).let { Page(tracks(it.items), it.next.cursor(page = cursor.page)) } }
    }

    override suspend fun artist(id: String): ArtistPage {
        val artist = artistId(id) ?: throw MusicError.Unavailable("This artist isn't available")
        return artistParts(artist).page
    }

    private suspend fun artistParts(artist: String): ArtistParts {
        val answer = browse(artist, "This artist isn't available")
        val parts = parse { parseArtist(artist, answer.json, answer.signedIn) } ?: throw MusicError.Unavailable("This artist isn't available")
        parts.channelId?.let { channel -> withChannels { it[artist] = channel } }
        return parts
    }

    private suspend fun <T> withChannels(block: (HashMap<String, String>) -> T): T = channelLock.withLock { block(channels) }

    // endregion
    // region Library

    private suspend fun <T> library(id: String, continuation: String?, renderers: List<String>, read: (JsonElement?) -> List<T>): Page<T> {
        if (continuation != null) {
            val next = cursor(continuation).next ?: return Page(emptyList())
            val json = browseMore(id, next, needsAccount = true)
            return parse { moreOf(json).let { Page(read(it.items), it.next.cursor()) } }
        }
        val json = browse(id, needsAccount = true).json
        return parse {
            // The list can sit in any tab, with or without an item section around it.
            val list = renderers.firstNotNullOfOrNull { json["contents"].first(it) }
            Page(read(list["items"] ?: list["contents"]), nextOf(list).cursor())
        }
    }

    private suspend fun libraryCards(id: String, continuation: String?, kind: CardKind, vararg renderers: String) =
        library(id, continuation, renderers.toList()) { items -> entries(items).filter { it.kind == kind }.cards() }

    override suspend fun libraryPlaylists(continuation: String?) =
        libraryCards("FEmusic_liked_playlists", continuation, CardKind.Playlist, "gridRenderer", "musicShelfRenderer")

    override suspend fun libraryAlbums(continuation: String?) =
        libraryCards("FEmusic_liked_albums", continuation, CardKind.Album, "gridRenderer", "musicShelfRenderer")

    override suspend fun libraryArtists(continuation: String?) =
        libraryCards("FEmusic_library_corpus_track_artists", continuation, CardKind.Artist, "musicShelfRenderer", "gridRenderer")

    override suspend fun librarySongs(continuation: String?) =
        library("FEmusic_liked_videos", continuation, listOf("musicShelfRenderer"), ::tracks)

    override suspend fun history(): List<Pair<String, List<Track>>> {
        val json = browse("FEmusic_history", needsAccount = true).json
        return parse {
            sections(sectionList(json)["contents"]).mapNotNull { section ->
                tracks(section.items).takeIf { it.isNotEmpty() }?.let { section.title to it }
            }
        }
    }

    // endregion
    // region Queue

    private class Watch(val items: List<QueueItem>, val lyricsId: String?)

    /** A question about one song. Whoever asks the same meanwhile waits for its answer at [lock]. */
    private class Asked(val who: String) {
        val lock = Mutex()
        val at = TimeSource.Monotonic.markNow()
        var answer: Watch? = null
    }

    private val asked = LinkedHashMap<String, Asked>()
    private val askedLock = Mutex()

    /**
     * What YouTube says about [video] itself. Its rating and its lyrics stand in the same long reply, and the screen,
     * the notification and the lyrics page all want one of them as a song begins: they share it instead of each
     * fetching it. Kept for the last few songs, for the account that asked, and never a failure.
     */
    private suspend fun about(video: String): Watch {
        val who = session.authenticated(MUSIC_ORIGIN)?.let(::sessionIdentity).orEmpty()
        val mine = askedLock.withLock {
            val known = asked.remove(video)?.takeIf { it.who == who && it.at.elapsedNow() < 10.minutes } ?: Asked(who)
            asked[video] = known
            while (asked.size > 4) asked.remove(asked.keys.first())
            known
        }
        return mine.lock.withLock { mine.answer ?: watch(video).also { mine.answer = it } }
    }

    /**
     * YouTube Music's Up next queue. Without [radio] it is the listener's own automix for [video],
     * which is what plays after a song; with it, the song's radio.
     */
    private suspend fun watch(video: String?, playlist: String? = null, radio: Boolean = false, atLeast: Int = 1): Watch {
        val body = buildJsonObject {
            put("enablePersistentPlaylistPanel", true)
            put("isAudioOnly", true)
            put("tunerSettingValue", "AUTOMIX_SETTING_NORMAL")
            if (video != null) {
                put("videoId", video)
                if (!radio) putJsonObject("watchEndpointMusicSupportedConfigs") {
                    putJsonObject("watchEndpointMusicConfig") {
                        put("hasPersistentPlaylistPanel", true)
                        put("musicVideoType", TYPE_SONG)
                    }
                }
            }
            put("playlistId", playlist ?: "RDAMVM$video")
            if (radio) put("params", "wAEB")
        }
        val json = request("next", body, "This song isn't available").json
        val tabs = json["contents"].path("singleColumnMusicWatchNextResultsRenderer", "tabbedRenderer", "watchNextTabbedResultsRenderer")["tabs"].items
        val lyrics = tabs.firstNotNullOfOrNull { tab ->
            val endpoint = tab["tabRenderer"]["endpoint"]["browseEndpoint"]
            lyricsId(endpoint["browseId"].string).takeIf { tab["tabRenderer"]["unselectable"] == null }
        }
        val panel = tabs.firstNotNullOfOrNull {
            it["tabRenderer"]["content"]["musicQueueRenderer"]["content"]["playlistPanelRenderer"]
        }
        val items = parse { queueItems(panel["contents"]) }.toMutableList()
        var next = nextOf(panel)
        while (next != null && items.size < atLeast) {
            val more = if (next.inBody) request("next", buildJsonObject { put("continuation", next.token) }).json
            else request("next", body, continuation = next.token).json
            val part = parse { moreOf(more).let { queueItems(it.items) to it.next } }
            if (part.first.isEmpty()) break
            items += part.first
            next = part.second
        }
        return Watch(items, lyrics)
    }

    override suspend fun trackOf(videoId: String): Track? {
        val id = videoId(videoId) ?: return null
        return about(id).items.firstOrNull { it.track.videoId == id }?.track
    }

    override suspend fun radio(videoId: String): List<Track> {
        val seed = videoId(videoId) ?: return emptyList()
        return pickTracks(watch(seed, radio = true, atLeast = MAX_RADIO).items, seed).without(blocked())
    }

    override suspend fun nearby(videoId: String): List<Nearby> {
        val seed = videoId(videoId) ?: return emptyList()
        val near = picked(watch(seed, radio = true, atLeast = MAX_RADIO).items, seed)
        val allowed = near.map { it.track }.without(blocked()).mapTo(HashSet()) { it.videoId }
        return near.filter { it.track.videoId in allowed }
    }

    override suspend fun autoplay(videoId: String, playlistId: String?, exclude: Set<String>): List<Track> {
        val seed = videoId(videoId) ?: return emptyList()
        val skip = exclude.take(400).toSet()
        val wanted = minOf(150, MAX_RADIO + skip.size)
        val own = pickTracks(watch(seed, atLeast = wanted).items, seed, skip)
        val fromPlaylist = playlistId(playlistId)?.let { list ->
            try {
                pickTracks(watch(null, "RDAMPL$list", atLeast = wanted).items, seed, skip)
            } catch (error: MusicError.SignedOut) {
                throw error
            } catch (_: MusicError) {
                emptyList()
            }
        }.orEmpty()
        val mixed = (0 until maxOf(own.size, fromPlaylist.size))
            .flatMap { listOfNotNull(fromPlaylist.getOrNull(it), own.getOrNull(it)) }.distinctBy { it.videoId }
        // Nothing new left: the song's radio keeps the music going.
        return mixed.ifEmpty { pickTracks(watch(seed, radio = true, atLeast = MAX_RADIO).items, seed, skip) }
            .without(blocked()).take(MAX_RADIO).map { it.copy(recommended = true) }
    }

    override suspend fun lyrics(track: Track): Lyrics? = coroutineScope {
        val video = videoId(track.videoId) ?: return@coroutineScope null
        saved?.read(video)?.let { return@coroutineScope it }
        var failure: MusicError? = null
        val watch = try { about(video) } catch (error: MusicError.SignedOut) { throw error } catch (error: MusicError) { failure = error; null }
        // YouTube Music's own details match LRCLIB best; the track's are used when it can't be asked.
        val details = watch?.items?.firstOrNull { it.track.videoId == video }?.track
            ?.let { it.copy(durationSeconds = it.durationSeconds ?: track.durationSeconds) } ?: track
        val external = if (externalLyrics()) async { lrclib.find(details) } else null
        val native = watch?.lyricsId?.let { id ->
            val body = buildJsonObject { put("browseId", id) }
            try {
                parseNativeLyrics(request("browse", body, mobile = true).json) ?: parseNativeLyrics(request("browse", body).json)
            } catch (error: MusicError.SignedOut) {
                throw error
            } catch (_: MusicError) {
                try { parseNativeLyrics(request("browse", body).json) } catch (error: MusicError) { failure = error; null }
            }
        }
        val found = external?.await()
        if (found != null && (native?.synced != true || found.lines.any { it.words.isNotEmpty() })) return@coroutineScope found
        native ?: found ?: failure?.let { throw it }
    }

    // endregion
    // region Account changes. Each is sent once: a reply that never came may still have taken effect.

    private suspend fun write(endpoint: String, body: JsonObject, refused: String = "YouTube Music refused the change"): JsonObject {
        val json = request(endpoint, body, refused, needsAccount = true, write = true).json
        // A reply that only opens a dialog means the change was not made.
        if (json["actions"].at(0)["showEngagementPanelEndpoint"] != null) throw MusicError.Unavailable(refused)
        return json
    }

    private fun target(key: String, id: String) = buildJsonObject { putJsonObject("target") { put(key, id) } }

    override suspend fun markHeard(videoId: String) {
        val id = videoId(videoId) ?: return
        val auth = session.authenticated(MUSIC_ORIGIN) ?: throw MusicError.NeedsSignIn()
        val body = buildJsonObject {
            // As ytmusicapi does on desktop: yesterday, counted in days.
            putJsonObject("playbackContext") { putJsonObject("contentPlaybackContext") { put("signatureTimestamp", Clock.System.now().epochSeconds / 86_400 - 1) } }
            put("videoId", id)
        }
        val address = request("player", body, needsAccount = true).json["playbackTracking"]["videostatsPlaybackUrl"]["baseUrl"].string
        if (address == null || !isPlaybackRecord(address)) throw MusicError.Unexpected(UNCONFIRMED)
        val nonce = (1..16).map { NONCE[Random.nextInt(NONCE.length)] }.joinToString("")
        // Once: a reply that never came may still have counted.
        if (tube.visit("$address&ver=2&c=WEB_REMIX&cpn=$nonce", auth) != 204) throw MusicError.Unexpected(UNCONFIRMED)
    }

    override suspend fun rating(videoId: String): Rating {
        val video = videoId(videoId) ?: return Rating.None
        if (session.authenticated(MUSIC_ORIGIN) == null) return Rating.None
        val item = about(video).items.firstOrNull { it.track.videoId == video || it.counterpart?.track?.videoId == video }
        return when (if (item?.track?.videoId == video) item.like else item?.counterpart?.like) {
            "LIKE" -> Rating.Liked
            "DISLIKE" -> Rating.Disliked
            else -> Rating.None
        }
    }

    override suspend fun rate(videoId: String, rating: Rating) {
        val video = videoId(videoId) ?: throw MusicError.Unavailable("This song isn't available")
        val action = when (rating) { Rating.Liked -> "like"; Rating.Disliked -> "dislike"; Rating.None -> "removelike" }
        // Without an answer the change may still have been made, so what was known goes either way.
        try { write("like/$action", target("videoId", video)) } finally { withContext(NonCancellable) { askedLock.withLock { asked.remove(video) } } }
    }

    override suspend fun setAlbumSaved(audioPlaylistId: String, saved: Boolean) = setPlaylistSaved(audioPlaylistId, saved)

    override suspend fun setPlaylistSaved(id: String, saved: Boolean) {
        write(if (saved) "like/like" else "like/removelike", target("playlistId", editable(id)))
    }

    override suspend fun setSubscribed(artistId: String, subscribed: Boolean) {
        val artist = artistId(artistId) ?: throw MusicError.Unavailable("This artist isn't available")
        if (session.authenticated(MUSIC_ORIGIN) == null) throw MusicError.NeedsSignIn()
        val channel = withChannels { it[artist] } ?: artistParts(artist).channelId ?: artist
        write(if (subscribed) "subscription/subscribe" else "subscription/unsubscribe", buildJsonObject { putJsonArray("channelIds") { add(channel) } })
    }

    private fun editable(id: String) = playlistId(id) ?: throw MusicError.Unavailable("This playlist isn't available")

    private fun playlistTitle(title: String): String {
        val name = title.trim()
        if (name.isEmpty() || name.length > 100 || name.any { it.isISOControl() || it == '<' || it == '>' }) {
            throw MusicError.Unavailable("Choose a name of up to 100 characters, without < or >")
        }
        return name
    }

    override suspend fun createPlaylist(title: String, videoIds: List<String>): String {
        val name = playlistTitle(title)
        val songs = videoIds.mapNotNull(::videoId)
        val json = write("playlist/create", buildJsonObject {
            put("title", name)
            put("description", "")
            put("privacyStatus", "PRIVATE")
            if (songs.isNotEmpty()) putJsonArray("videoIds") { songs.forEach { add(it) } }
        })
        return playlistId(json["playlistId"].string) ?: throw MusicError.Unexpected(UNCONFIRMED)
    }

    private fun confirm(json: JsonObject) {
        if (json["status"].string == "STATUS_SUCCEEDED") return
        if (json.toString().contains("DEDUPE_OPTION")) throw MusicError.Unavailable("Already in this playlist")
        throw if (json["status"].string == "STATUS_FAILED") MusicError.Unavailable("YouTube Music refused the change") else MusicError.Unexpected(UNCONFIRMED)
    }

    private suspend fun edit(id: String, actions: List<JsonObject>) {
        confirm(write("browse/edit_playlist", buildJsonObject { put("playlistId", editable(id)); put("actions", JsonArray(actions)) }))
    }

    override suspend fun renamePlaylist(id: String, title: String) = edit(id, listOf(buildJsonObject {
        put("action", "ACTION_SET_PLAYLIST_NAME")
        put("playlistName", playlistTitle(title))
    }))

    override suspend fun deletePlaylist(id: String) {
        val json = write("playlist/delete", buildJsonObject { put("playlistId", editable(id)) })
        confirm(json)
    }

    override suspend fun addToPlaylist(id: String, videoIds: List<String>) {
        val songs = videoIds.mapNotNull(::videoId)
        if (songs.isEmpty()) return
        edit(id, songs.map { video -> buildJsonObject { put("action", "ACTION_ADD_VIDEO"); put("addedVideoId", video) } })
    }

    override suspend fun removeFromPlaylist(id: String, tracks: List<Track>) {
        if (tracks.isEmpty()) return
        edit(id, tracks.map { track ->
            val entry = entryId(track.setVideoId) ?: throw MusicError.Unavailable("This song can't be removed from here")
            buildJsonObject {
                put("action", "ACTION_REMOVE_VIDEO")
                put("setVideoId", entry)
                put("removedVideoId", track.videoId)
            }
        })
    }

    override suspend fun moveInPlaylist(id: String, setVideoId: String, beforeSetVideoId: String?) {
        val moved = entryId(setVideoId) ?: throw MusicError.Unavailable("This song can't be moved")
        edit(id, listOf(buildJsonObject {
            put("action", "ACTION_MOVE_VIDEO_BEFORE")
            put("setVideoId", moved)
            entryId(beforeSetVideoId)?.let { put("movedSetVideoIdSuccessor", it) }
        }))
    }

    // endregion

    private companion object {
        /** Filter parameters of the web client, from ytmusicapi. */
        val SEARCH_PARAMS = mapOf(
            SearchFilter.Songs to "EgWKAQIIAWoMEA4QChADEAQQCRAF",
            SearchFilter.Videos to "EgWKAQIQAWoMEA4QChADEAQQCRAF",
            SearchFilter.Albums to "EgWKAQIYAWoMEA4QChADEAQQCRAF",
            SearchFilter.Artists to "EgWKAQIgAWoMEA4QChADEAQQCRAF",
            SearchFilter.Playlists to "Eg-KAQwIABAAGAAgACgBMABqChAEEAMQCRAFEAo%3D",
        )
        /** Endless queues: they have no page, only an Up next list. */
        val QUEUE_ONLY = listOf("RDAMVM", "RDAMPL", "RDEM", "RDAO")
    }
}

private const val NONCE = "abcdefghijklmnopqrstuvwxyzABCDEFGHIJKLMNOPQRSTUVWXYZ0123456789-_"
private val RECORD_HOSTS = setOf("s.youtube.com", "music.youtube.com", "www.youtube.com", "youtube.com")

/** The session goes along with this request, so it may only go to YouTube's own record of plays. */
internal fun isPlaybackRecord(address: String): Boolean {
    if (!address.startsWith("https://") || address.length > 8192 || '#' in address || address.any { it.code <= 32 || it.code >= 127 || it == '\\' }) return false
    val rest = address.removePrefix("https://")
    return rest.substringBefore('/') in RECORD_HOSTS && '/' + rest.substringAfter('/').substringBefore('?') == "/api/stats/playback" && '?' in rest
}

internal const val MAX_RADIO = 25

/** A song goes when any of its artists is blocked: by id where there is one, otherwise by the same name. */
internal fun List<Track>.without(blocked: List<ArtistRef>): List<Track> {
    if (blocked.isEmpty()) return this
    val ids = blocked.mapNotNullTo(HashSet()) { it.id.ifEmpty { null } }
    val names = blocked.mapTo(HashSet()) { it.name.trim().lowercase() }
    return filter { track ->
        track.artists.none { if (it.id.isNotEmpty() && ids.isNotEmpty()) it.id in ids else it.name.trim().lowercase() in names } &&
            (track.artists.isNotEmpty() || track.artist.trim().lowercase() !in names)
    }
}

/**
 * Keeps the service's ranking. Leaves out the seed, what was already played, disliked songs and podcasts,
 * and prefers the album version of a song over its video.
 */
internal fun pickTracks(items: List<QueueItem>, seed: String, exclude: Set<String> = emptySet()): List<Track> = picked(items, seed, exclude).map { it.track }.take(MAX_RADIO)

private fun recording(type: String?) = when (type) { "MUSIC_VIDEO_TYPE_UGC" -> Recording.Upload; null, TYPE_SONG -> Recording.Song; else -> Recording.Clip }

/** All of them, each with what kind of recording it is. */
internal fun picked(items: List<QueueItem>, seed: String, exclude: Set<String> = emptySet()): List<Nearby> {
    val skip = (exclude + seed).toMutableSet()
    val candidates = mutableListOf<Pair<String, Nearby>>()
    for (item in items) {
        val id = item.track.videoId
        val other = item.counterpart
        if (seed == id || seed == other?.track?.videoId || item.like == "DISLIKE" || other?.like == "DISLIKE") {
            skip += id
            other?.let { skip += it.track.videoId }
        }
        if (item.videoType == TYPE_EPISODE) continue
        val preferred = if (other?.videoType == TYPE_SONG && item.videoType != TYPE_SONG) {
            Nearby(other.track.copy(artworkUrl = other.track.artworkUrl ?: item.track.artworkUrl))
        } else Nearby(item.track, recording(item.videoType))
        candidates += id to preferred
    }
    return candidates.filter { (original, near) -> original !in skip && near.track.videoId !in skip }
        .map { it.second }.distinctBy { it.track.videoId }
}
