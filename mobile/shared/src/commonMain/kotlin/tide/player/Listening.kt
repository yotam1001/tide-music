package tide.player

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import kotlinx.coroutines.flow.collectLatest
import tide.SettingsStore
import tide.data.MusicService
import tide.data.SessionStore

/**
 * Decides when a song counts as listened to, by desktop Tide's rule: half of it, but at least 5 and at most 30 seconds
 * of sound that was really heard. Pauses, loading and jumps add nothing, and one play counts once.
 */
internal class Listening {
    private var song: String? = null
    private var place = -1
    private var heardMs = 0L
    private var at = 0L
    private var wasPlaying = false
    private var furthest = 0L
    private var told = false

    /** True once per play, when it has just become a listen. */
    fun observe(videoId: String?, index: Int, playing: Boolean, positionMs: Long, durationMs: Long, now: Long): Boolean {
        // From near the end back to the start: the same song plays again.
        val again = durationMs > 0 && furthest > durationMs * 8 / 10 && positionMs < 3_000
        if (videoId != song || index != place || again) {
            song = videoId; place = index; heardMs = 0; told = false; furthest = positionMs; at = now; wasPlaying = playing
            return false
        }
        val passed = now - at
        // A longer gap means that the phone slept, and nobody knows what was heard.
        if (playing && wasPlaying && passed in 1..MAX_GAP_MS) heardMs += passed
        at = now; wasPlaying = playing; furthest = maxOf(furthest, positionMs)
        val enough = if (durationMs > 0) (durationMs / 2).coerceIn(5_000, 30_000) else 30_000
        if (told || videoId == null || heardMs < enough) return false
        told = true
        return true
    }

    private companion object { const val MAX_GAP_MS = 12_000L }
}

/** Adds what is played to the account's listening history, unless the listener turned that off. Sent once; never repeated. */
fun reportListening(player: PlayerController, music: MusicService, settings: SettingsStore, session: SessionStore, scope: CoroutineScope, clock: () -> Long) {
    scope.launch {
        combine(settings.settings.map { it.reportHistory }, session.account.map { it != null }) { asked, signedIn -> asked && signedIn }
            .distinctUntilChanged().collectLatest { on ->
                if (!on) return@collectLatest
                val listening = Listening()
                fun look() {
                    val state = player.state.value
                    val engine = state.engine
                    val playing = engine.playing && !engine.buffering
                    val now = clock()
                    val position = engine.positionMs + if (playing) (now - engine.positionAtEpochMs).coerceAtLeast(0) else 0
                    val song = state.current?.videoId
                    if (listening.observe(song, state.index, playing, position, engine.durationMs, now) && song != null) scope.launch {
                        // It is a favour to the recommendations, never worth a message or a second try.
                        try { music.markHeard(song) } catch (error: CancellationException) { throw error } catch (_: Exception) { }
                    }
                }
                // A look at every change, and every few seconds while something plays.
                player.state.map { Triple(it.current?.videoId, it.index, it.engine.playing && !it.engine.buffering) }.distinctUntilChanged()
                    .collectLatest { (_, _, playing) -> look(); while (playing) { delay(5_000); look() } }
            }
    }
}
