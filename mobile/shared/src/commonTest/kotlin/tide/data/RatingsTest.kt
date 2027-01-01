package tide.data

import kotlin.test.*
import tide.model.Rating

class RatingsTest {
    @Test fun aLateAnswerNeverUndoesAChoice() {
        val ratings = Ratings()
        ratings.putIfAbsent("a", Rating.None)
        ratings.put("a", Rating.Liked)
        ratings.putIfAbsent("a", Rating.None)
        assertEquals(mapOf("a" to Rating.Liked), ratings.values.value)
        ratings.clear()
        assertTrue(ratings.values.value.isEmpty())
    }
}
