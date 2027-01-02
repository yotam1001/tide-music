package tide.player

import kotlin.math.*
import kotlin.test.*

class EqualizerTest {
    private val rate = 48_000

    private fun tone(hz: Double, level: Double, seconds: Double = 1.0) = FloatArray((rate * seconds).toInt() * 2) { i ->
        (level * sin(2 * PI * hz * (i / 2) / rate)).toFloat()
    }

    private fun levelDb(samples: FloatArray): Double {
        val tail = samples.drop(samples.size / 2)
        return 20 * log10(sqrt(tail.sumOf { it.toDouble() * it } / tail.size) * sqrt(2.0))
    }

    private fun bands(vararg gains: Pair<Int, Float>) = List(10) { gains.toMap()[it] ?: 0f }

    @Test fun flatChangesNothing() {
        val eq = Equalizer(rate, 2).apply { setBands(bands()); settle() }
        assertTrue(eq.isFlat)
        val before = tone(440.0, 1.0)
        val after = before.copyOf().also { eq.process(it, it.size) }
        assertContentEquals(before, after)
    }

    @Test fun eachBandMovesItsOwnFrequency() {
        Equalizer.FREQUENCIES.forEachIndexed { i, hz ->
            for (gain in listOf(-12f, 12f)) {
                val eq = Equalizer(rate, 2).apply { setBands(bands(i to gain)) }
                assertEquals(gain.toDouble(), eq.responseDb(hz), 0.05)
                val far = if (i < 5) 12_000.0 else 40.0
                assertTrue(abs(eq.responseDb(far)) < 1.0, "$hz leaks ${eq.responseDb(far)} at $far")
            }
        }
    }

    @Test fun processedSoundMatchesTheCurve() {
        val eq = Equalizer(rate, 2).apply { setBands(bands(5 to -9f)); settle() }
        val cut = tone(1_000.0, 0.5).also { eq.process(it, it.size) }
        assertEquals(20 * log10(0.5) - 9, levelDb(cut), 0.1)
        eq.reset()
        val kept = tone(60.0, 0.5).also { eq.process(it, it.size) }
        assertEquals(20 * log10(0.5), levelDb(kept), 0.2)
    }

    @Test fun boostsNeverPushFullScaleOver() {
        val curves = listOf(List(10) { 12f }, bands(0 to 12f, 1 to 12f), bands(3 to 6f, 4 to 12f, 5 to 6f), List(10) { if (it % 2 == 0) 12f else -12f })
        for (curve in curves) for (hz in listOf(31.0, 90.0, 400.0, 1_000.0, 9_000.0)) {
            val eq = Equalizer(rate, 2).apply { setBands(curve); settle() }
            val loud = tone(hz, 1.0).also { eq.process(it, it.size) }
            assertTrue(loud.drop(loud.size / 2).maxOf { abs(it) } <= 1.01f)
            assertTrue(loud.all { it.isFinite() })
        }
    }

    @Test fun songGainIsExactAndBoostsStayInRange() {
        val quiet = Equalizer(rate, 2).apply { setSongGain(-6f); settle() }
        assertEquals(-6.0, levelDb(tone(440.0, 1.0).also { quiet.process(it, it.size) }), 0.05)
        val boosted = Equalizer(rate, 2).apply { setSongGain(6f); settle() }
        assertEquals(20 * log10(0.3) + 6, levelDb(tone(440.0, 0.3).also { boosted.process(it, it.size) }), 0.05)
        assertTrue(tone(440.0, 1.0).also { boosted.process(it, it.size) }.all { abs(it) <= 1f })
    }

    @Test fun channelsStaySeparateAndHighBandsRespectTheSampleRate() {
        val eq = Equalizer(22_050, 2).apply { setBands(List(10) { 6f }); settle() }
        val left = FloatArray(20_000) { if (it % 2 == 0) sin(it / 9f) else 0f }
        eq.process(left, left.size)
        assertTrue(left.filterIndexed { i, _ -> i % 2 == 1 }.all { it == 0f })
        assertTrue(left.all { it.isFinite() && abs(it) <= 1.05f })
    }

    @Test fun aCrossfadeIsOnlyWatchedCloselyNearTheEnd() {
        fun looks(speed: Float, rest: Long = 1_000): List<Long> = buildList {
            var at = 0L
            while (at < 240_000) { add(at); at += (fadeRestMs(240_000 - at, 6_000, 15_000, speed, rest) * speed).toLong() }
        }
        val looks = looks(1f)
        // Every 200 ms from beginning to end, as before, would be 1200.
        assertTrue(looks.size in 300..340, "${looks.size} looks")
        assertTrue(looks(1f, 4_000).size in 160..190, "${looks(1f, 4_000).size} looks")
        for (speed in listOf(.5f, 1f, 2f, 3f)) for (rest in listOf(1_000L, 4_000L)) {
            // The next song is made ready with at least the time it is meant to have, less one short step.
            val ready = looks(speed, rest).first { 240_000 - it <= 6_000 + 15_000 * speed }
            assertTrue(240_000 - ready > 6_000 + 15_000 * speed - 200 * speed - 1, "$speed: $ready")
        }
        assertEquals(200, fadeRestMs(null, 6_000, 15_000, 1f))
        assertEquals(1_000, fadeRestMs(1_000, 0, 15_000, 1f))
    }

    @Test fun crossfadeKeepsPower() {
        for (i in 0..20) crossfadeGains(i / 20f).let { (out, into) -> assertEquals(1f, out * out + into * into, 1e-5f) }
        assertEquals(1f, crossfadeGains(-1f).first)
        assertEquals(1f, crossfadeGains(2f).second)
    }
}
