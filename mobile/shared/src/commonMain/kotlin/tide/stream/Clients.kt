package tide.stream

import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonObject

internal const val MUSIC_ORIGIN = "https://music.youtube.com"
internal const val YOUTUBE_ORIGIN = "https://www.youtube.com"
const val DESKTOP_USER_AGENT =
    "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/140.0.0.0 Safari/537.36"

/** Which build of YouTube's player script a client's signatures belong to. */
internal enum class ScriptVariant(val path: String) {
    Standard("tv-player-ias.vflset/tv-player-ias.js"),
    Tv("player_ias_tcl.vflset/en_US/base.js"),
}

/** The clients desktop Tide uses through yt-dlp. Values follow yt-dlp's `INNERTUBE_CLIENTS` (Unlicense). */
internal enum class StreamClient(
    val origin: String,
    val clientName: String,
    val clientId: Int,
    val version: String,
    /** Null keeps the user agent the session was made with. */
    val userAgent: String?,
    val script: ScriptVariant?,
    private val device: Map<String, String> = emptyMap(),
) {
    /** yt-dlp `web_music`: full quality, but only Premium listeners may fetch its media without a PO token. */
    Music(MUSIC_ORIGIN, "WEB_REMIX", 67, "1.20260707.12.00", null, ScriptVariant.Standard),

    /** yt-dlp `tv_downgraded`: what it uses for signed-in listeners without Premium. */
    Tv(
        YOUTUBE_ORIGIN, "TVHTML5", 7, "5.20260707",
        "Mozilla/5.0 (ChromiumStylePlatform) Cobalt/Version", ScriptVariant.Tv,
    ),

    /** yt-dlp `visionos`: direct addresses and no cookies. */
    Vision(
        YOUTUBE_ORIGIN, "VISIONOS", 101, "1.02",
        "Mozilla/5.0 (Macintosh; Intel Mac OS X 15_7_3) AppleWebKit/605.1.15 (KHTML, like Gecko) Version/26.0 Safari/605.1.15",
        null,
        mapOf(
            "deviceMake" to "Apple", "deviceModel" to "RealityDevice17,1",
            "osName" to "visionOS", "osVersion" to "26.5.23O471",
        ),
    );

    val usesSession get() = script != null

    fun body(videoId: String, visitorData: String?, signatureTimestamp: Int?): JsonObject = buildJsonObject {
        putJsonObject("context") {
            putJsonObject("client") {
                put("clientName", clientName)
                put("clientVersion", version)
                userAgent?.let { put("userAgent", it) }
                device.forEach { (key, value) -> put(key, value) }
                put("hl", "en")
                put("timeZone", "UTC")
                put("utcOffsetMinutes", 0)
                visitorData?.let { put("visitorData", it) }
            }
        }
        put("videoId", videoId)
        putJsonObject("playbackContext") {
            putJsonObject("contentPlaybackContext") {
                put("html5Preference", "HTML5_PREF_WANTS")
                signatureTimestamp?.let { put("signatureTimestamp", it) }
            }
        }
        put("contentCheckOk", true)
        put("racyCheckOk", true)
    }
}
