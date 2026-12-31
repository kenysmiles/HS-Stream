# Thông báo sửa đổi

HS Stream được fork từ CloudStream `v4.8.0` tại commit `3796406e636356f556c16e04e1da4e37d6a19038`.

## Chưa phát hành (Chờ lệnh build APK)

- **Đúc sẵn trọn tập 0 giây chờ (Pre-Dub) trực tiếp từ App/TV/Máy chiếu**: thêm nút **“Đúc sẵn trọn tập 0s trên Server”** ngay trong bảng cài đặt **Suri AI** (`HsAiDubDialog`), gửi trực tiếp playlist `#EXTM3U` đã giải mã của cả tập (hỗ trợ cả nguồn Embed như **NGUONC** `streamc.xyz`) lên hàng đợi Server Hugging Face (`POST /api/predub/from-client`).
- **Tự động bơm ngầm cấp toàn ứng dụng (`HsAiPredubBackgroundBooster`)**: với đa số nguồn không khóa IP `.ts`, thoát hẳn App Server vẫn tự chạy tiếp đến 100%; nếu gặp CDN khóa cứng từng đoạn `.ts` theo IP thiết bị, App vẫn tiếp tục bơm ngầm phân đoạn lên Server ngay cả khi bấm Back thoát khỏi màn hình phát phim.

## 2.0.19

- **Chế độ Thuyết minh AI Studio & giọng đọc mượt mà**: giữ âm lượng phim gốc ổn định (không còn tự hạ/nâng theo từng câu), giới hạn độ giật tốc độ giữa các câu thoại liên tiếp (`lastAppliedCueSpeed`), thanh kéo chỉnh tốc độ đọc giọng AI (`0.8x–2.0x`) giữ nguyên cao độ có đồng bộ tài khoản, và thêm nhãn/bộ lọc **VieNeu LoRA 48k**.
- **Phân vai Đa Nhân Vật Tự Động (3–5 giọng trong `auto_multi`)**: cập nhật `isCueVoiceCompatible` hỗ trợ nhận và phát trọn vẹn toàn bộ dàn 3–5 vai Nam/Nữ phân theo nhân vật từ Server Hub.
- **Tùy chỉnh Phụ đề Vietsub AI (Web ↔ App ↔ TV/Máy chiếu)**: thêm 3 thanh kéo thân thiện điều khiển remote D-pad cho **Cỡ chữ phụ đề (`75%–160%`)**, **Vị trí Cao/Thấp (`2%–24%`)**, và **Độ đậm hộp che sub gốc (`30%–100%`)**, đồng bộ 2 chiều theo tài khoản (`fsc`, `sbot`, `sbgo`).
- **Tối ưu bộ nhớ đệm âm thanh trên ổ đĩa**: nâng giới hạn cache LRU lên **250 MB** (chuẩn) / **64 MB** (máy chiếu RAM thấp) để lưu trọn 2+ tập phim mà không tràn bộ nhớ, kèm tự dọn file `.tmp_*` lỗi cũ hơn 10 phút.

## 2.0.18

- nâng cấp trình phát WebView nguồn **NGUONC** (`embed*.streamc.xyz`) bằng `androidx.webkit` `DOCUMENT_START_SCRIPT` chạy xuyên suốt **mọi frame** (khung bọc ngoài, iframe `streamc.xyz` chéo tên miền và iframe quảng cáo Google IMA `imasdk.googleapis.com`):
  - diệt quảng cáo đa tầng mà không chạm tới bộ kiểm tra chống chặn quảng cáo của StreamC: cắt đoạn quảng cáo chèn giữa `#EXT-X-DISCONTINUITY` ngay trong `Blob` HLS, tua nhanh tắt tiếng `16x` + tự bấm `Bỏ qua quảng cáo` cho quảng cáo pre-roll/mid-roll trong JWPlayer và IMA iframe, ẩn banner/lớp phủ `<a target="_blank">` cướp click và tự đóng hộp thoại `"Đóng thông báo"`;
  - bắt trực tiếp playlist HLS đã giải mã AES-GCM (`#ENC-AESGCM` qua `SubtleCrypto.decrypt` / `stream-bootstrap`) và truyền thẳng sang **Suri AI (Vietsub & Thuyết minh)** kèm cầu nối lệnh 2 chiều `postMessage` (`play`/`pause`/`seek`/`volume`/`fetchBytes`) và bộ ánh xạ PTS `SourceBuffer`, khắc phục triệt để lỗi treo `"Đang đợi luồng phát từ trình phát WebView..."`.

## 2.0.17

- sửa lỗi màn hình đen và khóa chống chặn quảng cáo khi phát phim nguồn **NGUONC** (`embed*.streamc.xyz` như *High Card*) trên trình phát WebView (`HsEmbedPlayback`, `HsEmbedPlayerController`): bọc trang nhúng trong `<iframe referrerpolicy="origin" allowfullscreen>` chuẩn không gắn `sandbox`, không trả phản hồi rỗng `0 byte` cho script kiểm tra của StreamC (vẫn chặn 100% popup/nhảy trang ngoài), mở `MIXED_CONTENT_ALWAYS_ALLOW` cho luồng phân đoạn HLS và tự động ẩn thanh công cụ phía trên sau khi vào video.
- đồng bộ bộ giữ nhịp Thuyết minh AI (`HsAiNarrationController`) không bị treo chờ âm thanh tại các câu tĩnh / không có file đọc (`silentCue` / `audioUrl` rỗng).

## 2.0.16

- thêm nguồn **PHIM AI** (`daoanhtong.com`) tích hợp sẵn với 20 thể loại chuẩn, kệ **Hoàn Thành (FULL)**, tự động cập nhật phim mới qua RSS + Cloud Bootstrap mỗi 5 phút, phát trực tiếp luồng MP4 HD/SD + YouTube và hiển thị khung poster ngang `16:9` không bị cắt hình.
- thêm 3 kệ **Bảng Xếp Hạng** (`BXH Theo Tuần`, `BXH Theo Tháng`, `BXH Theo Năm`) chuẩn thuật toán `daoanhtong.com` và làm gọn toàn bộ nhãn thể loại (bỏ emoji).
- đồng bộ liên kết *Xem tiếp* chéo giữa Web (`phim.nasanivietnam.net`) và App/TV/Máy chiếu cho nguồn `PHIM AI` (`/phimai/<slug>` & `?series=...`), kèm gợi ý **Các phần liên quan** cho phim nhiều phần.
- thiết kế lại bảng cài đặt **Suri AI (Vietsub & Thuyết minh)** dạng thẻ 3 vùng có thanh nút cố định dưới đáy (`Quét lại` / `Hủy` / `Áp dụng`) luôn bấm được khi màn hình nằm ngang, tách rời công tắc Bật Thuyết minh và Bật Phụ đề, bộ chọn giọng `RecyclerView` tìm kiếm/lọc nhanh hỗ trợ kho **1.200+ giọng TikTok / CapCut Cloud TTS** (ưu tiên cụm máy chủ độ trễ thấp kèm tự động chuyển dự phòng).
- thiết kế lại **thanh công cụ phía trên khi xem nguồn Embed** gọn sạch với icon vector sắc nét, giới hạn vùng cuộn nút 66% không đè tiêu đề phim, sửa màu bấm trắng-trên-trắng và sửa nút Tải lại iframe.
- thêm tùy chọn nguồn dịch **"Quét chữ trên màn hình & dịch sang tiếng Việt"** (`ocr_translate`) kết hợp bộ lọc xưng hô/ngữ cảnh phim, kèm tối ưu chống mất đoạn và chống kẹt bộ đệm thuyết minh.

## 2.0.15

- sửa triệt để tình trạng **mất câu, mất chữ liên tục khi bật Thuyết minh AI trên máy chiếu 32-bit (`app-stable-standard-armeabi-v7a-release`)**:
  - bật lại bộ phát đôi ping-pong siêu nhẹ (`primaryPlayer` + `standbyPlayer`, tổng buffer audio `<= 256 KB`) kèm khóa `mediaId` / `playGeneration` trong `HsDubAudioPlayer` để loại bỏ hoàn toàn race callback `STATE_IDLE`/`STATE_ENDED` từ câu cũ làm ngắt/nhảy câu mới đang chuẩn bị;
  - thêm `50ms` tail drain khi đổi player để không cắt chữ cuối trên Audio HAL độ trễ cao của máy chiếu;
  - không còn gọi `MediaMetadataRetriever` đồng bộ trên Main Thread (cache/probe duration ở `Dispatchers.IO`), tăng tải audio song song trên máy chiếu từ `1` lên `2`, wake up phát/pre-stage ngay khi file tải xong, hạ tick về `80ms`, giới hạn tốc độ bắt kịp dịu hơn (`<= 1.42x`) để không nuốt chữ, và sửa chống lặp `audioUrl` theo cửa sổ thời gian (`<= 1.8s`).
- thêm **đồng bộ cài đặt Thuyết minh AI theo tài khoản** (`HsAiDubSettingsRepository` dùng chung bảng Supabase `skip_settings` với `HS-Phim-Web` qua khóa `__hs_aidub_v1__|<movieId>`, hỗ trợ cả tài khoản đăng nhập Firebase lẫn TV/máy chiếu ghép mã 6 số, tự khớp phim trùng nguồn `kkphim`/`nguonc`/`vsmov`).

## 2.0.14

- khắc phục triệt để tình trạng **thuyết minh AI bị mất chữ / mất vế câu** và **đang xem một lúc thì ngừng thuyết minh**:
  - đồng bộ nới ngưỡng bỏ câu ngắn giữa chuỗi đối thoại nhanh (`MAX_DRIFT_SEC = 8.5s`, chỉ bỏ khi backlog `>= 4` câu và quá `max(end + 4.8s, start + 6.2s)`);
  - sửa bộ hẹn giờ `safetyReleaseRunnable` trong `HsDubAudioPlayer` không cắt ngang cuối câu đang phát;
  - loại bỏ hiện tượng tự quét lại vùng OCR giữa tập làm mất 200+ câu thoại đã dịch, tự hồi phục đồng bộ delta (`sinceRev`/`knownUntil`) nếu thiếu câu chưa có audio, và đồng bộ `audioFilesByKey` với file cache trên đĩa (bảo vệ file mới dùng 15 phút, tự tải lại nếu file bị dọn).
- tối ưu mạnh và sửa lỗi **giật lag / thoát ứng dụng (crash / OOM)** trên **máy chiếu 32-bit (`app-stable-standard-armeabi-v7a-release`)** khi bật Thuyết minh AI (`HsDeviceProfile.isLowResourceDevice`):
  - tự động kích hoạt chế độ nhẹ cho thiết bị 32-bit ARM (`!Process.is64Bit()`) / RAM thấp dù cài bản `standard`;
  - chuyển tải lên HLS relay sang **ghi stream trực tiếp ra file tạm trên đĩa (`fetchAndNormalizeRelayBatchToFile` + `asRequestBody()`)**, triệt tiêu đỉnh RAM `35–60 MB` gây `OutOfMemoryError`;
  - thay `ExoPlayer` lồng tiếng bằng **1 player audio-only duy nhất** với `MediaCodecAudioRenderer` và buffer siêu nhẹ (`512 KB`, tắt `standbyPlayer` trên máy 32-bit);
  - tự động tắt `PreviewGenerator`, tắt tải trước tập tiếp theo ngầm, bỏ DSP PCM nặng (dùng volume native), hạ buffer video (`12 MB` / `720p` mặc định), giảm tần suất tick UI (`160ms` không tạo list rác) và tắt bóng mờ `12px` trên `HsAiOverlayView`.

## 2.0.13

- mở lại chế độ **Đa giọng tự động (Nam / Nữ)** (`auto_multi`) kèm tùy chọn riêng **Giọng Nam** và **Giọng Nữ** cho từng phim (`HsAiDubDialog`, `HsAiNarrationController`, `HsAiDubModels`, `HsAiDubPreferences`, `HsAiDubApiClient`), đồng bộ thuật toán làm mượt giới tính nhân vật bằng **Viterbi HMM** trên server;
- tự động cuộn và canh hộp thoại chọn giọng đọc AI ngay giữa vị trí giọng đang được chọn khi mở danh sách (`SingleSelectionHelper`);
- đồng bộ bộ nhãn **CapCut Cloud TTS** (36 giọng), gắn sao / giọng mặc định từ `/cinema`, chọn vùng quét chữ Vietsub, delta polling, giữ ổn định âm lượng video gốc theo cấu hình và tự khôi phục phiên dịch `404` không mất vùng đệm.

## 2.0.12

- bổ sung cơ chế **tải trước thuyết minh & Vietsub AI cho tập tiếp theo** theo mô hình 2 giai đoạn kết hợp (`HsAiNarrationController`, `GeneratorPlayer`, `HsAiDubModels`, `HsAiDubApiClient`):
  - **Giai đoạn 1 (~3 phút đầu)**: chỉ chạy ngầm ở mức ưu tiên thấp (`priority = 3`) khi tập hiện tại đã có vùng đệm an toàn (`>= 75s` trên app);
  - **Giai đoạn 2 (Trọn tập)**: tự động mở khóa xử lý toàn bộ tập tiếp theo sau khi tập hiện tại đã hoàn tất 100%;
  - tự động tạm dừng/nhường tài nguyên ngay khi tập đang xem tua (`seek`), tạm dừng chờ đệm hoặc đổi giọng/cảm xúc, và thăng cấp **0ms** kèm file âm thanh mở đầu đã cache khi chuyển sang tập kế tiếp.

## 2.0.11

- đồng bộ trực tiếp 4 nguồn phim mới từ `HS-Phim-Web`: `VsMov`, `PhimHDC`, `HHTQ`, `Phim Lồng Tiếng` (bao gồm giải mã AES/playlist, tìm tên miền động qua `.txt`, và sửa phát nguồn Embed của `Phim Lồng Tiếng`);
- thêm nhãn âm thanh/phụ đề (`Vietsub`, `Thuyết minh`, `Lồng tiếng`) trên thẻ kết quả tìm kiếm (`HsSearchCardBadges`) và sửa lỗi *Xem tiếp* của `YANHH3D` nhảy thẳng vào đúng tập đang xem;
- nâng cấp Thuyết minh & Vietsub AI (`HsAiNarrationController`, `GeneratorPlayer`): tự động tạm dừng (`pause`) và ẩn phụ đề cũ ngay khi khởi tạo hoặc khi tua (`seeking`/`seeked`) sang đoạn chưa dịch, tự động phát lại (`play`) kèm phụ đề mới khi bản dịch & âm thanh đã sẵn sàng; bổ sung bộ lọc chặn câu OCR hardsub lặp ảo / quảng cáo và cơ chế tự quét lại vùng phụ đề đáy màn hình.

## 2.0.9

- xử lý dứt điểm tình trạng thuyết minh & phụ đề AI bị trôi đi trước phim dần theo thời gian khi xem luồng HLS (đặc biệt trên KKPHIM/NGUONC/YANHH3D khi thời lượng PTS thực tế trong các đoạn `.ts` dài hơn `#EXTINF` trong `.m3u8`):
  - bổ sung `HsAiHlsTimeMapper` đồng bộ trực tiếp thời gian phát thực của ExoPlayer (`CS3IPlayer` `PtsSniffingDataSource` + `AnalyticsListener` chunk anchor theo từng vùng discontinuity và in-buffer/out-of-buffer seek) và WebView (`HsEmbedPlayerController` `hls.js` / `MediaSource` / `SourceBuffer` time mapper với chu kỳ lấy mẫu `250ms` khi bật AI) về đúng mốc thời gian chuẩn của phụ đề;
  - gửi/nhận `hlsSyncAnchors` và header `X-Suri-Seg-Pts` qua `HsAiDubApiClient` / `HsAiHlsRelayHelper` và đặt `MAX_PRE_SHIFT_SEC = 0.0` trong `HsAiNarrationController` để giọng thuyết minh luôn khớp chính xác thời điểm lời thoại xuất hiện.

## 2.0.8

- tối ưu toàn diện thuyết minh & phụ đề AI (`HsAiNarrationController`, `HsAiHlsRelayHelper`, `HsAiDubApiClient`): không tạm dừng video khi cảnh mở đầu/cảnh tĩnh 0 câu thoại đã được quét phủ (`readyUntilSec`), sửa đổi giọng đọc/biểu cảm làm sạch hoàn toàn hàng đợi & cache giọng cũ, hỗ trợ hủy OkHttp tức thì theo coroutine khi tua/đổi tập và hủy relay batch `.ts` cũ;
- sửa lỗi tạo phiên không luồng sớm trên trình phát WebView (`NGUONC`) khiến không khởi chạy lại được phiên HLS khi phát hiện `.m3u8`, giới hạn luồng HLS OCR tối đa `720p`, hạ mức ưu tiên polling khi bộ đệm đủ dài và chống đọc lặp câu thoại qua ranh giới batch HLS.

## 2.0.7

- khắc phục triệt để tình trạng thuyết minh AI bị ngưng giữa chừng rồi đọc lại: cho phép luồng ExoPlayer (KKPHIM/YANHH3D) tải phân đoạn trực tiếp trên server Hugging Face thay vì ép điện thoại upload ngược lên, chỉ giữ relay trên trình duyệt NGUONC hoặc khi CDN chặn IP;
- tách riêng hàng đợi upload HLS (`relayUploadClient`), tự động thử lại khi upload lỗi, thu nhỏ batch relay xuống 14 giây để tránh quá tải mạng di động, đồng thời khớp phụ đề & cache âm thanh theo mốc thời gian ổn định.

## 2.0.6

- tích hợp Dịch & Lồng tiếng AI (`HsAiDub`) trực tiếp vào trình phát ExoPlayer và WebView NGUONC: hỗ trợ chọn nguồn dịch (Sub/File/Âm thanh/OCR), giảm âm lượng giọng gốc thông minh (mặc định 60%), chữ phụ đề sáng Neon và lưu cài đặt riêng theo từng phim;
- hỗ trợ đầy đủ hệ thống giọng đọc mới gồm VieNeu, Piper, Edge TTS, Gemini 2.5 Flash TTS (song ngữ Việt-Anh) và Google Cloud TTS (`Chirp3-HD` / `Neural2`), đặt giọng mặc định là **Thục Đoan (`vieneu_thucdoan`)**, tắt biểu cảm mặc định và đồng bộ giao diện icon đơn sắc gọn gàng.

## 2.0.5

- khôi phục đầy đủ các nguồn chất lượng cao YANHH3D (`4K`, `4K-`, `1080`, `1080-`) sau khi player `streamrpt2.site` chuyển sang nhúng link qua thuộc tính `data-stream` và endpoint `/stream`.

## 2.0.4

- gỡ quảng cáo đầu video và hộp thoại thông báo trên NGUONC (`HsEmbedPlayback`, `HsEmbedPlayerController`), cắt quảng cáo chèn giữa video trên KKPHIM (`KKPhimHlsSanitizer`), và tự động chuyển đổi tên miền dự phòng KKPHIM/NGUONC (`HsApiDomainResolver`);
- ưu tiên tải danh sách **Xem tiếp** từ cơ sở dữ liệu tài khoản HS Stream khi đã đăng nhập (tự lùi về dữ liệu trên máy khi rỗng/mất mạng) và sửa triệt để lỗi đổi nguồn sang YANHH3D;
- đồng bộ đám mây danh sách **Đã lưu / Yêu thích** (`HsBookmarkRepository`), gộp máy chủ chéo KKPHIM ↔ NGUONC, gợi ý bỏ qua giới thiệu từ cộng đồng và quản lý/ngắt kết nối thiết bị từ xa trong màn Tài khoản;
- nâng cấp trình tự động cập nhật (`HsReleaseUpdater`) với thanh tiến trình tải MB/%, nút Hủy và kiểm tra an toàn vòng đời màn hình.

## 2.0.3

- hiển thị nút **Tập tiếp theo** ở thanh điều khiển dưới trên điện thoại, giả lập và TV khi còn tập tiếp theo, kể cả khi có nút bỏ qua intro hoặc quảng cáo;
- tách thao tác lưu tiến độ vào Room khỏi gửi lên mạng, kiểm tra lại tài khoản đồng bộ và tải lịch sử theo trang khi đăng nhập trực tiếp;
- thêm thông tin lỗi phát gần nhất và nút sao chép trong **Chẩn đoán trình phát**. Báo cáo ghi nguồn, tên miền và loại lỗi;
- yêu cầu chứng chỉ HTTPS hợp lệ trong WebView phát phim. `play.php` kiểm tra tên miền và IP đích ở mỗi lần chuyển hướng;
- chạy kiểm thử Android cho Standard trên pull request để kiểm tra nút chuyển tập, hàng Tiếp tục xem và bộ phân tích link YANHH3D.

Khi đưa `play.php` lên hosting, có thể khai báo thêm các tên miền tin cậy bằng `HS_YANHH3D_WATCH_HOSTS` và `HS_YANHH3D_MEDIA_HOSTS` (phân cách bằng dấu phẩy). Dùng `HS_YANHH3D_PROXY_BASE` để cấu hình URL HTTPS công khai của script nếu thay đổi địa chỉ hosting.

## 2.0.2

- tự động cắt bỏ video quảng cáo chèn cắt ngang phim trên nguồn KKPHIM (`KKPhimHlsSanitizer`): lọc bỏ các khối segment quảng cáo chèn ngoài (như `/v9/<hash>/segment_*.ts`) ngay trong playlist `.m3u8` trước khi phát trên ExoPlayer, nối liền mạch thời gian phim mà vẫn giữ nguyên các đoạn cảnh phim thật trong `convertv9/`;
- sửa lỗi nguồn NGUONC không phát được video khi `embed*.streamc.xyz` bật `Stream Guard R25` và Cloudflare Turnstile: chuyển luồng phát embed của NGUONC sang chế độ trình phát `WebView` hiển thị trực tiếp ngay trong màn hình Player (tự gỡ quảng cáo đầu video và tự đóng hộp thoại thông báo quảng cáo, hỗ trợ cookie bên thứ 3 chuẩn cho khung xác thực, chặn popup quảng cáo chuyển hướng, tích hợp `Bỏ qua giới thiệu` / `Bỏ qua quảng cáo`, chọn máy chủ/tập phim, điều khiển D-pad trên TV và đồng bộ Lịch sử xem);
- tối ưu tốc độ tải danh sách và phát phim YANHH3D: cập nhật tên miền mặc định sang `https://yanhh3d.de`, dò tên miền song song có độ trễ bảo hiểm (hedged probing 350ms), tái sử dụng trang `/moi-cap-nhat?page=1` đã probe cho `getMainPage`, hiển thị ngay danh sách trang chủ trước khi tải 3 phim preview, nạp song song/caching trang tập phim và giải mã trực tiếp `pU` (`stream-plain`) kèm bộ lọc cắt bỏ header PNG giả (271 byte) trước gói MPEG-TS `0x47`;
- làm lại đồng bộ Lịch sử theo tài khoản: tuần tự hóa ghi/xóa/tải, hàng đợi xóa bền vững khi mất mạng, dấu xóa Supabase chặn thiết bị cũ khôi phục phim đã xóa và chỉ nhận tiến độ mới hơn;
- chụp tiến độ cuối ngay trước khi đổi tập, thoát hoặc giải phóng trình phát; Firestore cũ chỉ được nhập một lần để không làm sống lại lịch sử đã xóa;
- thêm `Bỏ qua giới thiệu` và `Bỏ qua quảng cáo` vào menu nhấn giữ phim trong Lịch sử;
- sửa điều hướng D-pad trên TV để đi được từ hàng nút phát tới hai nút cài đặt bỏ qua và qua lại giữa hai nút;
- sửa triệt để lần đầu mở ứng dụng bấm phim YANHH3D từ Lịch sử báo `This provider does not exist`: đăng ký provider tích hợp ngay từ Application, đổi stable ID lịch sử về đúng tên API và nhận diện mọi URL `yanhh3d.*` trước cả khi dò tên miền hiện hành;
- sửa lỗi Media3 `3002/2004 error source` của YANHH3D: ứng dụng không còn phát playlist `sU` mã hóa riêng; các server HLS 4K/1080 đi qua proxy chuẩn hóa playlist và segment, dùng OkHttp thay Cronet 15 giây và tự thử lại lỗi HTTP tạm thời; LINK2/HD tiếp tục dùng MP4 trực tiếp;
- sửa YANHH3D bị gộp server cùng URL player trung gian: giữ riêng server theo cả tên và URL, nên các cặp `4K-`/`4K` và `1080-`/`1080` đều hiện đầy đủ;
- sửa đóng gói ARMv7: bỏ cơ chế loại thư viện native dựa trên tên task Q10 có thể làm nhiễm bản Standard khi build nhiều biến thể cùng lúc; thêm kiểm thử đảm bảo DEX và runtime `armeabi-v7a` trong APK split giống Universal;
- khôi phục hành vi menu trái TV: giữ layout TV tương thích với binding dùng chung, ngăn lỗi làm thanh menu bị cố định đè lên nội dung; thanh nguồn mới chỉ hiển thị trên điện thoại;
- thêm thanh nguồn YANHH3D và KKPHIM trên giao diện điện thoại dọc; điện thoại ngang tiếp tục dùng hai mục tương ứng trong menu cạnh;
- sửa trình phát lấy nhầm thời gian của tập trước khi chuyển tập: khóa yêu cầu tiếp tục xem nay có `episodeId`, chỉ áp vị trí đồng bộ khi đúng tập và bỏ callback cũ trả về sau khi đã chuyển tập;
- cập nhật bộ dò tên miền YANHH3D sang `.pw`, ghi nhớ tên miền hoạt động, tự lấy địa chỉ mới từ `bit.ly/yanhh3d` khi các tên miền đã biết đều lỗi và thêm ô nhập tên miền thủ công trong Cài đặt > Nguồn phim;
- sửa YANHH3D đổi tên miền: tự kiểm tra/chuyển miền, nhận cấu hình công khai từ Supabase và viết lại URL tên miền cũ;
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
