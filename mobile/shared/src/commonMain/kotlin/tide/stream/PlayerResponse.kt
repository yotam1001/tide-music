package tide.stream

import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonElement
import tide.player.AudioQuality

@Serializable
internal data class PlayerResponse(
    val responseContext: ResponseContext? = null,
    val playabilityStatus: Playability? = null,
    val streamingData: StreamingData? = null,
    val playerConfig: PlayerConfig? = null,
    val videoDetails: VideoDetails? = null,
)

@Serializable
internal data class ResponseContext(val mainAppWebResponseContext: WebContext? = null)

@Serializable
internal data class WebContext(val loggedOut: Boolean? = null)

@Serializable
internal data class Playability(val status: String? = null, val reason: String? = null)

@Serializable
internal data class VideoDetails(val videoId: String? = null, val musicVideoType: String? = null)

@Serializable
internal data class PlayerConfig(val audioConfig: AudioConfig? = null)

@Serializable
internal data class AudioConfig(val loudnessDb: Float? = null, val perceptualLoudnessDb: Float? = null)

@Serializable
internal data class StreamingData(
    val expiresInSeconds: String? = null,
    val adaptiveFormats: List<Format> = emptyList(),
)

@Serializable
internal data class Format(
    val itag: Int = 0,
    val url: String? = null,
    val signatureCipher: String? = null,
    val mimeType: String = "",
    val bitrate: Int = 0,
    val averageBitrate: Int? = null,
    val contentLength: String? = null,
    val approxDurationMs: String? = null,
    val loudnessDb: Float? = null,
    val trackAbsoluteLoudnessLkfs: Float? = null,
    val audioChannels: Int? = null,
    val isDrc: Boolean = false,
    val audioTrack: AudioTrack? = null,
    val drmFamilies: JsonElement? = null,
    val targetDurationSec: Float? = null,
    val type: String? = null,
) {
    val container get() = mimeType.substringBefore(';').trim()
    val kbps get() = (averageBitrate ?: bitrate) / 1000
}

@Serializable
internal data class AudioTrack(val audioIsDefault: Boolean = false)

/** 256 kbps AAC and Opus: YouTube Music lists them for Premium listeners only. */
private val PREMIUM_ITAGS = setOf(141, 774)
internal val PlayerResponse.hasPremiumAudio get() = streamingData?.adaptiveFormats.orEmpty().any { it.itag in PREMIUM_ITAGS }

/** Stereo AAC and Opus, which every supported phone decodes. */
private val CODECS = Regex("""codecs="(mp4a\.40\.(2|5|29)|opus)"""")

/**
 * The format to play, or null. High takes the best bitrate; Normal stays near 128 kbps; Low stays near
 * 64 kbps or under. When nothing is that small, the smallest wins.
 */
internal fun chooseFormat(formats: List<Format>, quality: AudioQuality, containers: Set<String>): Format? {
    val usable = formats.filter {
        it.container in containers && CODECS.containsMatchIn(it.mimeType) &&
            (it.url != null || it.signatureCipher != null) &&
            it.drmFamilies == null && it.targetDurationSec == null && it.type != "FORMAT_STREAM_TYPE_OTF" &&
            (it.audioChannels ?: 2) <= 2
    }
    // Dubbed videos list one set of formats per language.
    val original = usable.filter { it.audioTrack?.audioIsDefault != false }.ifEmpty { usable }
    val plain = original.filterNot { it.isDrc }.ifEmpty { original }
    val limit = when (quality) {
        AudioQuality.Low -> 80
        AudioQuality.Normal -> 170
        AudioQuality.High -> Int.MAX_VALUE
    }
    return plain.filter { it.kbps <= limit }.maxByOrNull { it.kbps } ?: plain.minByOrNull { it.kbps }
}

internal const val TARGET_LUFS = -14f

/**
 * Gain that brings a song to YouTube's -14 LUFS target, as its own player does: louder songs are turned
 * down and quieter ones are left alone. Boosting could clip, since the response carries no true peak.
 *
 * `trackAbsoluteLoudnessLkfs` is the measured loudness of this encoding. `loudnessDb` is the same
 * measurement relative to the target. `perceptualLoudnessDb` is the absolute value for the whole video.
 */
internal fun loudnessGain(format: Format, audio: AudioConfig?): Float? {
    val measured = format.trackAbsoluteLoudnessLkfs
        ?: format.loudnessDb?.let { TARGET_LUFS + it }
        ?: audio?.loudnessDb?.let { TARGET_LUFS + it }
        ?: audio?.perceptualLoudnessDb
        ?: return null
    return (TARGET_LUFS - measured).coerceAtMost(0f)
}
