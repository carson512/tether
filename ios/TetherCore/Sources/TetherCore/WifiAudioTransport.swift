#if canImport(Network)
import Network
#endif
#if canImport(CryptoKit)
import CryptoKit
#else
import Crypto
#endif
import Foundation

public struct WifiOfferBody: Codable, Sendable {
    public var port: Int
    public var ips: [String]
    public var key: String
    public var gen: Int?
}

/// Optional local Wi-Fi / Hotspot UDP audio transport (Route A).
///
/// Probes all candidate IPv4 addresses offered by the Android bridge (covering both
/// SoftAP hotspot and shared Wi-Fi router modes), locks onto the first responding peer,
/// and monitors local network path changes to re-probe on Wi-Fi/hotspot switches.
public final class WifiAudioTransport: @unchecked Sendable {
    public static let offerType = "x.tether.wifi.offer"
    private static let probeChannel: UInt8 = 0x02
    private static let activeTimeout: TimeInterval = 5.0
    public private(set) var lastRoundTripMs: Int?

    private let queue: DispatchQueue
    private let onAudio: (AudioFrame) -> Void
    private let log: (String) -> Void

    private var sendKey: SymmetricKey?
    private var recvKey: SymmetricKey?
    private var sendCounter: UInt64 = 0
    private var recvCounter: UInt64 = 0

    private var offerPort: UInt16 = 0
    private var offerIps: [String] = []
    private var lastOfferKey = ""
    private var lastRxAt = Date.distantPast
    private var lastTxAt = Date.distantPast
    private var probeStartedAt = Date.distantPast
    private var keepalive: DispatchSourceTimer?
    private let idleSleep: Bool
    private var callActive: Bool

    #if canImport(Network)
    private var probes: [NWConnection] = []
    private var activeConn: NWConnection?
    private var pathMonitor: NWPathMonitor?
    private var lastInterfaceSignature = ""
    #endif

    public var isActive: Bool {
        #if canImport(Network)
        return activeConn != nil && sendKey != nil && Date().timeIntervalSince(lastRxAt) < Self.activeTimeout
        #else
        return false
        #endif
    }

    public init(queue: DispatchQueue, idleSleep: Bool = false, onAudio: @escaping (AudioFrame) -> Void, log: @escaping (String) -> Void) {
        self.queue = queue
        self.idleSleep = idleSleep
        self.callActive = !idleSleep
        self.onAudio = onAudio
        self.log = log
    }

    public func setCallActive(_ active: Bool) {
        #if canImport(Network)
        guard idleSleep, active != callActive else { return }
        callActive = active
        if active {
            if offerPort > 0 && !offerIps.isEmpty && sendKey != nil {
                startPathMonitorIfNeeded()
                startKeepaliveIfNeeded()
                startProbes()
            }
        } else {
            pauseTransport()
        }
        #endif
    }

    public func configure(_ offer: WifiOfferBody) {
        #if canImport(Network)
        guard offer.port > 0, offer.port <= 65535, !offer.ips.isEmpty,
              let master = Data(base64URL: offer.key), master.count == 32 else {
            if !offerIps.isEmpty || activeConn != nil { log("wifi audio disabled by offer") }
            stop()
            return
        }

        let keyChanged = offer.key != lastOfferKey
        if keyChanged {
            sendKey = SymmetricKey(data: Self.deriveDirectionKey(master: master, label: "up"))
            recvKey = SymmetricKey(data: Self.deriveDirectionKey(master: master, label: "down"))
            sendCounter = 0
            recvCounter = 0
            lastOfferKey = offer.key
        }

        offerPort = UInt16(offer.port)
        offerIps = offer.ips
        if callActive {
            startPathMonitorIfNeeded()
            startKeepaliveIfNeeded()
            startProbes()
        } else {
            pauseTransport()
        }
        #endif
    }

    private func pauseTransport() {
        #if canImport(Network)
        keepalive?.cancel()
        keepalive = nil
        pathMonitor?.cancel()
        pathMonitor = nil
        cancelConnections()
        lastInterfaceSignature = ""
        #endif
        lastRxAt = .distantPast
        lastTxAt = .distantPast
    }

    public func stop() {
        #if canImport(Network)
        keepalive?.cancel()
        keepalive = nil
        pathMonitor?.cancel()
        pathMonitor = nil
        cancelConnections()
        lastInterfaceSignature = ""
        #endif
        sendKey = nil
        recvKey = nil
        sendCounter = 0
        recvCounter = 0
        offerPort = 0
        offerIps = []
        lastOfferKey = ""
        lastRxAt = .distantPast
        lastTxAt = .distantPast
    }

    @discardableResult
    public func sendAudio(_ frame: AudioFrame) -> Bool {
        #if canImport(Network)
        guard isActive, let conn = activeConn else { return false }
        return sendPacket(channel: Proto.channelAudio, payload: frame.encoded(), over: conn)
        #else
        return false
        #endif
    }

    private static func deriveDirectionKey(master: Data, label: String) -> Data {
        var hasher = SHA256()
        hasher.update(data: master)
        hasher.update(data: Data(label.utf8))
        return Data(hasher.finalize())
    }

    #if canImport(Network)
    private func cancelConnections() {
        for p in probes { p.cancel() }
        probes.removeAll()
        activeConn?.cancel()
        activeConn = nil
        lastRoundTripMs = nil
    }

    private func startProbes() {
        cancelConnections()
        lastRxAt = .distantPast
        probeStartedAt = Date()
        guard offerPort > 0, let nwPort = NWEndpoint.Port(rawValue: offerPort) else { return }
        for ip in offerIps {
            let conn = NWConnection(host: NWEndpoint.Host(ip), port: nwPort, using: .udp)
            conn.stateUpdateHandler = { [weak self, weak conn] st in
                guard let self, let conn else { return }
                switch st {
                case .ready:
                    self.sendProbe(over: conn)
                case .waiting(let err):
                    self.log("wifi audio probe \(ip) waiting: \(err)")
                case .failed(let err):
                    self.log("wifi audio probe \(ip) failed: \(err)")
                default:
                    break
                }
            }
            receiveLoop(on: conn)
            conn.start(queue: queue)
            probes.append(conn)
        }
        log("wifi audio probing \(offerIps.joined(separator: ", ")):\(offerPort)")
    }

    private func sendProbe(over conn: NWConnection) {
        let ts = UInt64(Date().timeIntervalSince1970 * 1000)
        var payload = Data(capacity: 8)
        withUnsafeBytes(of: ts.bigEndian) { payload.append(contentsOf: $0) }
        _ = sendPacket(channel: Self.probeChannel, payload: payload, over: conn)
    }

    @discardableResult
    private func sendPacket(channel: UInt8, payload: Data, over conn: NWConnection) -> Bool {
        guard let sendKey, sendCounter < (1 << 32) else { return false }
        let ctr = sendCounter
        sendCounter += 1
        guard let record = try? SecureSession.seal(key: sendKey, ctr: ctr, plaintext: Data([channel]) + payload) else {
            return false
        }
        lastTxAt = Date()
        conn.send(content: record.encoded(), completion: .contentProcessed { _ in })
        return true
    }

    private func receiveLoop(on conn: NWConnection) {
        conn.receiveMessage { [weak self, weak conn] data, _, _, error in
            guard let self, let conn else { return }
            if let data, !data.isEmpty {
                self.handleDatagram(data, from: conn)
            }
            if error == nil, (self.activeConn === conn || self.probes.contains { $0 === conn }) {
                self.receiveLoop(on: conn)
            }
        }
    }

    private func handleDatagram(_ data: Data, from conn: NWConnection) {
        var reader = RecordReader()
        reader.append(data)
        guard let record = try? reader.next(), record.kind == RecordKind.sealed.rawValue else { return }
        let body = record.body
        guard body.count >= 8 + 16 + 1, let recvKey else { return }
        let ctr = body.readBE64(at: 0)
        guard ctr >= recvCounter else { return }
        let ct = body.subdata(in: (body.startIndex + 8)..<(body.endIndex - 16))
        let tag = body.suffix(16)
        let plain: Data
        do {
            let box = try AES.GCM.SealedBox(nonce: AES.GCM.Nonce(data: SecureSession.nonce(ctr)), ciphertext: ct, tag: tag)
            plain = try AES.GCM.open(box, using: recvKey, authenticating: SecureSession.aad(ctr))
        } catch {
            return
        }
        recvCounter = ctr + 1
        lastRxAt = Date()

        if activeConn !== conn {
            activeConn = conn
            for p in probes where p !== conn { p.cancel() }
            probes.removeAll()
            log("wifi audio active via \(conn.endpoint)")
        }

        let ch = plain[plain.startIndex]
        let payload = Data(plain.dropFirst())
        if ch == Self.probeChannel, payload.count == 8 {
            let sent = payload.readBE64(at: 0)
            let nowMs = UInt64(Date().timeIntervalSince1970 * 1000)
            if nowMs >= sent && nowMs - sent < 30_000 {
                lastRoundTripMs = Int(nowMs - sent)
            }
        } else if ch == Proto.channelAudio, let frame = AudioFrame.parse(payload) {
            onAudio(frame)
        }
    }

    private func startPathMonitorIfNeeded() {
        guard pathMonitor == nil else { return }
        let monitor = NWPathMonitor(requiredInterfaceType: .wifi)
        monitor.pathUpdateHandler = { [weak self] path in
            guard let self, !self.offerIps.isEmpty else { return }
            let sig = "\(path.status)-\(path.availableInterfaces.map { $0.name }.joined(separator: ","))"
            guard sig != self.lastInterfaceSignature else { return }
            self.lastInterfaceSignature = sig
            if path.status == .satisfied {
                self.log("wifi path changed (\(sig)), re-probing")
                self.startProbes()
            } else {
                self.cancelConnections()
            }
        }
        pathMonitor = monitor
        monitor.start(queue: queue)
    }

    private func startKeepaliveIfNeeded() {
        guard keepalive == nil else { return }
        let t = DispatchSource.makeTimerSource(queue: queue)
        t.schedule(deadline: .now() + 2, repeating: 2)
        t.setEventHandler { [weak self] in
            guard let self, !self.offerIps.isEmpty else { return }
            if let conn = self.activeConn {
                if Date().timeIntervalSince(self.lastTxAt) >= 1.8 {
                    self.sendProbe(over: conn)
                }
                if Date().timeIntervalSince(self.lastRxAt) >= Self.activeTimeout {
                    self.log("wifi audio timed out, re-probing")
                    self.startProbes()
                }
            } else if !self.probes.isEmpty {
                if Date().timeIntervalSince(self.probeStartedAt) >= Self.activeTimeout {
                    self.log("wifi audio probe stalled, restarting probes")
                    self.startProbes()
                } else {
                    for p in self.probes where p.state == .ready {
                        self.sendProbe(over: p)
                    }
                }
            }
        }
        t.resume()
        keepalive = t
    }
    #endif
}
