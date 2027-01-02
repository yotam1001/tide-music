package tide.data

import kotlin.test.*

class CleanTitleTest {
    private fun clean(title: String, vararg by: String) = cleanTitle(title, by.toList())

    @Test fun theArtistInFrontGoes() {
        assertEquals("Homecoming", clean("Kanye West - Homecoming", "Kanye West")); assertEquals("Homecoming", clean("KANYE WEST – Homecoming (Official Video)", "Kanye West"))
        assertEquals("Slow Harbour", clean("Mira Vale & Kilo & June - Slow Harbour", "Mira Vale", "Kilo & June")); assertEquals("Slow Harbour", clean("Slow Harbour - Mira Vale", "MiraValeVEVO"))
        assertEquals("Mira Vale", clean("Mira Vale - Mira Vale", "Mira Vale"), "a song named after its singer keeps a name")
        assertEquals("Night - Day", clean("Night - Day", "Mira Vale")); assertEquals("Someone Else - Signals", clean("Someone Else - Signals", "Mira Vale"))
    }

    @Test fun whatTheUploadSaysAboutItselfGoes() {
        for (extra in listOf("(Official Audio)", "(Lyrics)", "(Visualizer)", "[Official Video]", "(Official Music Video)", "[Official HD Video]", "(Lyric Video)", "(With Lyrics)", "(Audio)", "[4K]", "(M/V)", "| Official Video", "- Official Audio", "Official Music Video", "(Video Oficial)", "【MV】"))
            assertEquals("Small Hours", clean("Small Hours $extra", "Vera Moss"), extra)
        assertEquals("Small Hours (feat. Osk)", clean("Small Hours (feat. Osk) [Official Video]", "Vera Moss"))
    }

    @Test fun anotherRecordingKeepsItsWords() {
        for (title in listOf("Small Hours (Live)", "Small Hours (Official Live Video)", "Small Hours (Slowed + Reverb)", "Small Hours - Remix", "Small Hours (Osk Remix)", "Small Hours (feat. Osk)", "Small Hours (Acoustic)", "Small Hours - Remastered 2011", "Small Hours (Sped Up)", "Small Hours (Demo)", "Small Hours (Instrumental)", "Video Killed the Radio Star", "Lyrics", "Audio"))
            assertEquals(title, clean(title, "Vera Moss"))
    }

    @Test fun hebrewIsReadTheSameWay() {
        assertEquals("לילה לבן", clean("תחנת לילה - לילה לבן", "תחנת לילה")); assertEquals("לילה לבן", clean("לילה לבן (הקליפ הרשמי)", "תחנת לילה")); assertEquals("לילה לבן", clean("תחנת לילה - לילה לבן (עם מילים)", "תחנת לילה"))
        assertEquals("לילה לבן (הופעה חיה)", clean("לילה לבן (הופעה חיה)", "תחנת לילה")); assertEquals("לילה לבן (רמיקס)", clean("לילה לבן (רמיקס)", "תחנת לילה")); assertEquals("לילה לבן", clean("לילה לבן [Official Audio]", "תחנת לילה"))
    }

    @Test fun nothingIsEverLeftWithoutAName() {
        assertEquals("(Official Video)", clean("(Official Video)", "Vera Moss")); assertEquals("Vera Moss", clean("Vera Moss", "Vera Moss")); assertEquals("", clean("", "Vera Moss"))
    }
}
