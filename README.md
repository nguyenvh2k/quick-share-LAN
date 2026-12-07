# QuickShare LAN

Ứng dụng Android thử nghiệm cho Vivo X200 Pro mini nội địa, không gọi Google Play Services.
Triển khai Kotlin riêng; Bada chỉ được tham khảo về kiến trúc và các giới hạn tương thích.
**Chưa xác nhận tương thích trên Vivo/OriginOS hoặc Quick Share gốc bằng thiết bị thật.**

## Phạm vi hiện tại

- Gửi và nhận tối đa 100 tệp mỗi phiên, khi hai thiết bị ở cùng Wi-Fi/LAN.
- Tìm và quảng bá thiết bị bằng Android NSD/mDNS.
- Phát BLE fast-init để đánh thức discovery của một số thiết bị Quick Share; đây không phải truyền tệp qua Bluetooth.
- UKEY2 P-256, xác nhận mã 4 số, SecureMessage AES-256-CBC + HMAC-SHA256.
- Đọc/ghi theo luồng, kiểm tra offset/kích thước/sequence và từ chối dữ liệu sai.
- Foreground service, tiến độ, hủy, giữ CPU trong lúc truyền và dừng khi mất Wi-Fi.
- Nhận tệp từ menu Chia sẻ của Android hoặc chọn nhiều tệp trong ứng dụng.
- Android 10+: lưu vào `Download/QuickShare`, chỉ công khai sau khi nhận đủ phiên.
- Android 9: lưu vào Downloads riêng của ứng dụng để tránh xin quyền truy cập bộ nhớ rộng.

Không có Wi-Fi Direct/hotspot bootstrap, truyền ngoài LAN, liên kết/QR, tài khoản/contacts-only,
truyền văn bản, chia sẻ thư mục hoặc tiếp tục phiên đã ngắt trong bản này.
Tệp đã nhận xong phiên vẫn được giữ nếu phía gửi mất kết nối sau xác nhận cuối.
Nếu tiến trình chết giữa phiên, các hàng MediaStore còn pending được dọn vào lần bật chia sẻ tiếp theo.

## Chạy trên Vivo X200 Pro mini

1. Cài APK debug: `app/build/outputs/apk/debug/app-debug.apk`.
2. Kết nối hai máy vào cùng mạng Wi-Fi; bật Bluetooth để giúp Quick Share gốc xuất hiện.
3. Mở app, bấm **Bật nhận & tìm thiết bị**. Cho phép thông báo và Bluetooth khi được hỏi.
   Từ chối Bluetooth vẫn cho phép discovery LAN nhưng có thể không thấy một số máy Quick Share gốc.
4. Trên thiết bị kia mở Quick Share, chọn chế độ nhận/hiển thị với mọi người.
5. Chọn tệp và thiết bị nhận. So sánh mã trên hai màn hình rồi đồng ý.
6. Khi không dùng nữa bấm **Dừng chia sẻ** hoặc dừng từ thông báo.

Nếu OriginOS ngắt phiên khi chuyển nền/tắt màn hình, kiểm tra cài đặt pin và quyền chạy nền
của ứng dụng trên chính bản ROM đang dùng. Chưa giả định một menu cài đặt cụ thể cho mọi OriginOS.
Wi-Fi khách/AP isolation hoặc mạng chặn multicast có thể làm discovery thất bại.
Không có ADB device hay emulator đã cấu hình trong phiên phát triển này.

## Build và kiểm thử

Yêu cầu JDK 21, Android SDK 36, Gradle Wrapper; bytecode ứng dụng và protocol nhắm Java 11.
`minSdk=28`, `targetSdk=36`. Cần Internet ở lần build đầu để tải công cụ/dependency.

```powershell
.\gradlew.bat :protocol:test :app:assembleDebug :app:lintDebug
```

Lõi JVM có các kiểm tra RFC 5869, điểm P-256 không hợp lệ, bản tin bị sửa/replay,
discovery UTF-8, tên tệp, giới hạn frame, từ chối nhận, file nguồn thiếu dữ liệu và phiên
truyền mã hóa loopback nhiều tệp (gồm tệp rỗng và tệp 3 MiB).
Loopback kiểm tra hai đầu dùng lõi này, **không thay thế kiểm thử liên thông với Quick Share gốc**.
Xem [checklist thiết bị thật](docs/DEVICE_TESTING.md).

## Cấu trúc và dependency

- `protocol/`: Kotlin/JVM, giao thức LAN, mật mã dùng JCA/JCE, socket và executor của JDK.
  Runtime dependency duy nhất ngoài Kotlin là `protobuf-javalite`.
- `app/`: Android NSD, BLE advertising, service, MediaStore và giao diện Compose.
  Bổ sung Coroutines Android; phần AndroidX/Compose giữ từ project ban đầu.
- Không dùng SDK Nearby/GMS, Retrofit, OkHttp, Hilt hoặc Room.
- Các lớp sinh từ schema có package `com.google.android.gms.nearby.sharing`;
  tên package này không có nghĩa là ứng dụng liên kết hoặc gọi GMS.

Schema Protobuf của Google được giữ nguồn và giấy phép, không tự viết lại định dạng nhị phân.
Xem [nguồn và giấy phép](THIRD_PARTY_NOTICES.md).

## Tài liệu đối chiếu

- [Bada architecture](https://github.com/kyujin-cho/Bada/blob/main/docs/architecture.md)
- [NearDrop protocol notes](https://github.com/grishka/NearDrop/blob/master/PROTOCOL.md)
- [Google UKEY2](https://github.com/google/ukey2)
- [Android local device transfer](https://developer.android.com/develop/background-work/background-tasks/data-transfer-options)

## Architecture

See [MVVM and protocol walkthrough](docs/ARCHITECTURE.md) for the package map, data flow and reading order.
