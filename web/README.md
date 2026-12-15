# HS Stream Web (Laravel 13 • Shared Hosting • 0% Node.js)

Phiên bản web xem phim **HS Stream** chạy thuần PHP/Laravel (không cần Node.js/Vite trên server), giao diện Dark Cinema phong cách RoPhim với điều hướng SPA không tải lại trang và đồng bộ tài khoản 2 chiều Firebase + Supabase cùng ứng dụng HS Stream trên Android & TV.

## Tính năng chính

- **Đa nguồn phim chất lượng cao**:
  - **KKPHIM**: Phát HLS trực tiếp và tự động lọc bỏ các đoạn quảng cáo chèn trong playlist `.m3u8`.
  - **YANHH3D**: Hoạt hình 3D với đầy đủ chất lượng `4K`, `4K-`, `1080`, `1080-`, `HD` cùng relay `/api/stream/seg.ts` xử lý segment `.png` ngụy trang MPEG-TS.
  - **NGUỒN C**: Tự động gộp server HLS sạch tương ứng khi có nguồn trùng trên KKPHIM, hoặc phát Embed dự phòng.
- **Tối ưu tốc độ & Trải nghiệm**:
  - Phân trang 28 phim/trang (4 hàng × 7 cột trên desktop), cache dữ liệu thuần mảng tương thích hoàn hảo File Cache Shared Hosting.
  - Tìm kiếm tức thì & trang `/tim-kiem` chia rõ theo từng nguồn (`KKPHIM`, `YANHH3D`, `NGUỒN C`).
  - Hỗ trợ **Bỏ qua giới thiệu** (Intro Skip) và **Bỏ qua quảng cáo** (Ad Skip `15s–90s`).
- **Thuyết minh & Phụ đề AI (Suri AI)**:
  - Kết nối Hugging Face Space (`hs-translator`), hỗ trợ chọn giọng đọc (VieNeu, Piper, Edge TTS, Clone), OCR Vietsub / Audio / nạp file `.srt,.vtt,.ass`, đồng thời tích hợp bộ bơm `hlsRelay` mượt mà qua trình duyệt và server.
- **Đồng bộ 2 chiều với App HS Stream**:
  - Đăng nhập Email/Mật khẩu hoặc Google dùng chung tài khoản Firebase Auth (`hs-stream`) & Supabase (`hs-account-sync`), đồng bộ Lịch sử xem, Yêu thích, Tủ phim và Ghép nối TV/Android Box bằng mã 6 số.

## Chạy thử Local

Yêu cầu PHP `>= 8.2` (cài extension `curl`, `mbstring`, `openssl`, `sqlite3`/`pdo_sqlite`).

```bash
cd web
composer install
cp .env.example .env
php artisan key:generate
php artisan serve --host=localhost --port=8080
```

> Lưu ý: Để sử dụng **Đăng nhập bằng Google**, hãy truy cập bằng `http://localhost:8080` (do Firebase mặc định cấp phép `localhost` thay vì `127.0.0.1`).

## Triển khai lên Shared Hosting (Không cần Node.js)

1. Nén/upload toàn bộ thư mục `web/` (kèm `vendor/` nếu host không có SSH chạy `composer install --no-dev --optimize-autoloader`).
2. Trỏ Document Root về `web/public/` (hoặc dùng sẵn file `web/.htaccess` ở thư mục gốc nếu host chỉ cho đặt vào `public_html`).
3. Tạo file `.env` từ `.env.example`, điền `APP_KEY` (hoặc chạy `php artisan key:generate --force`), cấu hình `APP_URL=https://ten-mien-cua-anh.com` và đặt `APP_DEBUG=false`, `APP_ENV=production`.
4. Cấp quyền ghi cho `storage/` và `bootstrap/cache/`.
5. Nếu dùng **Đăng nhập Google**, vào **Firebase Console → Authentication → Settings → Authorized domains** và thêm tên miền thật của website.

## Kiểm thử

```bash
php artisan test
```
