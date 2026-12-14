import Foundation
import SwiftUI
import TetherCore

struct MacCallItem: Identifiable, Equatable {
    let cid: String
    var num: String
    var name: String?
    var state: String
    var dir: String
    var elsewhere: Bool
    var id: String { cid }
}

@MainActor
final class MacPhoneModel: ObservableObject {
    @Published var hostInput = ""
    @Published var pairingCode = ""
    @Published var dialNumber = ""
    @Published var calls: [MacCallItem] = []
    @Published var muted = false
    @Published var logs: [String] = []

    let link = WifiControlLink()
    private let audio = MacCallAudio()

    init() {
        hostInput = link.store.lastHost ?? "192.168.43.1"
        link.onLog = { [weak self] line in
            self?.appendLog(line)
        }
        link.onAudioFrame = { [weak self] frame in
            self?.audio.receiveDownlink(frame)
        }
        link.onMessage = { [weak self] header, data in
            self?.handleMessage(header, data: data)
        }
        link.startDiscovery()
    }

    func connectManual() {
        let code = pairingCode.trimmingCharacters(in: .whitespacesAndNewlines)
        link.connect(host: hostInput.trimmingCharacters(in: .whitespacesAndNewlines),
                     port: 49153,
                     pairingCode: code.isEmpty ? nil : code)
    }

    func connectDiscovered(_ ep: DiscoveredEndpoint) {
        let code = pairingCode.trimmingCharacters(in: .whitespacesAndNewlines)
        link.connect(endpoint: ep.endpoint, pairingCode: code.isEmpty ? nil : code)
    }

    func dial() {
        let num = dialNumber.trimmingCharacters(in: .whitespacesAndNewlines)
        guard !num.isEmpty else { return }
        struct DialBody: Encodable { let num: String }
        link.send(MsgType.callDial, DialBody(num: num))
        appendLog("[call] dialing \(num)")
    }

    func answer(_ cid: String) {
        struct CidBody: Encodable { let cid: String }
        link.send(MsgType.callAnswer, CidBody(cid: cid))
    }

    func reject(_ cid: String) {
        struct CidBody: Encodable { let cid: String }
        link.send(MsgType.callReject, CidBody(cid: cid))
    }

    func end(_ cid: String) {
        struct CidBody: Encodable { let cid: String }
        link.send(MsgType.callEnd, CidBody(cid: cid))
    }

    func takeAudio() {
        link.send(MsgType.callTake, Empty())
    }

    func toggleMute() {
        muted.toggle()
        audio.setMuted(muted)
        struct MuteBody: Encodable { let on: Bool }
        link.send(MsgType.callMute, MuteBody(on: muted))
    }

    private func handleMessage(_ h: MessageHeader, data: Data) {
        guard let obj = try? JSONSerialization.jsonObject(with: data) as? [String: Any],
              let b = obj["b"] as? [String: Any] else { return }
        switch h.t {
        case MsgType.callState:
            if let item = parseCall(b) {
                if item.state == "ended" {
                    calls.removeAll { $0.cid == item.cid }
                } else if let idx = calls.firstIndex(where: { $0.cid == item.cid }) {
                    calls[idx] = item
                } else {
                    calls.append(item)
                }
            }
        case MsgType.callList:
            if let arr = b["calls"] as? [[String: Any]] {
                calls = arr.compactMap(parseCall).filter { $0.state != "ended" }
            }
        case MsgType.audioStart:
            let rate = (b["rate"] as? Double) ?? 16_000
            appendLog("[audio] start @ \(Int(rate)) Hz")
            audio.start(sampleRate: rate) { [weak self] frame in
                self?.link.sendAudio(frame)
            }
        case MsgType.audioStop:
            appendLog("[audio] stop")
            audio.stop()
            muted = false
        case MsgType.error:
            appendLog("[err] \(b["msg"] ?? data)")
        default:
            break
        }
    }

    private func parseCall(_ d: [String: Any]) -> MacCallItem? {
        guard let cid = d["cid"] as? String, let state = d["state"] as? String else { return nil }
        return MacCallItem(
            cid: cid,
            num: (d["num"] as? String) ?? "",
            name: d["name"] as? String,
            state: state,
            dir: (d["dir"] as? String) ?? "",
            elsewhere: (d["elsewhere"] as? Bool) ?? false
        )
    }

    private func appendLog(_ s: String) {
        logs.append(s)
        if logs.count > 120 { logs.removeFirst(logs.count - 120) }
    }
}

@main
struct MacPhoneApp: App {
    @StateObject private var model = MacPhoneModel()

    var body: some Scene {
        WindowGroup("Tether Mac Phone") {
            ContentView(model: model)
                .frame(minWidth: 520, minHeight: 560)
        }
    }
}

struct ContentView: View {
    @ObservedObject var model: MacPhoneModel
    @ObservedObject var link: WifiControlLink

    init(model: MacPhoneModel) {
        self.model = model
        self.link = model.link
    }

    var body: some View {
        VStack(alignment: .leading, spacing: 14) {
            GroupBox("Wi-Fi / Hotspot Connection") {
                VStack(alignment: .leading, spacing: 8) {
                    HStack {
                        TextField("ZTE IP (e.g. 192.168.43.1)", text: $model.hostInput)
                            .textFieldStyle(.roundedBorder)
                        TextField("Pairing code (first time: tether1:...)", text: $model.pairingCode)
                            .textFieldStyle(.roundedBorder)
                        if link.isConnected {
                            Button("Disconnect") { link.disconnect() }
                        } else {
                            Button("Connect") { model.connectManual() }
                                .buttonStyle(.borderedProminent)
                        }
                    }
                    HStack {
                        Circle()
                            .fill(link.isConnected ? Color.green : Color.orange)
                            .frame(width: 8, height: 8)
                        Text(link.statusText).font(.caption)
                        Spacer()
                        Text(link.wifiAudioActive ? "UDP Audio: Active" : "UDP Audio: Standby (TCP fallback)")
                            .font(.caption)
                            .foregroundStyle(link.wifiAudioActive ? .green : .secondary)
                    }
                    if !link.discovered.isEmpty {
                        HStack {
                            Text("Discovered:").font(.caption).foregroundStyle(.secondary)
                            ForEach(link.discovered) { ep in
                                Button(ep.name) { model.connectDiscovered(ep) }
                                    .font(.caption)
                            }
                        }
                    }
                }
                .padding(6)
            }

            if !model.calls.isEmpty {
                GroupBox("Active Calls") {
                    VStack(spacing: 8) {
                        ForEach(model.calls) { c in
                            HStack {
                                VStack(alignment: .leading) {
                                    Text(c.name ?? (c.num.isEmpty ? "Unknown" : c.num)).font(.headline)
                                    Text("\(c.state) · \(c.num)").font(.caption).foregroundStyle(.secondary)
                                }
                                Spacer()
                                if c.state == "ringing" {
                                    Button("Answer") { model.answer(c.cid) }
                                        .buttonStyle(.borderedProminent)
                                    Button("Decline") { model.reject(c.cid) }
                                } else {
                                    if c.elsewhere {
                                        Button("Take Audio") { model.takeAudio() }
                                    }
                                    Button(model.muted ? "Unmute" : "Mute") { model.toggleMute() }
                                    Button("Hang Up") { model.end(c.cid) }
                                        .tint(.red)
                                }
                            }
                        }
                    }
                    .padding(6)
                }
            }

            GroupBox("Dialer") {
                VStack(spacing: 8) {
                    HStack {
                        TextField("Phone number", text: $model.dialNumber)
                            .textFieldStyle(.roundedBorder)
                            .onSubmit { model.dial() }
                        Button("Call") { model.dial() }
                            .buttonStyle(.borderedProminent)
                            .disabled(!link.isConnected || model.dialNumber.trimmingCharacters(in: .whitespaces).isEmpty)
                    }
                    let rows = [["1", "2", "3"], ["4", "5", "6"], ["7", "8", "9"], ["*", "0", "#"]]
                    ForEach(rows, id: \.self) { row in
                        HStack(spacing: 8) {
                            ForEach(row, id: \.self) { key in
                                Button(key) { model.dialNumber += key }
                                    .frame(maxWidth: .infinity)
                            }
                        }
                    }
                }
                .padding(6)
            }

            GroupBox("Log") {
                ScrollView {
                    LazyVStack(alignment: .leading, spacing: 2) {
                        ForEach(Array(model.logs.enumerated()), id: \.offset) { _, line in
                            Text(line).font(.system(.caption, design: .monospaced))
                        }
                    }
                    .frame(maxWidth: .infinity, alignment: .leading)
                }
                .frame(minHeight: 110)
            }
        }
        .padding()
    }
}
