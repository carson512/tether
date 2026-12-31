import AVFoundation
import CoreAudio
import Foundation
import TetherCore

struct MacAudioMetrics: Equatable {
    var rxFrames: Int = 0
    var txFrames: Int = 0
    var targetMs: Int = 0
    var avgBufMs: Int = 0
    var upBacklogMs: Int = 0
    var underruns: Int = 0
    var active: Bool = false
}

/// macOS CoreAudio engine with VoiceProcessingIO AEC for bridged calls.
final class MacCallAudio {
    private let lock = NSLock()
    private var engine: AVAudioEngine?
    private var sourceNode: AVAudioSourceNode?
    private var playout: PlayoutBuffer?
    private var decoder: LibOpusDecoder?
    private var encoder: LibOpusEncoder?
    private var converter: AVAudioConverter?
    private var captureBuf: [Int16] = []
    private var upSeq: UInt16 = 0
    private var lastDownSeq: UInt16?
    private var isMuted = false
    private var running = false
    private var sampleRateHz: Double = 16_000
    private var downFramesReceived = 0
    private var txFramesSent = 0
    private var prebuffered = false
    private var uplinkTimer: DispatchSourceTimer?
    private var configObserver: NSObjectProtocol?
    private var onUplinkFrame: ((AudioFrame) -> Void)?
    var onLog: ((String) -> Void)?

    func metrics() -> MacAudioMetrics {
        lock.lock()
        let act = running
        let rx = downFramesReceived
        let tx = txFramesSent
        let rate = sampleRateHz
        let upMs = rate > 0 ? Int(Double(captureBuf.count) * 1000.0 / rate) : 0
        let play = playout
        lock.unlock()
        guard act, let play, rate > 0 else { return MacAudioMetrics() }
        let tgtMs = Int(Double(play.target) * 1000.0 / rate)
        let avgMs = Int(play.meanBuffered * 1000.0 / rate)
        return MacAudioMetrics(
            rxFrames: rx,
            txFrames: tx,
            targetMs: tgtMs,
            avgBufMs: avgMs,
            upBacklogMs: upMs,
            underruns: play.underruns,
            active: true
        )
    }

    func start(sampleRate: Double = 16_000, onUplinkFrame: @escaping (AudioFrame) -> Void) {
        stop()
        if AVCaptureDevice.authorizationStatus(for: .audio) == .notDetermined {
            AVCaptureDevice.requestAccess(for: .audio) { _ in }
        }
        lock.lock()
        self.onUplinkFrame = onUplinkFrame
        self.sampleRateHz = sampleRate
        self.decoder = LibOpusDecoder(rate: Int(sampleRate))
        self.encoder = LibOpusEncoder(rate: Int(sampleRate))
        self.playout = PlayoutBuffer(rate: sampleRate)
        self.captureBuf.removeAll()
        self.upSeq = 0
        self.lastDownSeq = nil
        self.downFramesReceived = 0
        self.txFramesSent = 0
        self.prebuffered = false
        self.running = true
        lock.unlock()

        let useVPIO = !isBluetoothAudioDevice()
        if !buildAndStartEngine(sampleRate: sampleRate, useVPIO: useVPIO) && useVPIO {
            onLog?("[audio] VPIO start failed, retrying without VPIO...")
            _ = buildAndStartEngine(sampleRate: sampleRate, useVPIO: false)
        }
        startUplinkPacer()
    }

    /// Sends one 20 ms Opus frame at a steady pace instead of bursting whatever AVAudioEngine.installTap delivers.
    private func startUplinkPacer() {
        uplinkTimer?.cancel()
        let timer = DispatchSource.makeTimerSource(queue: .global(qos: .userInteractive))
        timer.schedule(deadline: .now() + .milliseconds(20), repeating: .milliseconds(20), leeway: .milliseconds(2))
        timer.setEventHandler { [weak self] in
            self?.drainOneUplinkFrame()
        }
        timer.resume()
        uplinkTimer = timer
    }

    private func drainOneUplinkFrame() {
        let frameSamples = 320 // 20 ms at 16 kHz
        lock.lock()
        guard running, let enc = encoder, let send = onUplinkFrame else {
            lock.unlock()
            return
        }
        // Keep latency bounded if the OS tap paused or delivered a huge batch.
        let maxSamples = frameSamples * 10
        if captureBuf.count > maxSamples {
            captureBuf.removeFirst(captureBuf.count - frameSamples * 5)
        }
        guard captureBuf.count >= frameSamples else {
            lock.unlock()
            return
        }
        let chunk = Array(captureBuf.prefix(frameSamples))
        captureBuf.removeFirst(frameSamples)
        let encoded = enc.encode(chunk)
        guard !encoded.isEmpty else {
            lock.unlock()
            return
        }
        let sq = upSeq
        upSeq &+= 1
        txFramesSent += 1
        let frame = AudioFrame(codec: .opus, seq: sq, payload: encoded)
        lock.unlock()
        send(frame)
    }

    private func rebuildEngineForConfigChange() {
        lock.lock()
        guard running else {
            lock.unlock()
            return
        }
        let rate = sampleRateHz
        let oldEng = engine
        engine = nil
        sourceNode = nil
        converter = nil
        lock.unlock()

        if let oldEng {
            if let obs = configObserver {
                NotificationCenter.default.removeObserver(obs)
                configObserver = nil
            }
            oldEng.inputNode.removeTap(onBus: 0)
            oldEng.stop()
        }
        onLog?("[audio] audio device changed, rebuilding engine...")
        let useVPIO = !isBluetoothAudioDevice()
        if !buildAndStartEngine(sampleRate: rate, useVPIO: useVPIO) && useVPIO {
            _ = buildAndStartEngine(sampleRate: rate, useVPIO: false)
        }
    }

    private func isBluetoothAudioDevice() -> Bool {
        var devID = AudioObjectID(0)
        var size = UInt32(MemoryLayout<AudioObjectID>.size)
        var addr = AudioObjectPropertyAddress(
            mSelector: kAudioHardwarePropertyDefaultInputDevice,
            mScope: kAudioObjectPropertyScopeGlobal,
            mElement: kAudioObjectPropertyElementMain
        )
        guard AudioObjectGetPropertyData(AudioObjectID(kAudioObjectSystemObject), &addr, 0, nil, &size, &devID) == noErr,
              devID != 0 else { return false }
        var transport: UInt32 = 0
        var tSize = UInt32(MemoryLayout<UInt32>.size)
        var tAddr = AudioObjectPropertyAddress(
            mSelector: kAudioDevicePropertyTransportType,
            mScope: kAudioObjectPropertyScopeGlobal,
            mElement: kAudioObjectPropertyElementMain
        )
        guard AudioObjectGetPropertyData(devID, &tAddr, 0, nil, &tSize, &transport) == noErr else { return false }
        return transport == kAudioDeviceTransportTypeBluetooth || transport == kAudioDeviceTransportTypeBluetoothLE
    }

    private func buildAndStartEngine(sampleRate: Double, useVPIO: Bool) -> Bool {
        let eng = AVAudioEngine()
        let input = eng.inputNode

        if useVPIO {
            try? input.setVoiceProcessingEnabled(true)
        }

        let outFormat = AVAudioFormat(commonFormat: .pcmFormatFloat32, sampleRate: sampleRate, channels: 1, interleaved: false)!
        let src = AVAudioSourceNode(format: outFormat) { [weak self] _, _, frameCount, audioBufferList -> OSStatus in
            guard let self else { return noErr }
            let abl = UnsafeMutableAudioBufferListPointer(audioBufferList)
            guard let ptr = abl[0].mData?.assumingMemoryBound(to: Float.self) else { return noErr }
            let n = Int(frameCount)
            self.lock.lock()
            let play = self.playout
            let ready = self.prebuffered
            self.lock.unlock()
            if ready, let play {
                _ = play.pull(into: ptr, count: n)
            } else {
                ptr.initialize(repeating: 0, count: n)
            }
            return noErr
        }

        eng.attach(src)
        eng.connect(src, to: eng.mainMixerNode, format: outFormat)

        let inFormat = input.outputFormat(forBus: 0)
        guard inFormat.sampleRate > 0, inFormat.channelCount > 0 else {
            onLog?("[audio] invalid input format: \(inFormat)")
            return false
        }
        let conv = AVAudioConverter(from: inFormat, to: outFormat)
        lock.lock()
        self.converter = conv
        lock.unlock()

        let tapFrames = AVAudioFrameCount(max(256, Int(inFormat.sampleRate * 0.02)))
        input.installTap(onBus: 0, bufferSize: tapFrames, format: inFormat) { [weak self] buffer, _ in
            self?.handleMicBuffer(buffer, targetFormat: outFormat)
        }

        do {
            try eng.start()
            lock.lock()
            self.engine = eng
            self.sourceNode = src
            lock.unlock()
            if let obs = configObserver {
                NotificationCenter.default.removeObserver(obs)
            }
            configObserver = NotificationCenter.default.addObserver(
                forName: .AVAudioEngineConfigurationChange,
                object: eng,
                queue: .main
            ) { [weak self] _ in
                self?.rebuildEngineForConfigChange()
            }
            onLog?("[audio] engine started (vpio=\(useVPIO), in=\(Int(inFormat.sampleRate))Hz/\(inFormat.channelCount)ch)")
            return true
        } catch {
            input.removeTap(onBus: 0)
            eng.stop()
            onLog?("[audio] engine start error (vpio=\(useVPIO)): \(error.localizedDescription)")
            return false
        }
    }

    func stop() {
        uplinkTimer?.cancel()
        uplinkTimer = nil
        if let obs = configObserver {
            NotificationCenter.default.removeObserver(obs)
            configObserver = nil
        }
        lock.lock()
        running = false
        let eng = engine
        engine = nil
        sourceNode = nil
        playout?.reset()
        playout = nil
        decoder = nil
        encoder = nil
        converter = nil
        captureBuf.removeAll()
        onUplinkFrame = nil
        lock.unlock()

        eng?.inputNode.removeTap(onBus: 0)
        eng?.stop()
    }

    func setMuted(_ muted: Bool) {
        lock.lock()
        isMuted = muted
        lock.unlock()
    }

    func receiveDownlink(_ frame: AudioFrame) {
        lock.lock()
        guard running, let dec = decoder, let play = playout else {
            lock.unlock()
            return
        }
        let missed: Int
        if let prev = lastDownSeq {
            let diff = Int(frame.seq &- prev)
            missed = diff > 1 && diff < 10 ? diff - 1 : 0
        } else {
            missed = 0
        }
        lastDownSeq = frame.seq
        let pcm: [Int16]
        if frame.codec == .opus {
            pcm = dec.decode(frame.payload)
        } else {
            pcm = []
        }
        lock.unlock()

        if !pcm.isEmpty {
            play.push(pcm, missing: missed)
            lock.lock()
            downFramesReceived += 1
            if !prebuffered && downFramesReceived >= 5 {
                prebuffered = true
            }
            lock.unlock()
        }
    }

    private func handleMicBuffer(_ buffer: AVAudioPCMBuffer, targetFormat: AVAudioFormat) {
        lock.lock()
        guard running else {
            lock.unlock()
            return
        }
        let muted = isMuted
        let conv = converter
        lock.unlock()

        let pcmBuffer: AVAudioPCMBuffer
        if buffer.format.sampleRate == targetFormat.sampleRate && buffer.format.channelCount == 1 {
            pcmBuffer = buffer
        } else if let conv {
            let ratio = targetFormat.sampleRate / buffer.format.sampleRate
            let cap = AVAudioFrameCount(Double(buffer.frameLength) * ratio + 64)
            guard let outBuf = AVAudioPCMBuffer(pcmFormat: targetFormat, frameCapacity: cap) else { return }
            var err: NSError?
            var consumed = false
            // Keep converter state across callbacks so resampling does not drop samples every tap.
            conv.convert(to: outBuf, error: &err) { _, outStatus in
                if consumed {
                    outStatus.pointee = .noDataNow
                    return nil
                }
                consumed = true
                outStatus.pointee = .haveData
                return buffer
            }
            if err != nil { return }
            pcmBuffer = outBuf
        } else {
            return
        }

        guard let floatPtr = pcmBuffer.floatChannelData?[0] else { return }
        let count = Int(pcmBuffer.frameLength)
        guard count > 0 else { return }

        lock.lock()
        if muted {
            captureBuf.append(contentsOf: repeatElement(Int16(0), count: count))
        } else {
            for i in 0..<count {
                let clamped = max(-1.0, min(1.0, floatPtr[i]))
                captureBuf.append(Int16(clamped * 32767.0))
            }
        }
        lock.unlock()
    }
}
