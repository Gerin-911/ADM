# Thiết kế Giao thức Mật mã - Module `core:crypto` (ADM Protocol v1)

## 1. Tổng quan & Mục tiêu An toàn
Module `core:crypto` cung cấp cơ chế mã hóa đầu-cuối (End-to-End Encryption - E2EE) cho ứng dụng chat ngẫu nhiên ẩn danh ADM.
- **Không phụ thuộc Server:** Máy chủ chỉ chuyển tiếp gói tin, hoàn toàn không có khả năng đọc bản rõ hay suy xuất khóa mã hóa.
- **Bảo vệ chống MITM:** Sử dụng giao thức cam kết khóa (Commitment Scheme) kết hợp Mã an toàn SAS (Short Authentication String).
- **Forward Secrecy:** Sử dụng khóa X25519 tạm thời (ephemeral key pair) cho mỗi phiên chat, hủy khóa ngay sau khi thiết lập.

---

## 2. Chi tiết Giao thức Bắt tay (Key Exchange & Commitment)

### Bước 2.1: Sinh khóa & Cam kết (Commitment)
1. Mỗi bên ($A$ và $B$) tự sinh cặp khóa X25519 tạm thời:
   - `privateKey`: 32 byte ngẫu nhiên an toàn (sử dụng `X25519.generatePrivateKey()`).
   - `publicKey`: 32 byte (`X25519.publicFromPrivate(privateKey)`).
2. Sinh nonce cam kết ngẫu nhiên: `commitmentNonce` (16 byte).
3. Tính Commitment Hash:
   $$\text{commitment} = \text{SHA-256}(\text{publicKey} \parallel \text{commitmentNonce})$$
4. **Quy tắc gửi:** Hai bên trao đổi `commitment` trước. Chỉ sau khi đã nhận `commitment` từ đối phương mới được gửi `publicKey` và `commitmentNonce`.

### Bước 2.2: Xác minh Cam kết & Phân vai (Role Assignment)
1. Kiểm tra cam kết: Bên nhận tính lại $\text{SHA-256}(\text{peerPublicKey} \parallel \text{peerNonce})$ và so sánh với `peerCommitment` đã nhận trước đó. Nếu không khớp, **HỦY PHIÊN NGAY LẬP TỨC**.
2. Phân vai: So sánh `publicKey_A` và `publicKey_B` theo thứ tự từ điển (unsigned byte array comparison):
   - Bên có khóa công khai nhỏ hơn làm **Vai A** (`SessionRole.ROLE_A`).
   - Bên có khóa công khai lớn hơn làm **Vai B** (`SessionRole.ROLE_B`).
   *(Trường hợp 2 khóa bằng nhau sẽ hủy phiên)*.

---

## 3. Rút Khóa (Key Derivation - HKDF-SHA256)

1. **Tính Shared Secret:**
   $$\text{sharedSecret} = \text{X25519}(\text{myPrivateKey}, \text{peerPublicKey})$$
2. **Kiểm tra Điểm Bậc Thấp (Low-order Point Check):**
   Nếu `sharedSecret` toàn số `0x00`, hủy phiên ngay lập tức để chống đòn tấn công điểm bậc thấp.
3. **Xóa Khóa Tạm:** Ghi đè số `0` vào mảng `myPrivateKey` ngay lập tức sau khi tính xong `sharedSecret`.
4. **Rút Khóa bằng HKDF-SHA256:**
   - `salt`: `"ADM-v1-Salt-2026"` (16 byte cố định cho phiên bản giao thức).
   - `info`: `"ADM-v1-Handshake" \parallel \text{publicKey\_A} \parallel \text{publicKey\_B}` (gắn chặt transcript giao thức).
   - Rút ra 96 byte dữ liệu từ `Hkdf.computeHkdf("HmacSha256", sharedSecret, salt, info, 96)`:
     - Byte `0..31`: `key_A_to_B` (Khóa mã hóa từ A sang B).
     - Byte `32..63`: `key_B_to_A` (Khóa mã hóa từ B sang A).
     - Byte `64..95`: `sasBytes` (Dùng sinh Mã an toàn SAS).

---

## 4. Mã hóa Tin nhắn (`SessionCipher`)

### Algorithmic Primitive: `XChaCha20Poly1305`
Sử dụng `com.google.crypto.tink.subtle.XChaCha20Poly1305` với khóa 256-bit (`key_A_to_B` hoặc `key_B_to_A`).
- **Lý do chọn XChaCha20Poly1305:**
  1. Nonce 192-bit (24 byte) ngẫu nhiên cho xác suất trùng không đáng kể, ngay cả khi thiết bị khởi động lại hay sinh nhiều gói tin.
  2. Tốc độ xử lý phần mềm vượt trội trên thiết bị di động không có hỗ trợ phần cứng AES.

### AAD (Associated Data) & Chống Replay / Reordering
Mỗi gói tin mã hóa gắn kèm dữ liệu xác thực bổ sung AAD:
$$\text{AAD} = \text{protocolVersion} \parallel \text{roomId} \parallel \text{direction (A->B / B->A)} \parallel \text{counter (big-endian 8 byte)}$$
- **Counter:** Tăng chính xác `1` sau mỗi tin gửi đi.
- **Chống Replay ở bên nhận:** Bên nhận lưu `highestReceivedCounter`. Chỉ chấp nhận tin nhắn có $\text{counter} > \text{highestReceivedCounter}$. Cho phép nhảy cách tin (do nghẽn mạng) nhưng từ chối hoàn toàn tin nhắn bị gửi lại hoặc lùi counter (`DecryptResult.Replay`).
- **Ngưỡng an toàn:** Từ chối mã hóa khi $\text{counter} \ge 2^{32} - 1$ và yêu cầu thiết lập lại phiên mới.
- **Padding:** Plaintext được thêm header độ dài 2 byte (big-endian) ở đầu, sau đó đệm số `0` (zero-padding) đến bội số gần nhất của 256 byte để che giấu kích thước thực tế của bản rõ.

---

## 5. Mã An toàn (`SafetyCode` / SAS)

Mã SAS sinh trực tiếp từ `sasBytes` (phụ thuộc vào `sharedSecret` và cả 2 `publicKey`):
1. **Dạng Emoji:** 7 Emoji được chọn từ bảng 64 Emoji cố định ($64^7 = 2^{42}$ độ phức tạp $\approx 42$ bit entropy).
2. **Dạng Chữ số:** 12 chữ số thập phân (40 bit entropy).

### Giải thích An toàn thu được
Việc gửi Cam kết (Commitment) trước khi gửi khóa công khai buộc kẻ tấn công MITM phải cam kết khóa của nó trước khi biết khóa của người dùng. Kẻ tấn công không thể điều chỉnh khóa công khai để tạo ra cùng mã SAS. Do đó, 42-bit entropy (7 Emoji / 12 chữ số) ngăn chặn đòn tấn công MITM chủ động với xác suất thành công $< 2^{-40}$ ($\approx 1$ trên $1.000$ tỷ).

---

## 6. Hủy Phiên (`close()`)

Khi gọi `SessionCipher.close()`:
- Tất cả các mảng byte khóa nội bộ (`keySend`, `keyReceive`, `sasBytes`) lập tức được lấp đầy bằng số `0`.
- Đánh dấu trạng thái phiên đã đóng. Mọi thao tác mã hóa/giải mã sau đó trả về `DecryptResult.SessionClosed`.
- **Ghi chú KDoc:** Do cơ chế quản lý bộ nhớ của JVM/Garbage Collector, việc xóa mảng byte chỉ là giải pháp giảm thiểu rủi ro tối đa trên heap, không thể đảm bảo tuyệt đối 100% bộ nhớ vật lý đã được xóa nếu GC đã từng copy mảng.

---

## 7. Mã hóa File / Media (`FileCipher`)

Sử dụng Streaming AEAD của Tink (`com.google.crypto.tink.subtle.AesGcmHkdfStreaming`):
- Sinh khóa 256-bit ngẫu nhiên cho từng file.
- Chia khối (segment size 4KB), ghi/đọc qua `InputStream` / `OutputStream` để không load toàn bộ file vào RAM.
- Tính `SHA-256` của **Bản Mã Hóa** (Ciphertext Hash).
- Mẫu trả về: `FileEncryptionResult(fileKey, ciphertextSha256, ciphertextSize)`.
- Bên nhận xác thực `ciphertextSha256` **TRƯỚC** khi thực hiện giải mã streaming.

---

## 8. Quản lý Android KeyStore (`KeyStoreManager`)

Sử dụng `AndroidKeyStoreWrapper` kế thừa interface `KeyWrapper`:
- Tạo/truy xuất khóa `AES/GCM/NoPadding` 256-bit không xuất được (non-exportable) trong Android KeyStore (`AndroidKeyStore`).
- Cung cấp API `wrapKey(plainBytes)` và `unwrapKey(encryptedBytes)` để bảo vệ khóa/passphrase SQLCipher.
- Interface `KeyWrapper` cho phép viết Unit Test giả lập (`FakeKeyWrapper`) trên JVM mà không phụ thuộc thiết bị Android thật.
