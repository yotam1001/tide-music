package tide.secret

import okio.FileSystem
import okio.Path
import tide.data.SecretStore

/**
 * iOS keeps Keychain items when an app is deleted, so a new install would find the last one's sign-in.
 *
 * [keychain] as it is, unless this is the first start of an install: then what an earlier one left goes before
 * anything is read. [settings] and [downloads] are the folders Tide makes at its first start, so either of them
 * means an update. Call before anything else makes them.
 */
internal fun secretsOf(keychain: SecretStore, files: FileSystem, settings: Path, downloads: Path): SecretStore {
    try {
        if (files.exists(settings) || files.exists(downloads)) return keychain
        // If not even a folder can be made, the next start would look like the first one again and lose a new sign-in.
        files.createDirectories(settings)
    } catch (_: okio.IOException) {
        return keychain
    }
    return FirstStart(keychain)
}

private class FirstStart(private val keychain: SecretStore) : SecretStore {
    private val cleared = mutableSetOf<String>()

    override suspend fun read(key: String): ByteArray? {
        if (key !in cleared) write(key, null)
        return keychain.read(key)
    }

    override suspend fun write(key: String, value: ByteArray?) {
        keychain.write(key, value)
        cleared += key
    }
}
