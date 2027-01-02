package tide.player

import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.log10
import kotlin.math.max
import kotlin.math.pow
import kotlin.math.sin
import kotlin.math.sqrt
import kotlin.math.tanh

/**
 * Ten peaking biquads (RBJ cookbook) plus the song's loudness gain.
 *
 * The loudest point of the combined curve is measured and taken off first, so a boosted band never
 * pushes full-scale audio over the top. A loudness boost can still do that on peaks; those bend
 * softly instead of clipping. Not thread-safe: the audio thread owns it.
 */
class Equalizer(private val sampleRate: Int, private val channels: Int) {
    private class Band(val b0: Double, val b1: Double, val b2: Double, val a1: Double, val a2: Double, channels: Int) {
        val z1 = DoubleArray(channels)
        val z2 = DoubleArray(channels)
    }

    /** An array, walked by index: [process] comes past here for every sample, and a list would hand out a new iterator each time. */
    private var bands = emptyArray<Band>()
    private var preGain = 1.0
    private var songGain = 1.0
    private var gain = 1.0

    /** True while [process] would return its input. */
    val isFlat: Boolean get() = bands.isEmpty() && songGain == 1.0 && gain == 1.0

    fun setBands(gainsDb: List<Float>) {
        val old = bands
        bands = FREQUENCIES.indices.mapNotNull { i ->
            val db = gainsDb.getOrElse(i) { 0f }.toDouble()
            if (abs(db) < 0.05 || FREQUENCIES[i] >= sampleRate * 0.45) null else peaking(FREQUENCIES[i], db)
        }.toTypedArray()
        // Keep the filters' memory when only the amounts moved, so dragging a slider does not click.
        if (old.size == bands.size) bands.forEachIndexed { i, band ->
            old[i].z1.copyInto(band.z1)
            old[i].z2.copyInto(band.z2)
        }
        preGain = dbToLinear(-max(0.0, peakDb()))
    }

    fun setSongGain(db: Float) {
        songGain = dbToLinear(db.toDouble().coerceIn(-24.0, MAX_BOOST_DB))
    }

    /** Jump to the target gain, for the first sample of a song. */
    fun settle() { gain = preGain * songGain }

    fun reset() = bands.forEach { it.z1.fill(0.0); it.z2.fill(0.0) }

    /** [count] interleaved samples in -1..1, in place. */
    fun process(samples: FloatArray, count: Int) {
        val bands = bands
        val target = preGain * songGain
        // About 20 ms, so a change is heard as a fade and not as a click.
        val glide = 1.0 - (-1.0 / (0.02 * sampleRate)).let { kotlin.math.exp(it) }
        var i = 0
        while (i + channels <= count) {
            gain = if (abs(target - gain) < 1e-6) target else gain + (target - gain) * glide
            for (c in 0 until channels) {
                var x = samples[i + c] * gain
                for (b in bands.indices) {
                    val band = bands[b]
                    val y = band.b0 * x + band.z1[c]
                    band.z1[c] = band.b1 * x - band.a1 * y + band.z2[c]
                    band.z2[c] = band.b2 * x - band.a2 * y
                    x = y
                }
                samples[i + c] = (if (songGain > 1.0 || abs(x) > 1.0) soften(x) else x).toFloat()
            }
            i += channels
        }
    }

    /** The filters' combined response at [hz], without the pre-gain. */
    fun responseDb(hz: Double): Double = bands.sumOf { band ->
        val w = 2 * PI * hz / sampleRate
        fun power(c0: Double, c1: Double, c2: Double): Double {
            val re = c0 + c1 * cos(w) + c2 * cos(2 * w)
            val im = c1 * sin(w) + c2 * sin(2 * w)
            return re * re + im * im
        }
        10 * log10(power(band.b0, band.b1, band.b2) / power(1.0, band.a1, band.a2))
    }

    private fun peakDb(): Double {
        if (bands.isEmpty()) return 0.0
        val top = sampleRate * 0.49
        return (0..PROBES).maxOf { responseDb(20.0 * (top / 20.0).pow(it.toDouble() / PROBES)) }
    }

    private fun peaking(hz: Double, db: Double): Band {
        val a = 10.0.pow(db / 40)
        val w = 2 * PI * hz / sampleRate
        val alpha = sin(w) / (2 * Q)
        val a0 = 1 + alpha / a
        return Band((1 + alpha * a) / a0, -2 * cos(w) / a0, (1 - alpha * a) / a0, -2 * cos(w) / a0, (1 - alpha / a) / a0, channels)
    }

    companion object {
        val FREQUENCIES = doubleArrayOf(31.0, 62.0, 125.0, 250.0, 500.0, 1000.0, 2000.0, 4000.0, 8000.0, 16000.0)
        /** One octave wide, matching the spacing of the bands. */
        private val Q = sqrt(2.0)
        private const val PROBES = 240
        private const val MAX_BOOST_DB = 9.0
        private const val KNEE = 0.85

        fun dbToLinear(db: Double) = 10.0.pow(db / 20)

        private fun soften(x: Double): Double {
            val size = abs(x)
            if (size <= KNEE) return x
            val bent = KNEE + (1 - KNEE) * tanh((size - KNEE) / (1 - KNEE))
            return if (x < 0) -bent else bent
        }
    }
}

/**
 * How long the player can be left alone with [leftMs] of a song to go, or null while nobody knows how much that is.
 * Only close to the crossfade, which the next song is made ready [readyMs] before, does it have to be looked at often:
 * the rest of the song would wake the phone five times a second for nothing. Until then it may [restMs].
 */
internal fun fadeRestMs(leftMs: Long?, fadeMs: Long, readyMs: Long, speed: Float, restMs: Long = 1_000): Long =
    // A rest lasts longer in the song when that plays faster.
    if (fadeMs > 0 && (leftMs == null || leftMs <= fadeMs + (readyMs + restMs) * speed)) 200 else restMs

/** Equal-power gains (outgoing, incoming) at [progress] 0..1. */
fun crossfadeGains(progress: Float): Pair<Float, Float> {
    val angle = progress.coerceIn(0f, 1f) * PI / 2
    return cos(angle).toFloat() to sin(angle).toFloat()
}
