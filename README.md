# QuickShare LAN

An experimental, independent Quick Share (Nearby Share) client for Android devices without
Google Play Services. Written in Kotlin; no GMS calls.

## Features

- Send and receive up to 100 files per session, with a 4-digit confirmation code.
- Discovery over mDNS and BLE; transfer over Wi-Fi LAN, or Bluetooth with a Wi-Fi Direct upgrade.
- UKEY2 (P-256) key exchange and AES-256-CBC + HMAC-SHA256 encryption.
- Files saved to `Download/QuickShare`, published only after the session completes.

## Compatibility

| Direction | Status |
|---|---|
| Vivo x200 Promini ↔ Samsung S22 (stock Quick Share) | Working |
| Vivo x200 Promini ↔ PC (stock Quick Share) | Working |
| Oppo Find X8 Ultra ↔ PC (stock Quick Share) | Working |
| Oppo Find X8 Ultra ↔  Xiaomi Pad 7 Pro (stock Quick Share) | Working |
| Vivo X200 Promini ↔ Redmi Note 10T (stock Quick Share) | Working |
| Vivo X200 Promini → Xiaomi Pad 7 Pro (stock Quick Share) | Files transferred; final receipt under investigation |
| Xiaomi Pad 7 Pro → Vivo X200 Promini | Not working |

## Usage

1. Connect both devices to the same Wi-Fi network and enable Bluetooth.
2. Open the app, turn on the sharing switch, and grant the requested permissions.
3. Select files and a receiver, then compare the code on both screens.

To report an issue, enable **Debug · Chi tiết lỗi** in Settings, reproduce it, and export
the log with **Chia sẻ file log**.

## Build

Requires JDK 21 and Android SDK 36 (`minSdk 28`, `targetSdk 36`).

```powershell
.\gradlew.bat :protocol:test :app:testDebugUnitTest :app:assembleDebug
```

## Documentation

- [Architecture](docs/ARCHITECTURE.md)
- [Device testing](docs/DEVICE_TESTING.md)
- [Interoperability research](docs/QUICK_SHARE_INTEROP_RESEARCH.md)
- [Third-party notices](THIRD_PARTY_NOTICES.md)
