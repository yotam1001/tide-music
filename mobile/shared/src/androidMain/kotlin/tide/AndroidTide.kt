package tide

import android.content.ActivityNotFoundException
import android.content.ClipData
import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.net.Uri
import android.util.Log
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asAndroidBitmap
import androidx.core.content.FileProvider
import io.ktor.client.HttpClient
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL
import kotlin.concurrent.thread
import io.ktor.client.engine.okhttp.OkHttp
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.MainScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.drop
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import okio.FileSystem
import okio.Path.Companion.toOkioPath
import tide.data.Updates
import tide.data.AccountSession
import tide.data.LinkTarget
import tide.data.ListeningStore
import tide.data.MomentStore
import tide.data.forgetMoments
import tide.data.LyricsStore
import tide.data.PageStore
import tide.data.Ratings
import tide.data.YouTubeMusicService
import tide.data.parseLink
import tide.login.signIn
import tide.player.AndroidPlayback
import tide.player.androidSettings
import tide.player.downloadDirectory
import tide.player.keepListening
import tide.player.reportListening
import tide.player.who
import tide.secret.KeystoreSecretStore
import tide.stream.PlayerScriptCache
import tide.stream.SandboxJsEngine
import tide.stream.TideStreamResolver
import tide.stream.WebViewJsEngine
import tide.ui.parts.installCovers

/** Lets other apps read a shared picture, one address at a time. A class of its own, so it can't collide with another library's. */
class CardFiles : FileProvider()

/**
 * To be called before anything else in the process. The car and the widget ask for covers without opening Tide; when one
 * of them was first, a loader with Coil's own settings was made for it, and setting up Tide's afterwards ended the app.
 */
fun prepareCovers() = installCovers()

/** Builds the app once per process, on the main thread. */
class AndroidTide(context: Context) {
    private val app = context.applicationContext
    private val scope = MainScope()

    // No cookie storage, no logging, and no silent resend: a repeated playlist edit would apply twice.
    private val http = HttpClient(OkHttp) { engine { config { retryOnConnectionFailure(false) } } }
    private val session = AccountSession(KeystoreSecretStore(app), http)
    private val settings = androidSettings(app, scope)
    private val resolver = TideStreamResolver(
        http, session, SandboxJsEngine(app, WebViewJsEngine(app)), PlayerScriptCache(FileSystem.SYSTEM, app.cacheDir.toOkioPath() / "player-script"),
        clock = System::currentTimeMillis,
        approach = ::approach,
        // Silent unless asked for with `setprop log.tag.TideTiming DEBUG`. Says what took how long, never about which song.
        timing = { what, ms -> if (Log.isLoggable("TideTiming", Log.DEBUG)) Log.d("TideTiming", "$what $ms ms") },
    )
    private val lyrics = LyricsStore(FileSystem.SYSTEM, downloadDirectory(app).toOkioPath())
    private val music = YouTubeMusicService(http, session, { settings.settings.value.blockedArtists }, lyrics) { settings.settings.value.externalLyrics }

    // Jams talk to a relay, so they get a client that has never seen an account.
    val playback = AndroidPlayback(app, music, resolver, settings, session, HttpClient(OkHttp), lyrics, scope, Ratings())

    private val moments = MomentStore(FileSystem.SYSTEM, app.filesDir.toOkioPath() / "moments")
    private val listening = ListeningStore(FileSystem.SYSTEM, app.filesDir.toOkioPath() / "listening")
    private val cards = CardShelf(FileSystem.SYSTEM, app.cacheDir.toOkioPath() / "cards", System::currentTimeMillis)

    val graph = AppGraph(music, session, playback.player, playback.downloads, settings, Actions(), playback.jams, playback.ratings, Updates(HttpClient(OkHttp)),
        PageStore(FileSystem.SYSTEM, app.cacheDir.toOkioPath() / "pages"), listening, moments)

    private val _incoming = MutableStateFlow<LinkTarget?>(null)
    /** What a link from another app leads to, until [opened] says that it is on the screen. */
    val incoming: StateFlow<LinkTarget?> = _incoming.asStateFlow()

    /** False when [text] holds no link that Tide can open. */
    fun open(text: String): Boolean {
        _incoming.value = parseLink(text) ?: return false
        return true
    }

    fun opened() { _incoming.value = null }

    init {
        reportListening(playback.player, music, settings, session, scope, System::currentTimeMillis)
        forgetMoments(moments, session, scope)
        keepListening(playback.player, listening, settings, session, scope, System::currentTimeMillis)
        scope.launch {
            session.load()
            // The opening page needs the connection and the processor first.
            delay(1_200)
            withContext(Dispatchers.IO) { cards.sweep() }
            session.account.map { it.who }.distinctUntilChanged().collect { account ->
                // The first song would otherwise wait for YouTube's player script.
                if (account != null) resolver.warmUp()
                playback.getReady()
            }
        }
        // Another person's queue must not keep playing after sign-out.
        scope.launch {
            session.account.map { it != null }.distinctUntilChanged().drop(1).collect { signedIn -> if (!signedIn) playback.player.stop() }
        }
    }

    /** Opens a connection that the song's first bytes then travel over. Reaching a new server takes as long as everything else together. */
    private fun approach(origin: String) {
        if (!origin.endsWith(".googlevideo.com")) return
        thread(isDaemon = true) {
            try {
                // Read to its end and never disconnected, so that the system keeps the connection for the next request.
                (URL("$origin/generate_204").openConnection() as HttpURLConnection).run { connectTimeout = 5_000; readTimeout = 5_000; responseCode; (errorStream ?: inputStream).use { it.readBytes() } }
            } catch (_: IOException) {
            }
        }
    }

    private inner class Actions : PlatformActions {
        override suspend fun signIn(): Boolean = signIn(app, session)

        override fun share(text: String) = open(
            Intent.createChooser(Intent(Intent.ACTION_SEND).setType("text/plain").putExtra(Intent.EXTRA_TEXT, text), null),
        )

        override suspend fun sharePicture(picture: ImageBitmap) {
            val file = withContext(Dispatchers.IO) { cards.keep { picture.asAndroidBitmap().compress(Bitmap.CompressFormat.PNG, 100, outputStream()) } }
            val uri = FileProvider.getUriForFile(app, "${app.packageName}.cards", file.toFile())
            val send = Intent(Intent.ACTION_SEND).setType("image/png").putExtra(Intent.EXTRA_STREAM, uri).addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            // The system's own sheet may only show the picture, and read it, through this.
            send.clipData = ClipData.newRawUri(null, uri)
            open(Intent.createChooser(send, null))
        }

        override fun openUrl(url: String) = open(Intent(Intent.ACTION_VIEW, Uri.parse(url)))

        override val system = "Android ${android.os.Build.VERSION.RELEASE}, ${android.os.Build.MANUFACTURER} ${android.os.Build.MODEL}"
        override val versionName = app.packageManager.getPackageInfo(app.packageName, 0).versionName.orEmpty()
        override val supportsEqualizer = true
        override val supportsSkipSilence = true

        private fun open(intent: Intent) {
            try {
                app.startActivity(intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
            } catch (_: ActivityNotFoundException) {
            }
        }
    }
}
