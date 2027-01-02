package tide.ui.path

import androidx.compose.ui.geometry.Offset
import kotlin.math.abs
import kotlin.math.acos
import kotlin.math.hypot
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class CourseTest {
    /** As a map hands a road over: corners, and points at uneven distances. */
    private val road = listOf(Offset(0f, 0f), Offset(200f, 0f), Offset(210f, 5f), Offset(200f, 300f), Offset(600f, 320f), Offset(600f, 900f))

    private fun turns(line: List<Offset>) = line.zipWithNext { a, b -> b - a }.zipWithNext { a, b -> acos(((a.x * b.x + a.y * b.y) / (hypot(a.x, a.y) * hypot(b.x, b.y))).coerceIn(-1f, 1f)) }

    @Test fun itBeginsAndEndsWhereItShouldAndGoesEvenly() {
        val course = Course(road, 40f)
        assertTrue((course.at(0f) - road.first()).getDistance() < 1f); assertTrue((course.at(1f) - road.last()).getDistance() < 1f)
        val steps = List(101) { course.at(it / 100f) }.zipWithNext { a, b -> (b - a).getDistance() }
        assertTrue(steps.max() / steps.min() < 1.25f, "${steps.min()} to ${steps.max()}")
    }

    @Test fun neitherTheLineNorItsBanksHaveCorners() {
        val course = Course(road, 40f)
        for (aside in listOf(0f, 24f, -24f)) assertTrue(turns(List(241) { course.at(it / 240f, aside) }).max() < .5f, "A corner at $aside: ${turns(List(241) { course.at(it / 240f, aside) }).max()}")
    }

    @Test fun aFingerFindsItsPlace() { val course = Course(road, 40f); for (part in listOf(0f, .3f, .71f, 1f)) assertTrue(abs(course.nearest(course.at(part)) - part) < .01f) }

    @Test fun twoPlacesAreEnough() { val course = Course(listOf(Offset(0f, 0f), Offset(0f, 0f), Offset(100f, 0f)), 10f); assertEquals(100f, course.length, .5f); assertEquals(50f, course.at(.5f).x, .5f); assertEquals(8f, abs(course.at(.5f, 8f).y), .1f) }
}
