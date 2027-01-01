package tide.secret

import android.content.Context
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.AtomicFile
import java.io.File
import java.io.FileNotFoundException
import java.security.GeneralSecurityException
import java.security.KeyStore
import java.security.ProviderException
import javax.crypto.AEADBadTagException
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import okio.ByteString.Companion.encodeUtf8
import tide.data.SecretStore

/**
 * Secrets encrypted with an AES-GCM key that never leaves Android Keystore, in files Android doesn't back up.
 *
 * Returns null only when there is nothing readable: no file, or one this phone's key cannot open.
 * A Keystore that fails for the moment throws instead, so that it isn't taken for a sign-out.
 */
class KeystoreSecretStore(context: Context) : SecretStore {
    private val directory = File(context.applicationContext.noBackupFilesDir, "secrets")
    private val lock = Mutex()

    override suspend fun read(key: String): ByteArray? = locked {
        val sealed = try {
            file(key).readFully()
        } catch (_: FileNotFoundException) {
            return@locked null
        }
        if (sealed.size <= HEADER + IV_BYTES || sealed[0] != VERSION) return@locked null
        retrying {
            val secret = existingKey() ?: return@retrying null
            try {
                Cipher.getInstance(CIPHER).run {
                    init(Cipher.DECRYPT_MODE, secret, GCMParameterSpec(TAG_BITS, sealed, HEADER, IV_BYTES))
                    updateAAD(key.encodeToByteArray())
                    doFinal(sealed, HEADER + IV_BYTES, sealed.size - HEADER - IV_BYTES)
                }
            } catch (_: AEADBadTagException) {
                null
            }
        }
    }

    override suspend fun write(key: String, value: ByteArray?): Unit = locked {
        val target = file(key)
        if (value == null) {
            target.delete()
            return@locked
        }
        val sealed = retrying {
            Cipher.getInstance(CIPHER).run {
                init(Cipher.ENCRYPT_MODE, existingKey() ?: newKey())
                updateAAD(key.encodeToByteArray())
                val text = doFinal(value)
                check(iv.size == IV_BYTES)
                byteArrayOf(VERSION) + iv + text
            }
        }
        check(directory.isDirectory || directory.mkdirs()) { "The protected folder can't be created" }
        val stream = target.startWrite()
        try {
            stream.write(sealed)
            target.finishWrite(stream)
        } catch (error: Throwable) {
            target.failWrite(stream)
            throw error
        }
    }

    private suspend fun <T> locked(action: suspend () -> T): T = withContext(Dispatchers.IO) { lock.withLock { action() } }

    /** Some phones' Keystore fails briefly, most often just after starting. */
    private suspend fun <T> retrying(action: () -> T): T {
        repeat(2) {
            try {
                return action()
            } catch (_: GeneralSecurityException) {
            } catch (_: ProviderException) {
            }
            delay(200)
        }
        return action()
    }

    private fun file(key: String) = AtomicFile(File(directory, key.encodeUtf8().sha256().hex()))

    private fun existingKey(): SecretKey? =
        KeyStore.getInstance(PROVIDER).apply { load(null) }.getKey(ALIAS, null) as SecretKey?

    private fun newKey(): SecretKey = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, PROVIDER).run {
        init(
            KeyGenParameterSpec.Builder(ALIAS, KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT)
                .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                .setKeySize(256)
                .build(),
        )
        generateKey()
    }

    private companion object {
        const val PROVIDER = "AndroidKeyStore"
        const val ALIAS = "tide.secrets.v1"
        const val CIPHER = "AES/GCM/NoPadding"
        const val VERSION: Byte = 1
        const val HEADER = 1
        const val IV_BYTES = 12
        const val TAG_BITS = 128
    }
}
