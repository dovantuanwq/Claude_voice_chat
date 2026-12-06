# Claude Voice (Android)

Bong bóng nổi để **nói chuyện bằng giọng nói với app Claude chính thức** (cả Chat và Code) mà
không tốn usage của Voice mode: giọng nói được chuyển thành chữ ngay trên máy, gửi vào Claude
như tin nhắn thường, rồi câu trả lời được đọc to bằng giọng đọc Android. **Không dùng API, không tốn phí.**

## Tải APK
1. Vào tab **Actions** của repo → chọn lần build mới nhất (xanh ✅).
2. Kéo xuống **Artifacts** → tải `ClaudeVoice-apk` → giải nén → cài `app-debug.apk`.

Mỗi lần push code, GitHub tự build lại (miễn phí với repo public).

## Cài đặt lần đầu
1. Mở **Claude Voice** → cấp quyền micro, quyền hiển thị trên ứng dụng khác.
2. Bấm **Bật Trợ năng** → chọn *Claude Voice* → bật.
   Android 13+ nếu báo "Cài đặt bị hạn chế": Cài đặt › Ứng dụng › Claude Voice › ⋮ › *Cho phép cài đặt bị hạn chế*.
3. Cần có giọng tiếng Việt: Cài đặt › Chuyển văn bản thành giọng nói › Google › cài tiếng Việt.
4. Bấm **Bật bong bóng & mở Claude**.

## Sử dụng
| Chế độ | Thao tác |
|---|---|
| Giữ để nói | Giữ bong bóng → nói → thả ra để gửi |
| Nói liên tục | Chạm để bắt đầu; Claude đọc xong sẽ tự nghe tiếp. Giữ lâu hoặc nói "kết thúc hội thoại" để dừng |
| Ngắt lời | Chạm/giữ bong bóng khi Claude đang đọc (tự bấm nút Dừng của Claude để tiết kiệm usage) |

Màu bong bóng: xám = chờ, đỏ = đang nghe, cam = chờ Claude, xanh = đang đọc.

## Khi không hoạt động
App Claude có thể đổi giao diện. Mở Claude → kéo thông báo → bấm **Chụp UI** → quay lại Claude Voice →
**Sao chép cấu trúc màn hình** → gửi nội dung đó để chỉnh lại. Có thể sửa nhãn nút Gửi/Dừng ở mục *Nâng cao*.
