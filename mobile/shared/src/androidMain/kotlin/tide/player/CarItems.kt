@file:androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)

package tide.player

import android.content.ContentResolver
import android.content.Context
import android.net.Uri
import android.os.Bundle
import android.provider.MediaStore
import androidx.media3.common.MediaItem
import androidx.media3.common.MediaMetadata
import androidx.media3.session.MediaConstants
import com.tidemusic.shared.R

/** How a car draws the folders and songs inside something. */
internal fun contentStyle(covers: Boolean) = Bundle().apply {
    val style = if (covers) MediaConstants.EXTRAS_VALUE_CONTENT_STYLE_GRID_ITEM else MediaConstants.EXTRAS_VALUE_CONTENT_STYLE_LIST_ITEM
    putInt(MediaConstants.EXTRAS_KEY_CONTENT_STYLE_BROWSABLE, style)
    putInt(MediaConstants.EXTRAS_KEY_CONTENT_STYLE_PLAYABLE, style)
}

internal fun CarItem.mediaItem(context: Context): MediaItem {
    val extras = if (playable) Bundle() else contentStyle(covers)
    if (group != null) extras.putString(MediaConstants.EXTRAS_KEY_CONTENT_STYLE_GROUP_TITLE, group)
    if (explicit) extras.putLong(MediaConstants.EXTRAS_KEY_IS_EXPLICIT, MediaConstants.EXTRAS_VALUE_ATTRIBUTE_PRESENT)
    if (downloaded) extras.putLong(MediaConstants.EXTRAS_KEY_DOWNLOAD_STATUS, MediaConstants.EXTRAS_VALUE_STATUS_DOWNLOADED)
    return MediaItem.Builder().setMediaId(id).setMediaMetadata(
        MediaMetadata.Builder()
            .setTitle(title)
            .setArtist(subtitle.ifEmpty { null })
            .setArtworkUri(CarArtwork.uri(artworkUrl) ?: icon()?.let(context::drawableUri))
            .setIsPlayable(playable)
            .setIsBrowsable(!playable)
            .setMediaType(
                when (kind) {
                    CarKind.Root, CarKind.Home, CarKind.Downloads -> MediaMetadata.MEDIA_TYPE_FOLDER_MIXED
                    CarKind.Playlists -> MediaMetadata.MEDIA_TYPE_FOLDER_PLAYLISTS
                    CarKind.Liked, CarKind.Playlist, CarKind.Shuffle -> MediaMetadata.MEDIA_TYPE_PLAYLIST
                    CarKind.Song -> MediaMetadata.MEDIA_TYPE_MUSIC
                    CarKind.Album -> MediaMetadata.MEDIA_TYPE_ALBUM
                    CarKind.Artist -> MediaMetadata.MEDIA_TYPE_ARTIST
                },
            )
            .setExtras(extras)
            .build(),
    ).build()
}

private fun CarItem.icon(): Int? = when (kind) {
    CarKind.Home -> R.drawable.ic_car_home
    CarKind.Playlists, CarKind.Playlist -> R.drawable.ic_car_playlists
    CarKind.Liked -> R.drawable.ic_car_liked
    CarKind.Downloads -> R.drawable.ic_car_downloads
    CarKind.Shuffle -> R.drawable.ic_car_shuffle
    else -> null
}

private fun Context.drawableUri(id: Int): Uri = Uri.Builder().scheme(ContentResolver.SCHEME_ANDROID_RESOURCE).authority(packageName)
    .appendPath(resources.getResourceTypeName(id)).appendPath(resources.getResourceEntryName(id)).build()

/** What an assistant understood of "play …", in the form Android hands it over. */
internal fun spoken(words: String?, extras: Bundle?): Spoken {
    fun text(key: String) = extras?.getString(key)?.ifBlank { null }
    return Spoken(
        words.orEmpty().trim(),
        when (text(MediaStore.EXTRA_MEDIA_FOCUS)) {
            MediaStore.Audio.Media.ENTRY_CONTENT_TYPE -> Spoken.About.Song
            MediaStore.Audio.Artists.ENTRY_CONTENT_TYPE -> Spoken.About.Artist
            MediaStore.Audio.Albums.ENTRY_CONTENT_TYPE -> Spoken.About.Album
            PLAYLIST -> Spoken.About.Playlist
            else -> Spoken.About.Anything
        },
        text(MediaStore.EXTRA_MEDIA_TITLE), text(MediaStore.EXTRA_MEDIA_ARTIST), text(MediaStore.EXTRA_MEDIA_ALBUM), text(EXTRA_PLAYLIST),
    )
}

// MediaStore's own constants for these two are deprecated along with its playlists; assistants still send them.
private const val PLAYLIST = "vnd.android.cursor.item/playlist"
private const val EXTRA_PLAYLIST = "android.intent.extra.playlist"
