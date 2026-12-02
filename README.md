# SteadyCam + STEADY (gyro)

SteadyCam = app Android kecil yang merekam video **dan** gyro 200 Hz di jam yang sama.
STEADY membaca hasilnya dan menstabilkan video dengan data gyro (cara kerja mirip iPhone / Gyroflow).

Hasil rekaman ada di `Download/SteadyCam/<tanggal_jam>/`:
`video.mp4`, `gyro.csv`, `frames.csv` (timestamp tiap frame), `meta.json` (focal length, dll.)

## 1. Build APK tanpa PC (GitHub Actions)
Di Termux:
```
pkg install git
cd SteadyCam
git init -b main && git add . && git commit -m "SteadyCam"
git remote add origin https://github.com/<USERNAME>/SteadyCam.git   # repo kosong yang lo buat di github.com
git push -u origin main        # password = Personal Access Token (Settings > Developer settings > Tokens, scope "repo")
```
Buka repo > tab **Actions** > workflow "Build APK" > tunggu hijau (3-6 menit) > bagian **Artifacts** >
download `SteadyCam-debug-apk` (zip) > ekstrak > install `app-debug.apk` (izinkan "install dari sumber ini").
Kalau build merah: buka log-nya, kirim potongan error-nya ke Claude.

## 2. Rekam
- Buka SteadyCam, kasih izin kamera + mic. Layar dikunci portrait.
- Default: **EIS HP OFF** dan **OIS OFF** (footage mentah cocok dengan gyro mentah).
  Kalau gambar terlalu blur di cahaya redup, coba OIS ON (akurasi gyro sedikit turun).
- 1920x1080 / 30 fps dulu buat tes. 4K muncul kalau didukung HP.
- Tekan REKAM, jalan/gerak seperti biasa, tekan STOP. Status bawah layar nunjukin jumlah frame & sampel gyro
  (gyro harus ~200 sampel per detik; kalau jauh lebih sedikit, HP membatasi sensor).

## 3. Stabilkan di Termux
```
termux-setup-storage
cd ~/steady      # folder STEADY
python steady.py --session ~/storage/downloads/SteadyCam/<tanggal_jam> --preset smooth --crf 14
```
Output: `video_steady.mp4` di folder yang sama. Bagian "gyro sync" di akhir log harus punya `cosine` > 0.8
dan `used: True`. Kalau `used: False`, sinkron gagal dan STEADY otomatis balik ke optical flow.

Opsi berguna: `--preset ultra|cinematic|tripod`, `--crop 12`, `--rolling 0.5`, `--horizon`.
Kalau meta.json bilang `timestamp_source: UNKNOWN`, STEADY otomatis pakai mode jam-tidak-sama (`--clock-unknown`).

## Catatan jujur
- Dikompilasi-cek terhadap android.jar API 34 (Kotlin 1.9.24) tapi **belum pernah jalan di HP**.
  Versi pertama bisa punya bug runtime; kirim pesan error / klip hasilnya.
- Axis gyro, offset waktu, dan skala focal dicari otomatis oleh STEADY dari gerakan video; kalau kontras video sangat rendah
  (tembok polos, gelap) pencocokan bisa gagal.
- Gyro cuma ngoreksi rotasi kamera. Goyang karena langkah (translasi / parallax) tidak bisa dihapus (iPhone juga begitu).
- Video 10-bit/HDR belum didukung. Mode landscape belum ada.
