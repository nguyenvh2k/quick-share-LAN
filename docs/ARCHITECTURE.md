# Kiến trúc và cách đọc QuickShare

## Lựa chọn: MVVM + repository, hai module

Đây là MVVM theo hướng phân lớp của Android, dùng constructor injection thủ công.
Không thêm Hilt/Koin hoặc tạo một use case cho từng nút bấm.
Android khuyến nghị UI layer, data layer, ViewModel và luồng dữ liệu một chiều:
https://developer.android.com/topic/architecture/recommendations

```text
app/
  MainActivity.kt                  Điểm vào Android, permission, picker, intent, dialog
  ui/home/
    QuickShareScreen.kt            Compose: nhận state và callback, không gọi service
    HomeViewModel.kt               Thao tác người dùng, coroutine, state chỉ đọc
  ui/theme/                        Màu, typography
  model/TransferModels.kt          Peer, SelectedFile, TransferUi
  data/
    TransferRepository.kt          Hợp đồng cho ViewModel
    AndroidTransferRepository.kt   Gửi lệnh service, đổi tên, chọn file
    SelectedFileReader.kt          Đọc metadata từ ContentResolver trên Dispatchers.IO
    TransferStateStore.kt          StateFlow nội bộ sống theo tiến trình
    discovery/                     NSD và tín hiệu BLE
    storage/DownloadsSink.kt       MediaStore, commit/abort tệp
  service/TransferService.kt       Sở hữu phiên truyền, socket, thông báo và wake lock
protocol/                          Kotlin/JVM độc lập, không import Android
```

Luồng thao tác:
`Activity/Screen → HomeViewModel → TransferRepository → foreground service → SharingSession`.

Luồng cập nhật:
`Service/Discovery → TransferStateStore → Repository.state → ViewModel.uiState → Compose`.

State được thu thập bằng collectAsStateWithLifecycle. ViewModel không giữ Activity/Context.
Repository dùng application context. Activity tạo factory thủ công để inject repository.
Service tiếp tục tồn tại khi Activity bị tạo lại; không chuyển socket vào ViewModel.
Store hiện là singleton nội bộ theo tiến trình, không lưu lịch sử qua lần khởi động.
Model app có Uri/Network vì đây là ứng dụng Android; module protocol vẫn thuần JVM.
Service còn điều phối nhiều tài nguyên Android; có thể tách session controller khi thêm Wi-Fi Direct.

## Cơ chế truyền một tệp

1. **Tìm máy — DiscoveryRecord + LanDiscovery**: phía nhận mở TCP port và quảng bá mDNS.
   Phía gửi resolve địa chỉ/port. BleWakeSignal phát tín hiệu hỗ trợ đánh thức discovery;
   không dùng BLE để truyền nội dung file.
2. **Kết nối — WireConnection**: socket TCP, mỗi bản tin có prefix độ dài 4 byte.
   Kiểm tra giới hạn trước khi cấp phát để tránh nhận frame quá lớn.
3. **Bắt tay — Handshake + Crypto**: hai đầu tạo khóa P-256 tạm thời. Client gửi commitment
   SHA-512 của ClientFinish; server trả public key; client gửi ClientFinish.
   Server kiểm tra commitment, hai đầu tính ECDH rồi SHA-256 shared secret.
4. **Dẫn xuất khóa**: HKDF-SHA256 kết hợp shared secret và transcript, tạo auth string,
   next secret, khóa D2D cho client/server và khóa AES/HMAC cho từng chiều.
   P256_SHA512 dùng SHA-512 cho commitment, không có nghĩa mọi bước đều dùng SHA-512.
5. **Xác nhận**: auth string được chuyển thành mã 4 số. Người dùng so sánh mã ở hai thiết bị.
   Discovery/name không chứng minh danh tính. Chế độ này không có xác thực tài khoản/contacts.
6. **Kênh bảo mật — SecureCodec**: AES-256-CBC mã hóa, HMAC-SHA256 xác thực envelope.
   Kiểm HMAC trước giải mã và kiểm sequence number để phát hiện replay/sai thứ tự.
   Thuật toán mật mã do JCA/JCE thực hiện, code project điều phối đúng cấu trúc giao thức.
7. **Truyền — SharingSession + SecurePipe**: trao đổi metadata, chờ đồng ý, đọc file theo
   khối 32 KiB, kiểm tra ID/offset/kích thước. Gửi khối kết thúc riêng và chờ ACK.
   SecurePipe có luồng đọc và heartbeat, tránh treo kết nối khi đang chờ người dùng.
8. **Lưu — DownloadsSink**: tệp được đánh dấu pending, chỉ công khai khi phiên nhận đủ.
   Hủy/lỗi thì abort. Tốc độ UI tính số byte tiến triển trong khoảng lấy mẫu 0,5 giây.

## Thứ tự đọc mã

1. model/TransferModels.kt và ui/home/QuickShareScreen.kt để hiểu state.
2. HomeViewModel.kt, TransferRepository.kt, AndroidTransferRepository.kt để hiểu thao tác.
3. service/TransferService.kt để hiểu vòng đời.
4. protocol/SharingSession.kt để thấy quy trình gửi/nhận.
5. Handshake.kt → Crypto.kt → SecureCodec.kt → SecurePipe.kt → WireConnection.kt.
6. protocol/src/test/.../ProtocolTest.kt để đọc các trường hợp thành công và lỗi.

## Giới hạn

Đây vẫn là LAN, chưa có Wi-Fi Direct và chưa chứng minh tương thích mọi Quick Share gốc.
Refactor kiến trúc không thay đổi wire format. Không gọi backend HTTP hay GMS.
Các schema Google được giữ trong protocol/src/main/proto; không sửa package sinh tự động chỉ để
làm đẹp cây thư mục. Xem THIRD_PARTY_NOTICES.md và docs/DEVICE_TESTING.md.
