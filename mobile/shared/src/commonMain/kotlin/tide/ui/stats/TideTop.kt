package tide.ui.stats

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.InlineTextContent
import androidx.compose.foundation.text.appendInlineContent
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.BlendMode
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.CompositingStrategy
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.clipPath
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.Placeholder
import androidx.compose.ui.text.PlaceholderVerticalAlign
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.withStyle
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.em
import androidx.compose.ui.unit.min
import androidx.compose.ui.unit.sp
import tide.data.YourTide
import tide.ui.parts.*
import tide.ui.state.*
import tide.ui.theme.Tide

/** The two most played things, as pictures. [face] is the artist's photo, or a cover until there is one. */
internal class Leaders(val tide: YourTide, val face: String?, val onSong: () -> Unit, val onArtist: () -> Unit, val onSongMenu: () -> Unit) {
    val song = tide.songs.first()
    val artist = tide.artists.first()
    val songKind = if (song.plays > 1) "Top song" else "Latest song"
}

/** The one large number. It fills the same part of the page at any text size: it is as large as it can be already. */
@Composable
internal fun Total(seconds: Int, modifier: Modifier = Modifier, part: Float = .225f) = BoxWithConstraints(modifier.fillMaxWidth().semantics(mergeDescendants = true) { contentDescription = "${spokenLength(seconds)} of listening" }) {
    val size = with(LocalDensity.current) { min(maxWidth * part, 104.dp).toSp() }
    Text(
        buildAnnotatedString {
            heardLength(seconds).split(" ").chunked(2).forEachIndexed { i, (number, unit) ->
                if (i > 0) append(" ")
                append(number)
                withStyle(SpanStyle(fontSize = size * .36f, letterSpacing = 0.em)) { append(" $unit") }
            }
        },
        Modifier.clearAndSetSemantics { }, Tide.colors.text, style = Tide.type.hero.copy(fontSize = size, lineHeight = size * .92f, letterSpacing = (-.005f).em), maxLines = 1, softWrap = false,
    )
}

/** What follows in brackets goes first, since few people would say it. */
private fun short(name: String): String {
    val bare = if (name.length <= 30) name else name.substringBefore(" (")
    return if (bare.length <= 30) bare else bare.take(29).trimEnd() + "…"
}
/** Keeps a Hebrew title in one piece inside an English sentence. */
private fun whole(name: String) = "\u2068${short(name)}\u2069"

/** What the number was made of, as a sentence with the covers in it. Every part of it is a count, so it is always true. */
@Composable
internal fun Story(tide: YourTide, face: String?, modifier: Modifier = Modifier) {
    val c = Tide.colors
    val song = tide.songs.firstOrNull() ?: return
    val artist = tide.artists.first()
    val loud = SpanStyle(color = c.text)
    val text = buildAnnotatedString {
        // Nothing was played twice: then no song leads, and the first is the one heard last.
        if (song.plays == 1 && tide.plays > 1) append("You played ${grouped(tide.songs.size)} songs, most recently ") else append("You played ")
        appendInlineContent("song", " "); append(" ")
        withStyle(loud) { append(whole(song.track.title)) }
        if (song.plays > 1 || tide.plays == 1) append(" ${if (song.plays == 1) "once" else if (song.plays == 2) "twice" else "${grouped(song.plays)} times"}")
        append(", spent ${if (tide.older) "about " else ""}${heardLength(artist.seconds)} with "); appendInlineContent("artist", " "); append(" ")
        withStyle(loud) { append(whole(artist.artist.name)) }
        val best = bestTime(tide)
        append(if (best == null) " " else if (best == "today") " and heard it all " else " and listened most ")
        withStyle(loud) { append(best ?: spanWords(tide.span)) }
        append(".")
    }
    val room = Placeholder(1.28.em, 1.18.em, PlaceholderVerticalAlign.TextCenter)
    val side = with(LocalDensity.current) { (Tide.type.section.fontSize * 1.18f).toDp() }
    Text(
        text, modifier, c.text.copy(alpha = .66f), style = Tide.type.section.copy(lineHeight = Tide.type.section.fontSize * 1.42f),
        inlineContent = mapOf(
            "song" to InlineTextContent(room) { TrackArt(song.track, side, corner = 5.dp) },
            "artist" to InlineTextContent(room) { Art(face ?: artist.track.artworkUrl, artist.artist.name, Cover.Artist, side, shape = CircleShape) },
        ),
    )
}

// Direction A: the number and its story first, then two pictures side by side.

@Composable
internal fun PicturePair(leaders: Leaders, modifier: Modifier = Modifier) = BoxWithConstraints(modifier.fillMaxWidth()) {
    val gap = 14.dp
    val side = (maxWidth - gap) / 2
    val high = min(side * 1.24f, 300.dp)
    Row(horizontalArrangement = Arrangement.spacedBy(gap)) {
        Picture(leaders.song.track.artworkUrl, leaders.song.track.title, Cover.Song, leaders.songKind, leaders.song.track.title, count(leaders.song.plays, "play"), side, high, leaders.onSongMenu, leaders.onSong)
        Picture(leaders.face ?: leaders.artist.track.artworkUrl, leaders.artist.artist.name, Cover.Artist, "Top artist", leaders.artist.artist.name, heardLength(leaders.artist.seconds), side, high, null, leaders.onArtist)
    }
}

/** A picture with its place hanging over the corner: in the page's ink outside it, and white on it. */
@Composable
private fun Picture(url: String?, seed: String, cover: Cover, kind: String, name: String, detail: String, wide: Dp, high: Dp, onMenu: (() -> Unit)?, onClick: () -> Unit) {
    val c = Tide.colors
    val shape = RoundedCornerShape(20.dp)
    val hang = 30.dp
    Box(Modifier.size(wide, high + hang).tap(onClick, onMenu, if (cover == Cover.Song) "Play" else "Open").semantics(mergeDescendants = true) { }) {
        Numeral(1, c.text, Modifier.offset(x = 8.dp, y = (-4).dp))
        Box(Modifier.padding(top = hang).fillMaxSize().clip(shape)) {
            ArtFill(url, seed, cover, high)
            Spacer(Modifier.fillMaxSize().drawBehind {
                drawRect(Brush.radialGradient(listOf(Color.Black.copy(alpha = .46f), Color.Transparent), Offset.Zero, size.width * .9f))
                drawRect(Brush.verticalGradient(.42f to Color.Transparent, .74f to Color.Black.copy(alpha = .50f), 1f to Color.Black.copy(alpha = .78f)))
            })
            Numeral(1, c.onPhoto, Modifier.offset(x = 8.dp, y = -hang - 4.dp))
            Column(Modifier.align(Alignment.BottomStart).padding(horizontal = 14.dp, vertical = 12.dp)) {
                Words(kind, Tide.type.tiny, color = c.onPhoto.copy(alpha = .80f))
                Words(name, Tide.type.card, color = c.onPhoto, lines = 2)
                Words(detail, Tide.type.meta, color = c.onPhoto.copy(alpha = .80f))
            }
        }
    }
}

@Composable
private fun Numeral(n: Int, ink: Color, modifier: Modifier, high: Dp = 92.dp) {
    val size = with(LocalDensity.current) { high.toSp() }
    Text("$n", modifier.wrapContentSize(Alignment.TopStart, unbounded = true).clearAndSetSemantics { }, ink, style = Tide.type.hero.copy(fontSize = size, lineHeight = size * .86f, letterSpacing = 0.em), softWrap = false)
}

// Direction B: the song and the artist fill the top of the page and melt into it, divided by a swell.

@Composable
internal fun Diptych(leaders: Leaders, high: Dp, modifier: Modifier = Modifier) {
    val c = Tide.colors
    Box(modifier.fillMaxWidth().height(high)) {
        Box(Modifier.fillMaxSize().graphicsLayer { compositingStrategy = CompositingStrategy.Offscreen }.drawWithContent {
            drawContent()
            drawRect(Brush.verticalGradient(0f to Color.Black.copy(alpha = .56f), .20f to Color.Black.copy(alpha = .30f), .38f to Color.Transparent))
            drawRect(Brush.verticalGradient(.52f to Color.Black, .80f to Color.Black.copy(alpha = .34f), 1f to Color.Transparent), blendMode = BlendMode.DstIn)
        }) {
            BoxWithConstraints(Modifier.fillMaxSize()) {
                val reach = maxWidth * .5f + 26.dp
                Box(Modifier.width(reach).fillMaxHeight()) { ArtFill(leaders.song.track.artworkUrl, leaders.song.track.title, Cover.Song, high, ratio = reach / high) }
                Box(Modifier.align(Alignment.TopEnd).width(reach).fillMaxHeight().drawWithContent {
                    val right = layoutDirection == LayoutDirection.Rtl
                    val seam = 52.dp.toPx()
                    fun x(part: Float) = if (right) size.width - seam * part else seam * part
                    val line = Path().apply { moveTo(x(.9f), 0f); cubicTo(x(1.35f), size.height * .30f, x(-.35f), size.height * .52f, x(.25f), size.height) }
                    val inside = Path().apply { addPath(line); lineTo(x(.25f) + (if (right) -1 else 1) * size.width, size.height); lineTo(x(.9f) + (if (right) -1 else 1) * size.width, 0f); close() }
                    clipPath(inside) { this@drawWithContent.drawContent() }
                    drawPath(line, Color.White.copy(alpha = .92f), style = Stroke(2.5.dp.toPx()))
                }) { ArtFill(leaders.face ?: leaders.artist.track.artworkUrl, leaders.artist.artist.name, Cover.Artist, high, ratio = reach / high) }
            }
        }
        Row(Modifier.fillMaxSize().padding(horizontal = LocalEdges.current.side), Arrangement.spacedBy(18.dp)) {
            Half(c.text, leaders.songKind, leaders.song.track.title, count(leaders.song.plays, "play"), "Play", leaders.onSongMenu, leaders.onSong)
            Half(c.text, "Top artist", leaders.artist.artist.name, heardLength(leaders.artist.seconds), "Open", null, leaders.onArtist)
        }
    }
}

@Composable
private fun RowScope.Half(ink: Color, kind: String, name: String, detail: String, verb: String, onMenu: (() -> Unit)?, onClick: () -> Unit) {
    Column(Modifier.weight(1f).fillMaxHeight().tap(onClick, onMenu, verb), Arrangement.Bottom) {
        Numeral(1, ink, Modifier.offset(x = (-4).dp), 118.dp)
        // As high with a short name as with a long one, so the two places stand on one line.
        Column(Modifier.padding(top = 2.dp).heightIn(min = with(LocalDensity.current) { 78.sp.toDp() })) {
            Words(kind, Tide.type.tiny, color = ink.copy(alpha = .78f))
            Words(name, Tide.type.card, color = ink, lines = 2)
            Words(detail, Tide.type.meta, color = ink.copy(alpha = .78f))
        }
    }
}
