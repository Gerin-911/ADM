# Đặc tả giao thức WebSocket `core:network` (v1, nháp)

Căn cứ: HEAD `2ab2276`, `src/main` giống hệt `fd92651`. Ngày 2026-12-04. Chưa phải bản chốt: mục 11 còn bốn điểm chờ chủ dự án quyết.

Cập nhật 2026-12-05: đã đọc trực tiếp thân test của nhóm Auth, Send, Reconnect, Disconnect và toàn bộ `WsTokenTest`, đối chiếu với `RealWebSocketClient.kt` trong working tree (không chạy test, không kiểm trạng thái git). Thân test của `WsReceiveTest`, `WsBackoffTest`, `WebSocketSmokeTest` và `testWs_urlRejected` không đọc thêm lần này; thẻ của chúng giữ nguyên.

## 0. Ký hiệu độ tin cậy

- **[C:n]**: dòng n của `RealWebSocketClient.kt` (output thô đã đối chiếu).
- **[T]**: có test mang tên tương ứng; thân test chưa được đọc, chỉ dựa vào tên.
- **[T✓]**: thân test đã được đọc và khớp với quy tắc.
- **[?]**: suy luận từ code, chưa có test hoặc chưa chứng minh.

## 1. Phạm vi

Giao diện `WebSocketClient`: `connect(url)`, `disconnect()`, `send(packet)`, `state: StateFlow<WsState>`, `events: SharedFlow<WsEvent>`. REST (`ApiClient`, `JwtInterceptor`, `TokenAuthenticator`), upload và download nằm ngoài bản này.

## 2. Cấu hình và nối dây production

Theo `NetworkModule.kt:79-89`:

- Dùng `@RawClient` (có timeout và certificate pinner nếu `pins` không rỗng, `:34-45`). `RealWebSocketClient` gọi `newBuilder()` [C:98] nên kế thừa pinner.
- `maxPayloadSize = config.maxPayloadSize` (mặc định 1 MiB, `NetworkConfig.kt:13`).
- `tokenProvider = { tokenStore.getAccessToken() }`.
- Không truyền `dispatcher`, nên production chạy trên `Dispatchers.IO` [C:23]. Toàn bộ test WebSocket (trừ `WsDisconnectDuringReconnectTest`) dùng `StandardTestDispatcher`.
- `config.wsUrl` không được module này dùng; URL do bên gọi `connect()` truyền vào.
- Tìm toàn repo (ngoài `core/network`, ngoài `build`) không thấy chỗ nào tham chiếu `TokenStore`, `.connect(` hay `WebSocketClient`. Nghĩa là hiện chưa có bản cài đặt `TokenStore` và chưa có nơi gọi `connect()`.
- `minSdk = 26` nên `java.util.Base64` hợp lệ.

## 3. Transport

- Chỉ chấp nhận URL bắt đầu bằng `wss://` (không phân biệt hoa thường). Sai thì `connect()` ném `IllegalArgumentException`, state không đổi [C:53-55] [T `testWs_urlRejected`].
- Upgrade qua OkHttp; URL đổi `wss://` thành `https://` [C:71]. Ping mức giao thức mỗi 15 s [C:99]. [?] Kiểm tiền tố không phân biệt hoa thường còn `replace` thì có; có lẽ vô hại vì `Request.Builder.url` tự đổi `ws/wss`, chưa kiểm.
- Xác thực duy nhất: header `Authorization: Bearer <token>` trên upgrade request, và chỉ khi có `tokenProvider` [C:74-91]. Không có query token hay first-message handshake.
- Chỉ xử lý frame văn bản; không có handler cho frame nhị phân [?].
- `connect()` là `suspend` nhưng chỉ chờ tới lúc tạo socket [C:102-103]; nó **không** chờ `Connected`. Nếu `tokenProvider` chậm thì `connect()` bị treo trong lúc chờ.

## 4. Gói tin

`Packet` (JSON): `room_id` (String), `type`, `nonce` (String, base64), `payload` (String, base64), `ts` (Long). `type` có mặc định `unknown`.

`PacketType`: `chat`, `signal`, `ping`, `pong`, `unknown`. Khi giải mã, so khớp không phân biệt hoa thường, giá trị lạ thành `unknown` [PacketType.kt:25-28] [T `testPacket_unknownTypeMapsToUnknown`].

JSON: bỏ qua khóa lạ, luôn ghi giá trị mặc định [C:21]. Thiếu trường bắt buộc thì lỗi giải mã [T `testPacket_missingFieldsThrows`].

**Nhận** [C:146-170], theo thứ tự:

1. Giải mã JSON.
2. `nonce` và `payload` phải là base64 hợp lệ.
3. `payload.length` (số **ký tự** base64, không phải số byte giải mã) không vượt `maxPayloadSize`.
4. Phát `PacketReceived`.

Lỗi ở bất kỳ bước nào thì phát `ParseError(raw, error)` và **giữ kết nối** [T `testReceive_*`; T✓ `testReceive_malformedJson_*` cho nhánh JSON hỏng: sau lỗi vẫn nhận được gói hợp lệ, state vẫn `Connected`].

**Gửi** [C:115-126]: đồng bộ. `NotConnected` nếu chưa có socket, state khác `Connected`, hoặc có ngoại lệ (nhánh `catch` bao cả mã hóa JSON lẫn `ws.send`). Ngược lại `Success` nếu `ws.send` trả true, `QueueFull` nếu false. Không giới hạn kích thước phía gửi (DESIGN §7).

- [T✓ `testSend_beforeConnect_returnsNotConnected`]: chưa connect thì `NotConnected`, server nhận 0 request.
- [T✓ `testSend_whileReconnecting_returnsNotConnected`]: sau khi upgrade bị 500 và state là `Reconnecting`, `send` trả `NotConnected`. Đây là nhánh kiểm state, vì theo đọc code `webSocket` vẫn khác null lúc đó [?].
- [T✓ `testSend_connected_returnsSuccessAndServerReceivesJson`]: `Success`; server nhận đúng một frame, bằng đúng chuỗi JSON mã hóa của gói, và vẫn đúng một sau 300 ms.
- [T✓ `testSend_payloadOverQueueLimit_returnsQueueFullAndConnectionIsDropped`]: gói có payload là base64 của 17 MiB (khoảng 22,7 MiB) vượt giới hạn hàng đợi của OkHttp thì `QueueFull`; kết nối bị bỏ, client sang `Reconnecting` rồi `Connected` lần hai; gói nhỏ gửi sau đó là `Success`, server thứ hai nhận đúng một gói, server thứ nhất không nhận gì, tổng 2 request. Gói này lớn hơn `maxPayloadSize` mặc định nhưng vẫn được đưa tới `ws.send`, nên đây cũng là bằng chứng cho việc không giới hạn kích thước phía gửi.
- Nhánh `catch` của `send` chưa được test (ghi chú đầu `WsSendTest`).
- [?] `QueueFull` cũng có thể xuất hiện khi socket đang đóng, không chỉ khi hàng đợi đầy.

`PING`/`PONG` mức ứng dụng không được client tự xử lý; chúng chỉ đi lên thành `PacketReceived` [?: không thấy code xử lý].

## 5. Vòng đời và trạng thái

`WsState`: `Disconnected`, `Connecting`, `Connected`, `Reconnecting(attempt, nextDelayMs)`, `Failed(reason)`. State ban đầu là `Disconnected`.

| Điều kiện | Chuyển sang | Nguồn |
|---|---|---|
| `connect(url hợp lệ)` | `Connecting` (và đặt `attempt = 0`, `manualDisconnect = false`) | C:56-69 |
| `onOpen` | `Connected`, ghi mốc thời gian | C:140-144 |
| `onClosed` (mã ngoài 4001..4003) | `Reconnecting` | C:187, 201-228 |
| `onFailure` (không phải 401/403) | `Reconnecting`, mã đóng giả 1006 | C:197 |
| `onFailure` 401/403 | `Failed("Auth failed (<http>)")` + `SessionExpired` | C:193-194 |
| Đóng 4001..4003 (`onClosing`/`onClosed`) | `Failed("Session expired (<code>)")` + `SessionExpired` | C:174-185 |
| `tokenProvider` trả null | `Failed("Token unavailable")` + `SessionExpired` | C:86-88 |
| `disconnect()` | `Disconnected` | C:106-113 |

Ghi chú:

- Khi đang `Reconnecting`, lần thử tiếp theo **không** đặt lại `Connecting` (điều kiện `attempt == 0` ở C:67); state giữ `Reconnecting` cho tới khi `onOpen`.
- Server đóng bằng mã 1001 thì vẫn reconnect [T✓ `testReconnect_gracefulServerClose_reconnectsWithBackoff`, `testAuth_serverClose1001_isNotAuthFailure`]: cả hai khẳng định phần tử `Reconnecting` đầu tiên là `Reconnecting(1, 300L)` (300 là giá trị giả của `random`, nên không kiểm công thức), có lần `Connected` thứ hai, tối thiểu 2 request; test thứ nhất còn kiểm thời gian ảo tăng ít nhất 300 ms, test thứ hai kiểm không có `SessionExpired`. [?] Các mã đóng bình thường khác (ví dụ 1000) chưa có test.
- `onClosing` với mã thường thì đáp `close(1000)` rồi chờ `onClosed` [C:178].
- Các nhánh xác thực không phát `WsEvent.Closed`; chỉ `SessionExpired`. [T✓ cho 401, 403 và đóng 4001 (`testAuth_upgradeHttp401_*`, `testAuth_upgradeHttp403_*`, `testAuth_serverClose4001_*`)]: `events == [SessionExpired]` được so bằng equality, nhưng lấy ngay sau khi `SessionExpired` xuất hiện, trước đoạn chờ 1 s, nên một sự kiện đến muộn hơn sẽ không bị bắt. Ba test này còn kiểm: `Failed` có `reason` chứa mã (kiểm `contains`, không phải chuỗi đầy đủ), không có `Reconnecting`, state và số state không đổi sau 1 s, đúng 1 request.
- [?] Trong `4001..4003` chỉ có 4001 được test. 4002, 4003 và các biên 4000, 4004 chưa có test; sửa biên của `code in 4001..4003` có thể không làm test nào đỏ (chưa chạy mutation).
- [?] Nhánh `4001..4003` trong `onClosed` có vẻ không với tới được trong luồng thông thường: `onClosing` chạy trước, gọi `handleAuthFailure` và đặt `webSocket = null`, nên `onClosed` bị loại bởi kiểm tra danh tính. Suy luận từ đọc code, chưa chứng minh; test 4001 không phân biệt `onClosing` với `onClosed`.
- `disconnect()` đặt `webSocket = null` nên các callback muộn của socket cũ bị bỏ qua nhờ so sánh danh tính [C:141, 147, 173, 182, 191]; vì vậy `disconnect()` chủ động không phát `Closed` [?] (không test nào kiểm sự kiện sau `disconnect()`).
- [T✓ `testDisconnect_afterConnected_noReconnectEvenPastMaxBackoff`]: sau `disconnect()` state là `Disconnected`, server thấy frame đóng mã 1000, không có `Reconnecting` trong 600 ms (lớn hơn `maxDelayMs` = 200), đúng 1 request. Ghi chép `n1b` trong `KNOWN_GAPS.md` suy luận rằng test này được bảo vệ bởi `webSocket = null`, không phải bởi cờ `manualDisconnect`.
- [T✓ `testDisconnect_duringReconnecting_cancelsPendingReconnect`]: chạy trên `Dispatchers.Default` (thời gian thực). Khi đang `Reconnecting(1, 1500)` thì `disconnect()` đưa về `Disconnected`; sau 2,5 s (lớn hơn trễ 1,5 s) không có `Connecting`, `Reconnecting`, `Connected` mới, đúng 1 request; `random.nextLong` được gọi đúng 1 lần cho mỗi lần lên lịch. Test khóa hành vi, không khóa cơ chế (hủy job hay cờ), xem `n2b`, `tok4a`, `tok4b`.
- `Failed` chỉ thoát được bằng một `connect()` mới.
- `state` là `StateFlow`: người quan sát có thể không thấy mọi chuyển trạng thái trung gian (ví dụ `Connecting` rồi `Connected` rất nhanh).
- [?] Nếu coroutine gọi `connect()` bị hủy trong lúc `tokenProvider` đang chờ, ngoại lệ hủy được ném lại [C:77-78] và state có vẻ vẫn là `Connecting` mà không có socket. Test chỉ khẳng định không có `Reconnecting` và không có request tới server, không khẳng định state [T✓ `testToken_cancelWhileProviderWaiting_noReconnect`, WsTokenTest:403-405].

## 6. Xác thực bằng `tokenProvider`

- Gọi ở mỗi lần kết nối hoặc reconnect, không cache [C:74-76] [T✓ `testToken_reconnectCallsProviderAgain`]: request đầu mang `Bearer tok-1`, sau khi server đóng 1001 request thứ hai mang `Bearer tok-2`, số lần gọi provider ≥ 2.
- Provider là null thì không gửi header [T✓ `testToken_noProvider_noAuthorizationHeader`: header là null]. Provider có thì header là `Bearer <token>` [T✓ `testToken_headerSentOnUpgrade`: `Bearer tok-1`].
- Trả null thì `Failed("Token unavailable")` + `SessionExpired`, không mở socket, không reconnect [C:86-88]. [T✓ `testToken_providerReturnsNull_noSocketOpened`] cho: có một state `Failed`, `events` chứa `SessionExpired` (kiểm `contains`), không có `Reconnecting`, 0 request trong 500 ms, `reason` không chứa `tok-`. [?] Chuỗi chính xác `"Token unavailable"` không được test khóa: theo đọc thân test, đổi chuỗi này không làm test nào đỏ (chưa chạy mutation).
- Ném lỗi (không phải hủy) thì `handleClosure(1006, message ?: "Token provider error")`, vào backoff [C:79-82]. [T✓ `testToken_providerThrows_entersBackoff`] cho: lần gọi đầu ném `IOException`, state sang `Reconnecting`, sau đó `Connected`, request mang `Bearer tok-1`, số lần gọi ≥ 2. [?] Không test nào khẳng định mã 1006, nội dung `Closed(...)`, `attempt` hoặc trễ của `Reconnecting` trong nhánh này.
- `CancellationException` được ném lại và không reconnect [T✓ `testToken_cancelWhileProviderWaiting_noReconnect`].
- `disconnect()` trong lúc provider chờ thì không mở socket, server nhận 0 request, state `Disconnected` [T✓ `testToken_disconnectWhileProviderWaiting_noSocketOpened`, WsTokenTest:357-365; code C:84, 94].
- Không có đường refresh token cho WebSocket: nếu `getAccessToken()` trả token hết hạn thì server trả 401 và client sang `Failed` + `SessionExpired`. Hợp đồng của `TokenStore.getAccessToken()` (có tự làm mới hay không) chưa được xác định và chưa có bản cài đặt trong repo.

## 7. Reconnect và backoff

Mặc định: `initialDelayMs = 1_000`, `maxDelayMs = 30_000`, `stableThresholdMs = 10_000` [C:26-28].

Công thức [C:236-240], với `attempt` đã tăng trước khi tính [C:226]:

- `trần = min(initialDelayMs × 2^attempt, maxDelayMs)`
- `delay = random.nextLong(0, trần + 1)`, tức ngẫu nhiên đều trong [0, trần].

Hệ quả: trần của lần reconnect đầu là **2 s** (không phải 1 s), rồi 4, 8, 16, 30, 30... giây [T✓ `testBackoff_consecutiveFailures_*`, WsBackoffTest:126-140, kèm thời gian ảo ≥ 60 000 ms ở :144].

`attempt` về 0 khi có `connect()` mới, hoặc khi đóng mà kết nối đã sống ≥ `stableThresholdMs` [C:216-218] [T `testBackoff_stableForThreshold_resetsAttempt`, `testBackoff_stableJustBelowThreshold_doesNotResetAttempt`]. Đóng ngay sau khi mở thì không reset [T `testBackoff_closeRightAfterOpen_doesNotResetAttempt`].

Lỗi không phải xác thực thì reconnect không giới hạn số lần [C:190-198]. [T✓ `testReconnect_upgradeRejectedHttp500_reconnectsWithBackoff`] chỉ cho HTTP 500: `Reconnecting(1, 300L)` xuất hiện trước `Connected`, thời gian ảo tăng ít nhất 300 ms, tối thiểu 2 request. [?] HTTP 4xx khác 401/403, mất mạng (không có response), lỗi TLS hoặc pinning (không có response nên mã là 0) cùng đi vào `handleClosure(1006)` theo đọc code nhưng chưa có test riêng.

## 8. Sự kiện

`WsEvent`: `PacketReceived(packet)`, `ParseError(rawMessage, error)`, `Closed(code, reason)`, `SessionExpired`.

- Kênh là `SharedFlow` không replay, `extraBufferCapacity = 64` [C:37]. Sự kiện phát khi chưa có collector sẽ mất. Phải subscribe trước `connect()` (các test đều làm vậy).
- `Closed` được phát ở mỗi lần đóng không phải xác thực, kể cả mã 1006 giả do lỗi mạng hoặc lỗi provider [C:201-204].
- **Thứ tự giao**: mỗi sự kiện là một `scope.launch` riêng [C:151, 157, 162, 166]. Với dispatcher tuần tự (test) thứ tự được giữ; với `Dispatchers.IO` (production) không có gì đảm bảo hai sự kiện liên tiếp đến đúng thứ tự [?]. Test `testReceive_malformedJson_emitsParseErrorThenKeepsReceiving` khẳng định thứ tự ParseError rồi PacketReceived (WsReceiveTest:208-209) nhưng chạy trên `StandardTestDispatcher` nên không phát hiện được lỗi này.

## 9. Ranh giới mã hóa đầu-cuối

Trong các file đã đọc, `core:network` không mã hóa hay giải mã nội dung. Nó chỉ kiểm `nonce` và `payload` là base64 hợp lệ và giới hạn kích thước (DESIGN §7; mutation `r1`, `r2`). Phần mã hóa (Tink) thuộc nơi khác; chưa có bằng chứng về vị trí.

## 10. Bảng truy vết (theo tên test)

| Quy tắc | Test | Mutant liên quan (từ ghi chép hiện có) |
|---|---|---|
| Chỉ `wss://` | `testWs_urlRejected` | — |
| Gói tin: round trip, thiếu trường, type lạ | `testPacket_roundTrip`, `testPacket_missingFieldsThrows`, `testPacket_unknownTypeMapsToUnknown` | — |
| Nhận: hợp lệ, JSON hỏng, base64, quá cỡ | `testReceive_*` (5 test) | `r1`, `r2` (base64) |
| Gửi | `testSend_*` (4 test) | — |
| Xác thực 4001, 401, 403, 1001 | `testAuth_*` (4 test) | — |
| Backoff và reset | `testBackoff_*` (4 test) | — |
| Reconnect 500 và đóng bình thường | `testReconnect_*` (2 test) | n2b (SURVIVED) |
| Disconnect | `testDisconnect_afterConnected_*`, `testDisconnect_duringReconnecting_*` | — |
| tokenProvider | `testToken_*` (7 test) | tok4a, tok4b (SURVIVED riêng, KILLED khi xóa cả hai chốt), tok5 (KILLED bởi `testToken_reconnectCallsProviderAgain`), tok6 (SURVIVED), n1b |

Cột mutant chỉ gồm điều đã có trong ghi chép phiên; các ô trống không có nghĩa là không có mutant. Đối chiếu đầy đủ cần `KNOWN_GAPS.md`.

## 11. Chưa chứng minh và việc chờ chủ dự án quyết

**Chờ quyết**

1. WebSocket có cần đường refresh token không, và hợp đồng của `TokenStore.getAccessToken()` là gì.
2. Thứ tự sự kiện có cần được đảm bảo trên production không.
3. Lỗi TLS và pinning có nên reconnect vô hạn không.
4. Token chứa ký tự không hợp lệ cho header nên được xử lý thế nào (xem dưới).

**Chưa chứng minh hoặc chưa có test** (đều là [?])

- Thứ tự sự kiện trên `Dispatchers.IO` (mục 8).
- `disconnect()` rồi `connect()` ngay khi provider đang chờ: `connect()` đặt lại `manualDisconnect = false` [C:56], coroutine cũ có thể vẫn mở một socket thứ hai; dòng [C:102-103] ghi đè `webSocket` mà không đóng socket cũ. Không có test cho tổ hợp này.
- `header("Authorization", ...)` [C:91] nằm ngoài `try`. Token chứa ký tự không hợp lệ làm ném `IllegalArgumentException`: ở lần `connect()` đầu lỗi đến tay bên gọi; ở đường reconnect lỗi nằm trong `scope.launch` không có handler và có thể làm sập tiến trình.
- Lỗi TLS và pinning trên WebSocket: các test pinning hiện có dùng cuộc gọi HTTP thường (NetworkUnitTest:375-385), không phải WebSocket.
- Cận dưới của jitter: test chỉ khẳng định phần tử thứ hai của cặp `(from, until)` (WsBackoffTest:137), nên giá trị `from = 0` chưa được khóa. Đây là ứng viên mutation chưa chạy.
- Trạng thái sau khi hủy `connect()` (mục 5).
- `QueueFull` khi socket đang đóng (mục 4); frame nhị phân; `PING`/`PONG` mức ứng dụng.
- `n2b` (một lần `KILLED_UNEXPECTED`), `k5`, `tok4a`, `tok4b`, `tok6`: xem `KNOWN_GAPS.md`.
- Các điểm lộ ra khi đọc thân test ngày 2026-12-05 (đều [?], chi tiết ở mục 5 đến 7): mã 4002, 4003 và biên 4000, 4004 chưa có test; chuỗi `"Token unavailable"` chưa được khóa; nhánh `onClosed` của `4001..4003` có thể không với tới được; test auth kiểm `events` trước đoạn chờ 1 s; HTTP 4xx khác, mất mạng, TLS và pinning chưa có test; `Closed(1006, ...)` khi provider ném lỗi chưa được khẳng định.

## 12. Mâu thuẫn tài liệu cần sửa

- Đã sửa ngày 2026-12-05: `DESIGN.md` §2 (không còn nói chưa có header `Authorization`) và §8 (đã ghi `"Token unavailable"`). Chưa rà các mâu thuẫn khác.