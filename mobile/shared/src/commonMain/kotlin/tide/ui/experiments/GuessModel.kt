package tide.ui.experiments

import androidx.compose.runtime.Stable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import tide.data.cleanTitle
import tide.data.listenerKey
import tide.model.Track
import tide.player.DownloadStatus
import tide.ui.state.LIKED_ID
import tide.ui.state.TideUi
import kotlin.random.Random

/** A song to guess, hidden among three others. */
internal class Round(val song: Track, val answers: List<Track>)

/** How a round went. [afterMs] is how much of the song was heard; null when time ran out. */
internal class Guessed(val song: Track, val right: Boolean, val afterMs: Long?) { val points get() = if (right && afterMs != null) pointsAt(afterMs) else 0 }

/** A hundred points for knowing it at once, ten for knowing it just in time. */
internal fun pointsAt(heardMs: Long): Int = (100 - 90 * heardMs.coerceIn(0, ROUND_MS) / ROUND_MS).toInt()
internal const val ROUND_MS = 15_000L
internal const val ROUNDS = 10
/** With fewer songs the answers would repeat themselves. */
internal const val ENOUGH = 8

/** Up to [count] rounds out of [songs], no song twice. Each has one wrong answer by the same artist, where there is one. */
internal fun deal(songs: List<Track>, count: Int, random: Random): List<Round> {
    fun name(track: Track) = track.cleanTitle.lowercase()
    val known = songs.distinctBy { it.videoId }.distinctBy(::name)
    if (known.size < ENOUGH) return emptyList()
    return known.shuffled(random).take(count).map { song ->
        val others = known.filter { it !== song }.shuffled(random)
        val close = others.firstOrNull { it.artist == song.artist }
        Round(song, (listOfNotNull(close) + others.filter { it !== close }).take(3).plus(song).shuffled(random))
    }
}

/** The song as the lock screen, the car and a watch may show it: they would give the answer away. */
internal fun hidden(song: Track) = Track(song.videoId, "Guess the song", "Tide", durationSeconds = song.durationSeconds)

/** Ten songs the listener knows, each from its first second. The sooner they name it, the more it is worth. */
@Stable
internal class GuessModel(private val ui: TideUi, private val scope: CoroutineScope, private val random: Random = Random.Default) {
    var rounds by mutableStateOf<List<Round>?>(null); private set
    var error by mutableStateOf<Throwable?>(null); private set
    var at by mutableStateOf(0); private set
    /** What was chosen in this round; null while the song can still be guessed. */
    var answer by mutableStateOf<Track?>(null); private set
    var results by mutableStateOf<List<Guessed>>(emptyList()); private set
    var over by mutableStateOf(false); private set
    /** The best score before this game, and whether this one beat it. */
    var best by mutableStateOf(ui.graph.settings.settings.value.guessBest); private set
    var record by mutableStateOf(false); private set

    private var clock: Job? = null
    private var failures = 0
    private var known = emptyList<Track>()

    val round get() = rounds?.getOrNull(at)
    val revealed get() = results.size > at - skipped
    val points get() = results.sumOf { it.points }
    /** Rounds that were left out because their song didn't play. */
    var skipped by mutableStateOf(0); private set
    val last get() = at >= (rounds?.lastIndex ?: 0)

    init { begin() }

    fun begin() {
        error = null; over = false; record = false; results = emptyList(); answer = null; at = 0; skipped = 0; failures = 0
        best = ui.graph.settings.settings.value.guessBest
        scope.launch {
            try {
                if (known.size < ENOUGH) known = songs()
                rounds = deal(known, ROUNDS, random)
                play()
            } catch (e: CancellationException) { throw e } catch (e: Throwable) { error = e }
        }
    }

    /** What was played most comes first; the library fills up what is missing. */
    private suspend fun songs(): List<Track> {
        val plays = ui.graph.listening?.plays(listenerKey(ui.graph.session.account.value)).orEmpty()
        var found = plays.groupBy { it.track.videoId }.values.filter { it.size > 1 }.sortedByDescending { it.size }.take(POOL).map { it.last().track }
        found = found + ui.graph.downloads.items.value.filter { it.status == DownloadStatus.Done }.map { it.track }
        if (found.distinctBy { it.videoId }.size >= ROUNDS * 2) return found
        if (ui.graph.session.account.value != null) {
            val more = listOf<suspend () -> List<Track>>({ ui.music.playlist(LIKED_ID).tracks.items }, { ui.music.librarySongs().items })
            var trouble: Throwable? = null
            more.forEach { ask -> try { found = found + ask().take(POOL) } catch (e: CancellationException) { throw e } catch (e: Throwable) { trouble = e } }
            if (found.size < ENOUGH) trouble?.let { throw it }
        }
        return if (found.distinctBy { it.videoId }.size >= ENOUGH) found else found + plays.map { it.track }
    }

    private fun play() {
        val round = round ?: return
        val next = rounds?.getOrNull(at + 1)
        ui.player.sample(listOfNotNull(hidden(round.song), next?.let { hidden(it.song) }))
        clock?.cancel()
        clock = scope.launch {
            while (!revealed) {
                delay(50)
                val state = ui.player.state.value
                when {
                    // The song didn't play: nobody can be blamed for not knowing it.
                    state.error != null || state.current?.videoId != round.song.videoId -> { skip(); return@launch }
                    heard() >= ROUND_MS -> reveal(null)
                }
            }
        }
    }

    private fun skip() {
        if (++failures >= 3 || last) { if (results.isEmpty()) error = IllegalStateException("No song played") else finish(); return }
        skipped++; at++; play()
    }

    /** How much of this round's song has been heard. Loading takes nothing from the listener. */
    fun heard(): Long = if (ui.player.state.value.engine.buffering) 0 else ui.position()

    fun guess(track: Track) { if (!revealed && round != null) reveal(track) }

    private fun reveal(track: Track?) {
        val song = round?.song ?: return
        answer = track; failures = 0
        results = results + Guessed(song, track?.videoId == song.videoId, if (track == null) null else heard())
    }

    fun next() {
        if (!revealed) return
        if (last) return finish()
        answer = null; at++; play()
    }

    private fun finish() {
        clock?.cancel()
        over = true
        record = points > best
        if (record) ui.graph.settings.update { it.copy(guessBest = points) }
    }

    private companion object { const val POOL = 60 }
}
