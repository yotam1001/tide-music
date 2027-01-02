package tide.player

import kotlinx.cinterop.ExperimentalForeignApi
import kotlinx.cinterop.addressOf
import kotlinx.cinterop.usePinned
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.IO
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.job
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.Serializable
import kotlinx.serialization.builtins.ListSerializer
import okio.FileSystem
import okio.Path
import okio.Path.Companion.toPath
import okio.SYSTEM
import okio.buffer
import okio.use
import platform.Foundation.NSApplicationSupportDirectory
import platform.Foundation.NSData
import platform.Foundation.NSHTTPURLResponse
import platform.Foundation.NSMutableURLRequest
import platform.Foundation.NSNotificationCenter
import platform.Foundation.NSSearchPathForDirectoriesInDomains
import platform.Foundation.NSURL
import platform.Foundation.NSURLIsExcludedFromBackupKey
import platform.Foundation.NSURLSession
import platform.Foundation.NSURLSessionConfiguration
import platform.Foundation.NSUserDomainMask
import platform.Foundation.dataTaskWithRequest
import platform.Foundation.setValue
import platform.UIKit.UIApplicationDidBecomeActiveNotification
import platform.posix.memcpy
import tide.SettingsStore
import tide.data.LyricsStore
import tide.data.MusicError
import tide.model.Lyrics
import tide.model.Track
import tide.platform.BackgroundTime
import tide.platform.NetworkWatch
import kotlin.concurrent.Volatile
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

/**
 * Whole songs, kept in Application Support and out of iCloud backup, fetched one at a time.
 *
 * A song arrives in pieces, so one cut off by a lost connection or by iOS suspending the app
 * continues where it stopped. Stream addresses are never written down.
 */
@OptIn(ExperimentalForeignApi::class)
class IosDownloads(
    private val resolver: StreamResolver,
    private val settings: SettingsStore,
    private val network: NetworkWatch,
    private val lyrics: LyricsStore? = null,
    private val findLyrics: suspend (Track) -> Lyrics? = { null },
    private val directory: Path = defaultDirectory(),
    private val pieceBytes: Long = 1L shl 20,
) : Downloads {
    /** How the first versions kept the list, in one file. Read once, then replaced. */
    @Serializable
    private data class OldEntry(val track: Track, val status: DownloadStatus = DownloadStatus.Queued, val totalBytes: Long = 0, val loudnessGainDb: Float? = null)

    private class HttpFailure(status: Long) : Exception("Download refused ($status)")

    private val files = FileSystem.SYSTEM
    private val index = DownloadIndex(files, directory)
    /** Songs noted since the whole list was last written. */
    private var noted = 0
    /** One at a time, so the list and its file never race. */
    private val single = Dispatchers.IO.limitedParallelism(1)
    private val scope = CoroutineScope(SupervisorJob() + single)
    private val wake = Channel<Unit>(Channel.CONFLATED)
    private val awake = BackgroundTime("Download")
    private val session = NSURLSession.sessionWithConfiguration(
        // Ephemeral: nothing about a request reaches the disk.
        NSURLSessionConfiguration.ephemeralSessionConfiguration.apply {
            timeoutIntervalForRequest = 30.0
            HTTPShouldSetCookies = false
            HTTPCookieStorage = null
        },
    )
    private val activeObserver: Any

    @Volatile private var entries: List<SavedDownload> = emptyList()
    private var working: Pair<String, Job>? = null
    private val mutableItems = MutableStateFlow<List<Download>>(emptyList())
    override val items: StateFlow<List<Download>> = mutableItems.asStateFlow()

    init {
        attempt { files.createDirectories(directory) }
        NSURL.fileURLWithPath(directory.toString(), isDirectory = true)
            .setResourceValue(true, forKey = NSURLIsExcludedFromBackupKey, error = null)
        val saved = index.read { files.metadataOrNull(song(it))?.size ?: 0 }
        entries = (saved + old(saved)).map { entry ->
            val whole = files.exists(song(entry.track.videoId))
            when {
                entry.status == DownloadStatus.Done && whole -> entry
                entry.status == DownloadStatus.Failed -> entry
                else -> entry.copy(status = DownloadStatus.Queued)
            }
        }
        show()
        scope.launch {
            // The old list may go once the new one is on the disk.
            if (files.exists(oldList) && saveAll()) attempt { files.delete(oldList) }
        }
        activeObserver = NSNotificationCenter.defaultCenter.addObserverForName(
            UIApplicationDidBecomeActiveNotification, `object` = null, queue = null,
        ) { wake.trySend(Unit) }
        scope.launch {
            combine(settings.settings.map { it.downloadOnWifiOnly }, network.state) { wifiOnly, now -> wifiOnly to now }
                .distinctUntilChanged()
                .collect {
                    // Left Wi-Fi part-way: stop now, and continue when it is back.
                    if (!allowed()) working?.second?.cancel()
                    wake.trySend(Unit)
                }
        }
        scope.launch { work() }
    }

    override fun add(tracks: List<Track>) {
        scope.launch {
            val wanted = tracks.distinctBy { it.videoId }
            val ids = wanted.map { it.videoId }.toSet()
            // Asking again for a failed song continues it, keeping the pieces it has.
            val kept = entries.map {
                if (it.status == DownloadStatus.Failed && it.track.videoId in ids) it.copy(status = DownloadStatus.Queued, reason = null) else it
            }
            val known = kept.map { it.track.videoId }.toSet()
            save(kept + wanted.filter { it.videoId !in known }.map { SavedDownload(it.copy(setVideoId = null, recommended = false), quality = settings.settings.value.audio.quality) })
            wake.trySend(Unit)
        }
    }

    override fun remove(videoIds: Set<String>) {
        scope.launch {
            save(entries.filter { it.track.videoId !in videoIds })
            working?.let { (id, job) -> if (id in videoIds) { job.cancel(); job.join() } }
            videoIds.forEach { id ->
                // Re-added while its job was stopping: those files are wanted again.
                if (entries.any { it.track.videoId == id }) return@forEach
                attempt { files.delete(song(id), mustExist = false) }
                attempt { files.delete(part(id), mustExist = false) }
                lyrics?.delete(id)
            }
            // A full disk refused the shorter list, but there is room for it now.
            if (noted > 0) saveAll()
        }
    }

    /** AVPlayer keeps its stream buffer to itself and drops it after each song: no cache to count. */
    override suspend fun usage(): Pair<Long, Long> = withContext(single) {
        files.listOrNull(directory).orEmpty().sumOf { files.metadataOrNull(it)?.size ?: 0 } to 0L
    }

    override suspend fun clearCache() = Unit

    /** The finished download, for the audio engine. Safe from any thread. */
    fun localAudio(videoId: String): LocalAudio? = entries
        .firstOrNull { it.track.videoId == videoId && it.status == DownloadStatus.Done }
        ?.let { LocalAudio(song(videoId).toString(), it.gainDb) }
        ?.takeIf { files.exists(it.path.toPath()) }

    /**
     * For tests: what a relaunch does to the old instance. Ended processes write nothing more, so this waits for
     * the write under way. Without that it could replace the list while the next instance reads it.
     */
    internal fun close() {
        NSNotificationCenter.defaultCenter.removeObserver(activeObserver)
        scope.cancel()
        session.invalidateAndCancel()
        runBlocking { scope.coroutineContext.job.join() }
    }

    // The queue

    private fun allowed() = network.state.value.let { it.online && !(it.cellular && settings.settings.value.downloadOnWifiOnly) }

    private suspend fun work() {
        while (true) {
            val entry = entries.firstOrNull { it.status == DownloadStatus.Queued }
            if (entry == null || !allowed()) {
                if (noted > 0) saveAll()
                awake.hold(false)
                wake.receive()
                continue
            }
            awake.hold(true)
            val id = entry.track.videoId
            var pauseMs = 0L
            val job = scope.launch {
                try {
                    change(id) { it.copy(status = DownloadStatus.Downloading) }
                    download(id)
                    fetchLyrics(id)
                } catch (e: CancellationException) {
                    change(id) { if (it.status == DownloadStatus.Done) it else it.copy(status = DownloadStatus.Queued) }
                    throw e
                } catch (e: MusicError.Offline) {
                    change(id) { it.copy(status = DownloadStatus.Queued) }
                    pauseMs = 60_000
                } catch (e: MusicError.RateLimited) {
                    // Lyrics may be what was refused; the song itself is safe then.
                    change(id) { if (it.status == DownloadStatus.Done) it else it.copy(status = DownloadStatus.Queued) }
                    pauseMs = (e.retryAfterSeconds ?: 60).coerceAtLeast(1) * 1000L
                } catch (e: Throwable) {
                    change(id) { it.copy(status = DownloadStatus.Failed, reason = reason(e)) }
                    note(id)
                }
            }
            working = id to job
            job.join()
            working = null
            if (pauseMs > 0) {
                awake.hold(false)
                withTimeoutOrNull(pauseMs) { wake.receive() }
            }
        }
    }

    private suspend fun download(id: String) {
        try {
            fetch(id, fresh = false)
        } catch (e: HttpFailure) {
            // Most likely an address that expired while the queue waited.
            fetch(id, fresh = true)
        }
        files.atomicMove(part(id), song(id))
        change(id) { it.copy(status = DownloadStatus.Done) }
        note(id)
    }

    /** Asked once for each song; without an answer it has none offline. Only being told to wait matters to the queue. */
    private suspend fun fetchLyrics(id: String) {
        val store = lyrics ?: return
        val track = entries.firstOrNull { it.track.videoId == id }?.track ?: return
        try {
            val found = withTimeoutOrNull(LYRICS_MS) { findLyrics(track) } ?: return
            if (entries.any { it.track.videoId == id }) store.write(id, found)
        } catch (e: CancellationException) {
            throw e
        } catch (e: MusicError.RateLimited) {
            throw e
        } catch (_: Exception) {
        }
    }

    private fun reason(error: Throwable): String? = when (error) {
        is MusicError -> error.message
        is okio.IOException -> "Your phone is out of storage"
        else -> null
    }

    private suspend fun fetch(id: String, fresh: Boolean) {
        val info = resolver.resolve(id, settings.settings.value.audio.quality, setOf("audio/mp4"), fresh)
        val url = NSURL.URLWithString(info.url) ?: throw MusicError.Unexpected("Unusable stream address")
        change(id) { it.copy(gainDb = info.loudnessGainDb) }
        var have = files.metadataOrNull(part(id))?.size ?: 0
        val expected = entries.firstOrNull { it.track.videoId == id }?.length ?: 0
        if (have > 0 && (expected == 0L || have > expected || info.contentLength.let { it != null && it != expected })) {
            files.delete(part(id))
            have = 0
        }
        while (true) {
            val piece = request(url, info.headers, have)
            if (have > 0 && piece.total != entries.firstOrNull { it.track.videoId == id }?.length) {
                // The song changed format between pieces; joining them would be noise.
                files.delete(part(id))
                have = 0
                change(id) { it.copy(length = 0) }
                continue
            }
            if (piece.start != have || piece.bytes.isEmpty()) throw HttpFailure(piece.status)
            if (have == 0L) {
                // On disk before the bytes are, or nobody would know later what they belong to.
                change(id) { it.copy(length = piece.total) }
                note(id)
            }
            files.appendingSink(part(id)).buffer().use { it.write(piece.bytes) }
            have += piece.bytes.size
            show()
            if (have >= piece.total) return
        }
    }

    private class Piece(val status: Long, val start: Long, val total: Long, val bytes: ByteArray)

    private suspend fun request(url: NSURL, headers: Map<String, String>, from: Long): Piece {
        val request = NSMutableURLRequest(uRL = url)
        headers.forEach { (name, value) -> request.setValue(value, forHTTPHeaderField = name) }
        request.setValue("bytes=$from-${from + pieceBytes - 1}", forHTTPHeaderField = "Range")
        request.setAllowsCellularAccess(!settings.settings.value.downloadOnWifiOnly)
        return suspendCancellableCoroutine { waiting ->
            val task = session.dataTaskWithRequest(request) { data, response, error ->
                val http = response as? NSHTTPURLResponse
                val status = http?.statusCode ?: 0
                val body = data?.toByteArray() ?: ByteArray(0)
                val range = http?.valueForHTTPHeaderField("Content-Range")?.let(contentRange::find)?.groupValues
                when {
                    !waiting.isActive -> Unit
                    error != null -> waiting.resumeWithException(error.toMusicError("Download failed"))
                    status == 429L -> waiting.resumeWithException(MusicError.RateLimited(null))
                    status == 206L && range != null -> waiting.resume(Piece(status, range[1].toLong(), range[2].toLong(), body))
                    // No ranges here: this is the whole song, which only helps from the start.
                    status == 200L && from == 0L -> waiting.resume(Piece(status, 0, body.size.toLong(), body))
                    else -> waiting.resumeWithException(HttpFailure(status))
                }
            }
            waiting.invokeOnCancellation { task.cancel() }
            task.resume()
        }
    }

    // The list and its file

    /** In memory only; [note] and [saveAll] put it on the disk. */
    private fun change(id: String, edit: (SavedDownload) -> SavedDownload) {
        val new = entries.map { if (it.track.videoId == id) edit(it) else it }
        if (new == entries) return
        entries = new
        show()
    }

    private fun save(new: List<SavedDownload>) {
        entries = new
        show()
        saveAll()
    }

    /** What happened to one song, without writing the whole list again. */
    private fun note(id: String) {
        val song = entries.firstOrNull { it.track.videoId == id } ?: return
        if (++noted >= NOTES) saveAll() else index.note(song)
    }

    /** A full disk refuses the file. The list goes on in memory, and the next note tries again. */
    private fun saveAll(): Boolean = index.write(entries).also { noted = if (it) 0 else NOTES }

    private val oldList get() = directory / "downloads.json"

    private fun old(saved: List<SavedDownload>): List<SavedDownload> {
        val known = saved.map { it.track.videoId }.toSet()
        return JsonFile(files, oldList, ListSerializer(OldEntry.serializer())).read().orEmpty().filter { it.track.videoId !in known }
            .map { SavedDownload(it.track, it.status, settings.settings.value.audio.quality, length = it.totalBytes, gainDb = it.loudnessGainDb) }
    }

    /** For disk work outside a download: an exception there would end the app. */
    private inline fun attempt(work: () -> Unit) { try { work() } catch (_: Exception) { } }

    private fun show() {
        mutableItems.value = entries.map { entry ->
            val progress = when {
                entry.status == DownloadStatus.Done -> 1f
                entry.length == 0L -> 0f
                else -> (files.metadataOrNull(part(entry.track.videoId))?.size ?: 0).toFloat() / entry.length
            }
            Download(entry.track, entry.status, progress.coerceIn(0f, 1f), entry.reason)
        }
    }

    private fun song(id: String) = directory / "${safe(id)}.m4a"
    private fun part(id: String) = directory / "${safe(id)}.part"
    private fun safe(id: String) = id.map { if (it.isLetterOrDigit() || it == '-' || it == '_') it.toString() else "%${it.code.toString(16)}" }.joinToString("")

    internal companion object {
        /** Two for each song, so the whole list is written about once in twenty songs. */
        private const val NOTES = 40
        private const val LYRICS_MS = 20_000L
        private val contentRange = Regex("bytes (\\d+)-\\d+/(\\d+)")

        fun defaultDirectory(): Path {
            val support = NSSearchPathForDirectoriesInDomains(NSApplicationSupportDirectory, NSUserDomainMask, true).first() as String
            return support.toPath() / "Downloads"
        }
    }
}

@OptIn(ExperimentalForeignApi::class)
internal fun NSData.toByteArray(): ByteArray {
    val bytes = ByteArray(length.toInt())
    if (bytes.isNotEmpty()) bytes.usePinned { memcpy(it.addressOf(0), this.bytes, length) }
    return bytes
}
