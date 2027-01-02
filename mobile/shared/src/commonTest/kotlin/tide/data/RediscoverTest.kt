package tide.data

import tide.model.ArtistRef
import tide.model.Track
import tide.ui.state.againHeading
import tide.ui.state.againWords
import kotlin.test.*

private const val HOUR = 3_600_000L
private const val DAY = 24 * HOUR

class RediscoverTest {
    /** Friday 15 January 2027, 12:00 UTC. */
    private val now = 1_800_014_400_000L
    private val today = now / DAY
    private val utc = { _: Long -> 0L }
    private val october = 2026 * 12L + 9

    private fun song(id: String, artist: String = "By $id") = Track(id, "Song $id", artist, listOf(ArtistRef("UC$artist", artist)))
    /** [times] plays, one a day, the last of them [ago] days ago. */
    private fun loved(id: String, ago: Int, times: Int = 6, artist: String = "By $id") = List(times) { Heard(now - (ago + it) * DAY, song(id, artist), 200) }
    private val six = (1..6).flatMap { loved("old$it", 90) }
    private val current = (1..25).flatMap { loved("new$it", 1, 1) }
    private fun List<Heard>.again(recaps: List<Recap> = emptyList(), at: Long = now, off: List<LongRange> = emptyList(), welcome: (Track) -> Boolean = { true }) = rediscover(this, recaps, at, utc, off, welcome)
    private fun List<Again>.ids() = map { it.track.videoId }.toSet()

    @Test fun whatWasPlayedALotAndThenDropped() {
        val found = (six + current + loved("still", 5, 90) + loved("few", 90, LOVED_PLAYS - 1) + loved("edge", DROPPED_DAYS.toInt() - 1)
            // A whole evening of one song is no habit.
            + List(20) { Heard(now - 100 * DAY + it * 200_000L, song("evening"), 200) }).again()
        assertEquals((1..6).map { "old$it" }.toSet(), found.ids())
        // 90 days before 15 January.
        assertTrue(found.all { it.since == october && it.plays == 6 && it.recap == null && !it.back })
        assertEquals("Not played here since" to "October", againWords(found[0], today))
    }

    @Test fun tooLittleIsNothing() {
        assertEquals(emptyList(), emptyList<Heard>().again())
        assertEquals(emptyList(), (1..FEWEST - 1).flatMap { loved("old$it", 90) }.again())
        assertEquals(emptyList(), (1..8).flatMap { loved("old$it", 90, artist = if (it % 2 == 0) "One" else "Two") }.again(), "Two artists are no shelf")
    }

    @Test fun anotherVersionOfASongIsTheSameSong() {
        val video = Track("video", "By old1 - Song old1 (Official Video)", "By old1", listOf(ArtistRef("", "By old1")))
        assertEquals(emptyList(), (six + Heard(now - 3 * DAY, video, 200)).again(), "It is still played, as a video")
    }

    @Test fun nothingIsSaidAboutTimesNobodyCounted() {
        // While counting was off lately, any of them may have been played.
        assertEquals(emptyList(), six.again(off = listOf(today - 20..today - 10))); assertEquals(emptyList(), six.again(off = listOf(today - 400..today)))
        // And a pause in November hides whether October was the last time.
        val unsure = six.again(off = listOf(today - 75..today - 70))
        assertEquals(6, unsure.size); assertTrue(unsure.all { it.since == null })
        assertEquals("You played it here" to "6 times", againWords(unsure[0], today))
        assertTrue(six.again(off = listOf(today - 200..today - 190)).all { it.since == october }, "One before it changes nothing")
        // YouTube's history knows of a later time than Tide does.
        val later = six + Heard(now - 70 * DAY, song("old1"), 200, today - 72..today - 66)
        assertNull(later.again().single { it.track.videoId == "old1" }.since)
        assertEquals(emptyList(), (six + Heard(now - 20 * DAY, song("old1"), 200, today - 25..today - 15)).again(), "And of one not long ago")
    }

    @Test fun aRecapTellsOfFavouritesOnlyBesideWhatIsPlayedNow() {
        val year = Recap("a", "2026 Recap", (1..30).map { song("year$it") } + song("new1"))
        assertEquals(emptyList(), emptyList<Heard>().again(listOf(year)), "Nobody knows whether they still play them")
        assertEquals(emptyList(), current.take(KNOWN_NOW - 1).again(listOf(year)))
        val found = current.again(listOf(year))
        assertEquals(A_DAYS_SONGS, found.size); assertFalse("new1" in found.ids())
        assertTrue(found.all { it.since == null && it.plays == 0 }); assertEquals("From your" to "2026", againWords(found[0], today))
        // The newest time it was loved; and Tide's own count says more than any list.
        val older = Recap("b", "2025 Recap", (1..30).map { song("year$it") } + (1..6).map { song("old$it") })
        assertTrue(current.again(listOf(older, year)).all { it.recap!!.last / 12 == if (it.track.videoId.startsWith("year")) 2026L else 2025L })
        assertTrue((current + six).again(listOf(older)).filter { it.track.videoId.startsWith("old") }.all { it.recap == null && it.since == october })
    }

    @Test fun aSeasonHasToBeOver() {
        fun season(title: String) = current.again(listOf(Recap("s", title, (1..10).map { song("s$it") })))
        assertEquals(emptyList(), season("December-February Recap '27")); assertEquals(emptyList(), season("December Recap '26"))
        val autumn = season("September-November Recap '26")
        assertEquals("From your recap of" to "Sep–Nov 2026", againWords(autumn[0], today)); assertEquals("From your recap of September to November 2026", againHeading(autumn[0], today))
        assertEquals(emptyList(), season("Winter Recap '26"), "Tide doesn't know which months that is")
    }

    @Test fun theSameAllDayAndOthersTomorrow() {
        val many = current + (1..80).flatMap { loved("old$it", 70 + it % 20) }
        val morning = many.again(at = now - 9 * HOUR); val evening = many.again(at = now + 11 * HOUR)
        assertEquals(morning, evening); assertEquals(A_DAYS_SONGS, morning.size)
        val tomorrow = many.again(at = now + DAY)
        assertTrue((tomorrow.ids() - morning.ids()).size > A_DAYS_SONGS / 2)
        // One that is played stays for the day, and says so; the next day it is no longer dropped.
        val one = morning[3].track
        val played = many + Heard(now + HOUR, one, 200)
        val after = played.again(at = now + 2 * HOUR)
        assertEquals(morning.map { it.track }, after.map { it.track }); assertEquals(listOf(3), after.indices.filter { after[it].back })
        assertEquals("Played again" to "Today", againWords(after[3], today)); assertEquals("Not played here since ", againHeading(after[3], today).take(22))
        for (day in 1..40) assertFalse(one.videoId in played.again(at = now + day * DAY).ids())
    }

    @Test fun whomTheListenerBlockedStaysAway() {
        assertEquals(emptyList(), six.again { it.videoId != "old2" }, "Five are left, which is too few")
        val more = six + loved("old7", 90)
        assertEquals(more.again().ids() - "old2", more.again { it.videoId != "old2" }.ids())
    }

    @Test fun noArtistFillsTheShelf() {
        val found = (six + (1..9).flatMap { loved("same$it", 90, 30, "The Same") }).again()
        assertEquals(2, found.count { it.track.artist == "The Same" }); assertEquals(8, found.size)
    }

    @Test fun aYearLaterTheMonthHasItsYear() = assertEquals("Not played here since January 2026", againHeading(Again(song("a"), 9, 2026 * 12L, null), today))
}
