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
import kotlinx.coroutines.launch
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
import tide.data.MusicError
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
    private val directory: Path = defaultDirectory(),
    private val pieceBytes: Long = 1L shl 20,
) : Downloads {
    @Serializable
    private data class Entry(
        val track: Track,
        val status: DownloadStatus = DownloadStatus.Queued,
        /** Size of the whole song once known. A different size on resuming means another format. */
        val totalBytes: Long = 0,
        val loudnessGainDb: Float? = null,
    )

    private class HttpFailure(status: Long) : Exception("Download refused ($status)")

    private val files = FileSystem.SYSTEM
    private val manifest = JsonFile(files, directory / "downloads.json", ListSerializer(Entry.serializer()))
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

    @Volatile private var entries: List<Entry> = emptyList()
    private var working: Pair<String, Job>? = null
    private val mutableItems = MutableStateFlow<List<Download>>(emptyList())
    override val items: StateFlow<List<Download>> = mutableItems.asStateFlow()

    init {
        attempt { files.createDirectories(directory) }
        NSURL.fileURLWithPath(directory.toString(), isDirectory = true)
            .setResourceValue(true, forKey = NSURLIsExcludedFromBackupKey, error = null)
        entries = manifest.read().orEmpty().map { entry ->
            val whole = files.exists(song(entry.track.videoId))
            when {
                entry.status == DownloadStatus.Done && whole -> entry
                entry.status == DownloadStatus.Failed -> entry
                else -> entry.copy(status = DownloadStatus.Queued)
            }
        }
        show()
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
                if (it.status == DownloadStatus.Failed && it.track.videoId in ids) it.copy(status = DownloadStatus.Queued) else it
            }
            val known = kept.map { it.track.videoId }.toSet()
            save(kept + wanted.filter { it.videoId !in known }.map { Entry(it.copy(setVideoId = null, recommended = false)) })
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
            }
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
        ?.let { LocalAudio(song(videoId).toString(), it.loudnessGainDb) }
        ?.takeIf { files.exists(it.path.toPath()) }

    /** For tests: what a relaunch does to the old instance. */
    internal fun close() {
        NSNotificationCenter.defaultCenter.removeObserver(activeObserver)
        scope.cancel()
        session.invalidateAndCancel()
    }

    // The queue

    private fun allowed() = network.state.value.let { it.online && !(it.cellular && settings.settings.value.downloadOnWifiOnly) }

    private suspend fun work() {
        while (true) {
            val entry = entries.firstOrNull { it.status == DownloadStatus.Queued }
            if (entry == null || !allowed()) {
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
                } catch (e: CancellationException) {
                    change(id) { it.copy(status = DownloadStatus.Queued) }
                    throw e
                } catch (e: MusicError.Offline) {
                    change(id) { it.copy(status = DownloadStatus.Queued) }
                    pauseMs = 60_000
                } catch (e: MusicError.RateLimited) {
                    change(id) { it.copy(status = DownloadStatus.Queued) }
                    pauseMs = (e.retryAfterSeconds ?: 60).coerceAtLeast(1) * 1000L
                } catch (e: Throwable) {
                    change(id) { it.copy(status = DownloadStatus.Failed) }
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
    }

    private suspend fun fetch(id: String, fresh: Boolean) {
        val info = resolver.resolve(id, settings.settings.value.audio.quality, setOf("audio/mp4"), fresh)
        val url = NSURL.URLWithString(info.url) ?: throw MusicError.Unexpected("Unusable stream address")
        change(id) { it.copy(loudnessGainDb = info.loudnessGainDb) }
        var have = files.metadataOrNull(part(id))?.size ?: 0
        val expected = entries.firstOrNull { it.track.videoId == id }?.totalBytes ?: 0
        if (have > 0 && (expected == 0L || have > expected || info.contentLength.let { it != null && it != expected })) {
            files.delete(part(id))
            have = 0
        }
        while (true) {
            val piece = request(url, info.headers, have)
            if (have > 0 && piece.total != entries.firstOrNull { it.track.videoId == id }?.totalBytes) {
                // The song changed format between pieces; joining them would be noise.
                files.delete(part(id))
                have = 0
                change(id) { it.copy(totalBytes = 0) }
                continue
            }
            if (piece.start != have || piece.bytes.isEmpty()) throw HttpFailure(piece.status)
            if (have == 0L) change(id) { it.copy(totalBytes = piece.total) }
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

    private fun change(id: String, edit: (Entry) -> Entry) {
        val new = entries.map { if (it.track.videoId == id) edit(it) else it }
        if (new != entries) save(new)
    }

    /** A full disk refuses the file. The list goes on in memory, and the next change tries again. */
    private fun save(new: List<Entry>) {
        entries = new
        show()
        manifest.write(new)
    }

    /** For disk work outside a download: an exception there would end the app. */
    private inline fun attempt(work: () -> Unit) { try { work() } catch (_: Exception) { } }

    private fun show() {
        mutableItems.value = entries.map { entry ->
            val progress = when {
                entry.status == DownloadStatus.Done -> 1f
                entry.totalBytes == 0L -> 0f
                else -> (files.metadataOrNull(part(entry.track.videoId))?.size ?: 0).toFloat() / entry.totalBytes
            }
            Download(entry.track, entry.status, progress.coerceIn(0f, 1f))
        }
    }

    private fun song(id: String) = directory / "${safe(id)}.m4a"
    private fun part(id: String) = directory / "${safe(id)}.part"
    private fun safe(id: String) = id.map { if (it.isLetterOrDigit() || it == '-' || it == '_') it.toString() else "%${it.code.toString(16)}" }.joinToString("")

    private companion object {
        val contentRange = Regex("bytes (\\d+)-\\d+/(\\d+)")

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
