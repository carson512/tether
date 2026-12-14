package app.tether.link

import android.content.Context
import android.net.nsd.NsdManager
import android.net.nsd.NsdServiceInfo
import android.os.Build
import android.os.Process
import android.util.Log
import java.io.IOException
import java.net.ServerSocket
import java.net.Socket

/**
 * TCP control transport over local Wi-Fi or hotspot (for Mac / desktop clients without BLE).
 * Carries the exact same length-prefixed P-256 handshake and AES-256-GCM record stream as L2CAP/GATT.
 */
class TcpControlTransport(private val socket: Socket) : Transport {
    override val label = "wifi-tcp"
    override val address: String = socket.inetAddress?.hostAddress ?: "?"
    private val out = socket.getOutputStream()
    @Volatile private var closed = false

    override fun start(onBytes: (ByteArray, Int) -> Unit, onClosed: () -> Unit) {
        Thread({
            Process.setThreadPriority(Process.THREAD_PRIORITY_AUDIO)
            val buf = ByteArray(4096)
            try {
                val input = socket.getInputStream()
                while (!closed) {
                    val n = input.read(buf)
                    if (n < 0) break
                    if (n > 0) onBytes(buf, n)
                }
            } catch (e: IOException) {
                if (!closed) Log.i(TAG, "wifi-tcp read ended: ${e.message}")
            } finally {
                close()
                onClosed()
            }
        }, "wifi-tcp-rx").start()
    }

    override fun write(bytes: ByteArray) {
        if (closed) throw IOException("closed")
        synchronized(out) {
            out.write(bytes)
            out.flush()
        }
    }

    override fun close() {
        if (closed) return
        closed = true
        runCatching { socket.close() }
    }

    companion object { const val TAG = "Tether" }
}

/**
 * Listens for Wi-Fi / hotspot TCP control connections and advertises `_tether._tcp.` via mDNS.
 */
class TcpControlServer(
    private val context: Context,
    private val onClient: (Transport) -> Unit,
) {
    private val lock = Any()
    private var server: ServerSocket? = null
    private var acceptThread: Thread? = null
    private var regListener: NsdManager.RegistrationListener? = null
    @Volatile private var closed = false

    val port: Int get() = server?.localPort ?: 0

    fun start() {
        synchronized(lock) {
            if (server != null) return
            closed = false
            val ss = try {
                ServerSocket(DEFAULT_PORT).apply { reuseAddress = true }
            } catch (_: IOException) {
                ServerSocket(0).apply { reuseAddress = true }
            }
            server = ss
            acceptThread = Thread({ acceptLoop(ss) }, "wifi-tcp-accept").apply { start() }
            registerNsd(ss.localPort)
            Log.i(TAG, "wifi-tcp control listening on tcp:${ss.localPort}")
        }
    }

    fun stop() {
        synchronized(lock) {
            closed = true
            unregisterNsd()
            runCatching { server?.close() }
            server = null
            acceptThread = null
        }
    }

    private fun acceptLoop(ss: ServerSocket) {
        while (!closed && !ss.isClosed) {
            try {
                val sock = ss.accept()
                sock.tcpNoDelay = true
                sock.keepAlive = true
                Log.i(TAG, "wifi-tcp client connected: ${sock.remoteSocketAddress}")
                onClient(TcpControlTransport(sock))
            } catch (_: IOException) {
                if (!closed) Log.d(TAG, "wifi-tcp accept ended")
                break
            } catch (t: Throwable) {
                Log.w(TAG, "wifi-tcp accept error: ${t.message}")
            }
        }
    }

    private fun registerNsd(listenPort: Int) {
        val nsd = context.getSystemService(Context.NSD_SERVICE) as? NsdManager ?: return
        val info = NsdServiceInfo().apply {
            serviceName = "Tether-${Build.MODEL}".take(63)
            serviceType = SERVICE_TYPE
            port = listenPort
        }
        val listener = object : NsdManager.RegistrationListener {
            override fun onServiceRegistered(serviceInfo: NsdServiceInfo) {
                Log.i(TAG, "mDNS registered ${serviceInfo.serviceName} on :$listenPort")
            }
            override fun onRegistrationFailed(serviceInfo: NsdServiceInfo, errorCode: Int) {
                Log.w(TAG, "mDNS registration failed: $errorCode")
            }
            override fun onServiceUnregistered(serviceInfo: NsdServiceInfo) {}
            override fun onUnregistrationFailed(serviceInfo: NsdServiceInfo, errorCode: Int) {}
        }
        regListener = listener
        runCatching { nsd.registerService(info, NsdManager.PROTOCOL_DNS_SD, listener) }
    }

    private fun unregisterNsd() {
        val listener = regListener ?: return
        regListener = null
        val nsd = context.getSystemService(Context.NSD_SERVICE) as? NsdManager ?: return
        runCatching { nsd.unregisterService(listener) }
    }

    companion object {
        const val TAG = "Tether"
        const val DEFAULT_PORT = 49153
        const val SERVICE_TYPE = "_tether._tcp."
    }
}
