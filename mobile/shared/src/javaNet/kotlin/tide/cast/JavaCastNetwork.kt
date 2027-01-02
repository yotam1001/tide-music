package tide.cast

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import java.io.IOException
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.security.SecureRandom
import java.security.cert.X509Certificate
import javax.net.ssl.SSLContext
import javax.net.ssl.X509TrustManager
import kotlin.concurrent.thread
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

/** Plain Java sockets: what Android ships, and what the tests run against on a computer. */
internal open class JavaCastNetwork : CastNetwork {
    /** The phone's address as the other side of [socket] should use it. */
    protected open fun addressOn(socket: Socket, device: CastDevice): String = socket.localAddress.hostAddress.orEmpty()

    override suspend fun connect(device: CastDevice): CastWire {
        val plain = Socket()
        return blocking({ plain.close() }) {
            plain.connect(InetSocketAddress(device.host, device.port), CONNECT_MS)
            plain.tcpNoDelay = true
            val secure = anyDevice.socketFactory.createSocket(plain, device.host, device.port, true) as javax.net.ssl.SSLSocket
            secure.soTimeout = CONNECT_MS
            secure.startHandshake()
            secure.soTimeout = 0
            SocketWire(secure, addressOn(plain, device))
        }
    }

    override suspend fun listen(address: String): CastPort = withContext(Dispatchers.IO) {
        val server = try { ServerSocket(0, 8, InetAddress.getByName(address)) } catch (_: IOException) { throw CastTrouble("The phone couldn't offer its songs to the device") }
        object : CastPort {
            override val port = server.localPort
            override suspend fun accept(): CastWire = blocking({ server.close() }) { server.accept().let { SocketWire(it, address) } }
            override fun close() = server.close()
        }
    }

    private class SocketWire(private val socket: Socket, override val localAddress: String) : CastWire {
        override suspend fun read(into: ByteArray) = blocking(::close) { socket.getInputStream().read(into) }
        override suspend fun write(bytes: ByteArray, count: Int) = blocking(::close) { socket.getOutputStream().run { write(bytes, 0, count); flush() } }
        // Saying goodbye over TLS can wait for the network, which the main thread may not.
        override fun close() { thread(isDaemon = true) { try { socket.close() } catch (_: IOException) { } } }
    }

    private companion object {
        const val CONNECT_MS = 5_000

        /**
         * Accepts any certificate. Cast devices sign their own, so there is nothing to check it against. Used for the
         * connection to a device the listener picked and nothing else; what goes over it is no secret of theirs.
         */
        val anyDevice: SSLContext by lazy {
            SSLContext.getInstance("TLS").apply {
                init(null, arrayOf(object : X509TrustManager {
                    override fun checkClientTrusted(chain: Array<out X509Certificate>?, type: String?) = Unit
                    override fun checkServerTrusted(chain: Array<out X509Certificate>?, type: String?) = Unit
                    override fun getAcceptedIssuers() = emptyArray<X509Certificate>()
                }), SecureRandom())
            }
        }

        /** Runs [work] on a thread that may wait. A socket can't be interrupted, only closed, which [stop] does. */
        suspend fun <T> blocking(stop: () -> Unit, work: () -> T): T = suspendCancellableCoroutine { waiting ->
            waiting.invokeOnCancellation { stop() }
            Dispatchers.IO.dispatch(waiting.context, Runnable {
                try { waiting.resume(work()) } catch (_: IOException) { waiting.resumeWithException(CastTrouble("The connection was lost")) }
                catch (_: RuntimeException) { waiting.resumeWithException(CastTrouble("The connection was lost")) }
            })
        }
    }
}
