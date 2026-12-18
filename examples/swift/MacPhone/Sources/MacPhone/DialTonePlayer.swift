import AVFoundation
import Foundation

/// 合成并播放标准 DTMF 按键音与呼出等待提示音（无需外部音频资源）。
final class DialTonePlayer {
    private let sampleRate: Double = 44_100
    private let engine = AVAudioEngine()
    private let player = AVAudioPlayerNode()
    private lazy var format = AVAudioFormat(standardFormatWithSampleRate: sampleRate, channels: 1)!
    private var ringbackTimer: DispatchSourceTimer?
    private var incomingRingTimer: DispatchSourceTimer?
    private var engineReady = false
    private let lock = NSLock()

    private static let dtmfFreqs: [String: (Double, Double)] = [
        "1": (697, 1209), "2": (697, 1336), "3": (697, 1477),
        "4": (770, 1209), "5": (770, 1336), "6": (770, 1477),
        "7": (852, 1209), "8": (852, 1336), "9": (852, 1477),
        "*": (941, 1209), "0": (941, 1336), "#": (941, 1477),
    ]

    /// 播放单个按键对应的 DTMF 音（约 90 ms）。
    func playKey(_ key: String) {
        guard let (f1, f2) = Self.dtmfFreqs[key] else { return }
        guard let buf = makeToneBuffer(freqs: [f1, f2], duration: 0.09, amplitude: 0.16) else { return }
        scheduleBuffer(buf)
    }

    /// 开始循环播放轻柔的呼出等待提示音（450 Hz，响 1.0 秒 / 停 3.0 秒）。
    func startRingback() {
        lock.lock()
        defer { lock.unlock() }
        guard ringbackTimer == nil else { return }
        let timer = DispatchSource.makeTimerSource(queue: .global(qos: .userInitiated))
        timer.schedule(deadline: .now() + 0.15, repeating: 4.0)
        timer.setEventHandler { [weak self] in
            guard let self,
                  let buf = self.makeToneBuffer(freqs: [450], duration: 1.0, amplitude: 0.08) else { return }
            self.scheduleBuffer(buf)
        }
        ringbackTimer = timer
        timer.resume()
    }

    /// 开始循环播放来电振铃音（440+480 Hz 双响，每 3.0 秒循环）。
    func startIncomingRing() {
        lock.lock()
        defer { lock.unlock() }
        guard incomingRingTimer == nil else { return }
        let timer = DispatchSource.makeTimerSource(queue: .global(qos: .userInitiated))
        timer.schedule(deadline: .now() + 0.05, repeating: 3.0)
        timer.setEventHandler { [weak self] in
            guard let self else { return }
            if let b1 = self.makeToneBuffer(freqs: [440, 480], duration: 0.35, amplitude: 0.14) {
                self.scheduleBuffer(b1)
            }
            DispatchQueue.global(qos: .userInitiated).asyncAfter(deadline: .now() + 0.5) { [weak self] in
                guard let self else { return }
                self.lock.lock()
                let stillRinging = self.incomingRingTimer != nil
                self.lock.unlock()
                guard stillRinging,
                      let b2 = self.makeToneBuffer(freqs: [440, 480], duration: 0.35, amplitude: 0.14) else { return }
                self.scheduleBuffer(b2)
            }
        }
        incomingRingTimer = timer
        timer.resume()
    }

    /// 停止来电振铃音。
    func stopIncomingRing() {
        lock.lock()
        let timer = incomingRingTimer
        incomingRingTimer = nil
        let shouldStop = engineReady && ringbackTimer == nil
        lock.unlock()
        timer?.cancel()
        if shouldStop {
            player.stop()
        }
    }

    /// 停止呼出等待提示音（收到远端音频或通话结束/接通时调用）。
    func stopRingback() {
        lock.lock()
        let timer = ringbackTimer
        ringbackTimer = nil
        let shouldStop = engineReady && incomingRingTimer == nil
        lock.unlock()
        timer?.cancel()
        if shouldStop {
            player.stop()
        }
    }

    /// 通话音频启动前彻底释放引擎，避免与通话引擎争夺蓝牙 AirPods 通道。
    func teardown() {
        lock.lock()
        let rb = ringbackTimer
        let ir = incomingRingTimer
        ringbackTimer = nil
        incomingRingTimer = nil
        let wasReady = engineReady
        engineReady = false
        lock.unlock()
        rb?.cancel()
        ir?.cancel()
        if wasReady {
            player.stop()
            engine.stop()
            engine.detach(player)
        }
    }

    private func ensureEngine() -> Bool {
        if engineReady {
            if !engine.isRunning { try? engine.start() }
            guard engine.isRunning, player.engine === engine else { return false }
            if !player.isPlaying { player.play() }
            return true
        }
        engine.attach(player)
        engine.connect(player, to: engine.mainMixerNode, format: format)
        do {
            try engine.start()
            guard engine.isRunning else { return false }
            player.play()
            engineReady = true
            return true
        } catch {
            return false
        }
    }

    private func scheduleBuffer(_ buffer: AVAudioPCMBuffer) {
        lock.lock()
        let ok = ensureEngine()
        lock.unlock()
        guard ok else { return }
        player.scheduleBuffer(buffer, completionHandler: nil)
    }

    private func makeToneBuffer(freqs: [Double], duration: Double, amplitude: Float) -> AVAudioPCMBuffer? {
        let count = AVAudioFrameCount(sampleRate * duration)
        guard let buf = AVAudioPCMBuffer(pcmFormat: format, frameCapacity: count) else { return nil }
        buf.frameLength = count
        guard let ch = buf.floatChannelData?[0] else { return nil }

        let fadeSamples = min(Int(sampleRate * 0.006), Int(count) / 2)
        let norm = amplitude / Float(max(1, freqs.count))
        for i in 0..<Int(count) {
            let t = Double(i) / sampleRate
            var sample: Double = 0
            for f in freqs {
                sample += sin(2.0 * .pi * f * t)
            }
            var env: Float = 1.0
            if i < fadeSamples {
                env = Float(i) / Float(fadeSamples)
            } else if i >= Int(count) - fadeSamples {
                env = Float(Int(count) - 1 - i) / Float(fadeSamples)
            }
            ch[i] = Float(sample) * norm * env
        }
        return buf
    }
}
