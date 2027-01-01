package tide.ui.parts

import coil3.ImageLoader
import coil3.SingletonImageLoader
import coil3.annotation.ExperimentalCoilApi
import coil3.network.ConnectivityChecker
import coil3.network.ktor3.KtorNetworkFetcherFactory
import io.ktor.client.HttpClient

/**
 * Sets up how covers are loaded; call once, before any is. Coil asks the phone whether it is online and, when told
 * no, answers "504" without trying. Phones are wrong about that after a tunnel, behind a VPN and in emulators, and
 * covers then stayed blank while the music played. Trying costs nothing when there really is no connection.
 */
@OptIn(ExperimentalCoilApi::class)
fun installCovers() = SingletonImageLoader.setSafe { context ->
    ImageLoader.Builder(context).components {
        add(KtorNetworkFetcherFactory(httpClient = { HttpClient() }, connectivityChecker = { ConnectivityChecker.ONLINE }))
    }.build()
}
