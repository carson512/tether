package app.tether.link

import android.content.Context
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import android.os.Process
import android.os.SystemClock
import android.util.Base64
import android.util.Log
import app.tether.core.Kind
import app.tether.core.Message
import app.tether.core.Proto
import app.tether.core.Record
import app.tether.core.SecureSession
import org.json.JSONArray
import org.json.JSONObject
import java.io.IOException
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.Inet4Address
import java.net.InetSocketAddress
import java.net.NetworkInterface
import java.net.SocketAddress
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledExecutorService
import java.util.concurrent.TimeUnit

/**
 * Optional local Wi-Fi / Hotspot UDP audio side-channel (Route A).
 *
 * BLE remains the control plane and fallback media path. When both devices share a Wi-Fi router
 * or the iPhone connects to this phone's hotspot, encrypted Opus/PCMU [AudioFrame]s flow over UDP
 * with independent AES-256-GCM keys so BLE link congestion or HFP eSCO coexistence does not stall audio.
 */
class WifiAudioChannel(
    private val context: Context,
    private val onUplinkAudio: (ByteArray) -> Unit,
    private val onOfferChanged: (Message) -> Unit,
) {
    private val lock = Any()
    private var socket: DatagramSocket? = null
    private var rxThread: Thread? = null
    private var monitor: ScheduledExecutorService? = null
    private var netCallback: ConnectivityManager.NetworkCallback? = null

    @Volatile private var closed = false
    @Volatile private var session: SecureSession? = null
    @Volatile private var secret: ByteArray? = null
    @Volatile private var peerAddress: SocketAddress? = null
    @Volatile private var lastRxAt = 0L
    @Volatile private var lastIps: List<String> = emptyList()
    @Volatile private var generation = 0

    val port: Int get() = socket?.localPort ?: 0
    val isActive: Boolean
        get() = !closed && socket != null && session != null && peerAddress != null &&
            (SystemClock.elapsedRealtime() - lastRxAt) < ACTIVE_TIMEOUT_MS

    fun start() {
        synchronized(lock) {
            if (socket != null) return
            closed = false
            val ds = DatagramSocket(0).apply { reuseAddress = true }
            socket = ds
            rotateSecretLocked()
            lastIps = collectLocalIpv4s()
            rxThread = Thread({ rxLoop(ds) }, "wifi-audio-rx").apply { start() }
            registerNetworkCallback()
            monitor = Executors.newSingleThreadScheduledExecutor { r -> Thread(r, "wifi-audio-mon") }.apply {
                scheduleWithFixedDelay({ checkIps() }, IP_POLL_MS, IP_POLL_MS, TimeUnit.MILLISECONDS)
            }
            Log.i(TAG, "wifi audio listening on udp:${ds.localPort}, ips=$lastIps")
        }
    }

    fun stop() {
        synchronized(lock) {
            closed = true
            unregisterNetworkCallback()
            monitor?.shutdownNow()
            monitor = null
            runCatching { socket?.close() }
            socket = null
            rxThread = null
            peerAddress = null
            session = null
            secret = null
            lastRxAt = 0L
        }
    }

    /**
     * Rotates keys for a newly established/replaced client link and builds the initial offer message.
     */
    fun buildFreshOffer(): Message? {
        synchronized(lock) {
            val ds = socket ?: return null
            rotateSecretLocked()
            peerAddress = null
            lastRxAt = 0L
            lastIps = collectLocalIpv4s()
            return buildOfferLocked(ds.localPort, lastIps)
        }
    }

    /** Sends an encrypted AudioFrame over UDP if the peer Wi-Fi path is active. Returns true if sent. */
    fun sendAudio(frameBytes: ByteArray): Boolean {
        if (!isActive) return false
        val ds = socket ?: return false
        val s = session ?: return false
        val addr = peerAddress ?: return false
        return try {
            val pktBytes = s.seal(Proto.CH_AUDIO, frameBytes).encoded()
            ds.send(DatagramPacket(pktBytes, pktBytes.size, addr))
            true
        } catch (e: IOException) {
            false
        }
    }

    private fun sendProbePong(ds: DatagramSocket, s: SecureSession, addr: SocketAddress, payload: ByteArray) {
        try {
            val pktBytes = s.seal(CH_PROBE, payload).encoded()
            ds.send(DatagramPacket(pktBytes, pktBytes.size, addr))
        } catch (_: IOException) {
        }
    }

    private fun rxLoop(ds: DatagramSocket) {
        Process.setThreadPriority(Process.THREAD_PRIORITY_AUDIO)
        val buf = ByteArray(2048)
        val packet = DatagramPacket(buf, buf.size)
        while (!closed && !ds.isClosed) {
            try {
                packet.length = buf.size
                ds.receive(packet)
                val len = packet.length
                if (len < 3) continue
                val recLen = ((buf[0].toInt() and 0xff) shl 8) or (buf[1].toInt() and 0xff)
                if (recLen <= 0 || recLen + 2 != len) continue
                val kind = buf[2].toInt() and 0xff
                if (kind != Kind.SEALED) continue
                val body = buf.copyOfRange(3, len)
                val s = session ?: continue
                when (val opened = s.openLenient(Record(kind, body))) {
                    is SecureSession.Opened.Ok -> {
                        val sender = packet.socketAddress
                        if (peerAddress != sender) {
                            Log.i(TAG, "wifi audio peer active: $sender")
                        }
                        peerAddress = sender
                        lastRxAt = SystemClock.elapsedRealtime()
                        when (opened.channel) {
                            Proto.CH_AUDIO -> onUplinkAudio(opened.payload)
                            CH_PROBE -> sendProbePong(ds, s, sender, opened.payload)
                        }
                    }
                    is SecureSession.Opened.Dropped -> Unit
                }
            } catch (_: IOException) {
                if (!closed) Log.d(TAG, "wifi audio rx closed")
                break
            } catch (t: Throwable) {
                Log.w(TAG, "wifi audio rx error: ${t.message}")
            }
        }
    }

    private fun rotateSecretLocked() {
        val raw = ByteArray(32).also { SecureRandom().nextBytes(it) }
        secret = raw
        val p2c = deriveDirectionKey(raw, "down")
        val c2p = deriveDirectionKey(raw, "up")
        session = SecureSession(sendKey = p2c, recvKey = c2p)
        generation++
    }

    private fun buildOfferLocked(listenPort: Int, ips: List<String>): Message {
        val sec = secret ?: ByteArray(32)
        val keyB64 = Base64.encodeToString(sec, Base64.URL_SAFE or Base64.NO_WRAP or Base64.NO_PADDING)
        val body = JSONObject()
            .put("port", if (ips.isEmpty()) 0 else listenPort)
            .put("ips", JSONArray(ips))
            .put("key", keyB64)
            .put("gen", generation)
        return Message(MSG_OFFER, body)
    }

    private fun checkIps() {
        val offer: Message? = synchronized(lock) {
            if (closed || socket == null) return
            val current = collectLocalIpv4s()
            if (current == lastIps) return
            lastIps = current
            // Interface IP changed (e.g. hotspot toggled or Wi-Fi switched); rotate keys & counters
            // so a peer that called stop() on empty IPs does not restart at ctr=0 against an old recvCounter.
            if (current.isNotEmpty()) rotateSecretLocked()
            peerAddress = null
            lastRxAt = 0L
            Log.i(TAG, "wifi audio ips changed: $current")
            buildOfferLocked(socket!!.localPort, current)
        }
        if (offer != null) onOfferChanged(offer)
    }

    private fun registerNetworkCallback() {
        val cm = context.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager ?: return
        val req = NetworkRequest.Builder()
            .addTransportType(NetworkCapabilities.TRANSPORT_WIFI)
            .build()
        val cb = object : ConnectivityManager.NetworkCallback() {
            override fun onAvailable(network: Network) { checkIps() }
            override fun onLost(network: Network) { checkIps() }
            override fun onLinkPropertiesChanged(network: Network, linkProperties: android.net.LinkProperties) { checkIps() }
        }
        netCallback = cb
        runCatching { cm.registerNetworkCallback(req, cb) }
    }

    private fun unregisterNetworkCallback() {
        val cb = netCallback ?: return
        netCallback = null
        val cm = context.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager ?: return
        runCatching { cm.unregisterNetworkCallback(cb) }
    }

    companion object {
        const val TAG = "Tether"
        const val MSG_OFFER = "x.tether.wifi.offer"
        const val CH_PROBE = 0x02
        private const val ACTIVE_TIMEOUT_MS = 5_000L
        private const val IP_POLL_MS = 3_000L

        private fun deriveDirectionKey(master: ByteArray, label: String): ByteArray {
            val md = MessageDigest.getInstance("SHA-256")
            md.update(master)
            md.update(label.toByteArray(Charsets.UTF_8))
            return md.digest()
        }

        /**
         * Enumerates candidate local IPv4 addresses for both Wi-Fi client mode (wlan0)
         * and SoftAP / hotspot mode (ap0, swlan0, softap0, wlan*).
         */
        fun collectLocalIpv4s(): List<String> {
            val candidates = mutableListOf<Pair<Int, String>>()
            val ifaces = runCatching { NetworkInterface.getNetworkInterfaces() }.getOrNull() ?: return emptyList()
            while (ifaces.hasMoreElements()) {
                val nif = ifaces.nextElement()
                if (!nif.isUp || nif.isLoopback || nif.isPointToPoint) continue
                val name = nif.name.lowercase()
                if (!isWifiOrHotspotInterface(name)) continue
                val priority = if (name.startsWith("wlan") || name.startsWith("wifi")) 1 else 0
                val addrs = nif.inetAddresses
                while (addrs.hasMoreElements()) {
                    val addr = addrs.nextElement()
                    if (addr is Inet4Address && !addr.isLoopbackAddress && !addr.isLinkLocalAddress) {
                        val host = addr.hostAddress ?: continue
                        candidates.add(priority to host)
                    }
                }
            }
            return candidates.sortedBy { it.first }.map { it.second }.distinct()
        }

        /**
         * Returns true only for Wi-Fi station and SoftAP/hotspot interfaces, excluding
         * cellular (e.g. rmnet, ccmni, sipa_eth), VPN (tun, ppp), and other non-Wi-Fi links.
         */
        fun isWifiOrHotspotInterface(name: String): Boolean {
            val lower = name.lowercase()
            return lower.startsWith("ap") ||
                lower.startsWith("softap") ||
                lower.startsWith("swlan") ||
                lower.startsWith("wlan") ||
                lower.startsWith("wifi")
        }
    }
}
