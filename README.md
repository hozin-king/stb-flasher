# STB Flasher

Satu APK, dua modul vendor — flash STB dan modem langsung dari HP Android
(root) lewat USB OTG, tanpa PC, tanpa Termux/chroot.

- **Amlogic S905X (p212)** — flash ROM HG680P dan sejenisnya lewat
  burn mode (ADNL / OPTIMUS).
- **Huawei E5577 (MiFi)** — baca info AT, hitung flash code, baca NV hash,
  masukkan kode unlock, dan **flash firmware Balong dari dalam aplikasi**
  (21.180.99.05.00 lalu 21.200.05.00.00).

## Arsitektur: satu APK, engine per vendor

```
MainActivity (tab Amlogic / Huawei)
  ├── VendorModule (kontrak tiap modul vendor)
  │     ├── FlashEngine ── AmlogicEngine (ADNL + OPTIMUS, Kotlin murni)
  │     └── HuaweiE5577Engine (AT + HDLC Balong, Kotlin murni)
  └── ModuleRegistry — daftar modul. Modul yang belum siap TIDAK
       didaftarkan sebagai engine (tanpa kode palsu/stub).
```

Modul vendor baru ditambahkan sebagai engine baru yang mengimplementasikan
`VendorModule` (atau `FlashEngine` untuk modul flash) — tanpa mengubah
modul yang sudah ada.

## Modul Amlogic S905X

Mekanisme: protokol burn Amlogic diimplementasi ulang di Kotlin di atas
Android USB Host API — turunan dari `ubt.py`/`pyamlboot`
([smartbox-tools](https://github.com/marufalfan8-blip/smartbox-tools),
flash STB dari HP root tanpa PC). Tidak ada Python, tidak ada Termux.

- Deteksi burn mode USB `0x1b8e:0xc003` (OPTIMUS) / `0x1b8e:0xc004` (ADNL).
- ROM picker: `aml_upgrade_package.img` (ADNL/OPTIMUS), paket partisi
  custom (.zip/.tar.gz — Pulpstone, Repark, CendrawasihTV), image SD
  mentah (Armbian, ditulis ke microSD).
- Info ROM: nama, ukuran, format, partisi, penanda chip WiFi.
- UBL (unlock bootloader): cek status kunci dulu (SocId + secure boot),
  lalu unlock lewat burn mode (tulis `bootloader.img`) atau lewat
  microSD (`u-boot-sd.bin` ala CendrawasihTV). Flash ROM baru jalan
  setelah UBL beres. Unit secure-boot/password-locked yang menolak
  image unsigned dideteksi dan ditolak terus terang.
- Flash satu ketuk, **erase bootloader selalu dimatikan**
  (setara `--no-erase-bootloader`), progres live + verify SHA-1 per
  partisi.
- Panduan berbahasa Indonesia di dalam aplikasi.

## Modul Huawei E5577

Mekanisme: E5577 memakai Auth V4 — tidak bisa unlock langsung pakai
kode kalkulator. Jalur yang didokumentasikan: flash firmware
21.180.99.05.00 (minta flash code dari IMEI) → baca NV hash
(`AT^NVRDEX=50503,0,128`) → hash dikonversi jadi kode unlock/NCK
lewat layanan → flash firmware 21.200.05.00.00 → pasang SIM operator
lain → masukkan kode.

Yang dilakukan aplikasi:
- Deteksi E5577 via USB OTG (modem `0x12D1:0x1C05`, download
  `0x12D1:0x1442`), baca IMEI/model/firmware/status kunci lewat AT.
- Hitung **flash code** dari IMEI (algo v1 publik).
- Baca NV hash (AT^NVRDEX) untuk unlock V4.
- Masukkan kode unlock (AT^CARDLOCK).
- **Flash firmware dari dalam aplikasi**: E5577 masuk download mode
  lewat AT^GODLOAD, lalu firmware .exe/.bin yang disediakan user
  diparse (header partisi Balong, verifikasi CRC, dekompresi zlib)
  dan ditulis per partisi lewat protokol HDLC — port Kotlin dari
  [forth32/balongflash](https://github.com/forth32/balongflash)
  (GPLv3): perintah 0x41/0x42/0x43, CRC16 X.25, 0x7E framing,
  `^DLOADVER?` / `^DATAMODE` / `^SIGNVER` / versi protokol 0x0C /
  identifikasi 0x45 / reset 0x0A.

Yang TIDAK dilakukan aplikasi (jujur, bukan disembunyikan):
- **NCK V4 tidak bisa dihitung di HP** — tidak ada kalkulasi V4 publik.
  Hash harus dikonversi lewat layanan (DC-Unlocker / situs unlock,
  berbayar). Aplikasi membaca hash dan memasukkan kode, bukan
  menghitungnya.
- Partisi firmware **LZMA tidak didukung** (tidak ada library LZMA di
  Android) — aplikasi menolak dengan pesan jelas.
- Jalur darurat (balong-usbdload + testpoint + `usbloader-5577.bin`)
  tidak ada di aplikasi; hanya didokumentasikan di panduan.

## Yang dibundle vs yang disediakan user

Dibundle di APK: kode aplikasi saja. **Tidak ada firmware, ROM, atau
file u-boot di dalam APK.** User menyediakan sendiri:
- ROM HG680P (`aml_upgrade_package.img` / paket partisi / image SD),
  `bootloader.img`, `u-boot-sd.bin`, file password (kalau ada).
- Firmware E5577 (21.180.99.05.00 dan 21.200.05.00.00).

## Build & rilis

**Deliverable adalah APK release dari GitHub Actions** (bukan debug):
- Workflow `.github/workflows/build.yml`: `assembleRelease`, keystore
  di-decode dari GitHub Secrets (`KEYSTORE_BASE64`,
  `KEYSTORE_PASSWORD`, `KEY_ALIAS`, `KEY_PASSWORD`), auto-release
  `v1.0.<run_number>` dengan asset `StbFlasher-v1.0.<run_number>.apk`.
- Secrets diisi setelah push (bukan bagian repo). `.gitignore`
  memblokir `*.keystore` dan `*.jks` — tidak ada keystore di repo.
- Build manual lokal (`build-manual/build.sh`, aapt2 + kotlinc + d8)
  HANYA untuk verifikasi; outputnya `app-verify.apk` (debug-signed),
  bukan deliverable.

## Status verifikasi (jujur)

- Build manual terverifikasi di VM: kompilasi, `apksigner verify`
  v2+v3, badging (package + versi), semua class di `classes.dex`.
- Uji unit JVM: kalkulator flash code disilangkan dengan implementasi
  Python yang sama (IMEI 860783030102677 → flash 37654836);
  CRC16 HDLC dicocokkan dengan tabel referensi; parser firmware
  Balong diuji dengan file sintetis.
- **Belum diuji di perangkat sungguhan.** Alur USB burn mode
  (HG680P), AT E5577, dan flash Balong harus diuji pertama kali di HP
  user dengan perangkat nyata. Detail protokol yang belum
  terverifikasi di perangkat ditandai di komentar kode (misal pilihan
  "mem" vs "store" di OPTIMUS, burnstep TPL ketiga ADNL, alamat run
  U-Boot, port download E5577 setelah AT^GODLOAD — semuanya ditangani
  dengan probing/fallback di kode).

## Peringatan

Flash yang salah bisa brick perangkat secara permanen. Aplikasi
menampilkan peringatan sebelum flash, tidak pernah menghapus
bootloader, dan memverifikasi tiap partisi — tapi risiko tetap ada
di tangan user. Pakai ROM/firmware yang sudah terbukti cocok dengan
perangkatmu, pastikan baterai dan kabel aman selama proses berjalan.
