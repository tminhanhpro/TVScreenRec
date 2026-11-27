# TV ScreenRec

Quay video (kèm âm thanh hệ thống) và chụp ảnh màn hình cho Android TV / Android TV box (Android 9+).

**Android 10+**: ghi âm thanh hệ thống bình thường.  
**Android 9**: video + ảnh chạy bình thường; âm thanh hệ thống chỉ ghi được khi app được cài làm system app (box đã root, copy APK vào `/system/priv-app/`). Nếu không, app tự quay video không tiếng và báo lý do.

## Build APK bằng GitHub
1. Tạo repo mới trên GitHub, upload toàn bộ thư mục này (giữ nguyên `.github/workflows/build.yml`).
2. Vào tab **Actions** → workflow **Build APK** chạy tự động (hoặc bấm *Run workflow*).
3. Chạy xong, mở lần chạy đó → mục **Artifacts** → tải `TVScreenRec-apk` → giải nén lấy `app-debug.apk`.
4. Copy vào box (USB / adb install / app gửi file) rồi cài.

## Cách dùng
1. Mở app → cho phép quyền ghi âm khi được hỏi.
2. (Tuỳ chọn) *Chọn thư mục lưu*. Mặc định lưu vào `Movies/TVScreenRec` và `Pictures/TVScreenRec`.
3. Bấm *Cấp quyền quay/chụp màn hình* → OK (1 lần mỗi phiên).
4. Bấm *Bắt đầu quay* hoặc *Chụp ảnh màn hình*. Có hẹn giờ (mặc định 5 giây) để bạn bấm Home sang màn hình cần ghi.
5. Dừng quay: mở lại app → *Dừng quay*, hoặc nút "Dừng quay" trong thông báo, hoặc dùng *Tự dừng sau N phút*.

## Hạn chế
- Âm thanh hệ thống chỉ ghi được từ app cho phép (app chặn ghi như Netflix, nội dung DRM... sẽ im lặng/đen hình).
- Không chụp ảnh được trong lúc đang quay.
- Một số TV box (ROM tuỳ biến) không có hộp thoại cấp quyền quay màn hình hoặc bộ chọn thư mục.
