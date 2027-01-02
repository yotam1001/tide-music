package tide.cast

import kotlinx.cinterop.BetaInteropApi
import kotlinx.cinterop.ExperimentalForeignApi
import kotlinx.cinterop.addressOf
import kotlinx.cinterop.convert
import kotlinx.cinterop.readBytes
import kotlinx.cinterop.toKString
import kotlinx.cinterop.usePinned
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.channels.awaitClose
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.callbackFlow
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import okio.FileSystem
import okio.Path
import okio.SYSTEM
import platform.AVFAudio.AVAudioPlayer
import platform.AVFAudio.AVAudioSession
import platform.AVFAudio.AVAudioSessionCategoryOptionMixWithOthers
import platform.AVFAudio.AVAudioSessionCategoryPlayback
import platform.AVFAudio.AVAudioSessionInterruptionNotification
import platform.AVFAudio.AVAudioSessionInterruptionTypeBegan
import platform.AVFAudio.AVAudioSessionInterruptionTypeKey
import platform.AVFAudio.setActive
import platform.Foundation.NSData
import platform.Foundation.NSNotificationCenter
import platform.Foundation.NSNumber
import platform.Foundation.NSOperationQueue
import platform.Foundation.create
import platform.Network.*
import platform.Security.sec_protocol_options_set_verify_block
import platform.darwin.dispatch_data_apply
import platform.darwin.dispatch_data_create
import platform.darwin.dispatch_data_t
import platform.darwin.dispatch_queue_create
import platform.posix.free
import tide.SettingsStore
import tide.plainClient
import tide.player.AudioEngine
import tide.player.JsonFile
import tide.player.StreamResolver
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

internal fun iosCasting(
    phone: AudioEngine, resolver: StreamResolver, settings: SettingsStore, saved: (videoId: String) -> Path?, scope: CoroutineScope, clock: () -> Long, directory: Path,
) = CastController(
    phone, AppleCastNetwork, BonjourFinder,
    PhoneSongs(resolver, FileSystem.SYSTEM, { plainClient() }, { settings.settings.value.audio.quality }, saved),
    SilentSound(scope), scope, clock, JsonFile(FileSystem.SYSTEM, directory / "cast.json", SavedCast.serializer()),
)

/** Everything Network.framework reports arrives here, one after the other. */
@OptIn(ExperimentalForeignApi::class)
private val line = dispatch_queue_create("tide.cast", null)

/** Bonjour through the system, which needs no permission from Apple, only the listener's. */
@OptIn(ExperimentalForeignApi::class)
private object BonjourFinder : CastFinder {
    /** kDNSServiceErr_PolicyDenied: the listener said no to the local network. */
    private const val DENIED = -65570

    override fun search(): Flow<CastFound> = callbackFlow {
        val what = nw_browse_descriptor_create_bonjour_service(CAST_SERVICE, null)
        nw_browse_descriptor_set_include_txt_record(what, true)
        val browser = nw_browser_create(what, nw_parameters_create())
        val known = LinkedHashMap<String, CastDevice>()
        nw_browser_set_queue(browser, line)
        nw_browser_set_state_changed_handler(browser) { _, error ->
            if (error != null && nw_error_get_error_code(error) == DENIED) trySend(CastFound(denied = true))
        }
        nw_browser_set_browse_results_changed_handler(browser) { old, new, _ ->
            old?.let(::serviceName)?.let(known::remove)
            new?.let { found -> serviceName(found)?.let { name -> known[name] = castDevice(name, notes(found), name, 0) } }
            trySend(CastFound(known.values.distinctBy { it.id }))
        }
        nw_browser_start(browser)
        awaitClose { nw_browser_cancel(browser) }
    }

    private fun serviceName(result: nw_browse_result_t): String? =
        nw_browse_result_copy_endpoint(result)?.let { nw_endpoint_get_bonjour_service_name(it)?.toKString() }

    private fun notes(result: nw_browse_result_t): Map<String, String> = buildMap {
        val record = nw_browse_result_copy_txt_record_object(result) ?: return@buildMap
        nw_txt_record_apply(record) { key, _, value, length ->
            if (key != null && value != null) put(key.toKString(), value.readBytes(length.toInt()).decodeToString())
            true
        }
    }
}

@OptIn(ExperimentalForeignApi::class)
private object AppleCastNetwork : CastNetwork {
    private val address = Regex("\\d{1,3}(\\.\\d{1,3}){3}")

    override suspend fun connect(device: CastDevice): CastWire {
        val parameters = nw_parameters_create_secure_tcp({ options ->
            // Any certificate: Cast devices sign their own. Only for this connection, which carries nothing secret.
            sec_protocol_options_set_verify_block(nw_tls_copy_sec_protocol_options(options), { _, _, answer -> answer?.invoke(true) }, line)
        }, { })
        onlyAtHome(parameters)
        // A name from Bonjour is looked up by the system when it connects, so a new address doesn't matter.
        val to = if (address.matches(device.host)) nw_endpoint_create_host(device.host, device.port.toString())
        else nw_endpoint_create_bonjour_service(device.host, CAST_SERVICE, "local.")
        val connection = nw_connection_create(to, parameters) ?: throw CastTrouble("${device.name} doesn't answer")
        return opened(connection, polite = false)
    }

    override suspend fun listen(address: String): CastPort {
        val parameters = nw_parameters_create_secure_tcp(_nw_parameters_configure_protocol_disable, { })
        onlyAtHome(parameters)
        nw_parameters_set_local_endpoint(parameters, nw_endpoint_create_host(address, "0"))
        val listener = nw_listener_create(parameters) ?: throw CastTrouble(CLOSED)
        val arrivals = Channel<nw_connection_t>(Channel.UNLIMITED)
        nw_listener_set_queue(listener, line)
        nw_listener_set_new_connection_handler(listener) { arrivals.trySend(it) }
        suspendCancellableCoroutine { waiting ->
            nw_listener_set_state_changed_handler(listener) { state, _ ->
                when (state) {
                    nw_listener_state_ready -> if (waiting.isActive) waiting.resume(Unit)
                    nw_listener_state_failed, nw_listener_state_cancelled -> {
                        arrivals.close()
                        if (waiting.isActive) waiting.resumeWithException(CastTrouble(CLOSED))
                    }
                    else -> Unit
                }
            }
            waiting.invokeOnCancellation { nw_listener_cancel(listener) }
            nw_listener_start(listener)
        }
        return object : CastPort {
            override val port = nw_listener_get_port(listener).toInt()
            override suspend fun accept(): CastWire {
                while (true) {
                    val connection = arrivals.receiveCatching().getOrNull() ?: throw CastTrouble(CLOSED)
                    // One that went away again before it was ready is none of the next one's business.
                    try { return opened(connection, polite = true) } catch (_: CastTrouble) { }
                }
            }
            override fun close() { arrivals.close(); nw_listener_cancel(listener) }
        }
    }

    /** IPv4, because the device has to find the way back to the same address, and never over mobile data. */
    private fun onlyAtHome(parameters: nw_parameters_t) {
        nw_ip_options_set_version(nw_protocol_stack_copy_internet_protocol(nw_parameters_copy_default_protocol_stack(parameters)), nw_ip_version_4)
        nw_parameters_prohibit_interface_type(parameters, nw_interface_type_cellular)
    }

    private suspend fun opened(connection: nw_connection_t, polite: Boolean): CastWire {
        nw_connection_set_queue(connection, line)
        suspendCancellableCoroutine { waiting ->
            nw_connection_set_state_changed_handler(connection) { state, _ ->
                when (state) {
                    nw_connection_state_ready -> if (waiting.isActive) waiting.resume(Unit)
                    // Waiting means that there is no way there now. The session tries again by itself.
                    nw_connection_state_waiting, nw_connection_state_failed, nw_connection_state_cancelled -> if (waiting.isActive) {
                        nw_connection_cancel(connection)
                        waiting.resumeWithException(CastTrouble(LOST))
                    }
                    else -> Unit
                }
            }
            waiting.invokeOnCancellation { nw_connection_cancel(connection) }
            nw_connection_start(connection)
        }
        return Wire(connection, polite)
    }

    /** [polite] sends what is still on its way before it closes. */
    private class Wire(private val connection: nw_connection_t, private val polite: Boolean) : CastWire {
        override val localAddress: String = nw_connection_copy_current_path(connection)?.let(::nw_path_copy_effective_local_endpoint)
            ?.let(::nw_endpoint_copy_address_string)?.let { text -> text.toKString().also { free(text) } }.orEmpty()

        override suspend fun read(into: ByteArray): Int = suspendCancellableCoroutine { waiting ->
            waiting.invokeOnCancellation { nw_connection_cancel(connection) }
            nw_connection_receive(connection, 1u, into.size.toUInt()) { data, _, complete, error ->
                if (!waiting.isActive) return@nw_connection_receive
                val got = data?.copyTo(into) ?: 0
                when {
                    got > 0 -> waiting.resume(got)
                    error != null -> waiting.resumeWithException(CastTrouble(LOST))
                    complete -> waiting.resume(-1)
                    else -> waiting.resume(0)
                }
            }
        }

        override suspend fun write(bytes: ByteArray, count: Int) {
            if (count == 0) return
            // The default destructor means that the bytes are copied at once.
            val data = bytes.usePinned { dispatch_data_create(it.addressOf(0), count.convert(), line, null) }
            suspendCancellableCoroutine { waiting ->
                waiting.invokeOnCancellation { nw_connection_cancel(connection) }
                nw_connection_send(connection, data, _nw_content_context_default_message, true) { error ->
                    if (!waiting.isActive) return@nw_connection_send
                    if (error == null) waiting.resume(Unit) else waiting.resumeWithException(CastTrouble(LOST))
                }
            }
        }

        override fun close() {
            if (!polite) return nw_connection_cancel(connection)
            nw_connection_send(connection, null, _nw_content_context_final_message, true) { nw_connection_cancel(connection) }
        }

        private fun dispatch_data_t.copyTo(into: ByteArray): Int {
            var at = 0
            dispatch_data_apply(this) { _, _, from, size ->
                from?.readBytes(size.toInt())?.let { it.copyInto(into, at); at += it.size }
                true
            }
            return at
        }
    }

    private const val LOST = "The connection was lost"
    private const val CLOSED = "The phone couldn't offer its songs to the device"
}

/**
 * iOS stops an app in the background within seconds unless it makes sound itself, and shows only such an app on the lock
 * screen. So while a device plays, the phone plays silence. When another app wants to be heard, the silence steps
 * aside and lets itself be mixed in: the lock screen then belongs to that app, and Tide goes on running.
 */
@OptIn(ExperimentalForeignApi::class, BetaInteropApi::class)
private class SilentSound(private val scope: CoroutineScope) : CastAwake {
    private var player: AVAudioPlayer? = null
    private var wanted = false

    init {
        NSNotificationCenter.defaultCenter.addObserverForName(AVAudioSessionInterruptionNotification, null, NSOperationQueue.mainQueue) { note ->
            if (!wanted) return@addObserverForName
            val began = (note?.userInfo?.get(AVAudioSessionInterruptionTypeKey) as? NSNumber)?.unsignedLongValue == AVAudioSessionInterruptionTypeBegan
            sound(mixed = began)
        }
    }

    override fun hold(on: Boolean) {
        wanted = on
        if (!on) { player?.stop(); player = null; return }
        scope.launch {
            // The phone's own player lets go of the sound when the music leaves it, and would take this along.
            delay(700)
            if (wanted) sound(mixed = false)
        }
    }

    private fun sound(mixed: Boolean) {
        val session = AVAudioSession.sharedInstance()
        session.setCategory(AVAudioSessionCategoryPlayback, if (mixed) AVAudioSessionCategoryOptionMixWithOthers else 0u, null)
        session.setActive(true, null)
        val player = player ?: silence().usePinned { AVAudioPlayer(NSData.create(bytes = it.addressOf(0), length = it.get().size.convert()), null) }.also { player = it }
        player.numberOfLoops = -1
        player.play()
    }

    /** Two seconds of nothing as a WAV file: 8 kHz, one channel, 16 bits. */
    private fun silence(): ByteArray {
        val size = 2 * 8_000 * 2
        return okio.Buffer().writeUtf8("RIFF").writeIntLe(36 + size).writeUtf8("WAVEfmt ").writeIntLe(16).writeShortLe(1).writeShortLe(1)
            .writeIntLe(8_000).writeIntLe(16_000).writeShortLe(2).writeShortLe(16).writeUtf8("data").writeIntLe(size).write(ByteArray(size)).readByteArray()
    }
}
