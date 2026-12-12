# Route A Plan: Local Wi-Fi / Hotspot UDP Audio Side-Channel

Context: [amirwmr/tether#109](https://github.com/amirwmr/tether/issues/109) (ZTE 7541N + iPhone 18 Pro Max + AirPods HFP coexistence).

## 1. Architecture & Design
- **Control plane & fallback remain on BLE (L2CAP / GATT)**: discovery, pairing, handshake, call signaling, and audio fallback when Wi-Fi is unavailable.
- **Media plane offloaded to UDP**: encrypted `AudioFrame` packets flow over UDP so 2.4 GHz BR/EDR HFP eSCO scheduling does not stall call audio or trigger BLE `0x08` supervision timeouts (especially over 5 GHz Wi-Fi / hotspot).
- **Independent keys & counters**: `SecureSession` on BLE uses strict sequential counters (`ctr == recvCounter`). Wi-Fi UDP uses a separate 32-byte master secret sent in `x.tether.wifi.offer` over the encrypted BLE control channel, deriving directional keys via `SHA-256(secret || "up")` and `SHA-256(secret || "down")` with monotonic replay protection (`ctr >= recvCounter` / `openLenient`).
- **Dual-mode network & IP change handling**:
  1. **ZTE as Hotspot (SoftAP)** + iPhone connected to it (`ap*` / `swlan*` / `softap*` / `wlan*` interfaces).
  2. **ZTE and iPhone on the same Wi-Fi router** (`wlan*` interface).
  - Android binds `DatagramSocket(0)` on `0.0.0.0`, enumerates all candidate non-loopback IPv4 addresses, monitors `ConnectivityManager` + 3s interface polling (to catch SoftAP IP changes), and pushes updated `x.tether.wifi.offer` messages.
  - Android dynamically updates `peerAddress = packet.socketAddress` on every authenticated UDP packet (supporting seamless IP roaming).
  - iOS probes all offered `ips` in parallel via `NWConnection`, locks onto the first responding peer, sends lightweight `0x02` keepalives, and uses `NWPathMonitor` to re-probe whenever the Wi-Fi/hotspot path changes.

## 2. Changes Included in This Branch (`feat/wifi-audio`)
- **Android**:
  - `android/app/src/main/java/app/tether/link/WifiAudioChannel.kt` (new)
  - `android/app/src/main/java/app/tether/link/Hub.kt` (start `WifiAudioChannel`, send `x.tether.wifi.offer` on establish / IP change, route downlink audio through Wi-Fi when active with BLE fallback)
- **iOS**:
  - `ios/TetherCore/Sources/TetherCore/WifiAudioTransport.swift` (new)
  - `ios/TetherCore/Sources/TetherCore/TetherLink.swift` (handle `x.tether.wifi.offer`, route uplink audio through Wi-Fi when active with BLE fallback, stop on `resetSession`)
  - `ios/Tether/Resources/Info.plist` (add `NSLocalNetworkUsageDescription`)

## 3. Next Steps on Mac
1. **Compile & unit test**:
   - `cd ios/TetherCore && swift test`
   - `cd android && ./gradlew :app:compileDebugKotlin :app:testDebugUnitTest`
   - Build & run iOS app in Xcode (`ios/Tether.xcodeproj` or `xcodegen` from `ios/project.yml` if needed).
2. **Add unit tests**:
   - Test `WifiOfferBody` JSON encode/decode and directional key derivation compatibility between Android and iOS.
   - Test `WifiAudioChannel.collectLocalIpv4s()` filtering.
3. **Device A/B verification (ZTE 7541N + iPhone + AirPods HFP)**:
   - Case A: ZTE + iPhone on same 5 GHz Wi-Fi router.
   - Case B: ZTE SoftAP hotspot + iPhone connected to ZTE.
   - Case C: Mid-call switch / fallback between Wi-Fi and BLE.
   - Compare `ingress gap`, `underruns`, `concealment`, and BLE `0x08` disconnects against baseline L2CAP.
