package tide.ui.experiments

import androidx.compose.runtime.Stable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import tide.data.cleanTitle
import tide.data.listenerKey
import tide.model.CardKind
import tide.model.Track
import tide.ui.state.TideUi
import tide.ui.state.toTrack
import kotlin.random.Random

/** One song to taste, and [why] it is here. */
internal class Taste(val track: Track, val why: String)

/**
 * Songs the listener hasn't played yet, from the radios of songs they have, each started at its chorus.
 * What they like or queue on the way brings more of the same.
 */
@Stable
internal class DipModel(private val ui: TideUi, private val scope: CoroutineScope, private val random: Random = Random.Default) {
    var pages by mutableStateOf<List<Taste>>(emptyList()); private set
    var error by mutableStateOf<Throwable?>(null); private set
    /** There is nothing to begin from, or nothing new was found near it. */
    var dry by mutableStateOf(false); private set

    private var seeds = ArrayDeque<Pair<Track, String>>()
    private val known = HashSet<String>()
    private val names = HashSet<String>()
    private var growing: Job? = null
    private var tasting: Job? = null
    private var at = 0

    init { grow() }

    fun retry() { error = null; dry = false; grow() }

    /** Fetches more once the end is near. */
    private fun grow() {
        if (growing?.isActive == true || dry) return
        growing = scope.launch {
            try {
                if (pages.isEmpty() && seeds.isEmpty()) gather()
                while (pages.size - at < AHEAD) {
                    val (seed, why) = seeds.removeFirstOrNull() ?: break
                    val found = near(seed, EACH)
                    pages = pages + found.map { Taste(it, why) }
                    // It leads on from what it found, so the water only ends when YouTube Music has nothing new.
                    found.randomOrNull(random)?.let { seeds.addLast(it to why) }
                }
                if (pages.isEmpty()) dry = true
            } catch (e: CancellationException) {
                throw e
            } catch (e: Throwable) {
                // While there is something left to hear, the next song tries again.
                seeds.clear()
                if (pages.isEmpty()) error = e else pages.randomOrNull(random)?.let { seeds.addLast(it.track to it.why) }
            }
        }
    }

    /** What the listener plays most, or else what Home and Explore offer. */
    private suspend fun gather() {
        val plays = ui.graph.listening?.plays(listenerKey(ui.graph.session.account.value)).orEmpty()
        plays.forEach { known += it.track.videoId; names += name(it.track) }
        val loved = plays.groupBy { it.track.videoId }.values.sortedByDescending { it.size }.take(24).map { it.last().track }
        // One song for each artist, so that a week with one album doesn't fill the whole Dip.
        val mine = loved.distinctBy { it.artist }.shuffled(random).take(SEEDS).map { it to "Because you play ${it.cleanTitle}" }
        seeds.addAll(mine)
        if (mine.size >= 3) return
        val home = ui.home.shelves.items.ifEmpty { ui.music.home().items }
        val offered = home.flatMap { it.cards }.filter { it.kind == CardKind.Song }
        seeds.addAll(offered.shuffled(random).take(SEEDS).map { it.toTrack().let { t -> t to "Near ${t.cleanTitle}" } })
        if (seeds.isNotEmpty()) return
        seeds.addAll(ui.music.explore().shelves.flatMap { it.cards }.filter { it.kind == CardKind.Song }.shuffled(random).take(SEEDS).map { it.toTrack().let { t -> t to "Near ${t.cleanTitle}" } })
    }

    private suspend fun near(seed: Track, most: Int): List<Track> {
        known += seed.videoId; names += name(seed)
        return ui.music.radio(seed.videoId).filter { it.videoId !in known && name(it) !in names }.distinctBy { it.artist }.take(most)
            .onEach { known += it.videoId; names += name(it) }
    }

    /** The same song is often there twice, as a recording and as a video. */
    private fun name(track: Track) = (track.cleanTitle + track.artists.firstOrNull()?.name.orEmpty()).lowercase().filter { it.isLetterOrDigit() }

    /** Plays the song on page [index] from its chorus, and gets the one after it ready. */
    fun taste(index: Int) {
        val page = pages.getOrNull(index) ?: return
        at = index
        tasting?.cancel()
        tasting = scope.launch {
            val after = pages.getOrNull(index + 1)?.track
            val from = hook(page.track)
            ui.player.sample(listOfNotNull(page.track, after), from)
            if (after != null) ui.lyrics(after).ensure()
        }
        grow()
    }

    private suspend fun hook(track: Track): Long {
        val words = ui.lyrics(track)
        words.ensure()
        // The music shouldn't wait long for its words.
        withTimeoutOrNull(WORDS_MS) { words.settle() }
        return hookOf(words.value?.lyrics, (track.durationSeconds ?: 0) * 1000L)
    }

    /** More like [track], soon: after the song that is already being made ready. */
    fun more(track: Track, why: String) {
        scope.launch {
            val found = try { near(track, 3) } catch (e: CancellationException) { throw e } catch (_: Throwable) { return@launch }
            val spot = (at + 2).coerceAtMost(pages.size)
            pages = pages.take(spot) + found.map { Taste(it, why) } + pages.drop(spot)
        }
    }

    private companion object {
        const val SEEDS = 8
        const val EACH = 3
        const val AHEAD = 6
        const val WORDS_MS = 1_500L
    }
}
