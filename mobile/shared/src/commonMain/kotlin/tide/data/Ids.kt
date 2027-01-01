package tide.data

private val VIDEO = Regex("[A-Za-z0-9_-]{11}")
private val ARTIST = Regex("UC[A-Za-z0-9_-]{22}")
private val ALBUM = Regex("MPRE[A-Za-z0-9_-]{4,156}")
private val PLAYLIST = Regex("[A-Za-z0-9_-]{2,160}")
private val ENTRY = Regex("[A-Za-z0-9_-]{1,256}")
private val LYRICS = Regex("MPLYt[A-Za-z0-9_=-]{1,500}")
private val TOKEN = Regex("[A-Za-z0-9_.%=-]{1,8192}")

internal fun videoId(value: String?) = value?.takeIf(VIDEO::matches)
internal fun artistId(value: String?) = value?.removePrefix("MPLA")?.takeIf(ARTIST::matches)
internal fun albumId(value: String?) = value?.takeIf(ALBUM::matches)
internal fun playlistId(value: String?) = value?.removePrefix("VL")?.takeIf(PLAYLIST::matches)
internal fun entryId(value: String?) = value?.takeIf(ENTRY::matches)
internal fun lyricsId(value: String?) = value?.takeIf(LYRICS::matches)
internal fun continuationToken(value: String?) = value?.takeIf(TOKEN::matches)
internal fun browseParams(value: String?) = value?.takeIf { it.length in 1..2048 && it.all { c -> c.code in 33..126 } }
