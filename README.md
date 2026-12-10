# LiveShot: giao ảnh sự kiện tức thì (bản đầu cho Sony a6500 + Android)

> **LiveShot** là app Android giao ảnh sự kiện ngay khi vừa chụp. Cắm máy Sony a6500 vào điện thoại, mỗi tấm vừa bấm máy được gửi thẳng lên một trang web riêng.
> Khách quét mã QR là **xem và tải ảnh** trên điện thoại của mình, **không cần cài app hay đăng nhập**.
> Sau sự kiện, cô dâu chú rể nhận một link riêng để chọn những tấm muốn chỉnh. App tự gom đúng các file RAW đó cho bạn, không phải dò số file bằng tay.

Cách hoạt động: **a6500 → cáp OTG → điện thoại Android (app LiveShot) → Supabase → khách quét QR xem ảnh**

| Phần | Thư mục | Chạy ở đâu |
|---|---|---|
| App chụp & gửi ảnh | `android/` | Điện thoại Android 10 trở lên |
| Trang xem ảnh (khách) và chọn ảnh (dâu rể) | `web/` | GitHub Pages (miễn phí) |
| Cơ sở dữ liệu + kho ảnh | `supabase/schema.sql` | Supabase (gói miễn phí) |

Bạn không cần cài Android Studio: GitHub sẽ tự build file APK giúp bạn.

---

## Bước 1. Tạo Supabase (khoảng 5 phút)

1. Vào https://supabase.com, đăng ký rồi bấm **New project**. Region nên chọn **Singapore**.
2. Mở **SQL Editor → New query**, dán toàn bộ nội dung `supabase/schema.sql` vào rồi bấm **Run**.
3. Vào **Authentication → Users → Add user → Create new user**. Nhập email và mật khẩu của bạn, tick **Auto Confirm User**. Đây là tài khoản nhiếp ảnh gia.
4. Vào **Project Settings → API** (hoặc **API Keys**) và chép lại 2 thứ:
   - **Project URL**, có dạng `https://abcxyz.supabase.co`
   - **anon public key**, hoặc **publishable key** nếu project mới

## Bước 2. Đưa code lên GitHub (khoảng 5 phút)

1. Tạo repo mới trên GitHub, đặt tên ví dụ `liveshot` và để chế độ **Public**. GitHub Pages miễn phí chỉ dùng được với repo public. Khoá anon được thiết kế để công khai nên không sao.
2. Mở file `web/config.js`, điền Project URL và anon key vào.
3. Đẩy code lên:
   ```bash
   cd liveshot
   git init -b main
   git add .
   git commit -m "LiveShot v0.1"
   git remote add origin https://github.com/<ten-ban>/liveshot.git
   git push -u origin main
   ```
4. Trong repo, vào **Settings → Pages → Source** và chọn **GitHub Actions**.
5. Vào tab **Actions**:
   - **Deploy web**: nếu lần chạy đầu bị đỏ vì chưa bật Pages, bấm **Re-run all jobs**. Khi xong, trang web nằm ở `https://<ten-ban>.github.io/liveshot`.
   - **Build APK**: khi chạy xong, kéo xuống mục **Artifacts** và tải `LiveShot-apk` (file zip chứa `app-debug.apk`).

## Bước 3. Cài app lên điện thoại

1. Giải nén, chép `app-debug.apk` sang điện thoại rồi mở ra cài. Nếu được hỏi thì cho phép "cài từ nguồn không xác định".
2. Mở LiveShot. Màn hình Cài đặt sẽ hiện ra, bạn điền:
   - Supabase URL và anon key (lấy ở Bước 1)
   - Web URL: `https://<ten-ban>.github.io/liveshot`
   - Email và mật khẩu đã tạo ở Bước 1
3. Bấm **Lưu & đăng nhập**.

## Bước 4. Cài đặt máy Sony a6500

| Menu | Giá trị |
|---|---|
| ⚙ Setup → **USB Connection** | **PC Remote** |
| ⚙ Setup → **USB Power Supply** | **Off**, để máy ảnh không rút pin điện thoại |
| 📷 → **Quality** | **RAW & JPEG** (JPG để gửi khách, RAW để chỉnh sau) |

Cáp cần dùng: **OTG USB-C (hoặc Micro-USB, tuỳ cổng điện thoại) sang Micro-USB** cho a6500. Cắm vào thì Android sẽ hỏi "Mở LiveShot?", bạn bấm OK.
Khi dòng trạng thái hiện **✅ Đã kết nối** là có thể chụp.

## Hướng dẫn sử dụng

> Đã làm xong Bước 1 đến Bước 4 ở trên? Dưới đây là cách dùng app trong một buổi chụp thực tế.

### 🗓 Trước buổi chụp

1. **Chỉnh máy ảnh** như ở Bước 4: USB Connection = PC Remote, USB Power Supply = Off, Quality = RAW & JPEG.
2. Mở LiveShot, bấm **➕ Sự kiện mới** rồi đặt tên, ví dụ `Cưới Minh & Lan`.
3. Bấm **📱 Mã QR cho khách**. Chụp màn hình hoặc chia sẻ link để in QR đặt lên các bàn tiệc.
4. Chọn **preset màu** cho ảnh gửi khách và bật **Tự cân sáng** nếu cần.

### 📸 Trong buổi chụp

1. Cắm máy ảnh vào điện thoại bằng cáp OTG. Khi được hỏi "Mở LiveShot?", bấm **OK**.
2. Thấy dòng **✅ Đã kết nối** thì cứ chụp như bình thường.
3. Mỗi tấm chụp sẽ được xử lý tự động:

| Việc | Chi tiết |
|---|---|
| 💾 Lưu bản gốc | JPG + ARW nằm trên điện thoại (`Android/data/app.liveshot/files/events/...`) |
| ☁️ Gửi lên mạng | Thu về 2048px, áp preset màu rồi gửi. Khách thấy ảnh sau vài giây, trang tự cập nhật |
| 📴 Mất mạng | Ảnh nằm trong hàng chờ và tự gửi lại khi có mạng |

> ⚠️ **Nhớ chọn đúng sự kiện trước khi chụp.** Nếu chưa chọn sự kiện nào, ảnh chỉ lưu trên điện thoại chứ không gửi cho khách.
>
> 🔋 Giữ app mở suốt buổi chụp (app đã tự bật chế độ không tắt màn hình) và nên cắm sạc dự phòng cho điện thoại.

### 💌 Sau buổi chụp

1. Bấm **💌 Gửi link chọn ảnh cho dâu rể** và gửi qua Zalo hoặc Messenger.
2. Cô dâu chú rể mở link, bấm **♥** vào ảnh muốn chỉnh, thêm ghi chú nếu cần, rồi bấm **Gửi lựa chọn**.
3. Bạn bấm **📂 Xuất RAW ảnh dâu rể đã chọn**. App chép đúng các file `.ARW` được chọn vào `Download/LiveShot/<tên sự kiện>/`, kèm `danh-sach-anh-chon.txt` chứa ghi chú.
4. Cắm điện thoại vào máy tính, chép thư mục này ra rồi mở bằng **Lightroom** để chỉnh.

### 🧹 Dọn dẹp

Supabase miễn phí chứa được khoảng 2.000 ảnh. Hãy xoá sự kiện cũ (Supabase → Table Editor → `events`) khi không cần nữa.

---

## Giới hạn của bản 0.1

- **Chưa thử trên a6500 thật.** Phần kết nối viết theo giao thức PTP của Sony ở chế độ PC Remote, cách mà gphoto2 và Imaging Edge đang dùng. Nếu lần đầu cắm máy mà báo lỗi, hãy chụp màn hình dòng trạng thái gửi lại để sửa.
- Tìm ảnh bằng selfie, gắn logo studio và album có PIN chưa làm.
- Supabase miễn phí có 1 GB kho ảnh, tương đương khoảng 2.000 ảnh 2048px. Hãy xoá sự kiện cũ trong Supabase (Table Editor → events) khi không cần nữa.
- Giữ app mở trong lúc chụp. App đã tự bật chế độ không tắt màn hình. Nên cắm sạc dự phòng cho điện thoại.

## Cấu trúc code

```
android/app/src/main/java/app/liveshot/
  PtpCamera.kt     giao thức PTP + phần mở rộng Sony (USB)
  CameraWorker.kt  luồng chờ ảnh mới từ máy ảnh và kéo file về
  ImageProc.kt     thu nhỏ, xoay, preset màu, tự cân sáng
  Uploader.kt      hàng chờ gửi ảnh, tự thử lại khi mất mạng
  Supa.kt          gọi Supabase (đăng nhập, sự kiện, ảnh, ảnh được chọn)
  MainActivity.kt  giao diện
web/
  g.html     trang khách (quét QR)
  pick.html  trang dâu rể chọn ảnh
supabase/schema.sql  bảng, phân quyền, hàm, kho ảnh
```
