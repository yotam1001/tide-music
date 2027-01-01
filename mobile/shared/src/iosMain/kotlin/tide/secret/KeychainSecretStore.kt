package tide.secret

import kotlinx.cinterop.BetaInteropApi
import kotlinx.cinterop.ExperimentalForeignApi
import kotlinx.cinterop.addressOf
import kotlinx.cinterop.alloc
import kotlinx.cinterop.memScoped
import kotlinx.cinterop.ptr
import kotlinx.cinterop.usePinned
import kotlinx.cinterop.value
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.IO
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import platform.CoreFoundation.CFDictionaryAddValue
import platform.CoreFoundation.CFDictionaryCreateMutable
import platform.CoreFoundation.CFMutableDictionaryRef
import platform.CoreFoundation.CFRelease
import platform.CoreFoundation.CFStringRef
import platform.CoreFoundation.CFTypeRef
import platform.CoreFoundation.CFTypeRefVar
import platform.CoreFoundation.kCFBooleanFalse
import platform.CoreFoundation.kCFBooleanTrue
import platform.CoreFoundation.kCFTypeDictionaryKeyCallBacks
import platform.CoreFoundation.kCFTypeDictionaryValueCallBacks
import platform.Foundation.CFBridgingRelease
import platform.Foundation.CFBridgingRetain
import platform.Foundation.NSData
import platform.Foundation.create
import platform.Security.SecItemAdd
import platform.Security.SecItemCopyMatching
import platform.Security.SecItemDelete
import platform.Security.SecItemUpdate
import platform.Security.errSecItemNotFound
import platform.Security.errSecSuccess
import platform.Security.kSecAttrAccessible
import platform.Security.kSecAttrAccessibleAfterFirstUnlockThisDeviceOnly
import platform.Security.kSecAttrAccount
import platform.Security.kSecAttrService
import platform.Security.kSecAttrSynchronizable
import platform.Security.kSecClass
import platform.Security.kSecClassGenericPassword
import platform.Security.kSecMatchLimit
import platform.Security.kSecMatchLimitOne
import platform.Security.kSecReturnData
import platform.Security.kSecValueData
import platform.posix.memcpy
import tide.data.SecretStore

/**
 * Secrets in the Keychain of this device only: never in iCloud or a backup for another phone, and readable
 * with the screen locked, so that music keeps playing.
 *
 * Returns null only when the item doesn't exist. Any other failure throws, so that it isn't taken for a sign-out.
 */
@OptIn(ExperimentalForeignApi::class, BetaInteropApi::class)
class KeychainSecretStore(private val service: String = "com.tidemusic.session") : SecretStore {
    private val lock = Mutex()

    override suspend fun read(key: String): ByteArray? = locked {
        memScoped {
            val found = alloc<CFTypeRefVar>()
            val status = item(key) {
                put(kSecReturnData, kCFBooleanTrue)
                put(kSecMatchLimit, kSecMatchLimitOne)
                SecItemCopyMatching(it, found.ptr)
            }
            if (status == errSecItemNotFound) return@memScoped null
            requireSuccess(status)
            (CFBridgingRelease(found.value) as NSData).toByteArray()
        }
    }

    override suspend fun write(key: String, value: ByteArray?): Unit = locked {
        if (value == null) {
            val status = item(key) { SecItemDelete(it) }
            if (status != errSecItemNotFound) requireSuccess(status)
            return@locked
        }
        val data = value.data()
        val updated = item(key) { query ->
            dictionary { change ->
                put(change, kSecValueData, data)
                put(change, kSecAttrAccessible, kSecAttrAccessibleAfterFirstUnlockThisDeviceOnly)
                SecItemUpdate(query, change)
            }
        }
        if (updated != errSecItemNotFound) return@locked requireSuccess(updated)
        requireSuccess(
            item(key) {
                put(it, kSecValueData, data)
                put(kSecAttrAccessible, kSecAttrAccessibleAfterFirstUnlockThisDeviceOnly)
                SecItemAdd(it, null)
            },
        )
    }

    private suspend fun <T> locked(action: () -> T): T = withContext(Dispatchers.IO) { lock.withLock { action() } }

    private fun requireSuccess(status: Int) = check(status == errSecSuccess) { "The Keychain answered $status" }

    private class Query(val dictionary: CFMutableDictionaryRef?) {
        fun put(name: CFStringRef?, value: CFTypeRef?) = CFDictionaryAddValue(dictionary, name, value)
    }

    private fun <T> item(key: String, action: Query.(CFMutableDictionaryRef?) -> T): T = dictionary { query ->
        put(query, kSecAttrService, service)
        put(query, kSecAttrAccount, key)
        Query(query).run {
            put(kSecClass, kSecClassGenericPassword)
            put(kSecAttrSynchronizable, kCFBooleanFalse)
            action(query)
        }
    }

    private fun <T> dictionary(action: (CFMutableDictionaryRef?) -> T): T {
        val dictionary = CFDictionaryCreateMutable(null, 0, kCFTypeDictionaryKeyCallBacks.ptr, kCFTypeDictionaryValueCallBacks.ptr)
        try {
            return action(dictionary)
        } finally {
            CFRelease(dictionary)
        }
    }

    private fun put(dictionary: CFMutableDictionaryRef?, name: CFStringRef?, value: CFStringRef?) =
        CFDictionaryAddValue(dictionary, name, value)

    /** The dictionary keeps its own reference to [value]. */
    private fun put(dictionary: CFMutableDictionaryRef?, name: CFStringRef?, value: Any) {
        val reference = CFBridgingRetain(value)
        CFDictionaryAddValue(dictionary, name, reference)
        CFRelease(reference)
    }

    private fun ByteArray.data(): NSData =
        if (isEmpty()) NSData() else usePinned { NSData.create(bytes = it.addressOf(0), length = size.toULong()) }

    private fun NSData.toByteArray(): ByteArray = ByteArray(length.toInt()).also { target ->
        if (target.isNotEmpty()) target.usePinned { memcpy(it.addressOf(0), bytes, length) }
    }
}
