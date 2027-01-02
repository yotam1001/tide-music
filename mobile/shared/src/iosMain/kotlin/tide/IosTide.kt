package tide

import io.ktor.client.HttpClient
import io.ktor.client.engine.darwin.Darwin
import kotlinx.coroutines.MainScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.drop
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import okio.FileSystem
import okio.Path
import okio.Path.Companion.toPath
import platform.AVFAudio.AVAudioSession
import platform.AVFAudio.isOtherAudioPlaying
import platform.Foundation.NSApplicationSupportDirectory
import platform.Foundation.NSCachesDirectory
import platform.Foundation.NSDate
import platform.Foundation.NSNotificationCenter
import platform.Foundation.NSOperationQueue
import platform.Foundation.NSSearchPathForDirectoriesInDomains
import platform.Foundation.NSUserDomainMask
import platform.Foundation.timeIntervalSince1970
import platform.UIKit.UIApplicationDidBecomeActiveNotification
import tide.cast.iosCasting
import tide.data.AccountSession
import tide.data.LinkTarget
import tide.data.ListeningStore
import tide.data.LyricsStore
import tide.data.PageStore
import tide.data.Ratings
import tide.data.YouTubeMusicService
import tide.jam.JamController
import tide.jam.JamEngine
import tide.login.signIn
import tide.platform.IosPlatformActions
import tide.platform.NetworkWatch
import tide.platform.topViewController
import tide.player.FileQueueStorage
import tide.player.IosAudioEngine
import tide.player.IosDownloads
import tide.player.Likes
import tide.player.RemoteModes
import tide.player.SettingsStoreImpl
import tide.player.TidePlayerController
import tide.player.keepListening
import tide.player.reportListening
import tide.secret.KeychainSecretStore
import tide.secret.secretsOf
import tide.stream.JavaScriptCoreEngine
import tide.stream.PlayerScriptCache
import tide.stream.TideStreamResolver
import tide.ui.parts.installCovers

/** Builds the app once per process, on the main thread. The counterpart of `AndroidTide`. */
class IosTide {
    internal val scope = MainScope()
    private val files = FileSystem.SYSTEM
    private val clock = { (NSDate().timeIntervalSince1970 * 1000).toLong() }
    private val support = folder(NSApplicationSupportDirectory) / "Tide"

    // No cookies kept or sent by the system: the session adds its own, and only to YouTube.
    private val http = plainClient()
    private val session = AccountSession(secretsOf(KeychainSecretStore(), files, support, IosDownloads.defaultDirectory()), http)
    private val settings = SettingsStoreImpl(files, support / "settings.json", scope)
    private val resolver = TideStreamResolver(
        http, session, JavaScriptCoreEngine(), PlayerScriptCache(files, folder(NSCachesDirectory) / "player-script"), clock = clock,
    )
    private val lyrics = LyricsStore(files, IosDownloads.defaultDirectory())
    private val music = YouTubeMusicService(http, session, { settings.settings.value.blockedArtists }, lyrics) { settings.settings.value.externalLyrics }
    internal val network = NetworkWatch()
    private val downloads = IosDownloads(resolver, settings, network, lyrics, music::lyrics)
    private val audio = IosAudioEngine(resolver, network, downloads::localAudio)
    private val cast = iosCasting(audio, resolver, settings, { id -> downloads.localAudio(id)?.path?.toPath() }, scope, clock, support / "player")
    private val engine = JamEngine(cast.engine, scope).also(cast::stayHereDuring)
    private val queue = TidePlayerController(
        engine, music, settings, FileQueueStorage(files, support / "player", scope), scope, clock,
        // What another app plays by then is not to be cut off.
        online = network.state.map { it.online }.distinctUntilChanged(), mayResume = { !AVAudioSession.sharedInstance().isOtherAudioPlaying() },
    ).also { audio.onOutputGone = it::stayStopped }
    // Jams talk to a relay, so they get a client that has never seen an account.
    private val jams = JamController(plainClient(), queue, engine, scope, session)
    // Beside the downloads, which iCloud backups leave out: this never leaves the phone.
    private val listening = ListeningStore(files, IosDownloads.defaultDirectory() / "listening")
    private val cards = CardShelf(files, folder(NSCachesDirectory) / "cards", clock)
    private val actions = IosPlatformActions(cards) { topViewController()?.let { signIn(it, session) } ?: false }

    val graph = AppGraph(music, session, jams.player, downloads, settings, actions, jams, Ratings(), pages = PageStore(files, folder(NSCachesDirectory) / "pages"), listening = listening, casting = cast)

    /** What a link from another app leads to, until it is on the screen. */
    internal val incoming = MutableStateFlow<LinkTarget?>(null)

    /** Until this ends, nobody being signed in only means it isn't known yet. */
    internal val sessionLoaded = scope.launch { session.load() }
    internal val likes = Likes(music, session, graph.ratings, jams.player, scope)
    private val modes = RemoteModes(jams.player, likes, scope)

    init {
        installCovers(folder(NSCachesDirectory) / "covers")
        reportListening(jams.player, music, settings, session, scope, clock)
        keepListening(jams.player, listening, settings, session, scope, clock)
        scope.launch {
            sessionLoaded.join()
            cards.sweep()
            session.account.map { it?.run { Triple(index, pageId, handle) } }.distinctUntilChanged().collect { account ->
                // The first song would otherwise wait for YouTube's player script.
                if (account != null) resolver.warmUp()
                queue.getReady()
            }
        }
        // Another person's queue must not keep playing after sign-out.
        scope.launch {
            session.account.map { it != null }.distinctUntilChanged().drop(1).collect { signedIn -> if (!signedIn) jams.player.stop() }
        }
        // A parked or restored song stays on the lock screen, where play brings it back.
        scope.launch {
            jams.player.state.map { Triple(it.current, it.engine.positionMs, it.engine.playing && !it.engine.buffering) }.distinctUntilChanged()
                .collect { (track, at, playing) -> audio.rest(track, at, playing && cast.state.value.away) }
        }
        scope.launch { cast.state.map { it.away }.distinctUntilChanged().collect { audio.elsewhere = if (it) cast.engine else null } }
        cast.lookBack()
        NSNotificationCenter.defaultCenter.addObserverForName(UIApplicationDidBecomeActiveNotification, null, NSOperationQueue.mainQueue) { jams.onForeground() }
    }

    private fun folder(which: ULong): Path = (NSSearchPathForDirectoriesInDomains(which, NSUserDomainMask, true).first() as String).toPath()
}

/** No cookies kept or sent by the system: what Tide sends is what it put in the request. */
internal fun plainClient() = HttpClient(Darwin) {
    engine {
        configureSession {
            HTTPShouldSetCookies = false
            HTTPCookieStorage = null
            URLCache = null
        }
    }
}
