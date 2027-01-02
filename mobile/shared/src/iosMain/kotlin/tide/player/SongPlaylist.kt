package tide.player

import kotlinx.cinterop.BetaInteropApi
import kotlinx.cinterop.ExperimentalForeignApi
import kotlinx.cinterop.addressOf
import kotlinx.cinterop.usePinned
import kotlinx.coroutines.suspendCancellableCoroutine
import platform.AVFoundation.AVAssetResourceLoader
import platform.AVFoundation.AVAssetResourceLoaderDelegateProtocol
import platform.AVFoundation.AVAssetResourceLoadingRequest
import platform.AVFoundation.AVURLAsset
import platform.AVFoundation.resourceLoader
import platform.Foundation.NSData
import platform.Foundation.NSHTTPURLResponse
import platform.Foundation.NSMutableURLRequest
import platform.Foundation.NSString
import platform.Foundation.NSURL
import platform.Foundation.NSURLRequestReloadIgnoringLocalCacheData
import platform.Foundation.NSURLSession
import platform.Foundation.NSURLSessionConfiguration
import platform.Foundation.NSUTF8StringEncoding
import platform.Foundation.create
import platform.Foundation.dataTaskWithRequest
import platform.Foundation.dataUsingEncoding
import platform.Foundation.setValue
import platform.darwin.NSObject
import platform.darwin.dispatch_get_main_queue
import platform.posix.memcpy
import kotlin.coroutines.resume

/**
 * YouTube's songs are cut into fragments of about ten seconds. Given such a file, AVPlayer asks for every fragment in
 * turn before it plays the first, and then reads twice the length. Given the same fragments as a playlist, it starts
 * with the first one and knows the length. The file itself says where its fragments are, right at its start.
 *
 * Returns null when [head], the first bytes of the file, does not say so plainly. The file is then played as it is.
 */
internal fun songPlaylist(head: ByteArray, url: String): String? {
    if (url.any { it == '"' || it < ' ' }) return null
    fun int(at: Int): Long = (0..3).fold(0L) { sum, i -> sum shl 8 or (head[at + i].toLong() and 0xff) }
    var at = 0
    var described = 0
    while (at + 8 <= head.size) {
        val end = at + int(at)
        if (end < at + 8 || end > head.size) return null
        when (head.decodeToString(at + 4, at + 8)) {
            "moov" -> described = end.toInt()
            "moof", "mdat" -> return null
            "sidx" -> {
                // Version and flags, id, timescale; then the earliest time and the first offset, longer in version 1.
                val long = head[at + 8].toInt() == 1
                val list = at + if (long) 36 else 28
                if (described == 0 || list + 4 > end) return null
                val timescale = int(at + 16)
                val count = (int(list) and 0xffff).toInt()
                if (timescale == 0L || count == 0 || list + 4 + count * 12L > end || long && int(at + 28) != 0L) return null
                var from = end + int(if (long) at + 32 else at + 24)
                var longest = 0.0
                val parts = StringBuilder()
                repeat(count) { i ->
                    val size = int(list + 4 + i * 12)
                    val seconds = int(list + 8 + i * 12).toDouble() / timescale
                    // The top bit means another table instead of sound.
                    if (size <= 0 || size > Int.MAX_VALUE || seconds <= 0 || seconds > 60) return null
                    longest = maxOf(longest, seconds)
                    parts.append("#EXTINF:").append(decimal(seconds)).append(",\n#EXT-X-BYTERANGE:$size@$from\n$url\n")
                    from += size
                }
                return "#EXTM3U\n#EXT-X-VERSION:7\n#EXT-X-TARGETDURATION:${longest.toInt() + 1}\n#EXT-X-PLAYLIST-TYPE:VOD\n" +
                    "#EXT-X-INDEPENDENT-SEGMENTS\n#EXT-X-MAP:URI=\"$url\",BYTERANGE=\"$described@0\"\n$parts#EXT-X-ENDLIST\n"
            }
        }
        at = end.toInt()
    }
    return null
}

/** Never in the form 1.0E-5, which a playlist does not know. */
private fun decimal(seconds: Double): String {
    val micros = (seconds * 1_000_000 + 0.5).toLong()
    return "${micros / 1_000_000}.${(micros % 1_000_000).toString().padStart(6, '0')}"
}

/** Hands AVPlayer a playlist from memory. The song's address is in it, so it never becomes a file. */
@OptIn(ExperimentalForeignApi::class, BetaInteropApi::class)
internal class PlaylistInMemory(private val playlist: String) : NSObject(), AVAssetResourceLoaderDelegateProtocol {
    /** The asset does not keep this object, so the caller must. */
    fun asset(options: Map<Any?, Any?>?): AVURLAsset =
        AVURLAsset(uRL = NSURL.URLWithString("tide-song://song/song.m3u8")!!, options = options).also { it.resourceLoader.setDelegate(this, dispatch_get_main_queue()) }

    override fun resourceLoader(resourceLoader: AVAssetResourceLoader, shouldWaitForLoadingOfRequestedResource: AVAssetResourceLoadingRequest): Boolean {
        val request = shouldWaitForLoadingOfRequestedResource
        val data = (NSString.create(string = playlist)).dataUsingEncoding(NSUTF8StringEncoding) ?: return false
        request.contentInformationRequest?.let { it.contentType = "public.m3u-playlist"; it.contentLength = data.length.toLong() }
        request.dataRequest?.respondWithData(data)
        request.finishLoading()
        return true
    }
}

/** The start of a file on the network, or null if it can't be had quickly. */
@OptIn(ExperimentalForeignApi::class)
internal suspend fun fileHead(url: NSURL, headers: Map<String, String>): ByteArray? = suspendCancellableCoroutine { continuation ->
    val request = NSMutableURLRequest(uRL = url, cachePolicy = NSURLRequestReloadIgnoringLocalCacheData, timeoutInterval = 8.0)
    headers.forEach { (name, value) -> request.setValue(value, forHTTPHeaderField = name) }
    request.setValue("bytes=0-${HEAD_BYTES - 1}", forHTTPHeaderField = "Range")
    val task = heads.dataTaskWithRequest(request) { data: NSData?, response, _ ->
        // A whole file instead of its start means ranges don't work here.
        val good = (response as? NSHTTPURLResponse)?.statusCode == 206L && data != null && data.length > 0u
        continuation.resume(if (good) data.toBytes() else null)
    }
    continuation.invokeOnCancellation { task.cancel() }
    task.resume()
}

@OptIn(ExperimentalForeignApi::class)
private fun NSData.toBytes() = ByteArray(length.toInt()).also { into -> into.usePinned { memcpy(it.addressOf(0), bytes, length) } }

/** Room for the fragments of three hours. */
private const val HEAD_BYTES = 16_384

private val heads by lazy {
    NSURLSession.sessionWithConfiguration(
        NSURLSessionConfiguration.ephemeralSessionConfiguration.apply {
            HTTPShouldSetCookies = false
            HTTPCookieStorage = null
            URLCache = null
        },
    )
}
