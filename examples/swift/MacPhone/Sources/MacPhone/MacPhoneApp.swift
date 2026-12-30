import AppKit
import Foundation
import SwiftUI
import TetherCore
import UserNotifications

struct MacCallItem: Identifiable, Equatable {
    let cid: String
    var num: String
    var name: String?
    var state: String
    var dir: String
    var elsewhere: Bool
    var connectedAt: Date?
    var id: String { cid }
}

@MainActor
final class MacPhoneModel: ObservableObject {
    @Published var hostInput = ""
    @Published var pairingCode = ""
    @Published var dialNumber = ""
    @Published var calls: [MacCallItem] = []
    @Published var sims: [SimInfo] = []
    @Published var selectedSub: Int?
    @Published var dialError: String?
    @Published var audioMetrics = MacAudioMetrics()
    @Published var muted = false
    @Published var logs: [String] = []

    let link = WifiControlLink()
    private let audio = MacCallAudio()
    private let tonePlayer = DialTonePlayer()
    private var userPickedSim = false
    private var statsTimer: Timer?
    private var notifiedRingingCids: Set<String> = []
    private let notifDelegate = IncomingCallNotificationDelegate()

    init() {
        hostInput = link.store.lastHost ?? "192.168.43.1"
        link.onLog = { [weak self] line in
            self?.appendLog(line)
        }
        audio.onLog = { [weak self] line in
            DispatchQueue.main.async { self?.appendLog(line) }
        }
        link.onAudioFrame = { [weak self] frame in
            self?.tonePlayer.stopRingback()
            self?.audio.receiveDownlink(frame)
        }
        link.onMessage = { [weak self] header, data in
            self?.handleMessage(header, data: data)
        }
        link.startDiscovery()
        setupNotifications()
        if link.store.peerKey != nil && !hostInput.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty {
            DispatchQueue.main.asyncAfter(deadline: .now() + 0.2) { [weak self] in
                guard let self, !self.link.isConnected else { return }
                self.connectManual()
            }
        }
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

    func markUserPickedSim() {
        userPickedSim = true
    }

    func pressKey(_ key: String) {
        tonePlayer.playKey(key)
        if let active = calls.first(where: { $0.state == "active" }) {
            struct DtmfBody: Encodable { let cid: String; let d: String }
            link.send(MsgType.callDtmf, DtmfBody(cid: active.cid, d: key))
        } else {
            dialNumber += key
        }
    }

    func dial() {
        let num = dialNumber.trimmingCharacters(in: .whitespacesAndNewlines)
        guard !num.isEmpty else { return }
        dialError = nil
        struct DialBody: Encodable { let num: String; let sub: Int? }
        link.send(MsgType.callDial, DialBody(num: num, sub: selectedSub))
        let simLabel = sims.first(where: { $0.sub == selectedSub })?.name ?? "default SIM"
        appendLog("[call] dialing \(num) (\(simLabel))")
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

    func handoffAudio(_ cid: String) {
        struct CidBody: Encodable { let cid: String }
        link.send(MsgType.callHandoff, CidBody(cid: cid))
        appendLog("[call] requested handoff to iPhone")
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
        case MsgType.status:
            if let st = try? Control.body(StatusBody.self, from: data) {
                sims = st.sims
                let validCurrent = selectedSub.map { sub in st.sims.contains(where: { $0.sub == sub }) } ?? false
                if !validCurrent || !userPickedSim {
                    selectedSub = st.sims.first(where: { $0.slot == 1 })?.sub
                        ?? st.defaultSub
                        ?? st.sims.first?.sub
                }
            }
        case MsgType.callDialed:
            let ok = (b["ok"] as? Bool) ?? false
            if !ok {
                let err = (b["err"] as? String) ?? "unknown error"
                dialError = err
                tonePlayer.stopRingback()
                appendLog("[call] dial failed: \(err)")
            }
        case MsgType.callState:
            if let item = parseCall(b, existing: calls.first(where: { $0.cid == (b["cid"] as? String) })) {
                if item.state == "ended" {
                    calls.removeAll { $0.cid == item.cid }
                    clearIncomingAlert(cid: item.cid)
                    tonePlayer.stopRingback()
                } else {
                    if let idx = calls.firstIndex(where: { $0.cid == item.cid }) {
                        calls[idx] = item
                    } else {
                        calls.append(item)
                    }
                    if item.state == "ringing" {
                        triggerIncomingAlert(for: item)
                    } else {
                        clearIncomingAlert(cid: item.cid)
                    }
                    if item.elsewhere {
                        tonePlayer.stopRingback()
                    } else if item.dir == "out" && (item.state == "dialing" || item.state == "connecting") {
                        tonePlayer.startRingback()
                    } else if item.state == "active" {
                        tonePlayer.stopRingback()
                    }
                }
            }
        case MsgType.callList:
            if let arr = b["calls"] as? [[String: Any]] {
                let old = calls
                calls = arr.compactMap { d in
                    parseCall(d, existing: old.first(where: { $0.cid == (d["cid"] as? String) }))
                }.filter { $0.state != "ended" }
                for c in calls where c.state == "ringing" {
                    triggerIncomingAlert(for: c)
                }
                let ringingIds = Set(calls.filter { $0.state == "ringing" }.map(\.cid))
                for stale in notifiedRingingCids.subtracting(ringingIds) {
                    clearIncomingAlert(cid: stale)
                }
                if !calls.contains(where: { $0.dir == "out" && ($0.state == "dialing" || $0.state == "connecting") }) {
                    tonePlayer.stopRingback()
                }
            }
        case MsgType.audioStart:
            let rate = (b["rate"] as? Double) ?? 16_000
            appendLog("[audio] start @ \(Int(rate)) Hz")
            link.setCallActive(true)
            tonePlayer.teardown()
            audio.start(sampleRate: rate) { [weak self] frame in
                self?.link.sendAudio(frame)
            }
            startStatsTimer()
        case MsgType.audioStop:
            appendLog("[audio] stop")
            link.setCallActive(false)
            tonePlayer.stopRingback()
            audio.stop()
            stopStatsTimer()
            muted = false
        case MsgType.error:
            appendLog("[err] \(b["msg"] ?? data)")
        default:
            break
        }
    }

    private func parseCall(_ d: [String: Any], existing: MacCallItem? = nil) -> MacCallItem? {
        guard let cid = d["cid"] as? String, let state = d["state"] as? String else { return nil }
        var connected = existing?.connectedAt
        if state == "active" {
            if let sinceMs = d["since"] as? Double {
                connected = Date(timeIntervalSince1970: sinceMs / 1000.0)
            } else if let sinceInt = d["since"] as? Int64 {
                connected = Date(timeIntervalSince1970: Double(sinceInt) / 1000.0)
            } else if connected == nil {
                connected = Date()
            }
        }
        return MacCallItem(
            cid: cid,
            num: (d["num"] as? String) ?? "",
            name: d["name"] as? String,
            state: state,
            dir: (d["dir"] as? String) ?? "",
            elsewhere: (d["elsewhere"] as? Bool) ?? false,
            connectedAt: connected
        )
    }

    private func startStatsTimer() {
        statsTimer?.invalidate()
        statsTimer = Timer.scheduledTimer(withTimeInterval: 0.5, repeats: true) { [weak self] _ in
            Task { @MainActor [weak self] in
                guard let self else { return }
                self.audioMetrics = self.audio.metrics()
            }
        }
    }

    private func stopStatsTimer() {
        statsTimer?.invalidate()
        statsTimer = nil
        audioMetrics = MacAudioMetrics()
    }

    private func setupNotifications() {
        guard Bundle.main.bundleIdentifier != nil else { return }
        let center = UNUserNotificationCenter.current()
        notifDelegate.onAnswer = { [weak self] cid in
            Task { @MainActor [weak self] in
                self?.answer(cid)
                NSApp.activate(ignoringOtherApps: true)
            }
        }
        notifDelegate.onDecline = { [weak self] cid in
            Task { @MainActor [weak self] in
                self?.reject(cid)
            }
        }
        notifDelegate.onOpen = {
            Task { @MainActor in
                NSApp.activate(ignoringOtherApps: true)
            }
        }
        center.delegate = notifDelegate
        let answerAct = UNNotificationAction(identifier: "ANSWER", title: "Answer", options: [.foreground])
        let declineAct = UNNotificationAction(identifier: "DECLINE", title: "Decline", options: [.destructive])
        let category = UNNotificationCategory(identifier: "INCOMING_CALL", actions: [answerAct, declineAct], intentIdentifiers: [])
        center.setNotificationCategories([category])
        center.requestAuthorization(options: [.alert, .sound]) { _, _ in }
    }

    private func triggerIncomingAlert(for call: MacCallItem) {
        guard !notifiedRingingCids.contains(call.cid) else { return }
        notifiedRingingCids.insert(call.cid)
        tonePlayer.startIncomingRing()
        NSApp.activate(ignoringOtherApps: true)

        guard Bundle.main.bundleIdentifier != nil else { return }
        let content = UNMutableNotificationContent()
        content.title = "Incoming Call"
        let who = (call.name?.isEmpty == false ? call.name : nil) ?? (call.num.isEmpty ? "Unknown" : call.num)
        content.body = call.num.isEmpty || who == call.num ? who : "\(who) (\(call.num))"
        content.categoryIdentifier = "INCOMING_CALL"
        content.userInfo = ["cid": call.cid]
        let req = UNNotificationRequest(identifier: "call-\(call.cid)", content: content, trigger: nil)
        UNUserNotificationCenter.current().add(req, withCompletionHandler: nil)
    }

    private func clearIncomingAlert(cid: String) {
        notifiedRingingCids.remove(cid)
        if !calls.contains(where: { $0.state == "ringing" }) {
            tonePlayer.stopIncomingRing()
        }
        guard Bundle.main.bundleIdentifier != nil else { return }
        UNUserNotificationCenter.current().removeDeliveredNotifications(withIdentifiers: ["call-\(cid)"])
    }

    private func appendLog(_ s: String) {
        logs.append(s)
        if logs.count > 120 { logs.removeFirst(logs.count - 120) }
    }
}

final class IncomingCallNotificationDelegate: NSObject, UNUserNotificationCenterDelegate {
    var onAnswer: ((String) -> Void)?
    var onDecline: ((String) -> Void)?
    var onOpen: (() -> Void)?

    func userNotificationCenter(_ center: UNUserNotificationCenter,
                                willPresent notification: UNNotification,
                                withCompletionHandler completionHandler: @escaping (UNNotificationPresentationOptions) -> Void) {
        completionHandler([.banner, .list])
    }

    func userNotificationCenter(_ center: UNUserNotificationCenter,
                                didReceive response: UNNotificationResponse,
                                withCompletionHandler completionHandler: @escaping () -> Void) {
        let cid = response.notification.request.content.userInfo["cid"] as? String
        switch response.actionIdentifier {
        case "ANSWER":
            if let cid { onAnswer?(cid) }
        case "DECLINE":
            if let cid { onDecline?(cid) }
        default:
            onOpen?()
        }
        completionHandler()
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
                        Text(wifiStatusLabel)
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
                    TimelineView(.periodic(from: .now, by: 1)) { ctx in
                        VStack(spacing: 8) {
                            ForEach(model.calls) { c in
                                HStack {
                                    VStack(alignment: .leading, spacing: 2) {
                                        Text(c.name ?? (c.num.isEmpty ? "Unknown" : c.num)).font(.headline)
                                        Text("\(callStatusText(c, now: ctx.date)) · \(c.num)")
                                            .font(.caption)
                                            .monospacedDigit()
                                            .foregroundStyle(.secondary)
                                    }
                                    Spacer()
                                    if c.state == "ringing" {
                                        Button("Answer") { model.answer(c.cid) }
                                            .buttonStyle(.borderedProminent)
                                        Button("Decline") { model.reject(c.cid) }
                                    } else {
                                        if c.elsewhere {
                                            Button("切到 Mac") { model.takeAudio() }
                                                .buttonStyle(.borderedProminent)
                                        } else {
                                            Button("切到 iPhone") { model.handoffAudio(c.cid) }
                                        }
                                        Button(model.muted ? "Unmute" : "Mute") { model.toggleMute() }
                                        Button("Hang Up") { model.end(c.cid) }
                                            .tint(.red)
                                    }
                                }
                            }
                            if model.audioMetrics.active {
                                HStack(spacing: 10) {
                                    Text("RX \(model.audioMetrics.rxFrames) · TX \(model.audioMetrics.txFrames)")
                                    Text("Jitter Buf \(model.audioMetrics.avgBufMs)/\(model.audioMetrics.targetMs) ms")
                                    Text("Up Backlog \(model.audioMetrics.upBacklogMs) ms")
                                    if model.audioMetrics.underruns > 0 {
                                        Text("Underrun \(model.audioMetrics.underruns)")
                                            .foregroundStyle(.orange)
                                    }
                                }
                                .font(.caption2)
                                .monospacedDigit()
                                .foregroundStyle(.secondary)
                                .frame(maxWidth: .infinity, alignment: .leading)
                            }
                        }
                    }
                    .padding(6)
                }
            }

            GroupBox("Dialer") {
                VStack(spacing: 8) {
                    if !model.sims.isEmpty {
                        HStack {
                            Text("SIM:").font(.caption).foregroundStyle(.secondary)
                            Picker("SIM", selection: Binding(
                                get: { model.selectedSub },
                                set: { newSub in
                                    model.selectedSub = newSub
                                    model.markUserPickedSim()
                                }
                            )) {
                                ForEach(model.sims) { sim in
                                    Text(simLabel(sim)).tag(Optional(sim.sub))
                                }
                            }
                            .pickerStyle(.segmented)
                            .labelsHidden()
                        }
                    }
                    HStack {
                        TextField("Phone number", text: $model.dialNumber)
                            .textFieldStyle(.roundedBorder)
                            .onSubmit { model.dial() }
                        if !model.dialNumber.isEmpty {
                            Button("⌫") { model.dialNumber.removeLast() }
                        }
                        Button("Call") { model.dial() }
                            .buttonStyle(.borderedProminent)
                            .disabled(!link.isConnected || model.dialNumber.trimmingCharacters(in: .whitespaces).isEmpty)
                    }
                    if let err = model.dialError {
                        Text("Dial failed: \(err)")
                            .font(.caption)
                            .foregroundStyle(.red)
                            .frame(maxWidth: .infinity, alignment: .leading)
                    }
                    let rows = [["1", "2", "3"], ["4", "5", "6"], ["7", "8", "9"], ["*", "0", "#"]]
                    ForEach(rows, id: \.self) { row in
                        HStack(spacing: 8) {
                            ForEach(row, id: \.self) { key in
                                Button(key) { model.pressKey(key) }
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

    private var wifiStatusLabel: String {
        if link.wifiAudioActive {
            if let rtt = link.wifiAudioRttMs {
                return "UDP Audio: Active (\(rtt) ms)"
            }
            return "UDP Audio: Active"
        }
        return "UDP Audio: Standby (TCP fallback)"
    }

    private func callStatusText(_ call: MacCallItem, now: Date) -> String {
        switch call.state {
        case "active":
            if let t = call.connectedAt {
                let sec = max(0, Int(now.timeIntervalSince(t)))
                return String(format: "%02d:%02d", sec / 60, sec % 60)
            }
            return "Active"
        case "dialing": return "Dialing..."
        case "connecting": return "Connecting..."
        case "ringing": return "Incoming"
        case "holding": return "On hold"
        default: return call.state
        }
    }

    private func simLabel(_ sim: SimInfo) -> String {
        let slot = "SIM\(sim.slot + 1)"
        let name = sim.name.isEmpty ? sim.carrier : sim.name
        return name.isEmpty ? slot : "\(slot) · \(name)"
    }
}
