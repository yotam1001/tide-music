package tide.player

import android.content.ContentProvider
import android.content.ContentValues
import android.content.Context
import android.content.pm.ProviderInfo
import android.database.Cursor
import android.net.Uri
import android.os.ParcelFileDescriptor
import coil3.SingletonImageLoader
import coil3.disk.DiskCache
import coil3.request.CachePolicy
import coil3.request.ImageRequest
import java.io.FileNotFoundException
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeoutOrNull
import tide.data.isArtwork

/**
 * Covers for other processes: a car, the lock screen, a watch. They may only be given local
 * addresses, so each cover is fetched here, through the same cache as the app's own screens.
 *
 * Open to every app, and therefore limited to the public image hosts that Tide itself reads from.
 */
class CarArtwork : ContentProvider() {
    override fun attachInfo(context: Context, info: ProviderInfo) {
        authority = info.authority
        super.attachInfo(context, info)
    }

    override fun onCreate() = true

    /** Called on a thread of the system's, never the main one. */
    override fun openFile(uri: Uri, mode: String): ParcelFileDescriptor {
        val url = uri.getQueryParameter(ADDRESS)
        if (mode != "r" || url == null || !isArtwork(url)) throw FileNotFoundException()
        val loader = SingletonImageLoader.get(requireContext())
        return stored(loader.diskCache, url) ?: run {
            val request = ImageRequest.Builder(requireContext()).data(url).diskCacheKey(url).size(SIDE).memoryCachePolicy(CachePolicy.DISABLED).build()
            runBlocking { withTimeoutOrNull(WAIT_MS) { loader.execute(request) } }
            stored(loader.diskCache, url)
        } ?: throw FileNotFoundException()
    }

    /** The open file outlives the snapshot, even if the cache drops it meanwhile. */
    private fun stored(cache: DiskCache?, url: String) = cache?.openSnapshot(url)?.use {
        ParcelFileDescriptor.open(it.data.toFile(), ParcelFileDescriptor.MODE_READ_ONLY)
    }

    override fun getType(uri: Uri): String = "image/*"
    override fun query(uri: Uri, projection: Array<String>?, selection: String?, args: Array<String>?, order: String?): Cursor? = null
    override fun insert(uri: Uri, values: ContentValues?): Uri? = null
    override fun delete(uri: Uri, selection: String?, args: Array<String>?) = 0
    override fun update(uri: Uri, values: ContentValues?, selection: String?, args: Array<String>?) = 0

    companion object {
        private const val ADDRESS = "url"
        private const val SIDE = 320
        private const val WAIT_MS = 15_000L
        // Providers are attached before anything else in the process runs.
        private var authority = ""

        /** Null for an address that [openFile] would refuse. */
        internal fun uri(url: String?): Uri? = url?.takeIf(::isArtwork)
            ?.let { Uri.Builder().scheme("content").authority(authority).appendPath("cover").appendQueryParameter(ADDRESS, it).build() }
    }
}
