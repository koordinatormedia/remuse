# Analisis Mendalam Pembaca Kuota Remuse v1.1.5

Tanggal: 18 Des 2026. Penelitian read-only, tidak ada kode diubah.
Referensi: RH Tech muse-multi (`MuseWebViewManager.kt`), muse-hub (reader + worker),
multi-akun-ai (`AccountWebActivity.kt` + `protocol_muse.rs`), Ruang Akun (recents).

## Kesimpulan utama

Kuota gagal bukan karena satu baris, tetapi karena arsitektur pemicunya berbeda
dari referensi. Referensi membaca kuota **di dalam halaman akun yang sedang hidup**
(saat halaman selesai dimuat / tab hangat dibuka lagi, tanpa antrean job, tanpa
gerbang 30 menit). Remuse membaca lewat **job antre serial** ke slot yang
kebanyakan dingin dan langsung dikembalikan ke latar, dengan anggaran waktu
yang secara matematis tidak muat. Akibatnya percobaan mati sebelum menulis
hasil, sehingga error lama (`no-action-id` dari v1.1.4) tetap tampil dan
terlihat "tidak ada perubahan".

Bukti waktu di HP Alam: v1.1.5 terbit 13.01, screenshot 13.08 menunjukkan
"Menyinkronkan..." dengan detail lama bertempel 12.33–12.54. Itu konsisten
dengan dua hal: (a) auto-sync hanya mencoba akun yang percobaan terakhirnya
≥30 menit lalu (`MainActivity.java:5126-5136`), dan (b) job yang berjalan
serial per akun bisa 75–90 detik per akun gagal.

## Akar masalah berurutan (bukti)

### 1. Anggaran waktu job tidak muat; kegagalan tidak ditulis
- Fase data dipoll ±60 detik (`BaseAccountActivity.java:2509-2520`), deadline
  job usage 75 detik (`:611-613`), fallback UI butuh tick 8 (±28 dtk) untuk
  sukses tanpa ekstra dan tick 14 (±49 dtk) untuk **menulis** kegagalan
  (`:2522-2525`, `:2840-2882`). 60+49 > 75: bila fase data timeout, kegagalan
  tidak pernah tertulis.
- Semua jalur gagal lain (deadline, service timeout 90 dtk, ack hilang, proxy
  terblokir) tidak memanggil `saveUsage`; hanya sukses dan gagal-UI-tick-14
  yang menulis (`Store.java:457-458`, `BaseAccountActivity.java:2734-2779`,
  `:2859-2878`). Maka `detail`/`lastAttemptAt` lama membeku.
- Di v1.1.5 alasan `no-action-id` praktis tidak bisa dihasilkan lagi (fallback
  hardcoded selalu ada, `Js.java:611-618`); teks itu warisan versi sebelumnya.
- Monitor menampilkan detail lama apa adanya tanpa umur/penanda mencoba ulang
  (`MainActivity.java:2071-2088`); label "Menyinkronkan..." dari
  `job_status.json` tanpa cek kesegaran (`:1992-2013`), bisa basi.

### 2. Slot dingin dikembalikan ke latar sebelum halaman termuat
- Job usage slot dingin langsung `moveTaskToBack` pada resume pertama
  (`Features.java:1550-1553`, `BaseAccountActivity.java:2387-2397`, `:3351`),
  berbeda dengan job kirim yang ditunggu sampai komposer siap karena WebView
  latar tidak termuat (komentar `:563-571`). Timer/fetch WebView latar
  dithrottle OEM → fase data habis menunggu URL muse.ai (`:2504-2508` loop
  tanpa batas fase) atau polling 60 detik.
- Eksekusi serial total: satu job pada satu waktu, target loop serial
  (`BroadcastService.java:80-109`, `:329-379`); cap batch tidak memparalelkan.
  5 akun gagal ≈ 6–7,5 menit "Menyinkronkan...".

### 3. Perbedaan menentukan vs referensi RH Tech (pola yang seharusnya diikuti)
- Pemicu RH: injeksi observer `onPageFinished` + sync 1,4 dtk, tab hangat
  dibuka lagi sync langsung, sesudah request chat sync 2,2 dtk; tanpa gerbang
  basi/antrean (`MuseWebViewManager.kt:139-151,221-224,892-904,1173-1179`).
  Remuse: hanya job usage dari MainActivity, gerbang 30 menit, sekali per sesi.
- Endpoint RH: POST `location.pathname` dulu, baru `/` (`:821-851`).
  Remuse: hanya `location.origin+'/'` (`Js.java:545-549`).
- Action ID RH: discovery script halaman aktif dulu (regex
  `["']([0-9a-f]{40,42})["'][^;\n]{0,120}"fetchSubscriptionAction"`,
  `cache:'force-cache'`), fallback tunggal `406cd…` tidak di-cache (`:636`,
  `:800-819`). Remuse terbalik: cache persisten + 2 fallback dulu, discovery
  24 berkas tanpa prioritas belakangan, kandidat lemah hex apa pun
  (`Js.java:560-618`).
- Body RH: selalu `[{includeAgreement:false}]`. Remuse beralih ke `true`
  sesudah parse gagal dan flag menetap seumur dokumen (`Js.java:549-559`).
  (multi-akun selalu `true`; hub selalu `false` — dua referensi beda, RH/hub
  yang sejalan dengan jalur WebView.)
- Parse RH: wajib `"subscription"`, baris `1:{...}`, hanya
  `parsed.subscription` teratas; persen dari `usage.percentUsed` **atau**
  `usageRowValueLabel`, reset dari `statusSubtitle`/`resetsAt` detik, plan
  `usageRowLabel`/`tier.name`, ekstra `topupRowValueLabel` atau
  balance/total (`:638-714`). Remuse rekursif longgar tapi tidak membaca
  label-label itu (`Js.java:515-544`).
- Pasif RH: intercept `window.fetch` (rawFetch disimpan) mem-parse RSC dari
  request aplikasi sendiri + MutationObserver DOM (`:865-923`). Remuse tidak
  punya penangkapan pasif; sekali job gagal, selesai.
- DOM RH: pasif tanpa klik, Inggris saja (`:716-786`). Remuse mengklik
  navigasi dwibahasa (`Js.java:424-475`) — jalur klik ini yang selama ini
  gagal "seksi pemakaian tidak ditemukan".
- multi-akun Android bahkan tidak POST manual: memanggil `callServer` runtime
  Next halaman dan memuat paksa chunk lazy `preloadHatchSettingsData`
  (`AccountWebActivity.kt:905-963`). Discovery statis Remuse tidak akan
  menemukan action yang hanya ada di chunk lazy — itulah asal `no-action-id`.

### 4. Proxy bridge memperpanjang semua tahap
Semua fetch lewat override proxy slot; bridge membuka koneksi upstream baru
per CONNECT tanpa reuse (`ProxyBridge.java:181-199`), maks 64 koneksi.
Discovery 24 bundle + POST berurutan masing-masing membayar TCP+auth+TLS via
VPS (`BaseAccountActivity.java:740-850`). Bukan akar tunggal, penguat masalah.

## Layar hitam kartu recent apps
- Bila saklar "Sembunyikan isi dari tangkapan layar & pratinjau aplikasi
  terakhir" aktif → `FLAG_SECURE`, hitam memang dirancang
  (`PinGate.java:227-272`, `MainActivity.java:2848-2855`). Default mati.
- Bila mati: Remuse punya 21 task (Main + 20 slot proses sendiri,
  `AndroidManifest.xml:186-285`, tanpa `excludeFromRecents`); slot job dingin
  dikembalikan ke latar sebelum render → snapshot WebView kosong/hitam.
  Referensi RH/Ruang Akun satu task, tidak ada kartu per akun.
- Splash/windowBackground terang `#EAF4FF` (`themes.xml:3-19`), bukan penyebab.
- Cek di HP: saklar itu aktif atau tidak; kartu utama vs kartu akun yang hitam.

## Rencana perbaikan persis mengikuti referensi (bukan varian sendiri)

Adopsi pola RH Tech apa adanya sebagai jalur utama, menggantikan job usage:
1. Injeksi observer kuota di `onPageFinished` halaman muse.ai + sync awal
   1,4 dtk; tab hangat dibuka lagi sync langsung; tanpa gerbang 30 menit,
   tanpa antrean job untuk pembacaan otomatis.
2. `resolveSubscriptionActionId` persis RH: scan script halaman aktif
   `cache:'force-cache'`, regex 40–42 hex, fallback tunggal `406cd…` tidak
   di-cache persisten. Hapus cache Store + fallback kedua + discovery 24 berkas.
3. POST persis RH: endpoint `[location.pathname, '/']`, header
   Accept/Content-Type/Next-Action, credentials include, body selalu
   `[{includeAgreement:false}]`. Hapus flag `__remuseAgree`.
4. `parseRscText` + `parseSubscriptionObject` persis RH termasuk field label.
5. Intercept pasif `window.fetch` dengan rawFetch + MutationObserver DOM;
   DOM fallback pasif (tambah label Indonesia sebagai satu-satunya adaptasi
   yang dinyatakan terang-terangan, karena UI Alam berbahasa Indonesia).
6. Manual "Baca pemakaian": pola RH — WebView hangat reinjeksi+sync; dingin
   buka akunnya dulu (di depan, bukan job latar). Hapus fase klik UI dan
   anggaran tick yang bertabrakan; kegagalan menulis detail+lastAttemptAt
   selalu, dengan alasan persis (http/no-subscription/dom).
7. Monitor: label menyinkronkan hanya dari keadaan sync per slot yang segar.
8. Recents: putuskan bersama Alam — `excludeFromRecents` untuk slot job-saja
   atau biarkan; jangan diam-diam. Cek dulu saklar FLAG_SECURE di HP-nya.

## Verifikasi sebelum rilis (jujur: kepastian hanya dari HP Alam)
1. Uji unit parser dengan fixture RSC format `1:{"subscription":{...}}`
   termasuk varian label saja dan topup.
2. Uji JS dengan mock fetch: pathname sukses, pathname gagal→`/`, discovery
   ketemu, discovery nihil→fallback, DOM Indonesia/Inggris.
3. Build GitHub Actions sukses; harness lolos.
4. Rilis hanya sesudah 1–3; di HP: buka satu akun (depan) → kuota kartu
   terisi ≤ beberapa detik cocok tampilan Umum→Penggunaan; baru nilai akun lain.
5. Bila masih gagal, alasan tampil persis di Monitor (bukan error lama) dan
   diag mencatat endpoint/status — perbaikan berikutnya dari bukti itu,
   bukan tebakan baru.
