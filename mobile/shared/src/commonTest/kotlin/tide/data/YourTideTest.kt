package tide.data

import tide.model.ArtistRef
import tide.model.Track
import tide.ui.state.*
import kotlin.test.*

private const val HOUR = 3_600_000L
private const val DAY = 24 * HOUR

class YourTideTest {
    /** Friday 15 January 2027, 12:00 UTC. */
    private val now = 1_800_014_400_000L
    private val utc = { _: Long -> 0L }

    private fun song(id: String, vararg artists: String) = Track(id, "Song $id", artists.joinToString(", "), artists.map { ArtistRef("UC$it", it) })
    private fun heard(daysAgo: Int, id: String = "a", seconds: Int = 200, by: String = "Mira Vale", hours: Long = 0) = Heard(now - daysAgo * DAY + hours * HOUR, song(id, by), seconds)
    private fun List<Heard>.over(span: Span, zone: (Long) -> Long = utc, at: Long = now) = yourTide(this, span, at, zone)

    @Test fun datesAreTheCalendars() {
        assertEquals(Date(1970, 1, 1), dateOf(0)); assertEquals(3, weekdayOf(0), "a Thursday")
        assertEquals(Date(1969, 12, 31), dateOf(-1))
        assertEquals(Date(2024, 2, 29), dateOf(19_782)); assertEquals(Date(2024, 3, 1), dateOf(19_783))
        assertEquals(Date(2027, 1, 15), dateOf(now / DAY)); assertEquals(4, weekdayOf(now / DAY))
        assertEquals(1, monthOf(now / DAY + 17) - monthOf(now / DAY), "1 February follows 31 January")
    }

    @Test fun spansEndToday() {
        val plays = listOf(heard(0), heard(6, "b"), heard(7, "c"), heard(29, "d"), heard(30, "e"), heard(200, "f"), heard(360, "g"))
        assertEquals(setOf("a", "b"), plays.over(Span.Week).lately.map { it.videoId }.toSet())
        assertEquals(setOf("a", "b", "c", "d"), plays.over(Span.Month).lately.map { it.videoId }.toSet())
        // January of last year is the thirteenth month back.
        assertEquals(setOf("a", "b", "c", "d", "e", "f"), plays.over(Span.Year).lately.map { it.videoId }.toSet())
        for (span in Span.entries) plays.over(span).run { assertEquals(span.bars, bars.size); assertEquals(seconds, bars.sumOf { it.seconds }) }
        assertEquals(200, plays.over(Span.Week).bars.last().seconds)
        assertEquals(0, listOf(Heard(now + 3 * DAY, song("a", "x"), 9)).over(Span.Week).plays, "a clock that was wrong once")
    }

    @Test fun aDayBeginsAtTheListenersMidnight() {
        // 22:30 UTC on Thursday is already Friday two hours to the east.
        val late = listOf(Heard(now - 13 * HOUR - HOUR / 2, song("a", "x"), 100))
        assertEquals(listOf(100, 0), late.over(Span.Week).bars.takeLast(2).map { it.seconds })
        val east = late.over(Span.Week, { 2 * HOUR })
        assertEquals(listOf(0, 100), east.bars.takeLast(2).map { it.seconds }); assertEquals(0, localHourOf(late[0].at) { 2 * HOUR })
        // And eleven hours to the west, noon in London is one in the morning.
        assertEquals(1, localHourOf(now) { -11 * HOUR }); assertEquals(localDay(now, utc), localDay(now) { -11 * HOUR })
        assertEquals(localDay(now, utc) - 1, localDay(now) { -13 * HOUR })
    }

    @Test fun summerTimeMovesTheHourAndNotTheDay() {
        val turn = now - 3 * DAY
        val zone = { at: Long -> if (at < turn) 2 * HOUR else 3 * HOUR }
        val before = Heard(turn - DAY + 9 * HOUR + HOUR / 2, song("a", "x"), 60)
        val after = Heard(turn + 8 * HOUR + HOUR / 2, song("a", "x"), 60)
        assertEquals(23, localHourOf(before.at, zone)); assertEquals(23, localHourOf(after.at, zone))
        assertEquals(1, localDay(after.at, zone) - localDay(before.at, zone))
        assertEquals(listOf(60, 60), listOf(before, after).over(Span.Week, zone).bars.map { it.seconds }.filter { it > 0 })
    }

    @Test fun songsRankByPlaysAndArtistsByTime() {
        val plays = listOf(heard(0, "a", 60), heard(1, "a", 60), heard(2, "a", 60), heard(0, "b", 400, "Vera Moss"), heard(1, "b", 400, "Vera Moss"), Heard(now, song("c", "Mira Vale", "Vera Moss"), 30))
        val tide = plays.over(Span.Week)
        assertEquals(listOf("a" to 3, "b" to 2), tide.songs.map { it.track.videoId to it.plays })
        assertEquals(listOf("Vera Moss" to 800, "Mira Vale" to 210), tide.artists.map { it.artist.name to it.seconds })
        assertEquals("c", tide.artists[1].track.videoId, "the top song has its own picture")
        assertEquals(tide.seconds, tide.artists.sumOf { it.seconds })
    }

    @Test fun placesAreComparedWithTheTimeBefore() {
        val then = listOf(heard(8, "a"), heard(9, "a"), heard(10, "b"), heard(20, "z"))
        val tide = (then + heard(0, "b") + heard(1, "b") + heard(0, "b") + heard(2, "a") + heard(3, "a") + heard(1, "c", 50, "Vera Moss")).over(Span.Week)
        assertEquals(listOf("b" to 1, "a" to 0), tide.songs.map { it.track.videoId to it.was })
        assertEquals(listOf(0, null), tide.artists.map { it.was }); assertTrue(tide.compared)
        assertFalse(listOf(heard(0)).over(Span.Week).compared)
    }

    @Test fun nothingIsClaimedForDaysBeforeTheRecord() {
        val tide = listOf(heard(3, "a"), heard(2, "a"), heard(0, "b", 900)).over(Span.Week)
        assertTrue(tide.partial); assertEquals(now / DAY - 3, tide.from)
        assertEquals(listOf(Known.No, Known.No, Known.No, Known.Yes, Known.Yes, Known.Yes, Known.Yes), tide.bars.map { it.known }); assertEquals("not known", barLength(tide.bars[0]))
        assertNull(tide.best, "the longest day may have been one before"); assertNull(tide.before); assertNull(tide.fresh)
        assertEquals("12 to 15 January", spanDates(tide, now / DAY)); assertEquals("Tide knows your listening since 12 January.", knownSince(tide, now / DAY))
        val year = listOf(heard(20), heard(0)).over(Span.Year)
        assertEquals(listOf(Known.No, Known.Partly, Known.Yes), year.bars.takeLast(3).map { it.known }); assertNull(year.best); assertEquals("26 December to 15 January", spanDates(year, now / DAY))
        val whole = listOf(heard(7), heard(1)).over(Span.Week); assertFalse(whole.partial); assertNull(knownSince(whole, now / DAY)); assertNotNull(whole.best)
    }

    @Test fun aSongHeardOnceLeadsNothing() {
        val tide = listOf(heard(9), heard(0, "a"), heard(1, "b"), heard(2, "c", by = "Vera Moss")).over(Span.Week)
        assertFalse(tide.counted); assertEquals(listOf("a", "b", "c"), tide.lately.map { it.videoId }); assertEquals(listOf("Mira Vale" to 2, "Vera Moss" to 1), tide.artists.map { it.artist.name to it.songs })
    }

    @Test fun aChartWaitsForThreeKnownDays() {
        val today = now / DAY
        fun begins(vararg daysAgo: Int) = chartBegins(daysAgo.map { heard(it) }.over(Span.Week), today)
        assertEquals("From Sunday you'll see your days here, drawn as water.", begins(0)); assertEquals("From tomorrow you'll see your days here, drawn as water.", begins(0, 1)); assertNull(begins(0, 1, 2)); assertNull(begins(0, 9))
        assertNull(chartBegins(listOf(heard(0)).over(Span.Year), today)); assertNull(chartBegins(emptyList<Heard>().over(Span.Week), today))
        // Days that are only known together are not three known days.
        val loose = listOf(heard(0), heard(1)) + List(5) { Heard(now - 4 * DAY + it, song("o$it", "Mira Vale"), 200, today - 6..today - 2) }
        assertEquals(2, loose.over(Span.Week).sure); assertNotNull(chartBegins(loose.over(Span.Week), today))
    }

    @Test fun onlyPeriodsWithSomethingOfTheirOwnAreOffered() {
        assertEquals(listOf(Period.Week), periods(8, season = false, year = false)); assertEquals(listOf(Period.Week, Period.Season, Period.Year), periods(8, season = true, year = true))
        assertEquals(listOf(Period.Week, Period.Year), periods(14, season = false, year = true)); assertEquals(listOf(Period.Week, Period.Month), periods(15, season = true, year = false))
        assertEquals(listOf(Period.Week, Period.Month, Period.Year), periods(32, season = false, year = false))
        assertEquals("Sep–Nov 2026", seasonName(recapMonths("September-November Recap '26")!!, true)); assertEquals("September to November 2026", seasonName(recapMonths("September-November Recap '26")!!, false)); assertEquals("October 2026", seasonName(recapMonths("October Recap '26")!!, false))
    }

    @Test fun newArtistsNeedAMonthOfKnowing() {
        val plays = listOf(heard(40), heard(1), heard(0, "n", by = "Ada Lisle"))
        assertEquals(listOf("Ada Lisle"), plays.over(Span.Week).fresh?.map { it.artist.name }); assertNull(plays.drop(1).over(Span.Week).fresh)
    }

    @Test fun theBestTimeIsNamed() {
        val evening = listOf(heard(4, seconds = 900, hours = 9), heard(0, seconds = 200), heard(360))
        assertEquals("on Monday evening", bestTime(evening.over(Span.Week))); assertEquals("on 11 January", bestTime(evening.over(Span.Month))); assertEquals("in January", bestTime(evening.over(Span.Year)))
        assertEquals("today", bestTime(listOf(heard(0), heard(9)).over(Span.Week))); assertNull(bestTime(emptyList<Heard>().over(Span.Week)))
    }

    @Test fun theTopSongsCoverIsNotShownTwice() {
        val tide = listOf(heard(0, "a"), heard(0, "a"), heard(1, "b")).over(Span.Week)
        assertEquals("b", tide.artists.single().track.videoId); assertEquals("a", listOf(heard(0, "a")).over(Span.Week).artists.single().track.videoId)
    }

    @Test fun theStreakLastsUntilTheDayIsOver() {
        assertEquals(3, listOf(heard(0), heard(1), heard(2), heard(4)).over(Span.Week).streak)
        assertEquals(2, listOf(heard(1), heard(2)).over(Span.Week).streak, "today isn't over yet")
        assertEquals(0, listOf(heard(2), heard(3)).over(Span.Week).streak)
        assertEquals(40, (0..39).map { heard(it) }.over(Span.Week).streak, "longer than the span")
    }

    @Test fun theTimeBeforeIsOnlyComparedWhenItIsWhollyKnown() {
        assertNull(listOf(heard(0), heard(8)).over(Span.Week).before)
        assertEquals(500, listOf(heard(0), heard(8, seconds = 500), heard(20)).over(Span.Week).before)
        assertNull(emptyList<Heard>().over(Span.Week).before)
    }

    @Test fun thePeakIsWhereTheListeningGathers() {
        // One long hour at night against an evening of shorter ones.
        val tide = listOf(heard(0, seconds = 500, hours = -9), heard(1, seconds = 400, hours = 7), heard(1, seconds = 400, hours = 8), heard(1, seconds = 400, hours = 9)).over(Span.Week)
        assertEquals(20, tide.peak); assertEquals("8 in the evening", hourName(20))
        assertNull(emptyList<Heard>().over(Span.Week).peak)
        assertFalse(emptyList<Heard>().over(Span.Year).any)
    }

    @Test fun numbersAndDatesBecomeWords() {
        val tide = listOf(heard(0, seconds = 3_900), heard(8), heard(20)).over(Span.Week)
        assertEquals("9 to 15 January", spanDates(tide, now / DAY)); assertEquals("Friday 15 January", barName(Span.Week, tide.bars.last()))
        assertEquals("17 December to 15 January", spanDates(listOf(heard(0), heard(40)).over(Span.Month), now / DAY))
        val year = listOf(heard(0), heard(365)).over(Span.Year)
        assertEquals("February 2026 to January 2027", spanDates(year, now / DAY)); assertEquals("February 2026", barName(Span.Year, year.bars.first()))
        assertEquals("1 hr 5 min", heardLength(3_900)); assertEquals("1 hour 5 minutes", spokenLength(3_900))
        assertEquals(listOf("7", "365", "1,727", "1,000,000"), listOf(7, 365, 1_727, 1_000_000).map(::grouped))
        assertEquals("1 min", heardLength(4)); assertEquals("0 minutes", spokenLength(0)); assertEquals("123 hr", heardLength(123 * 3600 + 900))
        assertEquals("1 hr 2 min more than the week before", comparison(tide))
        assertEquals(listOf("Sat", "Today"), listOf(0, 6).map { barLabel(Span.Week, tide.bars, it, false) })
    }
}
