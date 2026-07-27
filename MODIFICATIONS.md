# Thông báo sửa đổi

HS Stream được fork từ CloudStream `v4.8.0` tại commit `3796406e636356f556c16e04e1da4e37d6a19038`.

## 2.0.2

- sửa YANHH3D đổi tên miền: mặc định dùng `.love`, tự kiểm tra/chuyển miền, nhận cấu hình công khai từ Supabase và viết lại URL `.ac` cũ;
- hiển thị nhãn tập trên poster YANHH3D từ `movies.ep_text`, có đối chiếu tiêu đề không dấu và cache dữ liệu Supabase;
- thêm tùy chọn bật/tắt đồng hồ góc phải trong cài đặt trình phát, dùng `TextClock` không nhận focus/click;
- sửa KKPHIM theo endpoint chính thức, chặn phản hồi không phải JSON và tự dùng trang danh sách dự phòng khi API lỗi;
- thêm danh mục KKPHIM thuyết minh/lồng tiếng và tách định danh lịch sử của hai nguồn tích hợp;
- giải mã URL HLS/MP4 thật từ trang player bọc của YANHH3D;
- thêm lớp nhận dạng tương thích lúc nạp `.cs3` để extension CloudStream hoạt động trong package HS Stream;
- hiển thị đầy đủ plugin trong repository, bỏ hộp cảnh báo `.cs3` và giữ xác minh hash/kích thước;
- màn tài khoản chỉ hiện trạng thái đồng bộ và nút đăng xuất/ngắt liên kết sau khi đã đăng nhập;
- cập nhật toàn bộ launcher icon, sửa vùng an toàn adaptive icon và banner TV theo biểu tượng HS Stream mới.

## 2.0.1

- hoàn tất nhận dạng HS Stream, icon, deep link, thư mục dữ liệu và kênh thông báo riêng;
- tách YANHH3D và KKPHIM thành hai mục menu riêng bên dưới Trang chủ;
- cập nhật API KKPHIM, nhận đúng luồng HLS `.php` của YANHH3D;
- hỗ trợ URL repository chuyển hướng và xác minh/tải `.cs3` từ GitLab;
- đóng màn hình tài khoản ngay sau khi đăng nhập thành công và đồng bộ lịch sử.

Các sửa đổi chính:

- đổi package phát hành thành `com.hsplayer.app`, phiên bản `2.0.0` (`7`);
- tích hợp YANHH3D và KKPHIM dưới dạng `MainAPI`;
- thêm repository Vietnamese Movie và xác minh kích thước/SHA-256 của `.cs3`;
- chỉ nạp extension theo nhu cầu, giữ Safe Mode khi extension lỗi;
- thêm Firebase Auth, ghép TV, Room/Firestore watch history và cài đặt bỏ qua theo phim;
- thay updater CloudStream bằng metadata Firestore và xác minh SHA-256 APK;
- thêm biến thể ARMv7 Q10 Lite cùng tối ưu Media3, bộ nhớ và D-pad;
- thêm màn chẩn đoán Q10.

Không có sự chứng thực chính thức từ dự án CloudStream hoặc các tác giả upstream.
