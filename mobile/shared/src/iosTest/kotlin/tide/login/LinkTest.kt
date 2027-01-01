package tide.login

import tide.data.LinkTarget
import tide.linkIn
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

class LinkTest {
    @Test fun both_forms_of_a_tide_address_open_and_others_do_not() {
        val song = LinkTarget.Song("dQw4w9WgXcQ")
        assertEquals(song, linkIn("tide:https://music.youtube.com/watch?v=dQw4w9WgXcQ&si=x"))
        assertEquals(song, linkIn("tide://music.youtube.com/watch?v=dQw4w9WgXcQ"))
        for (bad in listOf("tide:", "tide", "tide://evil.test/watch?v=dQw4w9WgXcQ", "tide:javascript:alert(1)")) assertNull(linkIn(bad), bad)
    }
}
