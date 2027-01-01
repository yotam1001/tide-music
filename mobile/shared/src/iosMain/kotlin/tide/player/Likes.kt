package tide.player

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.drop
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import tide.data.MusicService
import tide.data.Ratings
import tide.data.SessionStore
import tide.model.Account
import tide.model.Rating

internal val Account?.who get() = this?.run { Triple(index, pageId, handle) }

/** Liking the current song from outside Tide's own screens: the car, a headset or Siri. Main thread only. */
internal class Likes(
    private val music: MusicService,
    private val session: SessionStore,
    private val ratings: Ratings,
    private val player: PlayerController,
    private val scope: CoroutineScope,
) {
    private val currentId = player.state.map { it.current?.videoId }.distinctUntilChanged()
    private val listener = session.account.map { it.who }.distinctUntilChanged()

    /** Whether the current song is liked; null when nobody is signed in or nothing is loaded. */
    val liked: StateFlow<Boolean?> = combine(currentId, listener, ratings.values) { id, who, known ->
        if (id == null || who == null) null else known[id] == Rating.Liked
    }.stateIn(scope, SharingStarted.Eagerly, null)

    init {
        // The screens do this too, but in a car they may never have been opened.
        scope.launch { listener.drop(1).collect { ratings.clear() } }
        scope.launch {
            combine(currentId, listener, ::Pair).distinctUntilChanged().collectLatest { (id, who) ->
                if (id == null || who == null) return@collectLatest
                // Skipping through a queue asks nothing.
                delay(SETTLED_MS)
                if (id in ratings.values.value) return@collectLatest
                val rating = try { music.rating(id) } catch (e: CancellationException) { throw e } catch (_: Exception) { return@collectLatest }
                if (session.account.value.who == who) ratings.putIfAbsent(id, rating)
            }
        }
    }

    fun toggle() = set(liked.value != true)

    fun set(like: Boolean) {
        val id = player.state.value.current?.videoId ?: return
        val who = session.account.value.who ?: return
        scope.launch {
            try {
                val before = ratings.values.value[id] ?: music.rating(id)
                // The tap was for the account that was listening then.
                if (session.account.value.who != who || (before == Rating.Liked) == like) return@launch
                val after = if (like) Rating.Liked else Rating.None
                ratings.put(id, after)
                try { music.rate(id, after) } catch (e: Exception) {
                    if (session.account.value.who == who) ratings.put(id, before)
                    throw e
                }
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                // The heart going back says it.
            }
        }
    }

    private companion object { const val SETTLED_MS = 3_000L }
}
