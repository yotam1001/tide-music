@file:androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)

package tide.player

import android.content.Context
import android.net.Uri
import android.os.SystemClock
import android.util.Log
import androidx.media3.common.C
import androidx.media3.common.PlaybackException
import androidx.media3.database.StandaloneDatabaseProvider
import androidx.media3.datasource.BaseDataSource
import androidx.media3.datasource.DataSource
import androidx.media3.datasource.DataSourceException
import androidx.media3.datasource.DataSpec
import androidx.media3.datasource.DefaultDataSource
import androidx.media3.datasource.DefaultHttpDataSource
import androidx.media3.datasource.HttpDataSource
import androidx.media3.datasource.cache.Cache
import androidx.media3.datasource.cache.CacheDataSource
import androidx.media3.datasource.cache.CacheEvictor
import androidx.media3.datasource.cache.CacheSpan
import androidx.media3.datasource.cache.ContentMetadata
import androidx.media3.datasource.cache.ContentMetadataMutations
import androidx.media3.datasource.cache.SimpleCache
import java.io.File
import java.io.IOException
import java.io.InterruptedIOException
import java.net.SocketException
import java.net.SocketTimeoutException
import java.net.UnknownHostException
import java.util.TreeSet
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import java.util.concurrent.Future
import kotlinx.coroutines.runBlocking
import tide.data.MusicError

/** The service gave other bytes for this song than the ones already cached or saved. */
internal class StreamChanged : IOException("The song's format changed")

internal fun Throwable.causes(): List<Throwable> = generateSequence(this) { it.cause }.take(10).toList()

/** What the connection or the service had to say, in words without addresses. Null for a fault in the audio itself. */
internal fun Throwable.musicError(): MusicError? {
    val causes = causes()
    causes.firstNotNullOfOrNull { it as? MusicError }?.let { return it }
    causes.firstNotNullOfOrNull { it as? HttpDataSource.InvalidResponseCodeException }?.let { refusal ->
        return when (refusal.responseCode) {
            429 -> MusicError.RateLimited(
                refusal.headerFields.entries.firstOrNull { it.key.equals("Retry-After", true) }?.value?.firstOrNull()?.trim()?.toIntOrNull()?.coerceIn(1, 86_400),
            )
            in 500..599 -> MusicError.ServerTrouble()
            else -> MusicError.Unavailable("YouTube refused to send it")
        }
    }
    val network = causes.any {
        it is HttpDataSource.HttpDataSourceException || it is UnknownHostException || it is SocketException || it is SocketTimeoutException
    }
    return if (network) MusicError.Offline() else null
}

/** Silent unless asked for with `setprop log.tag.TideTiming DEBUG`. Never says which song. */
private fun timing(what: String, from: Long) {
    if (Log.isLoggable("TideTiming", Log.DEBUG)) Log.d("TideTiming", "$what ${SystemClock.elapsedRealtime() - from} ms")
}

/** One song at one quality. Its address is looked up only when bytes are really needed. */
internal data class SongKey(val videoId: String, val quality: AudioQuality) {
    val cacheKey get() = "$videoId:${quality.name}"
    val uri: Uri get() = Uri.Builder().scheme(SCHEME).authority("song").appendPath(videoId).appendQueryParameter("q", quality.name).build()

    companion object {
        const val SCHEME = "tide"
        fun from(uri: Uri) = SongKey(
            uri.lastPathSegment ?: throw IOException("No song"),
            AudioQuality.entries.firstOrNull { it.name == uri.getQueryParameter("q") } ?: AudioQuality.High,
        )
    }
}

/** Where songs' bytes come from: the evictable cache first, then the network. */
internal class AudioStore(context: Context, private val resolver: StreamResolver, cacheLimitBytes: () -> Long) {
    private val evictor = LruEvictor(cacheLimitBytes)
    private val cache = SimpleCache(File(context.cacheDir, "audio"), evictor, StandaloneDatabaseProvider(context))
    private val http = DefaultHttpDataSource.Factory().setConnectTimeoutMs(15_000).setReadTimeoutMs(15_000).setAllowCrossProtocolRedirects(false)
    /** Kept in memory only, and only for the songs around the current one. */
    private val addresses = object : LinkedHashMap<String, StreamInfo>(8, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, StreamInfo>?) = size > 6
    }
    private val gains = ConcurrentHashMap<String, Float>()

    private val cached = CacheDataSource.Factory()
        .setCache(cache)
        .setCacheKeyFactory { spec -> SongKey.from(spec.uri).also(::recallGain).cacheKey }
        .setUpstreamDataSourceFactory { network(::admitToCache) }
        .setFlags(CacheDataSource.FLAG_IGNORE_CACHE_ON_ERROR)
    val playback: DataSource.Factory = DefaultDataSource.Factory(context, cached)

    private class Fetch(val videoId: String) { @Volatile var stopped = false; var task: Future<*>? = null }
    private val ahead = Executors.newSingleThreadExecutor()
    private var fetch: Fetch? = null

    /** Finds the song's address and puts its first seconds into the cache. Quietly gives up when that fails. Main thread. */
    fun fetchStart(key: SongKey) {
        stopFetching(null)
        val fetch = Fetch(key.videoId).also { this.fetch = it }
        fetch.task = ahead.submit {
            try {
                if (fetch.stopped || isComplete(key)) return@submit
                val from = SystemClock.elapsedRealtime()
                // Before the cache is touched: a range that waits for an address would be closed to the player meanwhile.
                address(key, false)
                if (fetch.stopped || cache.isCached(key.cacheKey, 0, START_BYTES)) return@submit
                val source = cached.createDataSource()
                try {
                    source.open(DataSpec.Builder().setUri(key.uri).setLength(START_BYTES).build())
                    val buffer = ByteArray(32 * 1024)
                    while (!fetch.stopped && source.read(buffer, 0, buffer.size) != C.RESULT_END_OF_INPUT) Unit
                    timing("fetched ahead", from)
                } finally { source.close() }
            } catch (_: Exception) {
                // Played for real, the song asks again and says what is wrong.
            }
        }
    }

    /** Makes way for a song that is wanted now. When it is [videoId] itself, the address on its way is not thrown away. */
    fun stopFetching(videoId: String?) {
        val fetch = fetch ?: return
        this.fetch = null
        fetch.stopped = true
        if (fetch.videoId != videoId) fetch.task?.cancel(true)
    }

    /** Straight from the network. [admit] sees every address before its bytes are read. */
    fun network(admit: (SongKey, StreamInfo, Long) -> Unit): DataSource = NetworkSongSource(http, ::address, admit)

    fun gainDb(videoId: String): Float = gains[videoId] ?: 0f
    fun setGain(videoId: String, db: Float?) { if (db != null) gains[videoId] = db else gains.remove(videoId) }

    fun isComplete(key: SongKey): Boolean {
        val length = ContentMetadata.getContentLength(cache.getContentMetadata(key.cacheKey))
        return length > 0 && cache.isCached(key.cacheKey, 0, length)
    }

    fun forget(key: SongKey) {
        synchronized(addresses) { addresses.remove(key.cacheKey) }
        cache.removeResource(key.cacheKey)
    }

    fun clear() = cache.keys.toList().forEach(cache::removeResource)
    fun trim() = evictor.trim(cache)
    val bytes get() = cache.cacheSpace

    private fun address(key: SongKey, fresh: Boolean): StreamInfo {
        val known = synchronized(addresses) { addresses[key.cacheKey] }
        val expired = known != null && known.expiresAtEpochMs - 60_000 < System.currentTimeMillis()
        if (known != null && !fresh && !expired) return known
        val info = try {
            runBlocking { resolver.resolve(key.videoId, key.quality, CONTAINERS, fresh || expired) }
                .let { if ((it.contentLength ?: 1) > 0) it else it.copy(contentLength = null) }
        } catch (stop: InterruptedException) {
            throw InterruptedIOException().apply { initCause(stop) }
        } catch (error: IOException) {
            throw error
        } catch (error: Exception) {
            throw IOException("No address for this song", error)
        }
        synchronized(addresses) { addresses[key.cacheKey] = info }
        return info
    }

    private fun admitToCache(key: SongKey, info: StreamInfo, position: Long) {
        val format = info.format
        val saved = note(key, FORMAT)
        if (saved.isNotEmpty() && saved != format) {
            // Joining halves of two encodings would play as noise.
            cache.removeResource(key.cacheKey)
            remember(key, info)
            if (position > 0) throw StreamChanged()
        } else if (saved.isEmpty()) remember(key, info)
        setGain(key.videoId, info.loudnessGainDb)
    }

    private fun remember(key: SongKey, info: StreamInfo) = cache.applyContentMetadataMutations(
        key.cacheKey,
        ContentMetadataMutations().set(FORMAT, info.format).set(GAIN, info.loudnessGainDb?.toString().orEmpty())
            .also { notes -> info.contentLength?.let { ContentMetadataMutations.setContentLength(notes, it) } },
    )

    private fun note(key: SongKey, name: String): String =
        cache.getContentMetadata(key.cacheKey).get(name, null as String?).orEmpty()

    private fun recallGain(key: SongKey) {
        note(key, GAIN).toFloatOrNull()?.let { gains[key.videoId] = it }
    }

    companion object {
        val CONTAINERS = setOf("audio/mp4", "audio/webm")
        /** Over ten seconds at the highest quality. */
        private const val START_BYTES = 384L * 1024
        private const val FORMAT = "tide_format"
        private const val GAIN = "tide_gain"
    }
}

/** Enough to notice another encoding behind the same song. */
internal val StreamInfo.format get() = "$mimeType|${contentLength ?: -1}|${if (contentLength == null) bitrate else 0}"

/**
 * Reads a song over HTTP in bounded ranges, which the service serves at full speed. An address it
 * refuses is replaced once per range; a second refusal is final.
 */
private class NetworkSongSource(
    private val http: DataSource.Factory,
    private val address: (SongKey, Boolean) -> StreamInfo,
    private val admit: (SongKey, StreamInfo, Long) -> Unit,
) : BaseDataSource(true) {
    private var spec: DataSpec? = null
    private var part: DataSource? = null
    private var position = 0L
    private var end = C.LENGTH_UNSET.toLong()
    private var partEnd = C.LENGTH_UNSET.toLong()
    private var started = false

    override fun open(dataSpec: DataSpec): Long {
        spec = dataSpec
        position = dataSpec.position
        end = if (dataSpec.length == C.LENGTH_UNSET.toLong()) C.LENGTH_UNSET.toLong() else position + dataSpec.length
        transferInitializing(dataSpec)
        openPart()
        started = true
        transferStarted(dataSpec)
        return if (end == C.LENGTH_UNSET.toLong()) end else end - position
    }

    private fun openPart() {
        val key = SongKey.from(spec!!.uri)
        try {
            openPart(key, address(key, false))
        } catch (refused: HttpDataSource.InvalidResponseCodeException) {
            if (refused.responseCode !in REFUSED) throw refused
            openPart(key, address(key, true))
        }
    }

    private fun openPart(key: SongKey, info: StreamInfo) {
        admit(key, info, position)
        info.contentLength?.let {
            if (position > it) throw DataSourceException(PlaybackException.ERROR_CODE_IO_READ_POSITION_OUT_OF_RANGE)
            if (end == C.LENGTH_UNSET.toLong() || end > it) end = it
        }
        if (position == end) {
            partEnd = end
            return
        }
        val length = if (end == C.LENGTH_UNSET.toLong()) end else minOf(PART_BYTES, end - position)
        val source = http.createDataSource()
        part = source
        val from = SystemClock.elapsedRealtime()
        val got = source.open(
            DataSpec.Builder().setUri(info.url).setHttpRequestHeaders(info.headers).setPosition(position).setLength(length).build(),
        )
        timing("connected at byte $position", from)
        partEnd = if (got == C.LENGTH_UNSET.toLong()) got else position + got
        if (end == C.LENGTH_UNSET.toLong()) end = partEnd
    }

    override fun read(buffer: ByteArray, offset: Int, length: Int): Int {
        if (length == 0) return 0
        if (position == end) return C.RESULT_END_OF_INPUT
        if (position == partEnd) {
            closePart()
            openPart()
        }
        val read = part!!.read(buffer, offset, length)
        if (read == C.RESULT_END_OF_INPUT) {
            if (end == C.LENGTH_UNSET.toLong()) return read
            throw IOException("The song was cut short")
        }
        position += read
        bytesTransferred(read)
        return read
    }

    /** Never the real address: it must not surface in an error or a log. */
    override fun getUri(): Uri? = spec?.uri

    private fun closePart() {
        part?.close()
        part = null
    }

    override fun close() {
        try { closePart() } finally {
            if (started) {
                started = false
                transferEnded()
            }
            spec = null
        }
    }

    private companion object {
        const val PART_BYTES = 8L * 1024 * 1024
        val REFUSED = setOf(401, 403, 404, 410)
    }
}

/** Least recently used first, with a limit that can change while running. */
private class LruEvictor(private val limit: () -> Long) : CacheEvictor {
    private val spans = TreeSet<CacheSpan>(compareBy<CacheSpan> { it.lastTouchTimestamp }.thenBy { it })
    private var size = 0L

    override fun requiresCacheSpanTouches() = true
    override fun onCacheInitialized() = Unit
    override fun onStartFile(cache: Cache, key: String, position: Long, length: Long) {
        if (length != C.LENGTH_UNSET.toLong()) evict(cache, length)
    }
    override fun onSpanAdded(cache: Cache, span: CacheSpan) {
        if (spans.add(span)) size += span.length
        evict(cache, 0)
    }
    override fun onSpanRemoved(cache: Cache, span: CacheSpan) {
        if (spans.remove(span)) size -= span.length
    }
    override fun onSpanTouched(cache: Cache, oldSpan: CacheSpan, newSpan: CacheSpan) {
        onSpanRemoved(cache, oldSpan)
        onSpanAdded(cache, newSpan)
    }
    fun trim(cache: Cache) = synchronized(cache) { evict(cache, 0) }

    private fun evict(cache: Cache, room: Long) {
        while (size + room > limit() && spans.isNotEmpty()) cache.removeSpan(spans.first())
    }
}
