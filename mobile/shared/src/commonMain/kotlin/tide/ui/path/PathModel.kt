package tide.ui.path

import androidx.compose.runtime.Stable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import tide.data.PathFinder
import tide.data.Stop
import tide.data.cleanTitle
import tide.model.Track
import tide.ui.state.TideUi
import tide.ui.theme.stableSeed
import kotlin.random.Random

/** The way from one song to another: on its way, found, or not there. */
@Stable
internal class PathModel(private val ui: TideUi, val from: Track, val to: Track) {
    private val finder = PathFinder(from, to, Random(stableSeed(from.videoId + to.videoId))) { ui.music.nearby(it) }
    var stops by mutableStateOf<List<Stop>?>(null); private set
    /** How far the search has come from either end, its own song first. */
    var near by mutableStateOf(listOf(from)); private set
    var far by mutableStateOf(listOf(to)); private set
    var looking by mutableStateOf(false); private set
    var error by mutableStateOf<Throwable?>(null); private set
    /** Counts the ways that were found, so that each can come in anew. */
    var turn by mutableStateOf(0); private set
    private var job: Job? = null

    val title = "${from.cleanTitle} to ${to.cleanTitle}"
    val songs get() = stops.orEmpty().map { it.track }
    val missing get() = stops == null && !looking && error == null && job != null

    /** A path that is playing already, after a restart: its songs are in the queue. */
    fun adopt(songs: List<Track>) { if (this.songs.map { it.videoId } != songs.map { it.videoId } && songs.size >= 2) { stops = songs.map { Stop(it) }; turn++ }; if (job == null) job = Job().apply { complete() } }

    fun ensure() { if (job == null) look(false) }

    /** With [another] the way that is there stays until a different one was found. */
    fun look(another: Boolean) {
        if (looking) return
        looking = true; error = null
        job = ui.scope.launch {
            try {
                val found = finder.find(another) { a, b -> near = a; far = b }
                if (found != null) { stops = found; turn++ } else if (stops != null) ui.say("There's no other way between these two")
            } catch (e: CancellationException) { throw e } catch (e: Throwable) {
                if (stops == null) error = e else ui.say("Couldn't look for another way. Try again.")
            } finally { looking = false }
        }
    }
}
