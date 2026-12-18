# Audit kuota v1.1.6 — "masih seperti tidak ada perubahan"

Tanggal audit: 2026-12-18. Tanpa mengubah kode.

## Verifikasi rilis
- APK `remuse-release-v1.1.6/remuse-v1.1.6.apk` benar berisi kode baru: `classes.dex` memuat `onUsageParsed` (5 kemunculan), fallback `406cd44441421b58cea8309747129141947de9f499`, `USAGE_SYNC_SLOT`, `usage_sync_manual`; string `no-action-id` TIDAK ada lagi. Jadi bukan rilis palsu/kosong.
- In-app update menunjuk `koordinatormedia/remuse` releases/latest, asset persis `remuse-v<versi>.apk` (MainActivity:3864-3877). Benar.
- Belum terbukti: versi terpasang di HP Alam benar 1.1.6 (perlu screenshot Pengaturan/versi). Update in-app hanya mengunduh; pemasangan tetap manual oleh pengguna — bila APK terunduh tapi tidak dipasang, tampilan memang tidak berubah sama sekali.

## Akar paling mungkin (berurutan)

### 1. v1.1.6 menghapus sinkronisasi otomatis saat aplikasi/Monitor dibuka
`maybeAutoSyncUsage` + batch antre dihapus total. Kuota kini HANYA dibaca saat: halaman akun selesai dimuat (onPageFinished), tab akun dibuka lagi (onResume), sinyal ke slot hangat, atau Baca pemakaian manual.
Akibatnya: update lalu membuka Monitor saja = tampilan persis sama seperti sebelumnya, termasuk error lama. Ini perubahan perilaku yang tidak dikomunikasikan cukup keras. Bila Alam belum membuka satu akun dan menunggu ±5 detik di dalamnya, "tidak ada perubahan" adalah hasil yang memang akan terjadi.
Data penentu dari Alam: apakah sudah membuka satu akun di v1.1.6 dan menunggu di dalamnya; screenshot Monitor sesudahnya (detail/waktu percobaan harus berubah bila sync berjalan).

### 2. Fetch JS tanpa timeout + discovery berurutan lewat proxy bridge
`fetchQuotaDirect` dan `resolveSubscriptionActionId` tidak punya AbortController/timeout (RH Tech juga tidak, tetapi RH tidak memakai proxy per akun). Discovery mengambil script `/_next/static/` SATU PER SATU; lewat ProxyBridge lokal -> Squid VPS tiap fetch koneksi baru. Satu fetch menggantung = `__remuseQuotaFetching` tetap true selamanya, semua sync berikutnya antre/gagal diam, tidak ada kegagalan yang ditulis. Ini cocok dengan gejala "Menyinkronkan... lama, tidak berubah".
Perbaikan menentukan: timeout per fetch (AbortController ±8 dtk) + batas total discovery; kegagalan timeout menulis alasan persis. Ini adaptasi yang wajib karena proxy, dinyatakan terang-terangan.

### 3. Bridge dicabut/dipasang ulang (syncBridges) vs RH selalu terpasang
RH: `addJavascriptInterface(MuseContainerBridge)` sekali saat WebView dibuat, tidak pernah dicabut. Remuse: syncBridges mencabut bridge di host non-Muse dan memasang lagi saat kembali ke muse.ai. Objek JS hasil addJavascriptInterface sesudah halaman termuat tidak selalu terlihat sampai reload; emitQuota memeriksa `window.RemuseBridge` saat hasil siap — bila tidak terlihat, hasil hilang diam-diam (return true tetap). Awalnya bridge dipasang sebelum load pertama (syncBridges HOME_URL di configureWebView), jadi jalur normal aman; jalur sesudah auth/redirect berisiko.
Perbaikan: jangan cabut/pasang ulang; pasang sekali, keamanan dijaga bridgeOriginOk di tiap metode (sudah ada). Atau reload sesudah pasang ulang.

### 4. Proses terpisah + web.onPause membekukan sync
RH: WebView hangat hidup di activity yang sama. Remuse: activity/proses per slot; onPause memanggil web.onPause() bila tidak ada job. Sync yang dimulai di onResume/onPageFinished lalu pengguna segera kembali = timer/fetch dibekukan, hasil tidak pernah sampai, label syncing kedaluwarsa 45 dtk lalu tampak seperti tidak terjadi apa-apa.
Perbaikan: jangan web.onPause sampai sync selesai (atau beri jendela ±15 dtk), atau jalankan sync dan tahan activity di depan sampai hasil/kegagalan tertulis.

### 5. Hal lain yang diperiksa, bukan akar utama
- Injeksi: onPageFinished non-popup + isMuseUrl, sama seperti RH. SPA tanpa onPageFinished ditutup onResume sync + MutationObserver + tangkapan pasif.
- WebView settings: JavaScript + DOM storage hidup, sama RH.
- saveUsageParsed/Failure format cocok quotaLine/Monitor; kegagalan menulis detail+lastAttemptAt. Bila sync benar berjalan dan gagal, tampilan PASTI berubah — tidak berubah berarti sync tidak berjalan/tidak selesai/tidak sampai bridge, bukan masalah tampilan.
- CSP muse.ai: fetch same-origin POST Next-Action adalah pola aplikasi sendiri; tidak ada bukti CSP memblokir. Service worker bisa menyajikan bundle lama, discovery force-cache memperparah, tetapi fallback tunggal menutupnya.
- Guard dedup payload: hanya menekan payload identik; payload pertama tetap terkirim.
- pendingManualUsageSync: ditahan sampai onPageFinished/onResume; bila halaman tidak pernah selesai (proxy lambat), manual tidak pernah jalan dan tidak menulis kegagalan.

## Perbaikan yang benar-benar menentukan (urutan)
1. Pastikan dulu dari Alam: versi terpasang + sudah membuka satu akun menunggu ±10 dtk + screenshot Monitor sesudahnya. Tanpa data ini perbaikan berikutnya menebak.
2. Timeout fetch/discovery + tulis kegagalan timeout (akar 2).
3. Bridge pasang sekali, tidak dicabut (akar 3).
4. Tahan web.onPause sampai sync selesai/gagal tertulis (akar 4).
5. Komunikasi perilaku: kuota terbaca saat akun dibuka; atau kembalikan pemicu buka-aplikasi yang benar (buka slot di depan bergiliran sampai hasil tertulis, bukan antre latar).

## Data yang perlu dari Alam
1. Screenshot versi aplikasi terpasang (Pengaturan).
2. Buka satu akun, tunggu 10 detik di dalamnya, kembali, screenshot Monitor.
3. Saklar sembunyikan pratinjau recent aktif atau tidak (layar hitam).
