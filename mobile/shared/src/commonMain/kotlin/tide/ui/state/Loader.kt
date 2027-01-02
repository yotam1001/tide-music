package tide.ui.state

import androidx.compose.runtime.Stable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import tide.model.Page

/** One thing a screen shows: loading, ready or failed, with quiet refreshes over what is already there. */
@Stable
open class Loader<T : Any>(
    protected val scope: CoroutineScope,
    /** What was there the last time, to look at while [block] is on its way, and where to [keep] what it brings. */
    private val last: (suspend () -> T?)? = null, private val keep: (suspend (T) -> Unit)? = null,
    private val block: suspend () -> T,
) {
    var value by mutableStateOf<T?>(null)
    var error by mutableStateOf<Throwable?>(null)
        protected set
    var loading by mutableStateOf(false)
        protected set
    /** [value] is from another day; the real one is on its way, or couldn't come. */
    var stale by mutableStateOf(false); private set
    private var job: Job? = null

    /** Loads once. Safe to call every time a screen appears. */
    fun ensure() {
        if (loading || !stale && (value != null || error != null)) return
        if (value == null && last != null) scope.launch { peek() }
        reload()
    }

    /** Shows what was there the last time, if nothing newer is. */
    suspend fun peek() { if (value == null) last?.invoke()?.let { if (value == null) { value = it; stale = true } } }

    /** Waits for what is on its way. */
    suspend fun settle() { job?.join() }

    /** Something older to look at while the real one is on its way. */
    fun show(old: T) { if (value == null) value = old }

    fun reload(): Job {
        job?.cancel()
        loading = true; error = null
        return scope.launch {
            try {
                val fresh = block()
                value = fresh; stale = false; loading = false
                keep?.invoke(fresh)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Throwable) {
                error = e; loading = false
            }
        }.also { job = it }
    }

    /** As if never asked. An answer still on its way belongs to the last listener and must not arrive. */
    fun reset() { job?.cancel(); value = null; error = null; loading = false; stale = false }
}

/**
 * A list that grows from continuations. [id] tells two entries apart: when a list changes on the server between two
 * pages, the second repeats the end of the first, and a repeated key would end the app.
 */
@Stable
class Pager<T : Any>(
    private val scope: CoroutineScope, private val id: ((T) -> Any)? = null,
    /** Tells an entry of today from the same one kept from another day. With it, a kept page is replaced piece by piece and never gets shorter under the finger. */
    private val same: ((T) -> Any)? = null,
    private val fetch: suspend (continuation: String?) -> Page<T>,
) {
    var items by mutableStateOf<List<T>>(emptyList())
    var started by mutableStateOf(false); private set
    var loading by mutableStateOf(false); private set
    var error by mutableStateOf<Throwable?>(null); private set
    private var next by mutableStateOf<String?>(null)
    private var job: Job? = null
    private var everything: Job? = null
    /** Counts the pages that arrived. */
    internal var turn by mutableStateOf(0); private set
    /** What is shown was kept from another day. */
    var stale by mutableStateOf(false); private set
    /** How many of the [items], at their end, are still from another day. */
    var kept by mutableStateOf(0); private set
    val hasMore get() = next != null
    /** Another page can be asked for right now. */
    internal val canLoadMore get() = next != null && !loading && error == null
    val initial get() = !started && error == null

    fun start(page: Page<T>) { job?.cancel(); everything?.cancel(); items = once(page.items); next = page.continuation; started = true; stale = false; kept = 0; loading = false; error = null }

    private fun once(all: List<T>) = if (id == null) all else all.distinctBy(id)

    /** Something older to look at while the real first page is on its way. */
    fun show(old: List<T>) { if (!started && old.isNotEmpty()) { items = once(old); started = true; stale = true } }

    /** Back to the beginning, as if never opened. */
    fun reset() { job?.cancel(); everything?.cancel(); items = emptyList(); next = null; started = false; stale = false; kept = 0; loading = false; error = null }

    fun ensure() { if (!started && !loading && error == null) reload() }

    fun reload(): Job {
        everything?.cancel(); job?.cancel()
        loading = true; error = null
        return launch(null)
    }

    fun more() { if (next != null && !loading && error == null) { loading = true; launch(next) } }

    fun retry() { error = null; if (started && !stale) more() else reload() }

    /** Everything, for searching and sorting inside a long list. Stops quietly when a page fails. */
    suspend fun all(): List<T> {
        // One walk through the pages, however many ask: two would fetch and append each page twice.
        val walk = everything?.takeIf { it.isActive } ?: scope.launch {
            job?.join()
            var guard = 0
            while (next != null && error == null && guard++ < 200) { loading = true; launch(next).join() }
        }.also { everything = it }
        walk.join()
        return items
    }

    private fun launch(from: String?): Job = scope.launch {
        try {
            val page = fetch(from)
            val old = if (same == null) emptyList() else if (stale) items else items.takeLast(kept)
            val mine = once(if (from == null) page.items else items.dropLast(kept) + page.items)
            next = page.continuation.takeIf { it != from && page.items.isNotEmpty() }
            val rest = if (same == null || next == null) emptyList() else mine.mapTo(HashSet(), same).let { here -> (if (stale) old.drop(mine.size) else old.drop(page.items.size)).filter { same(it) !in here } }
            kept = rest.size
            items = mine + rest
            started = true; stale = false; loading = false; turn++
        } catch (e: CancellationException) {
            throw e
        } catch (e: Throwable) {
            error = e; loading = false
        }
    }.also { job = it }
}
