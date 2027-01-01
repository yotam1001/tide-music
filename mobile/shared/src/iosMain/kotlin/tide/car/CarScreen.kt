package tide.car

import kotlinx.cinterop.ExperimentalForeignApi
import kotlinx.cinterop.useContents
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.drop
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import platform.CarPlay.CPAlertAction
import platform.CarPlay.CPAlertActionStyleDefault
import platform.CarPlay.CPAlertTemplate
import platform.CarPlay.CPInterfaceController
import platform.CarPlay.CPInterfaceControllerDelegateProtocol
import platform.CarPlay.CPListItem
import platform.CarPlay.CPListItemAccessoryTypeDisclosureIndicator
import platform.CarPlay.CPListItemAccessoryTypeNone
import platform.CarPlay.CPListSection
import platform.CarPlay.CPListTemplate
import platform.CarPlay.CPNowPlayingImageButton
import platform.CarPlay.CPNowPlayingRepeatButton
import platform.CarPlay.CPNowPlayingShuffleButton
import platform.CarPlay.CPNowPlayingTemplate
import platform.CarPlay.CPNowPlayingTemplateObserverProtocol
import platform.CarPlay.CPTabBarTemplate
import platform.CarPlay.CPTabBarTemplateDelegateProtocol
import platform.CarPlay.CPTemplate
import platform.Foundation.NSDate
import platform.Foundation.NSError
import platform.Foundation.NSSelectorFromString
import platform.Foundation.timeIntervalSince1970
import platform.UIKit.UIImage
import platform.darwin.NSObject
import tide.AppGraph
import tide.car.CarLibrary.Choice
import tide.data.MusicError
import tide.platform.Network
import tide.player.DownloadStatus
import tide.player.Likes
import tide.player.RepeatMode
import tide.player.who
import tide.ui.state.LIKED_ID

/** What [CarScreen] needs of CPInterfaceController, which only works while a car is connected. */
@OptIn(ExperimentalForeignApi::class)
internal interface CarStack {
    val templates: List<*>
    val busyWithAlert: Boolean
    val displayScale: Double
    fun watch(delegate: CPInterfaceControllerDelegateProtocol?)
    fun root(template: CPTemplate)
    fun push(template: CPTemplate)
    fun pop()
    fun popToRoot()
    fun alert(template: CPAlertTemplate)
    fun dismissAlert()
}

/** With a completion, a refused change is reported there instead of thrown. */
@OptIn(ExperimentalForeignApi::class)
internal class RealCarStack(private val controller: CPInterfaceController) : CarStack {
    private val ignore: (Boolean, NSError?) -> Unit = { _, _ -> }
    override val templates get() = controller.templates
    override val busyWithAlert get() = controller.presentedTemplate != null
    override val displayScale get() = controller.carTraitCollection.displayScale
    override fun watch(delegate: CPInterfaceControllerDelegateProtocol?) { controller.delegate = delegate }
    override fun root(template: CPTemplate) = controller.setRootTemplate(template, animated = false, completion = ignore)
    override fun push(template: CPTemplate) = controller.pushTemplate(template, animated = true, completion = ignore)
    override fun pop() = controller.popTemplateAnimated(true, completion = ignore)
    override fun popToRoot() = controller.popToRootTemplateAnimated(false, completion = ignore)
    override fun alert(template: CPAlertTemplate) = controller.presentTemplate(template, animated = true, completion = ignore)
    override fun dismissAlert() = controller.dismissTemplateAnimated(true, completion = ignore)
}

/** Tide on the car's screen, from connecting to disconnecting. Needs no phone screen. Main thread only. */
@OptIn(ExperimentalForeignApi::class)
internal class CarScreen(
    private val stack: CarStack,
    private val graph: AppGraph,
    private val likes: Likes,
    private val network: StateFlow<Network>,
    /** Ends once it is known who is signed in. */
    private val sessionLoaded: Job,
    /** The app's own: a long list keeps loading after the car is gone, like the music itself. */
    appScope: CoroutineScope,
) {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val player = graph.player
    private val session = graph.session
    private val library = CarLibrary(graph.music, graph.downloads, player, appScope)
    private val artwork = stack.displayScale.coerceAtLeast(1.0).let { scale ->
        CarArtwork((CPListItem.maximumImageSize.useContents { width } * scale).toInt().coerceIn(60, 400), scale)
    }
    private val rowLimit = CPListTemplate.maximumItemCount.toInt()
    private val sectionLimit = CPListTemplate.maximumSectionCount.toInt()
    private val nowPlaying = CPNowPlayingTemplate.sharedTemplate

    private val tabs = listOf(
        Listing("home", "Home", "house.fill"),
        Listing("playlists", "Playlists", "music.note.list"),
        Listing("playlist/$LIKED_ID", "Liked songs", "heart.fill"),
        Listing("downloads", "Downloads", "arrow.down.circle.fill"),
    ).take(CPTabBarTemplate.maximumTabCount.toInt())
    private val opened = mutableListOf<Listing>()
    private val tabBar = CPTabBarTemplate(templates = tabs.map { it.template })

    // CarPlay keeps its delegates weakly.
    private val watcher = object : NSObject(), CPInterfaceControllerDelegateProtocol, CPTabBarTemplateDelegateProtocol, CPNowPlayingTemplateObserverProtocol {
        override fun templateDidAppear(aTemplate: CPTemplate, animated: Boolean) {
            opened.removeAll { page -> page.template !== aTemplate && stack.templates.none { it === page.template } }
            (tabs + opened).firstOrNull { it.template === aTemplate }?.refresh()
        }
        override fun tabBarTemplate(tabBarTemplate: CPTabBarTemplate, didSelectTemplate: CPTemplate) {
            tabs.firstOrNull { it.template === didSelectTemplate }?.refresh()
        }
        override fun nowPlayingTemplateUpNextButtonTapped(nowPlayingTemplate: CPNowPlayingTemplate) = showUpNext()
    }

    init {
        stack.watch(watcher)
        tabBar.delegate = watcher
        nowPlaying.addObserver(watcher)
        nowPlaying.upNextTitle = "Up next"
        stack.root(tabBar)
        tabs.first().refresh()
        watch()
    }

    fun close() {
        scope.cancel()
        artwork.close()
        nowPlaying.removeObserver(watcher)
        stack.watch(null)
    }

    private fun watch() {
        scope.launch { player.state.map { it.current?.videoId }.distinctUntilChanged().collect { id -> (tabs + opened).forEach { it.mark(id) } } }
        scope.launch {
            player.state.map { it.index >= 0 && it.index < it.queue.lastIndex }.distinctUntilChanged().collect { nowPlaying.upNextButtonEnabled = it }
        }
        scope.launch { likes.liked.collect(::showButtons) }
        // Otherwise a song that can't play is only silence.
        scope.launch { player.state.map { it.error }.distinctUntilChanged().filterNotNull().collect(::say) }
        scope.launch {
            graph.downloads.items.map { all -> all.filter { it.status == DownloadStatus.Done }.map { it.track.videoId } }
                .distinctUntilChanged().drop(1).collect { tabs.firstOrNull { it.node == "downloads" }?.reload() }
        }
        scope.launch {
            network.map { it.online }.distinctUntilChanged().drop(1).collect { online -> if (online) (tabs + opened).forEach { it.retry() } }
        }
        scope.launch {
            sessionLoaded.join()
            session.account.map { it.who }.distinctUntilChanged().drop(1).collect {
                // Nothing of the last listener stays on the screen.
                stack.popToRoot()
                opened.clear()
                tabs.forEach { it.reload(keepRows = false) }
            }
        }
    }

    private fun showButtons(liked: Boolean?) {
        val heart = CPNowPlayingImageButton(image = symbol(if (liked == true) "heart.fill" else "heart") ?: UIImage()) { likes.toggle() }
        heart.enabled = liked != null
        heart.selected = liked == true
        nowPlaying.updateNowPlayingButtons(
            listOf(
                CPNowPlayingShuffleButton { player.setShuffle(!player.state.value.shuffle) },
                CPNowPlayingRepeatButton { player.setRepeat(RepeatMode.entries[(player.state.value.repeat.ordinal + 1) % RepeatMode.entries.size]) },
                heart,
            ),
        )
    }

    private fun say(message: String) {
        if (stack.busyWithAlert) return
        val ok = CPAlertAction(title = "OK", style = CPAlertActionStyleDefault) { stack.dismissAlert() }
        stack.alert(CPAlertTemplate(titleVariants = listOf(message), actions = listOf(ok)))
    }

    private fun showNowPlaying() {
        // Pushing a template that is already there is an exception.
        if (stack.templates.none { it === nowPlaying }) stack.push(nowPlaying)
    }

    private fun showUpNext() {
        val state = player.state.value
        val coming = state.queue.drop(state.index + 1).take(rowLimit)
        if (coming.isEmpty()) return
        val items = coming.map { track ->
            item(track.title, track.artist, track.artworkUrl) {
                // The queue may have moved on since this list was made.
                val now = player.state.value
                val at = (now.index + 1..now.queue.lastIndex).firstOrNull { now.queue[it].videoId == track.videoId }
                if (at != null) player.jumpTo(at)
                stack.pop()
            }
        }
        stack.push(CPListTemplate(title = "Up next", sections = listOf(CPListSection(items = items))))
    }

    private fun choose(row: CarLibrary.Row) {
        val choice = row.choice
        if (choice is Choice.Open) {
            val page = Listing(choice.node, choice.title)
            opened += page
            stack.push(page.template)
            page.refresh()
        } else {
            library.play(choice)
            showNowPlaying()
        }
    }

    private fun item(title: String, detail: String, artworkUrl: String?, symbol: String = "music.note", leads: Boolean = false, tapped: () -> Unit): CPListItem {
        val item = CPListItem(
            text = title, detailText = detail.ifEmpty { null }, image = artwork.cached(artworkUrl) ?: symbol(symbol), accessoryImage = null,
            accessoryType = if (leads) CPListItemAccessoryTypeDisclosureIndicator else CPListItemAccessoryTypeNone,
        )
        item.handler = { _, done ->
            tapped()
            done?.invoke()
        }
        if (artworkUrl != null && artwork.cached(artworkUrl) == null) artwork.load(artworkUrl) { item.setImage(it) }
        return item
    }

    private fun symbol(name: String) = UIImage.systemImageNamed(name)

    /** One list of the library and the template that shows it. */
    private inner class Listing(val node: String, title: String, tabSymbol: String? = null) {
        val template = CPListTemplate(title = title, sections = emptyList<Any>())
        private var songs: List<Pair<String, CPListItem>> = emptyList()
        private var loading: Job? = null
        private var failed = false
        private var loadedAt = 0.0

        init {
            if (tabSymbol != null) {
                template.tabTitle = title
                template.tabImage = symbol(tabSymbol)
            }
            waiting(true)
        }

        fun refresh() {
            if (loading?.isActive != true && (failed || now() - loadedAt > FRESH_SECONDS)) reload()
        }

        fun retry() { if (failed) reload() }

        fun reload(keepRows: Boolean = true) {
            loading?.cancel()
            if (!keepRows || failed) { show(emptyList()); waiting(true) }
            loading = scope.launch {
                sessionLoaded.join()
                if (node != "downloads" && session.account.value == null) {
                    return@launch tell(if (session.rejected.value) noticeFor(MusicError.SignedOut()) else SignInNotice)
                }
                try {
                    val sections = fit(library.sections(node, rowLimit), sectionLimit, rowLimit)
                    failed = false
                    loadedAt = now()
                    if (sections.isEmpty()) tell(emptyNotice(node)) else show(sections)
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    failed = true
                    // Old rows are better than an error, except for someone who is no longer signed in.
                    val notice = noticeFor(e)
                    if (template.itemCount.toInt() == 0 || !notice.retry) tell(notice)
                }
            }
        }

        fun mark(playing: String?) = songs.forEach { (id, item) -> item.playing = id == playing }

        private fun show(sections: List<CarLibrary.Section>) {
            val marked = mutableListOf<Pair<String, CPListItem>>()
            template.updateSections(
                sections.map { section ->
                    val items = section.rows.map { row ->
                        val symbol = if (row.choice is Choice.Shuffle) "shuffle" else "music.note"
                        item(row.title, row.subtitle, row.artworkUrl, symbol, row.choice is Choice.Open) { choose(row) }
                            .also { item -> row.videoId?.let { marked += it to item } }
                    }
                    if (section.title == null) CPListSection(items = items) else CPListSection(items = items, header = section.title, sectionIndexTitle = null)
                },
            )
            songs = marked
            mark(player.state.value.current?.videoId)
        }

        /** CarPlay's empty view can't be tapped, so something worth retrying is a row. */
        private fun tell(notice: CarNotice) {
            waiting(false)
            songs = emptyList()
            template.emptyViewTitleVariants = listOf(notice.title)
            template.emptyViewSubtitleVariants = listOf(notice.detail)
            val retry = item(notice.title, notice.detail, null, "arrow.clockwise") { failed = true; reload() }
            template.updateSections(if (notice.retry) listOf(CPListSection(items = listOf(retry))) else emptyList<Any>())
        }

        private fun waiting(on: Boolean) {
            template.emptyViewTitleVariants = if (on) listOf("Loading…") else emptyList<Any>()
            template.emptyViewSubtitleVariants = emptyList<Any>()
            // iOS 18.4 and later.
            if (template.respondsToSelector(NSSelectorFromString("setShowsSpinnerWhileEmpty:"))) template.showsSpinnerWhileEmpty = on
        }
    }

    private fun now() = NSDate().timeIntervalSince1970

    private companion object { const val FRESH_SECONDS = 600.0 }
}
