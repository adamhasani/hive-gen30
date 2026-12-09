# Hive — Design Tokens (HDL 1.2)

Sumber kebenaran token untuk frontend Hive. Ditulis di gen-29
(rencana poles A9) agar lint antiwebslop dan audit berikutnya bisa
memeriksa drift terhadap berkas ini, bukan terhadap ingatan.
Hukum lengkap: `../BLUEPRINT_MANDIRI.md` + `../GEN24_BRIEF.md`.
HDL menang atas default skill mana pun.

```design-tokens
color:
  canvas-dark: "#121317"
  stage-dark: "#0e0f12"
  surface-dark: "#1e2026"
  elevated-dark: "#262832"
  line-dark: "rgba(255,255,255,0.10)"
  text-dark: "#f2f1ec"
  canvas-light: "#faf7f2"
  wax: "#F6F4EF"            # token Lilin — pilihan Adam, BUKAN jebakan krim
  surface-light: "#ffffff"
  line-light: "rgba(0,0,0,0.09)"
  text-light: "#1c1a16"
  amber: "#f5a623"          # Madu — warna merek
  amber-strong-light: "#8f6200"  # teks amber kecil di tema terang (>=4.5:1)
  ok: "#4cc38a"
  warn: "#e5a13c"
  bad: "#e5484d"
type:
  display: "Fraunces"       # judul besar + angka hero saja
  body: "Inter"
  scale-px: [11, 12, 13, 14, 15, 17, 20, 24]
  display-px: [30, 40]
radius:                      # --hdl-r-*
  sm: 8
  md: 12
  lg: 16
  xl: 24
  pill: 999
motion:
  dur-fast: 120ms           # tekan / umpan balik
  dur-base: 200ms           # masuk halaman / sheet
  dur-slow: 280ms           # spanduk / momen merek
  ease-out: "cubic-bezier(0.32, 0.72, 0, 1)"     # masuk
  ease-inout: "cubic-bezier(0.2, 0.8, 0.25, 1)"  # berpindah
  ease-bee: "cubic-bezier(0.28, 0.9, 0.32, 1.18)" # pegas HANYA momen lebah bernama
  nav: "tab = crossfade murni; dorong = geser 24px dari kanan; kembali = kebalikannya"
safe-area:                   # gen-30 — SATU sumber kebenaran inset bilah sistem
  vars: "--hive-safe-top/right/bottom/left"
  source: "MainActivity menerbitkan WindowInsets asli sebagai properti inline di <html> (skrip document-start + dorongan langsung); :root env(safe-area-inset-*) hanya cadangan desktop/WebView lama"
  rule: "tidak ada env() mentah di luar definisi cadangan itu; footer lengket selalu memuat inset bawah di dalam padding-nya; setiap halaman penuh punya tombol kembali di dalam aplikasi di atas"
input-kit:                   # gen-30 (poles A3) — satu komponen masukan
  height: 48
  radius: 12
  padding-x: 14
  focus: "cincin amber 2px"
  shrink: "tidak pernah — bidang formulir flex: none di kartu modal"
button-kit:                  # gen-30 (poles A4)
  modal-btn-height: 48
  modal-btn-radius: 12
  mini-btn-height: 40        # pengecualian terdokumentasi: tombol tes mini
  sheet-handle: "36x4 di puncak kartu sheet"
```

## Pengecualian terdokumentasi (sah, jangan "dibereskan")

- **Token Lilin `#F6F4EF`** — tanah terang Hive; lint antiwebslop
  menandainya sebagai cream-terracotta, itu salah konteks di sini.
- **Inter untuk semua teks isi** — pilihan Adam; display Fraunces.
- **Lattice Kisi Sarang (K1)** — pola segienam hanya di 3 tempat
  yang ditetapkan blueprint; peringatan lint faded-dot-grid /
  jagged-mask atas pola ini adalah positif-palsu yang diketahui.
- **Suara middot** ("5 akun · 1 grup · pool 68%") dan pola
  "nama — fragmen" adalah Suara Sarang HDL 1.2 yang disetujui Adam.
- **Satu lapis kaca yang diizinkan di atas guliran:** kapsul
  navigasi bawah (permintaan eksplisit Adam, gen-29) — satu
  `backdrop-filter` blur 14px pada kapsul itu saja, tanpa blur
  bertumpuk.
