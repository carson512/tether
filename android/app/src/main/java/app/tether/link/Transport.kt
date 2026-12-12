package app.tether.link

import android.annotation.SuppressLint
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothGatt
import android.bluetooth.BluetoothGattCharacteristic
import android.bluetooth.BluetoothGattServer
import android.bluetooth.BluetoothSocket
import android.util.Log
import java.io.IOException
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

/** A reliable, ordered byte pipe to the iPhone. */
interface Transport {
    val label: String
    val address: String
    /** A test transport: whatever its client asks is never done for real (no call, SMS or edit), however late it runs. */
    val dry: Boolean get() = false
    /**
     * Whether each read hands over one link-layer packet (an L2CAP SDU, or a part of a large one): a damaged record is
     * then dropped and the stream picks up at a later read, instead of ending the session (LinkDamage, protocol §4).
     */
    val packets: Boolean get() = false
    fun start(onBytes: (ByteArray, Int) -> Unit, onClosed: () -> Unit)
    fun write(bytes: ByteArray)
    fun close()
}

/** L2CAP connection-oriented channel (primary). */
class L2capTransport(private val socket: BluetoothSocket) : Transport {
    override val label = "l2cap"
    override val packets = true
    @SuppressLint("MissingPermission")
    override val address: String = socket.remoteDevice?.address ?: "?"
    private val out = socket.outputStream
    @Volatile private var closed = false

    override fun start(onBytes: (ByteArray, Int) -> Unit, onClosed: () -> Unit) {
        Thread({
            // Uplink audio is decoded on this thread (Connection → Hub.onAudio): audio priority.
            android.os.Process.setThreadPriority(android.os.Process.THREAD_PRIORITY_AUDIO)
            val buf = ByteArray(4096)
            try {
                val input = socket.inputStream
                while (!closed) {
                    val n = input.read(buf)
                    if (n < 0) break
                    if (n > 0) onBytes(buf, n)
                }
            } catch (e: IOException) {
                if (!closed) Log.i(TAG, "l2cap read ended: ${e.message}")
            } finally {
                close()
                onClosed()
            }
        }, "l2cap-rx").start()
    }

    override fun write(bytes: ByteArray) {
        if (closed) throw IOException("closed")
        synchronized(out) {
            // ZTE / Unisoc L2CAP CoC silently drops single writes > ~1 KB; chunk writes to stay safe.
            var offset = 0
            while (offset < bytes.size) {
                val n = minOf(L2CAP_WRITE_CHUNK, bytes.size - offset)
                out.write(bytes, offset, n)
                offset += n
            }
            out.flush()
        }
    }

    override fun close() {
        if (closed) return
        closed = true
        runCatching { socket.close() }
    }

    companion object {
        const val TAG = "Tether"
        private const val L2CAP_WRITE_CHUNK = 512
    }
}

/**
 * GATT fallback: RX writes and TX notifications carry the same byte stream as L2CAP,
 * chunked to MTU-3. Notifications are flow-controlled by onNotificationSent.
 */
@SuppressLint("MissingPermission")
class GattTransport internal constructor(
    override val address: String,
    private val notify: (ByteArray) -> Int,
    private val notificationTimeoutMs: Long = 2_000,
) : Transport {
    constructor(server: BluetoothGattServer, device: BluetoothDevice, tx: BluetoothGattCharacteristic) :
        this(device.address, { bytes -> GattCompat.notify(server, device, tx, bytes) })

    override val label = "gatt"
    @Volatile var mtu = 23
    private val sent = ArrayBlockingQueue<Int>(1)
    private val closed = AtomicBoolean(false)
    val isClosed get() = closed.get()

    /** Set by the peripheral: the central started a new session on this GATT connection (its first record). */
    var onPeerRestart: ((ByteArray) -> Unit)? = null
    fun peerRestarted(firstRecord: ByteArray) { onPeerRestart?.invoke(firstRecord) }
    private var onBytes: ((ByteArray, Int) -> Unit)? = null
    private var onClosed: (() -> Unit)? = null

    override fun start(onBytes: (ByteArray, Int) -> Unit, onClosed: () -> Unit) {
        this.onBytes = onBytes
        this.onClosed = onClosed
    }

    fun received(value: ByteArray) {
        onBytes?.invoke(value, value.size)
    }

    private enum class Notification { DATA, WAKE }
    private var pending: Notification? = null
    private var pendingAt = 0L

    @Synchronized fun notificationSent(status: Int) {
        val completed = pending
        pending = null
        if (completed == Notification.DATA) sent.offer(status)
    }

    /** A wake whose completion never came must not hold the slot: data and every later wake would wait for it. */
    private fun clearStaleWake() {
        if (pending == Notification.WAKE &&
            System.nanoTime() - pendingAt > TimeUnit.MILLISECONDS.toNanos(notificationTimeoutMs)) {
            Log.w(TAG, "gatt wake completion missing; slot freed")
            pending = null
        }
    }

    /** TX and wake share Android's completion callback. An in-flight TX notification can already wake the peer. */
    @Synchronized fun wake(notifyWake: () -> Int): String {
        if (isClosed) return "GATT pipe closed"
        clearStaleWake()
        if (pending != null) return "GATT notification in flight"
        pending = Notification.WAKE
        pendingAt = System.nanoTime()
        var accepted = false
        try {
            accepted = notifyWake() == GattCompat.SUCCESS
            return if (accepted) "sent" else "GATT wake not queued"
        } finally {
            // If Android accepted the wake, its callback will clear the slot.
            if (!accepted) pending = null
        }
    }

    @Synchronized private fun startNotification(bytes: ByteArray): Boolean {
        if (isClosed) throw IOException("closed")
        clearStaleWake()
        if (pending != null) return false
        pending = Notification.DATA
        pendingAt = System.nanoTime()
        try {
            if (notify(bytes) == GattCompat.SUCCESS) return true
        } catch (e: RuntimeException) {
            pending = null
            throw IOException("Android refused a ${bytes.size}-byte GATT notification: ${e.message}", e)
        }
        pending = null
        return false
    }

    /** Runs on the connection writer. Hand control back only after this record, so it can pick urgent work next. */
    override fun write(bytes: ByteArray) {
        if (isClosed) throw IOException("closed")
        for (part in chunk(bytes, mtu)) {
            val deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(notificationTimeoutMs)
            while (!startNotification(part)) {
                if (System.nanoTime() >= deadline) throw IOException("GATT notification could not be queued")
                Thread.sleep(10)
            }
            val status = sent.poll(notificationTimeoutMs, TimeUnit.MILLISECONDS)
            if (isClosed) throw IOException("closed")
            if (status == null) {
                // Android took the chunk but never confirmed it: go on, as this pipe always did (ending the session for a lost
                // callback costs a reconnect and a sync). A stack that is really stuck refuses the next chunk above.
                Log.w(TAG, "gatt notify ack timeout")
                missedCompletion()
                continue
            }
            if (status !in DELIVERED) throw IOException("GATT notification failed (status $status)")
        }
    }

    @Synchronized private fun missedCompletion() { if (pending == Notification.DATA) pending = null }

    override fun close() {
        if (!closed.compareAndSet(false, true)) return
        sent.offer(GattCompat.FAILED)
        onClosed?.invoke()
    }

    companion object {
        const val TAG = "Tether"
        /** onNotificationSent statuses that mean the chunk went out: Android's GATT server reports
         *  GATT_CONNECTION_CONGESTED for a notification it did queue while the LE link's L2CAP channel is congested
         *  (a busy sync), so that one must not end the session. */
        private val DELIVERED = setOf(GattCompat.SUCCESS, BluetoothGatt.GATT_CONNECTION_CONGESTED)
        /** The longest attribute value ATT allows (Core spec Vol 3 Part F 3.2.9); Android throws above it. */
        const val MAX_ATTRIBUTE = 512
        /** [bytes] cut into notification-sized pieces (MTU - 3, at least 20, at most [MAX_ATTRIBUTE]), in order. */
        fun chunk(bytes: ByteArray, mtu: Int): List<ByteArray> {
            val step = (mtu - 3).coerceIn(20, MAX_ATTRIBUTE)
            return (bytes.indices step step).map { bytes.copyOfRange(it, minOf(bytes.size, it + step)) }
        }
    }
}
