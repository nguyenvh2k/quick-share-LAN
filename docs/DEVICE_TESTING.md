# Device Testing

Primary device: Vivo X200 Pro mini (OriginOS). Do not mark a scenario as compatible until it
has been verified on real hardware. For every run, record: Android version, OriginOS build
number, peer model, peer Quick Share version, Wi-Fi/AP, and transfer direction.

## Test matrix

| Sender | Receiver | Network | Status |
|---|---|---|---|
| QuickShare LAN (Vivo) | Same app on another Android device | Same Wi-Fi | Not tested |
| Same app on another Android device | QuickShare LAN (Vivo) | Same Wi-Fi | Not tested |
| QuickShare LAN (Vivo) | Samsung stock Quick Share | Wi-Fi + Bluetooth | **Working** (Bluetooth → Wi-Fi Direct) |
| QuickShare LAN (Vivo) | Xiaomi Pad 7 Pro stock Quick Share | Wi-Fi + Bluetooth | Data transferred; final receipt under investigation |
| Samsung stock Quick Share | QuickShare LAN (Vivo) | Wi-Fi + Bluetooth | **Working** (transport path not yet confirmed from logs) |
| Xiaomi Pad 7 Pro stock Quick Share | QuickShare LAN (Vivo) | Wi-Fi + Bluetooth | **Failing** — no connection reaches the app |
| PC | QuickShare LAN (Vivo) | Same LAN | Working |
| QuickShare LAN (Vivo) | PC | Same LAN | Working |

Success with this app or NearDrop on both ends is not evidence of compatibility with stock
Google Quick Share or Quick Share for Windows. Contacts-only visibility is expected to be
rejected because the app has no account or contact certificates.

## Test procedure (per direction)

1. Check the receiver's visibility; start the app and confirm the device name appears.
2. Transfer a small image, an empty file, Vietnamese/emoji file names, duplicate names,
   and a large video.
3. Compare file sizes and SHA-256 on both ends; do not rely on the success message alone.
4. Compare the 4-digit code; test rejecting, waiting more than 90 s, and cancelling on each end.
5. Cancel mid-way through a large file and disconnect Wi-Fi: no partial file may become
   visible in Downloads.
6. Force-stop the process mid-session; restart and verify pending files are cleaned up.
7. Move to background, lock the screen, enable battery saver; record OriginOS behaviour and
   any required settings.
8. Deny notification/Bluetooth permissions and turn Bluetooth off, then retry over LAN; the UI
   must explain the limitation.
9. On guest Wi-Fi / AP isolation the app must report that no device is found or the
   connection failed — never success.
10. Stop sharing: the device must disappear from discovery and the service and BLE
    advertising must stop.

## Collecting diagnostics

### Without USB

1. Install the latest APK, open Settings (Cài đặt) and enable **Debug · Chi tiết lỗi**.
2. Toggle receiving off and on once so the address, port and NSD registration are logged.
3. Clear the log, reproduce the issue, then use **Chia sẻ file log** (Share log file) or
   **Lưu file log…** (Save log file) to Downloads. No broad storage permission or USB debugging is needed.
4. The export contains the app/Android version, network state, NSD/TCP/BLE/protocol events
   and exceptions. It never contains file contents, confirmation codes or session keys, but
   it does contain local IP addresses and device information.
5. While Debug is on, events are stored in app-private storage (two files of ~512 KiB each)
   and survive app restarts. Turn Debug off to stop logging.

The in-app **Xem log Debug** (Debug log) viewer shows the latest 250 events, updates live, and supports
long-press text selection. **Xóa log** (Clear log) deletes both stored files and the on-screen error
details. **Share** and **Save** always export the full stored log.

### With ADB

```powershell
adb devices
adb install -r app/build/outputs/apk/debug/app-debug.apk
adb logcat -c
adb shell am start -n me.meocoder.quickshare/.MainActivity
adb logcat -d -s AndroidRuntime ActivityManager NsdManager
```

When reporting an issue, include the direction, the last stage shown in the UI and the
relevant logs, and remove unnecessary personal information.

## Log milestones

### Receiving over LAN

Expect `LISTEN port=…`, `REGISTERED … port=…`, then `TCP ACCEPT`, `TCP REQUEST` and `STAGE`
events during the handshake. If only `LISTEN`/`REGISTERED` appear, no connection reached the
receiving socket; `FOUND`/`UPDATED`/`LOST` discovery lines say nothing about the handshake.
Probe connections without a request are handled separately and do not reserve a session.

### Sending

- `LAN TRY` / `LAN FAILED` record each IP, port, elapsed time, timeout and socket strategy
  (`network-factory`, `wifi-explicit-source`, `default-wifi`). The default route is used only
  when it is the selected Wi-Fi network; the app never routes over VPN or cellular.
- `LAN QUICK FALLBACK` / `LAN SKIPPED` mean the peer published a Bluetooth route and the app
  moved to Bluetooth early.
- `BT RFCOMM` is attempted only when the peer publishes a Classic address matching its
  endpoint ID via TXT or BLE. `BT FALLBACK SKIPPED` means no route was published.
- Wi-Fi Direct upgrade: `BWU REQUEST`, `BWU RX event=UPGRADE_PATH_AVAILABLE`,
  `BWU P2P JOIN requested`, `BWU P2P TCP CONNECTED`, `BWU COMPLETE medium=WIFI_DIRECT`.
- Completion: `PEER RESPONSE safeDisconnectVersion`, `TX FILE END`, `RX PAYLOAD`,
  `RECEIPT CONFIRMED` or `SESSION DRAIN CONFIRMED`, `RX DISCONNECTION`.

### Receiving over BLE

Expect `BLE RX ADVERTISE FEF3 status=0`, then `BLE RX GATT CONNECTED`, `BLE RX SLOT READ`,
`BLE RX SUBSCRIBE`, `BLE RX WEAVE OPEN`, `BLE RX CONNECTION_REQUEST`, UKEY2,
`BWU P2P HOST READY`, `BWU COMPLETE`, consent and file reception. Without
`GATT CONNECTED`, the stock sender never connected to the BLE receiver.

To isolate the BLE path, enable Settings → **Thử nhận từ tablet qua BLE** (Try receiving from tablet over BLE). This stops
LAN advertising and creates a new BLE endpoint named `BLE <device name>` so the tablet cannot
reuse a cached LAN endpoint. Close and reopen the Quick Share sheet on the tablet and select
the `BLE …` entry. Turn the option off to make the app discoverable to PCs over LAN again.

## Behaviour notes by version

- **0.11** — On Android 14+, `UPDATED` lines log IP, port and network; addresses are refreshed
  when the peer's receive screen reopens. Retries happen only before the handshake and
  re-resolve the address each time; data is never resent once a session has started.
- **0.13** — Diagnostic log export without USB.
- **0.15** — `ACCESS_LOCAL_NETWORK` removed. With target SDK 36, Android 17 grants LAN access
  implicitly through `INTERNET`; a dedicated permission is only required when targeting 37+.
- **0.16** — TXT `b` is parsed as Base64 of the colon-separated ASCII address (23 bytes,
  unpadded). Every send uses fresh positive payload IDs, and a fresh FE2C sender pulse.
- **0.17** — Session ACK (safe-disconnect v1) is distinguished from per-payload ACK (v6).
  Only an encrypted session ACK answering the app's own disconnect request, sent after all
  file terminators, counts as confirmation. Plain EOF, unsolicited ACKs and peer disconnect
  requests do not. If the TCP handshake hits EOF/timeout (10 s per read), Bluetooth may be
  tried before any metadata is sent; never after the secure phase starts.
- **0.18** — Debug log viewer.
- **0.19** — Android may throw `IOException: bt socket closed, read return: -1` instead of EOF.
  This is normalised only at a frame boundary on Bluetooth; mid-frame closure remains an error.
- **0.22** — Small plaintext `KEEP_ALIVE`/`DISCONNECTION` frames are recognised (per Google
  Nearby `BaseEndpointChannel`) and logged as `RX PLAINTEXT CONTROL`; plaintext payloads and
  receipts are never accepted.
- **0.23** — Wi-Fi Direct encryption mode negotiated in `CLIENT_INTRODUCTION` (see the
  [interop research](QUICK_SHARE_INTEROP_RESEARCH.md)). `DISCONNECTION` ACKs carry
  `request=true, ack=true`, and only unacknowledged requests are answered, avoiding ACK loops.
- **0.24** — BLE-only receive mode.
- **0.25** — The GATT characteristic advertises both Notify and Indicate (Google's
  `GNSPeripheralServiceManager` uses Indicate) and accepts CCCD values 00/01/02/03.

## Hardware results: BLE receiver (0.24–0.25)

| Log | Mode | Result |
|---|---|---|
| `quickshare-20261207-232744-aa7df9` (0.24) | BLE_ONLY | GATT connected, MTU 517, disconnected after 2 s; no slot read, CCCD write or Weave request |
| `quickshare-20261207-233151-50ee45` (0.25) | BLE_ONLY after switching | Same pattern; Indicate support made no observable difference |
| `quickshare-20261207-233408-c42abf` (0.25) | BLE_ONLY from cold start | Same pattern; restarting directly in BLE_ONLY did not help |

It is not yet known whether the central is the tablet or why it disconnects. Router,
encryption, MTU and Notify/Indicate have not been ruled in or out. Next step: inspect the
FEF3 service and characteristics from an independent central (e.g. nRF Connect on the
tablet) before shipping further speculative fixes.

Reference: [GNSPeripheralServiceManager.m](https://chromium.googlesource.com/external/github.com/google/nearby-connections/+/eff9d2d50b2fe13875a65792a12fce547ac42096/internal/platform/implementation/apple/Mediums/BLE/Sockets/Source/Peripheral/GNSPeripheralServiceManager.m)
