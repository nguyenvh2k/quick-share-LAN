# Quick Share Interoperability Research

_Last updated: 2026-12-08_

**Test devices:** Vivo V2419A (Android 17; app targets SDK 36) and a global Xiaomi Pad 7 Pro
running stock Quick Share (HyperOS/GMS version unknown). Samsung stock Quick Share was
also tested as a receiver.

## Field observations

- **LAN to stock receivers times out.** TCP to the tablet's advertised port
  (`192.168.120.126:53601`) times out over both IPv4 and IPv6 with every socket strategy
  tried. A PC on Ethernet (`192.168.120.111`) can reach the Vivo's receiving port, so
  client-to-client unicast works on this network.
- The tablet's browser reports `ERR_ADDRESS_UNREACHABLE` for the Vivo's address. This is
  not sufficient to blame the router; no network capture from the tablet is available.
- **RFCOMM works.** 1,495,934 bytes in ~9.9 s (≈151 kB/s) before the Wi-Fi Direct upgrade
  was implemented.
- **RFCOMM → Wi-Fi Direct works (0.21+).** 2,197,574 bytes written in ~0.35 s on 2462 MHz.
- **Stock senders never connect to the app.** No `TCP ACCEPT` from the tablet appears in any
  recent log. Seeing the device name on the tablet does not prove it opened a LAN socket.
- Stock receivers publish TXT keys `b` (Classic Bluetooth address), `f`, `n` and `IPv4`.
  The app publishes only `n`.

## Sources reviewed

1. [Bada #256](https://github.com/kyujin-cho/Bada/issues/256): Vivo → Galaxy stuck on RFCOMM
   at ~140 kB/s. GMS may disable automatic bandwidth upgrade and wait for the sender to
   send `UPGRADE_PATH_REQUEST`. The first PKE frame does not close the upgrade window.
   This matched a gap in this app.
2. Google Nearby BWU [sequence](https://github.com/google/nearby/blob/main/connections/implementation/bwu_manager.h)
   and [implementation](https://github.com/google/nearby/blob/main/connections/implementation/bwu_manager.cc):
   `CLIENT_INTRODUCTION` on the new channel, `LAST_WRITE`/`SAFE_TO_CLOSE` on the old one,
   a final unencrypted goodbye, and an unchanged crypto context across the switch.
3. [Android Wi-Fi Direct](https://developer.android.com/develop/connectivity/wifi/wifi-direct):
   P2P APIs, Nearby Wi-Fi permission on Android 13+, Fine Location up to API 32.
4. [BLE receiver research](https://github.com/martinalderson/rquickshare/blob/feat/ble-receiver-connect-back/docs/BLE_RECEIVER_DISCOVERY.md)
   and the [Bada interop runbook](https://github.com/kyujin-cho/Bada/blob/main/docs/testing/interop-stock-quick-share-android.md):
   receiving from a stock sender over BLE requires an FEF3 advertisement plus a GATT/Weave
   socket; an FE2C fast-init advertisement alone only wakes discovery.
5. [Pixel Wi-Fi regression report](https://www.reddit.com/r/GooglePixel/comments/1p3320u/wifi_drooping_issues_after_installing_quick_share/)
   and [Google issue 462718926](https://issuetracker.google.com/issues/462718926): devices
   reportedly leave Wi-Fi when Quick Share opens. Unverified hypothesis for the Xiaomi Pad 7 Pro.
6. [Xiaomi: Pad 7 Pro supports Quick Share](https://www.mi.com/uk/support/faq/details/KA-544037/).

## Version history

### 0.20 — Sender RFCOMM → Wi-Fi Direct

- Advertise the correct capabilities and request the upgrade right after the secure channel
  is established, so group creation overlaps pairing and user confirmation.
- Queue offers that arrive during pairing and handle them before reading source files.
- Preserve keys and frame order; never disable encryption implicitly.
- If the group cannot be joined before `LAST_WRITE`, reject the offer and stay on Bluetooth.
  After `LAST_WRITE`, a handoff failure aborts the session; data is never resent automatically.
- Use the credential-connect API (API 29+); never tear down another app's P2P group; never log
  SSID or passphrase; enforce timeouts and cancellation.
- If the ROM drops the LAN while switching to P2P, keep the active session and stop the LAN
  receiver afterwards if the original network does not return.
- Loopback tests cover encryption order, interleaved PKE, offers during pairing, join failure,
  and channel loss after `LAST_WRITE`.

### 0.21 — BLE receiver

- Connectable FEF3 extended advertisement sharing the mDNS endpoint ID, a GATT advertisement
  slot, ToPeripheral/FromPeripheral characteristics and CCCD.
- Per-connection Weave v1 counters and reassembly, bounded queues, serialised notifications
  with timeouts. Framing follows the [Weave packet spec](https://github.com/google/nearby/blob/main/internal/weave/packet.h).
- The BLE socket must present a valid `CONNECTION_REQUEST` before a session is reserved;
  UKEY2, confirmation, consent and storage reuse the existing path.
- If the stock sender advertises `WIFI_DIRECT`, the receiver hosts a temporary group, sends the
  offer over the encrypted channel, verifies the client's endpoint on the new TCP connection,
  and switches channels with the same keys and sequence numbers.
- No Bada (GPLv3) code is included; reference files downloaded for reading stay in the build
  directory and are not packaged.

### 0.22 / 0.23 — Wi-Fi Direct encryption mode

The 0.22 log (23:06:59) showed `canDisableEncryption=true` in the offer received over the
encrypted RFCOMM channel, while 0.22 asked to keep Nearby encryption. After a successful
handoff the tablet sent plaintext `KEEP_ALIVE` frames while the app kept sending encrypted
frames — the whole channel's mode was mismatched.

0.23 confirms the capability in `CLIENT_INTRODUCTION` and switches to link-encrypted mode only
after `LAST_WRITE`/`SAFE_TO_CLOSE` on the newly joined, WPA2-protected group created from
authenticated credentials. If the offer does not allow it, Nearby encryption is kept. The mode
is never inferred from received plaintext frames, and plaintext ACKs outside the negotiated
mode are never treated as receipts.

### Unreleased (after 0.26) — Fast LAN fallback

Logs showed every send to Xiaomi/Samsung spending ~24 s on six 4-second LAN attempts before
falling back to Bluetooth. When the peer publishes a Bluetooth route, the app now tries a
single 1.5-second round on at most two addresses and remembers peers whose port timed out.
Sending to Samsung was confirmed working after this change.

## Open problem: receiving from stock senders

Stock Xiaomi/Samsung devices bootstrap over Bluetooth RFCOMM and then upgrade to Wi-Fi
Direct; they do not use LAN. As a receiver, the app currently offers:

- mDNS without TXT `b`,
- a BLE FEF3/GATT receiver (logs show the central connecting, negotiating MTU 517 and
  disconnecting after ~2 s without reading the slot or subscribing),
- no RFCOMM server.

Android does not expose the device's own Bluetooth address to regular apps, so the app
cannot publish TXT `b` automatically. Proposed next steps:

1. Run an insecure RFCOMM server on the `NearbySharing` service UUID.
2. Let the user enter the device's Bluetooth address (Settings → About phone → Status) and
   publish it in TXT `b` and the BLE advertisement.
3. Allow the receiver to host a Wi-Fi Direct upgrade on RFCOMM sessions (currently BLE only).
4. Inspect the GATT service from an independent central (e.g. nRF Connect) to understand
   why the stock sender disconnects.
