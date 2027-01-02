package tide.cast

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNull
import kotlin.test.assertTrue

class CastMessageTest {
    private fun bytes(hex: String) = hex.split(' ').map { it.toInt(16).toByte() }.toByteArray()

    /** Worked out by hand from the published field numbers, so that both halves can't be wrong together. */
    @Test fun knownBytes() {
        val message = CastMessage("s", "d", "n", "{}")
        val known = bytes("08 00 12 01 73 1a 01 64 22 01 6e 28 00 32 02 7b 7d")
        assertTrue(known.contentEquals(message.encode()))
        assertEquals(message, CastMessage.decode(known))
        assertTrue((bytes("00 00 00 11") + known).contentEquals(message.framed()))
    }

    @Test fun longAndForeignTextSurvives() {
        val message = CastMessage("sender-tide", "web-1", MEDIA, "{\"title\":\"מכתב מהים 🌊\",\"x\":\"${"y".repeat(40_000)}\"}")
        assertEquals(message, CastMessage.decode(message.encode()))
    }

    @Test fun skipsWhatItDoesNotKnow() {
        // Fields 8 and 9 came later, 20 is invented with four bytes, 21 with eight.
        val more = bytes("40 01 48 ac 02 a5 01 01 02 03 04 a9 01 01 02 03 04 05 06 07 08")
        assertEquals(CastMessage("s", "d", "n", "{}"), CastMessage.decode(CastMessage("s", "d", "n", "{}").encode() + more))
    }

    @Test fun brokenOrBinaryIsNothing() {
        assertNull(CastMessage.decode(bytes("08 00 12 7f 73")))
        assertNull(CastMessage.decode(bytes("12 ff ff ff ff ff ff ff ff ff ff ff")))
        assertNull(CastMessage.decode(bytes("08 00 12 01 73 1a 01 64 22 01 6e 28 01 3a 01 00")))
    }

    @Test fun framesComeInAnyPieces() {
        val messages = (1..3).map { CastMessage("a", "b", "c", "{\"n\":$it}") }
        val stream = messages.map { it.framed() }.reduce(ByteArray::plus)
        for (size in listOf(1, 3, 7, stream.size)) {
            val frames = CastFrames()
            assertEquals(messages, stream.toList().chunked(size).flatMap { frames.add(it.toByteArray()) })
        }
        assertFailsWith<CastTrouble> { CastFrames().add("HTTP/1.1 400".encodeToByteArray()) }
    }

    @Test fun ranges() {
        assertEquals(0L..99, byteRange("bytes=0-", 100))
        assertEquals(10L..19, byteRange("bytes=10-19", 100))
        assertEquals(90L..99, byteRange("bytes=90-500", 100))
        assertEquals(95L..99, byteRange("bytes=-5", 100))
        for (bad in listOf("bytes=100-", "bytes=-", "bytes=9-3", "bytes=0-1,5-6", "items=0-1", "bytes=-0")) assertNull(byteRange(bad, 100), bad)
    }

    @Test fun announcements() {
        val tv = castDevice("Chromecast-abc", mapOf("fn" to "Living room", "md" to "Chromecast", "id" to "abc", "ca" to "4101"), "192.168.1.9", 8009)
        assertEquals(CastDevice("abc", "Living room", "Chromecast", CastKind.Screen, "192.168.1.9", 8009), tv)
        assertEquals(CastKind.Speaker, castDevice("x", mapOf("ca" to "2052"), "h", 1).kind)
        assertEquals(CastKind.Group, castDevice("x", mapOf("ca" to "2084", "md" to "Google Cast Group"), "h", 1).kind)
    }

    @Test fun onlyPrivateTestDevices() {
        assertEquals("10.0.2.2", testDevice("10.0.2.2:8009")?.host)
        assertEquals("127.0.0.1", testDevice("127.0.0.1:9")?.host)
        for (bad in listOf("", "8.8.8.8:8009", "172.32.0.1:80", "example.com:8009", "10.0.0.1", "10.0.0.300:1", "10.0.0.1:99999")) assertNull(testDevice(bad), bad)
    }

    @Test fun whoMayFetchWhat() {
        assertTrue(reachesHome("https://r1.googlevideo.com/videoplayback?expire=1&ip=203.0.113.7&id=x"))
        assertTrue(!reachesHome("https://r1.googlevideo.com/videoplayback?ip=2001%3Adb8%3A%3A1&id=x"))
        assertTrue(!reachesHome("https://r1.googlevideo.com/videoplayback?id=x"))
        assertEquals("audio/mp4", songType("\u0000\u0000\u0000\u0018ftypdash".encodeToByteArray()))
        assertEquals("audio/webm", songType(bytes("1a 45 df a3 01")))
        assertNull(songType("<html>".encodeToByteArray()))
    }
}
