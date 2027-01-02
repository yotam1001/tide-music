package tide.ui.moments

import androidx.compose.runtime.Stable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.launch
import tide.data.Moment
import tide.data.cleanTitle
import tide.data.lineIn
import tide.data.listenerKey
import tide.data.partAround
import tide.model.Lyrics
import tide.model.Track
import tide.player.Part
import tide.ui.state.TideUi
import tide.ui.state.songUrl
import tide.ui.state.time

internal const val MOMENTS = "Your moments"

/** The parts of songs the listener kept, and the one that is being trimmed in the player. */
@Stable
internal class MomentsModel(private val ui: TideUi) {
    private val store = ui.graph.moments
    val on get() = store != null
    /** The newest first. Null until they are read. */
    var all by mutableStateOf<List<Moment>?>(null); private set
    /** The one whose ends can be moved on the player's seek line. */
    var editing by mutableStateOf<Moment?>(null); private set
    /** Counts what was kept with a gesture, so that the cover can answer each time. */
    var marked by mutableStateOf(0); private set
    /** Whether [editing] was there before, and was only found again. */
    var old by mutableStateOf(false); private set

    private val who get() = listenerKey(ui.graph.session.account.value)

    init {
        if (store != null) ui.scope.launch { combine(ui.graph.session.account, store.changes) { account, _ -> listenerKey(account) }.collectLatest { all = store.all(it) } }
    }

    fun of(track: Track) = all.orEmpty().filter { it.track.videoId == track.videoId }

    /** "This part": keeps what is playing around now. Inside a part that is kept already, it takes that one up again. */
    fun mark() {
        val store = store ?: return
        val now = ui.now.value
        val track = now.track ?: return
        val at = ui.position()
        marked++
        if (ui.graph.settings.settings.value.momentHints > 0) ui.graph.settings.update { it.copy(momentHints = 0) }
        of(track).firstOrNull { at in it.fromMs..it.toMs }?.let { old = true; editing = it; return }
        old = false
        val words = ui.lyrics(track)
        fun caught(lyrics: Lyrics?, id: Long): Moment { val part = partAround(lyrics, at, now.durationMs); return Moment(id, track.copy(setVideoId = null, recommended = false), part.first, part.last, lineIn(lyrics, part, at)) }
        val first = caught(words.value?.lyrics, maxOf(ui.clock.now(), (all.orEmpty().maxOfOrNull { it.id } ?: 0) + 1))
        editing = first
        val mine = who
        ui.scope.launch {
            store.keep(mine, first)
            if (words.value == null) {
                // The words come a moment later; the part then takes their edges, unless the listener was quicker.
                words.ensure(); words.settle()
                val better = caught(words.value?.lyrics, first.id)
                if (better != first && mine == who && all.orEmpty().any { it == first }) { store.keep(mine, better); if (editing == first) editing = better }
            }
        }
    }

    fun edit(moment: Moment?) { old = true; editing = moment }
    fun done() { editing = null }

    fun trim(moment: Moment, from: Long, to: Long, lyrics: Lyrics?) {
        val line = if (moment.line.isNotEmpty() && lyrics?.lines?.any { it.text.trim() == moment.line && (it.startMs ?: -1) in from - 500..to } == true) moment.line else lineIn(lyrics, from..to, from).ifEmpty { if (lyrics == null) moment.line else "" }
        val next = moment.copy(fromMs = from, toMs = to, line = line)
        if (editing?.id == moment.id) editing = next
        val store = store ?: return; val mine = who
        ui.scope.launch { store.keep(mine, next) }
    }

    fun remove(moment: Moment) {
        val store = store ?: return; val mine = who
        if (editing?.id == moment.id) editing = null
        ui.scope.launch { store.remove(mine, moment.id) }
        ui.say("Moment removed", "Undo") { ui.scope.launch { store.keep(mine, moment) } }
    }

    val playing get() = ui.queue.value.contextTitle == MOMENTS

    /** All of them one after another, beginning at [index]. */
    fun play(list: List<Moment>, index: Int = 0) {
        // In a Jam everyone would be thrown from song to song, and each phone would have to load them all in time.
        if (ui.graph.jams?.state?.value?.active == true) return ui.say("Moments don't play in a Jam. Leave it first.")
        ui.player.playParts(list.map { Part(it.track, it.fromMs, it.toMs) }, index, MOMENTS)
    }

    fun share(moment: Moment) = ui.graph.platform.share(text(moment))
    fun share(list: List<Moment>) = ui.graph.platform.share(MOMENTS + "\n\n" + list.take(40).joinToString("\n\n", transform = ::text))

    private fun text(moment: Moment) = listOfNotNull(
        moment.line.takeIf { it.isNotEmpty() }?.let { "\u201C$it\u201D" },
        "${moment.track.cleanTitle}, ${moment.track.artist}, from ${time(moment.fromMs)} to ${time(moment.toMs)}",
        "${moment.track.songUrl()}&t=${moment.fromMs / 1000}",
    ).joinToString("\n")
}
