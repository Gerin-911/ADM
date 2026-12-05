# Tài liệu Thiết kế Mạng (`core:network`)

## 1. Cơ chế Xác thực WebSocket
- Client từ chối mọi URL không bắt đầu bằng `wss://` bằng cách ném `IllegalArgumentException` trong `connect()` (`RealWebSocketClient.kt`), ở mọi bản build, độc lập với `isRelease`.
- Khi handshake nhận mã phản hồi HTTP 401 hoặc 403, client chuyển trạng thái `WsState.Failed("Auth failed (<mã HTTP>)")`, phát sự kiện `WsEvent.SessionExpired` và dừng reconnect.
- Khi nhận mã đóng 4001..4003 (`onClosing`/`onClosed`), client chuyển trạng thái `WsState.Failed("Session expired (<mã đóng>)")`, phát sự kiện `WsEvent.SessionExpired` và dừng reconnect.
- Các mã đóng 4001..4003 được xử lý trong `onClosing`/`onClosed`; nhánh 4001..4003 trong `handleClosure()` là dead code (xem `KNOWN_GAPS.md`).

## 2. Quyết định cần chủ dự án
- Cơ chế truyền Token cho WebSocket hiện cài đặt trong client: header `Authorization: Bearer <token>` trên HTTP Upgrade request, lấy từ `tokenProvider` ở mỗi lần kết nối (xem §8). Query parameter `?token=<access_token>` và First Message Handshake Packet KHÔNG được hỗ trợ. Server (Ktor) chưa xây (xem `KNOWN_GAPS.md`), nên cơ chế này cần được xác nhận khi xây server.
- Khi `tokenProvider` không được cấu hình, client không chèn header `Authorization` hay query parameter `token` vào Request.
- Bốn điểm còn chờ chủ dự án quyết nằm ở `PROTOCOL.md` mục 11: đường refresh token cho WebSocket và hợp đồng của `TokenStore.getAccessToken()`; đảm bảo thứ tự sự kiện trên production; reconnect khi lỗi TLS hoặc pinning; xử lý token chứa ký tự không hợp lệ cho header.

## 3. Quyết định đã chốt
- Server: Chọn Kotlin + Ktor cho server.
- Hoãn migrate mockwebserver3: 14 file test dùng okhttp3.mockwebserver; đổi API sẽ làm mất giá trị bằng chứng hiện có (kết quả mutation, vòng 2x15).

## 4. Thay đổi production đáng chú ý
- `Downloader.kt` được viết lại (flow + enqueue + suspendCancellableCoroutine, hook `invokeOnCompletion(onCancelling = true)`, `ensureActive()` trong vòng đọc, mọi ngoại lệ đều xóa file rồi ném lại). Lý do: bản cũ hủy không dừng được download (test bị đỏ, kéo dài 52 s).

## 5. Giới hạn của bằng chứng (chưa chứng minh / NOT PROVEN)
- `k5` SURVIVED: có thể là mutant tương đương vì hook đã hủy call; chưa chứng minh (NOT PROVEN).
- `RESTORED_OK` từng báo sai khi `src/main` khác snapshot; gốc rễ chưa chứng minh (NOT PROVEN).
- R8 chưa chạy với `core:network` (assembleRelease của module thư viện không chạy R8; chỉ module `app` có `isMinifyEnabled = true`).
- `isRelease` chưa được truyền từ đâu (thuộc module `app`).

## 6. Proguard
- `consumer-rules.pro` của `core:network` chỉ có 4 dòng `-dontwarn`; `proguard.txt` trong AAR giống hệt (`diff` rỗng).
- `kotlinx-serialization-core` 1.11.0 tự mang rule trong `META-INF/proguard`; okhttp không có rule nhúng.
- Hai rule `*** Companion` và `*** serializer(...)` trong `app/proguard-rules.pro` áp dụng cho mọi class và có thể thừa; CHƯA kiểm vì R8 chưa chạy. Không gỡ cho tới khi có bản release thử.
- `<fields>` nằm trong khối Tink (`GeneratedMessageLite`); phải giữ, không thuộc `kotlinx-serialization`.

## 7. Bài học kỹ thuật
- `subList()` trên `CopyOnWriteArrayList` ném `ConcurrentModificationException` khi collector ghi đồng thời; dùng `toList()` rồi thao tác trên bản chụp.
- `SendResult.QueueFull` đi kèm việc OkHttp đóng kết nối (gói 17 MiB) rồi client reconnect; production không giới hạn kích thước gói trước khi send (chủ dự án quyết).
- Kiểm tra base64 ở `onMessage` là ranh giới bảo vệ thật (mutation `r1`, `r2`).

## 8. WebSocket auth bằng tokenProvider
- Header `Authorization: Bearer` lấy từ `tokenProvider` ở MỖI lần kết nối/reconnect, không cache.
- `tokenProvider` là null -> không gửi header.
- `tokenProvider` trả về null -> `WsState.Failed("Token unavailable")` + `WsEvent.SessionExpired`, không reconnect. Chuỗi `reason` lấy từ code (`handleAuthFailure("Token unavailable")`); test hiện chỉ kiểm có `Failed` và `reason` không chứa token, không kiểm chuỗi chính xác.
- `tokenProvider` ném lỗi -> chuyển sang đường backoff (`handleClosure` với mã 1006).
- `CancellationException` được ném lại.
- `disconnect()` trong lúc `tokenProvider` đang chờ sẽ không mở socket (`manualDisconnect` kiểm tra).
- `wss://` là bắt buộc.
