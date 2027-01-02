package tide.cast

import android.content.Context
import android.net.nsd.NsdManager
import android.net.nsd.NsdServiceInfo
import android.net.wifi.WifiManager
import android.os.Build
import android.os.PowerManager
import android.util.Log
import io.ktor.client.HttpClient
import io.ktor.client.engine.okhttp.OkHttp
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.channels.awaitClose
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.callbackFlow
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import okio.FileSystem
import okio.Path
import okio.Path.Companion.toOkioPath
import tide.SettingsStore
import tide.player.AudioEngine
import tide.player.JsonFile
import tide.player.StreamResolver
import java.net.Inet4Address
import java.net.Socket
import java.util.concurrent.TimeUnit
import kotlin.coroutines.resume

internal fun androidCasting(
    context: Context, phone: AudioEngine, resolver: StreamResolver, settings: SettingsStore, saved: (videoId: String) -> Path?, scope: CoroutineScope,
) = CastController(
    phone, AndroidCastNetwork, NsdFinder(context),
    PhoneSongs(resolver, FileSystem.SYSTEM, { HttpClient(OkHttp) { followRedirects = false } }, { settings.settings.value.audio.quality }, saved),
    StayAwake(context), scope, System::currentTimeMillis,
    JsonFile(FileSystem.SYSTEM, context.filesDir.toOkioPath() / "player" / "cast.json", SavedCast.serializer()),
    // Silent unless asked for with `setprop log.tag.TideCast DEBUG`. Never says which song, or from where.
    log = { if (Log.isLoggable("TideCast", Log.DEBUG)) Log.d("TideCast", it) },
)

/** The computer an emulator runs on, as the emulator sees it. No real network uses it for anything else there. */
private const val EMULATOR_HOST = "10.0.2.2"

private object AndroidCastNetwork : JavaCastNetwork() {
    // The computer can't reach into the emulator, except through a port forwarded to its loopback address.
    override fun addressOn(socket: Socket, device: CastDevice) = if (device.host == EMULATOR_HOST) "127.0.0.1" else super.addressOn(socket, device)
}

/** Asks the network for Cast devices through the system's own service discovery. */
private class NsdFinder(private val context: Context) : CastFinder {
    private sealed interface News {
        class Seen(val service: NsdServiceInfo) : News
        class Lost(val name: String) : News
    }

    override fun search(): Flow<CastFound> = callbackFlow {
        val manager = context.getSystemService(NsdManager::class.java)
        val known = LinkedHashMap<String, CastDevice>()
        fun tell() { trySend(CastFound(known.values.distinctBy { it.id })) }
        testDevice()?.let { known[it.id] = it }
        tell()
        val news = Channel<News>(Channel.UNLIMITED)
        val listener = object : NsdManager.DiscoveryListener {
            override fun onServiceFound(service: NsdServiceInfo) { news.trySend(News.Seen(service)) }
            override fun onServiceLost(service: NsdServiceInfo) { news.trySend(News.Lost(service.serviceName)) }
            override fun onDiscoveryStarted(type: String) = Unit
            override fun onDiscoveryStopped(type: String) = Unit
            override fun onStartDiscoveryFailed(type: String, code: Int) = Unit
            override fun onStopDiscoveryFailed(type: String, code: Int) = Unit
        }
        // Some phones drop the answers, which go to everyone on the network, unless an app says it wants them.
        val everyone = context.getSystemService(WifiManager::class.java)?.createMulticastLock("tide:cast")?.apply { setReferenceCounted(false) }
        try { everyone?.acquire() } catch (_: SecurityException) { }
        val asking = try { manager.discoverServices(CAST_SERVICE, NsdManager.PROTOCOL_DNS_SD, listener); true } catch (_: RuntimeException) { false }
        launch {
            // One at a time: older Androids refuse a second question while they work on the first.
            for (item in news) when (item) {
                is News.Lost -> if (known.remove(item.name) != null) tell()
                is News.Seen -> manager.resolve(item.service)?.let { known[item.service.serviceName] = it; tell() }
            }
        }
        awaitClose {
            if (asking) try { manager.stopServiceDiscovery(listener) } catch (_: RuntimeException) { }
            if (everyone?.isHeld == true) everyone.release()
        }
    }.flowOn(Dispatchers.IO)

    @Suppress("DEPRECATION")
    private suspend fun NsdManager.resolve(service: NsdServiceInfo): CastDevice? {
        repeat(3) {
            val found = suspendCancellableCoroutine { waiting ->
                resolveService(service, object : NsdManager.ResolveListener {
                    override fun onServiceResolved(service: NsdServiceInfo) { if (waiting.isActive) waiting.resume(service) }
                    override fun onResolveFailed(service: NsdServiceInfo, code: Int) { if (waiting.isActive) waiting.resume(null) }
                })
            }
            if (found != null) return found.device()
        }
        return null
    }

    @Suppress("DEPRECATION")
    private fun NsdServiceInfo.device(): CastDevice? {
        val addresses = if (Build.VERSION.SDK_INT >= 34) hostAddresses else listOfNotNull(host)
        // The device fetches songs from the phone under this kind of address, and every one of them has it.
        val address = (addresses.firstOrNull { it is Inet4Address } ?: addresses.firstOrNull())?.hostAddress ?: return null
        return castDevice(serviceName, attributes.mapValues { (_, value) -> value?.decodeToString().orEmpty() }, address, port)
    }

    /**
     * For trying this on an emulator, where no device can be found: `adb shell setprop debug.tide.cast 10.0.2.2:8009`.
     * Only someone with the phone on a cable can set it, and only for an address on a private network.
     */
    private fun testDevice(): CastDevice? {
        val said = try {
            val asked = ProcessBuilder("getprop", "debug.tide.cast").start()
            asked.inputStream.bufferedReader().use { it.readLine() }.also { asked.waitFor(1, TimeUnit.SECONDS) }
        } catch (_: java.io.IOException) { null } ?: return null
        return testDevice(said)
    }
}

/** ExoPlayer keeps the phone awake while it plays. While a device plays, somebody else has to. */
@Suppress("DEPRECATION")
private class StayAwake(context: Context) : CastAwake {
    private val processor = context.getSystemService(PowerManager::class.java).newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "tide:cast").apply { setReferenceCounted(false) }
    private val radio = context.getSystemService(WifiManager::class.java)?.createWifiLock(WifiManager.WIFI_MODE_FULL_HIGH_PERF, "tide:cast")?.apply { setReferenceCounted(false) }

    override fun hold(on: Boolean) {
        if (on) { processor.acquire(LONGEST_MS); radio?.acquire() } else {
            if (processor.isHeld) processor.release()
            if (radio?.isHeld == true) radio.release()
        }
    }

    /** In case nobody ever lets go: longer than anyone listens without touching the phone. */
    private companion object { const val LONGEST_MS = 12 * 60 * 60_000L }
}
