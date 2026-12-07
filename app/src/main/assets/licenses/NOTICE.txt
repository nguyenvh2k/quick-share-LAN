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
