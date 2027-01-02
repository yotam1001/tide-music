package tide.ui.state

import androidx.compose.runtime.Stable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import tide.model.LyricLine
import tide.model.Lyrics
import tide.model.Track

/** What lies behind the words on a lyrics picture. */
enum class CardLook(val label: String) { Cover("Cover"), Paper("Paper"), Blur("Blur") }

/** 9:16 for stories, 1:1 for posts and chats. */
enum class CardShape(val label: String, val high: Int) { Story("Story", 640), Square("Square", 360) }

/** A glimpse of a song and no more: the words belong to whoever wrote them. */
internal const val MOST_LINES = 2

/** Lines of a song on their way to becoming a picture. [line] counts as [spoken] does; null means wherever the song is. */
@Stable
class LyricDraft(val track: Track, line: Int? = null) {
    var chosen by mutableStateOf(line?.let { it..it })

    /** Puts the first choice where the song is, once its words are known. */
    fun settle(start: Int, count: Int) {
        val now = chosen ?: start..start
        chosen = now.first.coerceIn(0, count - 1)..now.last.coerceIn(0, count - 1)
    }

    fun tap(i: Int) { chosen = chosen?.tapped(i) ?: i..i }
}

/**
 * The choice after a tap on line [i]. It always stays one unbroken run, as words on a picture have to be: a line near it is
 * added with what lies between, one just past a full choice pushes the far end out, and one far away begins a new choice.
 * A chosen line goes, with whatever it would cut off.
 */
internal fun IntRange.tapped(i: Int): IntRange {
    val grown = minOf(first, i)..maxOf(last, i)
    return when {
        i in this -> if (first == last) this else if (i - first < last - i) i + 1..last else first..i - 1
        grown.count() <= MOST_LINES -> grown
        i == last + 1 -> first + 1..i
        i == first - 1 -> i..last - 1
        else -> i..i
    }
}

private val LyricLine.isSpoken get() = text.any(Char::isLetterOrDigit)

/** The lines with words in them: pauses and lone notes are nothing to share. */
internal fun Lyrics.spoken(): List<LyricLine> = lines.filter { it.isSpoken }

/** Which [spoken] line the lyrics page shows as [shown]. That page cuts long lines in parts and adds pauses, so its own [index] only counts in plain lyrics. */
internal fun Lyrics.placeOf(shown: LyricLine, index: Int): Int {
    if (!synced) return lines.take(index).count { it.isSpoken }
    return spoken().indexOfLast { shown.text in it.text && (it.startMs ?: 0) <= (shown.startMs ?: 0) }.coerceAtLeast(0)
}

/** The [spoken] line being sung at [ms], or the first. */
internal fun Lyrics.placeAt(ms: Long): Int = if (!synced) 0 else spoken().indexOfLast { (it.startMs ?: Long.MAX_VALUE) <= ms }.coerceAtLeast(0)
