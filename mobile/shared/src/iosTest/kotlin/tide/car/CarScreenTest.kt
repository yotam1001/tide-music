package tide.car

import kotlinx.cinterop.ExperimentalForeignApi
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import platform.CarPlay.CPAlertTemplate
import platform.CarPlay.CPInterfaceControllerDelegateProtocol
import platform.CarPlay.CPListItem
import platform.CarPlay.CPListSection
import platform.CarPlay.CPListTemplate
import platform.CarPlay.CPNowPlayingTemplate
import platform.CarPlay.CPNowPlayingTemplateObserverProtocol
import platform.CarPlay.CPTabBarTemplate
import platform.CarPlay.CPTemplate
import platform.CoreFoundation.CFRunLoopRunInMode
import platform.CoreFoundation.kCFRunLoopDefaultMode
import tide.AppGraph
import tide.PlatformActions
import tide.data.Ratings
import tide.model.Account
import tide.model.CardKind
import tide.model.Page
import tide.model.Shelf
import tide.platform.Network
import tide.player.Download
import tide.player.DownloadStatus
import tide.player.FakeSettings
import tide.player.Likes
import tide.player.track
import tide.player.tracks
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** The real templates with nobody showing them: Apple offers no car screen without a car or an iPhone. */
@OptIn(ExperimentalForeignApi::class)
private class Stack : CarStack {
    override val templates = mutableListOf<CPTemplate>()
    var alert: CPAlertTemplate? = null
    var watcher: CPInterfaceControllerDelegateProtocol? = null
    override val busyWithAlert get() = alert != null
    override val displayScale = 2.0
    override fun watch(delegate: CPInterfaceControllerDelegateProtocol?) { watcher = delegate }
    override fun root(template: CPTemplate) { templates.clear(); templates += template }
    override fun push(template: CPTemplate) { check(templates.none { it === template }) { "CarPlay throws here" }; templates += template }
    override fun pop() { templates.removeAt(templates.lastIndex) }
    override fun popToRoot() { while (templates.size > 1) pop() }
    override fun alert(template: CPAlertTemplate) { alert = template }
    override fun dismissAlert() { alert = null }
}

@OptIn(ExperimentalForeignApi::class)
class CarScreenTest {
    private val music = Service()
    private val player = Player()
    private val session = Session()
    private val kept = Kept(Download(track("d"), DownloadStatus.Done, 1f))
    private val network = MutableStateFlow(Network(online = true, cellular = false))
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val stack = Stack()
    private val screen by lazy {
        val ratings = Ratings()
        val graph = AppGraph(music, session, player, kept, FakeSettings(), object : PlatformActions {
            override suspend fun signIn() = false
            override fun share(text: String) = Unit
            override suspend fun sharePicture(picture: androidx.compose.ui.graphics.ImageBitmap) = Unit
            override fun openUrl(url: String) = Unit
            override val versionName = ""
            override val supportsEqualizer = false
            override val supportsSkipSilence = false
        }, null, ratings)
        CarScreen(stack, graph, Likes(music, session, ratings, player, scope), network, Job().apply { complete() }, scope)
    }

    private fun tap(item: CPListItem) { item.handler!!(item) { }; pump() }
    private fun pump() { repeat(20) { CFRunLoopRunInMode(kCFRunLoopDefaultMode, 0.01, false) } }
    private val tabs get() = (stack.templates.first() as CPTabBarTemplate).templates.map { it as CPListTemplate }
    private val CPListTemplate.items get() = sections.flatMap { (it as CPListSection).items }.map { it as CPListItem }

    @AfterTest fun tearDown() {
        screen.close()
        scope.cancel()
        pump()
    }

    @Test fun shows_the_library_and_plays_from_it() {
        music.shelves = listOf(Shelf("Mixed", listOf(card(CardKind.Playlist, "P"), card(CardKind.Song, "s"))))
        screen
        pump()
        assertEquals(listOf<String?>("Home", "Playlists", "Liked songs", "Downloads"), tabs.map { it.tabTitle })
        assertEquals(listOf<String?>("Title P", "Title s"), tabs[0].items.map { it.text })
        var finished = 0
        tabs[0].items[1].handler!!(tabs[0].items[1]) { finished++ }
        pump()
        assertEquals(listOf("radio s"), player.calls)
        assertEquals(1, finished, "the car would spin for ever")
        assertEquals(3, CPNowPlayingTemplate.sharedTemplate.nowPlayingButtons.size)
        assertEquals<CPTemplate>(CPNowPlayingTemplate.sharedTemplate, stack.templates.last())
        tap(tabs[0].items[1])
        assertEquals(2, stack.templates.size)
    }

    @Test fun opens_a_playlist_plays_it_and_shows_what_is_next() {
        music.shelves = listOf(Shelf("Mixed", listOf(card(CardKind.Playlist, "P"))))
        music.songs = Page(tracks("a", "b"))
        screen
        pump()
        tap(tabs[0].items[0])
        val list = stack.templates.last() as CPListTemplate
        assertEquals(listOf<String?>("Shuffle", "Song a", "Song b"), list.items.map { it.text })
        tap(list.items[1])
        assertEquals(listOf("play ab 0 Title P P false"), player.calls)
        assertEquals(listOf(false, true, false), list.items.map { it.playing })
        player.state.value = player.state.value.copy(index = 1)
        pump()
        assertEquals(listOf(false, false, true), list.items.map { it.playing })
        player.state.value = player.state.value.copy(index = 0)
        pump()
        assertTrue(CPNowPlayingTemplate.sharedTemplate.upNextButtonEnabled)
        (stack.watcher as CPNowPlayingTemplateObserverProtocol).nowPlayingTemplateUpNextButtonTapped(CPNowPlayingTemplate.sharedTemplate)
        assertEquals(listOf<String?>("Song b"), (stack.templates.last() as CPListTemplate).items.map { it.text })
        tap((stack.templates.last() as CPListTemplate).items.single())
        assertEquals("jump 1", player.calls.last())
        assertEquals(3, stack.templates.size)
        player.state.value = player.state.value.copy(error = "This song can't be played")
        pump()
        assertEquals(listOf<Any?>("This song can't be played"), stack.alert?.titleVariants)
    }

    @Test fun says_what_to_do_when_signed_out() {
        session.account.value = null
        screen
        pump()
        assertEquals(emptyList(), tabs[0].items)
        assertEquals(listOf<Any?>(SignInNotice.title), tabs[0].emptyViewTitleVariants)
        music.shelves = listOf(Shelf("Mixed", listOf(card(CardKind.Song, "s"))))
        session.account.value = Account("Ben", "@ben")
        pump()
        assertEquals(listOf<String?>("Title s"), tabs[0].items.map { it.text })
    }

    @Test fun offline_offers_a_retry_and_returns_by_itself() {
        music.offline = true
        network.value = Network(online = false, cellular = false)
        screen
        pump()
        assertEquals(listOf<String?>("No connection"), tabs[0].items.map { it.text })
        music.offline = false
        music.shelves = listOf(Shelf("Mixed", listOf(card(CardKind.Song, "s"))))
        network.value = Network(online = true, cellular = true)
        pump()
        assertEquals(listOf<String?>("Title s"), tabs[0].items.map { it.text })
    }
}
