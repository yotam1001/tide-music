package tide.car

import kotlinx.cinterop.ExperimentalForeignApi
import platform.Foundation.NSCache
import platform.Foundation.NSURL
import platform.Foundation.NSURLSession
import platform.Foundation.NSURLSessionConfiguration
import platform.Foundation.dataTaskWithURL
import platform.UIKit.UIImage
import platform.darwin.dispatch_async
import platform.darwin.dispatch_get_main_queue
import tide.player.artworkAt

/** Small covers for car lists, [side] pixels square. */
@OptIn(ExperimentalForeignApi::class)
internal class CarArtwork(private val side: Int, private val scale: Double) {
    private val kept = NSCache().apply { countLimit = 300u }
    private val session = NSURLSession.sessionWithConfiguration(
        NSURLSessionConfiguration.ephemeralSessionConfiguration.apply {
            HTTPShouldSetCookies = false
            HTTPCookieStorage = null
            HTTPMaximumConnectionsPerHost = 4
        },
    )

    fun cached(url: String?): UIImage? = url?.let { kept.objectForKey(it) as? UIImage }

    /** [done] runs on the main thread, and only with a picture. */
    fun load(url: String, done: (UIImage) -> Unit) {
        val address = NSURL.URLWithString(artworkAt(url, side)) ?: return
        session.dataTaskWithURL(address) { data, _, _ ->
            val image = data?.let { UIImage(data = it, scale = scale) } ?: return@dataTaskWithURL
            dispatch_async(dispatch_get_main_queue()) {
                kept.setObject(image, forKey = url)
                done(image)
            }
        }.resume()
    }

    fun close() = session.invalidateAndCancel()
}
