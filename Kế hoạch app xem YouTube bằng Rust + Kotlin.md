# Kế hoạch: app xem YouTube bằng Rust + Kotlin

Phiên bản mở rộng · 27/12/2026

Tài liệu gốc được mở rộng bằng các mục từ 22 trở đi để đủ điều kiện dùng làm kế hoạch triển khai. Các mục được đánh dấu **[BỔ SUNG]** giải thích chỗ đã thêm. Nội dung chưa xác nhận bằng mã hay máy thật vẫn được giữ nguyên trạng thái giả định.

## 1. Mục tiêu và phạm vi

Làm app Android xem YouTube tốt hơn Pure Tuber theo các tiêu chí có thể đo. Chỉ làm cho Android; giao diện dùng Jetpack Compose.

| Tiêu chí | Cách đo | Đạt khi |
| --- | --- | --- |
| Quảng cáo | Xem 20 video nối tiếp | Không có quảng cáo |
| Ổn định phát | 20 video thường, dài và live | Không video nào ngắt không chủ ý |
| Tốc độ ra hình | Từ lúc chạm mở video đến khung hình đầu | Nhanh hơn Pure Tuber trên cùng máy và mạng |
| RAM và pin | Phát 30 phút cùng độ phân giải | Không kém Pure Tuber |
| Riêng tư | Thu log kết nối trong 1 giờ | Không tracker, không bắt đăng nhập |
| Khởi động lạnh | Thời gian từ khi bấm biểu tượng đến màn hình sẵn sàng | Dưới 1,5 giây trên máy chuẩn |
| Khôi phục | Hệ thống ngừng app trong khi phát | Mở lại đúng video và vị trí |
| Tính sẵn sàng | Sử dụng phổ thông trong 7 ngày | Crash-free users >= 99,5% |

**Ngoài phạm vi MVP:** bình luận, iOS, desktop, Android TV, SmartTube-like browser integration.

**Giả định pháp lý và vận hành:** app có thể trái điều khoản YouTube, không thể đưa lên Play Store theo kịch bản hiện tại, và có thể hỏng khi YouTube thay đổi. Không được giới thiệu app là kênh phân phối chính thức hoặc công khai theo cách gây hiểu nhầm.

## 2. Tính năng theo mức ưu tiên

| Mức | Tính năng |
| --- | --- |
| P0 - bắt buộc | Tìm kiếm, trang video, phát, tua, chọn chất lượng, phụ đề |
| P1 - dùng hằng ngày | Phát nền, PiP, lịch sử, Xem sau, playlist máy, đăng ký máy |
| P2 - vượt trội | SponsorBlock, tải offline, hẹn giờ tắt, sao lưu |
| P3 - để sau | Live chat, Shorts, bình luận đầy đủ, đồng bộ đám mây |

**Luật cắt MVP:** không làm đăng nhập, tải offline hoặc SponsorBlock ở giai đoạn 2. Chỉ dùng phát khách và lưu dữ liệu trên máy.

## 3. Công nghệ

| Lớp | Lựa chọn | Lý do |
| --- | --- | --- |
| Giao diện | Kotlin, Jetpack Compose | Tích hợp Android |
| Phát media | Media3 ExoPlayer | Nền, thông báo media, PiP |
| Lõi | Rust | Logic dùng lại, lỗi rõ, test nhanh |
| YouTube | `moderntube/innertube-rs`, ghim commit | Sẵn SABR và `pot_provider` |
| Cầu nối | UniFFI | Sinh binding Kotlin |
| Lưu trữ | SQLite qua `rusqlite` | Một nơi cho dữ liệu |
| Tải nền | WorkManager | Tiếp tục hàng đợi sau khi app đóng |
| Mạng | okhttp/Ktor hoặc DataSource riêng | Kết nối với ExoPlayer và retry |

**Phiên bản Rust nền tảng:** Edition 2024, rust-version >= 1.95 khi crate upstream yêu cầu.

## 4. Kiến trúc

```mermaid
flowchart TD
  UI[Compose UI] --> VM[ViewModel]
  VM --> FFI[UniFFI]
  VM --> PS[PlaybackService + ExoPlayer]
  PS --> DS[DataSource]
  DS --> FFI
  FFI --> CORE[Rust core]
  CORE --> SRC[VideoSource]
  CORE --> DB[(SQLite)]
  CORE --> OFF[DownloadQueue]
  SRC --> IT[innertube-rs]
```

```text
android/app/            UI, ViewModel, Activity
android/playback/       PlaybackService, ExoPlayer, DataSource
android/notifications/  thông báo media
android/download/       WorkManager và kiểm tra lưu trữ
crates/core/            model, trait, lỗi, use case
crates/source-innertube/ adapter innertube-rs
crates/storage/         migration và repository
crates/ffi/             API UniFFI xuất cho Kotlin
crates/download/        trạng thái hàng đợi tải
```

Chỉ `source-innertube` được biết thư viện YouTube. Không để ID upstream hoặc kiểu dữ liệu của upstream rò vào ViewModel.

## 5. API lõi

```text
trait VideoSource {
  async fn feed_page()
  async fn search()
  async fn suggestions()
  async fn details()
  async fn comments()
  async fn channel()
  async fn open()
}

trait PlaybackSession {
  duration_ms
  next_piece
  set_position
  seek
  set_quality
  cancel
}

enum SourceError {
  Upstream
  Unsupported
  Io
  Cancelled
  RateLimited
  AgeRestricted
  RegionRestricted
  LoginRequired
  AuthInvalid
  StorageFull
}
```

Mỗi lỗi phải có mã ổn định cho UI, tin nhắn người dùng và hướng xử lý. Không gửi nguyên cookie, token, header xác thực hoặc tài liệu crash ra log.

## 6. Dữ liệu

```sql
subscription(channel_id PRIMARY KEY, name, thumbnail_url, added_at, archived)
history(video_id PRIMARY KEY, title, channel_id, position_ms, duration_ms, watched_at)
watch_later(video_id PRIMARY KEY, title, channel_id, added_at)
search_history(query PRIMARY KEY, searched_at)
download(video_id PRIMARY KEY, state, quality, progress, path, bytes, error_code, created_at, updated_at)
setting(key PRIMARY KEY, value)
```

Không lưu cookie trong SharedPreferences. Cookie đăng nhập chỉ giữ trong Android Keystore hoặc vùng lưu trữ mã hoá do Android cấp. Không xuất cookie/token trong sao lưu.

Migration bắt buộc tăng `PRAGMA user_version`; migration phải có test đi lên từng phiên bản; nhập dữ liệu phải chạy trong transaction.

## 22. [BỔ SUNG] Yêu cầu phi chức năng

| Nhóm | Yêu cầu | Cách kiểm chứng |
| --- | --- | --- |
| Hiệu năng | Không ALLOC nhiều trên luồng phát | Android Profiler, baseline 30 phút |
| Bộ nhớ | Không để đệm tăng vô hạn | Test phát 2 giờ, so dung lượng heap |
| Mạng | Không retry bùng nổ | Backoff hàm mũ, cap 60 giây |
| Dữ liệu | Không tải lại metadata lúc trả nhanh | Cache TTL 6-24 giờ |
| Pin | Không cập nhật khi app ở nền không cần | Job chỉ chạy theo điều kiện |
| Truy cập | Hỗ trợ TalkBack và cỡ chữ 200% | Audit 5 màn hình chính |
| Bảo mật | Không expose cookie ra IPC hoặc log | Test secret, `adb logcat`, crash |
| Offline | Xoá dữ liệu tải không để database treo | Test không dung lượng |

## 23. [BỔ SUNG] Luồng trạng thái đầy đủ

Mọi màn hình dữ liệu có một trong bốn trạng thái:

```text
DangTai -> CoDuLieu
DangTai -> Trong
DangTai -> Loi
Trong -> DangTai
Loi -> DangTai
CoDuLieu -> DangTai
```

Yêu cầu bắt buộc:

- Trạng thái lỗi luôn có nút Thử lại.
- Trạng thái trống luôn có hành động phù hợp, ví dụ Tìm kiếm hoặc Thêm kênh.
- Nếu một phần trang lỗi, phần còn lại vẫn hiển thị.
- Không hiện dữ liệu cũ không rõ thời điểm.
- Vị trí cuộn, bộ lọc và từ khóa tìm kiếm phải được khôi phục sau xoay màn hình.

## 24. [BỔ SUNG] Kiến trúc phát chi tiết

Luồng phát chuẩn:

```text
mở video
  -> lấy metadata
  -> lấy PO token nếu cần
  -> mở phiên SABR
  -> cấp đoạn cho ExoPlayer
  -> đệm tới ngưỡng thấp
  -> phát
  -> phát/xử lý segment tiếp
  -> hết/thoát
```

Luật retry:

- Tối đa 3 lần cho 401/403/PO token bị từ chối.
- Backoff: 1 giây, 2 giây, 4 giây.
- Khi đổi mạng, thử lại đúng vị trí đang phát.
- Sau `IOException` mạng, không xoá session đang phát nếu chưa chắc luồng hỏng.
- Mỗi lần seek hoặc đổi chất lượng, huỷ yêu cầu cũ trước.
- Đổi chất lượng ưu tiên giữ `currentPosition`, không reload metadata.

## 25. [BỔ SUNG] Ma trận khả năng của phần phát

| Tình huống | Hành vi bắt buộc |
| --- | --- |
| SABR và luồng image/audio riêng | Phát thử trên ít nhất 3 máy |
| Tua | Tìm keyframe, cập nhật vị trí trong vòng 1 giây |
| Đổi chất lượng | Giữ vị trí và không hiện dữ liệu rác |
| Xoay màn hình | Không tạo session mới |
| PiP | PiP dùng cùng ExoPlayer |
| Cuộc gọi | Tạm dừng theo audio focus |
| Rút tai nghe | Tạm dừng |
| Mất mạng 30 giây | Tiếp tục nếu đủ đệm, còn lại hiện trạng thái đệm |
| Hết bộ nhớ | Huỷ segment, không crash |
| Hệ thống dừng process | Lưu vị trí định kỳ mỗi 5 giây |

## 26. [BỔ SUNG] Thiết kế offline

Tải offline dùng WorkManager và lưu trạng thái vào SQLite:

```text
Queued -> Preparing -> Downloading -> Merging -> Complete
                           \-> Paused
                           \-> Failed
                           \-> Cancelled
```

Quy tắc:

- Kiểm tra dung lượng trống trước khi chuẩn bị.
- Giữ ít nhất 500 MB hoặc 10% dung lượng bộ nhớ trống, lấy giá trị lớn hơn.
- Chỉ tải qua Wi-Fi nếu người dùng chọn.
- Không thay tên tệp chính cho tới khi ghép thành công.
- Tải lại từ byte/tiến độ đã lưu sau khi app khởi động lại.
- Luồng bị huỷ phải xoá thư mục tạm.
- Tệp nhập/xuất dữ liệu không được chứa media cookie.

## 27. [Bổ sung] SponsorBlock

- Gửi SHA-256 tiền tố 6-10 ký tự của video ID.
- Timeout mặc định 4 giây.
- Cache kết quả trong SQLite tối đa 7 ngày.
- Cho phép tắt từng loại: sponsor, intro, outro, tương tác.
- Khi segment API hỏng hoặc trễ, phát bình thường.
- Lưu tỷ lệ segment đã bỏ qua để có thể hoàn tác.
- Không tự bỏ qua nếu vị trí người dùng đang nằm trong segment.

## 28. [BỔ SUNG] Bảo mật và quyền riêng tư

Mô hình đe dọa cần xử lý:

| Nguy cơ | Kiểm soát |
| --- | --- |
| Cookie bị lấy bởi app khác | Không export, lưu mã hoá, `usesCleartextTraffic=false` |
| WebView chạy script độc hại | Chỉ YouTube domains, tắt cầu JavaScript không cần |
| Token bị in ra log | Secret redaction ở Rust, Kotlin và CI |
| Database chứa dữ liệu nhạy cảm | Export không gồm auth, cho ẩn danh |
| Deep link gây tải sai nội dung | Validate scheme và độ dài video ID |
| Sao lưu bị hỏng | Schema version, checksum, transaction |
| Kết nối ngoài app | Chỉ cho phép YouTube, SponsorBlock và update; ghi rõ trong privacy policy |

## 29. [BỔ SUNG] Quan sát và crash

Không dùng analytics hoặc tracker. Các dữ liệu chỉ lưu trên máy:

- Mã lỗi cuối cùng
- Thời điểm và loại crash
- Thời lượng phát
- Kích thước đệm
- Phiên bản app, Android và kiến trúc CPU

Log native lấy bằng `adb logcat -b crash`. Crash Java được hiển thị lại trong màn hình Chẩn đoán lần mở sau. Không thu thập không gian mạng, IP hoặc cookie.

## 30. [BỔ SUNG] Trải nghiệm truy cập và tương thích

- Đối tượng hỗ trợ Android tối thiểu: cần đo trước giai đoạn 0.
- Test tối thiểu: Android 10 và Android 15, ARM64.
- Tất cả nút có contentDescription.
- Trình phát dùng TalkBack đúng cho phát/dừng, tua và thay đổi chất lượng.
- Phụ đề có nền, cỡ chữ và độ tương phản.
- Hỗ trợ cỡ chữ 200% mà không cắt tiêu đề hoặc nút.
- Không dùng màu làm duy nhất để truyền trạng thái.
- Đưa bố cục nhỏ hơn cho điện thoại 320dp.

## 31. [BỔ SUNG] Ma trận kiểm thử mở rộng

| Lớp | Công cụ | Phạm vi |
| --- | --- | --- |
| Rust unit | `cargo test` | URL, parser, state, migration |
| Rust property | `proptest` hoặc tương đương | retry, seek, cache, dữ liệu backup |
| Rust/network | test có cờ live | feed, search, open, token |
| Android unit | JUnit + Coroutines test | ViewModel, repository, download state |
| Android UI | Compose testing + Espresso | navigation, trạng thái tải/lỗi/trống |
| Playback | Instrumented test trên máy thật | live, dài, mất mạng, PiP |
| Migrations | test phòng | mỗi phiên bản cũ sang mới nhất |
| Backup | instrumented test | import/export, kiểm tra schema |
| Bảo mật | script CI | secret redaction, cleartext, export auth |

CI bắt buộc chạy trước merge:

```text
cargo fmt --check
cargo clippy --workspace --all-targets -- -D warnings
cargo test --workspace
./gradlew test
./gradlew lint
./gradlew assembleDebug
```

Test YouTube live không chặn PR; chạy theo lịch hoặc chạy tay trên máy thật.

## 32. [BỔ SUNG] Phân loại công việc và Definition of Done

Một công việc chỉ coi là hoàn thành khi:

- Có test tự động phù hợp.
- Có chạy thử trên máy thật nếu chạm phát hoặc Android service.
- Không có token/cookie trong log.
- Có trạng thái tải, trống, lỗi và thử lại.
- Cập nhật lại tài liệu và migration nếu thay dữ liệu.
- Không làm hỏng luồng phát/video đã tải.
- Được gắn tên máy, phiên bản Android và kết quả nếu là test live.

Ước lượng do team điền:

| Nhóm | Ước lượng | Gate |
| --- | --- | --- |
| Giai đoạn 0 | TBD sau spike | Phát 10 phút + tua thật |
| Giai đoạn 1 | TBD | CI debug chạy |
| Giai đoạn 2 | TBD | Smoke 20 video |
| Giai đoạn 3 | TBD | Nền 30 phút |
| Giai đoạn 4 | TBD | Offline và backup thật |
| Giai đoạn 5 | TBD | Ký và rollback check |

## 33. [BỔ SUNG] Kế hoạch phát hành và an toàn

Trước release:

- [ ] Chạy regression 20 video đa dạng
- [ ] Kiểm tra lỗi age, region và privacy
- [ ] Kiểm tra upgrade từ mọi phiên bản trước
- [ ] Tạo APK, kiểm tra chữ ký
- [ ] Tạo SHA-256 và ghi changelog
- [ ] Kiểm tra tải xuống offline và mở sau khi khởi động lại
- [ ] Đặt keystore backup ngoài repo
- [ ] Kiểm tra quyền foreground service và thông báo
- [ ] Thử cài đè APK debug bằng khóa debug cố định
- [ ] Ghi hướng dẫn cài và gỡ, không quảng bá qua Play Store

Rollback:

- Giữ 2 release trước trong GitHub Releases.
- Không xóa migration cũ.
- Nếu API upstream hỏng, xuất build tạm ghim adapter cũ.
- Nếu build mới làm app văng, đưa người dùng APK trước hoặc gợi ý xoá cache trước khi xoá dữ liệu.
- Không tự cập nhật app ngầm; kiểm tra release là hành động người dùng.

## 34. [BỔ SUNG] Rủi ro quy trình

| Rủi ro | Tác động | Cách xử lý | Dấu hiệu sớm |
| --- | --- | --- | --- |
| Spike giai đoạn 0 kéo dài | Chặn toàn bộ | Timebox 3-5 ngày, sau đó dừng hoặc đổi adapter | Không phát được sau nhiều commit |
| Adapter upstream không bảo trì | Chất lượng hỏng | Fork hoặc thay source, giữ trait cũ | Không có release 90 ngày |
| PO token không ổn định | Phát ngắt | Cache ngắn, làm mới theo giới hạn rõ | 403 gia tăng |
| Live stream không SABR đầy đủ | Live hỏng | Chế độ fallback hoặc báo chưa hỗ trợ | Keyframe/SABR drop |
| App bị YouTube chặn bằng bot | Không có luồng phát | Retry, tài khoản phụ, dừng spam request | Tỉ lệ 403 quá cao |
| Cài theo ADB khó | Phát hành công khai | Viết hướng dẫn từng bước, không ghi đè xác minh của Google | Người dùng thua bước cài |
| Dung lượng tải đầy | Tải treo | Check trước, dừng an toàn | Low-storage broadcast |
| Migration DB hỏng | Mất dữ liệu | Backup DB trước migration, rollback | Test migration thất bại |

## 35. [BỔ SUNG] Kế hoạch sprint đề xuất

**Sprint 0 - Kiểm chứng:** license, build ARM64, PO token, phát 10 phút, tua.

**Sprint 1 - Nền móng:** workspace, FFI, storage, CI, khung navigation.

**Sprint 2 - Dòng xem:** trang chủ, tìm kiếm, trang video, playback tối thiểu.

**Sprint 3 - ổn định:** retry, seek, chất lượng, phụ đề, bốn trạng thái UI.

**Sprint 4 - dùng hằng ngày:** nền, PiP, thông báo, lịch sử, playlist, cài đặt.

**Sprint 5 - vượt trội:** SponsorBlock, offline, backup, hẹn giờ, trợ năng.

**Sprint 6 - phát hành:** ký, đo benchmark, regression, tài liệu và release.

## 36. [BỔ SUNG] Quyết định cần chốt

Trước khi bắt đầu giai đoạn 0:

1. Android tối thiểu: API 26 hay API 28?
2. Máy chính để benchmark: thương hiệu, RAM, Android, codec?
3. Tài khoản hoặc phát khách là mặc định?
4. Phát hành cho riêng bạn hay công khai mã nguồn?
5. Mục tiêu chi phí lưu trữ tải offline?
6. Có cần Short/live ngay ở MVP không?
7. Có chấp nhận Play Store advanced flow không?

## 37. [BỔ SUNG] Nhật ký thay đổi

| Vị trí đã thêm | Nội dung |
| --- | --- |
| Mục 1 | Thêm tiêu chí khởi động lạnh, khôi phục và crash-free |
| Mục 2 | Thêm mức P0-P3, luật cắt MVP |
| Mục 5 | Chèn đầy đủ API lõi, mã lỗi ổn định |
| Mục 6 | Mô hình dữ liệu chi tiết hơn cho lịch sử, tải và cài đặt |
| Mục 22 | Yêu cầu phi chức năng và ngân sách hiệu năng |
| Mục 23 | Trạng thái chuẩn cho màn hình |
| Mục 24 | Luật retry, seek, đổi chất lượng và session |
| Mục 25 | Ma trận khả năng phát và xử lý sự kiện Android |
| Mục 26 | Thiết kế hàng đợi offline và cleanup |
| Mục 27 | Quy tắc hoạt động SponsorBlock |
| Mục 28 | Threat model, bảo mật cookie/token và dữ liệu |
| Mục 29 | Quan sát và crash không analytics |
| Mục 30 | Tiêu chí trợ năng và tương thích |
| Mục 31 | Ma trận unit/UI/instrumented/live test và CI |
| Mục 32 | Definition of Done và ước lượng theo gate |
| Mục 33 | Quy trình release, rollback, ký và kiểm tra |
| Mục 34 | Rủi ro quy trình theo tác động và dấu hiệu sớm |
| Mục 35 | Chia sprint theo kết quả |
| Mục 36 | Danh sách quyết định còn cần chốt |
