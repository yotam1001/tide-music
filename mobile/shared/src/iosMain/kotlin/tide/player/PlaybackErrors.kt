package tide.player

import platform.Foundation.NSError
import platform.Foundation.NSURLErrorDomain
import platform.Foundation.NSUnderlyingErrorKey
import tide.data.MusicError

/** Cannot connect, timed out, lost the connection, offline, or cellular not allowed. */
private val offlineCodes = setOf(-1001L, -1003L, -1004L, -1005L, -1009L, -1018L, -1020L)

/** System errors name the stream's address, so only their domain and code may leave here. */
internal fun NSError?.toMusicError(what: String): MusicError {
    var error = this
    while (error != null) {
        if (error.domain == NSURLErrorDomain && error.code in offlineCodes) return MusicError.Offline()
        error = error.userInfo[NSUnderlyingErrorKey] as? NSError
    }
    return MusicError.Unexpected(if (this == null) what else "$what ($domain $code)")
}

internal fun Throwable.toMusicError(what: String): MusicError = this as? MusicError ?: MusicError.Unexpected(what)

/** Asking again at once cannot help with these, and would only add requests. */
internal val Throwable.isFinal: Boolean
    get() = this is MusicError && this !is MusicError.Unexpected
