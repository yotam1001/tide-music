@file:androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)

package tide.player

import android.net.Uri
import android.os.Bundle
import androidx.media3.common.MediaItem
import androidx.media3.common.MediaMetadata
import androidx.media3.session.MediaConstants
import tide.data.MusicError
import tide.data.MusicService
import tide.model.Card
import tide.model.CardKind
import tide.model.SearchFilter
import tide.model.Track

/**
 * What Android Auto browses: Home, playlists, liked songs and search.
 *
 * A node is `kind/id`. A song inside one is `song|node|videoId`, so choosing it plays the whole list
 * from there; songs on Home start a radio instead.
 */
internal class CarLibrary(private val music: MusicService, private val liked: String, private val titles: Titles) {
    class Titles(val home: String, val playlists: String, val likedSongs: String, val shuffle: String)
    private class Songs(val title: String, val playlistId: String?, val tracks: List<Track>)

    private val songs = object : LinkedHashMap<String, Songs>(8, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, Songs>?) = size > 8
    }

    private var generation = 0

    /** Another listener: nothing seen or on its way may be shown to them. */
    fun clear() {
        generation++
        songs.clear()
    }

    private fun keep(node: String, list: Songs, asked: Int) { if (asked == generation) songs[node] = list }

    fun root(): MediaItem = folder("root", "Tide", MediaMetadata.MEDIA_TYPE_FOLDER_MIXED)

    suspend fun children(node: String): List<MediaItem> = when (node) {
        "root" -> listOf(
            folder("home", titles.home, MediaMetadata.MEDIA_TYPE_FOLDER_MIXED),
            folder("playlists", titles.playlists, MediaMetadata.MEDIA_TYPE_FOLDER_PLAYLISTS),
            folder("playlist/$liked", titles.likedSongs, MediaMetadata.MEDIA_TYPE_PLAYLIST),
        )
        "home" -> {
            val asked = generation
            val shelves = music.home().items
            keep("home", Songs("", null, shelves.flatMap { it.cards }.filter { it.kind == CardKind.Song }.map { it.track() }), asked)
            shelves.flatMap { shelf -> shelf.cards.take(12).map { it.item("home", shelf.title) } }
        }
        "playlists" -> music.libraryPlaylists().items.map { it.item(node, null) }
        else -> {
            val list = songsIn(node)
            val shuffle = MediaItem.Builder().setMediaId("shuffle|$node").setMediaMetadata(
                MediaMetadata.Builder().setTitle(titles.shuffle).setIsPlayable(true).setIsBrowsable(false).build(),
            ).build()
            listOf(shuffle).takeIf { list.tracks.size > 1 }.orEmpty() + list.tracks.map { it.mediaItem("song|$node|${it.videoId}") }
        }
    }

    suspend fun search(query: String): List<MediaItem> {
        val node = "search/$query"
        return songsIn(node).tracks.map { it.mediaItem("song|$node|${it.videoId}") }
    }

    /** What to play for a chosen item, or for a spoken "play …". Null when nothing matches. */
    suspend fun request(item: MediaItem): PlayRequest? {
        val spoken = item.requestMetadata.searchQuery
        if (!spoken.isNullOrBlank()) return spoken(spoken)
        val parts = item.mediaId.split('|', limit = 2)
        if (parts.size < 2) return null
        if (parts[0] == "shuffle") return songsIn(parts[1]).let { PlayRequest(it.tracks, 0, it.title, it.playlistId, shuffle = true) }
        val node = parts[1].substringBeforeLast('|')
        val list = songsIn(node)
        val at = list.tracks.indexOfFirst { it.videoId == parts[1].substringAfterLast('|') }.takeIf { it >= 0 } ?: return null
        return if (node == "home" || node.startsWith("search/")) PlayRequest(listOf(list.tracks[at]), radio = true)
        else PlayRequest(list.tracks, at, list.title, list.playlistId)
    }

    private suspend fun spoken(query: String): PlayRequest? {
        val best = music.search(query, SearchFilter.All).items.firstNotNullOfOrNull { it.cards.firstOrNull() } ?: return null
        if (best.kind == CardKind.Song) return PlayRequest(listOf(best.track()), radio = true)
        return songsIn(best.node).takeIf { it.tracks.isNotEmpty() }?.let { PlayRequest(it.tracks, 0, it.title, it.playlistId) }
    }

    private suspend fun songsIn(node: String): Songs {
        val asked = generation
        return songs[node] ?: load(node).also { keep(node, it, asked) }
    }

    private suspend fun load(node: String): Songs {
        val id = node.substringAfter('/')
        return when (node.substringBefore('/')) {
            "playlist" -> music.playlist(id).let { Songs(it.card.title, id, it.tracks.items) }
            "album" -> music.album(id).let { Songs(it.card.title, it.audioPlaylistId, it.tracks) }
            "artist" -> music.artist(id).let { Songs(it.card.title, it.songsPlaylistId, it.topSongs) }
            "search" -> Songs(id, null, music.search(id, SearchFilter.Songs).items.flatMap { it.cards }.filter { it.kind == CardKind.Song }.map { it.track() })
            "home" -> Songs("", null, music.home().items.flatMap { it.cards }.filter { it.kind == CardKind.Song }.map { it.track() })
            else -> throw MusicError.Unexpected("Unknown folder")
        }
    }

    private val Card.node get() = "${kind.name.lowercase()}/$id"

    private fun Card.track() = Track(
        id, title, artists.joinToString { it.name }.ifEmpty { subtitle }, artists,
        durationSeconds = durationSeconds, artworkUrl = artworkUrl, explicit = explicit,
    )

    private fun Card.item(parent: String, group: String?): MediaItem {
        val song = kind == CardKind.Song
        return MediaItem.Builder().setMediaId(if (song) "song|$parent|$id" else node).setMediaMetadata(
            MediaMetadata.Builder()
                .setTitle(title)
                .setArtist(subtitle)
                .setArtworkUri(artworkUrl?.let(Uri::parse))
                .setIsPlayable(song)
                .setIsBrowsable(!song)
                .setMediaType(
                    when (kind) {
                        CardKind.Song -> MediaMetadata.MEDIA_TYPE_MUSIC
                        CardKind.Album -> MediaMetadata.MEDIA_TYPE_ALBUM
                        CardKind.Playlist -> MediaMetadata.MEDIA_TYPE_PLAYLIST
                        CardKind.Artist -> MediaMetadata.MEDIA_TYPE_ARTIST
                    },
                )
                .setExtras(Bundle().apply { if (group != null) putString(MediaConstants.EXTRAS_KEY_CONTENT_STYLE_GROUP_TITLE, group) })
                .build(),
        ).build()
    }

    private fun folder(id: String, title: String, type: Int): MediaItem = MediaItem.Builder().setMediaId(id).setMediaMetadata(
        MediaMetadata.Builder().setTitle(title).setIsPlayable(false).setIsBrowsable(true).setMediaType(type).build(),
    ).build()

    companion object {
        /** Folders whose contents belong to the account. */
        val OWN = listOf("home", "playlists", "playlist/LM")
    }
}
