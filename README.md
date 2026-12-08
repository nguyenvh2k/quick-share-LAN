# QuickShare LAN

An experimental, independent Android client for the Quick Share (formerly Nearby Share)
protocol. It is built for devices without Google Play Services, primarily the
China-market Vivo X200 Pro mini, and makes no GMS calls.

The implementation is original Kotlin. [Bada](https://github.com/kyujin-cho/Bada) was used
only as a reference for architecture and interoperability constraints.

> **Status:** experimental. Interoperability with stock Quick Share has been verified only
> for a subset of scenarios (see [Compatibility](#compatibility)). Do not rely on it for
> important data.

## Features

- Send and receive up to 100 files per session.
- Discovery and advertising over Android NSD / mDNS on a shared Wi-Fi network.
- BLE fast-init advertising to wake the discovery of nearby stock Quick Share devices
  (signalling only; file content never travels over this channel).
- UKEY2 (P-256) key exchange, 4-digit confirmation code, and SecureMessage
  (AES-256-CBC + HMAC-SHA256).
- Streaming reads/writes with strict offset, size and sequence validation.
- Foreground service with progress, cancellation, CPU wake lock, and automatic stop
  when Wi-Fi is lost.
- Accepts files from the Android share sheet or the in-app multi-file picker.
- Storage: `Download/QuickShare` on Android 10+, published only after the whole session
  completes; app-specific Downloads on Android 9 (no broad storage permission).
- Pending MediaStore entries left by a killed process are cleaned up on the next start.
- Built-in diagnostic log viewer and export (Settings → Debug).

## Connection strategy

When sending, the app tries transports in this order:

1. **Wi-Fi LAN** — TCP to the address and port advertised over mDNS, using a socket bound
   to the selected Wi-Fi network. If the receiver also publishes a Bluetooth route, only one
   short round is attempted (≈3 s), because stock Xiaomi/Samsung receivers advertise a LAN
   port that silently drops inbound TCP. Peers whose port timed out go straight to
   Bluetooth for the rest of the session.
2. **Bluetooth Classic RFCOMM** — only when the receiver publishes its Classic address in
   the mDNS TXT record `b` or in a regular BLE advertisement. BLE private addresses and
   device names are never used to guess a Classic address.
3. **Wi-Fi Direct bandwidth upgrade** — after an RFCOMM session is established, the app
   requests a Wi-Fi Direct path and joins the receiver's group using the Android P2P
   credential API (API 29+). If the authenticated offer allows it, Nearby-layer encryption
   is disabled on the WPA2-protected group; the bootstrap channel always uses UKEY2.

For receiving, the app accepts TCP connections over LAN and runs an experimental BLE
receiver (FEF3 advertisement, GATT/Weave) that can host a Wi-Fi Direct group. The BLE
receiver requires extended-advertising support.

See [interoperability research](docs/QUICK_SHARE_INTEROP_RESEARCH.md) for details.

## Compatibility

| Scenario | Status |
|---|---|
| Vivo → Samsung (stock Quick Share) | Working: LAN fails fast, then Bluetooth → Wi-Fi Direct |
| Vivo → Xiaomi Pad 7 Pro (stock Quick Share) | Data transfer confirmed via Bluetooth → Wi-Fi Direct; end-of-session receipt under investigation |
| Samsung → Vivo (stock Quick Share) | Working (transport path not yet confirmed from logs) |
| Xiaomi Pad 7 Pro → Vivo | **Not working** — the stock sender never opens a connection to the app |
| PC → Vivo over LAN | Working |
| Vivo → PC over LAN | Working |

## Not supported

- Discovery outside a shared LAN (Wi-Fi Direct/hotspot bootstrap).
- Bandwidth upgrade before UKEY2 on protocol variants that require it.
- QR / account / contacts-only visibility.
- Text, links, folders, and resuming interrupted sessions.

Files that completed before a sender disconnects after the final confirmation are kept.

## Getting started

1. Install the debug APK: `app/build/outputs/apk/debug/app-debug.apk`.
2. Connect both devices to the same Wi-Fi network and enable Bluetooth.
3. Open the app and turn on the sharing switch next to the device name.
   Grant notification and Nearby devices permissions. Denying Bluetooth still allows
   LAN discovery, but some stock devices may not appear.
4. On the other device, open Quick Share and set visibility to *Everyone*.
5. Select files and a receiver, compare the confirmation code on both screens, and accept.
6. Turn the switch off, or tap **Dừng chia sẻ** (Stop sharing) in the notification, when done.

### Troubleshooting

- If OriginOS stops the session in the background or with the screen off, check the
  battery and background-activity settings for the app on your ROM.
- Guest Wi-Fi, AP/client isolation, or networks that block multicast can prevent discovery.
- Enable **Debug · Chi tiết lỗi** in Settings, reproduce the issue, then use
  **Chia sẻ file log** (Share log file). Logs
  contain local IP addresses and device details, but never file contents, codes or keys.

## Build and test

Requirements: JDK 21, Android SDK 36, Gradle Wrapper. App and protocol bytecode target
Java 11. `minSdk=28`, `targetSdk=36`. The first build needs Internet access to download
dependencies.

```powershell
.\gradlew.bat :protocol:test :app:testDebugUnitTest :app:assembleDebug :app:lintDebug
```

The JVM test suite covers RFC 5869 vectors, invalid P-256 points, tampered/replayed
messages, UTF-8 discovery records, file-name sanitising, frame limits, rejection flows,
truncated sources, BLE Weave framing, Wi-Fi Direct handoff, and encrypted loopback
multi-file transfers (including empty and 3 MiB files).

Loopback tests run both ends on this implementation and **do not replace interoperability
testing against stock Quick Share**. See the [device testing checklist](docs/DEVICE_TESTING.md).

## Project structure

- `protocol/` — pure Kotlin/JVM: wire protocol, cryptography via JCA/JCE, sockets and JDK
  executors. The only runtime dependency besides Kotlin is `protobuf-javalite`.
- `app/` — Android NSD, BLE, Bluetooth, Wi-Fi Direct, foreground service, MediaStore and
  the Compose UI. Uses Kotlin Coroutines; no Nearby/GMS SDK, Retrofit, OkHttp, Hilt or Room.

Generated protobuf classes live under the `com.google.android.gms.nearby.sharing` package
because the schemas are kept unmodified; this does not mean the app links to or calls GMS.
Google's schemas are retained with their original licence notices — see
[third-party notices](THIRD_PARTY_NOTICES.md).

See [Architecture](docs/ARCHITECTURE.md) for the package map, data flow and suggested
reading order.

## References

- [Bada architecture](https://github.com/kyujin-cho/Bada/blob/main/docs/architecture.md)
- [NearDrop protocol notes](https://github.com/grishka/NearDrop/blob/master/PROTOCOL.md)
- [Google UKEY2](https://github.com/google/ukey2)
- [Google Nearby Connections](https://github.com/google/nearby)
- [Android local device transfer](https://developer.android.com/develop/background-work/background-tasks/data-transfer-options)
