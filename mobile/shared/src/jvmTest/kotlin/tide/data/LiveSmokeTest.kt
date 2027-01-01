package tide.data

import io.ktor.client.HttpClient
import io.ktor.client.engine.okhttp.OkHttp
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import tide.model.SearchFilter
import kotlin.test.*

/** Asks the real service a few signed-out questions, slowly. Runs only with TIDE_LIVE=1. */
class LiveSmokeTest {
    @Test fun signedOut() {
        if (System.getenv("TIDE_LIVE") != "1") return
        runBlocking {
            val client = HttpClient(OkHttp)
            val session = AccountSession(MemorySecrets(), client)
            val service = YouTubeMusicService(client, session) { true }
            val home = service.home()
            assertTrue(home.items.isNotEmpty())
            delay(3000)
            assertTrue(service.home(home.continuation).items.isNotEmpty())
            delay(3000)
            val song = service.search("daft punk instant crush", SearchFilter.Songs).items.single().cards.first()
            delay(3000)
            val queue = service.radio(song.id)
            assertTrue(queue.isNotEmpty())
            delay(3000)
            val lyrics = service.lyrics(queue.first())
            println("live: ${home.items.size} shelves, ${queue.size} radio songs, lyrics ${lyrics?.source} ${lyrics?.lines?.size} words=${lyrics?.lines?.any { it.words.isNotEmpty() }}")
            client.close()
        }
    }
}
