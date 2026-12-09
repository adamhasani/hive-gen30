# Membangun Hive dari sumber

Ada dua jalur: jalur standar Tauri (disarankan bila lingkunganmu normal), dan pipeline manual yang dipakai di mesin asal proyek ini.

## Jalur standar (Tauri v2)

Prasyarat: Node 20+, Rust stable, JDK 17, Android SDK + NDK (untuk target Android).

```bash
cd hive
npm install
npm run build          # frontend -> dist/
# desktop:
npx tauri build
# android (butuh inisialisasi proyek Android Tauri):
npx tauri android build
```

## Pipeline manual (folder `build-manual/`)

Di mesin asal, Gradle **tidak bisa berjalan** (komunikasi antar-proses lewat loopback TCP terblokir di VM), jadi APK Android dirakit manual dengan aapt2/kotlinc/d8. Skrip-skrip di `build-manual/` adalah pipeline persis yang menghasilkan APK di folder `release/`:

1. `build-so-prod.sh` — membangun library Rust produksi.
   **Wajib jalur ini**: fitur `tauri/custom-protocol` harus aktif. Build dev tanpa fitur itu tidak menyematkan aset frontend dan aplikasi akan menampilkan error `localhost:1420`.
2. `step_res.sh` / `step_res_slim.sh` — menyiapkan resource + manifest gabungan.
   Manifest gabungan **harus** mempertahankan semua metadata initializer `androidx.startup` (terutama `ProcessLifecycleInitializer` dan `ProfileInstallerInitializer`); membuangnya menyebabkan aplikasi force-close saat dibuka.
3. `step_compile.sh` — kompilasi Kotlin. Langkah **javac untuk kelas R wajib** dijalankan; kotlinc saja akan menghilangkan kelas R dan menyebabkan force-close.
4. `step_dex.sh` — dexing.
5. `step_package.sh` / `step_package_slim.sh` — zipalign + tanda tangan + verifikasi.
   Varian *slim* menyimpan `.so` terkompresi dengan `extractNativeLibs=true` (ukuran APK lebih kecil, isi identik).

### Penandatanganan

Skrip paket yang disertakan di sini sudah dibersihkan: ia membaca keystore dari variabel lingkungan, bukan dari berkas lokal mesin asal.

```bash
export HIVE_KEYSTORE=/path/ke/keystore-kamu.jks
export HIVE_KS_PASS='password-keystore-kamu'
export HIVE_KEY_ALIAS='alias-kamu'   # bawaan: modkey
```

Gunakan keystore milikmu sendiri dan jaga konsistensinya antar-rilis — Android hanya mengizinkan pembaruan menimpa bila tanda tangannya sama. **Jangan pernah meng-commit keystore atau kata sandinya ke repo.**

### Catatan struktur

- Sumber aplikasi ada di folder `hive/` (`src/` frontend TypeScript, `src-tauri/` Rust + Android).
- `src-tauri/gen/android` berisi proyek Android hasil generate Tauri, termasuk `MainActivity.kt` dengan dua perbaikan penting: keluar bersih dari proses saat Activity dihancurkan (perbaikan layar hitam saat buka ulang) dan jembatan inset bilah sistem untuk cangkang aman tepi layar. Folder `gen/` diabaikan git oleh Tauri — bila kamu menjalankan `tauri android init` ulang, perbaikan itu bisa tertimpa, jadi simpan salinan `MainActivity.kt` versi ini sebelum regenerate.
- Artefak build (`target/`, `node_modules/`, `dist/`) sengaja tidak disertakan dalam paket sumber ini.
