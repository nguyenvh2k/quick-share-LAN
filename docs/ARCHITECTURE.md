# Architecture

## Overview: MVVM + repository, two modules

The app follows Android's recommended layered MVVM architecture with manual constructor
injection. There is no Hilt/Koin and no per-button use-case classes. See
[Android architecture recommendations](https://developer.android.com/topic/architecture/recommendations).

```text
app/
  MainActivity.kt                  Android entry point: permissions, picker, intents, dialogs
  QuickShareApplication.kt         Process initialisation (diagnostic log)
  ui/home/
    QuickShareScreen.kt            Compose UI: renders state, emits callbacks, never calls the service
    HomeViewModel.kt               User actions, coroutines, read-only UI state
    DebugLogScreen.kt              Diagnostic log viewer
  ui/theme/                        Colours and typography
  model/TransferModels.kt          Peer, SelectedFile, TransferUi
  data/
    TransferRepository.kt          Contract used by the ViewModel
    AndroidTransferRepository.kt   Sends service commands, renames the device, selects files
    SelectedFileReader.kt          Reads ContentResolver metadata on Dispatchers.IO
    TransferStateStore.kt          Process-scoped internal StateFlow
    PeerConnector.kt               LAN TCP connection attempts and fast fallback policy
    DiagnosticLog.kt               Opt-in persistent diagnostic log and export
    OutgoingFileName.kt            Outgoing file-name normalisation
    discovery/
      LanDiscovery.kt              NSD advertising, browsing and resolution
      BleWakeSignal.kt             BLE fast-init wake-up advertisement
      BleReceiver.kt               FEF3 advertisement + GATT/Weave receiver
      BleSubscription.kt           CCCD notify/indicate parsing
      BluetoothFallback.kt         BLE route scanning and RFCOMM client
      WifiDirectClient.kt          Wi-Fi Direct group join/host for bandwidth upgrade
    storage/DownloadsSink.kt       MediaStore writes with commit/abort
  service/TransferService.kt       Owns sessions, sockets, notifications and wake locks
protocol/                          Standalone Kotlin/JVM module with no Android imports
```

**Command flow:**
`Activity/Screen → HomeViewModel → TransferRepository → foreground service → SharingSession`

**State flow:**
`Service/Discovery → TransferStateStore → Repository.state → ViewModel.uiState → Compose`

- State is collected with `collectAsStateWithLifecycle`. The ViewModel holds no
  Activity or Context; the repository uses the application context.
- The Activity builds a manual factory to inject the repository.
- The service outlives Activity recreation; sockets never live in the ViewModel.
- The store is a process-scoped internal singleton and does not persist history.
- App models use `Uri`/`Network` because this is an Android app; the protocol module stays
  pure JVM.
- `TransferService` still coordinates many Android resources. Extracting a session
  controller is a candidate refactor as transports grow.

## How a transfer works

1. **Discovery — `DiscoveryRecord`, `LanDiscovery`, BLE.** The receiver opens a TCP port and
   advertises it over mDNS. The sender resolves the address and port. `BleWakeSignal`
   broadcasts a wake-up hint; `BluetoothFallback` collects Classic routes published by peers.
2. **Connection — `PeerConnector`, `WireConnection`.** Each message is prefixed with a
   4-byte length; limits are checked before allocation. If LAN fails and the peer published
   a Bluetooth route, the session runs over RFCOMM instead.
3. **Handshake — `Handshake`, `Crypto`.** Both sides generate ephemeral P-256 keys. The client
   sends a SHA-512 commitment to its ClientFinish; the server returns its public key; the
   client sends ClientFinish. The server verifies the commitment, and both sides compute
   ECDH and hash the shared secret with SHA-256.
4. **Key derivation.** HKDF-SHA256 over the shared secret and transcript yields the auth
   string, the next secret, client/server D2D keys and per-direction AES/HMAC keys.
   `P256_SHA512` refers to the commitment hash, not every step.
5. **Confirmation.** The auth string is rendered as a 4-digit code that users compare on both
   devices. Discovery data and names do not prove identity; there is no account or contact
   certificate verification.
6. **Secure channel — `SecureCodec`.** AES-256-CBC encryption with HMAC-SHA256 authentication.
   The HMAC is verified before decryption and sequence numbers detect replay and reordering.
   Cryptographic primitives come from JCA/JCE; this project only composes them.
7. **Bandwidth upgrade — `SecurePipe`, `WifiDirectUpgrade`.** On Bluetooth/BLE sessions the
   peers negotiate a Wi-Fi Direct path (`UPGRADE_PATH_REQUEST/AVAILABLE`,
   `CLIENT_INTRODUCTION`, `LAST_WRITE_TO_PRIOR_CHANNEL`, `SAFE_TO_CLOSE_PRIOR_CHANNEL`) and
   switch sockets while preserving the crypto context and frame order.
8. **Transfer — `SharingSession`, `SecurePipe`.** Metadata exchange, consent, then 32 KiB
   chunks with ID/offset/size validation. A separate terminating chunk is sent per file and
   receipts are awaited. A reader thread and heartbeat keep the connection alive while
   waiting for the user.
9. **Storage — `DownloadsSink`.** Files are written as pending and published only when the
   whole session succeeds; cancellation or failure aborts them. UI throughput is sampled
   every 0.5 s.

## Suggested reading order

1. `model/TransferModels.kt` and `ui/home/QuickShareScreen.kt` — the UI state.
2. `HomeViewModel.kt`, `TransferRepository.kt`, `AndroidTransferRepository.kt` — user actions.
3. `service/TransferService.kt` — lifecycle and transport selection.
4. `protocol/SharingSession.kt` — the send/receive sequence.
5. `Handshake.kt` → `Crypto.kt` → `SecureCodec.kt` → `SecurePipe.kt` → `WireConnection.kt`.
6. `protocol/src/test/.../ProtocolTest.kt` — success and failure cases.

## Constraints

- No HTTP backend and no GMS calls.
- Architectural refactors must not change the wire format.
- Google's schemas stay unmodified in `protocol/src/main/proto`; generated packages are not
  renamed for cosmetic reasons. See [THIRD_PARTY_NOTICES.md](../THIRD_PARTY_NOTICES.md).
- Compatibility with every stock Quick Share build is not guaranteed; see
  [DEVICE_TESTING.md](DEVICE_TESTING.md).
