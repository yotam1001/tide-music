@file:androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)

package tide.player

import android.content.Context
import android.content.Intent
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.os.SystemClock
import android.system.ErrnoException
import android.system.OsConstants
import androidx.media3.common.C
import androidx.media3.datasource.DataSpec
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import kotlinx.coroutines.runInterruptible
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import okio.Path.Companion.toOkioPath
import tide.SettingsStore
import tide.data.LyricsStore
import tide.data.MusicError
import tide.data.MusicService
import tide.model.Track

/** No room for another song. Nothing but free space helps, so this is not tried again by itself. */
private class NoSpace : IOException("No room left")

/** True also for the system's own refusal in the middle of a write. */
private fun Throwable.isNoSpace() = causes().any {
    it is NoSpace || it is ErrnoException && (it.errno == OsConstants.ENOSPC || it.errno == OsConstants.EDQUOT)
}

/**
 * Whole songs in the app's private storage, one at a time, in the order asked for. A half-finished
 * song continues from its last byte. Main thread only; the copying happens elsewhere.
 */
class AndroidDownloads internal constructor(
    private val context: Context,
    private val store: AudioStore,
    private val settings: SettingsStore,
    private val music: MusicService,
    private val lyrics: LyricsStore,
    private val scope: CoroutineScope,
) : Downloads {
    private val directory = downloadDirectory(context)
    private val index = DownloadIndex(okio.FileSystem.SYSTEM, directory.toOkioPath())
    /** Changes to the list reach the disk one by one, in the order they were made here. */
    private val disk = Dispatchers.IO.limitedParallelism(1)
    private val entries = LinkedHashMap<String, SavedDownload>()
    /** Songs noted since the whole list was last written. */
    private var noted = 0
    private var progress = 0f
    private var worker: Job? = null
    private var copying: Pair<String, Job>? = null
    private val backoff = Backoff(SystemClock::elapsedRealtime)
    private var wasAllowed = false
    private val connectivity = context.getSystemService(ConnectivityManager::class.java)

    private val _items = MutableStateFlow(emptyList<Download>())
    override val items: StateFlow<List<Download>> = _items.asStateFlow()
    private val _busy = MutableStateFlow(false)
    /** True while bytes are moving; the service shows itself for exactly this long. */
    internal val busy: StateFlow<Boolean> = _busy.asStateFlow()

    init {
        for (it in index.read { file(it).length() }) {
            val finished = it.status == DownloadStatus.Done || it.status == DownloadStatus.Failed
            entries[it.track.videoId] = if (finished) it else it.copy(status = DownloadStatus.Queued)
        }
        show()
        scope.launch { checkFiles() }
        connectivity.registerDefaultNetworkCallback(object : ConnectivityManager.NetworkCallback() {
            override fun onCapabilitiesChanged(network: Network, capabilities: NetworkCapabilities) { scope.launch { onConnection() } }
            override fun onLost(network: Network) { scope.launch { onConnection() } }
        })
        scope.launch {
            settings.settings.map { it.downloadOnWifiOnly }.distinctUntilChanged().collect {
                wasAllowed = allowed()
                wake()
            }
        }
    }

    /** Capabilities change many times a minute, with every step in signal strength; only a usable connection is news. */
    private fun onConnection() {
        val before = wasAllowed
        wasAllowed = allowed()
        if (wasAllowed && !before) wake()
    }

    /** Fetches again what the disk no longer holds whole. Hundreds of files, so not while the app opens. */
    private suspend fun checkFiles() {
        val done = entries.values.filter { it.status == DownloadStatus.Done }
        val damaged = withContext(Dispatchers.IO) {
            done.filterNot { file(it.track.videoId).length().let { size -> size > 0 && (it.length <= 0 || size == it.length) } }
        }.filter { entries[it.track.videoId] === it }
        if (damaged.isEmpty()) return
        for (it in damaged) entries[it.track.videoId] = it.copy(status = DownloadStatus.Queued)
        changed()
        wake()
    }

    internal fun saved(videoId: String): LocalSong? {
        val entry = entries[videoId]?.takeIf { it.status == DownloadStatus.Done } ?: return null
        return file(videoId).takeIf { it.exists() }?.let { LocalSong(it, entry.gainDb) }
    }

    override fun add(tracks: List<Track>) {
        for (track in tracks) {
            val known = entries[track.videoId]
            if (known == null) entries[track.videoId] = SavedDownload(track, quality = settings.settings.value.audio.quality)
            else if (known.status == DownloadStatus.Failed) entries[track.videoId] = known.copy(status = DownloadStatus.Queued, reason = null)
        }
        changed()
        wake()
    }

    override fun remove(videoIds: Set<String>) {
        val gone = videoIds.filter { entries.remove(it) != null }
        changed()
        scope.launch {
            copying?.takeIf { it.first in gone }?.second?.run { cancel(); join() }
            // Asked for again in the meantime: the bytes are of use.
            val unwanted = gone.filter { it !in entries }
            withContext(disk) { unwanted.forEach { file(it).delete(); part(it).delete() } }
            unwanted.forEach { if (it !in entries) lyrics.delete(it) }
            // A full disk refused the shorter list, but there is room for it now.
            if (noted >= NOTES) saveAll()
            wake()
        }
    }

    override suspend fun usage(): Pair<Long, Long> = withContext(Dispatchers.IO) {
        (directory.listFiles()?.sumOf { it.length() } ?: 0L) to store.bytes
    }

    override suspend fun clearCache() = withContext(Dispatchers.IO) { store.clear() }
    internal suspend fun trimCache() = withContext(Dispatchers.IO) { store.trim() }

    /** Carries on if there is something to do, and the connection and YouTube allow it. */
    internal fun wake() {
        if (worker?.isActive == true || next() == null) return
        if (!allowed() || backoff.leftMs > 0) return wakeLater()
        // Before the launch, which only runs later: the service and the job look at this at once.
        _busy.value = true
        worker = scope.launch {
            try {
                startService()
                while (allowed()) if (!download(next() ?: break)) break
            } finally {
                if (noted > 0) saveAll()
                _busy.value = false
            }
            if (next() != null) wakeLater()
        }
    }

    private fun wakeLater() {
        // So that the connection's return counts as one, even if its loss went unnoticed.
        wasAllowed = allowed()
        DownloadJob.schedule(context, settings.settings.value.downloadOnWifiOnly, backoff.leftMs)
    }

    private fun startService() {
        try {
            context.startForegroundService(Intent(context, DownloadService::class.java))
        } catch (_: IllegalStateException) {
            // Not allowed from the background. The copy goes on while the process lives and resumes later.
        }
    }

    private fun next() = entries.values.firstOrNull { it.status == DownloadStatus.Queued }?.track?.videoId

    /** Online as far as the system can tell, rather than merely joined to some network. */
    private fun reachable() =
        connectivity.getNetworkCapabilities(connectivity.activeNetwork)?.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED) == true

    private fun allowed(): Boolean {
        val network = connectivity.getNetworkCapabilities(connectivity.activeNetwork) ?: return false
        return network.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET) &&
            (!settings.settings.value.downloadOnWifiOnly || network.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_METERED))
    }

    /** False when it is better to stop for now. */
    private suspend fun download(videoId: String): Boolean {
        for (wait in RETRY_MS) {
            progress = 0f
            set(videoId) { it.copy(status = DownloadStatus.Downloading) }
            val job = scope.launch { copy(videoId) }
            // A job of its own, so that removing a song ends only that song.
            copying = videoId to job
            job.join()
            copying = null
            if (videoId !in entries) return true
            val error = failure.also { failure = null }
            val reason = error?.musicError()
            when {
                error == null && entries[videoId]?.status == DownloadStatus.Done -> {
                    backoff.worked()
                    val welcome = fetchLyrics(videoId)
                    delay(500)
                    return welcome
                }
                // Stopped by us: the connection was no longer one to use. It may be back already.
                error == null -> {
                    set(videoId) { it.copy(status = DownloadStatus.Queued) }
                    return allowed()
                }
                reason is MusicError.RateLimited || reason is MusicError.ServerTrouble -> {
                    set(videoId) { it.copy(status = DownloadStatus.Queued) }
                    backoff.refused((reason as? MusicError.RateLimited)?.retryAfterSeconds)
                    return false
                }
                error.isNoSpace() -> {
                    fail(videoId, "Your phone is out of storage")
                    return true
                }
                (reason != null && reason !is MusicError.Offline) || error !is IOException -> {
                    fail(videoId, reason?.message)
                    return true
                }
            }
            set(videoId) { it.copy(status = DownloadStatus.Queued) }
            delay(wait)
            if (!allowed()) return false
        }
        // Without a working connection it is not this song's fault, and the list waits for one.
        if (!reachable()) return false
        fail(videoId, "The connection kept failing")
        return true
    }

    private fun fail(videoId: String, reason: String?) {
        set(videoId) { it.copy(status = DownloadStatus.Failed, reason = reason) }
        note(videoId)
    }

    /** Asked once for each song; without an answer it has none offline. False when YouTube wants to be left alone. */
    private suspend fun fetchLyrics(videoId: String): Boolean {
        val track = entries[videoId]?.track ?: return true
        try {
            val found = withTimeoutOrNull(LYRICS_MS) { music.lyrics(track) }
            if (found != null && videoId in entries) lyrics.write(videoId, found)
        } catch (busy: MusicError.RateLimited) {
            backoff.refused(busy.retryAfterSeconds)
            return false
        } catch (stop: CancellationException) {
            throw stop
        } catch (_: Exception) {
        }
        return true
    }

    private var failure: Throwable? = null

    private suspend fun copy(videoId: String) {
        val entry = entries[videoId] ?: return
        try {
            val target = file(videoId)
            val part = part(videoId)
            withContext(Dispatchers.IO) {
                directory.mkdirs()
                if (directory.usableSpace < SPARE_BYTES) throw NoSpace()
                if (entry.format == null) part.delete()
                var seen: StreamInfo? = null
                val source = store.network { _, info, position ->
                    val expected = seen?.format ?: entry.format
                    if (position > 0 && info.format != expected) throw StreamChanged()
                    seen = info
                }
                try {
                    val have = part.length()
                    val left = runInterruptible { source.open(DataSpec.Builder().setUri(SongKey(videoId, entry.quality).uri).setPosition(have).build()) }
                    val length = if (left == C.LENGTH_UNSET.toLong()) -1 else have + left
                    if (left != C.LENGTH_UNSET.toLong() && left > directory.usableSpace) throw NoSpace()
                    withContext(Dispatchers.Main) {
                        set(videoId) { it.copy(format = seen?.format, length = length, gainDb = seen?.loudnessGainDb) }
                        // On disk before the bytes are, or nobody would know later what they belong to.
                        note(videoId)?.join()
                    }
                    FileOutputStream(part, true).use { out ->
                        val buffer = ByteArray(64 * 1024)
                        var done = have
                        var told = 0L
                        var checked = done
                        while (true) {
                            currentCoroutineContext().ensureActive()
                            val read = runInterruptible { source.read(buffer, 0, buffer.size) }
                            if (read == C.RESULT_END_OF_INPUT) break
                            out.write(buffer, 0, read)
                            done += read
                            val now = System.currentTimeMillis()
                            if (length > 0 && now - told > 400) {
                                told = now
                                withContext(Dispatchers.Main) { progress = done.toFloat() / length; show() }
                            }
                            if (done - checked > 1024 * 1024) {
                                checked = done
                                if (!allowed()) return@withContext
                            }
                        }
                        out.fd.sync()
                        if (length > 0 && done != length) throw IOException("The song was cut short")
                    }
                    target.delete()
                    if (!part.renameTo(target)) throw IOException("The song couldn't be saved")
                    withContext(Dispatchers.Main) {
                        set(videoId) { it.copy(status = DownloadStatus.Done) }
                        note(videoId)
                    }
                } catch (changed: StreamChanged) {
                    part.delete()
                    withContext(Dispatchers.Main) { set(videoId) { it.copy(format = null) } }
                    throw changed
                } finally {
                    source.close()
                }
            }
        } catch (error: Exception) {
            currentCoroutineContext().ensureActive()
            failure = error
        }
    }

    /** In memory only. What must outlive the process also goes to [note]. */
    private fun set(videoId: String, change: (SavedDownload) -> SavedDownload) {
        entries[videoId] = change(entries[videoId] ?: return)
        show()
    }

    /** Saves one song without the rest. */
    private fun note(videoId: String): Job? {
        val song = entries[videoId] ?: return null
        if (++noted >= NOTES) return saveAll()
        return scope.launch(disk) { index.note(song) }
    }

    private fun changed() {
        show()
        saveAll()
    }

    private fun saveAll(): Job {
        noted = 0
        val songs = entries.values.toList()
        return scope.launch(disk) { if (!index.write(songs)) withContext(Dispatchers.Main) { noted = NOTES } }
    }

    private fun show() {
        _items.value = entries.values.map {
            Download(it.track, it.status, when (it.status) {
                DownloadStatus.Done -> 1f
                DownloadStatus.Downloading -> progress
                else -> 0f
            }, it.reason)
        }
    }

    private fun file(videoId: String) = File(directory, "${name(videoId)}.audio")
    private fun part(videoId: String) = File(directory, "${name(videoId)}.part")
    private fun name(videoId: String) = if (SAFE.matches(videoId)) videoId else videoId.encodeToByteArray().joinToString("") { "%02x".format(it) }

    private companion object {
        val RETRY_MS = longArrayOf(3_000, 15_000, 30_000)
        val SAFE = Regex("[A-Za-z0-9_-]{1,64}")
        /** Two for each song, so the whole list is written about once in twenty songs. */
        const val NOTES = 40
        const val LYRICS_MS = 20_000L
        /** Left free for the phone itself, and for the files that go with a song. */
        const val SPARE_BYTES = 32L * 1024 * 1024
    }
}

/** Songs, their lyrics and the list of them, outside any backup. */
internal fun downloadDirectory(context: Context) = File(context.noBackupFilesDir, "downloads")
