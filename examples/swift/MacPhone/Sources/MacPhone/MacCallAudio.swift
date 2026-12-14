import AVFoundation
import Foundation
import TetherCore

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
    private var onUplinkFrame: ((AudioFrame) -> Void)?

    func start(sampleRate: Double = 16_000, onUplinkFrame: @escaping (AudioFrame) -> Void) {
        stop()
        lock.lock()
        self.onUplinkFrame = onUplinkFrame
        self.decoder = LibOpusDecoder(rate: Int(sampleRate))
        self.encoder = LibOpusEncoder(rate: Int(sampleRate))
        self.playout = PlayoutBuffer(rate: sampleRate)
        self.captureBuf.removeAll()
        self.upSeq = 0
        self.lastDownSeq = nil
        self.running = true
        lock.unlock()

        let eng = AVAudioEngine()
        let input = eng.inputNode
        let output = eng.outputNode

        // Enable macOS VoiceProcessingIO hardware/system AEC when supported.
        try? input.setVoiceProcessingEnabled(true)

        let outFormat = AVAudioFormat(commonFormat: .pcmFormatFloat32, sampleRate: sampleRate, channels: 1, interleaved: false)!
        let src = AVAudioSourceNode(format: outFormat) { [weak self] _, _, frameCount, audioBufferList -> OSStatus in
            guard let self else { return noErr }
            let abl = UnsafeMutableAudioBufferListPointer(audioBufferList)
            guard let ptr = abl[0].mData?.assumingMemoryBound(to: Float.self) else { return noErr }
            let n = Int(frameCount)
            self.lock.lock()
            let play = self.playout
            self.lock.unlock()
            if let play {
                _ = play.pull(into: ptr, count: n)
            } else {
                ptr.initialize(repeating: 0, count: n)
            }
            return noErr
        }

        eng.attach(src)
        eng.connect(src, to: output, format: outFormat)

        let inFormat = input.outputFormat(forBus: 0)
        let conv = AVAudioConverter(from: inFormat, to: outFormat)
        self.converter = conv

        input.installTap(onBus: 0, bufferSize: 640, format: inFormat) { [weak self] buffer, _ in
            self?.handleMicBuffer(buffer, targetFormat: outFormat)
        }

        do {
            try eng.start()
            lock.lock()
            self.engine = eng
            self.sourceNode = src
            lock.unlock()
        } catch {
            print("[mac-audio] AVAudioEngine start failed: \(error)")
        }
    }

    func stop() {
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
            play.push(pcm, missedBefore: missed)
        }
    }

    private func handleMicBuffer(_ buffer: AVAudioPCMBuffer, targetFormat: AVAudioFormat) {
        lock.lock()
        guard running, let enc = encoder, let send = onUplinkFrame else {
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
            let cap = AVAudioFrameCount(Double(buffer.frameLength) * ratio + 32)
            guard let outBuf = AVAudioPCMBuffer(pcmFormat: targetFormat, frameCapacity: cap) else { return }
            var err: NSError?
            var consumed = false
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
        let frameSamples = 320 // 20 ms at 16 kHz

        lock.lock()
        if muted {
            captureBuf.append(contentsOf: repeatElement(Int16(0), count: count))
        } else {
            for i in 0..<count {
                let clamped = max(-1.0, min(1.0, floatPtr[i]))
                captureBuf.append(Int16(clamped * 32767.0))
            }
        }
        var toSend: [AudioFrame] = []
        while captureBuf.count >= frameSamples {
            let chunk = Array(captureBuf.prefix(frameSamples))
            captureBuf.removeFirst(frameSamples)
            let encoded = enc.encode(chunk)
            if !encoded.isEmpty {
                let sq = upSeq
                upSeq &+= 1
                toSend.append(AudioFrame(codec: .opus, seq: sq, payload: encoded))
            }
        }
        lock.unlock()

        for f in toSend { send(f) }
    }
}
