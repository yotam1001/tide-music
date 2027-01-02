package tide.data

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.test.runTest
import okio.Path.Companion.toPath
import okio.fakefilesystem.FakeFileSystem
import tide.model.ArtistRef
import tide.model.Track
import tide.ui.state.*
import kotlin.test.*

private const val HOUR = 3_600_000L
private const val DAY = 24 * HOUR

class OlderPlaysTest {
    /** Friday 15 January 2027, 12:00 UTC. */
    private val now = 1_800_014_400_000L
    private val today = now / DAY
    private val utc = { _: Long -> 0L }
    private fun song(id: String, seconds: Int? = 200) = Track(id, "Song $id", "Mira Vale", listOf(ArtistRef("UC1", "Mira Vale")), durationSeconds = seconds)
    private fun songs(vararg ids: String) = ids.map { song(it) }
    private fun days(title: String) = historyDays(title, today)?.let { dateOf(it.first) to dateOf(it.last) }
    private fun one(y: Int, m: Int, d: Int) = Date(y, m, d).let { it to it }

    @Test fun everyHeadingFindsItsDays() {
        assertEquals(one(2027, 1, 15), days("Today")); assertEquals(one(2027, 1, 14), days("Yesterday"))
        assertEquals(Date(2027, 1, 9) to Date(2027, 1, 13), days("This week")); assertEquals(Date(2027, 1, 2) to Date(2027, 1, 8), days("Last week"))
        assertEquals(Date(2027, 1, 1) to Date(2027, 1, 13), days("This month")); assertEquals(Date(2026, 12, 1) to Date(2026, 12, 31), days("Last month"))
        assertEquals(Date(2026, 12, 1) to Date(2026, 12, 31), days("December 2026")); assertEquals(Date(2026, 12, 1) to Date(2026, 12, 31), days("December"))
        assertEquals(Date(2024, 2, 1) to Date(2024, 2, 29), days("February 2024")); assertEquals(Date(2026, 2, 1) to Date(2026, 2, 28), days("February"))
        assertEquals(Date(2027, 1, 1) to Date(2027, 1, 15), days("January 2027"), "nothing was played in the future")
        assertEquals(one(2027, 1, 11), days("Monday")); assertEquals(one(2027, 1, 8), days("Friday"), "today has a name of its own")
        assertEquals(one(2026, 12, 28), days("Dec 28")); assertEquals(one(2026, 12, 28), days("28 December 2026")); assertEquals(one(2026, 12, 28), days("December 28, 2026"))
        assertEquals(one(2027, 1, 12), days("3 days ago"))
        for (unknown in listOf("", "Listen again", "March 2031", "February 30", "May the fourth")) assertNull(days(unknown), unknown)
    }

    @Test fun everyMonthBeginsOnItsFirstDay() {
        for (month in 1970 * 12L..2040 * 12L) assertEquals(Date((month / 12).toInt(), (month % 12 + 1).toInt(), 1), dateOf(firstDayOf(month)))
    }

    @Test fun playsAreSharedOutOverTheDaysLeftToThem() {
        val got = olderPlays(listOf("Today" to songs("a"), "Yesterday" to songs("b"), "This week" to songs("c", "d", "e", "f", "g"), "January 2027" to songs("h", "i"), "Something else" to songs("x")), emptyList(), now, utc)
        assertEquals(listOf("h", "i", "c", "d", "e", "f", "g", "b", "a").toSet(), got.map { it.track.videoId }.toSet())
        assertEquals(got.sortedBy { it.at }, got); assertEquals(got.size, got.map { it.at }.toSet().size)
        assertEquals(5, got.filter { it.track.videoId in "cdefg" }.map { localDay(it.at, utc) }.toSet().size)
        // What the week has named already is no longer the month's.
        // And the last group only goes back as far as its two songs would, at a song a day.
        assertEquals(Date(2027, 1, 7) to Date(2027, 1, 8), got.first { it.track.videoId == "h" }.days!!.let { dateOf(it.first) to dateOf(it.last) })
        for (play in got) assertTrue(localDay(play.at, utc) in play.days!!)
        assertEquals(listOf(200, 300), olderPlays(listOf("Today" to listOf(song("a", 300), song("b", null))), emptyList(), now, utc).map { it.seconds }.sorted())
    }

    @Test fun whatTideHeardIsNotCountedTwice() {
        val own = listOf(Heard(now - HOUR, song("a"), 150), Heard(now - 2 * HOUR, song("a"), 150), Heard(now - 3 * DAY, song("c"), 90))
        val got = olderPlays(listOf("Today" to songs("a", "a", "a", "b"), "This week" to songs("c", "c")), own, now, utc)
        assertEquals(listOf("a", "b", "c"), got.map { it.track.videoId }.sorted())
        // Close to midnight YouTube may call a play yesterday's that was today's here.
        assertTrue(olderPlays(listOf("Yesterday" to songs("z")), listOf(Heard(now - 11 * HOUR, song("z"), 60)), now, utc).isEmpty())
    }

    @Test fun noDayIsNamedThatIsNotKnown() {
        val week = olderPlays(listOf("This week" to List(20) { song("s$it") }), emptyList(), now, utc)
        val tide = yourTide(week, Span.Week, now, utc)
        assertEquals(4_000, tide.seconds); assertEquals(listOf(800, 800, 800, 800, 800, 0, 0), tide.bars.map { it.seconds }); assertEquals(Known.About, tide.bars[0].known); assertEquals(Known.About, tide.bars[5].known, "no heading says that nothing was played"); assertEquals(0, tide.sure)
        assertNull(tide.best); assertNull(bestTime(tide)); assertNull(tide.peak); assertNull(tide.before); assertTrue(tide.older); assertEquals("about 13 min", barLength(tide.bars[0]))
        assertEquals("Earlier this week", stretchName(tide.bars[0].group!!, today)); assertFalse(tide.counted); assertEquals(20, tide.artists.single().songs)
        // One long evening that Tide heard is the busiest day only when nothing vague could beat it.
        val evening = { seconds: Int -> Heard(now - 3 * DAY + 9 * HOUR, song("own"), seconds) }
        assertNull(yourTide(week + evening(3_000), Span.Week, now, utc).best)
        assertEquals("on Tuesday evening", bestTime(yourTide(week + evening(5_000), Span.Week, now, utc)))
        // A month is one bar of a year, so there it is known.
        val year = yourTide(olderPlays(listOf("December 2026" to songs("a", "b"), "November 2026" to songs("c")), emptyList(), now, utc), Span.Year, now, utc)
        assertNull(bestTime(year), "months before the record may have been fuller"); assertEquals(600, year.seconds); assertEquals(listOf(Known.Partly, Known.Yes, Known.About), year.bars.takeLast(3).map { it.known }, "nothing says that January was quiet")
    }

    @Test fun twoHundredSongsOverEightDaysClaimNoMoreThanThat() {
        fun some(n: Int, from: Int) = List(n) { song("s${from + it}").copy(album = "Album ${it % 40}", albumId = "MPRE${it % 40}") }
        val plays = olderPlays(listOf("Today" to some(24, 0), "Yesterday" to some(31, 24), "This week" to some(120, 55), "Last week" to some(25, 175)), emptyList(), now, utc)
        assertEquals(200, plays.size); assertEquals(today - 7, plays.minOf { it.days!!.first }, "a day's worth of last week, and not all of it")
        for (span in listOf(Span.Month, Span.Year)) yourTide(plays, span, now, utc).run {
            assertTrue(partial); assertEquals(today - 7, from); assertNull(best); assertNull(peak); assertFalse(counted); assertEquals(200, lately.size); assertTrue(albums.first().songs >= 3)
            assertTrue(bars.filter { it.known == Known.No }.size >= bars.size - 8 || span == Span.Year)
        }
        assertEquals("Tide knows your listening since 8 January.", knownSince(yourTide(plays, Span.Month, now, utc), today))
    }

    @Test fun aDayWithoutHoursHasNoEvening() {
        val tide = yourTide(olderPlays(listOf("Yesterday" to songs("a", "b", "a")), emptyList(), now, utc), Span.Week, now, utc)
        assertNull(bestTime(tide)); assertFalse(tide.counted, "listed twice is still not counted"); assertTrue(tide.hours.all { it == 0 })
    }

    @Test fun theStoreFillsOnceAndRemembersADeletion() = runTest {
        val files = FakeFileSystem()
        fun store() = ListeningStore(files, "/listening".toPath(), Dispatchers.Unconfined)
        val history = listOf("Today" to songs("a", "b"), "December 2026" to songs("c", "d"))
        assertEquals(Filling.Open, store().filling("7"))
        store().keep("7", Heard(now - HOUR, song("a"), 120))
        store().fill("7", history, now, utc)
        assertEquals(Filling.Filled, store().filling("7")); assertEquals(Filling.Open, store().filling("8"))
        val kept = store().plays("7")
        assertEquals(listOf("a", "b", "c", "d"), kept.map { it.track.videoId }.sorted()); assertNull(kept.single { it.track.videoId == "a" }.days)
        // Filled again when asked: the same plays, not twice as many.
        store().fill("7", history, now, utc); assertEquals(4, store().plays("7").size)
        // And a play of Tide's own still joins them.
        store().keep("7", Heard(now, song("e"), 60)); assertEquals(3, store().plays("7").count { it.days != null })
        store().clear("7"); assertTrue(store().plays("7").isEmpty()); assertEquals(Filling.Deleted, store().filling("7"))
        store().clear(); assertEquals(Filling.Open, store().filling("7"))
    }
}
