package app.tether.helper

import android.annotation.SuppressLint
import android.media.AudioAttributes
import android.media.AudioDeviceInfo
import android.media.AudioFormat
import android.media.AudioManager
import android.media.AudioRecord
import android.media.AudioTrack
import android.media.MediaRecorder
import android.os.Build
import android.os.SystemClock
import org.json.JSONArray
import org.json.JSONObject
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.sin
import kotlin.math.sqrt

/** Downlink (far-end voice) capture. */
interface Capture {
    val name: String
    /** Fills [buf] with mono PCM16; returns samples read or < 0. */
    fun read(buf: ShortArray): Int
    fun bufferFrames(): Int
    /** Audio captured by the system but not read by us yet, in frames (-1 if unknown). */
    fun backlogFrames(): Int = -1
    /** Frames the system has captured so far, from its timestamp (-1 if unknown): the capture's sample clock. */
    fun capturedFrames(): Long = -1
    /** Discards up to [max] frames that are already buffered, never waiting for new audio; returns how many. */
    fun drain(max: Int): Int = 0
    /** Stops recording without releasing: a [read] blocked on another thread returns. [stop] still has to follow. */
    fun halt() {}
    fun stop()
}

/** Uplink (what the far end hears) injection. */
interface Inject {
    val name: String
    fun write(buf: ShortArray, n: Int = buf.size)
    fun routedTo(): String
    fun bufferFrames(): Int
    fun latencyMs(): Int
    /** Written but not yet played, in frames. */
    fun queuedFrames(): Int = -1
    /** Times the track ran dry since it started (-1 if unknown). */
    fun underruns(): Int = -1
    /** Frames played so far, from the track's timestamp extrapolated to now (-1 if unknown): the call's sample clock. */
    fun playedFrames(): Long = -1
    /**
     * Written and not yet played, from the timestamp (smoother than [queuedFrames]); -1 until the track is playing
     * (its first timestamp), from [queuedFrames] when it never gives one.
     */
    fun pendingFrames(): Int = -1
    /** AudioDeviceInfo type the track plays to now (-1 unknown): TYPE_TELEPHONY (18) is the call's uplink. */
    fun routedType(): Int = -1
    /** Stops playing without releasing: a [write] blocked on another thread returns. [stop] still has to follow. */
    fun halt() {}
    fun stop()
}

@SuppressLint("MissingPermission", "PrivateApi", "DiscouragedPrivateApi", "WrongConstant")
object CallAudio {
    /**
     * What this Android version can do for call audio (the shell's permissions grow with the version):
     * 13+: the interception API (plus the older routes as fallbacks); 11-12: capture the voice call and inject into
     * the incall-music path (telephony_tx); 10 and below: nothing (the shell may not capture a call).
     */
    const val MIN_SDK_AUDIO = 30
    const val FULL_SDK_AUDIO = 33
    val captureMethods: List<String> get() = captureMethodsFor(Build.VERSION.SDK_INT)
    val injectMethods: List<String> get() = injectMethodsFor(Build.VERSION.SDK_INT, unwired = { uplinkUnwired }) { interceptInjectDead }

    /** [captureMethods] on Android [sdk], best first. */
    fun captureMethodsFor(sdk: Int): List<String> = when {
        sdk >= FULL_SDK_AUDIO -> listOf("intercept", "voice_downlink", "telephony_rx", "voice_call")
        sdk >= MIN_SDK_AUDIO -> listOf("voice_downlink", "voice_call", "telephony_rx")
        else -> emptyList()
    }

    /** [injectMethods] on Android [sdk], best first; [interceptDead] is asked only on 13+, [unwired] on 11+. */
    fun injectMethodsFor(sdk: Int, unwired: () -> Boolean = { false }, interceptDead: () -> Boolean): List<String> = when {
        sdk >= FULL_SDK_AUDIO -> UplinkRoutes.injectOrder(listOf("intercept", "telephony_tx", "policy_mix"), interceptDead(), unwired())
        sdk >= MIN_SDK_AUDIO -> if (unwired()) emptyList() else listOf("telephony_tx")
        else -> emptyList()
    }

    /**
     * The interception API's uplink track goes nowhere on this phone (Qualcomm, no `afe-proxy-playback` mixer path:
     * [UplinkRoutes]), so it is never used to inject; read once from the vendor's mixer configuration.
     */
    val interceptInjectDead: Boolean by lazy {
        (silence == Silence.QUALCOMM || silence == Silence.SAMSUNG_QUALCOMM) && UplinkRoutes.afeProxyMissing(readMixerPaths())
    }

    /**
     * No inject method reaches the call on this phone: the interception API's route is not wired ([interceptInjectDead])
     * and the audio policy does not route in-call music to Telephony Tx ([UplinkRoutes.incallMusicUnrouted]), so
     * `telephony_tx` and `policy_mix` end on the same unwired AFE proxy. Read once from the vendor's configuration.
     * Never on a Samsung ([UplinkRoutes.unwired]).
     */
    val uplinkUnwired: Boolean by lazy { UplinkRoutes.unwired(silence == Silence.QUALCOMM, interceptInjectDead) { readAudioPolicies() } }

    private val audioConfigDirs = listOf("/vendor/etc", "/vendor/etc/audio", "/odm/etc", "/odm/etc/audio")

    /**
     * A capture's timestamp, false when there is none: also when the record is gone. At a call's end the call's
     * capture may already be torn down under us, and getTimestamp then throws IllegalStateException ("Unable to retrieve
     * AudioRecord pointer"): on a Xiaomi Mi 8 that killed the helper in its call-end snapshot, before it restored the
     * phone's call audio (2026-12-05).
     */
    private fun stamped(rec: AudioRecord, ts: android.media.AudioTimestamp): Boolean =
        orFalse { rec.getTimestamp(ts, android.media.AudioTimestamp.TIMEBASE_MONOTONIC) == AudioRecord.SUCCESS }

    /** [f], false when it throws (a released audio object). */
    fun orFalse(f: () -> Boolean): Boolean = orElse(false, f)

    /**
     * [f], or [d] when the audio object is already released (IllegalStateException "Unable to retrieve AudioTrack
     * pointer for getBufferSizeInFrames()": a Xiaomi Mi 8 at a call's end, 2026-12-05).
     */
    fun <T> orElse(d: T, f: () -> T): T = try { f() } catch (e: IllegalStateException) { d }

    private fun readMixerPaths(): List<String> = readAudioConfig(audioConfigDirs) { it.startsWith("mixer_paths") }

    /**
     * Every audio policy configuration Android may load: besides [audioConfigDirs], the per-SKU folders
     * (`/vendor/etc/audio/sku_<sku>`, searched first on many newer Qualcomm phones) and `/system/etc`. More files can only
     * keep the inject methods ([UplinkRoutes.incallMusicUnrouted] is false as soon as one of them routes in-call music).
     */
    private fun readAudioPolicies(): List<String> {
        val sku = listOf("/vendor/etc/audio", "/odm/etc/audio").flatMap { d ->
            java.io.File(d).listFiles { f -> f.isDirectory && f.name.startsWith("sku_") }?.map { it.path }.orEmpty()
        }
        return readAudioConfig(audioConfigDirs + sku + "/system/etc") { it.contains("audio_policy_configuration") }
    }

    private fun readAudioConfig(dirs: List<String>, name: (String) -> Boolean): List<String> = dirs
        .flatMap { d -> java.io.File(d).listFiles { f -> name(f.name) && f.name.endsWith(".xml") }?.toList().orEmpty() }
        .mapNotNull { f -> runCatching { f.readText() }.getOrNull() }

    private val am get() = ShellEnv.audioManager

    fun format(rate: Int): AudioFormat = AudioFormat.Builder()
        .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
        .setSampleRate(rate)
        .setChannelMask(AudioFormat.CHANNEL_IN_MONO)
        .build()

    private fun outFormat(rate: Int): AudioFormat = AudioFormat.Builder()
        .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
        .setSampleRate(rate)
        .setChannelMask(AudioFormat.CHANNEL_OUT_MONO)
        .build()

    fun telephonyDevice(output: Boolean): AudioDeviceInfo? =
        am.getDevices(if (output) AudioManager.GET_DEVICES_OUTPUTS else AudioManager.GET_DEVICES_INPUTS)
            .firstOrNull { it.type == AudioDeviceInfo.TYPE_TELEPHONY }

    fun isInterceptable(): Boolean? = try {
        AudioManager::class.java.getMethod("isPstnCallAudioInterceptable").invoke(am) as Boolean
    } catch (t: Throwable) {
        null
    }

    // ---------------------------------------------------------------- capture

    fun openCapture(method: String, rate: Int): Capture {
        val rec: AudioRecord = when (method) {
            "intercept" -> AudioManager::class.java
                .getMethod("getCallDownlinkExtractionAudioRecord", AudioFormat::class.java)
                .invoke(am, format(rate)) as AudioRecord
            "voice_downlink" -> buildRecord(MediaRecorder.AudioSource.VOICE_DOWNLINK, rate)
            "voice_call" -> buildRecord(MediaRecorder.AudioSource.VOICE_CALL, rate)
            "voice_uplink" -> buildRecord(MediaRecorder.AudioSource.VOICE_UPLINK, rate)
            "voice_communication" -> buildRecord(MediaRecorder.AudioSource.VOICE_COMMUNICATION, rate)
            "telephony_rx" -> buildRecord(MediaRecorder.AudioSource.DEFAULT, rate).also { r ->
                val dev = telephonyDevice(false) ?: run { r.release(); error("no telephony input device") }
                r.preferredDevice = dev
            }
            // Samsung's call-forwarding mode (CallForward): the far end arrives on the microphone input.
            "callfwd" -> callFwdRecord(rate)
            else -> error("unknown capture method $method")
        }
        // Samsung's call-forwarding mode: the caller's level differs from call to call, so a fresh adaptive gain per call.
        val agc = if (method == "callfwd") CallForward.Agc() else null
        if (agc != null) CallFwdLevel.reset()
        if (rec.state != AudioRecord.STATE_INITIALIZED) {
            rec.release(); error("AudioRecord not initialized")
        }
        rec.startRecording()
        if (rec.recordingState != AudioRecord.RECORDSTATE_RECORDING) {
            rec.release(); error("startRecording failed")
        }
        return object : Capture {
            override val name = method
            private var readFrames = 0L
            private val ts = android.media.AudioTimestamp()
            override fun read(buf: ShortArray) = rec.read(buf, 0, buf.size, AudioRecord.READ_BLOCKING).also {
                if (it > 0) { readFrames += it; if (agc != null) { agc.process(buf, it); CallFwdLevel.add(buf, it) } }
            }
            override fun bufferFrames() = orElse(-1) { rec.bufferSizeInFrames }
            override fun capturedFrames(): Long = if (!stamped(rec, ts)) -1
                else ts.framePosition + (System.nanoTime() - ts.nanoTime) * rec.sampleRate / 1_000_000_000L
            override fun backlogFrames(): Int {
                if (!stamped(rec, ts)) return -1
                val now = System.nanoTime()
                val captured = ts.framePosition + (now - ts.nanoTime) * rec.sampleRate / 1_000_000_000L
                return (captured - readFrames).toInt()
            }
            override fun drain(max: Int): Int {
                val b = ShortArray(minOf(maxOf(max, 1), 1024))
                var left = max
                while (left > 0) {
                    val n = rec.read(b, 0, minOf(left, b.size), AudioRecord.READ_NON_BLOCKING)
                    if (n <= 0) break
                    readFrames += n; left -= n
                }
                return max - left
            }
            override fun halt() { runCatching { rec.stop() } }
            override fun stop() { runCatching { rec.stop() }; runCatching { rec.release() } }
        }
    }

    /** The call-forwarding capture: the microphone input, else voice recognition, else unprocessed. */
    private fun callFwdRecord(rate: Int): AudioRecord {
        val tried = ArrayList<String>()
        for (src in listOf(MediaRecorder.AudioSource.MIC, MediaRecorder.AudioSource.VOICE_RECOGNITION, MediaRecorder.AudioSource.UNPROCESSED)) {
            val r = try { buildRecord(src, rate) } catch (t: Throwable) { tried.add("$src: ${t.message}"); continue }
            if (r.state == AudioRecord.STATE_INITIALIZED) return r
            r.release(); tried.add("$src: not initialized")
        }
        error("no call-forwarding capture (${tried.joinToString("; ")})")
    }

    /** The far end's level on the call-forwarding capture after the gain: speech frames only, for INFO and reports. */
    object CallFwdLevel {
        private val h = CallForward.LevelHistogram()
        fun reset() = h.reset()
        fun add(buf: ShortArray, n: Int) = h.add(CallForward.rmsDb(buf, n))
        /** Active speech level in dBFS (CallForward.LevelHistogram), NaN before any speech. */
        fun db(): Double = h.activeDb()
        fun speechFrames(): Int = h.frames()
    }

    // ---------------------------------------------------------------- call-forwarding switches (CallForward)

    fun callFwdRead(s: CallForward.Switch): CallForward.State =
        runCatching { CallForward.parse(s.key, am.getParameters(s.key)) }.getOrDefault(CallForward.State.ABSENT)

    fun callFwdSet(s: CallForward.Switch, on: Boolean) { runCatching { am.setParameters("${s.key}=$on") } }

    /**
     * Switches the mode on for [callId] (marker first, so a crash still leaves a trace); null when no switch took. Never
     * without the marker: a mode on that no marker records could never be switched off again by a starting helper.
     */
    fun callFwdOn(callId: String): CallForward.Switch? {
        CallFwdMarker.write(CallForward.Marker(CallForward.Switch.FIRST, callId))
        if (CallFwdMarker.read() == null) { ShellEnv.log("call forwarding not used: its marker could not be written"); return null }
        val s = CallForward.switchOn(::callFwdRead, ::callFwdSet)
        if (s == null) { if (callFwdOff()) CallFwdMarker.clear() } else CallFwdMarker.write(CallForward.Marker(s, callId))
        return s
    }

    /** Switches both off; the marker goes only once both read off (else the next start tries again). */
    fun callFwdOff(): Boolean = CallForward.switchOff(::callFwdRead, ::callFwdSet).also { if (it) CallFwdMarker.clear() }

    /**
     * A starting helper's (and the app's `callfwd off` without a helper's) clean-up: both switches off only when Tether's
     * marker says Tether switched the mode on; a switch on without it is Samsung's own and is left alone. True when
     * nothing of Tether's is left on.
     */
    fun callFwdOffLeftover(): Boolean =
        if (!CallForward.isLeftover(CallFwdMarker.read(), resuming = null)) true
        else callFwdOff().also { ShellEnv.log("call forwarding leftover switched off: $it") }

    /** `callfwd` CLI and problem reports: both switches and the marker. */
    fun callFwdState(): JSONObject = JSONObject()
        .put("first", callFwdRead(CallForward.Switch.FIRST).name.lowercase())
        .put("second", callFwdRead(CallForward.Switch.SECOND).name.lowercase())
        .put("marker", CallFwdMarker.read()?.text() ?: JSONObject.NULL)

    /** Whether a headset is connected: then the call goes there and the mode is never used. */
    fun headsetConnected(): Boolean = runCatching {
        CallForward.isHeadset(am.getDevices(AudioManager.GET_DEVICES_OUTPUTS).map { it.type })
    }.getOrDefault(false)

    object CallFwdMarker {
        private val file = java.io.File("/data/local/tmp/tether-callfwd")
        fun write(m: CallForward.Marker) { runCatching { file.writeText(m.text()) } }
        fun read(): CallForward.Marker? = runCatching { if (file.exists()) CallForward.Marker.parse(file.readText()) else null }.getOrNull()
        fun clear() { runCatching { file.delete() } }
    }

    private fun buildRecord(source: Int, rate: Int): AudioRecord {
        val min = AudioRecord.getMinBufferSize(rate, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT)
        val b = AudioRecord.Builder()
            .setAudioSource(source)
            .setAudioFormat(format(rate))
            .setBufferSizeInBytes(maxOf(min, rate / 25 * 2)) // ≥ 40 ms; we read every 20 ms
        if (Build.VERSION.SDK_INT >= 31) b.setContext(ShellEnv.context)
        return b.build()
    }

    // ---------------------------------------------------------------- inject

    /**
     * Opens an uplink injection; [bufferMs] caps the playback buffer (what the uplink waits in it at most). The track is
     * playing when this returns, and Android has had time to report its route ([Inject.routedType]: the
     * caller judges it, see [InjectChoice]). A `telephony_tx` track routed anywhere but Telephony Tx is never returned.
     */
    fun openInject(method: String, rate: Int, bufferMs: Int = 40): Inject {
        if (method != "telephony_tx") return openInjectOnce(method, rate, bufferMs, lowLatency = false)
        // No low-latency (fast) track first: some Qualcomm HALs refuse a fast track on Telephony Tx and the policy then
        // plays it on the phone's own speaker instead (issue #15). Where the normal track is sent elsewhere, or Android
        // reports no route for it, the fast track (what 1.1.0 used, issue #14) gets the same check.
        val normal = try { openInjectOnce(method, rate, bufferMs, lowLatency = false) } catch (e: MisroutedException) {
            return try { openInjectOnce(method, rate, bufferMs, lowLatency = true) } catch (f: MisroutedException) {
                throw MisroutedException("${e.message}; the low-latency track too: ${f.message}")
            }
        }
        if (normal.routedType() >= 0) return normal
        normal.stop()
        // Routed to Telephony Tx (a wrong route throws), or no route reported either: then played as 1.1.0 played it.
        return runCatching { openInjectOnce(method, rate, bufferMs, lowLatency = true) }.getOrNull()
            ?: openInjectOnce(method, rate, bufferMs, lowLatency = false)
    }

    /** A `telephony_tx` track that Android routed somewhere other than the call's uplink (already released). */
    class MisroutedException(msg: String) : IllegalStateException(msg)

    private fun openInjectOnce(method: String, rate: Int, bufferMs: Int, lowLatency: Boolean): Inject {
        var policy: Any? = null
        val track: AudioTrack = when (method) {
            "intercept" -> AudioManager::class.java
                .getMethod("getCallUplinkInjectionAudioTrack", AudioFormat::class.java)
                .invoke(am, outFormat(rate)) as AudioTrack
            "telephony_tx" -> buildTrack(rate, AudioAttributes.USAGE_MEDIA, lowLatency = lowLatency).also { t ->
                val dev = telephonyDevice(true) ?: run { t.release(); error("no telephony output device") }
                if (!t.setPreferredDevice(dev)) { t.release(); error("setPreferredDevice refused") }
            }
            // Samsung's call-forwarding mode (CallForward): voice-communication audio goes to the far end. Android still
            // reports the earpiece as its route, so the telephony_tx route check below never applies to it.
            "callfwd" -> buildTrack(rate, AudioAttributes.USAGE_VOICE_COMMUNICATION, lowLatency = false)
            "policy_mix" -> {
                val dev = telephonyDevice(true) ?: error("no telephony output device")
                policy = registerUplinkPolicy(dev, rate)
                buildTrack(rate, AudioAttributes.USAGE_VOICE_COMMUNICATION_SIGNALLING)
            }
            else -> error("unknown inject method $method")
        }
        if (track.state != AudioTrack.STATE_INITIALIZED) {
            track.release(); policy?.let { unregisterPolicy(it) }; error("AudioTrack not initialized")
        }
        // Cap the playback buffer to ~40 ms (2 frames) to keep uplink latency low.
        // Cap the playback buffer (default ~40 ms, 2 frames) to keep uplink latency low; never below one frame.
        val cap = rate * bufferMs.coerceIn(20, 200) / 1000
        runCatching { track.bufferSizeInFrames = maxOf(cap, track.bufferSizeInFrames.coerceAtMost(cap)) }
        track.play()
        val p = policy
        // The track is routed once it plays: Telephony Tx asked for and anything else granted means the iPhone's voice
        // would play on this phone instead of going into the call. No route reported (issue #14) is not refused here:
        // the caller uses such a track only when no other method is routed to the call.
        val type = InjectChoice.awaitRoute(method, SystemClock::elapsedRealtime, Thread::sleep) {
            track.routedDevice?.type ?: -1
        }
        if (method == "telephony_tx" && type >= 0 && type != AudioDeviceInfo.TYPE_TELEPHONY) {
            val to = track.routedDevice?.takeIf { it.type == type }?.let { "${it.type}:${it.productName}" } ?: type.toString()
            runCatching { track.stop() }; track.release()
            throw MisroutedException("routed to $to, not to the call (Telephony Tx)${if (lowLatency) " (low-latency track)" else ""}")
        }
        return object : Inject {
            override val name = method
            @Volatile private var written = 0L
            override fun write(buf: ShortArray, n: Int) { val w = track.write(buf, 0, n, AudioTrack.WRITE_BLOCKING); if (w > 0) { written += w; writes++ } }
            override fun queuedFrames(): Int = (written - (track.playbackHeadPosition.toLong() and 0xffffffffL)).toInt()
            private val ts = android.media.AudioTimestamp()
            /** In the call-forwarding mode the timestamp runs slow (CallForward.trustsTimestamp): the play head counts there. */
            private val trustTs = CallForward.trustsTimestamp(method)
            @Synchronized override fun playedFrames(): Long = if (!trustTs) orElse(-1L) { track.playbackHeadPosition.toLong() and 0xffffffffL }
                else if (!orFalse { track.getTimestamp(ts) }) -1 else ts.framePosition + (System.nanoTime() - ts.nanoTime) * track.sampleRate / 1_000_000_000L
            @Volatile private var writes = 0
            @Volatile private var timed = false
            override fun pendingFrames(): Int {
                val p = playedFrames()
                if (p > 0) timed = true
                return when {
                    p > 0 -> (written - p).coerceIn(0L, written).toInt()
                    timed || writes > 50 -> maxOf(0, queuedFrames())
                    else -> -1
                }
            }
            override fun underruns(): Int = runCatching { track.underrunCount }.getOrDefault(-1)
            override fun routedTo(): String = orElse(null) { track.routedDevice }?.let { "${it.type}:${it.productName}" } ?: "none"
            override fun routedType(): Int = orElse(null) { track.routedDevice }?.type ?: -1
            override fun halt() { runCatching { track.pause(); track.flush() } }
            override fun bufferFrames() = orElse(-1) { track.bufferSizeInFrames }
            override fun latencyMs(): Int = try {
                AudioTrack::class.java.getMethod("getLatency").invoke(track) as Int
            } catch (t: Throwable) { -1 }
            override fun stop() {
                runCatching { track.stop() }
                runCatching { track.release() }
                p?.let { unregisterPolicy(it) }
            }
        }
    }

    private fun buildTrack(rate: Int, usage: Int, lowLatency: Boolean = true): AudioTrack {
        val min = AudioTrack.getMinBufferSize(rate, AudioFormat.CHANNEL_OUT_MONO, AudioFormat.ENCODING_PCM_16BIT)
        return AudioTrack.Builder()
            .setAudioAttributes(AudioAttributes.Builder().setUsage(usage)
                .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH).build())
            .setAudioFormat(outFormat(rate))
            .setBufferSizeInBytes(min)
            .setTransferMode(AudioTrack.MODE_STREAM)
            .setPerformanceMode(if (lowLatency) AudioTrack.PERFORMANCE_MODE_LOW_LATENCY else AudioTrack.PERFORMANCE_MODE_NONE)
            .build()
    }

    /** Whether a track routed to device [type] feeds the call's uplink ([testLine]: the VoIP test line's remote submix). */
    fun routedToCall(type: Int, testLine: Boolean): Boolean =
        type == AudioDeviceInfo.TYPE_TELEPHONY || (testLine && type == AudioDeviceInfo.TYPE_REMOTE_SUBMIX)

    /** Dynamic audio policy: route our signalling-usage track to Telephony Tx (needs MODIFY_AUDIO_ROUTING). */
    private fun registerUplinkPolicy(dev: AudioDeviceInfo, rate: Int): Any {
        val ruleB = Class.forName("android.media.audiopolicy.AudioMixingRule\$Builder")
        val ruleClass = Class.forName("android.media.audiopolicy.AudioMixingRule")
        val matchUsage = ruleClass.getField("RULE_MATCH_ATTRIBUTE_USAGE").getInt(null)
        val rb = ruleB.getConstructor().newInstance()
        ruleB.getMethod("addMixRule", Int::class.javaPrimitiveType, Any::class.java).invoke(rb, matchUsage,
            AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_VOICE_COMMUNICATION_SIGNALLING).build())
        val rule = ruleB.getMethod("build").invoke(rb)
        val mixClass = Class.forName("android.media.audiopolicy.AudioMix")
        val mixB = Class.forName("android.media.audiopolicy.AudioMix\$Builder")
        val mb = mixB.getConstructor(ruleClass).newInstance(rule)
        mixB.getMethod("setFormat", AudioFormat::class.java).invoke(mb, outFormat(rate))
        mixB.getMethod("setRouteFlags", Int::class.javaPrimitiveType).invoke(mb, mixClass.getField("ROUTE_FLAG_RENDER").getInt(null))
        mixB.getMethod("setDevice", AudioDeviceInfo::class.java).invoke(mb, dev)
        val mix = mixB.getMethod("build").invoke(mb)
        val polB = Class.forName("android.media.audiopolicy.AudioPolicy\$Builder")
        val pb = polB.getConstructor(android.content.Context::class.java).newInstance(ShellEnv.context)
        polB.getMethod("addMix", mixClass).invoke(pb, mix)
        val policy = polB.getMethod("build").invoke(pb)
        val res = AudioManager::class.java.getMethod("registerAudioPolicy", policy.javaClass).invoke(am, policy) as Int
        if (res != 0) error("registerAudioPolicy returned $res")
        return policy
    }

    private fun unregisterPolicy(policy: Any) {
        runCatching { AudioManager::class.java.getMethod("unregisterAudioPolicy", policy.javaClass).invoke(am, policy) }
    }

    // ---------------------------------------------------------------- probe & self-test

    fun probe(rate: Int = 16000): JSONObject {
        val o = JSONObject()
        o.put("sdk", Build.VERSION.SDK_INT).put("model", Build.MODEL).put("uid", android.os.Process.myUid())
        o.put("mode", am.mode).put("interceptable", isInterceptable()).put("silence", silence.name.lowercase())
            .put("callScreeningMode", screeningSupported())
        o.put("outputs", devices(AudioManager.GET_DEVICES_OUTPUTS)).put("inputs", devices(AudioManager.GET_DEVICES_INPUTS))
        val caps = JSONArray()
        for (m in captureMethods + "voice_uplink") {
            val r = JSONObject().put("method", m)
            try {
                val c = openCapture(m, rate)
                val buf = ShortArray(rate / 50)
                var total = 0; var energy = 0.0
                repeat(10) { val n = c.read(buf); if (n > 0) { total += n; energy += rms(buf, n) } }
                c.stop()
                r.put("ok", true).put("samples", total).put("rms", energy / 10)
            } catch (t: Throwable) {
                r.put("ok", false).put("error", describe(t))
            }
            caps.put(r)
        }
        o.put("capture", caps)
        val injs = JSONArray()
        for (m in injectMethods) {
            val r = JSONObject().put("method", m)
            try {
                val i = openInject(m, rate)
                val tone = tone(1000.0, rate, rate / 50)
                repeat(5) { i.write(tone) }
                r.put("ok", true).put("routed", i.routedTo())
                i.stop()
            } catch (t: Throwable) {
                r.put("ok", false).put("error", describe(t))
            }
            injs.put(r)
        }
        o.put("inject", injs)
        return o
    }

    /**
     * During a live call: play a 1 kHz tone with each inject method while capturing VOICE_UPLINK,
     * and look for the tone with a Goertzel filter. A hit means the far end hears us. [methods]: the inject methods to
     * try (default all); [captures]: also try every capture method.
     */
    fun selfTest(rate: Int = 16000, methods: List<String> = injectMethods, captures: Boolean = true): JSONObject {
        val res = JSONArray()
        var chosen: String? = null
        val frame = rate / 50
        for (m in methods) {
            val r = JSONObject().put("name", "inject:$m")
            var inj: Inject? = null
            var cap: Capture? = null
            try {
                cap = openCapture("voice_uplink", rate)
                val buf = ShortArray(frame)
                var base = 0.0
                repeat(10) { val n = cap.read(buf); if (n > 0) base += goertzel(buf, n, 1000.0, rate) }
                inj = openInject(m, rate)
                val tone = tone(1000.0, rate, frame, amp = 8000.0)
                var hit = 0.0
                // Each frame's tone level and when it was read: the first frame with the tone clearly in it, against
                // the first write, is the inject → uplink delay (± one frame).
                val level = DoubleArray(40); val readAt = LongArray(40)
                val t0 = System.nanoTime()
                repeat(40) {
                    inj.write(tone)
                    val n = cap.read(buf)
                    readAt[it] = System.nanoTime()
                    if (n > 0) level[it] = goertzel(buf, n, 1000.0, rate)
                    if (it >= 25 && n > 0) hit += level[it]
                }
                val ratio = (hit / 15) / (base / 10 + 1e-3)
                val ok = ratio > 20
                val delayMs = if (ok) onsetMs(level, readAt, t0, threshold = hit / 15 / 2) else null
                if (delayMs != null) r.put("delayMs", delayMs)
                val routedCall = inj.routedType() == AudioDeviceInfo.TYPE_TELEPHONY
                r.put("ok", ok).put("routedToCall", routedCall).put("note", "tone/base=%.1f routed=%s%s%s".format(ratio, inj.routedTo(),
                    if (routedCall) "" else " (NOT the call's uplink: the far end cannot hear this)", delayMs?.let { " delay≈$it ms" } ?: ""))
                // Never a track Android plays elsewhere: the phone's own mic may hear the tone from its speaker.
                if (ok && chosen == null && InjectChoice.route(inj.routedType(), testLine = false) != InjectChoice.Route.ELSEWHERE) chosen = m
            } catch (t: Throwable) {
                r.put("ok", false).put("note", describe(t))
            } finally {
                inj?.stop(); cap?.stop()
            }
            res.put(r)
        }
        // The tone test cannot tell here: VOICE_UPLINK reads the same unwired AFE proxy the injection plays to.
        if (methods.isEmpty() && uplinkUnwired) res.put(JSONObject().put("name", "inject").put("ok", false).put("note", UplinkRoutes.UNWIRED_WHY))
        for (m in if (captures) captureMethods else emptyList()) {
            val r = JSONObject().put("name", "capture:$m")
            try {
                val c = openCapture(m, rate)
                val buf = ShortArray(frame); var e = 0.0; var nz = 0; var got = 0
                repeat(25) { val n = c.read(buf); if (n > 0) { e += rms(buf, n); nz += nonZero(buf, n); got += n } }
                c.stop()
                r.put("ok", e / 25 > 1.0).put("note", "rms=%.1f%s".format(e / 25, when {
                    got == 0 -> ": delivered nothing"
                    nz == 0 -> ": only zeros (this phone gives this method no call audio)"
                    else -> ""
                }))
            } catch (t: Throwable) {
                r.put("ok", false).put("note", describe(t))
            }
            res.put(r)
        }
        return JSONObject().put("methods", res).apply { chosen?.let { put("chosen", it) } }
    }

    /**
     * The self-test's `inject:callfwd` row on Samsung phones. If a switch answers, the test runs with the
     * mode on, a 1 kHz tone played, the uplink listened to where the phone lets us (else the microphone input leaving the
     * room counts, as an unverified sign), the mode always off at the end.
     */
    fun callFwdSelfTest(rate: Int = 16000): JSONObject? {
        if (!Build.MANUFACTURER.equals("samsung", ignoreCase = true)) return null
        CallForward.unavailableSelfTestRow(callFwdRead(CallForward.Switch.FIRST), callFwdRead(CallForward.Switch.SECOND))
            ?.let { return it }
        val frame = rate / 50
        val buf = ShortArray(frame)
        var mic: AudioRecord? = null; var up: Capture? = null; var inj: Inject? = null
        var sw: CallForward.Switch? = null
        var played = false; var heard: Boolean? = null; var left = false
        fun micDb(): Double {
            val m = mic ?: return -99.0
            var sum = 0.0; var k = 0
            repeat(10) { val n = m.read(buf, 0, frame); if (n > 0) { sum += CallForward.rmsDb(buf, n); k++ } }
            return if (k == 0) -99.0 else sum / k
        }
        try {
            mic = runCatching { callFwdRecord(rate).also { it.startRecording() } }.getOrNull()
            val room = micDb()
            sw = callFwdOn("selftest") ?: return CallForward.selfTestRow(null, played = false, uplinkHeard = null, micLeftRoom = false)
            val i = openInject("callfwd", rate).also { inj = it }
            up = runCatching { openCapture("voice_uplink", rate) }.getOrNull()
            val tone = tone(1000.0, rate, frame, amp = 8000.0)
            var base = 0.0; var hit = 0.0
            up?.let { u -> repeat(10) { val n = u.read(buf); if (n > 0) base += goertzel(buf, n, 1000.0, rate) } }
            val before = i.playedFrames()
            repeat(40) { k -> i.write(tone); up?.let { u -> val n = u.read(buf); if (k >= 25 && n > 0) hit += goertzel(buf, n, 1000.0, rate) } }
            val after = i.playedFrames()
            played = after < 0 || after > before   // no timestamp: the writes went through, which is all we can know
            if (up != null && (hit > 0 || base > 0)) heard = (hit / 15) / (base / 10 + 1e-3) > 20
            val call = micDb()
            left = room > -99 && call < room - 10
        } catch (t: Throwable) {
            return CallForward.selfTestRow(sw, played = false, uplinkHeard = null, micLeftRoom = false)
                .put("note", "${sw?.label ?: "no"} switch; ${describe(t)}")
        } finally {
            inj?.stop(); up?.stop()
            runCatching { mic?.stop() }; runCatching { mic?.release() }
            if (sw != null) callFwdOff()
        }
        return CallForward.selfTestRow(sw, played, heard, left)
    }

    /** Milliseconds from [t0] to the read of the first frame whose level reaches [threshold] (null when none does). */
    fun onsetMs(level: DoubleArray, readAt: LongArray, t0: Long, threshold: Double): Long? {
        if (threshold <= 0) return null
        val i = level.indexOfFirst { it >= threshold }
        return if (i < 0) null else (readAt[i] - t0) / 1_000_000
    }

    private fun devices(flag: Int) = JSONArray().apply {
        for (d in am.getDevices(flag)) put(JSONObject().put("id", d.id).put("type", d.type).put("name", d.productName.toString())
            .put("address", if (Build.VERSION.SDK_INT >= 28) d.address else ""))
    }

    fun describe(t: Throwable): String {
        val root = generateSequence(t) { it.cause }.last()
        // Without a message (a NullPointerException on a Honor 200, issue #37: every self-test row said only
        // "NullPointerException: null") the place it came from is the only clue: its first two frames.
        val at = if (root.message.isNullOrBlank()) root.stackTrace.take(2).joinToString(" < ", " at ") {
            "${it.className.substringAfterLast('.')}.${it.methodName}:${it.lineNumber}" }.takeIf { root.stackTrace.isNotEmpty() } ?: "" else ""
        return "${root.javaClass.simpleName}: ${root.message}$at"
    }

    fun rms(b: ShortArray, n: Int): Double {
        var s = 0.0
        for (i in 0 until n) s += b[i].toDouble() * b[i]
        return sqrt(s / maxOf(1, n))
    }

    fun tone(freq: Double, rate: Int, n: Int, amp: Double = 6000.0, phase0: Int = 0) =
        ShortArray(n) { (amp * sin(2 * PI * freq * (it + phase0) / rate)).toInt().toShort() }

    fun goertzel(b: ShortArray, n: Int, freq: Double, rate: Int): Double {
        val k = 2 * cos(2 * PI * freq / rate)
        var s1 = 0.0; var s2 = 0.0
        for (i in 0 until n) { val s0 = b[i] + k * s1 - s2; s2 = s1; s1 = s0 }
        return sqrt(maxOf(0.0, s1 * s1 + s2 * s2 - k * s1 * s2)) / n
    }

    /** Samsung phones have vendor parameters that mute their own earpiece and microphone during a call. */
    val hasSamsungCallMute: Boolean get() = Build.MANUFACTURER.equals("samsung", ignoreCase = true)

    /**
     * How this phone's own earpiece and microphone are silenced while a call is bridged (the downlink is still
     * captured, the injected uplink still goes out). Chosen per vendor from their audio HAL sources:
     * - Samsung: its vendor parameters (the ones its Text Call feature sets: it replaces the microphone with synthesized
     *   speech injected into the uplink), rx/tx control mode 1 = muted. Both keys verified on the reference phone
     *   (Exynos): with the tx key alone the far end heard the iPhone on real calls (2026-11-24), so where this phone's
     *   VOICE_UPLINK cannot show the injected voice the tx key is still trusted ([blindSafe]). On Samsung's Qualcomm
     *   models (A71, A73, Fold) the keys are NEVER written (1.2.4): on a Galaxy A73 (Android 16, issue #13) the Text
     *   Call keys left the voice PCM device held ("voice_start_usecase: cannot open device pcmC0D15c: Device or
     *   resource busy" at every later call start), so calls on the phone itself had no audio until a reboot. Nor is the
     *   voice-call stream muted there (1.2.8): One UI 8 ignores that mute (the A73's earpiece kept playing at the
     *   user's level, issue #13), and a muted stream reads index 0, so the Android phone app's check that holds the call
     *   volume at its lowest step during a bridged call never saw the volume go back up when the call got its audio
     *   mode. Since 1.3.7 the earpiece is silenced with the Qualcomm HAL's own Rx device mute ([rxDeviceMute]:
     *   `device_mute=true;direction=rx`, hardware/qcom/audio voice.c voice_set_device_mute, the "Voice Rx Device Mute"
     *   control in the A73's mixer_paths.xml), which Samsung's HAL passes through: on a friend's Galaxy A73 (One UI 8,
     *   2026-12-07) the earpiece went silent at once in a real bridged call and came back with `false`, while the
     *   downlink capture kept the far end (2740 frames, nothing concealed) and the injected uplink was unchanged. It mutes
     *   the Rx device after the voice stream, where the call capture taps it. The volume hold stays as a second layer;
     *   the microphone is muted through Telecom (LocalMutes.autoTelecom).
     * - Qualcomm: the voice-call stream is NOT muted (issue #37): in a call Android's audio policy caps every other
     *   stream by the voice-call volume (AudioPolicyManager::computeVolume, "in-call: always cap volume by voice
     *   volume"), and a muted stream sets that volume to 0 on every device, Telephony Tx included, so each injection
     *   went out at zero: the interception track is the voice-call stream itself, `policy_mix` (signalling, the DTMF
     *   group) and `telephony_tx` (media) are capped by it. A Honor 200 (SM7550, MagicOS 10) heard `policy_mix` in its
     *   self-test outside a bridged call, and the far end heard nothing of the iPhone in bridged calls with the stream
     *   muted. The earpiece is quieted by the app's lowest-step volume hold instead, which sets the earpiece's own
     *   volume only. Its HAL has no microphone key; Android's mic mute (Telecom) mutes the whole Tx path unless the
     *   injection is the in-call music use case (hardware/qcom/audio voice.c, voice_set_mic_mute), which the
     *   interception track is not.
     * - MediaTek: Set_SpeechCall_DL_Mute / Set_SpeechCall_UL_Mute (the UL key mutes the microphone source only). The
     *   Android mic mute must NOT be used: there it mutes the whole uplink, injected audio included.
     * - Others (Google Tensor, unknown): as Qualcomm, the volume hold and no stream mute (the same audio policy); for the
     *   mic only Android's mic mute.
     * [vendorMicKeys]: the vendor has its own microphone key, which mutes the microphone at its source (used
     * automatically, never Android's mic mute); [voiceStream]: the earpiece is silenced by muting the voice-call stream
     * (the HAL's Rx device mute); [blindSafe]: the mic key is known to keep the injected uplink, so it stays on where the
     * uplink cannot be checked; [telecomMuteKillsUplink]: Android's mic mute silences the injected uplink too (by the
     * vendor's HAL source), so it is never used there, whatever an uplink check says: on a Qualcomm phone (Redmi Note 8,
     * trinket, 2026-11-25) VOICE_UPLINK still heard the iPhone with the mute on while the far end heard nothing.
     */
    enum class Silence(val vendorMicKeys: Boolean, val voiceStream: Boolean, val blindSafe: Boolean, val telecomMuteKillsUplink: Boolean) {
        SAMSUNG(true, false, true, false), SAMSUNG_QUALCOMM(false, false, false, true), QUALCOMM(false, false, false, true),
        MEDIATEK(true, false, false, true), UNISOC(true, false, false, true), OTHER(false, false, false, false)
    }

    /** A rooted Qualcomm phone that switches its microphones off in the codec ([CodecMic]; decided at helper start). */
    val codecMic: Boolean get() = CodecMic.ready

    /** Decides [codecMic] (a few seconds at most: asks `su` once, only where the codec controls exist). */
    fun probeCodecMic() {
        CodecMic.probe(silence, mixerPaths = { readMixerPaths() })
        ShellEnv.log("codec: mic ${if (CodecMic.ready) "ready" else "off"}, earpiece ${if (CodecMic.earpieceReady) "ready" else "off"} (${CodecMic.note})")
    }

    /** Overridable for tests on one phone (`TETHER_SILENCE=qualcomm|mediatek|other|samsung` in the helper's environment). */
    val silence: Silence by lazy { System.getenv("TETHER_SILENCE")?.let { e -> Silence.entries.firstOrNull { it.name.equals(e, true) } } ?: pickSilence(Build.MANUFACTURER, socManufacturer(), prop("ro.board.platform"), prop("ro.hardware")) }

    fun pickSilence(manufacturer: String?, soc: String?, platform: String?, hardware: String?): Silence {
        val s = (soc ?: "").lowercase(); val p = (platform ?: "").lowercase(); val h = (hardware ?: "").lowercase()
        val qualcomm = s == "qti" || s.contains("qualcomm") || h == "qcom" ||
            Regex("^(msm|sdm|sm|apq|qcs|lahaina|kona|taro|kalama|pineapple|sun|lito|bengal|holi|trinket|atoll|parrot|crow|blair)").containsMatchIn(p)
        if (manufacturer.equals("samsung", ignoreCase = true)) return if (qualcomm) Silence.SAMSUNG_QUALCOMM else Silence.SAMSUNG
        return when {
            s.contains("mediatek") || p.startsWith("mt") || h.startsWith("mt") -> Silence.MEDIATEK
            s.contains("spreadtrum") || s.contains("unisoc") || p.startsWith("ums") || p.startsWith("sc") || h.startsWith("ums") || h.startsWith("sp") -> Silence.UNISOC
            qualcomm -> Silence.QUALCOMM
            else -> Silence.OTHER
        }
    }

    private fun socManufacturer(): String? = if (Build.VERSION.SDK_INT >= 31) Build.SOC_MANUFACTURER else null

    private fun prop(name: String): String? = try {
        Class.forName("android.os.SystemProperties").getMethod("get", String::class.java).invoke(null, name) as String
    } catch (t: Throwable) { null }

    /** Whether the voice-call stream is muted by us (restored at stop and whenever the helper starts). */
    @Volatile private var streamMuted = false

    private fun muteVoiceStream(on: Boolean) {
        // Muting STREAM_VOICE_CALL needs MODIFY_PHONE_STATE (the shell has it); an app can only lower it to index 1.
        am.adjustStreamVolume(AudioManager.STREAM_VOICE_CALL, if (on) AudioManager.ADJUST_MUTE else AudioManager.ADJUST_UNMUTE, 0)
        streamMuted = on
    }

    /**
     * The voice-call stream as AudioService has it now (INFO `voiceVolume`, Diag): index, its minimum and maximum, and
     * whether it is muted. Issue #13: on Samsung's Qualcomm phones (One UI 8) the stream reads muted while the earpiece
     * still plays; the index says whether the app's lowering to the minimum held.
     */
    fun voiceVolume(): JSONObject = runCatching {
        val s = AudioManager.STREAM_VOICE_CALL
        JSONObject().put("index", am.getStreamVolume(s)).put("min", if (Build.VERSION.SDK_INT >= 28) am.getStreamMinVolume(s) else 0)
            .put("max", am.getStreamMaxVolume(s)).put("muted", am.isStreamMute(s))
    }.getOrElse { JSONObject().put("error", describe(it)) }

    /** Result of [localCallAudio]: what was done, and whether every key was accepted. */
    data class Local(val note: String, val ok: Boolean)

    /**
     * Mutes / restores the phone's own earpiece ([muted]) and, with [mic], its microphone through the vendor's own key
     * (see [Silence]; where the vendor has none, the app mutes it through Telecom). [mic] is ignored without [muted].
     */
    fun localCallAudio(muted: Boolean, mic: Boolean, errors: org.json.JSONArray): Local {
        val v = if (muted) "1" else "0"
        val m = if (muted && mic) "1" else "0"
        val mode = silence
        return try {
            when (mode) {
                Silence.SAMSUNG -> {
                    VendorKeys.written(muted)
                    localKeys(mode, muted, mic).forEach { am.setParameters(it) }
                    if (!muted) VendorKeys.cleared()
                    Local("samsung rx=$v tx=$m", true)
                }
                Silence.MEDIATEK -> {
                    VendorKeys.written(muted)
                    localKeys(mode, muted, mic).forEach { am.setParameters(it) }
                    if (!muted) VendorKeys.cleared()
                    Local("mediatek dl=$v ul=$m", true)
                }
                Silence.UNISOC -> {
                    VendorKeys.written(muted)
                    localKeys(mode, muted, mic).forEach { am.setParameters(it) }
                    if (!muted) VendorKeys.cleared()
                    Local("unisoc ul=${if (muted && mic) "on" else "off"} (voice stream kept for intercept)", true)
                }
                Silence.SAMSUNG_QUALCOMM -> {
                    // Not Samsung's call keys (#13): the Qualcomm HAL's Rx device mute, and no stream mute (see Silence).
                    if (streamMuted || am.isStreamMute(AudioManager.STREAM_VOICE_CALL)) muteVoiceStream(false)
                    localKeys(mode, muted, mic).forEach { am.setParameters(it) }
                    Local(if (muted) "earpiece: Rx device mute on, call volume held at its lowest step" else "earpiece: Rx device mute off", true)
                }
                Silence.QUALCOMM, Silence.OTHER -> {
                    if (!muted) CodecMic.release()   // the codec's mics and earpiece back with the call's end
                    // Never muted (see Silence: on Samsung One UI ignores it, elsewhere it silenced the injected voice
                    // too); undo a mute left by an older version or a crashed helper (nobody else mutes this stream).
                    if (streamMuted || am.isStreamMute(AudioManager.STREAM_VOICE_CALL)) muteVoiceStream(false)
                    // A rooted Qualcomm phone: the earpiece off in the codec (CodecMic), the downlink still captured.
                    val ear = muted && CodecMic.earpiece(true)
                    Local(when {
                        ear -> "codec earpiece=off mic=0 (root)"
                        muted -> "voice stream not muted: call volume held at its lowest step"
                        else -> "voice stream restored"
                    }, true)
                }
            }
        } catch (t: Throwable) {
            errors.put("local mute ${describe(t)}"); Local("failed", false)
        }
    }

    /**
     * The earpiece note ("samsung rx=1 tx=0, …") with the microphone key's new value from [vendorMicMute]'s note
     * ("samsung tx=1"): one line says both.
     */
    fun mergeLocal(local: String, mic: String): String {
        val kv = mic.substringAfterLast(' ')
        val key = kv.substringBefore('=') + "="
        return if (local.contains(key)) local.replace(Regex(Regex.escape(key) + "\\d"), kv) else mic
    }

    /** Only the vendor's microphone key, for a running call (the uplink check undoing it, the user's setting changing). */
    fun vendorMicMute(on: Boolean, errors: org.json.JSONArray): String? {
        val m = if (on) "1" else "0"
        return try {
            val key = micKey(silence, on) ?: return if (codecMic) {
                if (CodecMic.set(on)) "codec mic=$m" else { errors.put("codec mic mute did not start"); null }
            } else null
            if (on) VendorKeys.written(true)
            am.setParameters(key)
            when (silence) {
                Silence.MEDIATEK -> "mediatek ul=$m"
                Silence.UNISOC -> "unisoc ul=${if (on) "on" else "off"}"
                else -> "samsung tx=$m"
            }
        } catch (t: Throwable) {
            errors.put("mic mute ${describe(t)}"); null
        }
    }

    /**
     * The vendor call keys [localCallAudio] writes for [silence], in order: the earpiece ([muted]) and the microphone
     * ([mic], only with [muted]). On Samsung's Qualcomm phones only the Qualcomm HAL's Rx device mute ([rxDeviceMute]),
     * never Samsung's keys (on a Galaxy A73 they left the voice PCM busy, issue #13); none on Qualcomm and the others.
     */
    fun localKeys(silence: Silence, muted: Boolean, mic: Boolean): List<String> {
        val v = if (muted) "1" else "0"
        val m = if (muted && mic) "1" else "0"
        return when (silence) {
            Silence.SAMSUNG -> listOf("l_voice_rx_control_mode=$v", "l_voice_tx_control_mode=$m")
            Silence.MEDIATEK -> listOf("Set_SpeechCall_DL_Mute=$v", "Set_SpeechCall_UL_Mute=$m")
            Silence.UNISOC -> listOf(
                "voice_dl_mute_switch=off",
                "voice_ul_mute_switch=${if (muted && mic) "on" else "off"}"
            )
            Silence.SAMSUNG_QUALCOMM -> listOf(rxDeviceMute(muted))
            Silence.QUALCOMM, Silence.OTHER -> emptyList()
        }
    }

    /**
     * The Qualcomm audio HAL's mute of the call's Rx device (the earpiece) only: the voice stream, the call capture and
     * the injected uplink are untouched. Used on Samsung's Qualcomm phones ([Silence]); writing it outside a call is
     * harmless (the A73's HAL takes it and returns 0), so a starting helper always writes it back ([restoreLocalCallAudio]).
     */
    fun rxDeviceMute(on: Boolean): String = "device_mute=$on;direction=rx"

    /** The microphone key alone ([vendorMicMute]): only Samsung (Exynos) and MediaTek have one; null elsewhere. */
    fun micKey(silence: Silence, on: Boolean): String? {
        val m = if (on) "1" else "0"
        return when (silence) {
            Silence.SAMSUNG -> "l_voice_tx_control_mode=$m"
            Silence.MEDIATEK -> "Set_SpeechCall_UL_Mute=$m"
            Silence.UNISOC -> "voice_ul_mute_switch=${if (on) "on" else "off"}"
            else -> null
        }
    }

    /**
     * The keys a starting helper writes back when the marker says a helper set them ([restoreLocalCallAudio]): MediaTek's,
     * else Samsung's (also on a phone where a 1.2.x helper set them).
     */
    fun restoreKeys(silence: Silence): List<String> = when (silence) {
        Silence.MEDIATEK -> listOf("Set_SpeechCall_DL_Mute=0", "Set_SpeechCall_UL_Mute=0")
        Silence.UNISOC -> listOf("voice_dl_mute_switch=off", "voice_ul_mute_switch=off")
        else -> listOf("l_voice_rx_control_mode=0", "l_voice_tx_control_mode=0")
    }

    // ---------------------------------------------------------------- audio modes (MicPath)

    fun audioMode(): Int = runCatching { am.mode }.getOrDefault(-1)

    /** Whether the audio policy declares MODE_CALL_SCREENING (else AudioService ignores a request for it). */
    fun screeningSupported(): Boolean = Build.VERSION.SDK_INT >= 30 && runCatching { am.isCallScreeningModeSupported }.getOrDefault(false)

    /**
     * Asks for audio mode [mode] as this process (the shell's MODIFY_PHONE_STATE makes the request privileged: the most
     * recent one owns the mode) and waits up to [waitMs] for it; true when the phone is in it. [MicPath.Mode.NORMAL]
     * withdraws our request, so the mode returns to Telecom's (and to it anyway when this process dies).
     */
    fun requestMode(mode: Int, waitMs: Long = 300): Boolean {
        try { am.mode = mode } catch (t: Throwable) { ShellEnv.log("setMode($mode): ${describe(t)}"); return false }
        if (mode == MicPath.Mode.NORMAL) return true
        val end = System.currentTimeMillis() + waitMs
        while (true) {
            if (audioMode() == mode) return true
            if (System.currentTimeMillis() > end) return false
            Thread.sleep(10)
        }
    }

    /** Samples in b[0 until n] that are not zero. */
    fun nonZero(b: ShortArray, n: Int): Int { var c = 0; for (i in 0 until n) if (b[i].toInt() != 0) c++; return c }

    /**
     * Self-test of the redirect modes for the call in its own mode now: for each, the uplink's level with nothing
     * injected (the phone's mic hearing the room), the injected tone and the downlink, first in the call's mode, then
     * in the redirect mode; restored afterwards. The verdicts ([MicPath.selftestVerdict]) are remembered by the app.
     */
    fun redirectSelfTest(rate: Int = 16000): JSONObject {
        val rows = JSONArray()
        val verdicts = JSONObject()
        val callMode = audioMode()
        val samsung = Build.MANUFACTURER.equals("samsung", ignoreCase = true)
        val ladder = if (Build.VERSION.SDK_INT >= FULL_SDK_AUDIO && !samsung) MicPath.Redirect.ladder(callMode, screeningSupported()) else emptyList()
        if (ladder.isEmpty()) rows.put(JSONObject().put("name", "mic:redirect").put("ok", false).put("note", when {
            samsung -> "not tried on Samsung phones (redirect modes silenced the call's audio on the ones tested, issue #13)"
            Build.VERSION.SDK_INT < FULL_SDK_AUDIO -> "needs Android 13"
            else -> "not in a call's audio mode (${MicPath.Mode.name(callMode)})"
        }))
        for (r in ladder) {
            val row = JSONObject().put("name", "mic:${r.wire}")
            var up: Capture? = null; var down: Capture? = null; var inj: Inject? = null
            try {
                up = openCapture("voice_uplink", rate)
                down = runCatching { openCapture("intercept", rate) }.getOrNull()
                inj = openInject("intercept", rate)
                val m0 = measure(up, down, inj, rate)
                val accepted = requestMode(r.audioMode)
                Thread.sleep(300)   // the policy re-routes the call
                up.drain(rate); down?.drain(rate)
                val m1 = if (accepted) measure(up, down, inj, rate) else m0
                val (v, why) = MicPath.selftestVerdict(accepted, m0.downAlive, m1.downAlive, m0.tone, m1.tone, m0.floor, m1.floor)
                verdicts.put(r.wire, v.wire)
                row.put("ok", v.usable).put("verdict", v.wire).put("note", "%s: %s; mic floor %.0f → %.0f rms, tone %.1f → %.1f, downlink %s → %s".format(
                    v.wire, why, m0.floor, m1.floor, m0.toneRatio, m1.toneRatio, if (m0.downAlive) "audio" else "silent", if (m1.downAlive) "audio" else "silent"))
            } catch (t: Throwable) {
                row.put("ok", false).put("note", describe(t))
            } finally {
                requestMode(MicPath.Mode.NORMAL)
                inj?.stop(); down?.stop(); up?.stop()
                Thread.sleep(200)
            }
            rows.put(row)
        }
        return JSONObject().put("methods", rows).put("redirect", verdicts).put("callMode", MicPath.Mode.name(callMode))
    }

    private class Measured(val floor: Double, val toneRatio: Double, val downAlive: Boolean) { val tone get() = toneRatio > 20 }

    /** 0.5 s with nothing injected (uplink floor, downlink), then 0.6 s of a 1 kHz tone (its share in the uplink). */
    private fun measure(up: Capture, down: Capture?, inj: Inject, rate: Int): Measured {
        val frame = rate / 50
        val b = ShortArray(frame); val d = ShortArray(frame)
        var floor = 0.0; var base = 0.0; var nz = 0
        repeat(25) {
            val n = up.read(b); if (n > 0) { floor += rms(b, n); base += goertzel(b, n, 1000.0, rate) }
            down?.let { c -> val k = c.read(d); if (k > 0) nz += nonZero(d, k) }
        }
        val tone = tone(1000.0, rate, frame, amp = 8000.0)
        var hit = 0.0
        repeat(30) { inj.write(tone); val n = up.read(b); if (it >= 15 && n > 0) hit += goertzel(b, n, 1000.0, rate) }
        return Measured(floor / 25, (hit / 15) / (base / 25 + 1e-3), nz >= RedirectGuard.ALIVE_SAMPLES * 2)
    }

    /**
     * A helper that died mid-call would leave the phone silent for its next own call: start clean. Vendor keys are
     * written back only when this helper (or one before it) wrote them ([VendorKeys]): writing a vendor's call keys
     * outside a call is not harmless on every phone (issue #13). A muted voice-call stream is always restored.
     */
    fun restoreLocalCallAudio() {
        // A call-forwarding mode left on (helper crash, restart) silences every later call on this phone.
        runCatching { callFwdOffLeftover() }
        CodecMic.restore()
        if (VendorKeys.pending()) {
            runCatching { restoreKeys(silence).forEach { am.setParameters(it) } }
            VendorKeys.cleared()
        }
        runCatching { if (am.isStreamMute(AudioManager.STREAM_VOICE_CALL)) { streamMuted = true; muteVoiceStream(false) } }
        // A helper that died in a bridged call would leave the earpiece muted for the phone's own calls.
        if (silence == Silence.SAMSUNG_QUALCOMM) runCatching { am.setParameters(rxDeviceMute(false)) }
    }

    /**
     * Whether vendor call keys may still be set by a helper (a marker file the shell user can write): set before a key
     * is written, removed once it is back at 0. Only then does a starting helper write the keys back.
     */
    object VendorKeys {
        private val marker = java.io.File("/data/local/tmp/tether-vendor-keys")
        fun written(muted: Boolean) { if (muted) runCatching { marker.writeText(silence.name) } }
        fun cleared() { runCatching { marker.delete() } }
        fun pending(): Boolean = runCatching { marker.exists() }.getOrDefault(false)
    }
}
