# Kiểm thử Vivo X200 Pro mini / OriginOS

Trạng thái: chưa chạy trên phần cứng. Không đánh dấu tương thích trước khi có kết quả.
Ghi phiên bản Android, OriginOS/build number, phiên bản Quick Share của máy đối diện,
mẫu máy, Wi-Fi/AP và chiều truyền cho từng lượt kiểm tra.

## Ma trận cần chạy

| Phía gửi | Phía nhận | Mạng | Trạng thái |
|---|---|---|---|
| QuickShare LAN trên Vivo | Cùng app trên Android khác | Cùng Wi-Fi | Chưa kiểm thử |
| Cùng app trên Android khác | QuickShare LAN trên Vivo | Cùng Wi-Fi | Chưa kiểm thử |
| Google Quick Share trên Android | QuickShare LAN trên Vivo | Cùng Wi-Fi | Chưa kiểm thử |
| QuickShare LAN trên Vivo | Google Quick Share trên Android | Cùng Wi-Fi + Bluetooth | Chưa kiểm thử |
| Quick Share Windows | QuickShare LAN trên Vivo | Cùng Wi-Fi | Chưa kiểm thử |
| QuickShare LAN trên Vivo | Quick Share Windows | Cùng Wi-Fi + Bluetooth | Chưa kiểm thử |

## Quy trình mỗi chiều

1. Kiểm tra chế độ hiển thị của phía nhận; bật app và xác nhận tên máy xuất hiện.
2. Truyền một ảnh nhỏ, tệp rỗng, tên tiếng Việt/emoji, nhiều tệp trùng tên, rồi video lớn.
3. So sánh kích thước và SHA-256 ở hai đầu; không chỉ dựa vào thông báo thành công.
4. So sánh mã 4 số; thử từ chối, chờ quá 90 giây và hủy trên mỗi đầu.
5. Hủy giữa file lớn và ngắt Wi-Fi: không có tệp dở bị công khai trong Downloads.
6. Buộc dừng tiến trình giữa phiên; bật lại app và kiểm tra dọn pending file.
7. Chuyển nền, khóa màn hình, bật tiết kiệm pin; ghi hành vi OriginOS và cài đặt cần thiết.
8. Từ chối quyền thông báo/Bluetooth, tắt Bluetooth và thử lại LAN; UI phải báo giới hạn.
9. Kiểm tra Wi-Fi khách/AP isolation: app báo không thấy máy hoặc lỗi kết nối, không báo hoàn tất.
10. Dừng chia sẻ: tên máy biến mất khỏi discovery, service và BLE advertising được dừng.

Từ chối contacts-only là giới hạn dự kiến vì bản này không có tài khoản/certificate liên hệ.
Không coi thành công với cùng app hoặc NearDrop là bằng chứng thay cho Google Quick Share/Windows.

## Kiểm tra hồi quy kết nối tablet (0.11)

- Trên Android 14+, kiểm tra Debug có dòng `UPDATED` ghi IP, port và network; để màn hình
  nhận Quick Share ở tablet đóng/mở lại và xác nhận địa chỉ/cổng mới được cập nhật.
- Gửi 10 lượt ảnh nhỏ tới Quick Share gốc trên Xiaomi và Samsung, rồi gửi nhiều tệp/video lớn.
  Ghi model, Android/One UI/HyperOS, phiên bản Quick Share và số lượt thành công.
- Khi cổng nhận hết hiệu lực, app chỉ thử lại trước khi bắt tay/gửi tệp, lấy lại địa chỉ mỗi lượt.
  Không tự gửi lại sau khi phiên đã bắt đầu. Kiểm tra không tạo tệp trùng.
- Bấm Hủy trong lúc kết nối/thử lại: không mở tiếp socket và không báo hoàn tất.
- Trên Samsung kiểm tra đối chiếu mã, nhận đủ tệp và trạng thái cuối sau khi đóng phiên an toàn.
- Kiểm tra lại chiều gửi PC và chiều nhận từ Quick Share gốc. Bản này vẫn chỉ hỗ trợ LAN;
  chưa có BLE GATT/Wi-Fi Direct để vượt qua AP isolation hay cổng LAN không truy cập được.

## ADB (khi đã kết nối máy và bật USB debugging)

### Thử các đường kết nối (0.14+)

Bản 0.17 phân biệt ACK phiên (safe-disconnect v1) với ACK từng payload (v6).
Vì app công bố v1, peer v4 không bắt buộc gửi PAYLOAD_ACK. Chỉ chấp nhận ACK phiên
đã mã hóa để trả lời yêu cầu đóng do app gửi sau tất cả frame kết thúc tệp; EOF đơn thuần,
request đóng từ peer không có ACK, hay ACK không được yêu cầu đều không xác nhận thành công.
Lỗi/hủy tệp xuất hiện khi drain vẫn phải báo lỗi.
Nếu TCP đã mở nhưng bắt tay ban đầu bị EOF/timeout (10 giây mỗi lượt đọc), có thể thử
Bluetooth trước khi gửi metadata/tệp. Không tự thử lại khi đã sang pha bảo mật/chia sẻ tệp.

Bản 0.16 đọc thêm TXT `b` là Base64 của MAC dạng ASCII có dấu hai chấm (23 byte không padding).
Mỗi lần gửi cấp ID payload dương mới cho từng tệp và bản tin điều khiển, kể cả gửi lại
cùng tệp đã chọn; không dùng ID tệp ngẫu nhiên đã lưu trong UI cho nhiều phiên.
Khi gửi nhiều lần liên tiếp, mỗi phiên phát lại sender pulse FE2C với dữ liệu mới.
Kiểm tra log `PEER RESPONSE safeDisconnectVersion`, `TX FILE END`, `RX PAYLOAD`,
`RECEIPT CONFIRMED` và `RX DISCONNECTION` để phân biệt EOF trước/sau xác nhận.
Peer hỗ trợ safe-disconnect nhận yêu cầu sau frame tệp cuối, trước bước chờ receipt.
Peer phiên bản 0 không nhận yêu cầu đóng chủ động. Nếu thiếu receipt sau khi gửi hết dữ liệu,
app báo chưa xác nhận; không đánh dấu thành công và không tự gửi lại để tránh tệp trùng.

Bản 0.15 bỏ khai báo `ACCESS_LOCAL_NETWORK` đã thêm ở 0.14: project nhắm SDK 36,
Android 17 cấp quyền LAN ngầm qua `INTERNET`. Theo tài liệu Android, chỉ khai báo và xin
quyền LAN riêng khi chuyển target SDK lên 37+. Kiểm tra bản nâng cấp trên Vivo Android 17
phải đi qua `REGISTERED` thay vì `Missing local network permission`; log ghi rõ chế độ quyền.

- Bật Debug, tắt/bật nhận để cấp quyền Thiết bị ở gần mới, Bluetooth bật cả hai máy.
- Gửi Vivo → Quick Share gốc trên tablet. Log `LAN TRY`/`LAN FAILED` ghi rõ từng IP,
  cổng, thời gian và chiến lược: `network-factory`, `wifi-explicit-source`, `default-wifi`.
  Chỉ thử đường mặc định khi trùng mạng Wi-Fi đã chọn; không chuyển qua VPN/di động.
- Nếu tất cả LAN thất bại, chỉ thử `BT RFCOMM` khi tablet công bố MAC Classic phù hợp với
  endpoint ID qua TXT/BLE. `BT FALLBACK SKIPPED` nghĩa là không có tuyến được công bố.
  BLE fast advertisement hay địa chỉ riêng tư của advertiser không đủ để suy ra MAC Classic.
- Thử Bluetooth với ảnh nhỏ trước; chưa có chuyển tiếp Wi-Fi Direct nên tệp lớn có thể chậm.
  Không tự gửi lại khi đã bắt đầu handshake/truyền dữ liệu; Hủy phải đóng cả socket TCP và Bluetooth.
- Kiểm tra lại PC gửi/nhận và tablet → Vivo. Kiểm thử JVM dùng luồng mô phỏng RFCOMM,
  chưa thay cho kiểm tra Bluetooth/SDP trên phần cứng thật.

### Không dùng USB (0.13+)

1. Cài APK mới, mở Cài đặt và bật **Debug · Chi tiết lỗi**.
2. Tắt/bật nhận một lần để ghi lại địa chỉ, cổng và đăng ký NSD; thử gửi từ tablet tới app.
3. Ngay sau lỗi, vào Cài đặt → **Chia sẻ file log** để gửi `.txt`, hoặc **Lưu file log…**
   để chọn Downloads rồi đính kèm file. Không cần quyền bộ nhớ rộng hay USB debugging.
4. File gồm phiên bản app/Android, trạng thái mạng, sự kiện NSD/TCP/BLE/giao thức và ngoại lệ.
   Không ghi nội dung tệp, mã xác nhận hay khóa phiên. Log có IP nội bộ và thông tin thiết bị.
5. Khi Debug bật, sự kiện được ghi trong bộ nhớ riêng của app (tối đa hai file khoảng 512 KiB/file),
   giữ qua lần đóng/mở app; tắt Debug để dừng ghi. Xuất log cũng kèm trạng thái hiện tại.

Với bản 0.12, khi tablet gửi sang app, Debug phải có `LISTEN port=...`,
`REGISTERED ... port=...`, rồi `TCP ACCEPT`, `TCP REQUEST` và `STAGE` khi bắt tay.
Nếu chỉ có `LISTEN`/`REGISTERED` mà không có `TCP ACCEPT`, kết nối chưa đến socket nhận;
không suy ra lỗi bắt tay từ các dòng `FOUND`/`UPDATED`/`LOST` của discovery.
Kết nối thăm dò chưa có request được xử lý riêng, không chiếm phiên truyền.

```powershell
adb devices
adb install -r app/build/outputs/apk/debug/app-debug.apk
adb logcat -c
adb shell am start -n me.meocoder.quickshare/.MainActivity
adb logcat -d -s AndroidRuntime ActivityManager NsdManager
```

Không ghi nội dung tệp hoặc khóa phiên vào log. Khi báo lỗi, kèm chiều truyền, bước cuối trên UI
và log hệ thống liên quan; loại bỏ thông tin cá nhân không cần thiết.
## Trình xem log 0.18

Mở **Xem log Debug** trên trang chính hoặc trong **Cài đặt**. Màn hình riêng
hiện tối đa 250 sự kiện mới nhất ở trên, cập nhật khi có log mới và cuộn để đọc
các sự kiện cũ. Nhấn giữ một sự kiện để chọn văn bản.
Nút **Xóa log** xóa cả hai file log đang lưu và chi tiết lỗi/sự kiện trên giao diện;
các sự kiện mới tiếp tục được ghi nếu Debug đang bật. File xuất trước đó giữ nguyên.
**Chia sẻ** và **Lưu file** vẫn xuất toàn bộ log còn lưu, không chỉ phần đang xem.

## Đóng RFCOMM trên Android (0.19)

Android có thể ném `IOException: bt socket closed, read return: -1` thay cho EOF.
Chỉ chuẩn hóa dấu hiệu này khi bắt đầu đọc frame mới trên đường Bluetooth;
đóng giữa header/body hoặc lỗi khác vẫn là lỗi. Một EOF không tự xác nhận tệp:
vẫn cần ACK payload hoặc ACK kết thúc phiên đã thương lượng, sau khi gửi đủ dữ liệu.
Lỗi trong log 21:07:19 xảy ra sau `SESSION DRAIN CONFIRMED`; đây là sửa báo lỗi
sai cuối phiên, không phải sửa đường Wi-Fi hoặc thêm Wi-Fi Direct.

## BLE receiver / Wi-Fi Direct (0.21)

Trên Vivo bật Bluetooth và chia sẻ; Debug phải có `BLE RX ADVERTISE FEF3 status=0`.
Trên Xiaomi Pad 7 Pro quốc tế, đóng/mở lại picker Quick Share để lấy advertisement
mới. Khi chọn Vivo, các mốc mong đợi: `BLE RX GATT CONNECTED`, `BLE RX WEAVE OPEN`,
`BLE RX CONNECTION_REQUEST`, UKEY2, `BWU P2P HOST READY`, `BWU COMPLETE`, consent,
nhận đủ tệp. Native có thể tiếp tục chọn LAN khi LAN dùng được, đó vẫn là đường hợp lệ.
Thử từ chối mã, hủy khi chờ group, gửi hai lượt liên tiếp, tệp rỗng và tệp >3 MiB;
kiểm tra tệp mở được ở máy nhận, không chỉ dựa vào dòng thành công của sender.
Chưa có thiết bị Android/ADB nối trực tiếp để xác nhận các callback GATT/P2P thực tế.

## Kết quả phần cứng 0.21 / chẩn đoán 0.22

Log Vivo 22:55:34 xác nhận gửi sang Xiaomi Pad 7 Pro: RFCOMM -> Wi-Fi Direct
thành công trên 2462 MHz, giữ mã hóa; ghi đủ 2.197.574 byte trong khoảng 0,35 giây.
Đây là thời gian ghi dữ liệu phía gửi, không phải xác nhận tốc độ lưu tệp phía nhận.
Lỗi sau đó là parse SecureMessage ở bước chờ receipt. Chưa xác nhận tablet đã lưu tệp.

0.22 nhận diện riêng frame KEEP_ALIVE/DISCONNECTION plaintext nhỏ, canonical theo
khả năng tương thích được mô tả trong Google Nearby BaseEndpointChannel. Không
chấp nhận payload/receipt plaintext; ACK đóng phiên không xác thực không chứng
minh gửi thành công. Log sẽ ghi `RX PLAINTEXT CONTROL` kèm loại/flags hoặc
`RX INVALID SECURE ENVELOPE` kèm kích thước, không ghi dữ liệu/khóa/file content.

## Mode Wi-Fi Direct của Xiaomi (0.23)

Log 23:06:59 của 0.22 ghi offer `canDisableEncryption=true` và keepalive plaintext
liên tục sau handoff. 0.23 xác nhận chế độ này trong CLIENT_INTRODUCTION, rồi đổi
cả đọc/ghi socket mới theo mode đã thương lượng trên nhóm WPA2. Không tự đổi mode
khi giải mã lỗi; các kiểm thử plaintext ACK ngoài mode P2P vẫn phải thất bại.
Đồng thời DISCONNECTION ACK có request=true/ack=true, chỉ trả lời request chưa có
ack, tránh vòng ACK và đóng sớm. Cần kiểm tra lại ba tệp của người dùng và thử lượt
kế tiếp sau khi giao diện hai bên đã báo xong.

## Thử đường nhận BLE riêng (0.24)

Khi tablet thấy Vivo nhưng bấm gửi chỉ xoay, bật Debug và bật Cài đặt ->
"Thử nhận từ tablet qua BLE". Bật khả năng nhận của app. Đóng rồi mở lại bảng
Quick Share gốc trên tablet, chọn đúng **BLE V2419A** (hoặc BLE + tên đã đổi).
Chế độ này ngừng quảng bá LAN, tạo endpoint BLE mới với tên riêng để tránh
chọn lại endpoint LAN đang lưu trong cache. Bộ nhận TCP và tìm thiết bị gửi đi
vẫn hoạt động. Tắt chế độ để máy tính tìm app qua LAN như trước.

Xóa log trước phép thử. Các mốc cần đối chiếu: `RECEIVE MODE BLE_ONLY`,
`BLE RX ADVERTISE FEF3 status=0`, `BLE RX GATT CONNECTED`, `BLE RX SLOT READ`,
`BLE RX SUBSCRIBE`, `BLE RX WEAVE OPEN`, `BLE RX CONNECTION_REQUEST`.
Không có GATT CONNECTED nghĩa là chưa quan sát được tablet kết nối tới bộ nhận
BLE; không đủ bằng chứng kết luận lỗi giao thức hay router. Đây là phép thử
phân biệt đường kết nối, chưa xác nhận sửa được nhận từ Xiaomi trên phần cứng.

## GATT notification / indication (0.25)

Log `quickshare-20261207-232744-aa7df9` trên 0.24 xác nhận BLE_ONLY, quảng bá
thành công, GATT CONNECTED 23:27:36, MTU 517 rồi DISCONNECTED 23:27:38. Không
có đọc slot, ghi CCCD hay Weave request. Chưa biết central đó có chắc là tablet
và chưa quan sát được kết quả service discovery ở phía tablet.

Đối chiếu Google Nearby GNSPeripheralServiceManager: outgoing Weave dùng
CBCharacteristicPropertyIndicate. App trước đây chỉ công bố Notify và chỉ chấp
nhận CCCD 01 00. 0.25 công bố cả Notify/Indicate, chấp nhận đúng CCCD 00/01/02/03
với byte cao bằng 0, lưu riêng từng peer và gửi có xác nhận khi chọn Indicate.
Log thêm SERVICE READY và SUBSCRIBE mode=NOTIFY/INDICATE/BOTH. Đây là sửa sai
khả năng tương thích quan sát được trong code; chưa chứng minh là nguyên nhân
tablet ngắt. Cài bản mới, tắt/bật Bluetooth hai máy để tránh cache GATT cũ,
bật chế độ nhận BLE, chọn BLE V2419A rồi xuất log mới sau khi thử gửi.

Tham khảo: https://chromium.googlesource.com/external/github.com/google/nearby-connections/+/eff9d2d50b2fe13875a65792a12fce547ac42096/internal/platform/implementation/apple/Mediums/BLE/Sockets/Source/Peripheral/GNSPeripheralServiceManager.m

### Kết quả 0.25: 23:31:51

`quickshare-20261207-233151-50ee45` vẫn chỉ có GATT CONNECTED 23:31:42,
MTU 517 23:31:43, DISCONNECTED 23:31:44. Không có SLOT READ/SUBSCRIBE/WEAVE
OPEN. Bổ sung Indicate chưa đem lại tiến triển quan sát được. Không đủ bằng
chứng quy lỗi cho router, mã hóa, MTU hay Notify/Indicate.

Log cho thấy GATT được tạo lúc 23:31:28 ở LAN_AND_BLE, rồi đóng/tạo lại lúc
23:31:29 khi chuyển BLE_ONLY. Phép thử tiếp theo: giữ BLE_ONLY đã lưu, tắt nhận
rồi bật nhận để service khởi động trực tiếp trong BLE_ONLY; đóng/mở bảng chia
sẻ tablet và chọn đúng tên BLE. Điều này kiểm tra riêng ảnh hưởng đổi GATT
ngay sau quảng bá; chưa có bằng chứng cache GATT thực sự là nguyên nhân.

### Khởi động trực tiếp BLE_ONLY: 23:34:08

`quickshare-20261207-233408-c42abf` xác nhận STOP/START, khởi động BLE_ONLY
23:33:41, service ready và advertising thành công. Kết nối 23:33:57, MTU 517
23:33:58, ngắt 23:33:59; vẫn không có đọc/ghi GATT. Restart trong BLE_ONLY không
cải thiện. Chưa đủ thông tin phía app để biết central đã thấy service nào hoặc
vì sao ngắt. Bước tiếp theo cần quan sát service discovery từ central độc lập
(nRF Connect trên tablet), xác minh service FEF3 và các characteristic thực tế
qua kết nối không dùng Quick Share. Không phát hành APK đoán lỗi từ log này.
