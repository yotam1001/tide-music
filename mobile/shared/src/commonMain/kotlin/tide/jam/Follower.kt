package tide.jam

import kotlin.math.abs

internal sealed interface Action {
    data class Load(val video: String, val generation: Long) : Action
    data class Pause(val on: Boolean) : Action
    data class Seek(val ms: Long) : Action
}

/** This phone's player, as the follower needs to see it. */
internal data class Local(
    val generation: Long = 0,
    val positionMs: Long = 0,
    val durationMs: Long = 0,
    val paused: Boolean = false,
    val ready: Boolean = false,
)

/**
 * Decides how a guest stays with its host. The same rules as experiments/jam/src/sync.rs: seek when
 * more than 350 ms away, at most every three seconds; pause for a stale host or a lost connection.
 * Times are local monotonic milliseconds.
 */
internal class Follower(startAfter: Long = 0) {
    private var active = true
    private var current: Pair<Long, String>? = null
    private var generation = startAfter
    private var revision = 0L
    private var lastGood: Long? = null
    private var lastCorrection: Long? = null
    private var initialSeek = false

    /** Whether this view may describe the queue on screen. */
    fun accepts(view: View, rttMs: Long): Boolean =
        active && rttMs <= MAX_RTT_MS && view.ageMs + rttMs / 2 < STALE_MS && view.timeline != null && view.timeline.revision >= revision

    fun disconnect(): List<Action> {
        active = false
        current = null
        return listOf(Action.Pause(true))
    }

    fun networkFailure(local: Local, now: Long): List<Action> =
        if (active && !local.paused && lastGood.let { it == null || now - it >= GRACE_MS }) listOf(Action.Pause(true)) else emptyList()

    fun decide(view: View, rttMs: Long, local: Local, now: Long): List<Action> {
        view.validate()
        fun hush() = if (local.paused) emptyList() else listOf(Action.Pause(true))
        if (!active) return emptyList()
        if (rttMs > MAX_RTT_MS) return networkFailure(local, now)
        val remote = view.timeline ?: return hush()
        if (remote.revision < revision) return networkFailure(local, now)
        if (view.ageMs + rttMs / 2 >= STALE_MS) return hush()
        revision = remote.revision
        lastGood = now
        val play = remote.playId to remote.queue[remote.index]
        if (current != play) {
            if (generation == Long.MAX_VALUE) throw BadJam("Jam generation exhausted")
            generation++
            current = play
            lastCorrection = null
            initialSeek = true
            return listOf(Action.Load(play.second, generation), Action.Pause(true))
        }
        if (local.generation != generation) return emptyList()
        if (!local.ready) return if (remote.loading || remote.paused) hush() else emptyList()
        if (remote.loading) return hush()
        val target = remote.positionMs + if (remote.paused) 0 else view.ageMs + rttMs / 2
        if (target > MAX_POSITION_MS) throw BadJam("Jam position out of bounds")
        // A shorter copy of the song must not be sent to its end over and over.
        if (local.durationMs < 100 || target >= local.durationMs - 100) return hush()
        return buildList {
            if (initialSeek || (abs(target - local.positionMs) > DRIFT_MS && lastCorrection.let { it == null || now - it >= CORRECTION_GAP_MS })) {
                add(Action.Seek(target))
                lastCorrection = now
                initialSeek = false
            }
            if (local.paused != remote.paused) add(Action.Pause(remote.paused))
        }
    }

    private companion object {
        const val MAX_RTT_MS = 2_000L
        const val GRACE_MS = 3_000L
        const val DRIFT_MS = 350L
        const val CORRECTION_GAP_MS = 3_000L
    }
}
