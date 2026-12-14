# SiConnect — Android Native Zero-Latency Screen Mirroring

**SiConnect** là dự án mã nguồn mở gồm 2 ứng dụng Android Native viết hoàn toàn bằng **Kotlin** (Min SDK 24 / Target SDK 35) nằm trong cùng một **Multi-module Gradle Project**, giúp truyền màn hình từ điện thoại Android sang **Android TV / TV Box** với độ trễ siêu thấp trên mạng LAN (< 50ms) và hỗ trợ mở rộng qua Internet Relay.

---

## 1. Cấu trúc dự án Multi-module

```text
SiConnect/
├── shared/    # Thư viện dùng chung: Binary Packet Protocol, Handshake JSON, TouchEvent, NetworkUtils
├── receiver/  # App cài trên Android TV / TV Box (QR Code, 6-digit PIN, mDNS, Zero-Buffer Decoder)
├── sender/    # App cài trên Điện thoại Android (QR Scanner CameraX+MLKit, MediaProjection, H.264 Low-Latency)
├── docs/      # Trang GitHub Pages tối giản (2 nút tải trực tiếp cho TV Box & Điện thoại)
└── .github/workflows/build-apk.yml  # CI/CD tự động build và tạo GitHub Release đính kèm 2 file APK
```

### Kiến trúc truyền dẫn độ trễ bằng 0 (Zero-Latency Pipeline)
- **Encoder (`:sender`)**: `MediaProjection` → `VirtualDisplay` → `MediaCodec` (`video/avc`) cấu hình `BITRATE_MODE_CBR`, `KEY_I_FRAME_INTERVAL = 1`, `KEY_PRIORITY = 0`, `KEY_LATENCY = 0` & `KEY_LOW_LATENCY = 1` (API 30+).
- **Binary Framing Protocol (`:shared`)** chạy trên Socket bật `TCP_NODELAY = true` (tắt Nagle):
  - `[1 byte PacketType]`: `0x01=VideoConfig (SPS/PPS)`, `0x02=VideoFrame`, `0x03=AudioFrame`, `0x04=TouchEvent`, `0x05=Handshake`, `0x06=Control`, `0x07=Heartbeat`
  - `[8 bytes Timestamp (Long)]`
  - `[4 bytes PayloadLength (Int)]`
  - `[N bytes Raw Payload]`
- **Decoder (`:receiver`)**: Giải mã phần cứng `MediaCodec` gắn thẳng `Surface` của `AspectRatioSurfaceView`, gọi `releaseOutputBuffer(index, true)` ngay lập tức (**Zero-Buffer**), tự động giữ nguyên tỷ lệ khung hình khi xoay dọc/ngang (Portrait ↔ Landscape).

---

## 2. Cách build APK trực tiếp trên máy

Yêu cầu **JDK 17** và **Android SDK (API 35)** (hoặc mở trực tiếp thư mục `SiConnect` bằng **Android Studio**):

```bash
gradle :sender:assembleStandardRelease :sender:assembleRemoteRelease :receiver:assembleRelease
```

File APK xuất ra tại:
- `sender/build/outputs/apk/standard/release/sender-standard-release.apk` *(Bản tiêu chuẩn không dùng quyền Trợ năng — khuyến nghị)*
- `sender/build/outputs/apk/remote/release/sender-remote-release.apk` *(Bản mở rộng hỗ trợ điều khiển ngược từ chuột TV)*
- `receiver/build/outputs/apk/release/receiver-release.apk`

> **Cố định chữ ký APK (giảm cảnh báo Play Protect & cho phép cập nhật đè):**
> Thêm 4 GitHub Secrets vào **Settings → Secrets and variables → Actions**:
> `SIGNING_KEYSTORE_BASE64`, `SIGNING_STORE_PASSWORD`, `SIGNING_KEY_ALIAS`, `SIGNING_KEY_PASSWORD`.

---

## 3. Hướng dẫn bật GitHub Pages & lấy link tải APK trực tiếp

Sau khi đẩy (push) mã nguồn lên GitHub Repository của bạn (nhánh `main`):

### Bước 1: Chờ GitHub Actions tự động đóng gói APK
1. Vào tab **Actions** trên GitHub repository.
2. Workflow **`Build & Release SiConnect APKs`** sẽ tự chạy khi push lên `main` (hoặc bấm **Run workflow** thủ công).
3. Khi hoàn tất, vào mục **Releases** ở cột bên phải — bạn sẽ thấy bản phát hành **`latest`** đã đính kèm sẵn 2 file cố định:
   - `tvbox-receiver.apk`
   - `mobile-sender.apk`

### Bước 2: Bật GitHub Pages cho trang tải nhanh (`docs/index.html`)
1. Vào **Settings** → **Pages** trên GitHub repository.
2. Ở mục **Build and deployment**:
   - **Source**: chọn **Deploy from a branch**
   - **Branch**: chọn **`main`** và thư mục **`/docs`** → bấm **Save**.
3. Sau 1–2 phút, GitHub sẽ cung cấp đường link trang tải:
   ```text
   https://<TEN_TAI_KHOAN>.github.io/<TEN_REPO>/
   ```
4. Trang `docs/index.html` **tự động nhận diện** `<TEN_TAI_KHOAN>` và `<TEN_REPO>` để trỏ 2 nút tải lớn thẳng tới file APK mới nhất:
   - **TẢI APP CHO TV BOX**: `https://github.com/<TEN_TAI_KHOAN>/<TEN_REPO>/releases/latest/download/tvbox-receiver.apk`
   - **TẢI APP CHO ĐIỆN THOẠI**: `https://github.com/<TEN_TAI_KHOAN>/<TEN_REPO>/releases/latest/download/mobile-sender.apk`

Chỉ cần mở trình duyệt trên TV Box vào đúng đường link GitHub Pages ở trên là có thể bấm tải và cài đặt ngay không cần đăng nhập!
