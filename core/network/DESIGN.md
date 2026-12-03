# Tài liệu Thiết kế Mạng (`core:network`)

## 1. Cơ chế Xác thực WebSocket
- WebSocket kết nối qua URL mã hóa `wss://`.
- Token xác thực được truyền qua HTTP Header `Authorization: Bearer <token>` trong quá trình WSS handshake hoặc query parameter `?token=<access_token>`.
- Nếu handshake nhận phản hồi 401 hoặc 403, WebSocket client đóng kết nối, chuyển trạng thái `WsState.Failed("Auth failed")`, phát sự kiện `WsEvent.SessionExpired` và không thực hiện reconnect.

## 2. Quyết định cần chủ dự án
- Thống nhất cơ chế truyền Token cho WebSocket server: qua Header `Authorization: Bearer` trong HTTP Upgrade request hay qua Query parameter `?token=` hay qua First Message Handshake Packet. Hiện tại client hỗ trợ Header/Query parameter trên URL `wss://`.
