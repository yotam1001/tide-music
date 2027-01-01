package tide.login

import kotlinx.coroutines.runBlocking
import okio.FileSystem
import okio.Path.Companion.toPath
import okio.SYSTEM
import platform.Foundation.NSError
import platform.Foundation.NSTemporaryDirectory
import platform.Foundation.NSURLErrorDomain
import platform.Foundation.NSUUID
import tide.data.SecretStore
import tide.secret.secretsOf
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class FirstStartTest {
    private class Keychain : SecretStore {
        val items = mutableMapOf("session" to "old".encodeToByteArray())
        override suspend fun read(key: String) = items[key]
        override suspend fun write(key: String, value: ByteArray?) { if (value == null) items.remove(key) else items[key] = value }
    }

    private val files = FileSystem.SYSTEM
    private val root = "${NSTemporaryDirectory()}tide-first-${NSUUID().UUIDString}".toPath()
    private val keychain = Keychain()
    private fun start() = secretsOf(keychain, files, root / "Tide", root / "Downloads")

    @Test fun a_new_install_forgets_the_last_ones_sign_in_and_keeps_its_own() = runBlocking {
        val first = start()
        assertNull(first.read("session"))
        first.write("session", "new".encodeToByteArray())
        assertEquals("new", first.read("session")?.decodeToString())
        assertEquals("new", start().read("session")?.decodeToString())
        files.deleteRecursively(root)
    }

    @Test fun an_update_keeps_the_sign_in() = runBlocking {
        // Signed in, but without a single setting changed or song played.
        files.createDirectories(root / "Downloads")
        assertEquals("old", start().read("session")?.decodeToString())
        files.deleteRecursively(root)
    }

    @Test fun a_phone_without_room_for_a_folder_keeps_the_sign_in() = runBlocking {
        files.write(root) { writeUtf8("in the way") }
        assertEquals("old", start().read("session")?.decodeToString())
        files.delete(root)
    }

    @Test fun only_real_failures_of_a_page_are_reported() {
        fun error(domain: String?, code: Long) = NSError.errorWithDomain(domain, code, null)
        assertTrue(replaced(error(NSURLErrorDomain, -999)) && replaced(error("WebKitErrorDomain", 102)))
        assertFalse(replaced(error(NSURLErrorDomain, -1009)) || replaced(error("WebKitErrorDomain", 101)))
    }
}
