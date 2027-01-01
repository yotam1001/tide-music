@file:androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)

package tide.player

import androidx.media3.common.C
import androidx.media3.common.Timeline
import androidx.media3.common.audio.AudioProcessor.AudioFormat
import androidx.media3.common.audio.AudioProcessor.StreamMetadata
import androidx.media3.common.audio.AudioProcessor.UnhandledAudioFormatException
import androidx.media3.common.audio.BaseAudioProcessor
import java.nio.ByteBuffer

/**
 * Equalizer and loudness for one player. Media3 flushes it exactly where one joined song gives way
 * to the next, so each keeps its own gain. The same on every phone, unlike the platform equalizer.
 */
internal class ToneProcessor(private val gainDb: (videoId: String) -> Float) : BaseAudioProcessor() {
    @Volatile var settings = AudioSettings()
    private var applied: AudioSettings? = null
    private var equalizer: Equalizer? = null
    private var format = AudioFormat.NOT_SET
    private var videoId: String? = null
    private var samples = FloatArray(0)

    override fun onConfigure(inputAudioFormat: AudioFormat): AudioFormat {
        if (inputAudioFormat.encoding != C.ENCODING_PCM_16BIT) throw UnhandledAudioFormatException(inputAudioFormat)
        return inputAudioFormat
    }

    override fun onFlush(streamMetadata: StreamMetadata) {
        if (inputAudioFormat != format || equalizer == null) {
            format = inputAudioFormat
            equalizer = Equalizer(format.sampleRate, format.channelCount)
        }
        videoId = streamMetadata.videoId() ?: videoId
        retune()
        equalizer?.settle()
    }

    private fun StreamMetadata.videoId(): String? {
        val uid = periodUid ?: return null
        val at = timeline.getIndexOfPeriod(uid)
        if (at == C.INDEX_UNSET) return null
        return timeline.getWindow(timeline.getPeriod(at, Timeline.Period()).windowIndex, Timeline.Window()).mediaItem.mediaId
    }

    private fun retune() {
        val now = settings
        applied = now
        equalizer?.setBands(if (now.equalizerEnabled) now.equalizerBands else emptyList())
        equalizer?.setSongGain(if (now.normalizeVolume) videoId?.let(gainDb) ?: 0f else 0f)
    }

    override fun queueInput(inputBuffer: ByteBuffer) {
        if (!inputBuffer.hasRemaining()) return
        if (settings !== applied) retune()
        val output = replaceOutputBuffer(inputBuffer.remaining())
        val tone = equalizer
        if (tone == null || tone.isFlat) output.put(inputBuffer) else {
            val count = inputBuffer.remaining() / 2
            if (samples.size < count) samples = FloatArray(count)
            for (i in 0 until count) samples[i] = inputBuffer.getShort() / 32768f
            tone.process(samples, count)
            for (i in 0 until count) output.putShort(Math.round(samples[i] * 32768f).coerceIn(-32768, 32767).toShort())
        }
        output.flip()
    }

    override fun onReset() {
        equalizer = null
        format = AudioFormat.NOT_SET
        videoId = null
        samples = FloatArray(0)
    }
}
