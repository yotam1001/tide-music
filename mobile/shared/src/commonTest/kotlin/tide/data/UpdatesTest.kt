package tide.data

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

class UpdatesTest {
    private fun release(tag: String, more: String = "") = """{"tag_name":"$tag","html_url":"https://elsewhere.example/"$more}"""
    private fun newest(installed: String, vararg releases: String) = newest(LenientJson.parseToJsonElement(releases.joinToString(",", "[", "]")), installed)

    @Test fun onlyANewerPhoneReleaseCounts() {
        val found = newest("0.1.0", release("v1.0.3"), release("phone-v0.2.0"), release("phone-v0.10.1"), release("phone-v0.9"))
        assertEquals("0.10.1", found?.version)
        assertEquals("https://github.com/yotam1001/tide-music/releases/tag/phone-v0.10.1", found?.page)
        assertNull(newest("0.10.1", release("phone-v0.10.1"), release("phone-v0.2.0"), release("v9.0.0")))
    }

    @Test fun draftsPreviewsAndNonsenseAreLeftOut() {
        assertNull(newest("0.1.0", release("phone-v0.2.0", ""","draft":true"""), release("phone-v0.3.0", ""","prerelease":true"""), release("phone-v1/../../x"), release("phone-v")))
        assertNull(newest("", release("phone-v2.0.0")))
        assertNull(newest(LenientJson.parseToJsonElement("""{"message":"rate limited"}"""), "0.1.0"))
    }
}
