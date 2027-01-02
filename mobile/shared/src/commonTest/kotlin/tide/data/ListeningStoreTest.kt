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
        for (i in 0..ListeningStore.FACES) store.keepFace("7", "UC$i", "art://$i")
        assertEquals(ListeningStore.FACES, store.faces("7").size); assertNull(store.faces("7")["UC0"]); assertEquals("art://9", store.faces("7")["UC9"])
        assertEquals(1, store.plays("7").size); store.clear("7"); assertTrue(store.faces("7").isEmpty())
    }

    @Test fun recapsKeepTheirOrderAndGoWithTheRest() = runTest {
        val store = store()
        val recap = Recap("PL1", "2026 Recap", (0..120).map { heard(now, "r$it").track.copy(album = "One", albumId = "MPRE1") })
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
