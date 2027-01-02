package tide.cast

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.mapNotNull
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonObjectBuilder
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonObject

/** Google's own receiver for plain media. It needs no registration. */
internal const val PLAYER_APP = "CC1AD845"

/** How loud a device is, 0 to 1. Null [level] when it doesn't let anyone change that, as some TVs and amplifiers. */
internal data class CastVolume(val level: Float?, val muted: Boolean = false)

internal enum class CastEnd {
    /** Something else plays on the device now, or someone stopped it there. */
    Taken,
    /** No way back to the device. */
    Gone,
}

/**
 * Tide's place on one device: the app that plays there, its volume, and a connection that is made again when it breaks.
 * The music goes on without the phone meanwhile. Single-threaded, like [scope].
 */
internal class CastSession(
    private val network: CastNetwork,
    device: CastDevice,
    private val scope: CoroutineScope,
    private val finder: CastFinder? = null,
    private val timing: Timing = Timing(),
) {
    class Timing(val silence: CastLink.Silence = CastLink.Silence(), val retryMs: List<Long> = listOf(300, 1_000, 2_000, 4_000, 8_000, 15_000, 15_000, 20_000), val searchMs: Long = 6_000)

    var device = device; private set
    val volume = MutableStateFlow(CastVolume(null))
    /** False while the connection is being made again. */
    val connected = MutableStateFlow(false)
    /** Names this run of the app on the device, so that it can be found again. */
    var sessionId: String? = null; private set
    var server: CastServer? = null; private set

    /** What the player on the device says, unasked and as answers. */
    var onMedia: (JsonObject) -> Unit = {}
    /** The connection is back, and the app on the device is still the same. */
    var onBack: () -> Unit = {}
    var onEnd: (CastEnd) -> Unit = {}

    private var link: CastLink? = null
    private var transport: String? = null
    private var address: String? = null
    private var retrying: Job? = null
    private var over = false
    private var wantedLevel: Float? = null
    private var levelling: Job? = null

    /** Starts the player on the device, or with [join] finds the one that was started before. Fails with a [CastTrouble]. */
    suspend fun start(join: String? = null) {
        try { attach(join) } catch (error: Throwable) { end(); throw error }
    }

    private suspend fun attach(join: String?) {
        val wire = withTimeoutOrNull(CONNECT_MS) { network.connect(device) } ?: throw CastTrouble("${device.name} doesn't answer")
        if (over) { wire.close(); throw CastTrouble("Stopped") }
        lateinit var mine: CastLink
        mine = CastLink(wire, scope, timing.silence, { from, namespace, body -> if (link === mine) hear(from, namespace, body) }, { if (link === mine) onLost() })
        link = mine
        mine.start()
        mine.tell(DEVICE, CONNECTION, "CONNECT")
        var status = mine.ask(DEVICE, RECEIVER, "GET_STATUS") ?: throw CastTrouble("${device.name} doesn't answer")
        fun ours(status: JsonObject) = apps(status).firstOrNull { if (join != null) it.text("sessionId") == join else it.text("appId") == PLAYER_APP }
        if (join == null) {
            status = mine.ask(DEVICE, RECEIVER, "LAUNCH", LAUNCH_MS) { put("appId", PLAYER_APP) } ?: throw CastTrouble("${device.name} doesn't answer")
            if (status.text("type") != "RECEIVER_STATUS") throw CastTrouble("${device.name} couldn't start the player")
        }
        var app = ours(status)
        // Some answer before the player has its address.
        var patience = if (join == null) 10 else 0
        while (app?.text("transportId") == null && patience-- > 0) {
            delay(500)
            app = mine.ask(DEVICE, RECEIVER, "GET_STATUS")?.let(::ours)
        }
        transport = app?.text("transportId")
        sessionId = app?.text("sessionId")
        val to = transport ?: throw Missing()
        if (wire.localAddress != address || server == null) {
            server?.close()
            address = wire.localAddress
            server = CastServer(network.listen(wire.localAddress), wire.localAddress)
        }
        mine.tell(to, CONNECTION, "CONNECT")
        connected.value = true
    }

    class Missing : Exception("The player isn't there")

    private fun apps(message: JsonObject) = message.child("status")?.children("applications").orEmpty()

    private fun hear(from: String, namespace: String, body: JsonObject) {
        val type = body.text("type")
        when (namespace) {
            RECEIVER -> if (type == "RECEIVER_STATUS") {
                body.child("status")?.child("volume")?.let { told ->
                    if (levelling?.isActive != true) volume.value = CastVolume(told.number("level")?.toFloat()?.takeIf { told.text("controlType") != "fixed" }, told.flag("muted") == true)
                }
                val mine = sessionId
                if (connected.value && mine != null && apps(body).none { it.text("sessionId") == mine }) finish(CastEnd.Taken)
            }
            CONNECTION -> if (type == "CLOSE") when (from) {
                // Either the app is gone or only its patience with this phone. The device knows.
                transport -> scope.launch {
                    if (link?.ask(DEVICE, RECEIVER, "GET_STATUS") == null || over) return@launch
                    link?.tell(from, CONNECTION, "CONNECT")
                    if (connected.value) onBack()
                }
                DEVICE -> onLost()
            }
            MEDIA -> if (from == transport) onMedia(body)
        }
    }

    private fun onLost() {
        // Until the first connection stands, start() tells.
        if (over || !connected.value) return
        connected.value = false
        link?.close()
        link = null
        retrying = scope.launch {
            val join = sessionId
            for ((i, wait) in timing.retryMs.withIndex()) {
                delay(wait)
                // It may have got another address in the meantime.
                if (i == 2 || i == 5) again()
                try {
                    attach(join)
                    return@launch onBack()
                } catch (_: CastTrouble) {
                    link?.close()
                    link = null
                } catch (_: Missing) {
                    return@launch finish(CastEnd.Taken)
                }
            }
            finish(CastEnd.Gone)
        }
    }

    private suspend fun again() {
        val finder = finder ?: return
        withTimeoutOrNull(timing.searchMs) { finder.search().mapNotNull { found -> found.devices.firstOrNull { it.id == device.id } }.first() }?.let { device = it }
    }

    private fun finish(end: CastEnd) {
        if (over) return
        end()
        onEnd(end)
    }

    /** The player's answer, or null when none came. */
    suspend fun media(type: String, waitMs: Long = CastLink.ANSWER_MS, more: JsonObjectBuilder.() -> Unit = {}): JsonObject? {
        val to = transport ?: return null
        return link?.ask(to, MEDIA, type, waitMs, more)
    }

    /** Follows a finger on the slider without sending every step of it. */
    fun setVolume(level: Float) {
        if (volume.value.level == null) return
        val muted = volume.value.muted
        volume.value = CastVolume(level.coerceIn(0f, 1f))
        wantedLevel = volume.value.level
        if (levelling?.isActive == true) return
        levelling = scope.launch {
            // Loud and mute are two things on the device; whoever turns it up wants to hear it.
            if (muted) link?.ask(DEVICE, RECEIVER, "SET_VOLUME", 2_000) { putJsonObject("volume") { put("muted", false) } }
            while (true) {
                val next = wantedLevel ?: break
                wantedLevel = null
                link?.ask(DEVICE, RECEIVER, "SET_VOLUME", 2_000) { putJsonObject("volume") { put("level", next) } }
            }
        }
    }

    /** Ends the player on the device too, so that a TV goes back to what it showed. */
    suspend fun leave() {
        val mine = sessionId
        val link = link
        over = true
        if (mine != null && link != null) link.ask(DEVICE, RECEIVER, "STOP", 2_000) { put("sessionId", mine) }
        end()
    }

    /** Lets go of the connection and leaves the device as it is. */
    fun end() {
        over = true
        connected.value = false
        link?.close()
        link = null
        server?.close()
        server = null
        val retry = retrying
        retrying = null
        retry?.cancel()
    }

    private companion object {
        const val CONNECT_MS = 6_000L
        /** A TV that was asleep takes its time. */
        const val LAUNCH_MS = 25_000L
    }
}
