# EsguiBridge v2.0.0

Plugin PaperMC (1.21+ / Java 21–25) yang mengimplementasikan **MC Bridge API Contract v2** secara penuh dan tetap kompatibel dengan data `orders/`, `mailbox/`, `/klaim`, dan `audit.log` dari v1.

## Cara Build `.jar` Menggunakan Builder Online (GitHub Actions)

1. Buat repository baru di GitHub (bisa Private).
2. Upload seluruh isi folder `EsguiBridge-v2` ini ke repository tersebut (termasuk folder `.github/workflows/build.yml`).
3. Buka tab **Actions** di GitHub → klik workflow **Build EsguiBridge v2** (atau jalankan **Run workflow**).
4. Setelah selesai (status hijau), unduh artifact **`EsguiBridge-2.0.0`** yang berisi file `EsguiBridge-2.0.0.jar`.

## Cara Pasang & Migrasi di Server (`panel.nexuscloud.id`)

1. **Backup** folder `plugins/EsguiBridge/` di File Manager panel sebelum mengganti `.jar`.
2. Hapus `EsguiBridge-1.0.0.jar` lalu upload `EsguiBridge-2.0.0.jar` ke folder `plugins/`.
3. Sesuaikan `plugins/EsguiBridge/config.yml` (atau tambahkan bagian baru ke `config.yml` lama):
   - **`keys.k1`**: isi dengan nilai `secret` Anda saat ini agar tidak berubah.
   - **`signature-mode`**:
     - Gunakan `hybrid` jika backend web (`mc-esgui`) masih memakai signature v1 dan ingin migrasi bertahap.
     - Ubah ke `v2` setelah backend web sudah memakai signature v2 (`X-Bridge-Key-Id` + `canonicalRequest`).
   - **`tls`**:
     - Di panel Anda sudah ada file sertifikat di `ssl/cert.pem` dan `ssl/privkey.pem`, jadi `tls.enabled: true` akan otomatis menyalakan **HTTPS** langsung di port `19384`.
     - *(Jika sertifikat di `ssl/` adalah self-signed, pastikan backend web Node.js menerima cert/CA tersebut, atau gunakan Let's Encrypt dari menu `/ssl` panel.)*
4. Restart server Minecraft dari panel.
5. Cek log console saat startup: pastikan muncul pesan:
   `EsguiBridge v2.0.0 aktif (signature-mode=..., tls=true)`

## Daftar Endpoint & Command yang Tersedia

- **Command Game:** `/klaim`, `/mcbridge link <kode>`, `/mcbridge status`
- **Health & Discovery:** `GET /bridge/health` (`apiVersion: 2`, `capabilities`)
- **Pairing:** `POST /bridge/link/request`, `GET /bridge/link/:code`
- **Personal:** `GET /bridge/player/:mcUsername`, `.../inventory`, `.../jobs`, `.../quests`, `.../riwayat`
- **Orders:** `POST /bridge/orders` (`maxOrderTotal`, `deliverIfOffline`, `Idempotency-Key`)
- **Publik (Cache + ETag):** `GET /bridge/shop`, `GET /bridge/jobs`, `GET /bridge/quests`, `GET /bridge/leaderboard`, `GET /bridge/server/status`

## Catatan Keamanan (`online-mode=false`)

Server Anda memakai `online-mode=false` dengan `white-list=true` dan belum memasang plugin login (`AuthMe`/`nLogin`). Jika nanti `white-list` dimatikan agar server terbuka untuk umum, disarankan memasang `AuthMe` atau `nLogin` — `EsguiBridge v2` akan otomatis mendeteksi dan mewajibkan pemain `/login` sebelum bisa memakai `/mcbridge link <kode>`.
