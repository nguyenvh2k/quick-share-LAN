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

## ADB (khi đã kết nối máy và bật USB debugging)

```powershell
adb devices
adb install -r app/build/outputs/apk/debug/app-debug.apk
adb logcat -c
adb shell am start -n me.meocoder.quickshare/.MainActivity
adb logcat -d -s AndroidRuntime ActivityManager NsdManager
```

Không ghi nội dung tệp hoặc khóa phiên vào log. Khi báo lỗi, kèm chiều truyền, bước cuối trên UI
và log hệ thống liên quan; loại bỏ thông tin cá nhân không cần thiết.
