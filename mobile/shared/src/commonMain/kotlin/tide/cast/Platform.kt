package tide.cast

import kotlinx.coroutines.flow.Flow
import kotlinx.serialization.Serializable

enum class CastKind { Screen, Speaker, Group }

/** A device that was found on the network. [host] and [port] are for the same phone's [CastNetwork] only, and may be a name rather than an address. */
@Serializable
data class CastDevice(val id: String, val name: String, val model: String = "", val kind: CastKind = CastKind.Screen, val host: String = "", val port: Int = CAST_PORT)

const val CAST_PORT = 8009
const val CAST_SERVICE = "_googlecast._tcp"

/** What looking around has brought so far. [denied] when the phone doesn't let Tide look. */
data class CastFound(val devices: List<CastDevice> = emptyList(), val denied: Boolean = false)

interface CastFinder {
    /** Looks for devices for as long as it is collected, and not a moment longer: it costs battery. */
    fun search(): Flow<CastFound>
}

/** A connection over the local network. Any failure is a [CastTrouble]. */
interface CastWire {
    /** This phone's own address on it, where the device can reach the phone back. */
    val localAddress: String
    /** Returns how many bytes were put into [into], or -1 at the end. Ends with a failure once the wire is closed. */
    suspend fun read(into: ByteArray): Int
    suspend fun write(bytes: ByteArray, count: Int = bytes.size)
    fun close()
}

/** Waits for the device to fetch songs. */
interface CastPort {
    val port: Int
    suspend fun accept(): CastWire
    fun close()
}

interface CastNetwork {
    /**
     * An encrypted connection to [device]. Cast devices sign their own certificates, so any is accepted, but on this
     * connection only: nothing else in the app may ever use this.
     */
    suspend fun connect(device: CastDevice): CastWire
    /** Listens on [address] alone, which is this phone's on the local network. */
    suspend fun listen(address: String): CastPort
}

/** Keeps the phone working while a device plays, when the phone itself makes no sound. */
interface CastAwake {
    fun hold(on: Boolean)
}

/** In words for the listener, without addresses. */
class CastTrouble(message: String) : Exception(message)

/** Names and kinds come from the device's own announcement: fn is its name, md the model, ca a sum of what it can do. */
internal fun castDevice(service: String, notes: Map<String, String>, host: String, port: Int): CastDevice {
    val can = notes["ca"]?.toIntOrNull() ?: 1
    val model = notes["md"].orEmpty()
    return CastDevice(
        id = notes["id"]?.ifEmpty { null } ?: service,
        name = notes["fn"]?.ifEmpty { null } ?: model.ifEmpty { service.substringBeforeLast('-') },
        model = model,
        kind = if (can and 32 != 0 || model == "Google Cast Group") CastKind.Group else if (can and 1 != 0) CastKind.Screen else CastKind.Speaker,
        host = host, port = port,
    )
}

/** A device somebody named by hand for a test, as host:port. Null for anything that isn't on a private network. */
internal fun testDevice(said: String): CastDevice? {
    val (host, port) = Regex("(\\d{1,3}(?:\\.\\d{1,3}){3}):(\\d{1,5})").matchEntire(said.trim())?.destructured ?: return null
    val parts = host.split('.').map { it.toInt() }
    if (parts.any { it > 255 } || port.toInt() !in 1..65_535) return null
    val private = parts[0] == 10 || parts[0] == 127 || parts[0] == 192 && parts[1] == 168 || parts[0] == 172 && parts[1] in 16..31
    return if (private) CastDevice("test", "Test device", host = host, port = port.toInt()) else null
}
