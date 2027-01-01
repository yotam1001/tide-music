package tide.data

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import tide.model.Rating

/** Ratings by video id for the account that is signed in. Cleared when that account changes. */
class Ratings {
    private val known = MutableStateFlow<Map<String, Rating>>(emptyMap())
    val values: StateFlow<Map<String, Rating>> = known.asStateFlow()

    /** What the listener just chose. */
    fun put(videoId: String, rating: Rating) = known.update { it + (videoId to rating) }

    /** An answer from YouTube. It may be late, so a choice made in the meantime stays. */
    fun putIfAbsent(videoId: String, rating: Rating) = known.update { if (videoId in it) it else it + (videoId to rating) }

    fun clear() { known.value = emptyMap() }
}
