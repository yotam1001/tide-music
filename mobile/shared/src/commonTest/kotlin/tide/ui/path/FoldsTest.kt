package tide.ui.path

import androidx.compose.ui.graphics.Color
import tide.model.Track
import tide.player.PlayerState
import kotlin.test.*

class FoldsTest {
    private fun folds(count: Int, high: Float = 850f) = Folds(high, 11f, 42f, 64f, 126f, 160f, count)
    private fun Folds.edges(part: Float, slack: Float = 0f, scrolled: Float = 0f) = List(count) { edge(part, it.toFloat(), count.toFloat(), slack, it >= (count + 1) / 2, scrolled) }

    @Test fun wholeAtEveryPointOfTheMovement() {
        for (count in listOf(4, 9, 12)) for (step in 0..20) { val part = step / 20f; val f = folds(count); val edges = f.edges(part); val tall = f.tall(part, 1f)
            assertEquals(f.top(part, count.toFloat(), 0f), edges.first(), .01f); edges.zipWithNext { a, b -> assertEquals(a + tall, b, .01f) }
            assertEquals(f.bottom(part, count.toFloat(), 0f), edges.last() + tall, .01f, "$count songs at $part") }
    }

    @Test fun allOfThemFitUpToFourteenSongs() {
        for (count in 9..12) { assertEquals(0f, folds(count).spare); assertTrue(folds(count).band >= 42f) }
        val small = folds(12, 600f); assertTrue(small.band >= 42f); assertTrue(small.spare > 0f); assertEquals(.5f, (small.openBottom - small.openTop) / small.band % 1f, .01f, "Half a band says that there are more"); assertEquals(small.openBottom, small.edges(1f, scrolled = small.spare).last() + small.band, .01f, "The last can be scrolled to")
    }

    @Test fun roomInTheMiddleLiesBetweenTheTwoHalves() { val edges = folds(4).edges(0f, slack = 80f); assertEquals(11f, edges[1] - edges[0], .01f); assertEquals(91f, edges[2] - edges[1], .01f) }

    @Test fun onlyWhatIsTooLightIsDimmed() {
        assertEquals(0f, dimFor(listOf(Color(0xFF7A1F42), Color.Black))); assertEquals(0f, dimFor(emptyList()))
        val white = dimFor(listOf(Color.White)); assertTrue(white in .4f..<.6f, "$white"); assertTrue(dimFor(listOf(Color(0xFFBBAA88))) in .05f..<white)
    }

    private fun song(id: String, recommended: Boolean = false) = Track(id, "Song $id", "Artist", recommended = recommended)

    @Test fun aQueueIsAPathOnlyWhileItIsExactlyThatPath() {
        val path = listOf("a", "b", "c", "d"); val queue = PlayerState(path.map { song(it) }, 1)
        assertEquals(4, traveling(queue, path)?.size); assertNotNull(traveling(queue.copy(queue = queue.queue + song("z", true)), path))
        assertNull(traveling(queue.copy(queue = queue.queue + song("z")), path)); assertNull(traveling(queue.copy(queue = queue.queue + song("z", true), index = 4), path)); assertNull(traveling(queue.copy(queue = queue.queue.drop(1)), path)); assertNull(traveling(queue, emptyList())); assertNull(traveling(queue.copy(shuffle = true), path))
    }

    @Test fun itSaysHowFarItIs() { val songs = listOf("a", "b", "c").map { song(it) }; assertEquals("2 songs until Song c", remaining(songs, 0)); assertEquals("1 song until Song c", remaining(songs, 1)); assertEquals("You've arrived", remaining(songs, 2)) }
}
