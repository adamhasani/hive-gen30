# Hive

**Hive** adalah aplikasi Android untuk mengelola banyak akun AI sekaligus dalam satu tempat. Setiap akun berjalan di profil WebView yang terisolasi (cookie, sesi, dan penyimpanan terpisah), jadi kamu bisa membuka beberapa akun Muse, ChatGPT, dan layanan AI lain berdampingan tanpa saling bertabrakan.

Hive adalah pengembangan lanjutan (fork) dari proyek open source [multi-agent-account-manager](https://github.com/ldjx7/multi-agent-account-manager) karya **ldjx7**, dengan cangkang (navigasi, penempatan fitur, bahasa visual) yang dibangun ulang secara mandiri di atas mesin yang sama.

- Versi paket ini: **0.5.36-hive (gen-30, versionCode 5046)**
- Package: `mod.ldjx.accountmanager` · arm64-v8a · APK siap sideload ada di folder `release/`

## Screenshot

| Obrolan | Chat Direct | Pengaturan akun |
|---|---|---|
| ![Obrolan](hive/docs/screenshots/hive-obrolan.png) | ![Chat Direct](hive/docs/screenshots/hive-direct-chat.png) | ![Pengaturan akun](hive/docs/screenshots/hive-account-settings.png) |

Navigasi bawah kaca melayang (gen-29):

![Navigasi kaca](hive/docs/screenshots/hive-glass-nav.png)

## Fitur

- **Multi-akun terisolasi** — tiap akun punya profil WebView sendiri; ganti akun tanpa login ulang.
- **Dua mode chat per akun**
  - **Direct** — chat lewat protokol provider (cepat, hemat), tersedia untuk provider bawaan: Muse, ChatGPT, Hark, Cue/Manus, Xiaodou/Doubao, Dot.
  - **Web** — halaman web asli layanan di dalam aplikasi, dengan unduhan, tautan, dan pilihan interaktif yang berfungsi.
  - Situs web kustom bisa ditambah sebagai akun (mode Web), plus agen API/CLI.
- **Relay web (eksperimental)** — untuk situs kustom seperti Gemini, mode Direct dijalankan dengan mengemudikan sesi web yang sudah login. Pilihan interaktif dari AI diteruskan sebagai chip yang bisa diketuk.
- **Kuota pool** — sisa kuota semua akun dalam satu ringkasan, tren kuota harian, dan pengingat reset.
- **Perlu kamu** — satu ruangan untuk hal yang menunggu keputusanmu: persetujuan, kiriman gagal, akun yang perlu login lagi.
- **Grup paralel** — satu pesan diteruskan ke beberapa akun sekaligus.
- **Pembaruan dalam aplikasi** — cek dan pasang versi baru dari dalam aplikasi (konfirmasi pemasangan tetap dari Android).
- **Berbahasa Indonesia penuh**, tema gelap/terang, maskot lebah per akun dengan warna identitas masing-masing.
- **Cangkang aman tepi layar (gen-30)** — aplikasi menghormati bilah status dan bilah navigasi sistem di semua halaman; tidak ada lagi konten tertutup bilah HP.

Batasan yang jujur: mode Direct untuk Muse tidak membawa data widget pilihan interaktif dari protokolnya (yang tiba hanya token), jadi Hive meminta ulang pilihan sebagai daftar bernomor yang bisa diketuk. Melanjutkan utas web muse.ai dari Direct tidak bisa dilakukan karena protokol tidak membawa ID utas; sinkron riwayat web membuat cermin lokal, bukan kelanjutan utas yang sama.

## Instal

1. Ambil `release/Hive-gen30-0.5.36-hive.apk`.
2. Pasang di perangkat Android arm64 (izinkan "install dari sumber tidak dikenal" bila diminta).
3. Buka aplikasi, tambah akun, login seperti biasa di halaman web masing-masing layanan.

Tidak ada pengumpulan data oleh Hive; semua sesi dan data akun tersimpan lokal di perangkatmu.

## Status

Proyek ini dikembangkan aktif dan terbuka. Setiap build diberi label apa adanya: **build gen-30 ini belum teruji di perangkat fisik** saat paket ini dibuat — ia lolos seluruh pemeriksaan otomatis (180/180 cek harness, lint 0 error, verifikasi tanda tangan dan isi APK), tetapi verifikasi boot dan pemakaian harian tetap menunggu uji di HP. Laporkan masalah lewat Issues/Discussions.

## Membangun dari sumber

Lihat [BUILDING.md](BUILDING.md). Ringkasnya: jalur standar Tauri v2 (Rust + frontend TypeScript/Vite) untuk desktop, dan untuk Android paket ini menyertakan pipeline manual (`build-manual/`) yang dipakai di mesin asal karena Gradle tidak dapat berjalan di sana.

## Kredit & lisensi

- Proyek hulu: [ldjx7/multi-agent-account-manager](https://github.com/ldjx7/multi-agent-account-manager) — terima kasih untuk ldjx7 dan para kontributornya.
- Lisensi: **Apache License 2.0** — lihat berkas `hive/LICENSE`. Karya turunan ini mempertahankan lisensi dan atribusi yang sama.
