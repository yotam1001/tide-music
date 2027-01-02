package tide.ui.parts

import coil3.ImageLoader
import coil3.SingletonImageLoader
import coil3.annotation.ExperimentalCoilApi
import coil3.disk.DiskCache
import coil3.network.ConnectivityChecker
import coil3.network.ktor3.KtorNetworkFetcherFactory
import io.ktor.client.HttpClient
import okio.Path

/**
 * Sets up how covers are loaded; call once, before any is. Coil asks the phone whether it is online and, when told
 * no, answers "504" without trying. Phones are wrong about that after a tunnel, behind a VPN and in emulators, and
 * covers then stayed blank while the music played. Trying costs nothing when there really is no connection.
 *
 * [kept] is where covers stay between starts. Coil's own choice on iPhone is the folder for temporary files, which iOS
 * empties while Tide is closed, and Home then opened with holes until every cover had come from the network again.
 */
@OptIn(ExperimentalCoilApi::class)
fun installCovers(kept: Path? = null) = SingletonImageLoader.setSafe { context ->
    ImageLoader.Builder(context).components {
        add(KtorNetworkFetcherFactory(httpClient = { HttpClient() }, connectivityChecker = { ConnectivityChecker.ONLINE }))
    }.apply { if (kept != null) diskCache { DiskCache.Builder().directory(kept).maxSizeBytes(200L * 1024 * 1024).build() } }.build()
}
