package tide.data

import tide.model.ArtistRef
import tide.model.Card
import tide.model.CardKind
import tide.model.Track
import kotlin.test.*

class RecapsTest {
    private fun months(title: String) = recapMonths(title)?.let { "${it.first / 12}-${it.first % 12 + 1} ${it.last / 12}-${it.last % 12 + 1}" }

    @Test fun titlesBecomeMonths() {
        assertEquals("2026-1 2026-12", months("2026 Recap")); assertEquals("2026-1 2026-12", months("Your 2026 Recap")); assertEquals("2026-1 2026-12", months("Recap ’26"))
        assertEquals("2026-9 2026-11", months("September-November Recap '26")); assertEquals("2026-6 2026-8", months("June–August Recap ’26")); assertEquals("2026-3 2026-5", months("Mar - May Recap 2026"))
        assertEquals("2026-12 2027-2", months("December-February Recap '27")); assertEquals("2026-6 2026-8", months("Summer Recap 2026"))
        assertEquals("2026-10 2026-10", months("Your October Recap '26"))
    }

    @Test fun whatIsNotUnderstoodIsLeftAlone() {
        for (title in listOf("Recap", "My 2026", "Football Recap 2026", "2025-2026 Recap", "Summer Party 2026", "September Recap", "Spring and Summer Recap '26", "Winter Recap '26", "Jan Feb Mar Recap '26", "סיכום 2026", "")) assertNull(recapMonths(title), title)
    }

    @Test fun aSpanOpensTheOneThatFits() {
        val today = 20_833L // 15 January 2027
        assertEquals(Date(2027, 1, 15), dateOf(today - 0).let { Date(it.year, it.month, 15) })
        val titles = listOf("2025 Recap", "2026 Recap", "June-August Recap '26", "September-November Recap '26", "Party Recap 2026")
        fun pick(span: Span, all: List<String> = titles, day: Long = today) = recapFor(span, all, day) { it }
        assertNull(pick(Span.Week)); assertEquals("2026 Recap", pick(Span.Year)); assertEquals("September-November Recap '26", pick(Span.Month))
        assertNull(pick(Span.Year, listOf("2024 Recap"))); assertNull(pick(Span.Month, listOf("June-August Recap '26"))); assertNull(pick(Span.Year, listOf("2029 Recap")))
    }

    @Test fun artistsGoByHowManySongsTheyHave() {
        fun song(id: String, by: String) = Track(id, id, by, listOf(ArtistRef("UC$by", by)))
        val recap = Recap("PL", "2026 Recap", listOf(song("a", "Mira"), song("b", "Vera"), song("c", "Vera"), song("d", "Mira"), song("e", "Vera")))
        assertEquals(listOf("Vera" to 3, "Mira" to 2), recap.artists.map { it.artist.name to it.songs }); assertEquals("d", recap.artists[1].track.videoId)
    }

    @Test fun onlyPlaylistsAreLookedAt() {
        val cards = listOf(Card(CardKind.Album, "MPRE1", "2026 Recap"), Card(CardKind.Playlist, "PL1", "2026 Recap", "Made for Noa"), Card(CardKind.Playlist, "PL1", "2026 Recap", "YouTube Music"), Card(CardKind.Playlist, "PL2", "Coast road", "YouTube Music"),
            // Someone's own list under that name, and YouTube's from the library.
            Card(CardKind.Playlist, "PL3", "2026 Recap", "Noa • 20 songs"), Card(CardKind.Playlist, "PL4", "2025 Recap", "YouTube Music • 100 songs"))
        assertEquals(listOf("PL1", "PL4"), recapCards(cards).map { it.id })
    }
}
