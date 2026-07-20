# HS Stream

HS Stream là ứng dụng Android TV/mobile dựa trên CloudStream, giữ hai nguồn tích hợp YANHH3D và KKPHIM, đồng thời hỗ trợ cài extension `.cs3` theo lựa chọn của người dùng.

## Phiên bản

- HS Stream `2.0.2` (`versionCode 9`).
- Nền CloudStream `v4.8.0`, commit `3796406e636356f556c16e04e1da4e37d6a19038`.
- Package Android: `com.hsplayer.app`.

## APK phát hành

- `app-arm64-v8a-release.apk`: Standard đầy đủ cho ARM64.
- `app-armeabi-v7a-release.apk`: Q10 Lite cho Movie Legend Q10.
- `app-x86_64-release.apk`: Standard đầy đủ cho x86_64.
- `app-release.apk`: Universal Standard.

Q10 Lite dùng giải mã phần cứng, mặc định 720p, cache video 64 MB và không khởi tạo Cast, Torrent hay dịch vụ tải offline. Máy chiếu Q10 phải cài bản `armeabi-v7a`.

## Nguồn và extension

- YANHH3D chỉ lấy 15 phim mới ở trang chủ; tìm kiếm và “xem tất cả” dùng phân trang; tập chỉ tải khi mở chi tiết.
- KKPHIM giữ tìm kiếm, phân trang và các server Vietsub/Lồng tiếng/Thuyết minh.
- Repository “Vietnamese Movie” được thêm sẵn từ `repo.json`, nhưng không plugin nào được tự động cài hay nạp lúc khởi động.
- `.cs3` là mã bên thứ ba chạy với quyền của ứng dụng. Chỉ cài extension từ nguồn tin cậy.

## Firebase

Ứng dụng dùng Firebase Auth/Firestore của dự án HS Stream cho đăng nhập, ghép thiết bị TV, lịch sử, cài đặt bỏ qua và metadata cập nhật. Quy tắc mẫu nằm tại `firestore.rules`; hãy kiểm tra kỹ trước khi triển khai.

YANHH3D dùng Supabase REST với anon/publishable key qua `HS_SUPABASE_URL` và `HS_SUPABASE_ANON_KEY`. Không đưa service-role key vào APK.

## Bản quyền

Đây là bản sửa đổi của [CloudStream](https://github.com/recloudstream/cloudstream), phát hành theo GNU GPL-3.0. Xem [LICENSE](LICENSE) và [MODIFICATIONS.md](MODIFICATIONS.md). HS Stream không sở hữu, lưu trữ hay tự động cài nội dung từ extension bên thứ ba.
