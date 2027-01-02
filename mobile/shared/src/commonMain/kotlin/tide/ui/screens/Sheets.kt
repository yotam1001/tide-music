package tide.ui.screens

import androidx.compose.foundation.layout.*
import androidx.compose.material3.Icon
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.text.input.KeyboardCapitalization
import androidx.compose.ui.unit.dp
import tide.model.*
import tide.player.DownloadStatus
import tide.ui.parts.*
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import tide.ui.player.Order
import tide.ui.player.sleepWords
import tide.ui.player.speedWords
import tide.ui.state.*
import tide.ui.theme.Icons
import tide.ui.theme.Tide
import kotlin.math.roundToInt

fun sheetTitle(sheet: Sheet) = when (sheet) {
    is Sheet.Song -> "Options for ${sheet.track.title}"; is Sheet.AddToPlaylist -> if (sheet.instead == null) "Add to playlist" else "Keep it in"; is Sheet.HowToShuffle -> "Shuffle"; is Sheet.NewPlaylist -> "New playlist"
    is Sheet.PlaylistMenu -> "Options for ${sheet.card.title}"; is Sheet.Rename -> "Rename playlist"; is Sheet.Delete -> "Delete playlist"; is Sheet.Artists -> "Artists"
    Sheet.Sleep -> "Sleep timer"; Sheet.Speed -> "Playback speed"; is Sheet.OfPath -> "Options for the path"; Sheet.Accounts -> "Accounts"; Sheet.SignOut -> "Sign out"; Sheet.ForgetListening -> "Delete your listening"
}

@Composable
fun ColumnScope.SheetContent(sheet: Sheet) = when (sheet) {
    is Sheet.Song -> SongMenu(sheet.track, sheet.from)
    is Sheet.AddToPlaylist -> AddToPlaylist(sheet.tracks, sheet.instead)
    is Sheet.HowToShuffle -> HowToShuffle(sheet.start)
    is Sheet.NewPlaylist -> NameSheet("New playlist", "", "Create") { ui, name -> ui.createPlaylist(name, sheet.tracks) }
    is Sheet.PlaylistMenu -> CollectionMenu(sheet.card)
    is Sheet.Rename -> NameSheet("Rename playlist", sheet.card.title, "Rename") { ui, name -> ui.renamePlaylist(sheet.card, name) }
    is Sheet.Delete -> Confirm("Delete ${sheet.card.title}?", "This removes the playlist from YouTube Music on all your devices. The songs stay available.", "Delete") { it.deletePlaylist(sheet.card) }
    is Sheet.Artists -> ArtistChoice(sheet.track)
    is Sheet.OfPath -> PathMenu(sheet.from, sheet.to)
    Sheet.Sleep -> SleepSheet()
    Sheet.Speed -> SpeedSheet()
    Sheet.Accounts -> AccountsSheet()
    Sheet.SignOut -> Confirm("Sign out?", "Your downloads stay on this phone, and Your tide starts again from nothing. Sign in again any time.", "Sign out") { ui -> ui.sheet = null; ui.act("Couldn't sign out", "Signed out") { ui.graph.session.signOut() } }
    Sheet.ForgetListening -> Confirm("Delete your listening?", "Your tide starts again from nothing. This can't be undone, and your YouTube Music history stays as it is.", "Delete") { ui -> ui.sheet = null; ui.forgetListening() }
}

@Composable
private fun SongMenu(track: Track, from: SongOrigin) {
    val ui = LocalUi.current
    val c = Tide.colors
    LaunchedEffect(track.videoId) { ui.learnRating(track.videoId) }
    val downloads = ui.graph.downloads.items.collectAsState()
    // Not its progress, which would make the menu again several times a second.
    val saved by remember(track.videoId) { derivedStateOf { downloads.value.firstOrNull { it.track.videoId == track.videoId }?.status } }
    val rating = ui.ratings[track.videoId]
    fun run(action: () -> Unit) { ui.sheet = null; action() }
    Row(Modifier.padding(start = 20.dp, end = 12.dp, top = 8.dp, bottom = 12.dp), verticalAlignment = Alignment.CenterVertically) {
        TrackArt(track, 56.dp)
        Column(Modifier.weight(1f).padding(horizontal = 14.dp)) { Words(track.title, Tide.type.card, lines = 2); Words(track.artist, Tide.type.meta, Modifier.padding(top = 1.dp), c.muted) }
        IconAction(if (rating == Rating.Disliked) Icons.DislikeOn else Icons.Dislike, if (rating == Rating.Disliked) "Remove dislike" else "Dislike", tint = if (rating == Rating.Disliked) c.accentInk else c.text) { ui.rate(track, Rating.Disliked) }
        IconAction(if (rating == Rating.Liked) Icons.LikeOn else Icons.Like, if (rating == Rating.Liked) "Remove like" else "Like", tint = if (rating == Rating.Liked) c.accentInk else c.text) { ui.rate(track, Rating.Liked) }
    }
    Hairline(Modifier.padding(horizontal = 20.dp))
    Spacer(Modifier.height(6.dp))
    if (from != SongOrigin.Player) {
        MenuRow(Icons.PlayNext, "Play next") { run { ui.playNext(listOf(track)) } }
        if (from !is SongOrigin.Queue) MenuRow(Icons.AddToQueue, "Add to queue") { run { ui.addToQueue(listOf(track)) } }
    }
    MenuRow(Icons.Radio, "Start song radio") { run { ui.player.playRadio(track); ui.say("Starting radio") } }
    MenuRow(Icons.Path, "Path to another song") { run { ui.path = tide.ui.path.PathStage(track) } }
    MenuRow(Icons.AddToPlaylist, "Add to playlist") { ui.sheet = Sheet.AddToPlaylist(listOf(track)) }
    if (from != SongOrigin.Player && from !is SongOrigin.Queue) MenuRow(Icons.Check, "Select songs") { run { ui.choose(track) } }
    when (saved) {
        DownloadStatus.Done -> MenuRow(Icons.Downloaded, "Remove download", tint = c.accentInk) { run { ui.graph.downloads.remove(setOf(track.videoId)); ui.say("Removed from downloads") } }
        DownloadStatus.Queued, DownloadStatus.Downloading -> MenuRow(Icons.Close, "Cancel download") { run { ui.graph.downloads.remove(setOf(track.videoId)) } }
        else -> MenuRow(Icons.Download, "Download") { run { ui.download(listOf(track)) } }
    }
    MenuRow(Icons.Person, "Go to artist") { ui.openArtist(track) }
    track.artists.firstOrNull { it.name.isNotBlank() }?.let { artist ->
        val blocked = ui.isBlocked(artist)
        MenuRow(Icons.Block, if (blocked) "Recommend ${artist.name} again" else "Don't recommend ${artist.name}") { run { ui.block(artist, !blocked) } }
    }
    if (track.albumId != null) MenuRow(Icons.Disc, "Go to album") { run { ui.openAlbum(track) } }
    if (from == SongOrigin.Player) {
        MenuRow(Icons.Sleep, "Sleep timer") { ui.sheet = Sheet.Sleep }
        MenuRow(Icons.Speed, "Playback speed") { ui.sheet = Sheet.Speed }
    }
    MenuRow(Icons.Share, "Share") { run { ui.share(track) } }
    MenuRow(Icons.Lyrics, "Share lyrics") { run { ui.lyricDraft = LyricDraft(track) } }
    if (from is SongOrigin.Queue) MenuRow(Icons.Trash, "Remove from queue") { run { if (ui.player.state.value.queue.getOrNull(from.index)?.videoId == track.videoId) ui.player.removeAt(from.index) } }
    if (from is SongOrigin.Playlist) MenuRow(Icons.Trash, "Remove from this playlist") { run { ui.playlist(Card(CardKind.Playlist, from.id, "")).remove(track) } }
}

/** For playlists and albums. */
@Composable
private fun CollectionMenu(card: Card) {
    val ui = LocalUi.current
    val album = card.kind == CardKind.Album
    val mine = !album && ui.library.playlists.items.any { it.id == card.id } && card.id != LIKED_ID && !card.id.startsWith("RD")
    fun run(action: () -> Unit) { ui.sheet = null; action() }
    fun withTracks(then: (List<Track>) -> Unit) = run {
        ui.act("Couldn't open ${card.title}") {
            then(if (album) ui.music.album(card.id).tracks else ui.playlist(card).let { model -> if (model.page.value == null || model.page.stale) model.page.reload().join(); model.page.error?.let { throw it }; model.tracks.all() })
        }
    }
    Row(Modifier.padding(start = 20.dp, end = 20.dp, top = 8.dp, bottom = 12.dp), verticalAlignment = Alignment.CenterVertically) {
        CardArt(card, 56.dp)
        Column(Modifier.weight(1f).padding(start = 14.dp)) { Words(card.title, Tide.type.card, lines = 2); if (card.subtitle.isNotEmpty()) Words(card.subtitle, Tide.type.meta, Modifier.padding(top = 1.dp), Tide.colors.muted) }
    }
    Hairline(Modifier.padding(horizontal = 20.dp))
    Spacer(Modifier.height(6.dp))
    MenuRow(Icons.Play, "Play") { run { ui.playAll(card) } }
    val shuffled by ui.graph.settings.settings.collectAsState()
    MenuRow(Icons.Shuffle, "Shuffle", if (shuffled.smartShuffle) "With a new song now and then" else null) { run { ui.playAll(card, shuffle = true) } }
    MenuRow(Icons.PlayNext, "Play next") { withTracks(ui::playNext) }
    MenuRow(Icons.AddToQueue, "Add to queue") { withTracks(ui::addToQueue) }
    MenuRow(Icons.AddToPlaylist, "Add to another playlist") { withTracks { ui.sheet = Sheet.AddToPlaylist(it) } }
    MenuRow(Icons.Download, "Download") { withTracks(ui::download) }
    if (card.id != LIKED_ID) {
        val account by ui.graph.session.account.collectAsState()
        val pinned = ui.isPinned(card)
        if (account != null) MenuRow(Icons.Pin, if (pinned) "Remove from Home" else "Pin to Home") { run { ui.pin(card, !pinned) } }
        MenuRow(Icons.Share, "Share") { run { ui.share(card) } }
    }
    if (mine) {
        MenuRow(Icons.Edit, "Rename") { ui.sheet = Sheet.Rename(card) }
        MenuRow(Icons.Trash, "Delete playlist") { ui.sheet = Sheet.Delete(card) }
    }
}

@Composable
private fun HowToShuffle(start: () -> Unit) {
    val ui = LocalUi.current
    val settings by ui.graph.settings.settings.collectAsState()
    SheetTitle("Shuffle", "The next one starts the same way")
    for (order in listOf(Order.Shuffled, Order.Smart)) {
        val smart = order == Order.Smart
        val on = settings.smartShuffle == smart
        MenuRow(order.icon, order.label, order.does, Modifier.semantics { selected = on }, if (on) Tide.colors.accentInk else Tide.colors.muted, trailing = if (on) ({ Icon(Icons.Check, null, Modifier.size(20.dp), Tide.colors.accentInk) }) else null) {
            ui.sheet = null
            ui.graph.settings.update { it.copy(smartShuffle = smart) }
            start()
        }
    }
}

@Composable
private fun AddToPlaylist(tracks: List<Track>, instead: Card?) {
    val ui = LocalUi.current
    val account by ui.graph.session.account.collectAsState()
    SheetTitle(if (instead == null) "Add to playlist" else "Keep it in", if (tracks.size == 1) tracks[0].title else count(tracks.size, "song"))
    if (account == null) {
        Words("Playlists are kept in your YouTube Music account.", Tide.type.body, Modifier.padding(horizontal = 20.dp), Tide.colors.muted, lines = 3)
        MainButton("Sign in", Modifier.padding(20.dp)) { ui.sheet = null; ui.signIn() }
        return
    }
    val playlists = ui.library.playlists
    LaunchedEffect(Unit) { playlists.ensure() }
    if (instead == null) MenuRow(Icons.Plus, "New playlist", tint = Tide.colors.accentInk, ink = Tide.colors.accentInk) { ui.sheet = Sheet.NewPlaylist(tracks) }
    CompositionLocalProvider(LocalEdges provides Edges(side = 20.dp)) {
        // Mixes are YouTube's to fill, not the listener's.
        if (instead != null && instead.id != LIKED_ID) CardRow(LikedSongs, art = 44.dp) { ui.moveKept(tracks[0], instead, LikedSongs) }
        playlists.items.filter { !it.id.startsWith("RD") && it.id != instead?.id }.forEach { card -> CardRow(card, art = 44.dp) { if (instead == null) ui.addToPlaylist(card, tracks) else ui.moveKept(tracks[0], instead, card) } }
        when {
            playlists.initial -> RowBones(4, 44.dp)
            playlists.error != null -> FailedRow(playlists.error!!) { playlists.retry() }
            playlists.hasMore -> TextAction("Show more", Modifier.padding(horizontal = 8.dp)) { playlists.more() }
        }
    }
}

@Composable
private fun NameSheet(title: String, start: String, verb: String, done: (TideUi, String) -> Unit) {
    val ui = LocalUi.current
    var name by remember { mutableStateOf(start) }
    val focus = remember { FocusRequester() }
    val ok = name.isNotBlank() && name.trim() != start
    fun go() { if (ok) done(ui, name.trim()) }
    SheetTitle(title)
    Field(name, { name = it.take(150) }, "Playlist name", Modifier.fillMaxWidth().padding(horizontal = 20.dp).focusRequester(focus), capitals = KeyboardCapitalization.Sentences, onDone = ::go)
    Row(Modifier.fillMaxWidth().padding(20.dp), Arrangement.spacedBy(10.dp, Alignment.End)) {
        QuietButton("Cancel") { ui.sheet = null }
        MainButton(verb, enabled = ok, onClick = ::go)
    }
    LaunchedEffect(Unit) { focus.requestFocus() }
}

@Composable
private fun Confirm(title: String, body: String, verb: String, run: (TideUi) -> Unit) {
    val ui = LocalUi.current
    SheetTitle(title, body)
    Row(Modifier.fillMaxWidth().padding(20.dp), Arrangement.spacedBy(10.dp, Alignment.End)) {
        QuietButton("Cancel") { ui.sheet = null }
        MainButton(verb) { run(ui) }
    }
}

@Composable
private fun ArtistChoice(track: Track) {
    val ui = LocalUi.current
    SheetTitle("Artists", track.title)
    track.artists.filter { it.id.isNotEmpty() }.forEach { artist -> MenuRow(Icons.Person, artist.name) { ui.open(Route.Artist(Card(CardKind.Artist, artist.id, artist.name))) } }
}

@Composable
private fun PathMenu(from: Track, to: Track) {
    val ui = LocalUi.current
    val path = ui.path(from, to)
    MenuRow(Icons.Path, if (path.looking) "Looking for another way" else "Another way") { ui.sheet = null; path.look(another = true) }
    MenuRow(Icons.AddToPlaylist, "Save as playlist") { ui.sheet = null; if (ui.graph.session.account.value == null) ui.say("Sign in to save it as a playlist", "Sign in") { ui.signIn() } else ui.createPlaylist(path.title, path.songs) }
}

@Composable
private fun SleepSheet() {
    val ui = LocalUi.current
    val state by ui.queue.collectAsState()
    val left = sleepWords(state.sleepAtEpochMs, false)
    SheetTitle("Sleep timer", if (left != null) "Music stops in $left" else "The music stops by itself")
    for (minutes in listOf(15, 30, 45, 60, 90)) MenuRow(Icons.Sleep, if (minutes == 60) "1 hour" else if (minutes == 90) "1 hour 30 minutes" else "$minutes minutes") {
        ui.player.sleepIn(minutes); ui.sheet = null; ui.say("Music stops in ${if (minutes == 60) "1 hour" else "$minutes minutes"}")
    }
    MenuRow(Icons.Note, "When this song ends", trailing = if (state.sleepAfterTrack) ({ Icon(Icons.Check, "On", Modifier.size(20.dp), Tide.colors.accentInk) }) else null) { ui.player.sleepAfterTrack(!state.sleepAfterTrack); ui.sheet = null }
    if (left != null || state.sleepAfterTrack) MenuRow(Icons.Close, "Turn off", tint = Tide.colors.accentInk, ink = Tide.colors.accentInk) { ui.player.sleepIn(null); ui.player.sleepAfterTrack(false); ui.sheet = null; ui.say("Sleep timer off") }
}

@Composable
private fun SpeedSheet() {
    val ui = LocalUi.current
    val settings by ui.graph.settings.settings.collectAsState()
    val speed = settings.audio.speed
    var shown by remember(speed) { mutableStateOf(speed) }
    fun set(v: Float) = ui.graph.settings.update { it.copy(audio = it.audio.copy(speed = v)) }
    SheetTitle("Playback speed", "The pitch stays the same")
    Column(Modifier.padding(horizontal = 20.dp), horizontalAlignment = Alignment.CenterHorizontally) {
        Words(speedWords(shown), Tide.type.hero, Modifier.padding(top = 8.dp))
        Rail({ (shown - .5f) / 1.5f }, "Speed", { speedWords(.5f + it * 1.5f) }, steps = 30, onChange = { shown = ((.5f + it * 1.5f) * 20).roundToInt() / 20f }) { set(((.5f + it * 1.5f) * 20).roundToInt() / 20f) }
        FlowRow(Modifier.padding(bottom = 12.dp), Arrangement.spacedBy(8.dp, Alignment.CenterHorizontally)) { listOf(.75f, 1f, 1.25f, 1.5f, 2f).forEach { v -> Chip(speedWords(v), v == speed) { set(v) } } }
    }
}

@Composable
private fun AccountsSheet() {
    val ui = LocalUi.current
    val current by ui.graph.session.account.collectAsState()
    val loader = remember { Loader(ui.scope) { ui.graph.session.accounts() } }
    LaunchedEffect(Unit) { loader.ensure() }
    SheetTitle("Accounts", "Your library and likes follow the account you pick")
    val accounts = loader.value ?: listOfNotNull(current)
    accounts.forEach { account ->
        val on = account.index == current?.index && account.pageId == current?.pageId
        Row(
            Modifier.fillMaxWidth().tap({ ui.sheet = null; if (!on) ui.act("Couldn't switch account", "Switched to ${account.name}") { ui.graph.session.switchTo(account) } }, label = "Use this account").heightIn(min = 60.dp).padding(horizontal = 20.dp, vertical = 8.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Avatar(account, 40.dp)
            Column(Modifier.weight(1f).padding(horizontal = 14.dp)) { Words(account.name, Tide.type.row); if (account.handle.isNotEmpty()) Words(account.handle, Tide.type.meta, color = Tide.colors.muted) }
            if (on) Icon(Icons.Check, "In use", Modifier.size(22.dp), Tide.colors.accentInk)
        }
    }
    CompositionLocalProvider(LocalEdges provides Edges(side = 20.dp)) { loader.error?.let { FailedRow(it) { loader.reload() } } }
    if (ui.graph.listening != null) MenuRow(Icons.Waves, "Your tide", "What you've been listening to") { ui.tellTide() }
    MenuRow(Icons.Plus, "Use a different account") { ui.sheet = null; ui.signIn() }
    MenuRow(Icons.Settings, "Settings") { ui.open(Route.Settings) }
    MenuRow(Icons.Close, "Sign out") { ui.sheet = Sheet.SignOut }
}
