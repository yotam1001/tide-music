package tide.player

import com.sun.management.ThreadMXBean
import java.lang.management.ManagementFactory
import kotlin.test.*

class EqualizerMemoryTest {
    /** It runs for every sample of every song, so what it leaves behind has to be cleaned up all day long. */
    @Test fun soundLeavesNothingBehind() {
        val memory = ManagementFactory.getThreadMXBean() as ThreadMXBean
        val sound = FloatArray(96_000) { (it % 200 - 100) / 200f }
        for (curve in listOf(emptyList(), List(10) { 3f })) {
            val tone = Equalizer(48_000, 2).apply { setBands(curve); setSongGain(-6f); settle() }
            val before = memory.currentThreadAllocatedBytes
            tone.process(sound, sound.size)
            val left = memory.currentThreadAllocatedBytes - before
            assertTrue(left < 20_000, "$left bytes for a second of music with ${curve.size} bands")
        }
    }
}
