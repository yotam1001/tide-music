package tide.data

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.test.runTest
import okio.Path.Companion.toPath
import okio.fakefilesystem.FakeFileSystem
import tide.model.Account
import tide.model.ArtistRef
import tide.model.Track
import kotlin.test.*

private const val DAY = 86_400_000L

class ListeningStoreTest {
    private val files = FakeFileSystem()
    private val folder = "/data/listening".toPath()
    private val now = 1_800_014_400_000L
    private fun store() = ListeningStore(files, folder, Dispatchers.Unconfined)
    private fun heard(at: Long, id: String = "a", seconds: Int = 30) = Heard(at, Track(id, "Song $id", "Mira Vale", listOf(ArtistRef("UC1", "Mira Vale")), artworkUrl = "art://$id"), seconds)

    @Test fun whatWasHeardSurvivesARestart() = runTest {
        val plays = listOf(heard(now - 40 * DAY), heard(now - DAY, "b"), heard(now))
        plays.asReversed().forEach { store().keep("7", it) }
        assertEquals(plays, store().plays("7"))
        assertEquals(emptyList(), store().plays("77")); assertEquals(emptyList(), store().plays("guest"))
    }

    @Test fun theLastWeekIsKnownAndStaysUpToDate() = runTest {
        val store = store()
        fun play(at: Long, title: String) = Heard(at, Track(title, title, "Mira Vale"), 60)
        store.keep("7", play(now - 9 * DAY, "Old")); store.keep("7", play(now - 5 * DAY, "One (Official Video)"))
        assertEquals(mapOf("One (Official Video)" to now - 5 * DAY, "mira vale\none" to now - 5 * DAY), store.lately("7", now))
        store.keep("7", play(now, "One (Official Video)"))
        assertEquals(now, store.lately("7", now)["mira vale\none"])
        assertTrue(store.lately("77", now).isEmpty()); assertEquals(2, store.lately("7", now).size)
        store.clear("7"); assertTrue(store.lately("7", now).isEmpty())
    }

    @Test fun aPlayThatGoesOnIsStillOnePlay() = runTest {
        val store = store()
        for (seconds in listOf(30, 90, 150)) store.keep("7", heard(now, seconds = seconds))
        assertEquals(listOf(heard(now, seconds = 150)), store.plays("7")); assertEquals(3, store.changes.value)
    }

    @Test fun onlyAYearIsKept() = runTest {
        val store = store()
        for (month in 0..30) store.keep("7", heard(now - (30 - month) * 31 * DAY))
        store.keep("guest", heard(now - 900 * DAY))
        assertEquals(ListeningStore.MONTHS, files.list(folder).count { it.name.startsWith("7-") })
        assertEquals(now, store.plays("7").last().at); assertEquals(1, store.plays("guest").size, "another listener's record is their own")
    }

    @Test fun aMonthHasALimitAndLetsTheOldestGo() = runTest {
        // A full month as the disk would have it, without writing it four thousand times.
        val first = now - 10 * DAY
        val plays = (0 until ListeningStore.MONTH_LIMIT).joinToString(",") { """{"at":${first + it},"song":0,"seconds":30}""" }
        files.createDirectories(folder)
        files.write(folder / "7-2027-01.json") { writeUtf8("""{"songs":[{"id":"old","title":"Old","artist":"Vera Moss"}],"plays":[$plays]}""") }
        store().keep("7", heard(now))
        val kept = store().plays("7")
        assertEquals(ListeningStore.MONTH_LIMIT, kept.size); assertEquals(first + 1, kept.first().at); assertEquals("a", kept.last().track.videoId)
    }

    @Test fun aDamagedMonthCostsOnlyItself() = runTest {
        store().keep("7", heard(now - 40 * DAY)); store().keep("7", heard(now))
        files.write(folder / "7-2027-01.json") { writeUtf8("{\"songs\":") }
        assertEquals(listOf(now - 40 * DAY), store().plays("7").map { it.at })
        store().keep("7", heard(now, "b"))
        assertEquals("b", store().plays("7").last().track.videoId)
    }

    @Test fun clearingForgetsOneListenerOrEveryone() = runTest {
        val store = store()
        store.keep("7", heard(now)); store.keep("77", heard(now)); store.keep("guest", heard(now))
        store.clear("7")
        assertTrue(store.plays("7").isEmpty()); assertEquals(1, store.plays("77").size)
        store.clear()
        assertFalse(files.exists(folder)); assertTrue(store.plays("guest").isEmpty())
    }

    @Test fun facesAreKeptApartAndGoWithTheRest() = runTest {
        val store = store()
        store.keep("7", heard(now))
        for (i in 0..ListeningStore.FACES) store.keepFace("7", "UC$i", "art://$i", now)
        assertEquals(ListeningStore.FACES, store.faces("7").size); assertNull(store.faces("7")["UC0"]); assertEquals("art://9", store.faces("7")["UC9"])
        assertEquals(1, store.plays("7").size); store.clear("7"); assertTrue(store.faces("7").isEmpty())
    }

    @Test fun anArtistWithoutAPhotoIsAskedForAgainAfterAMonth() = runTest {
        val store = store()
        store.keepFace("7", "UC1", null, now)
        assertTrue(store.faces("7").isEmpty()); assertEquals(setOf("UC1"), store.faceless("7", now + DAY)); assertTrue(store.faceless("7", now + 31 * DAY).isEmpty())
        store.keepFace("7", "UC1", "art://1", now)
        assertEquals(mapOf("UC1" to "art://1"), store.faces("7")); assertTrue(store.faceless("7", now).isEmpty())
    }

    @Test fun whatWasOnItsWayDuringADeletionStaysOut() = runTest {
        val store = store(); val since = store.cleared.value
        store.clear("7"); store.keep("7", heard(now), since); store.fill("7", listOf("Today" to listOf(heard(now).track)), now, { 0 }, since)
        assertTrue(store.plays("7").isEmpty()); assertEquals(Filling.Deleted, store.filling("7"))
        store.keep("7", heard(now)); assertEquals(1, store.plays("7").size)
    }

    @Test fun daysWithoutCountingAreNotQuietDays() = runTest {
        val store = store(); val zone = { _: Long -> 0L }
        for (ago in 0..20) if (ago !in 2..4) store.keep("7", heard(now - ago * DAY))
        store.counts(true, now - 20 * DAY); store.counts(false, now - 5 * DAY + 3_600_000); store.counts(false, now - 4 * DAY); store.counts(true, now - DAY - 3_600_000)
        val week = store.tide("7", Span.Week, now, zone)
        assertEquals(listOf(Known.Yes, Known.Partly, Known.No, Known.No, Known.No, Known.Partly, Known.Yes), week.bars.map { it.known })
        assertTrue(week.gaps); assertNull(week.before); assertNull(week.best); assertNull(week.fresh)
        assertFalse(store.tide("7", Span.Week, now + 9 * DAY, zone).gaps)
        // Off and on again within minutes.
        val other = ListeningStore(files, "/other".toPath(), Dispatchers.Unconfined)
        other.keep("7", heard(now - DAY)); other.counts(false, now - 60_000); other.counts(true, now)
        assertFalse(other.tide("7", Span.Week, now, zone).gaps)
    }

    @Test fun recapsKeepTheirOrderAndGoWithTheRest() = runTest {
        val store = store()
        val recap = Recap("PL1", "2026 Recap", (0..120).map { heard(now, "r$it").track.copy(album = "One", albumId = "MPRE1", durationSeconds = 100 + it) })
        store.keepRecap("7", recap); store.keepRecap("7", recap)
        assertEquals(listOf(recap.copy(tracks = recap.tracks.take(100))), store.recaps("7")); assertTrue(store.plays("7").isEmpty()); assertTrue(store.recaps("8").isEmpty())
        store.clear("7"); assertTrue(store.recaps("7").isEmpty())
    }

    @Test fun theFilesNameNobody() {
        val key = listenerKey(Account("Noa Example", "@noa-example"))
        assertTrue(key.all { it.isDigit() }); assertNotEquals(key, listenerKey(Account("Band", "@noa-example", pageId = "12")))
        assertEquals("guest", listenerKey(null))
    }
}
