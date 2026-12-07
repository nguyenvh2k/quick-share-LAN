# Đối chiếu Quick Share — 2026-12-07

Thiết bị người dùng: Vivo V2419A / Android 17 (app target 36), Xiaomi Pad 7 Pro
quốc tế với Quick Share gốc. Chưa biết phiên bản HyperOS/GMS của tablet.

## Bằng chứng tại máy người dùng

- LAN tới tablet `192.168.120.126:53601` timeout ở cả IPv4/IPv6 với nhiều cách
  chọn socket. PC `192.168.120.111` dùng Ethernet kết nối được cổng nhận Vivo.
- Trình duyệt tablet báo `ERR_ADDRESS_UNREACHABLE` khi thử địa chỉ Vivo.
  Chưa đủ để quy lỗi cho router; chưa có log mạng từ tablet.
- RFCOMM thực sự gửi được: 1.495.934 byte trong khoảng 9,9 giây, xấp xỉ
  151 kB/s. Log hiện tại không có bước nâng đường truyền Wi-Fi.
- Chiều tablet -> Vivo chưa thấy TCP ACCEPT trong các lượt gần đây.
  Việc thấy tên thiết bị không chứng minh tablet đã mở socket LAN tới Vivo.

## Nguồn đã kiểm tra

1. [Bada #256](https://github.com/kyujin-cho/Bada/issues/256): Vivo -> Galaxy
   kẹt ở RFCOMM khoảng 140 kB/s. GMS có thể tắt tự nâng băng thông, chờ sender
   gửi UPGRADE_PATH_REQUEST. Mốc PKE đầu tiên không phải dấu hiệu hết cửa sổ
   nâng đường truyền. Đây là thiếu sót tương ứng được tìm thấy trong app này.
2. [Google Nearby BWU sequence](https://github.com/google/nearby/blob/main/connections/implementation/bwu_manager.h)
   và [implementation](https://github.com/google/nearby/blob/main/connections/implementation/bwu_manager.cc):
   CLIENT_INTRODUCTION trên kênh mới, LAST_WRITE/SAFE_TO_CLOSE trên kênh cũ,
   lời chào đóng cuối không mã hóa; giữ nguyên crypto context khi đổi kênh.
3. [Android Wi-Fi Direct](https://developer.android.com/develop/connectivity/wifi/wifi-direct):
   API P2P, quyền Nearby Wi-Fi trên Android 13+, Fine Location tới API 32.
4. [BLE receiver research](https://github.com/martinalderson/rquickshare/blob/feat/ble-receiver-connect-back/docs/BLE_RECEIVER_DISCOVERY.md)
   và [Bada interop runbook](https://github.com/kyujin-cho/Bada/blob/main/docs/testing/interop-stock-quick-share-android.md):
   nhận từ stock sender qua BLE cần FEF3 advertisement + GATT/Weave socket;
   fast-init FE2C đơn lẻ chỉ đánh thức discovery. App tới 0.20 chưa có bộ nhận đó.
5. [Reddit Pixel Wi-Fi regression](https://www.reddit.com/r/GooglePixel/comments/1p3320u/wifi_drooping_issues_after_installing_quick_share/)
   và [Google issue 462718926](https://issuetracker.google.com/issues/462718926):
   có báo cáo thiết bị rời Wi-Fi khi mở Quick Share. Đây là giả thuyết cần kiểm
   chứng trên tablet, không được coi là đã xác nhận cho Xiaomi Pad 7 Pro.
6. [Xiaomi xác nhận Pad 7 Pro có Quick Share](https://www.mi.com/uk/support/faq/details/KA-544037/).

## Thay đổi 0.20 và giới hạn

Thực hiện độc lập phần **sender RFCOMM -> Wi-Fi Direct**: quảng bá đúng khả năng,
yêu cầu nâng đường ngay sau phiên mã hóa để việc tạo group chạy song song với
ghép cặp/xác nhận, giữ các offer trong lúc ghép cặp và xử lý trước khi đọc file
nguồn. Giữ khóa/thứ tự frame; không tắt mã hóa. Nếu chưa gửi LAST_WRITE mà không
tham gia được group thì từ chối offer và tiếp tục Bluetooth. Sau LAST_WRITE,
lỗi chuyển kênh phải dừng phiên, không tự gửi lại dữ liệu.

Android dùng credential connect API 29+, không phá group P2P đã có của app khác,
không log SSID/passphrase, có thời hạn chờ và hủy. Nếu ROM làm rớt Wi-Fi LAN
trong lúc P2P chuyển mạng thì giữ phiên đang truyền; bộ nhận LAN được dừng sau
phiên nếu mạng cũ không trở lại. Cần bật lại chia sẻ trên mạng mới.

Các kiểm thử loopback kiểm tra thứ tự mã hóa, PKE xen kẽ, offer đến trong lúc
ghép cặp, join thất bại và đứt kênh sau LAST_WRITE. Chưa kiểm thử P2P trên Vivo
thật; không khẳng định tăng tốc trước khi log có `BWU COMPLETE medium=WIFI_DIRECT`.
0.20 chưa thêm chiều nhận BLE/GATT; nguyên nhân LAN hiện tại chưa được xác nhận.

## Bổ sung 0.21

Thêm connectable FEF3 extended advertisement với cùng endpoint ID như mDNS,
GATT advertisement slot, đặc tính ToPeripheral/FromPeripheral và CCCD. Mỗi kết
nối có riêng bộ đếm/ghép mảnh Weave v1 và hàng đợi bị chặn kích thước; notification
đi tuần tự và có timeout. Xử lý control INTRODUCTION và chỉ đưa dữ liệu đúng
service hash vào WireConnection. Mã ghép mảnh đối chiếu đặc tả
[Weave packet](https://github.com/google/nearby/blob/main/internal/weave/packet.h).

Socket BLE đi qua kiểm tra CONNECTION_REQUEST rồi mới giữ phiên nhận. UKEY2,
xác nhận mã, consent và lưu tệp dùng lại đường đã có. Nếu stock sender công bố
WIFI_DIRECT, Vivo thử tạo group tạm, cung cấp offer trên kênh mã hóa, kiểm tra
endpoint của client trên TCP mới, rồi đổi kênh giữ nguyên khóa/sequence.
Không phá group đang được app khác sử dụng. Xóa group/listener/socket khi hủy hoặc
kết thúc. Hai chiều vẫn cần kiểm thử phần cứng. Không hỗ trợ biến thể nâng đường
plaintext trước UKEY2 và không hứa tốc độ Wi-Fi nếu peer từ chối offer.

Không chép mã Bada (GPLv3) vào app; các file tham khảo tải để đọc nằm trong
thư mục build và không đóng gói. Mã triển khai dựa trên giao thức/API công khai.

## Kết quả 0.22 và sửa 0.23

Log 23:06:59 ghi `canDisableEncryption=true` trong offer được nhận qua kênh
RFCOMM mã hóa, nhưng 0.22 yêu cầu giữ Nearby crypto. Sau handoff thành công,
tablet gửi KEEP_ALIVE plaintext liên tục, trong khi app vẫn gửi frame mã hóa.
Không còn là trường hợp một frame đóng phiên bị xen kẽ: mode của cả kênh bị lệch.

0.23 xác nhận capability qua CLIENT_INTRODUCTION và chỉ đổi sang link-encrypted
mode sau LAST_WRITE/SAFE_TO_CLOSE trên nhóm Wi-Fi Direct mới được thiết lập bằng
credential đã xác thực. Wi-Fi Direct dùng WPA2/passphrase; frame trên socket mới
không bọc SecureMessage khi cả hai phía đã thương lượng như vậy. Nếu offer không
cho phép, giữ Nearby encryption. Không suy ra mode từ frame plaintext nhận được;
plaintext ACK ngoài mode đã thương lượng vẫn không được coi là receipt.
Kiểm thử cả hai mode, giữ hàng đợi PKE, nhiều keepalive và xác nhận cuối phiên.
