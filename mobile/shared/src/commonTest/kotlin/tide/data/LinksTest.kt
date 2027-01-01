package tide.data

import kotlin.test.*

class LinksTest {
    private val song = LinkTarget.Song("dQw4w9WgXcQ")
    private val channel = "UC" + "a".repeat(22)

    @Test fun opensWhatYouTubeShares() {
        val links = mapOf(
            "https://music.youtube.com/watch?v=dQw4w9WgXcQ&si=Abc_1" to song,
            "https://www.youtube.com/watch?app=desktop&v=dQw4w9WgXcQ&t=42s#top" to song,
            "HTTPS://M.YouTube.com/watch?v=dQw4w9WgXcQ" to song,
            "http://youtube.com/watch/?v=dQw4w9WgXcQ" to song,
            "https://youtu.be/dQw4w9WgXcQ?si=Abc" to song,
            "https://www.youtube.com/shorts/dQw4w9WgXcQ" to song,
            "https://www.youtube.com/live/dQw4w9WgXcQ?feature=share" to song,
            "https://music.youtube.com/watch?v=dQw4w9WgXcQ&list=PLabc" to LinkTarget.Song("dQw4w9WgXcQ", "PLabc"),
            "https://music.youtube.com/playlist?list=PLabc-_1&si=x" to LinkTarget.Playlist("PLabc-_1"),
            "https://music.youtube.com/playlist?list=OLAK5uy_abc" to LinkTarget.Playlist("OLAK5uy_abc"),
            "https://music.youtube.com/browse/VLPLabc" to LinkTarget.Playlist("PLabc"),
            "https://music.youtube.com/browse/MPREb_abcdef" to LinkTarget.Album("MPREb_abcdef"),
            "https://music.youtube.com/channel/$channel" to LinkTarget.Artist(channel),
            "https://music.youtube.com/browse/$channel/" to LinkTarget.Artist(channel),
        )
        for ((link, target) in links) assertEquals(target, parseLink(link), link)
    }

    @Test fun findsTheLinkInAMessage() {
        assertEquals(song, parseLink("Listen to this! (https://youtu.be/dQw4w9WgXcQ)."))
        assertEquals(song, parseLink("See https://example.com/a first,\nthen https://youtu.be/dQw4w9WgXcQ, please"))
        assertEquals(LinkTarget.Song("dQw4w9WgXc_"), parseLink("https://youtu.be/dQw4w9WgXc_"))
    }

    @Test fun refusesEverythingElse() {
        val bad = listOf(
            "", "hello", "dQw4w9WgXcQ", "youtu.be/dQw4w9WgXcQ", "javascript:alert(1)", "file:///watch?v=dQw4w9WgXcQ",
            "https://youtube.com.evil.test/watch?v=dQw4w9WgXcQ", "https://evilyoutube.com/watch?v=dQw4w9WgXcQ",
            "https://music.youtube.com@evil.test/watch?v=dQw4w9WgXcQ", "https://me@youtube.com/watch?v=dQw4w9WgXcQ",
            "https://youtube.com:8443/watch?v=dQw4w9WgXcQ", "https://evil.test/?u=https://youtube.com/watch?v=dQw4w9WgXcQ",
            "https://youtube.com/watch", "https://youtube.com/watch?v=", "https://youtube.com/watch?v=short", "https://youtube.com/watch?v=dQw4w9WgXcQ0",
            "https://youtube.com/watch?v=dQw4w9WgX%63Q", "https://youtube.com/watch?xv=dQw4w9WgXcQ", "https://youtu.be/", "https://youtu.be/a/dQw4w9WgXcQ",
            "https://music.youtube.com/playlist?list=../../x", "https://music.youtube.com/browse/FEmusic_home", "https://music.youtube.com/channel/UCshort",
            "https://music.youtube.com/@someone", "https://music.youtube.com/", "https://www.youtube.com/redirect?q=x", "x".repeat(9_000) + " https://youtu.be/dQw4w9WgXcQ",
        )
        for (text in bad) assertNull(parseLink(text), text.take(80))
    }
}
