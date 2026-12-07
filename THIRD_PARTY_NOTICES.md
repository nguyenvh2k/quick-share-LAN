# Third-party provenance

Application and protocol Kotlin code in this project were implemented independently.
No Bada application/protocol source code is vendored.

## Protocol schemas

Seven unmodified Google LLC Protobuf schemas in `protocol/src/main/proto/` were obtained from
[NearDrop ProtobufSource](https://github.com/grishka/NearDrop/tree/add655c6c5a40b9ba03c0329b598f2817185f5a9/NearbyShare/ProtobufSource)
at revision `add655c6c5a40b9ba03c0329b598f2817185f5a9`:

- device_to_device_messages.proto
- offline_wire_formats.proto
- securegcm.proto
- securemessage.proto
- sharing_enums.proto
- ukey.proto
- wire_format.proto

Copyright 2020 Google LLC. Apache License 2.0; original notices are retained in each file.
The copied license is in `third_party/APACHE-2.0.txt` and packaged in APK assets.

## Runtime and build components

- AndroidX / Compose, Kotlin and kotlinx.coroutines: Apache License 2.0.
- Protocol Buffers Java Lite 3.25.5: BSD 3-Clause; see `third_party/PROTOBUF-LICENSE.txt`.
- Google protobuf Gradle plugin and protoc are build tools; generated Java sources are built from the above schemas.
- JUnit is used only for tests.

Dependency license texts/notices are also included in APK assets under `licenses/`.
Protocol behavior was checked against Google UKEY2 documentation/source and NearDrop protocol notes.
Bada architecture documentation was used as a reference for scope and interoperability risks.

Safe-disconnect capability versions were checked against Google's
[Nearby feature flag definitions](https://github.com/google/nearby/blob/main/connections/implementation/flags/nearby_connections_feature_flags.h)
(v1: safe disconnect; v6: payload acknowledgement). No implementation code is copied.

Wi-Fi Direct bandwidth-upgrade sequencing was checked against Google's
[BWU protocol description](https://github.com/google/nearby/blob/main/connections/implementation/bwu_manager.h),
Android's public Wi-Fi P2P API documentation, and the interoperability report
[Bada #256](https://github.com/kyujin-cho/Bada/issues/256). No Bada code is included
in the application or protocol modules.

Nearby BLE/Weave framing was independently implemented from Google's
[packet format](https://github.com/google/nearby/blob/main/internal/weave/packet.h),
advertisement formats, and the
[rquickshare interoperability description](https://github.com/martinalderson/rquickshare/blob/feat/ble-receiver-connect-back/docs/BLE_RECEIVER_DISCOVERY.md).
No third-party application implementation code is included.

Plaintext teardown/keepalive compatibility was checked against Google's
[BaseEndpointChannel](https://github.com/google/nearby/blob/main/connections/implementation/base_endpoint_channel.cc).
The app's independently implemented allowlist does not treat an unencrypted
acknowledgement as authenticated file confirmation.
