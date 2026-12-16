import AVFoundation
import Foundation
@_spi(TetherApp) import TetherCore

/// 20 ms mono voice codec.
protocol VoiceCoder: AnyObject {
    var id: AudioFrame.Codec { get }
    var rate: Double { get }
    func encode(_ pcm: [Int16]) -> Data?
    func decode(_ data: Data) -> [Int16]
    /// The codec's own concealment for one lost 20 ms frame (nil: none).
    func conceal() -> [Int16]?
}

extension VoiceCoder { func conceal() -> [Int16]? { nil } }

final class PcmuCoder: VoiceCoder {
    let id = AudioFrame.Codec.pcmu
    /// 8 kHz as G.711 is meant; 16 kHz when the Android phone sends µ-law at its helper's rate (DownlinkRate).
    let rate: Double
    init(rate: Double = 8000) { self.rate = rate }
    func encode(_ pcm: [Int16]) -> Data? { G711.encode(pcm) }
    func decode(_ data: Data) -> [Int16] { G711.decode(data) }
}

/// Opus through AudioToolbox (raw RFC 6716 packets, interoperable with Android's MediaCodec Opus).
final class OpusCoder: VoiceCoder {
    let id = AudioFrame.Codec.opus
    let rate: Double
    private let pcmFormat: AVAudioFormat
    private let opusFormat: AVAudioFormat
    private let encoder: AVAudioConverter
    private let decoder: AVAudioConverter
    /// libopus decoder when available: the same packets, plus packet-loss concealment that continues the voice
    /// (AudioToolbox has none). AudioToolbox decodes only if libopus cannot start.
    private let lib: LibOpusDecoder?

    init?(rate: Double = 16000, bitrate: Int = 32000) {
        self.rate = rate
        guard let pcm = AVAudioFormat(commonFormat: .pcmFormatInt16, sampleRate: rate, channels: 1, interleaved: true) else { return nil }
        var asbd = AudioStreamBasicDescription(mSampleRate: rate, mFormatID: kAudioFormatOpus, mFormatFlags: 0, mBytesPerPacket: 0,
                                               mFramesPerPacket: UInt32(rate / 50), mBytesPerFrame: 0, mChannelsPerFrame: 1,
                                               mBitsPerChannel: 0, mReserved: 0)
        guard let opus = AVAudioFormat(streamDescription: &asbd),
              let enc = AVAudioConverter(from: pcm, to: opus),
              let dec = AVAudioConverter(from: opus, to: pcm) else { return nil }
        enc.bitRate = bitrate
        pcmFormat = pcm; opusFormat = opus; encoder = enc; decoder = dec
        lib = LibOpusDecoder(rate: Int(rate))
    }

    func encode(_ pcm: [Int16]) -> Data? {
        guard !pcm.isEmpty, let buf = AVAudioPCMBuffer(pcmFormat: pcmFormat, frameCapacity: AVAudioFrameCount(pcm.count)) else { return nil }
        buf.frameLength = AVAudioFrameCount(pcm.count)
        pcm.withUnsafeBufferPointer { buf.int16ChannelData![0].update(from: $0.baseAddress!, count: pcm.count) }
        let out = AVAudioCompressedBuffer(format: opusFormat, packetCapacity: 2, maximumPacketSize: 1500)
        var fed = false
        var err: NSError?
        _ = encoder.convert(to: out, error: &err) { _, status in
            if fed { status.pointee = .noDataNow; return nil }
            fed = true
            status.pointee = .haveData
            return buf
        }
        guard out.packetCount > 0, let desc = out.packetDescriptions?[0] else { return nil }
        return Data(bytes: out.data.advanced(by: Int(desc.mStartOffset)), count: Int(desc.mDataByteSize))
    }

    func decode(_ data: Data) -> [Int16] {
        guard !data.isEmpty else { return [] }
        if let lib { return lib.decode(data) }
        let cb = AVAudioCompressedBuffer(format: opusFormat, packetCapacity: 1, maximumPacketSize: max(1, data.count))
        data.withUnsafeBytes { cb.data.copyMemory(from: $0.baseAddress!, byteCount: data.count) }
        cb.packetDescriptions?[0] = AudioStreamPacketDescription(mStartOffset: 0, mVariableFramesInPacket: 0,
                                                                 mDataByteSize: UInt32(data.count))
        cb.packetCount = 1
        cb.byteLength = UInt32(data.count)
        guard let out = AVAudioPCMBuffer(pcmFormat: pcmFormat, frameCapacity: AVAudioFrameCount(rate / 50 * 3)) else { return [] }
        var fed = false
        var err: NSError?
        _ = decoder.convert(to: out, error: &err) { _, status in
            if fed { status.pointee = .noDataNow; return nil }
            fed = true
            status.pointee = .haveData
            return cb
        }
        return Array(UnsafeBufferPointer(start: out.int16ChannelData![0], count: Int(out.frameLength)))
    }
}

extension OpusCoder {
    func conceal() -> [Int16]? { lib.map { $0.conceal(samples: Int(rate / 50)) }.flatMap { $0.isEmpty ? nil : $0 } }
}

/// Two-way call audio. The engine starts when CallKit activates the audio session:
/// mic → voice processing (echo cancellation) → sink node → codec → link, and
/// link → codec → playout buffer → source node → speaker. On an outgoing call a local ringback tone plays once the
/// Android phone says the far end rings, until the far end is heard (RingbackGate).
final class CallAudio: @unchecked Sendable {
    static let supportedCodecs: [String] = OpusCoder() != nil ? ["opus", "pcmu"] : ["pcmu"]
    private static weak var current: CallAudio?

    private unowned let model: AppModel
    private let link: TetherLink
    private let q = DispatchQueue(label: "tether.audio", qos: .userInteractive)
    private var engine = AVAudioEngine()
    private var source: AVAudioSourceNode?
    private var sink: AVAudioSinkNode?
    private var coder: VoiceCoder?
    private var remote: AudioStart?
    private var sessionActive = false
    private var running = false
    private var playout = PlayoutBuffer(rate: 16000)
    private var playRate = 16000.0
    private var captureConverter: AVAudioConverter?
    private var captureRing = SampleRing(capacity: 48000)
    private var captureMono: AVAudioFormat?
    private var pump: DispatchSourceTimer?
    private var routeObserver: NSObjectProtocol?
    private var sessionRouteObserver: NSObjectProtocol?
    /// The I/O formats the running engine was built with (a hands-free route changes them).
    private var builtFormat: EngineFormat?
    private var rebuildRetries = 0
    private var captureFormat: AVAudioFormat?
    private var captureAcc: [Int16] = []
    private var seq: UInt16 = 0
    private var lastSeq: UInt16?
    /// Flags shared with the real-time render thread: an unfair lock held for a few instructions (no NSLock there).
    /// Its lock word lives in its own allocation (TetherCore's UnfairLock): an `os_unfair_lock` stored property passed
    /// as `&property` from several threads may be copied or moved by Swift, and then it no longer excludes anything.
    private let flagsLock = UnfairLock()
    private func flags<T>(_ body: () -> T) -> T { flagsLock.withLock(body) }
    private var _muted = false
    /// When the local ringback plays (TetherCore's RingbackGate: from `alerting`, or the fallback; never again for a
    /// call once its far end was heard).
    private var ringGate = RingbackGate()
    /// The busy / failure tone of a call that just ended (CallEndTone), played instead of the far end's audio.
    private var _endTone: CallEndTone?
    private var endToneGen: CallEndToneGenerator?
    private var ringPhase = 0.0
    private var ringClock = 0
    /// Render thread only: the ringback sounded in the last buffer (a new start begins with the tone, not a pause).
    private var ringSounding = false

    // Measurements (logged at stop, shown in the Link tab).
    private(set) var stats = Stats()
    struct Stats { var ioBufferMs = 0.0; var inputLatencyMs = 0.0; var outputLatencyMs = 0.0; var playoutMs = 0.0
        var underruns = 0; var trimmedMs = 0.0; var lost = 0
        /// Mean playout delay the listener had (the buffer's level), and quiet audio added to reach the target.
        var delayMs = 0.0; var addedMs = 0.0
        /// Frame arrival spacing over the link: mean |gap − 20 ms| and the worst gap seen (BLE jitter).
        var jitterMs = 0.0; var worstGapMs = 0.0; var frames = 0
        /// Of `frames`, those that held the far end's voice (SpeechLevel): a "no sound" report shows whether speech came.
        var speechFrames = 0 }
    private var lastArrival: UInt64 = 0
    private var lastUiPublish: UInt64 = 0
    private var jitterSum = 0.0
    /// Debug (-TetherEcho): send every received frame straight back with the same sequence number instead of
    /// the microphone, so the Android phone can time the whole link round trip (its encode → BLE → our decode/encode → BLE → its decode).
    static let echoTest = ProcessInfo.processInfo.arguments.contains("-TetherEcho")
    /// Debug (-TetherAudioTrace): every 2 s of a call, one console line with the playout's level, target and arrival spread.
    static let trace = ProcessInfo.processInfo.arguments.contains("-TetherAudioTrace")
    private var pumps = 0
    /// The unit tests' host (the same check as AppModel.runningTests, readable off the main actor).
    private static let underTests = ProcessInfo.processInfo.environment["XCTestConfigurationFilePath"] != nil

    init(model: AppModel, link: TetherLink) {
        self.model = model
        self.link = link
        CallAudio.current = self
        // For the app's lifetime (both can come at any point of a call).
        let s = AVAudioSession.sharedInstance()
        NotificationCenter.default.addObserver(forName: AVAudioSession.interruptionNotification, object: s, queue: nil) { [weak self] n in
            let type = (n.userInfo?[AVAudioSessionInterruptionTypeKey] as? UInt).flatMap(AVAudioSession.InterruptionType.init(rawValue:))
            guard let self, let type else { return }
            self.q.async { self.interrupted(began: type == .began) }
        }
        NotificationCenter.default.addObserver(forName: AVAudioSession.mediaServicesWereResetNotification, object: s, queue: nil) { [weak self] _ in
            guard let self else { return }
            self.q.async { self.mediaServicesReset() }
        }
    }

    var muted: Bool {
        get { flags { _muted } }
        set { flags { _muted = newValue } }
    }

    /// An outgoing call is followed for its ringback (it plays now, or will once the far end rings or the fallback
    /// starts); false once the call connected, its far end was heard, or it ended.
    var ringback: Bool { flags { ringGate.armed } }
    /// The ringback state, for the call controller's log and the tests.
    var ringbackGate: RingbackGate { flags { ringGate } }

    /// Seconds on the clock the ringback gate runs on (monotonic; cheap enough for the render thread).
    static func ringClockNow() -> Double { Double(DispatchTime.now().uptimeNanoseconds) / 1e9 }

    /// A call was placed on this iPhone (before the Android phone reports it).
    func ringbackDialed() { let now = Self.ringClockNow(); flags { ringGate.dialed(now: now) } }
    /// Every call update the call controller shows.
    func ringbackUpdate(_ c: CallInfo) {
        let now = Self.ringClockNow()
        flags { ringGate.update(cid: c.cid, state: c.state, outgoing: !c.isIncoming, alerting: c.alerting, now: now) }
    }
    /// The call ended or was hung up here: no ringback.
    func ringbackStop() { flags { ringGate.stop() } }
    /// The microphone goes to the Android phone only while a call is connected (CallUplink; audio queue). Before, the
    /// captured audio is dropped: dialing for 30 s used to send 1500 frames nobody heard.
    private var uplinkOpen = false
    /// Frames not sent while the call was not connected yet (for the Link log).
    private var heldBack = 0
    /// The Android phone puts this iPhone's voice into the call (`audio.uplink`; true after every `audio.start`). False:
    /// no inject method opened there, its own microphone carries the call, so nothing is sent (#64: the frames only
    /// took Bluetooth airtime from the downlink).
    private var phoneTakesUplink = true
    /// Microphone check while connected (#14): samples captured, whether any was not digital silence, and whether the
    /// silence was reported. A refused microphone captures exact zeros without any error.
    private var micSamples = 0
    private var micHeard = false
    private var micSilentReported = false

    /// From the call controller after every call update.
    func setUplink(open: Bool) {
        q.async {
            guard open != self.uplinkOpen else { return }
            self.uplinkOpen = open
            // Only what is captured from now on is sent: no stale audio from while it was closed.
            self.captureAcc.removeAll()
            if open { LinkJournal.shared.add("call audio: uplink open (\(self.heldBack) frames held back before the call connected)") }
        }
    }

    /// `audio.uplink` from the Android phone: whether it takes this iPhone's voice into the call.
    func setPhoneTakesUplink(_ on: Bool) {
        q.async {
            guard on != self.phoneTakesUplink else { return }
            self.phoneTakesUplink = on
            self.captureAcc.removeAll()
            LinkJournal.shared.add(on ? "call audio: the Android phone takes this iPhone's voice again: microphone sent"
                : "call audio: the Android phone cannot put this iPhone's voice into the call (its own microphone carries it): microphone not sent")
        }
    }
    var phoneTakesUplinkForTests: Bool { q.sync { phoneTakesUplink } }

    /// The tone of a call that ended busy or failed (CallController keeps the call for CallEndTone.seconds meanwhile);
    /// nil stops it at once.
    var endTone: CallEndTone? {
        get { flags { _endTone } }
        set { flags { _endTone = newValue; endToneGen = nil; if newValue != nil { ringGate.stop() } } }
    }

    /// Our ringback should sound now (the far end rings, or the fallback, and nothing audible from the far end yet).
    var ringbackAudible: Bool { let now = Self.ringClockNow(); return flags { ringGate.plays(now: now) } }

    static func configureSession() {
        let s = AVAudioSession.sharedInstance()
        // Hands-free (HFP) Bluetooth and car kits for calls; A2DP has no microphone. No .defaultToSpeaker: the
        // receiver is the default and the speaker is an override the user picks.
        // .allowBluetoothHFP is the iOS 26 SDK's name for .allowBluetooth (same value); older Xcodes only know the old one.
        #if compiler(>=6.2)
        let handsFree: AVAudioSession.CategoryOptions = .allowBluetoothHFP
        #else
        let handsFree: AVAudioSession.CategoryOptions = .allowBluetooth
        #endif
        do { try s.setCategory(.playAndRecord, mode: .voiceChat, options: [handsFree]) }
        catch { NSLog("[audio] category: %@", "\(error)") }
        try? s.setPreferredSampleRate(16000)
        try? s.setPreferredIOBufferDuration(0.01) // 10 ms I/O buffer
    }

    /// From the link queue: decode right away (Opus decoding is cheap) and queue PCM for playout. The arrival time is
    /// taken here, not when the audio queue gets to the frame: that queue also encodes the microphone and restarts the
    /// engine, and its delays are not the link's (the playout's arrival statistics are about the link).
    static func incoming(_ f: AudioFrame) {
        guard let c = current else { return }
        let at = DispatchTime.now().uptimeNanoseconds
        c.q.async { c.receive(f, at: at) }
    }

    @MainActor func configure(_ start: AudioStart) {
        q.async {
            self.remote = start
            self.phoneTakesUplink = true   // until the Android phone says otherwise for this stream
            self.coder = start.codec == "opus" ? (OpusCoder(rate: Double(start.rate), bitrate: start.bitrate ?? 32000) ?? PcmuCoder()) : PcmuCoder()
            self.lastSeq = nil
            if self.sessionActive {
                // A new audio.start mid-call (a relink: the Android phone restarts the frame numbers at 0) is a new stream:
                // what is queued is from before the gap, and the arrival statistics start again.
                if self.running && (self.coder?.rate ?? 16000) == self.playRate && self.stats.frames > 0 { self.playout.reset() }
                if self.running && (self.coder?.rate ?? 16000) != self.playRate { self.stopLocked() }
                self.startLocked()
                self.observeSessionRoute()   // a next call on a still-active session: stop() removed it
                if !self.running { self.retryLater() }
            }
        }
    }

    @MainActor func sessionActivated() {
        link.measureRoundTrip()
        q.async {
            self.noVoiceProcessing = false   // try echo cancellation again on every call
            self.sessionActive = true
            self.rebuildRetries = 0
            self.startLocked()
            self.observeSessionRoute()
            if !self.running { self.retryLater() }
        }
    }

    @MainActor func sessionDeactivated() {
        q.async { self.sessionActive = false; self.unobserveSessionRoute(); self.stopLocked() }
    }

    /// Unit tests: the stream the last audio.start announced, the codec and rate picked for it (nil after audio.stop).
    var announcedForTests: (start: AudioStart?, codec: AudioFrame.Codec?, rate: Double?) { q.sync { (remote, coder?.id, coder?.rate) } }

    @MainActor func remoteStopped() {
        q.async { self.coder = nil; self.remote = nil }
    }

    @MainActor func stop() {
        q.async {
            self.unobserveSessionRoute(); self.stopLocked(); self.coder = nil; self.remote = nil; self.ringbackStop(); self.muted = false; self.seq = 0
            self.endTone = nil
            self.uplinkOpen = false; self.heldBack = 0; self.phoneTakesUplink = true
            self.micSamples = 0; self.micHeard = false; self.micSilentReported = false
        }
    }

    /// Voice processing (echo cancellation) could not start with the current devices: run without it.
    private var noVoiceProcessing = false

    /// `rebuild`: a route change on a running call; the playout buffer, ringback and statistics carry over so the
    /// far end keeps playing after the switch (only the graph, its formats and converters are new).
    private func startLocked(rebuild: Bool = false, allowPlayOnly: Bool = false) {
        guard !running else { return }
        // The unit tests' host has no call and must not open the microphone: everything but the engine runs.
        if !rebuild {
            lastUiPublish = 0
            publishLiveStats(now: DispatchTime.now().uptimeNanoseconds, force: true)
        }
        if Self.underTests { return }
        let rate = coder?.rate ?? 16000
        let input = engine.inputNode
        let sessionInputReady = AVAudioSession.sharedInstance().isInputAvailable
        if sessionInputReady {
            do { try input.setVoiceProcessingEnabled(!noVoiceProcessing) } catch { NSLog("[audio] voice processing: %@", "\(error)") }
        }
        let inFormat = sessionInputReady ? input.outputFormat(forBus: 0) : AVAudioFormat()
        // Touch the output node before the main mixer exists (the I/O layout this engine was tuned with).
        let outFormat = engine.outputNode.inputFormat(forBus: 0)
        let hasInput = sessionInputReady && inFormat.sampleRate > 0 && inFormat.channelCount > 0
        guard (hasInput || (allowPlayOnly && outFormat.sampleRate > 0)),
              let codecFormat = AVAudioFormat(commonFormat: .pcmFormatInt16, sampleRate: rate, channels: 1, interleaved: true),
              let playFormat = AVAudioFormat(commonFormat: .pcmFormatFloat32, sampleRate: rate, channels: 1, interleaved: false) else {
            NSLog("[audio] no input format (inputAvailable=%d)", sessionInputReady ? 1 : 0); return
        }
        let keepPlayout = rebuild && playRate == rate
        playRate = rate
        if !keepPlayout { playout = PlayoutBuffer(rate: rate) }
        captureFormat = hasInput ? codecFormat : nil
        if hasInput, let mono = AVAudioFormat(standardFormatWithSampleRate: inFormat.sampleRate, channels: 1) {
            captureMono = mono
            captureConverter = AVAudioConverter(from: mono, to: codecFormat)
            captureRing = SampleRing(capacity: Int(inFormat.sampleRate))
        } else {
            captureMono = nil
            captureConverter = nil
        }

        // Playback: the render thread pulls straight from the playout buffer (no scheduled backlog).
        let buffer = playout
        let src = AVAudioSourceNode(format: playFormat) { [weak self] _, _, frameCount, abl -> OSStatus in
            let list = UnsafeMutableAudioBufferListPointer(abl)
            guard let out = list.first?.mData?.assumingMemoryBound(to: Float.self) else { return noErr }
            let n = Int(frameCount)
            buffer.pull(into: out, count: n)
            // While dialing, the downlink is often silence (on VoLTE the ringback is played by the phone itself,
            // not sent): once the far end rings, play our own ringback until real audio (network ringback, the answer)
            // is heard.
            if let self {
                let ring = self.ringbackAudible
                if ring && !self.ringSounding { self.ringClock = 0 }   // starts with the tone, as the network's does
                self.ringSounding = ring
                if ring { self.fillRingback(out, count: n, rate: rate) }
                self.fillEndTone(out, count: n, rate: rate)
            }
            return noErr
        }
        engine.attach(src)
        engine.connect(src, to: engine.mainMixerNode, format: playFormat)
        source = src
        if hasInput {
            // Capture: the sink node gets each I/O buffer (≈10 ms). It only copies channel 0 into a ring;
            // a 10 ms pump on the audio queue converts and encodes (nothing allocates on the real-time thread).
            let ring = captureRing
            let interleaved = inFormat.isInterleaved
            let channels = Int(inFormat.channelCount)
            let snk = AVAudioSinkNode { _, frameCount, abl -> OSStatus in
                let list = UnsafeMutableAudioBufferListPointer(UnsafeMutablePointer(mutating: abl))
                guard let first = list.first, let data = first.mData?.assumingMemoryBound(to: Float.self) else { return noErr }
                ring.write(data, Int(frameCount), stride: interleaved ? channels : 1)
                return noErr
            }
            engine.attach(snk)
            engine.connect(input, to: snk, format: inFormat)
            sink = snk
        } else {
            sink = nil
            LinkJournal.shared.add("call audio: playback only (current route has no microphone)")
        }
        engine.prepare()
        do {
            try engine.start()
        } catch {
            NSLog("[audio] engine start failed (voice processing %@): %@", noVoiceProcessing ? "off" : "on", "\(error)")
            teardownNodes()
            if !noVoiceProcessing {
                // The output unit would not initialize with voice processing: retry plainly.
                noVoiceProcessing = true
                engine = AVAudioEngine()
                startLocked(rebuild: rebuild)
            }
            return
        }
        captureAcc.removeAll()
        // `seq` keeps counting across engine restarts (route changes): the Android phone drops frames whose number goes back.
        if !rebuild { lastArrival = 0; jitterSum = 0; stats = Stats() }
        // Read the same way as in routeEvent (from the engine itself, #15): mixing the engine's and the session's
        // values made every route event look like a format change (other channel counts with voice processing).
        builtFormat = engineFormat()
        rebuildRetries = 0
        running = true
        if hasInput {
            let p = DispatchSource.makeTimerSource(queue: q)
            p.schedule(deadline: .now() + 0.005, repeating: 0.005, leeway: .milliseconds(1))   // 5 ms: frames leave ≤ 5 ms after capture
            p.setEventHandler { [weak self] in self?.drainCapture() }
            p.resume()
            pump = p
        }
        // Speaker / headset / car route changes reconfigure the engine and stop it: build a fresh one.
        routeObserver = NotificationCenter.default.addObserver(forName: .AVAudioEngineConfigurationChange, object: engine, queue: nil) { [weak self] _ in
            guard let self else { return }
            self.q.async { self.routeEvent(configurationChanged: true) }
        }
        let s = AVAudioSession.sharedInstance()
        stats.ioBufferMs = s.ioBufferDuration * 1000
        stats.inputLatencyMs = s.inputLatency * 1000
        stats.outputLatencyMs = s.outputLatency * 1000
        NSLog("[audio] started %@ @ %.0f Hz; io %.1f ms, in %.1f ms, out %.1f ms, voice processing %@, input %.0f Hz × %d",
              remote?.codec ?? "(waiting for codec)", rate, stats.ioBufferMs, stats.inputLatencyMs, stats.outputLatencyMs,
              noVoiceProcessing ? "off" : "on", hasInput ? inFormat.sampleRate : 0, hasInput ? Int(inFormat.channelCount) : 0)
    }

    /// Route change or engine configuration change while a call's session is active (TetherCore decides).
    private func routeEvent(configurationChanged: Bool) {
        guard sessionRouteObserver != nil || configurationChanged else { return }   // not after stop()
        let now = engineFormat()
        if running && engine.isRunning && (builtFormat?.inputRate ?? 0) == 0 && now.inputRate <= 0 && now.outputRate > 0 {
            return
        }
        let t = DispatchTime.now().uptimeNanoseconds
        rebuildTimes.removeAll { t - $0 > 3_000_000_000 }
        apply(EngineDecision.onRouteEvent(sessionActive: sessionActive, running: running, configurationChanged: configurationChanged,
                                          built: builtFormat, now: now, engineRunning: running && engine.isRunning,
                                          recentRebuilds: rebuildTimes.count),
              why: String(format: "%@ changed (%.0f Hz in)", configurationChanged ? "configuration" : "route", now.inputRate), at: t)
    }

    private func apply(_ decision: EngineRebuild, why: String, at t: UInt64) {
        switch decision {
        case .keep: return
        case .rebuild:
            rebuildTimes.append(t)
            NSLog("[audio] %@: rebuilding the engine", why)
            stopLocked(rebuild: true)
            engine = AVAudioEngine()   // a fresh graph: the old one keeps stale I/O formats after a hands-free switch
            startLocked(rebuild: true)
            if !running { retryLater() }
        case .restart:
            do { try engine.start(); NSLog("[audio] %@, same formats: engine started again", why) }
            catch {
                NSLog("[audio] engine restart failed (%@): rebuilding", "\(error)")
                rebuildTimes.append(t)
                stopLocked(rebuild: true); engine = AVAudioEngine(); startLocked(rebuild: true)
                if !running { retryLater() }
            }
        case .retryLater:
            if running { stopLocked(rebuild: true) }
            retryLater()
        }
    }

    /// Siri, an alarm or another app's audio interrupted the session: iOS stopped the engine; at the end it runs again
    /// (the same engine, or a fresh one if it is gone). The call and its playout carry on.
    private func interrupted(began: Bool) {
        guard sessionActive else { return }
        LinkJournal.shared.add("call audio: interruption \(began ? "began" : "ended")")
        // Nothing played meanwhile: what queued up is stale, the far end starts afresh (re-primed) when it ends.
        if !began { playout.reset() }
        apply(EngineDecision.onInterruption(began: began, sessionActive: sessionActive, running: running, engineRunning: running && engine.isRunning),
              why: "interruption ended", at: DispatchTime.now().uptimeNanoseconds)
    }

    /// mediaserverd restarted: every audio object is invalid. The session's category is set again and the engine built
    /// afresh; the call itself stays up.
    private func mediaServicesReset() {
        LinkJournal.shared.add("call audio: media services were reset\(sessionActive ? ", rebuilding" : "")")
        CallAudio.configureSession()
        guard EngineDecision.onMediaServicesReset(sessionActive: sessionActive) == .rebuild else { engine = AVAudioEngine(); return }
        try? AVAudioSession.sharedInstance().setActive(true)   // the reset deactivated it; the call is still CallKit's
        rebuildRetries = 0
        stopLocked(rebuild: true)
        engine = AVAudioEngine()
        startLocked(rebuild: true)
        if !running { retryLater() }
    }

    /// When the engine was rebuilt for a route event in the last 3 s (a loop guard, see EngineDecision).
    private var rebuildTimes: [UInt64] = []

    /// The formats the engine itself uses (its input node's output, its output node's hardware side), as the engine
    /// decisions compare them. No input on the route (a hands-free device still connecting): input 0, retried shortly.
    private func engineFormat() -> EngineFormat {
        let o = engine.outputNode.outputFormat(forBus: 0)
        guard AVAudioSession.sharedInstance().isInputAvailable else {
            return EngineFormat(inputRate: 0, inputChannels: 0, outputRate: o.sampleRate, outputChannels: Int(o.channelCount))
        }
        let i = engine.inputNode.outputFormat(forBus: 0)
        return EngineFormat(inputRate: i.sampleRate, inputChannels: Int(i.channelCount), outputRate: o.sampleRate, outputChannels: Int(o.channelCount))
    }

    /// The new route has no input yet (Bluetooth hands-free takes a moment): try again shortly, ~2 s at most.
    /// If no microphone appears after the retries, fall back to playback-only so the user still hears the far end.
    private func retryLater() {
        guard rebuildRetries < 20 else {
            NSLog("[audio] no input after retries: starting playback-only")
            engine = AVAudioEngine()
            startLocked(rebuild: true, allowPlayOnly: true)
            return
        }
        rebuildRetries += 1
        q.asyncAfter(deadline: .now() + 0.1) { [weak self] in
            // The call may have ended meanwhile (stop() removes the route observer before CallKit deactivates).
            guard let self, self.sessionActive, !self.running, self.sessionRouteObserver != nil else { return }
            self.routeEvent(configurationChanged: false)
        }
    }

    private func observeSessionRoute() {
        guard sessionRouteObserver == nil else { return }
        sessionRouteObserver = NotificationCenter.default.addObserver(forName: AVAudioSession.routeChangeNotification, object: nil, queue: nil) { [weak self] _ in
            guard let self else { return }
            self.q.async { self.routeEvent(configurationChanged: false) }
        }
    }

    private func unobserveSessionRoute() {
        if let o = sessionRouteObserver { NotificationCenter.default.removeObserver(o); sessionRouteObserver = nil }
    }

    private func teardownNodes() {
        if let source { engine.detach(source) }
        if let sink { engine.detach(sink) }
        source = nil; sink = nil
    }

    private func stopLocked(rebuild: Bool = false) {
        guard running else { return }
        running = false
        pump?.cancel(); pump = nil
        if let o = routeObserver { NotificationCenter.default.removeObserver(o); routeObserver = nil }
        engine.stop()
        teardownNodes()
        builtFormat = nil
        if rebuild { return }   // the call goes on: statistics are logged once, at its end
        stats.underruns = playout.underruns
        stats.trimmedMs = Double(playout.trimmed) / playRate * 1000
        stats.playoutMs = Double(playout.target) / playRate * 1000
        stats.delayMs = playout.meanBuffered / playRate * 1000
        stats.addedMs = Double(playout.inserted) / playRate * 1000
        stats.jitterMs = stats.frames > 1 ? jitterSum / Double(stats.frames - 1) : 0
        NSLog("[audio] stopped: playout delay %.0f ms (target %.0f), underruns %d, concealed %.0f ms, trimmed %.0f ms, added %.0f ms, lost %d, frames %d, jitter %.1f ms, worst gap %.0f ms, drift %.0f ppm",
              stats.delayMs, stats.playoutMs, stats.underruns, Double(playout.concealedSamples) / playRate * 1000, stats.trimmedMs, stats.addedMs,
              stats.lost, stats.frames, stats.jitterMs, stats.worstGapMs, playout.driftPpm)
        let snapshot = stats
        let concealedMs = Double(playout.concealedSamples) / playRate * 1000
        let rtt = link.lastRoundTripMs.map { "\($0) ms" } ?? "-"
        // Call statistics in the Link log: what a real call measured on this iPhone.
        let spreadMs = Double(playout.jitterFloor) / playRate * 1000
        if playout.concealedFrames > 0 { NSLog("[audio] %d lost frames filled by Opus concealment", playout.concealedFrames) }
        if !micHeard, Double(micSamples) >= 2 * (captureMono?.sampleRate ?? 48000) { LinkJournal.shared.add("call audio: the microphone captured only silence in this call") }
        LinkJournal.shared.add(String(format: "call audio: link round trip %@, playout delay %.0f ms (target %.0f, arrival spread asks %.0f), concealed %.0f ms, underruns %d, drained %.0f ms (speech %.0f ms), added %.0f ms, lost %d of %d frames, speech %d frames, arrival jitter %.1f ms, worst gap %.0f ms, drift %.0f ppm, io %.1f ms, out latency %.1f ms",
                                      rtt, snapshot.delayMs, snapshot.playoutMs, spreadMs, concealedMs, snapshot.underruns, snapshot.trimmedMs,
                                      Double(playout.speechTrimmed) / playRate * 1000, snapshot.addedMs, snapshot.lost,
                                      snapshot.frames, snapshot.speechFrames, snapshot.jitterMs, snapshot.worstGapMs, playout.driftPpm, snapshot.ioBufferMs, snapshot.outputLatencyMs))
        DispatchQueue.main.async {
            MainActor.assumeIsolatedCompat {
                AppModel.shared.lastAudioStats = snapshot
                AppModel.shared.liveAudioLink = nil
            }
        }
    }

    private func publishLiveStats(now: UInt64, force: Bool = false) {
        guard force || now >= lastUiPublish + 1_000_000_000 else { return }
        lastUiPublish = now
        let live = AppModel.LiveAudioLink(
            mode: link.audioTransportLabel,
            isWifi: link.isWifiAudioActive,
            rttMs: link.audioRoundTripMs,
            playoutMs: Int((Double(playout.target) / max(playRate, 1) * 1000).rounded()),
            lost: stats.lost,
            received: stats.frames
        )
        DispatchQueue.main.async { MainActor.assumeIsolatedCompat { AppModel.shared.liveAudioLink = live } }
    }

    private func receive(_ f: AudioFrame, at now: UInt64) {
        guard running, var coder, f.codec == coder.id else { return }
        // µ-law frames say their rate by their length (DownlinkRate): the Android phone 1.2.6 sent 16 kHz as "8 kHz" after
        // a reconnect. Play them, and send the microphone, at the rate they carry.
        let carried = Double(DownlinkRate.of(codec: f.codec, announced: Int(coder.rate), frameBytes: f.payload.count))
        if carried != coder.rate {
            LinkJournal.shared.add(String(format: "call audio: µ-law frames of %d bytes carry %.0f Hz (announced %.0f Hz): playing them at %.0f Hz",
                                          f.payload.count, carried, coder.rate, carried))
            coder = PcmuCoder(rate: carried)
            self.coder = coder
            stopLocked(rebuild: true)
            startLocked(rebuild: true)
            guard running else { return }
        }
        var missing = 0
        if let last = lastSeq {
            let gap = Int(Int16(bitPattern: f.seq &- last))
            if gap <= 0 { return }               // late / duplicate: drop
            if gap > 1 { stats.lost += gap - 1; missing = min(gap - 1, 50) }
        }
        lastSeq = f.seq
        if lastArrival != 0 && now > lastArrival {
            let gap = Double(now - lastArrival) / 1e6
            jitterSum += abs(gap - 20)
            stats.worstGapMs = max(stats.worstGapMs, gap)
        }
        lastArrival = now
        stats.frames += 1
        publishLiveStats(now: now)
        // Frames the Android phone dropped for lateness: the decoder's concealment takes their place (up to two, as the
        // Android phone does for the uplink). It must run before this frame is decoded: concealment continues from the
        // last decoded frame, and the decoder then moves smoothly into this one.
        var filled = 0
        if missing > 0 && missing <= 2 {
            for _ in 0..<missing { if let plc = coder.conceal() { playout.push(plc, at: now, concealed: true); filled += 1 } }
        }
        let pcm = coder.decode(f.payload)
        if SpeechLevel.isSpeech(pcm) { stats.speechFrames += 1 }
        if Self.echoTest, let back = coder.encode(pcm) {
            link.sendAudio(AudioFrame(codec: coder.id, seq: f.seq, payload: back))
        }
        if flags({ ringGate.armed }) {
            // Network ringback, an announcement or the answer is audible: no local tone for this call any more (also
            // before the far end rings: the network then plays its own).
            let energy = pcm.reduce(0.0) { $0 + Double($1) * Double($1) } / Double(max(1, pcm.count))
            if energy.squareRoot() > 300 {
                flags { ringGate.farEndHeard() }
                NSLog("[audio] far end audible: local ringback off")
            }
        }
        // Arrival time and lost frames feed the playout's jitter statistics (its target follows the arrival spread).
        playout.push(pcm, at: now, missing: missing - filled)
    }

    private func drainCapture() {
        if Self.trace, running { pumps += 1; if pumps % 400 == 0 { traceLine() } }
        guard running, let coder, let conv = captureConverter, let format = captureFormat, let mono = captureMono else { return }
        let n = captureRing.available
        guard n > 0, let buf = AVAudioPCMBuffer(pcmFormat: mono, frameCapacity: AVAudioFrameCount(n)) else { return }
        buf.frameLength = AVAudioFrameCount(captureRing.read(into: buf.floatChannelData![0], n))
        if uplinkOpen && !micHeard { checkMicrophone(buf.floatChannelData![0], Int(buf.frameLength), rate: mono.sampleRate) }
        let ratio = format.sampleRate / mono.sampleRate
        guard let out = AVAudioPCMBuffer(pcmFormat: format, frameCapacity: AVAudioFrameCount(Double(buf.frameLength) * ratio) + 16) else { return }
        var fed = false
        var err: NSError?
        _ = conv.convert(to: out, error: &err) { _, status in
            if fed { status.pointee = .noDataNow; return nil }
            fed = true; status.pointee = .haveData; return buf
        }
        captureAcc.append(contentsOf: UnsafeBufferPointer(start: out.int16ChannelData![0], count: Int(out.frameLength)))
        let frame = Int(coder.rate / 50)
        if Self.echoTest { captureAcc.removeAll(); return }
        if !uplinkOpen || !phoneTakesUplink {
            if !uplinkOpen { heldBack += captureAcc.count / frame }
            captureAcc.removeAll()
            return
        }
        let silent = muted
        while captureAcc.count >= frame {
            let chunk = silent ? [Int16](repeating: 0, count: frame) : Array(captureAcc.prefix(frame))
            captureAcc.removeFirst(frame)
            if let payload = coder.encode(chunk) {
                link.sendAudio(AudioFrame(codec: coder.id, seq: seq, payload: payload))
                seq &+= 1
            }
        }
    }

    /// Notes whether the microphone delivers anything but digital silence while the call is connected; after
    /// MicPolicy.silentAfterSeconds of nothing it says so (Link log, call screen), and takes it back when sound comes.
    private func checkMicrophone(_ p: UnsafePointer<Float>, _ n: Int, rate: Double) {
        for i in 0..<n where p[i] != 0 { micHeard = true; break }
        micSamples += n
        if micHeard {
            if micSilentReported {
                LinkJournal.shared.add("microphone: sound again")
                DispatchQueue.main.async { MainActor.assumeIsolatedCompat { if AppModel.shared.micWarning == .silent { AppModel.shared.micWarning = nil } } }
            }
            return
        }
        guard !micSilentReported, MicPolicy.captureSilent(samples: micSamples, rate: rate, anySound: false) else { return }
        micSilentReported = true
        DispatchQueue.main.async {
            MainActor.assumeIsolatedCompat {
                let access = Microphone.access
                LinkJournal.shared.add("microphone: only silence for \(Int(MicPolicy.silentAfterSeconds)) s of the connected call (permission \(access.rawValue)): the other side hears nothing")
                AppModel.shared.micWarning = MicPolicy.warning(access: access, captureSilent: true)
            }
        }
    }

    private func traceLine() {
        let ms = { (s: Int) in Double(s) / self.playRate * 1000 }
        NSLog("[audio] trace: level %.0f ms (mean %.0f), target %.0f, floor %.0f, drained %.0f, added %.0f, concealed %.0f ms; %@",
              ms(playout.buffered), playout.meanBuffered / playRate * 1000, ms(playout.target), ms(playout.jitterFloor),
              ms(playout.trimmed), ms(playout.inserted), ms(playout.concealedSamples), playout.arrivalSummary())
    }

    /// Render thread: the end tone replaces whatever else this buffer held (the call is over; the far end is gone).
    private func fillEndTone(_ out: UnsafeMutablePointer<Float>, count: Int, rate: Double) {
        flagsLock.withLock {
            guard let tone = _endTone else { return }
            if endToneGen == nil { endToneGen = CallEndToneGenerator(tone: tone, rate: Int(rate)) }   // a value type: no allocation
            endToneGen!.fill(out, count: count)
        }
    }

    /// 425 Hz, 1 s on / 4 s off (the ITU-recommended ringback used by Iranian and most European networks).
    private func fillRingback(_ out: UnsafeMutablePointer<Float>, count: Int, rate: Double) {
        for i in 0..<count {
            // 1 s on / 4 s off with 5 ms ramps at each edge (no clicks).
            let pos = ringClock % Int(rate * 5), edge = Int(rate * 0.005)
            let env: Double = pos >= Int(rate) ? 0 : Double(min(pos, Int(rate) - pos, edge)) / Double(edge)
            out[i] = Float(0.12 * env * sin(ringPhase))
            ringPhase += 2 * .pi * 425 / rate
            if ringPhase > 2 * .pi { ringPhase -= 2 * .pi }
            ringClock += 1
        }
    }
}
