package tide.ui.tale

import tide.data.*
import tide.model.ArtistRef
import tide.model.Track
import tide.ui.card.Poster
import tide.ui.parts.Cover
import tide.ui.stats.Leader
import kotlin.test.*

class TaleTest {
    private val now = 1_800_014_400_000L
    private val day = 24 * 3_600_000L
    private val poster = Leader(null, "", "", "", null, Cover.Song).let { Poster("", "", it, it, emptyList(), null) }

    private fun song(id: String, by: String) = Track(id, "Song $id", by, listOf(ArtistRef("UC$by", by)))
    private fun told(plays: List<Heard>, span: Span = Span.Week) = scenes(yourTide(plays, span, now, { 0L }), emptyMap(), now / day, poster)
    /** As YouTube Music's history gives it: every song once, and only the day. */
    private fun old(id: String, by: String) = Heard(now - day, song(id, by), 200, (now / day - 1)..(now / day - 1))

    @Test fun anOldHistoryNamesNoTopSongAndNoMinutes() {
        val story = told((1..6).map { old("a$it", "Mira") } + (1..3).map { old("b$it", "Osk") } + (1..2).map { old("c$it", "Low") })
        assertEquals("songs", story.filterIsInstance<Amount>().first().unit)
        assertEquals(listOf("Mira"), story.filterIsInstance<Star>().map { it.name }); assertTrue(story.filterIsInstance<Star>().none { "top" in it.before })
        assertTrue(story.filterIsInstance<Five>().single().rows.all { it.place == null })
        assertTrue(story.first() is Opening && story.last() is Ending)
    }

    @Test fun twoThatAreLevelHaveNoWinner() {
        val story = told((1..4).map { old("a$it", "Mira") } + (1..4).map { old("b$it", "Osk") } + (1..2).map { old("c$it", "Low") })
        assertTrue(story.filterIsInstance<Star>().none { it.kind == Cover.Artist })
    }

    @Test fun whatTideCountedHasPlacesAndMinutes() {
        val plays = (0..5).flatMap { d -> (1..6).flatMap { s -> List(if (s == 1) 3 else 1) { Heard(now - d * day - s * 600_000L - it * 300_000L, song("s$s", if (s < 3) "Mira" else "Osk $s"), 200) } } }
        val story = told(plays)
        assertEquals("minutes", story.filterIsInstance<Amount>().first().unit)
        assertEquals("Song s1", story.filterIsInstance<Star>().single { it.before == "Your top song was" }.name)
        assertEquals(listOf<Int?>(1, 2, 3, 4, 5), story.filterIsInstance<Five>().last().rows.map { it.place })
    }

    @Test fun theQuestionHasItsAnswerAndOnlyWithAClearOne() {
        fun faced(tracks: List<Track>) = scenes(Recap("RC", "2026 Recap", tracks.map { it.copy(artworkUrl = "cover ${it.videoId}", durationSeconds = 100 + it.videoId.length * 90) }), emptyMap(), poster)
        fun by(name: String, n: Int) = (1..n).map { song("$name$it", name) }
        val story = faced(by("Mira", 6) + by("Osk", 4) + by("Lowlands", 3) + by("Anna", 2) + by("Bo", 9).map { it.copy(artists = listOf(ArtistRef("UC${it.videoId}", it.videoId)), artist = it.videoId) })
        val asked = story.filterIsInstance<Guess>().single()
        assertEquals("Mira", asked.options[asked.answer].name); assertEquals(4, asked.options.map { it.name }.distinct().size)
        assertTrue(story[story.indexOf(asked) + 1] is Star, "The answer follows the question")
        assertEquals("Mixer", story.filterIsInstance<Type>().single().name)
        story.filterIsInstance<Extremes>().single().run { assertTrue(long.durationSeconds!! > short.durationSeconds!!) }
        assertEquals(24, story.filterIsInstance<Wall>().single().covers.size)
        assertTrue(faced(by("Mira", 4) + by("Osk", 4) + by("Low", 4) + by("Anna", 4)).none { it is Guess })
    }

    @Test fun tooLittleIsNoStory() { assertTrue(told(emptyList()).isEmpty()); assertTrue(told(listOf(old("a", "Mira"), old("b", "Osk"))).isEmpty()) }

    @Test fun aRecapIsToldInYouTubesOrder() {
        val songs = (1..20).map { song("r$it", if (it % 4 == 0) "Mira" else "One $it") }
        val story = scenes(Recap("RC", "2026 Recap", songs), emptyMap(), poster)
        assertEquals(listOf("Your", "2026"), (story.first() as Opening).lines)
        assertEquals("Mira", story.filterIsInstance<Star>().first().name); assertEquals("5 of your top 20 songs", story.filterIsInstance<Star>().first().detail)
        assertEquals(songs.take(5).map { it.title }, story.filterIsInstance<Five>().last().rows.map { it.name })
        assertTrue(scenes(Recap("RC", "Gym songs", songs), emptyMap(), poster).isEmpty())
    }
}
