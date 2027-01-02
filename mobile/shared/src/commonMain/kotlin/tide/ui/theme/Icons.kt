package tide.ui.theme

import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.PathFillType
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.graphics.vector.addPathNodes
import androidx.compose.ui.unit.dp
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.sin

private class Glyph(val builder: ImageVector.Builder) {
    fun line(path: String, width: Float = 1.7f) = builder.addPath(
        addPathNodes(path), stroke = SolidColor(Color.Black), strokeLineWidth = width, strokeLineCap = StrokeCap.Round, strokeLineJoin = StrokeJoin.Round,
    )
    fun fill(path: String, evenOdd: Boolean = false) = builder.addPath(
        addPathNodes(path), pathFillType = if (evenOdd) PathFillType.EvenOdd else PathFillType.NonZero, fill = SolidColor(Color.Black),
        // A hairline in the same ink rounds the corners, so solid glyphs sit with the drawn ones.
        stroke = SolidColor(Color.Black), strokeLineWidth = 1.2f, strokeLineJoin = StrokeJoin.Round, strokeLineCap = StrokeCap.Round,
    )
}

private fun icon(name: String, mirror: Boolean = false, turn: Float = 0f, draw: Glyph.() -> Unit): ImageVector {
    val builder = ImageVector.Builder(name, 24.dp, 24.dp, 24f, 24f, autoMirror = mirror)
    if (turn != 0f) builder.addGroup(rotate = turn, pivotX = 12f, pivotY = 12f)
    Glyph(builder).draw()
    if (turn != 0f) builder.clearGroup()
    return builder.build()
}

private fun circle(x: Float, y: Float, r: Float) = "M${x - r} ${y}a$r $r 0 1 0 ${2 * r} 0a$r $r 0 1 0 ${-2 * r} 0Z"

private const val THUMB = "M7.5 10.8 11 3.6c1.7 0 2.9 1.3 2.7 3l-.4 3h5c1.5 0 2.6 1.4 2.2 2.9l-1.5 5.6c-.3 1.2-1.4 2.1-2.7 2.1H7.5Z"
private const val THUMB_BASE = "M7.5 10.8H4.6c-.6 0-1 .4-1 1v7.4c0 .6.4 1 1 1h2.9"
private const val HEART = "M12 20S3.6 15.2 3.6 9.2C3.6 6.5 5.7 4.5 8.1 4.5c1.6 0 3.1.9 3.9 2.3.8-1.4 2.3-2.3 3.9-2.3 2.4 0 4.5 2 4.5 4.7C20.4 15.2 12 20 12 20Z"
private const val HOUSE = "M4 10.6 12 4l8 6.6V19c0 .6-.4 1-1 1h-4.6v-5.4H9.6V20H5c-.6 0-1-.4-1-1Z"
private const val ARROW_LOOP = "M17 3.5 20 6.5 17 9.5M4 11.5V9.5a3 3 0 0 1 3-3H20M7 20.5 4 17.5 7 14.5M20 12.5v2a3 3 0 0 1-3 3H4"

/** A screen that is open at the corner where the waves come in. */
private const val SCREEN = "M3.8 8.6V6.5c0-.8.6-1.4 1.4-1.4h13.6c.8 0 1.4.6 1.4 1.4v11c0 .8-.6 1.4-1.4 1.4h-4.6"
private const val CAST_WAVES = "M3.8 11.9a7 7 0 0 1 7 7M3.8 15.4a3.5 3.5 0 0 1 3.5 3.5"

object Icons {
    val Home = icon("Home") { line(HOUSE) }
    val HomeOn = icon("HomeOn") { fill(HOUSE) }
    val Search = icon("Search") { line(circle(10.8f, 10.8f, 6.3f)); line("M15.5 15.5 20 20") }
    val SearchOn = icon("SearchOn") { line(circle(10.8f, 10.8f, 6.1f), 2.6f); line("M15.7 15.7 20 20", 2.6f) }
    val Library = icon("Library") { line("M4.5 4.5v15M9 4.5v15M13.2 5l3.9-1 3.9 14.7-3.9 1Z") }
    val LibraryOn = icon("LibraryOn") { line("M4.5 4.5v15M9 4.5v15", 2.6f); fill("M13.2 5l3.9-1 3.9 14.7-3.9 1Z") }
    val People = icon("People") { line(circle(9f, 8f, 3.4f)); line("M3 19.5c0-3.3 2.5-5.5 6-5.5s6 2.2 6 5.5M16 4.9a3.3 3.3 0 0 1 0 6.3M17.5 14.3c2.1.7 3.5 2.6 3.5 5.2") }
    val Grid = icon("Grid") { line("M4.5 4.5h6v6h-6ZM13.5 4.5h6v6h-6ZM4.5 13.5h6v6h-6ZM13.5 13.5h6v6h-6Z") }
    val Rows = icon("Rows") { line("M4 5.5h3v3H4ZM4 15.5h3v3H4ZM11 7h9M11 17h9") }
    val Palette = icon("Palette") { line("M12 3.8a8.2 8.2 0 1 0 0 16.4c1.3 0 1.9-.9 1.7-1.9-.3-1.5.6-2.6 2-2.6h1.9a2.9 2.9 0 0 0 2.8-3A8.3 8.3 0 0 0 12 3.8Z"); fill(circle(8f, 10.4f, .7f)); fill(circle(12f, 7.8f, .7f)); fill(circle(16f, 10.2f, .7f)) }
    val Info = icon("Info") { line(circle(12f, 12f, 8.2f)); line("M12 11v5"); fill(circle(12f, 8f, .5f)) }
    val PeopleOn = icon("PeopleOn") { fill(circle(9f, 8f, 3.4f)); fill("M3 19.5c0-3.3 2.5-5.5 6-5.5s6 2.2 6 5.5Z"); line("M16 4.9a3.3 3.3 0 0 1 0 6.3M17.5 14.3c2.1.7 3.5 2.6 3.5 5.2", 2.6f) }
    val Play = icon("Play") { fill("M8 5.2 18.6 12 8 18.8Z") }
    val Pause = icon("Pause") { fill("M7.2 5.5h2.4v13H7.2ZM14.4 5.5h2.4v13h-2.4Z") }
    val Next = icon("Next") { fill("M6 6 15 12 6 18Z"); line("M18.3 6v12", 2f) }
    val Previous = icon("Previous") { fill("M18 6 9 12 18 18Z"); line("M5.7 6v12", 2f) }
    val Shuffle = icon("Shuffle") { line("M3.5 7h2.8c1.3 0 2.4.6 3.1 1.7l4.3 6.6c.7 1.1 1.8 1.7 3.1 1.7h3.4M3.5 17h2.8c1.3 0 2.4-.6 3.1-1.7l.5-.8M13.2 9.5l.5-.8C14.4 7.6 15.5 7 16.8 7h3.4M17.7 4.4 20.3 7 17.7 9.6M17.7 14.4 20.3 17 17.7 19.6") }
    val Repeat = icon("Repeat") { line(ARROW_LOOP) }
    val RepeatOne = icon("RepeatOne") { line(ARROW_LOOP); line("M11.2 10.6 12.4 10v4.2", 1.5f) }
    val Like = icon("Like") { line(THUMB); line(THUMB_BASE) }
    val LikeOn = icon("LikeOn") { fill(THUMB); fill("$THUMB_BASE Z") }
    val Dislike = icon("Dislike", turn = 180f) { line(THUMB); line(THUMB_BASE) }
    val DislikeOn = icon("DislikeOn", turn = 180f) { fill(THUMB); fill("$THUMB_BASE Z") }
    val Heart = icon("Heart") { fill(HEART) }
    val Lyrics = icon("Lyrics") { line("M9 6.5a3 3 0 0 1 6 0v5a3 3 0 0 1-6 0ZM5.5 11.5a6.5 6.5 0 0 0 13 0M12 18v3M9 21h6") }
    val Queue = icon("Queue", mirror = true) { line("M4 6.5h16M4 12h9M4 17.5h9"); fill("M16.5 12.5v6l4.3-3Z") }
    val More = icon("More") { fill(circle(5.5f, 12f, 1.1f)); fill(circle(12f, 12f, 1.1f)); fill(circle(18.5f, 12f, 1.1f)) }
    val Pin = icon("Pin") { line("M9 4h6l-.8 6.2 3 3.3H6.8l3-3.3ZM12 13.5V20") }
    val Block = icon("Block") { line(circle(12f, 12f, 8.2f)); line("M6.3 6.3l11.4 11.4") }
    val Star = icon("Star") { fill("M12 3.4l2.65 5.37 5.93.86-4.29 4.18 1.01 5.9L12 16.92l-5.3 2.79 1.01-5.9-4.29-4.18 5.93-.86Z") }
    val Close = icon("Close") { line("M6 6l12 12M18 6 6 18") }
    val Back = icon("Back", mirror = true) { line("M19.5 12H5M11 5.5 4.5 12l6.5 6.5") }
    val Down = icon("Down") { line("M5.5 9l6.5 6.5L18.5 9", 2f) }
    val Chevron = icon("Chevron", mirror = true) { line("M9.5 6l6 6-6 6") }
    val Check = icon("Check") { line("M5 12.5 10 17.5 19.5 7", 2f) }
    val Plus = icon("Plus") { line("M12 5v14M5 12h14", 1.9f) }
    val PlayNext = icon("PlayNext", mirror = true) { line("M4 6h9M4 12h6M4 18h9"); line("M14 8.5 19.5 12 14 15.5Z") }
    val AddToQueue = icon("AddToQueue", mirror = true) { line("M4 6h16M4 12h10M4 18h7M18 14v7M14.5 17.5h7") }
    val AddToPlaylist = icon("AddToPlaylist", mirror = true) { line("M3.5 6h11M3.5 11h11M3.5 16h6"); line(circle(13.8f, 18f, 2.3f)); line("M16.1 18v-8.5c1 1.7 2.6 2 4.4 2") }
    val Radio = icon("Radio") { fill(circle(12f, 12f, 1.6f)); line("M8.6 15.4a4.8 4.8 0 0 1 0-6.8M15.4 8.6a4.8 4.8 0 0 1 0 6.8M5.8 18.2a8.8 8.8 0 0 1 0-12.4M18.2 5.8a8.8 8.8 0 0 1 0 12.4") }
    val Download = icon("Download") { line("M12 4v11M7.2 10.5 12 15.3l4.8-4.8M5 19.5h14") }
    val Downloaded = icon("Downloaded") { line(circle(12f, 12f, 8.3f)); line("M8.2 12.3 11 15l4.9-5.5") }
    val Person = icon("Person") { line(circle(12f, 8f, 3.8f)); line("M4.8 20c.4-3.7 3.2-6 7.2-6s6.8 2.3 7.2 6") }
    val Disc = icon("Disc") { line(circle(12f, 12f, 8.3f)); line(circle(12f, 12f, 2.3f)) }
    val Share = icon("Share") { line("M12 15V4M8 7.7 12 3.7l4 4M7.5 11H6c-.6 0-1 .4-1 1v7.5c0 .6.4 1 1 1h12c.6 0 1-.4 1-1V12c0-.6-.4-1-1-1h-1.5") }
    val Sleep = icon("Sleep") { line("M19.8 14.3A8.3 8.3 0 0 1 9.7 4.2a8.3 8.3 0 1 0 10.1 10.1Z") }
    val Speed = icon("Speed") { line("M5.7 18.5a8.7 8.7 0 1 1 12.6 0"); line("M12 13.5 15.8 9"); fill(circle(12f, 13.5f, .8f)) }
    val Settings = icon("Settings") { line(gear()); line(circle(12f, 12f, 2.9f)) }
    val Refresh = icon("Refresh") { line("M19.5 12a7.5 7.5 0 1 1-2.4-5.5M19.5 3.8v4h-4") }
    val Handle = icon("Handle") { for (x in listOf(9f, 15f)) for (y in listOf(6.5f, 12f, 17.5f)) fill(circle(x, y, .8f)) }
    val Trash = icon("Trash") { line("M4.5 6.5h15M9.5 6.5V4.3h5v2.2M6.5 6.5l.8 12.3c0 .7.6 1.2 1.2 1.2h7c.7 0 1.2-.5 1.2-1.2l.8-12.3M10 10.5v5.5M14 10.5v5.5") }
    val Edit = icon("Edit") { line("M4.5 19.5l.9-4L16 4.9c.5-.5 1.3-.5 1.8 0l1.3 1.3c.5.5.5 1.3 0 1.8L8.5 18.6ZM13.8 7.2l3 3") }
    val Sort = icon("Sort", mirror = true) { line("M4.5 7h15M4.5 12h10M4.5 17h5") }
    val History = icon("History") { line("M4.3 9.2A8.3 8.3 0 1 1 3.7 12M4 4.8v4.4h4.4M12 7.5V12l3.2 2") }
    val Offline = icon("Offline") { line("M4 4l16 16M2.8 9.3a13.3 13.3 0 0 1 4-2.6M10.5 5.6a13.2 13.2 0 0 1 10.7 3.7M6 12.8a8.7 8.7 0 0 1 3.4-2.1M14.8 10.9c1.2.4 2.3 1.1 3.2 1.9M9.3 16.2a4 4 0 0 1 4.2-.7"); fill(circle(12f, 19.3f, .7f)) }
    val Waves = icon("Waves") { for (y in listOf(7.5f, 12.5f, 17.5f)) line("M3.5 ${y}c2.8-3.2 5.7-3.2 8.5 0s5.7 3.2 8.5 0") }
    val Note = icon("Note") { line("M9 17.5V6l10-2v11.5M9 9.5l10-2"); line(circle(6.7f, 17.5f, 2.3f)); line(circle(16.7f, 15.5f, 2.3f)) }
    val Equalizer = icon("Equalizer") { line("M6 4v8M6 16v4M12 4v3M12 11v9M18 4v9M18 17v3"); line(circle(6f, 14f, 1.9f)); line(circle(12f, 9f, 1.9f)); line(circle(18f, 15f, 1.9f)) }
    val Lock = icon("Lock") { line("M6.5 10.5h11c.6 0 1 .4 1 1v7c0 .6-.4 1-1 1h-11c-.6 0-1-.4-1-1v-7c0-.6.4-1 1-1ZM8.3 10.5V7.8a3.7 3.7 0 0 1 7.4 0v2.7") }
    val Cast = icon("Cast") { line(SCREEN); line(CAST_WAVES); fill(circle(4.3f, 18.7f, .5f)) }
    val CastOn = icon("CastOn") { line(SCREEN); line(CAST_WAVES); fill(circle(4.3f, 18.7f, .5f)); fill("M7.6 8.6h8.8v6.8h-2.1a11.6 11.6 0 0 0-6.7-5Z") }
    val Phone = icon("Phone") { line("M8.2 3.5h7.6c.8 0 1.4.6 1.4 1.4v14.2c0 .8-.6 1.4-1.4 1.4H8.2c-.8 0-1.4-.6-1.4-1.4V4.9c0-.8.6-1.4 1.4-1.4ZM11 17.6h2") }
    val Screen = icon("Screen") { line("M4.8 5h14.4c.7 0 1.3.6 1.3 1.3v8.9c0 .7-.6 1.3-1.3 1.3H4.8c-.7 0-1.3-.6-1.3-1.3V6.3C3.5 5.6 4.1 5 4.8 5ZM8.5 19.7h7") }
    val Speaker = icon("Speaker") { line("M7.9 3.5h8.2c.8 0 1.4.6 1.4 1.4v14.2c0 .8-.6 1.4-1.4 1.4H7.9c-.8 0-1.4-.6-1.4-1.4V4.9c0-.8.6-1.4 1.4-1.4Z"); line(circle(12f, 14.4f, 3f)); fill(circle(12f, 7.6f, .8f)) }
    val Speakers = icon("Speakers") { line("M5.2 5.5h5.6c.7 0 1.2.5 1.2 1.2v11.1c0 .7-.5 1.2-1.2 1.2H5.2c-.7 0-1.2-.5-1.2-1.2V6.7c0-.7.5-1.2 1.2-1.2ZM15 5.5h3.8c.7 0 1.2.5 1.2 1.2v11.1c0 .7-.5 1.2-1.2 1.2H15"); line(circle(8f, 14f, 1.9f)); fill(circle(8f, 9f, .6f)); line("M15.6 12.2a1.9 1.9 0 0 1 0 3.6") }
    val VolumeLow = icon("VolumeLow") { line("M6.5 9.7h2.9L13.5 6v12l-4.1-3.7H6.5c-.4 0-.8-.4-.8-.8v-3c0-.4.4-.8.8-.8Z") }
    val VolumeHigh = icon("VolumeHigh") { line("M4.5 9.7h2.9L11.5 6v12l-4.1-3.7H4.5c-.4 0-.8-.4-.8-.8v-3c0-.4.4-.8.8-.8ZM14.8 9.2a4 4 0 0 1 0 5.6M17.4 6.6a7.6 7.6 0 0 1 0 10.8") }
    val Remove = icon("Remove") { line("M5 12h14", 1.9f) }

    /** The app's mark, traced from `ui/assets/tide-logo.svg`. Draw it untinted. */
    val Logo: ImageVector = ImageVector.Builder("Tide", 32.dp, 32.dp, 896f, 896f).apply {
        addGroup(translationX = -64f, translationY = -64f)
        addPath(addPathNodes("M284 64H740A220 220 0 0 1 960 284V740A220 220 0 0 1 740 960H284A220 220 0 0 1 64 740V284A220 220 0 0 1 284 64Z"), fill = SolidColor(Color(0xFF83203C)))
        addPath(addPathNodes(circle(512f, 512f, 322.6f)), fill = SolidColor(Color(0xFFF7F0D6)))
        addGroup(clipPathData = addPathNodes(circle(512f, 512f, 322.6f)))
        addPath(addPathNodes(LOGO_WAVE), fill = SolidColor(Color(0xFF83203C)))
        clearGroup()
        addPath(addPathNodes(circle(512f, 512f, 29.4f)), fill = SolidColor(Color(0xFFBC3E64)))
        clearGroup()
    }.build()
}

private fun gear(): String {
    val teeth = 8
    val out = StringBuilder()
    fun point(angle: Double, r: Double) = "${round(12 + r * cos(angle))} ${round(12 + r * sin(angle))}"
    for (i in 0 until teeth) {
        val centre = 2 * PI * i / teeth - PI / 2
        listOf(-.24 to 6.7, -.15 to 8.9, .15 to 8.9, .24 to 6.7).forEachIndexed { k, (turn, r) ->
            out.append(if (i == 0 && k == 0) "M" else "L").append(point(centre + turn, r))
        }
    }
    return out.append("Z").toString()
}

private fun round(v: Double) = (v * 100).toInt() / 100.0

private const val LOGO_WAVE =
    "M 529.2 366.5 C 530.4 366.8 531.6 367.0 532.8 367.3 C 573.2 376.6 609.6 404.4 622.5 444.6 C 630.1 471.6 626.6 503.2 608.0 525.2 C 604.0 529.2 604.0 529.2 600.0 529.8 C 596.4 526.2 597.5 521.2 597.5 516.3 C 596.7 482.2 582.1 453.7 551.7 436.7 C 523.4 423.1 490.5 425.4 464.3 442.4 C 438.3 461.5 426.8 489.3 428.1 521.2 C 432.3 558.2 459.2 586.5 491.9 601.7 C 508.5 608.4 525.5 611.2 543.4 611.2 C 544.0 611.1 544.0 611.1 547.0 611.1 C 556.2 611.0 565.1 610.4 574.1 608.6 C 574.8 608.5 574.8 608.5 578.4 607.8 C 620.5 598.9 661.2 580.1 698.3 558.6 C 699.7 557.8 701.0 557.0 702.4 556.2 C 710.8 551.3 719.0 546.2 727.0 540.8 C 729.4 539.2 731.7 537.7 734.0 536.1 C 740.1 532.1 746.0 527.9 751.8 523.5 C 752.6 522.8 753.5 522.2 754.4 521.5 C 759.0 518.0 763.5 514.5 767.9 510.9 C 768.9 510.0 769.9 509.2 771.0 508.3 C 797.8 486.1 834.6 456.2 889.8 416.0 L 912.8 416.0 L 912.8 489.6 C 864.5 514.9 820.8 537.9 793.2 558.6 C 788.9 561.7 784.8 565.1 780.5 568.4 C 779.3 569.4 778.0 570.4 776.7 571.4 C 765.3 580.3 753.5 588.6 741.4 596.5 C 740.3 597.3 739.2 598.0 738.1 598.8 C 729.7 604.3 721.3 609.4 712.7 614.4 C 711.7 614.9 710.6 615.5 709.6 616.2 C 662.1 643.5 609.7 663.5 555.1 669.5 C 554.2 669.7 553.3 669.8 552.4 669.9 C 507.7 673.5 462.3 660.1 428.1 631.0 C 426.7 629.9 425.4 628.8 424.1 627.7 C 418.1 622.5 412.8 617.1 407.9 610.9 C 406.8 609.5 405.7 608.1 404.5 606.7 C 375.2 569.2 365.9 521.5 383.1 476.8 C 384.9 471.8 384.9 471.8 384.9 466.6 C 368.7 466.6 347.8 489.3 336.1 499.4 C 335.5 499.8 335.5 499.8 333.0 501.9 C 329.7 504.6 326.5 507.3 323.3 510.1 C 318.2 514.5 313.1 518.8 307.9 522.9 C 307.2 523.5 307.2 523.5 303.9 526.2 C 298.8 530.2 293.6 534.1 288.3 537.9 C 287.5 538.5 286.7 539.0 285.9 539.7 C 258.7 559.2 228.6 574.1 195.9 581.2 C 194.4 581.5 192.9 581.8 191.3 582.1 C 188.1 582.8 184.9 583.5 181.8 584.2 C 176.9 585.2 172.1 586.3 167.2 587.4 C 164.1 588.0 161.0 588.7 158.0 589.3 C 156.5 589.7 155.1 590.0 153.6 590.3 C 136.0 594.0 136.0 594.0 130.2 590.2 C 122.6 575.0 117.9 543.1 123.3 527.0 C 133.1 518.8 151.4 521.6 163.4 521.5 C 166.6 521.4 169.9 521.4 173.1 521.3 C 174.6 521.3 176.0 521.3 177.4 521.3 C 181.1 521.2 184.7 521.0 188.3 520.6 C 192.2 520.5 196.1 520.4 200.0 520.3 C 217.1 519.1 233.3 507.6 247.5 498.8 C 248.4 498.2 249.3 497.7 250.2 497.1 C 256.1 493.6 261.5 489.6 267.1 485.6 C 267.9 484.9 268.8 484.2 269.8 483.6 C 276.0 479.0 282.2 474.2 288.3 469.4 C 290.1 468.1 291.8 466.7 293.6 465.4 C 296.9 462.8 300.2 460.2 303.5 457.5 C 307.4 454.3 311.3 451.2 315.4 448.2 C 318.0 446.1 320.7 444.0 323.4 441.9 C 326.8 439.2 330.3 436.5 333.8 433.8 C 335.0 432.9 336.2 431.9 337.5 430.9 C 342.3 427.2 347.2 423.6 352.1 420.0 C 353.0 419.4 353.8 418.8 354.7 418.1 C 365.1 410.5 376.0 403.5 387.2 397.0 C 388.2 396.4 389.2 395.9 390.1 395.3 C 431.0 371.5 481.8 355.9 529.2 366.5Z"
