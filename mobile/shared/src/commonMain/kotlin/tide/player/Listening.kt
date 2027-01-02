package tide.player

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.drop
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import kotlinx.coroutines.flow.collectLatest
import tide.SettingsStore
import tide.data.Heard
import tide.data.ListeningStore
import tide.data.MusicService
import tide.data.SessionStore
import tide.data.listenerKey
import tide.model.Track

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

    /** How much of this play was heard so far, and whether that already makes it a listen. */
    val heardSoFarMs get() = heardMs
    val counted get() = told

    /** True once per play, when it has just become a listen. */
    fun observe(videoId: String?, index: Int, playing: Boolean, positionMs: Long, durationMs: Long, now: Long): Boolean {
        // From near the end back to the start: the same song plays again.
        // The player is looked at every five seconds, so the start may be well behind by then.
        val again = durationMs > 0 && furthest > durationMs * 8 / 10 && positionMs < minOf(12_000, durationMs / 2)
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

/** Shows [listening] the player at every change, and every few seconds while something plays. [seen] hears each time whether the song has just become a listen. */
private suspend fun PlayerController.watch(listening: Listening, clock: () -> Long, seen: (song: Track?, playing: Boolean, counts: Boolean) -> Unit) {
    fun look() {
        val shown = state.value
        val engine = shown.engine
        val playing = engine.playing && !engine.buffering
        val now = clock()
        val position = engine.positionMs + if (playing) (now - engine.positionAtEpochMs).coerceAtLeast(0) else 0
        seen(shown.current, playing, listening.observe(shown.current?.videoId, shown.index, playing, position, engine.durationMs, now))
    }
    state.map { Triple(it.current?.videoId, it.index, it.engine.playing && !it.engine.buffering) }.distinctUntilChanged()
        .collectLatest { (_, _, playing) -> look(); while (playing) { delay(5_000); look() } }
}

/**
 * When each song was last heard, by video id and by [songKey], for a shuffle that leaves it for later. In memory, so
 * that a shuffle doesn't wait for the disk. Empty where the listener doesn't want it counted.
 */
fun heardLately(store: ListeningStore, settings: SettingsStore, session: SessionStore, scope: CoroutineScope, clock: () -> Long): StateFlow<Map<String, Long>> {
    val known = MutableStateFlow(emptyMap<String, Long>())
    scope.launch {
        // The opening page needs the disk first.
        delay(2_000)
        combine(settings.settings.map { it.keepListening }, session.account.map(::listenerKey), store.changes, ::Triple).distinctUntilChanged()
            .collectLatest { (on, who, _) -> known.value = if (on) store.lately(who, clock()) else emptyMap() }
    }
    return known.asStateFlow()
}

/** Adds what is played to the account's listening history, unless the listener turned that off. Sent once; never repeated. */
fun reportListening(player: PlayerController, music: MusicService, settings: SettingsStore, session: SessionStore, scope: CoroutineScope, clock: () -> Long) {
    scope.launch {
        combine(settings.settings.map { it.reportHistory }, session.account.map { it != null }) { asked, signedIn -> asked && signedIn }
            .distinctUntilChanged().collectLatest { on ->
                if (on) player.watch(Listening(), clock) { song, _, counts ->
                    if (counts && song != null) scope.launch {
                        // It is a favour to the recommendations, never worth a message or a second try.
                        try { music.markHeard(song.videoId) } catch (error: CancellationException) { throw error } catch (_: Exception) { }
                    }
                }
            }
    }
}

/**
 * Keeps what is listened to in [store], for the page "Your tide", unless the listener turned that off.
 * With or without an account, and only on this phone. Signing out removes it.
 */
fun keepListening(player: PlayerController, store: ListeningStore, settings: SettingsStore, session: SessionStore, scope: CoroutineScope, clock: () -> Long) {
    scope.launch {
        combine(settings.settings.map { it.keepListening }, session.account.map(::listenerKey), store.cleared, ::Triple).distinctUntilChanged().collectLatest { (on, who, since) ->
            // So that the page doesn't take the time without counting for time without music.
            store.counts(on, clock())
            if (!on) return@collectLatest
            val listening = Listening()
            var play: Heard? = null
            var saved = 0
            fun save() {
                val now = play ?: return
                // Between signing out and this hearing of it, the last song must not come back.
                if (now.seconds <= saved || listenerKey(session.account.value) != who) return
                saved = now.seconds
                scope.launch { store.keep(who, now, since) }
            }
            player.watch(listening, clock) { song, playing, counts ->
                if (!listening.counted) { save(); play = null; return@watch }
                val seconds = (listening.heardSoFarMs / 1000).toInt()
                if (counts && song != null) { play = Heard(clock() - listening.heardSoFarMs, song, seconds); saved = 0; save() }
                else play = play?.copy(seconds = seconds)
                // Not at every look: a file is written each time. At most a minute is lost when the phone closes Tide.
                if (!playing || seconds - saved >= 60) save()
            }
        }
    }
    scope.launch {
        // All of it: the channels of one Google account sign out together.
        session.account.map { it != null }.distinctUntilChanged().drop(1).collect { signedIn -> if (!signedIn) store.clear() }
    }
}
