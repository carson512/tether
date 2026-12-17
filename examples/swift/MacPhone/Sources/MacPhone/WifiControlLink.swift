import CryptoKit
import Foundation
import Network
import TetherCore

final class MacIdentityStore: IdentityStore {
    private let url = FileManager.default.homeDirectoryForCurrentUser.appendingPathComponent(".tether-mac.json")
    private var dict: [String: String]

    init() {
        dict = (try? JSONDecoder().decode([String: String].self, from: Data(contentsOf: url))) ?? [:]
    }

    private func save() {
        try? JSONEncoder().encode(dict).write(to: url)
    }

    func staticKey() -> P256.KeyAgreement.PrivateKey {
        if let h = dict["key"], let d = Data(hex: h), let k = try? P256.KeyAgreement.PrivateKey(rawRepresentation: d) {
            return k
        }
        let k = P256.KeyAgreement.PrivateKey()
        dict["key"] = k.rawRepresentation.hex
        save()
        return k
    }

    var peerKey: Data? {
        get { dict["peer"].flatMap { Data(hex: $0) } }
        set { dict["peer"] = newValue?.hex; save() }
    }

    var peerName: String? {
        get { dict["name"] }
        set { dict["name"] = newValue; save() }
    }

    var peripheralID: UUID? {
        get { dict["pid"].flatMap(UUID.init) }
        set { dict["pid"] = newValue?.uuidString; save() }
    }

    var lastHost: String? {
        get { dict["host"] }
        set { dict["host"] = newValue; save() }
    }
}

struct DiscoveredEndpoint: Identifiable, Hashable {
    let id: String
    let name: String
    let endpoint: NWEndpoint
}

/// Pure Wi-Fi (TCP control + UDP audio) Tether client for macOS.
final class WifiControlLink: ObservableObject {
    @Published var statusText = "Disconnected"
    @Published var isConnected = false
    @Published var wifiAudioActive = false
    @Published var wifiAudioRttMs: Int?
    @Published var discovered: [DiscoveredEndpoint] = []

    var onMessage: ((MessageHeader, Data) -> Void)?
    var onAudioFrame: ((AudioFrame) -> Void)?
    var onLog: ((String) -> Void)?

    let store = MacIdentityStore()
    private let queue = DispatchQueue(label: "tether.mac.wifi")
    private var browser: NWBrowser?
    private var conn: NWConnection?
    private var reader = RecordReader()
    private var handshake: CentralHandshake?
    private var session: SecureSession?
    private var keys: SessionKeys?
    private var awaitingFinish = false
    private var nextId = 1
    private var keepalive: DispatchSourceTimer?
    private var lastTarget: NWEndpoint?
    private var manualDisconnect = false
    private var reconnectTimer: DispatchSourceTimer?
    private var reconnectAttempts = 0

    private lazy var wifiAudio: WifiAudioTransport = WifiAudioTransport(
        queue: queue,
        idleSleep: true,
        onAudio: { [weak self] frame in
            self?.onAudioFrame?(frame)
        },
        log: { [weak self] msg in
            DispatchQueue.main.async {
                self?.onLog?("[udp] \(msg)")
                self?.wifiAudioActive = self?.wifiAudio.isActive ?? false
            }
        }
    )

    func startDiscovery() {
        queue.async { [self] in
            guard self.browser == nil else { return }
            let params = NWParameters.tcp
            params.includePeerToPeer = true
            let b = NWBrowser(for: .bonjour(type: "_tether._tcp.", domain: nil), using: params)
            b.browseResultsChangedHandler = { [weak self] results, _ in
                let items = results.compactMap { res -> DiscoveredEndpoint? in
                    guard case let .service(name, _, _, _) = res.endpoint else { return nil }
                    return DiscoveredEndpoint(id: name, name: name, endpoint: res.endpoint)
                }
                DispatchQueue.main.async { self?.discovered = items }
            }
            b.start(queue: self.queue)
            self.browser = b
        }
    }

    func connect(host: String, port: UInt16 = 49153, pairingCode: String? = nil) {
        let endpoint = NWEndpoint.hostPort(host: NWEndpoint.Host(host), port: NWEndpoint.Port(rawValue: port)!)
        store.lastHost = host
        connect(endpoint: endpoint, pairingCode: pairingCode)
    }

    func connect(endpoint: NWEndpoint, pairingCode: String? = nil) {
        queue.async { [self] in
            self.manualDisconnect = false
            self.reconnectAttempts = 0
            self.cancelReconnect()
            self.lastTarget = endpoint
            self.startConnection(to: endpoint, pairingCode: pairingCode)
        }
    }

    private func startConnection(to endpoint: NWEndpoint, pairingCode: String?) {
        disconnectNow(reason: "reconnecting", allowReconnect: false)
        let parsed = pairingCode.flatMap { PairingCode.parse($0.trimmingCharacters(in: .whitespacesAndNewlines)) }
        let peerStatic: Data
        let token: Data?
        if let parsed {
            peerStatic = parsed.peripheralKey
            token = parsed.token
            pendingPairKey = parsed.peripheralKey
            store.peerName = parsed.deviceName
        } else if let saved = store.peerKey {
            peerStatic = saved
            token = nil
            pendingPairKey = nil
        } else {
            setStatus("Need pairing code (tether1:...) for first connection", connected: false)
            return
        }

        let tcp = NWProtocolTCP.Options()
        tcp.noDelay = true
        let params = NWParameters(tls: nil, tcp: tcp)
        let c = NWConnection(to: endpoint, using: params)
        conn = c
        reader = RecordReader()
        handshake = CentralHandshake(staticKey: store.staticKey(), peerStatic: peerStatic, token: token)
        awaitingFinish = false
        setStatus("Connecting...", connected: false)

        c.stateUpdateHandler = { [weak self] st in
            guard let self, self.conn === c else { return }
            switch st {
            case .ready:
                self.setStatus("Handshaking...", connected: false)
                if let hello = self.handshake?.hello().encoded() {
                    c.send(content: hello, completion: .contentProcessed { _ in })
                }
                self.receiveLoop(on: c)
            case .waiting(let err):
                self.disconnectNow(reason: "waiting: \(err.localizedDescription)", allowReconnect: true)
            case .failed(let err):
                self.disconnectNow(reason: "failed: \(err.localizedDescription)", allowReconnect: true)
            case .cancelled:
                break
            default:
                break
            }
        }
        c.start(queue: queue)
    }

    func disconnect() {
        queue.async { [self] in
            self.manualDisconnect = true
            self.reconnectAttempts = 0
            self.cancelReconnect()
            self.disconnectNow(reason: "disconnected", allowReconnect: false)
        }
    }

    private func disconnectNow(reason: String, allowReconnect: Bool = true) {
        keepalive?.cancel()
        keepalive = nil
        wifiAudio.stop()
        conn?.cancel()
        conn = nil
        session = nil
        handshake = nil
        keys = nil
        awaitingFinish = false
        reader = RecordReader()
        setStatus(reason, connected: false)
        DispatchQueue.main.async {
            self.wifiAudioActive = false
            self.wifiAudioRttMs = nil
        }
        if allowReconnect && !manualDisconnect && lastTarget != nil && store.peerKey != nil {
            scheduleReconnect()
        }
    }

    private func cancelReconnect() {
        reconnectTimer?.cancel()
        reconnectTimer = nil
    }

    private func scheduleReconnect() {
        cancelReconnect()
        guard let target = lastTarget else { return }
        let delay = min(15.0, pow(2.0, Double(min(reconnectAttempts, 4))))
        reconnectAttempts += 1
        setStatus("Reconnecting in \(Int(delay))s...", connected: false)
        let t = DispatchSource.makeTimerSource(queue: queue)
        t.schedule(deadline: .now() + delay)
        t.setEventHandler { [weak self] in
            guard let self, !self.manualDisconnect, self.conn == nil else { return }
            self.reconnectTimer = nil
            self.startConnection(to: target, pairingCode: nil)
        }
        reconnectTimer = t
        t.resume()
    }

    func setCallActive(_ active: Bool) {
        queue.async { [self] in
            self.wifiAudio.setCallActive(active)
            DispatchQueue.main.async {
                self.wifiAudioActive = self.wifiAudio.isActive
                self.wifiAudioRttMs = self.wifiAudio.lastRoundTripMs
            }
        }
    }

    func send<B: Encodable>(_ type: String, _ body: B) {
        queue.async {
            self.sendNow(type, body)
        }
    }

    func sendAudio(_ frame: AudioFrame) {
        queue.async {
            guard self.session != nil else { return }
            if self.wifiAudio.sendAudio(frame) { return }
            guard let session = self.session,
                  let r = try? session.seal(channel: Proto.channelAudio, frame.encoded()) else { return }
            self.conn?.send(content: r.encoded(), completion: .contentProcessed { _ in })
        }
    }

    private func sendNow<B: Encodable>(_ type: String, _ body: B) {
        guard let session, let conn else { return }
        let id = nextId
        nextId += 1
        guard let data = try? Control.encode(type, body, id: id, re: nil),
              let sealed = try? session.seal(channel: Proto.channelControl, data) else { return }
        conn.send(content: sealed.encoded(), completion: .contentProcessed { _ in })
    }

    private func receiveLoop(on c: NWConnection) {
        c.receive(minimumIncompleteLength: 1, maximumLength: 65536) { [weak self] data, _, isComplete, error in
            guard let self, self.conn === c else { return }
            if let data, !data.isEmpty {
                self.reader.append(data)
                self.drainRecords(on: c)
            }
            if isComplete || error != nil {
                self.disconnectNow(reason: error?.localizedDescription ?? "closed by peer")
                return
            }
            self.receiveLoop(on: c)
        }
    }

    private func drainRecords(on c: NWConnection) {
        do {
            while let rec = try reader.next() {
                try handleRecord(rec, on: c)
            }
        } catch {
            disconnectNow(reason: "protocol error: \(error)")
        }
    }

    private func handleRecord(_ rec: Record, on c: NWConnection) throws {
        if let hs = handshake, !awaitingFinish {
            let (s, fin) = try hs.receive(rec)
            session = s
            keys = hs.keys
            awaitingFinish = true
            c.send(content: fin.encoded(), completion: .contentProcessed { _ in })
            return
        }
        guard let session else { return }
        if awaitingFinish {
            guard let keys else { return }
            try CentralHandshake.verifyFinish(session, keys: keys, record: rec)
            if let peer = handshake?.mode == .pair ? nil : store.peerKey {
                _ = peer
            }
            if let peerStatic = handshakePeerStatic() {
                store.peerKey = peerStatic
            }
            handshake = nil
            awaitingFinish = false
            reconnectAttempts = 0
            cancelReconnect()
            setStatus("Connected (Wi-Fi TCP)", connected: true)
            startKeepalive()
            struct SyncBody: Encodable {
                let sms: Int64 = 0
                let calls: Int64 = 0
                let contacts = ""
                let codecs = ["opus", "pcmu"]
                let client: ClientInfo
                struct ClientInfo: Encodable { let kind = "mac"; let name: String }
            }
            let name = Host.current().localizedName ?? "Mac"
            sendNow(MsgType.sync, SyncBody(client: .init(name: name)))
            return
        }

        let (ch, payload) = try session.open(rec)
        switch ch {
        case Proto.channelControl:
            let h = try Control.header(payload)
            if h.t == MsgType.ping, let b = try? Control.body(PingBody.self, from: payload) {
                if let resp = try? Control.encode(MsgType.pong, b, id: nil, re: h.id),
                   let sealed = try? session.seal(channel: Proto.channelControl, resp) {
                    c.send(content: sealed.encoded(), completion: .contentProcessed { _ in })
                }
                return
            }
            if h.t == WifiAudioTransport.offerType {
                if let offer = try? Control.body(WifiOfferBody.self, from: payload) {
                    wifiAudio.configure(offer)
                    DispatchQueue.main.async {
                        self.wifiAudioActive = self.wifiAudio.isActive
                        self.wifiAudioRttMs = self.wifiAudio.lastRoundTripMs
                    }
                }
                return
            }
            DispatchQueue.main.async {
                self.wifiAudioActive = self.wifiAudio.isActive
                self.wifiAudioRttMs = self.wifiAudio.lastRoundTripMs
                self.onMessage?(h, payload)
            }
        case Proto.channelAudio:
            if let frame = AudioFrame.parse(payload) {
                onAudioFrame?(frame)
            }
        default:
            break
        }
    }

    private func handshakePeerStatic() -> Data? {
        // CentralHandshake retains peerStatic only when paired; store.peerKey is updated on successful pair.
        // We persist peerKey when pairing code was parsed before connect.
        return pendingPairKey ?? store.peerKey
    }

    private var pendingPairKey: Data?

    private func startKeepalive() {
        keepalive?.cancel()
        let t = DispatchSource.makeTimerSource(queue: queue)
        t.schedule(deadline: .now() + 15, repeating: 15)
        t.setEventHandler { [weak self] in
            guard let self else { return }
            self.sendNow(MsgType.ping, PingBody(ts: Int64(Date().timeIntervalSince1970 * 1000)))
            DispatchQueue.main.async {
                self.wifiAudioActive = self.wifiAudio.isActive
                self.wifiAudioRttMs = self.wifiAudio.lastRoundTripMs
            }
        }
        t.resume()
        keepalive = t
    }

    private func setStatus(_ text: String, connected: Bool) {
        DispatchQueue.main.async {
            self.statusText = text
            self.isConnected = connected
            self.onLog?("[link] \(text)")
        }
    }
}
