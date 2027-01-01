package tide.player

import tide.data.MusicError

/**
 * How long to wait before looking a song's address up again after its [attempt]th failure, counted
 * from 1. Null when asking again cannot help, or would only add requests.
 */
internal fun retryDelayMs(error: MusicError, attempt: Int): Long? = when (error) {
    // Nothing leaves the phone without a connection, so this may wait for it as long as it takes.
    is MusicError.Offline -> ((attempt - 1) * 1_000L).coerceIn(0, 5_000)
    is MusicError.ServerTrouble -> if (attempt == 1) 3_000 else null
    else -> null
}

/** Keeps quiet after YouTube asked for it: as long as it said, and longer each time it says so again. */
internal class Backoff(private val clock: () -> Long) {
    private var until = 0L
    private var refusals = 0

    val leftMs: Long get() = (until - clock()).coerceAtLeast(0)

    fun refused(retryAfterSeconds: Int?) {
        val growing = (FIRST_MS shl refusals.coerceAtMost(6)).coerceAtMost(LONGEST_MS)
        refusals++
        until = clock() + maxOf(growing, (retryAfterSeconds ?: 0) * 1_000L)
    }

    fun worked() {
        refusals = 0
        until = 0
    }

    private companion object {
        const val FIRST_MS = 60_000L
        const val LONGEST_MS = 60 * 60_000L
    }
}

/**
 * True when [now] is what someone shown [before] already sees, because only the position moved and it
 * moved as expected.
 */
internal fun sameButForTime(before: PlayerState, now: PlayerState, speed: Float): Boolean {
    fun PlayerState.timeless() = copy(engine = engine.copy(positionMs = 0, positionAtEpochMs = 0))
    if (before.timeless() != now.timeless()) return false
    val moving = before.engine.playing && !before.engine.buffering
    if (!moving) return before.engine.positionMs == now.engine.positionMs
    val expected = before.engine.positionMs + ((now.engine.positionAtEpochMs - before.engine.positionAtEpochMs) * speed).toLong()
    return now.engine.positionMs - expected in -500..500
}
