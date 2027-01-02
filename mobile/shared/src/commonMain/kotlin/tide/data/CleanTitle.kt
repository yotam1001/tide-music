package tide.data

import tide.model.Track

/** What uploads add to a song's name about the upload itself. None of it means another recording: "live", "remix", "slowed" and "feat." aren't here. */
private val UPLOAD = setOf(
    "official", "officiel", "officielle", "oficial", "offizielles", "ufficiale", "video", "videoclip", "clip", "audio", "lyric", "lyrics", "letra", "paroles",
    "visualizer", "visualiser", "visual", "mv", "hd", "hq", "uhd", "4k", "1080p", "720p", "קליפ", "הקליפ", "רשמי", "הרשמי", "רשמית", "הרשמית", "אודיו", "וידאו", "מילים", "המילים",
)
/** Words that only belong to the others: "with lyrics", "music video". */
private val BESIDE = setOf("with", "music", "the", "in", "עם")

private val Bracket = Regex("\\s*[(\\[【][^()\\[\\]【】]*[)\\]】]")
private val Divider = Regex("\\s+[-–—|｜•·]\\s+")
private val OpenTail = Regex("(?:\\s+[-–—|｜•·])?\\s+official\\s+(?:(?:music|lyrics?|hd)\\s+)?(?:video|audio|visuali[sz]er)\\s*$", RegexOption.IGNORE_CASE)
private val Between = Regex("\\s*[,&+/]\\s*|\\s+(?:x|and|feat\\.?|ft\\.?|with)\\s+", RegexOption.IGNORE_CASE)

private fun words(text: String) = text.lowercase().replace("m/v", "mv").split(Regex("[^\\p{L}\\p{N}]+")).filter(String::isNotEmpty)
private fun aboutUpload(text: String) = words(text).let { all -> all.any { it in UPLOAD } && all.all { it in UPLOAD || it in BESIDE } }
private fun plain(name: String) = words(name).joinToString("").removeSuffix("vevo").removePrefix("the")

/** A song's own name: without the artist in front of it and without what the upload says about itself. Never empty. */
internal fun cleanTitle(title: String, artists: List<String>): String {
    val known = (artists + artists.flatMap { it.split(Between) }).map(::plain).filterTo(HashSet(), String::isNotEmpty)
    fun names(part: String) = plain(part) in known || part.split(Between).map(::plain).let { all -> all.all { it in known } }
    var bare = Bracket.replace(title) { if (aboutUpload(it.value)) "" else it.value }.replace(OpenTail, "").trim()
    while (true) {
        val cuts = Divider.findAll(bare).toList()
        if (cuts.isEmpty()) break
        val head = bare.substring(0, cuts.first().range.first); val tail = bare.substring(cuts.last().range.last + 1)
        bare = when {
            aboutUpload(tail) || names(tail) -> bare.substring(0, cuts.last().range.first)
            names(head) -> bare.substring(cuts.first().range.last + 1)
            else -> break
        }.trim()
    }
    return bare.ifEmpty { title }
}

/** [cleanTitle] for the page "Your tide"; everywhere else a song keeps the name YouTube Music gives it. */
internal val Track.cleanTitle: String get() = cleanTitle(title, artists.map { it.name } + artist)
