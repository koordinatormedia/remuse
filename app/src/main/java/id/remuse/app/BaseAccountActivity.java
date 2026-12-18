package id.remuse.app;

import android.Manifest;
import android.app.Activity;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.content.BroadcastReceiver;
import android.content.ContentValues;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.content.pm.PackageManager;
import android.graphics.Bitmap;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.os.Environment;
import android.os.Handler;
import android.os.Looper;
import android.provider.MediaStore;
import android.util.Base64;
import android.view.View;
import android.view.ViewGroup;
import android.webkit.CookieManager;
import android.webkit.HttpAuthHandler;
import android.webkit.JavascriptInterface;
import android.webkit.PermissionRequest;
import android.webkit.ValueCallback;
import android.webkit.WebChromeClient;
import android.webkit.RenderProcessGoneDetail;
import android.webkit.WebResourceRequest;
import android.webkit.WebSettings;
import android.webkit.WebView;
import android.webkit.WebViewClient;
import android.widget.FrameLayout;
import android.widget.HorizontalScrollView;
import android.widget.LinearLayout;
import android.widget.Toast;
import androidx.webkit.ProxyConfig;
import androidx.webkit.ProxyController;
import androidx.webkit.WebViewFeature;
import org.json.JSONArray;
import org.json.JSONObject;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.InetSocketAddress;
import java.net.Proxy;
import java.net.URL;
import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Date;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Executor;

/**
 * Satu slot akun = satu proses + direktori data WebView sendiri.
 * Menangani job tersembunyi: broadcast, talk, ip, export/import cookie.
 * Kuota dibaca observer di halaman hidup (v1.1.6), bukan job.
 */
public abstract class BaseAccountActivity extends Activity {
    public static final String ACTION_CLOSE = "id.remuse.app.CLOSE_SLOT";
    public static final String ACTION_RESET = "id.remuse.app.RESET_SLOT";
    /** v1.9.9: job latar ke slot hangat — payload di job_dispatch_<slot>.json,
     *  broadcast hanya sinyal kecil (slot+id job) agar tidak kena batas
     *  transaksi intent dan isi pesan tidak ikut intent. */
    public static final String ACTION_JOB = "id.remuse.app.JOB_SLOT";
    /** v1.1.6: sinyal sinkron kuota ke slot hangat (Sinkronkan semua/
     *  Audit di Monitor); slot dingin tidak dibuka dari latar. */
    public static final String ACTION_USAGE_SYNC = "id.remuse.app.USAGE_SYNC_SLOT";
    private static final String UA = "Mozilla/5.0 (Linux; Android 15; Pixel 8 Pro) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/132.0.6834.83 Mobile Safari/537.36";
    private static final String UA_DESKTOP = "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/132.0.0.0 Safari/537.36";
    private String ua() { return Store.slotDesktop(this, slot()) ? UA_DESKTOP : UA; }
    private static final long BLOB_MAX = 500L * 1024 * 1024;
    private static final long AVATAR_MAX = 5L * 1024 * 1024;

    /** Host Muse sendiri — satu-satunya origin yang boleh memakai bridge JS. */
    static boolean isMuseHost(String host) { return Features.isMuseHost(host); }
    static boolean isMuseUrl(String url) {
        if (url == null) return false;
        try {
            Uri u = Uri.parse(url);
            return Features.bridgeAllowed(u.getScheme(), u.getHost());
        } catch (Exception e) { return false; }
    }
    /**
     * Klasifikasi navigasi (v1.9.3): logika murni di Features.classifyNav.
     * Penyedia login Muse yang boleh tetap di WebView slot + popup (tanpa
     * bridge): Facebook (apex + *.facebook.com), accounts.google.com
     * (+ SetSID), appleid.apple.com, auth/login/clerk.muse.ai, Microsoft,
     * GitHub /login. Sebelumnya Facebook tidak ada di allowlist sehingga
     * OAuth terlempar ke browser eksternal dan macet di halaman redirect.
     */
    private static int classify(Uri uri) {
        if (uri == null) return Features.NAV_BLOCKED;
        return Features.classifyNav(uri.getScheme(), uri.getHost(), uri.getPath());
    }
    private static boolean isAuthUrl(Uri uri) {
        return classify(uri) == Features.NAV_AUTH;
    }
    /** Tautan berkas unduhan tetap di WebView agar DownloadListener yang menangani. */
    private static boolean looksLikeDownload(Uri uri) {
        String path = uri.getPath() == null ? "" : uri.getPath().toLowerCase(Locale.US);
        String[] exts = {".pdf", ".zip", ".tar", ".gz", ".png", ".jpg", ".jpeg", ".gif",
                ".webp", ".svg", ".mp4", ".mp3", ".wav", ".txt", ".md", ".csv", ".json",
                ".doc", ".docx", ".xls", ".xlsx", ".ppt", ".pptx", ".apk"};
        for (String e : exts) if (path.endsWith(e)) return true;
        return false;
    }
    /** Id blob dari JS tidak dipercaya: hanya [A-Za-z0-9_-], maks 64. */
    static String sanitizeBlobId(String id) {
        if (id == null) return "blob";
        String clean = id.replaceAll("[^A-Za-z0-9_-]", "_");
        if (clean.length() > 64) clean = clean.substring(0, 64);
        return clean.isEmpty() ? "blob" : clean;
    }

    protected abstract int slot();
    private WebView web;
    private final Handler ui = new Handler(Looper.getMainLooper());
    private ValueCallback<Uri[]> fileCallback;
    private PermissionRequest pendingPerm;
    private boolean pageReady = false;
    private boolean proxyReady = false; // override proxy selesai dipasang
    private boolean loadHomePending = false;
    private String appliedProxySig = null; // tanda tangan proxy terpasang
    private boolean proxyBlocked = false;  // proxy aktif tapi gagal dipasang
    // v1.1.3: bridge proxy lokal (ProxyBridge) bila upstream berpassword;
    // WebView memakai 127.0.0.1:port bridge tanpa login.
    private ProxyBridge proxyBridge = null;
    private String proxyBridgeSig = null; // konfigurasi bridge yang berjalan
    private final java.util.concurrent.atomic.AtomicLong lastBridgeFailEventAt =
            new java.util.concurrent.atomic.AtomicLong(0);
    private boolean importPending = false; // impor cookie menunggu proxy siap
    private boolean importingCookies = false;
    private boolean hiddenJob = false;
    private boolean jobBackgrounded = false; // v1.9.9: sudah dikembalikan ke latar sekali

    // state job
    private String jobMode = ""; // broadcast|talk|ip
    private String jobMessage = "";
    private String jobId = "";
    private int jobPhase = 0;
    private int jobAttempts = 0;
    private boolean jobClicked = false;
    private boolean jobSentVerified = false;
    private String baselineReply = "";
    // v1.9.7: kandidat balasan terakhir + polling stabil berurutan.
    private String replyCandidate = "";
    private int replyStablePolls = 0;
    // v1.10.3: ukur lambat balasan (mulai fase reply/teks pertama/stabil).
    private long replyPhaseStart = 0, replyFirstTextAt = 0;
    private boolean replyStableLogged = false;
    // v1.10.4: eskalasi pemulihan balasan kosong di latar.
    private int replyRecoveryStep = 0;
    private boolean replyRecoveryForeground = false;
    private String jobAttach = "";
    // v1.10.5 mode kirim andal: halaman depan + overlay tahap.
    private String jobSendMode = "reliable";
    private int jobIndex = 0, jobTotal = 1;
    private String jobOrigin = "talk";
    private String jobCancelId = "";
    private boolean jobReliable = false;
    private boolean jobOpenedForJob = false;
    private LinearLayout jobOverlay;
    private android.widget.TextView jobOverlayLabel;
    private android.widget.Button jobOverlayCancel;
    private android.widget.Button jobOverlayBack;
    private boolean jobWantReply = false;
    private boolean jobAttachDone = false;
    private long jobDeadline = 0;
    // v1.1.6: Baca pemakaian manual menunggu halaman akun siap di
    // depan (pola referensi: dingin dibuka dulu, bukan job latar).
    private boolean pendingManualUsageSync = false;
    private volatile boolean usageSyncInFlight = false;
    // v1.1.9 diagnostik sync kuota: ping JS + nilai balik
    // evaluateJavascript + generasi agar watchdog basi tidak
    // membunuh sync yang lebih baru.
    private volatile long usageSyncPingAt = 0;
    private volatile String usageSyncEvalValue = "";
    private int usageSyncGen = 0;
    private Runnable usageWatchdog = null;
    private boolean usageSyncManual = false;
    private boolean selectorProbed = false; // probe selector sekali per muatan halaman
    private final StringBuilder probeLog = new StringBuilder();
    // v1.9.8: watchdog fase berbasis waktu + diagnostik tahap +
    // dedup event bridge/ValueCallback + streak verify.
    private int jobPhaseSeen = -1;
    private long jobPhaseSince = 0;
    private int verifyFoundStreak = 0;
    private String lastEventJson = "";
    private long lastEventAt = 0;
    private final StringBuilder diagLog = new StringBuilder();
    private long diagStart = 0;

    private BroadcastReceiver receiver;
    private android.widget.TextView originLabel;
    private android.widget.TextView barName;
    private FrameLayout avatarBox;
    // v1.9.3 jalur login: popup OAuth terlihat + overlay memuat/kosong/gagal
    private FrameLayout stack;
    private LinearLayout popupBox;
    private WebView popup;
    private android.widget.TextView popupHostLabel;
    private FrameLayout loadOverlay;
    private android.widget.TextView loadTitle;
    private android.widget.TextView loadHost;
    private android.widget.TextView loadStatus;
    private android.widget.ProgressBar loadProgress;
    private android.widget.Button loadRetry;
    private android.widget.Button loadCancel;
    private android.widget.Button loadDismiss;
    private boolean authFlowActive = false;
    private String lastAuthHost = "";
    private WebView loadView;          // WebView yang sedang dimuat/dilaporkan overlay
    private String loadUrl = "";
    private long loadStartedAt = 0;
    private boolean loadFinished = true;
    private int loadGeneration = 0;
    private Runnable loadShowTick;
    private Runnable loadTimeoutTick;
    private boolean pinDialogPending = false;
    private boolean resetGate = false;       // A4: reset tertunda belum bersih
    private Intent deferredIntent = null;    // job ditahan sampai reset bersih
    private String jobToken = "";
    private int jobGeneration = 0;
    private boolean jobTickPending = false;
    private Runnable heartbeatTick;
    private Runnable watchTick;
    private Runnable linkTick; // v1.9.6: probe tertaut berkala tanpa bridge
    // v1.1.3 pindah akun cepat: strip avatar+nama di bawah halaman akun.
    private HorizontalScrollView quickSwitchScroll;
    private LinearLayout quickSwitchRow;
    // v1.1.3 Bagikan dari aplikasi lain: teks/gambar menunggu kolom
    // chat siap, masuk TANPA dikirim (pengguna mengirim sendiri).
    private String shareText = "";
    private String shareAttach = "";
    private String shareToken = "";
    private int sharePhase = 0; // 0 idle, 1 tunggu komposer, 2 lampiran, 3 teks
    private int shareAttempts = 0;
    private int shareAttachAttempts = 0;
    private boolean shareAttachOk = false;
    private boolean shareTextOk = false;
    private boolean shareLoginToasted = false;
    private boolean shareTickPending = false;

    @Override protected void onCreate(Bundle saved) {
        super.onCreate(saved);
        int slot = slot();
        try { WebView.setDataDirectorySuffix("acc" + slot); }
        catch (Exception e) {
            // Isolasi slot bergantung suffix ini; kegagalan tidak boleh diam.
            Store.slotEvent(this, slot, "isolation_fail",
                    Store.t(this, "direktori data WebView per akun gagal dipasang: ",
                            "per-account WebView data directory failed: ")
                            + e.getClass().getSimpleName());
        }
        // A4: reset tertunda dicek PALING AWAL, sebelum proxy/handleIntent/muat
        // halaman. Berkas sesi plaintext langsung dihapus agar tidak bisa
        // diekspor/dikirim selagi cookie belum bersih; job ditahan (deferred).
        resetGate = Store.pendingReset(this, slot);
        if (resetGate) {
            deleteSlotFiles(slot);
            Store.setSlotUsed(this, slot, false);
        }
        applyProxy();
        Store.touchWarm(this, slot);
        SlotKeepAliveBase.startFor(this, slot); // v1.12.0 FGS per slot
        // A14: membuka slot TIDAK menandai tertaut; used hanya sesudah probe
        // login terbukti (onWatch login / composer terdeteksi).

        web = new WebView(this);
        configureWebView(web);
        // Toolbar akun ringkas 48dp: nama akun + muat ulang + kecilkan.
        LinearLayout root = Ui.col(this);
        Ui.applyWallpaper(this, root);
        Ui.applyInsets(root);
        LinearLayout bar = Ui.row(this);
        // Bar akun: sudut bawah membulat (bukan siku radius 0), avatar + nama
        // + baris origin/status agar jelas halaman apa yang sedang dibuka.
        android.graphics.drawable.GradientDrawable barBg = new android.graphics.drawable.GradientDrawable(
                android.graphics.drawable.GradientDrawable.Orientation.TL_BR,
                Ui.liquidGlass(this)
                        ? (Ui.dark(this) ? new int[]{0xB82B2142, 0xA61B1430}
                                          : new int[]{0xC7FFFFFF, 0xB8FFF6EA})
                        : (Ui.dark(this) ? new int[]{0x2BFFFFFF, 0x17FFFFFF}
                                          : new int[]{0xFFFFFFFF, 0xFFFFFDF9}));
        float br = Ui.dp(this, Ui.R_CARD);
        barBg.setCornerRadii(new float[]{0, 0, 0, 0, br, br, br, br});
        barBg.setStroke(Math.max(1, Ui.dp(this, 1)), Ui.glassStroke(this));
        bar.setBackground(barBg);
        bar.setPadding(Ui.dp(this, 16), Ui.dp(this, 8), Ui.dp(this, 8), Ui.dp(this, 8));
        bar.setMinimumHeight(Ui.dp(this, 48));
        avatarBox = new FrameLayout(this);
        avatarBox.addView(Ui.avatar(this, slot, 36));
        bar.addView(avatarBox);
        LinearLayout barCol = Ui.col(this);
        barCol.setPadding(Ui.dp(this, 8), 0, Ui.dp(this, 8), 0);
        barName = Ui.text(this, Store.displayName(this, slot), 15, true);
        barName.setSingleLine(true);
        barName.setEllipsize(android.text.TextUtils.TruncateAt.END);
        barCol.addView(barName);
        originLabel = Ui.muted(this, "muse.ai", 12);
        originLabel.setSingleLine(true);
        originLabel.setEllipsize(android.text.TextUtils.TruncateAt.END);
        barCol.addView(originLabel);
        bar.addView(barCol, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        android.widget.Button reload = Ui.iconButton(this, Ui.I_SYNC,
                Store.t(this, "Muat ulang", "Reload"), false);
        reload.setOnClickListener(v -> {
            if (popup != null) popup.reload();
            else if (web != null) web.reload();
        });
        bar.addView(reload);
        android.widget.Button minimize = Ui.iconButton(this, Ui.I_CHEVRON,
                Store.t(this, "Kecilkan", "Minimize"), false);
        minimize.setRotation(90f);
        minimize.setOnClickListener(v -> moveTaskToBack(true));
        bar.addView(minimize);
        root.addView(bar, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        // Mode privasi: banner sama seperti layar lain (tanpa ketuk-mati di
        // sini agar WebView akun tidak dibangun ulang); nama bar/judul/task
        // memakai displayName, tidak pernah nama asli saat privasi aktif.
        android.view.View privacyBanner = Ui.privacyBanner(this, null);
        if (privacyBanner != null) root.addView(privacyBanner);
        // Tumpukan: WebView utama di bawah, popup OAuth di atasnya, overlay
        // memuat/kosong/gagal paling atas agar tak pernah putih diam.
        stack = new FrameLayout(this);
        stack.addView(web, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));
        loadOverlay = buildLoadOverlay();
        loadOverlay.setVisibility(android.view.View.GONE);
        stack.addView(loadOverlay, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));
        jobOverlay = buildJobOverlay();
        jobOverlay.setVisibility(android.view.View.GONE);
        FrameLayout.LayoutParams olp = new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT,
                android.view.Gravity.BOTTOM);
        olp.setMargins(Ui.dp(this, 16), 0, Ui.dp(this, 16), Ui.dp(this, 16));
        stack.addView(jobOverlay, olp);
        root.addView(stack, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f));
        // v1.1.3 pindah akun cepat: strip akun tertaut di bawah halaman
        // akun; ketuk = langsung pindah slot (tab ini tetap hangat).
        // Sembunyi bila akun tertaut <2 atau job sedang berjalan.
        quickSwitchRow = Ui.row(this);
        quickSwitchRow.setPadding(Ui.dp(this, 12), Ui.dp(this, 6),
                Ui.dp(this, 12), Ui.dp(this, 8));
        quickSwitchScroll = new HorizontalScrollView(this);
        quickSwitchScroll.setHorizontalScrollBarEnabled(false);
        quickSwitchScroll.addView(quickSwitchRow);
        root.addView(quickSwitchScroll, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        refreshQuickSwitch();
        setContentView(root);
        Ui.applyFonts(root); // Inter ke teks yang dibangun langsung
        setTitle(Store.displayName(this, slot));
        try {
            setTaskDescription(new android.app.ActivityManager.TaskDescription(
                    Store.displayName(this, slot)));
        } catch (Exception ignored) {}

        receiver = new BroadcastReceiver() {
            @Override public void onReceive(Context c, Intent i) {
                if (i.getIntExtra("slot", -1) != slot()) return;
                if (ACTION_CLOSE.equals(i.getAction())) {
                    if (!jobMode.isEmpty()) return; // A13: jangan tutup slot ber-job
                    closeWarm();
                }
                else if (ACTION_RESET.equals(i.getAction())) resetSlot();
                else if (ACTION_JOB.equals(i.getAction())) handleJobBroadcast(i);
                else if (ACTION_USAGE_SYNC.equals(i.getAction())) syncUsageNow(false);
            }
        };
        IntentFilter f = new IntentFilter();
        f.addAction(ACTION_CLOSE); f.addAction(ACTION_RESET); f.addAction(ACTION_JOB);
        f.addAction(ACTION_USAGE_SYNC);
        if (Build.VERSION.SDK_INT >= 33) registerReceiver(receiver, f, Context.RECEIVER_NOT_EXPORTED);
        else registerReceiver(receiver, f);

        enforceWarmCap();
        if (resetGate) deferredIntent = getIntent();
        else handleIntent(getIntent());
        // Pintu luar + PIN aktif: halaman tidak dimuat sebelum PIN benar.
        pinDialogPending = true;
        if (PinGate.guard(this, isFromApp(getIntent()),
                () -> { pinDialogPending = false; loadHome(); },
                () -> { pinDialogPending = false; moveTaskToBack(true); })) {
            pinDialogPending = false;
            loadHome();
        }
        scheduleWatch();
        scheduleLinkProbe();
        scheduleHeartbeat();
    }

    /** Titik sentuh segar untuk spring dialog (bukan titik basi sesi lalu). */
    @Override public boolean dispatchTouchEvent(android.view.MotionEvent e) {
        if (e.getActionMasked() == android.view.MotionEvent.ACTION_DOWN) {
            Ui.lastTouchX = e.getRawX(); Ui.lastTouchY = e.getRawY();
        }
        return super.dispatchTouchEvent(e);
    }

    @Override protected void onNewIntent(Intent intent) {
        super.onNewIntent(intent);
        setIntent(intent);
        if (jobMode.isEmpty()) applyProxy(); // proxy berubah selagi hangat
        // A4: job yang datang selagi reset belum bersih ditahan, bukan dijalankan.
        if (resetGate || Store.pendingReset(this, slot())) {
            resetGate = true;
            deleteSlotFiles(slot());
            deferredIntent = intent;
            loadHome();
        } else handleIntent(intent);
        maybePinGate(intent);
    }

    private boolean isFromApp(Intent intent) {
        return intent != null && (intent.getBooleanExtra("from_app", false)
                || intent.getStringExtra("job_mode") != null);
    }
    /** Pintu luar (widget/pintasan/notifikasi): PIN dulu. Job latar & buka dari aplikasi bebas. */
    private void maybePinGate(Intent intent) {
        if (pinDialogPending || !jobMode.isEmpty()) return;
        pinDialogPending = true;
        if (PinGate.guard(this, isFromApp(intent),
                () -> pinDialogPending = false,
                () -> { pinDialogPending = false; moveTaskToBack(true); }))
            pinDialogPending = false;
    }
    private boolean homeLoaded = false;
    private void loadHome() {
        // Tunggu override proxy terpasang agar muatan pertama tidak
        // terlanjur direct sebelum proxy aktif.
        if (!proxyReady) { loadHomePending = true; return; }
        if (proxyBlocked) return; // fail-closed: jangan muat direct
        // Cookie impor (dialog tambah akun / impor berkas) dipasang
        // sebelum halaman pertama, bukan sesudahnya.
        if (!importingCookies && !Store.pendingReset(this, slot())
                && Store.file(this, "import_" + slot() + ".json").exists()) {
            doImportCookies();
            return;
        }
        if (homeLoaded) return;
        homeLoaded = true;
        int slot = slot();
        // Reset tertunda (proses mati saat reset): bersihkan cookie/storage
        // SEBELUM halaman apa pun dimuat, agar sesi lama tidak hidup lagi.
        if (Store.pendingReset(this, slot)) {
            resetGate = true;
            deleteSlotFiles(slot);
            clearSlotData(() -> {
                Store.setPendingReset(this, slot, false);
                Store.setSlotUsed(this, slot, false); // A14: sesudah reset belum tertaut
                Store.slotEvent(this, slot, "reset",
                        Store.t(this, "reset tertunda diselesaikan sebelum halaman dimuat",
                                "pending reset finished before the page loaded"));
                resetGate = false;
                if (web.getUrl() == null) web.loadUrl(Store.HOME_URL);
                Intent deferred = deferredIntent;
                deferredIntent = null;
                if (deferred != null) handleIntent(deferred);
            });
        } else if (web.getUrl() == null) {
            // Slot belum tertaut = alur login: cookie pihak ketiga hidup
            // sejak halaman login pertama (iframe Clerk), mati sesudah tertaut.
            syncThirdPartyCookies(Store.HOME_URL);
            web.loadUrl(Store.HOME_URL);
        }
    }

    /** Berkas sesi slot yang wajib hilang saat reset (A4): ekspor/impor plaintext + avatar. */
    private void deleteSlotFiles(int slot) {
        Store.file(this, "export_" + slot + ".json").delete();
        Store.file(this, "import_" + slot + ".json").delete();
        Store.avatarFile(this, slot).delete();
        Store.customAvatarFile(this, slot).delete();
    }

    /** Hapus cookie + storage slot ini; onDone sesudah penghapusan cookie selesai. */
    private void clearSlotData(Runnable onDone) {
        deleteSlotFiles(slot());
        try {
            web.clearCache(true);
            web.clearHistory();
            web.clearFormData();
            android.webkit.WebStorage.getInstance().deleteAllData();
        } catch (Exception ignored) {}
        Store.file(this, "usage_" + slot() + ".json").delete();
        Store.file(this, "work_" + slot() + ".json").delete();
        Store.file(this, "ip_" + slot() + ".json").delete();
        try {
            CookieManager cm = CookieManager.getInstance();
            cm.removeAllCookies(done -> {
                try { cm.flush(); } catch (Exception ignored) {}
                if (onDone != null) onDone.run();
            });
        } catch (Exception e) {
            if (onDone != null) onDone.run();
        }
    }

    private void handleIntent(Intent intent) {
        if (intent == null) return;
        // v1.10.4: intent pemulihan balasan hanya membawa halaman ke
        // depan; job berjalan tidak boleh dianggap buka manual.
        if (intent.getBooleanExtra("reply_recovery", false)
                && !jobMode.isEmpty()) return;
        String mode = intent.getStringExtra("job_mode");
        if (mode == null) {
            hiddenJob = false;
            // v1.1.6 Baca pemakaian manual: akun dibuka di depan;
            // sync jalan begitu halaman muse.ai siap (onPageFinished)
            // atau langsung bila tab hangat sudah termuat.
            if (intent.getBooleanExtra("usage_sync_manual", false)) {
                if (pageReady && web != null && isMuseUrl(web.getUrl()))
                    syncUsageNow(true);
                else pendingManualUsageSync = true;
            }
            // v1.1.3 Bagikan: antrekan teks/gambar untuk kolom chat
            // slot ini (tanpa auto-kirim); tick yang menunggu halaman
            // siap, PIN terbuka, dan job lain selesai.
            queueShare(intent.getStringExtra("share_text"),
                    intent.getStringExtra("share_attach"));
            return;
        }
        startJob(mode, intent.getStringExtra("job_message"),
                intent.getStringExtra("job_id"), intent.getStringExtra("job_attach"),
                intent.getBooleanExtra("job_want_reply", false), false,
                intent.getStringExtra("job_send_mode"),
                intent.getIntExtra("job_index", 0), intent.getIntExtra("job_total", 1),
                intent.getStringExtra("job_origin"),
                intent.getStringExtra("job_cancel_id"));
    }

    /**
     * v1.9.9: job latar untuk slot hangat. Payload dibaca dari berkas
     * dispatch dan divalidasi id job-nya (UUID dari BroadcastService);
     * broadcast tanpa payload sah diabaikan. Halaman akun TIDAK dibuka
     * ke depan: job jalan di task slot yang sudah ada di latar.
     */
    private void handleJobBroadcast(Intent intent) {
        try {
            String jobIdExtra = intent.getStringExtra("job_id");
            JSONObject d = Store.json(this, "job_dispatch_" + slot() + ".json");
            if (jobIdExtra == null || !jobIdExtra.equals(d.optString("job", ""))) return;
            if (System.currentTimeMillis() - d.optLong("at", 0) > 10 * 60_000L) return;
            if (!jobMode.isEmpty()) return; // antrean berurutan: jangan timpa job berjalan
            if (resetGate || Store.pendingReset(this, slot())) {
                resetGate = true;
                deleteSlotFiles(slot());
                deferredIntent = new Intent()
                        .putExtra("job_mode", d.optString("mode", ""))
                        .putExtra("job_message", d.optString("message", ""))
                        .putExtra("job_id", d.optString("job", ""))
                        .putExtra("job_attach", d.optString("attach", ""))
                        .putExtra("job_want_reply", d.optBoolean("wantReply", false))
                        .putExtra("job_send_mode", d.optString("sendMode", "background"))
                        .putExtra("job_index", d.optInt("index", 0))
                        .putExtra("job_total", d.optInt("total", 1))
                        .putExtra("job_origin", "talk".equals(d.optString("mode", ""))
                                ? "talk" : "broadcast")
                        .putExtra("job_cancel_id", d.optString("job", ""));
                loadHome();
                return;
            }
            startJob(d.optString("mode", ""), d.optString("message", ""),
                    d.optString("job", ""), d.optString("attach", ""),
                    d.optBoolean("wantReply", false), true,
                    d.optString("sendMode", "background"),
                    d.optInt("index", 0), d.optInt("total", 1),
                    "talk".equals(d.optString("mode", "")) ? "talk" : "broadcast",
                    d.optString("job", ""));
        } catch (Exception ignored) {}
    }

    /**
     * Mulai job di slot ini. alreadyBackground=true berarti slot sudah
     * di latar (broadcast hangat) atau sedang dilihat pengguna — dua
     * keadaan itu tidak dipindah. alreadyBackground=false berarti
     * Activity baru dibuka khusus job (slot dingin): halaman ditunggu
     * siap di depan (komposer terdeteksi), baru kembali ke Talk dan
     * job lanjut di latar (v1.10.0; v1.9.9 langsung kembali membuat
     * WebView tak termuat di latar, detect unknown selamanya).
     */
    private void startJob(String mode, String message, String id, String attach,
                          boolean wantReply, boolean alreadyBackground,
                          String sendMode, int index, int total,
                          String origin, String cancelId) {
        if (mode == null || mode.isEmpty()) return;
        if ("usage".equals(mode)) {
            // Job kuota antrean versi lama: jalur job usage dihapus
            // v1.1.6 (anggaran waktunya tidak muat). Selesaikan jujur
            // sekarang; kuota terbaca saat halaman akun dibuka.
            try {
                JSONObject o = new JSONObject();
                o.put("job", id == null ? "" : id); o.put("slot", slot());
                o.put("ok", false);
                o.put("detail", Store.t(this,
                        "job kuota lama dibatalkan; kuota terbaca saat akun dibuka",
                        "legacy quota job cancelled; quota is read when the account opens"));
                o.put("reply", ""); o.put("clicked", false);
                o.put("uncertain", false);
                o.put("at", System.currentTimeMillis());
                Store.putJson(this, "job_result_" + slot() + ".json", o);
            } catch (Exception ignored) {}
            return;
        }
        jobSendMode = sendMode == null || sendMode.isEmpty()
                ? Store.sendMode(this) : sendMode;
        jobReliable = Features.reliableForeground(mode, jobSendMode);
        jobIndex = Math.max(0, index); jobTotal = Math.max(1, total);
        jobOrigin = origin == null || origin.isEmpty()
                ? ("talk".equals(mode) ? "talk" : "broadcast") : origin;
        jobCancelId = cancelId == null || cancelId.isEmpty()
                ? (id == null ? "" : id) : cancelId;
        jobOpenedForJob = !resumedUi;
        hiddenJob = !resumedUi;
        jobBackgrounded = alreadyBackground && hiddenJob;
        jobMode = mode;
        jobMessage = message == null ? "" : message;
        jobId = id == null ? "" : id;
        jobPhase = 0; jobAttempts = 0; jobClicked = false; jobSentVerified = false;
        jobToken = jobId + ":" + (++jobGeneration); // A33: event generasi lama ditolak
        baselineReply = ""; replyCandidate = ""; replyStablePolls = 0;
        replyPhaseStart = 0; replyFirstTextAt = 0; replyStableLogged = false;
        replyRecoveryStep = 0; replyRecoveryForeground = false;
        selectorProbed = false;
        jobAttach = attach == null ? "" : attach;
        jobWantReply = wantReply;
        jobAttachDone = false;
        probeLog.setLength(0);
        diagLog.setLength(0); diagStart = System.currentTimeMillis();
        jobPhaseSeen = -1; jobPhaseSince = diagStart; verifyFoundStreak = 0;
        boolean coldSend = !jobReliable && !alreadyBackground && hiddenJob
                && ("talk".equals(mode) || "broadcast".equals(mode));
        diag("dispatch mode=" + mode + " kirim="
                + (jobReliable ? "andal-depan" : "latar")
                + " progres=" + (jobIndex + 1) + "/" + jobTotal
                + (alreadyBackground ? " latar"
                : coldSend ? " buka-tunggu-siap" : " buka-lalu-kembali"));
        long budget = "talk".equals(mode) || jobWantReply ? 240_000 : 120_000;
        jobDeadline = System.currentTimeMillis() + budget;
        // Label jujur selama halaman dingin disiapkan di depan.
        writeJobStage(coldSend || jobReliable ? "menyiapkan" : "mulai");
        updateJobOverlay();
        // Impor cookie: pasang cookie dulu, halaman dimuat sesudahnya
        // oleh doImportCookies — jangan loadHome lebih dulu.
        if ("import".equals(mode)) { doImportCookies(); return; }
        // Job dari aplikasi sendiri: halaman boleh dimuat walau dialog
        // PIN pintu-luar masih menunggu (sama seperti jalur buka lama).
        loadHome();
        // v1.9.8: job kirim tidak boleh jalan di halaman asing/login/
        // pengaturan yang ditinggal pengguna — muat HOME dulu, detect
        // polling yang menunggu komposer (pola Musenatix: slot selalu
        // dimulai dari halaman chat, bukan halaman sisa).
        if (("talk".equals(mode) || "broadcast".equals(mode)) && web != null) {
            String u = web.getUrl() == null ? "" : web.getUrl().toLowerCase(java.util.Locale.US);
            if (!isMuseUrl(web.getUrl()) || u.contains("login") || u.contains("signin")
                    || u.contains("/auth") || u.contains("setting") || u.contains("usage")) {
                diag("navigasi-home dari=" + hostOf(web.getUrl()));
                pageReady = false;
                web.loadUrl(Store.HOME_URL);
            }
            try { web.onResume(); web.resumeTimers(); } catch (Exception ignored) {}
        }
        if ("export".equals(mode)) { doExportCookies(); return; }
        if (pageReady) scheduleJobTick(600);
        // bila halaman belum siap, onPageFinished yang memicu jobTick
        String tok = jobToken;
        ui.postDelayed(() -> {
            if (tok.equals(jobToken) && !jobMode.isEmpty() && jobPhase == 0) scheduleJobTick(0);
        }, 8000);
    }

    /**
     * Override timezone halaman Muse sesuai pengaturan (mis. mengikuti
     * lokasi proxy). Kosong = ikuti HP. Menimpa Intl.DateTimeFormat dan
     * Date.getTimezoneOffset di halaman muse.ai saja.
     */
    private void applyTimezoneOverride(WebView v, String url) {
        try {
            String tz = Store.setting(this, "timezone_override_slot" + slot(), "");
            if (tz.isEmpty()) tz = Store.setting(this, "timezone_override", "");
            if (tz.isEmpty() || url == null || !isMuseUrl(url)) return;
            if (!tz.matches("[A-Za-z0-9/_+-]+")) return;
            String js = "(function(){try{var TZ='" + tz + "';"
                    + "var Orig=Intl.DateTimeFormat;"
                    + "Intl.DateTimeFormat=function(l,o){o=o||{};if(!o.timeZone)o.timeZone=TZ;"
                    + "return new Orig(l,o);};"
                    + "Intl.DateTimeFormat.prototype=Orig.prototype;"
                    + "Intl.DateTimeFormat.supportedLocalesOf=Orig.supportedLocalesOf;"
                    + "var ro=Orig.prototype.resolvedOptions;"
                    + "Orig.prototype.resolvedOptions=function(){var r=ro.call(this);r.timeZone=TZ;return r;};"
                    + "Date.prototype.getTimezoneOffset=function(){"
                    + "var d=new Date(this.getTime());"
                    + "var s=d.toLocaleString('en-US',{timeZone:TZ});"
                    + "var u=d.toLocaleString('en-US',{timeZone:'UTC'});"
                    + "return Math.round((new Date(u)-new Date(s))/60000);};"
                    + "}catch(e){}})()";
            v.evaluateJavascript(js, null);
        } catch (Exception ignored) {}
    }

    // ---------- proxy per proses ----------
    private void markProxyReady() {
        proxyReady = true;
        proxyBlocked = false;
        if (importPending) {
            importPending = false;
            ui.post(this::doImportCookies);
            return;
        }
        if (loadHomePending) { loadHomePending = false; ui.post(this::loadHome); }
    }

    /** Proxy aktif tapi gagal dipasang: berhenti jujur, jangan direct. */
    private void proxyFailClosed(String reasonId, String reasonEn) {
        proxyBlocked = true;
        Store.slotEvent(this, slot(), "proxy_fail", Store.t(this, reasonId, reasonEn));
        ui.post(() -> {
            if (web != null) web.stopLoading();
            if (loadOverlay == null) { // UI belum dibangun (onCreate awal)
                ui.postDelayed(() -> proxyFailClosed(reasonId, reasonEn), 600);
                return;
            }
            showLoadOverlay(Store.t(this, "Proxy tidak terpasang", "Proxy not applied"),
                    Store.t(this, reasonId, reasonEn)
                            + Store.t(this, ". Halaman tidak dimuat langsung demi keamanan akun. Periksa pengaturan proxy, lalu coba lagi.",
                                    ". The page was not loaded directly, to protect the account. Check the proxy settings, then retry."),
                    true);
        });
    }

    /** Matikan bridge lokal + koneksinya (slot tutup/proxy berubah/mati). */
    private void stopProxyBridge() {
        ProxyBridge b = proxyBridge;
        proxyBridge = null;
        proxyBridgeSig = null;
        if (b != null) b.stop();
    }

    /**
     * Kegagalan bridge/upstream dari thread koneksi: catat jujur di log
     * slot (maks sekali per menit), hanya kategori — tidak pernah
     * kredensial/host upstream. Halaman menerima 502 dari bridge,
     * tidak dimuat direct.
     */
    private void onProxyBridgeFailure(String category) {
        long now = System.currentTimeMillis();
        long last = lastBridgeFailEventAt.get();
        if (now - last < 60_000) return;
        if (!lastBridgeFailEventAt.compareAndSet(last, now)) return;
        Store.slotEvent(this, slot(), "proxy_fail",
                Store.t(this, "bridge proxy lokal: upstream gagal (",
                        "local proxy bridge: upstream failed (")
                        + category
                        + Store.t(this, "); halaman tidak dimuat langsung",
                                "); page was not loaded directly"));
    }

    /**
     * Pasang override proxy proses ini. v1.1.0: fail-closed default —
     * addDirect hanya bila pengguna eksplisit mengaktifkan fallback
     * (allowDirectFallback / setting proxy_fallback_<key>). Dipanggil di
     * onCreate, onNewIntent, onResume; bila konfigurasi berubah dan
     * halaman sudah termuat, halaman dimuat ulang sesudah override baru
     * terpasang. Job berjalan tidak diganggu (pemanggil memeriksa).
     *
     * v1.1.3: upstream berusername (HTTP/SOCKS5) tidak lagi diarahkan
     * langsung ke WebView (WebView tidak bisa login proxy), melainkan
     * lewat ProxyBridge lokal 127.0.0.1 port acak yang menyuntikkan
     * kredensial. Tanpa username perilaku lama tetap: langsung upstream.
     * Bridge gagal dimulai = fail-closed seperti proxy gagal dipasang.
     */
    private void applyProxy() {
        try {
            JSONObject slotProxy = Store.proxyRaw(this, "slot" + slot());
            String key = slotProxy.optBoolean("enabled", false)
                    ? "slot" + slot() : "global";
            JSONObject p = Store.proxy(this, slot());
            String sig = key + "|" + p.toString().hashCode() + "|"
                    + Store.setting(this, "proxy_fallback_" + key, "0");
            final boolean needBridge = p.optBoolean("enabled", false)
                    && !p.optString("user", "").isEmpty();
            // Konfigurasi sama tapi bridge mati (mis. accept gagal):
            // jangan diam — pasang ulang di bawah.
            if (sig.equals(appliedProxySig) && proxyReady && !proxyBlocked
                    && (!needBridge || (proxyBridge != null && proxyBridge.isRunning())))
                return;
            boolean pageLoaded = web != null && web.getUrl() != null;
            if (!p.optBoolean("enabled", false)) {
                stopProxyBridge(); // proxy dinonaktifkan: bridge ikut mati
                appliedProxySig = sig;
                if (WebViewFeature.isFeatureSupported(WebViewFeature.PROXY_OVERRIDE))
                    ProxyController.getInstance().clearProxyOverride(
                            (Executor) Runnable::run, () -> {
                                markProxyReady();
                                if (pageLoaded) ui.post(() -> web.loadUrl(Store.HOME_URL));
                            });
                else markProxyReady();
                return;
            }
            if (!WebViewFeature.isFeatureSupported(WebViewFeature.PROXY_OVERRIDE)) {
                stopProxyBridge();
                appliedProxySig = sig;
                proxyFailClosed("proxy aktif tetapi WebView perangkat tidak mendukung override proxy",
                        "proxy is on but this device WebView does not support proxy override");
                return;
            }
            String host = p.optString("host", "").trim();
            int port = p.optInt("port", 0);
            if (host.isEmpty() || port <= 0 || port > 65535) {
                stopProxyBridge();
                appliedProxySig = sig;
                proxyFailClosed("proxy aktif tetapi host/port belum valid",
                        "proxy is on but host/port is not valid");
                return;
            }
            String type = p.optString("type", "http").trim()
                    .toLowerCase(Locale.US);
            String rule;
            if (needBridge) {
                if (!"http".equals(type) && !"socks5".equals(type)
                        && !"socks".equals(type)) {
                    stopProxyBridge();
                    appliedProxySig = sig;
                    proxyFailClosed("tipe proxy berpassword ini tidak didukung bridge lokal",
                            "this password proxy type is not supported by the local bridge");
                    return;
                }
                String bridgeSig = key + "|" + type + "|" + host + "|" + port
                        + "|" + p.optString("user", "")
                        + "|" + p.optString("pass", "").hashCode();
                if (proxyBridge == null || !proxyBridge.isRunning()
                        || !bridgeSig.equals(proxyBridgeSig)) {
                    stopProxyBridge(); // proxy diganti: bridge lama mati dulu
                    ProxyBridge bridge = new ProxyBridge(type, host, port,
                            p.optString("user", ""), p.optString("pass", ""),
                            this::onProxyBridgeFailure);
                    try {
                        bridge.start(); // bind 127.0.0.1 port acak, cepat
                    } catch (Exception e) {
                        bridge.stop();
                        appliedProxySig = sig;
                        proxyFailClosed("bridge proxy lokal gagal dimulai: "
                                        + e.getClass().getSimpleName(),
                                "local proxy bridge failed to start: "
                                        + e.getClass().getSimpleName());
                        return;
                    }
                    proxyBridge = bridge;
                    proxyBridgeSig = bridgeSig;
                }
                rule = "http://127.0.0.1:" + proxyBridge.localPort();
            } else {
                stopProxyBridge(); // tanpa kredensial: langsung upstream
                String ruleHost = host.contains(":") && !host.startsWith("[")
                        ? "[" + host + "]" : host; // IPv6 wajib kurung siku
                rule = type + "://" + ruleHost + ":" + port;
            }
            boolean allowDirect = p.optBoolean("allowDirectFallback", false)
                    || "1".equals(Store.setting(this, "proxy_fallback_" + key, "0"));
            ProxyConfig.Builder b = new ProxyConfig.Builder().addProxyRule(rule);
            if (allowDirect) b.addDirect();
            ProxyConfig cfg = b.build();
            boolean changed = appliedProxySig != null && !sig.equals(appliedProxySig);
            appliedProxySig = sig;
            ProxyController.getInstance().setProxyOverride(cfg,
                    (Executor) Runnable::run, () -> {
                        markProxyReady();
                        Store.slotEvent(this, slot(), "proxy_ok",
                                needBridge
                                        ? Store.t(this, "proxy berpassword terpasang lewat bridge lokal sebelum halaman dimuat",
                                                "password proxy applied via local bridge before page load")
                                        : Store.t(this, "proxy terpasang sebelum halaman dimuat",
                                                "proxy applied before page load"));
                        if (changed && pageLoaded && jobMode.isEmpty())
                            ui.post(() -> web.loadUrl(Store.HOME_URL));
                    });
        } catch (Exception e) {
            stopProxyBridge(); // jangan tinggalkan bridge tanpa override
            proxyFailClosed("gagal memasang proxy: " + e.getClass().getSimpleName(),
                    "could not apply proxy: " + e.getClass().getSimpleName());
        }
    }

    /** Indikator origin di bar akun (A18): host persis + status sesi terakhir. */
    private void updateOriginLabel(String url) {
        if (originLabel == null) return;
        String host = "";
        try { host = Uri.parse(url == null ? "" : url).getHost(); } catch (Exception ignored) {}
        if (host == null || host.isEmpty()) host = "muse.ai";
        boolean muse = isMuseHost(host);
        boolean auth = !muse && url != null && isAuthUrl(Uri.parse(url));
        JSONObject w = Store.work(this, slot());
        String status = w.optBoolean("expired", false)
                ? Store.t(this, "sesi kedaluwarsa", "session expired")
                : w.optBoolean("working", false)
                ? Store.t(this, "sedang bekerja", "working")
                : Store.slotUsed(this, slot())
                ? Store.t(this, "tertaut", "linked")
                : Store.t(this, "belum tertaut", "not linked");
        originLabel.setText(host + " · " + status
                + (auth ? Store.t(this, " · login", " · sign-in")
                        : muse ? "" : Store.t(this, " · bukan Muse", " · not Muse")));
        originLabel.setTextColor(muse ? Ui.muted(this)
                : auth ? Ui.warn(this) : Ui.danger(this));
        originLabel.setContentDescription(Store.t(this, "Halaman: ", "Page: ") + host
                + ", " + status);
    }

    private boolean bridgesOn = false;
    /** v1.1.7: bridge dipasang SEKALI (pola referensi), tidak dicabut/
     *  dipasang ulang (objek JS sesudah halaman termuat bisa tak terlihat
     *  sampai reload -> hasil kuota hilang diam-diam). Keamanan: semua
     *  metode bridge memeriksa bridgeOriginOk (https muse.ai saja);
     *  popup OAuth tidak pernah diberi bridge. */
    private void syncBridges(WebView w, String url) {
        if (w != web || bridgesOn) return;
        bridgesOn = true;
        w.addJavascriptInterface(new Bridge(), "RemuseBridge");
        w.addJavascriptInterface(new BlobBridge(), "RemuseBlob");
        w.addJavascriptInterface(new JobBridge(), "RemuseJob");
    }
    private boolean bridgeOriginOk() { return web != null && isMuseUrl(web.getUrl()); }

    /** Cookie pihak ketiga: hanya selama alur auth (Features.thirdPartyCookiesWanted). */
    private void setThirdPartyCookies(boolean on) {
        try {
            CookieManager cm = CookieManager.getInstance();
            if (web != null) cm.setAcceptThirdPartyCookies(web, on);
            if (popup != null) cm.setAcceptThirdPartyCookies(popup, on);
        } catch (Exception ignored) {}
    }
    private void syncThirdPartyCookies(String url) {
        int nav = url == null ? Features.NAV_MUSE : classify(Uri.parse(url));
        setThirdPartyCookies(Features.thirdPartyCookiesWanted(
                nav, Store.slotUsed(this, slot()), authFlowActive));
    }
    /** Alur login dimulai di host auth: cookie pihak ketiga hidup, kejadian tercatat (host saja). */
    private void beginAuthFlow(String host) {
        if (host != null && !host.isEmpty()) lastAuthHost = host;
        if (!authFlowActive) {
            authFlowActive = true;
            Store.slotEvent(this, slot(), "auth",
                    Store.t(this, "login dimulai di ", "sign-in started at ")
                            + (lastAuthHost.isEmpty()
                                    ? Store.t(this, "penyedia login", "the sign-in provider")
                                    : lastAuthHost));
        }
        setThirdPartyCookies(true);
    }
    /** Alur login selesai/batal: cookie pihak ketiga mati lagi bila slot sudah tertaut. */
    private void endAuthFlow(boolean success) {
        if (!authFlowActive) { syncThirdPartyCookies(web == null ? null : web.getUrl()); return; }
        authFlowActive = false;
        if (!success) Store.slotEvent(this, slot(), "auth_fail",
                Store.t(this, "login tidak selesai di ", "sign-in did not finish at ")
                        + (lastAuthHost.isEmpty() ? "muse.ai" : lastAuthHost));
        lastAuthHost = "";
        syncThirdPartyCookies(web == null ? null : web.getUrl());
        try { CookieManager.getInstance().flush(); } catch (Exception ignored) {}
    }
    /** Nama + avatar di bar akun segar sesudah login terdeteksi. */
    private void refreshBarIdentity() {
        ui.post(() -> {
            if (barName != null) barName.setText(Store.displayName(this, slot()));
            if (avatarBox != null) {
                avatarBox.removeAllViews();
                avatarBox.addView(Ui.avatar(this, slot(), 36));
            }
            setTitle(Store.displayName(this, slot()));
            updateOriginLabel(web == null ? null : web.getUrl());
            refreshQuickSwitch(); // nama/status tertaut bisa berubah
        });
    }

    // ---------- overlay memuat / kosong / gagal (bukan putih diam) ----------
    private FrameLayout buildLoadOverlay() {
        FrameLayout scrim = new FrameLayout(this);
        scrim.setBackgroundColor(Ui.dark(this) ? 0x99000000 : 0x59000000);
        scrim.setClickable(true);
        LinearLayout card = Ui.cardView(this);
        card.setPadding(Ui.dp(this, 20), Ui.dp(this, 20), Ui.dp(this, 20), Ui.dp(this, 16));
        int screenDp = Ui.screenWidthDp(this);
        int cardW = Ui.dp(this, Math.min(360, Math.max(240, screenDp - 32)));
        FrameLayout.LayoutParams cardLp = new FrameLayout.LayoutParams(
                cardW, ViewGroup.LayoutParams.WRAP_CONTENT, android.view.Gravity.CENTER);
        card.setLayoutParams(cardLp);
        loadTitle = Ui.text(this, Store.t(this, "Memuat halaman", "Loading page"), 17, true);
        loadTitle.setAccessibilityLiveRegion(android.view.View.ACCESSIBILITY_LIVE_REGION_POLITE);
        card.addView(loadTitle);
        loadHost = Ui.muted(this, "muse.ai", 13);
        loadHost.setSingleLine(true);
        loadHost.setEllipsize(android.text.TextUtils.TruncateAt.END);
        loadHost.setPadding(0, Ui.dp(this, 4), 0, 0);
        card.addView(loadHost);
        loadStatus = Ui.muted(this, "", 14);
        loadStatus.setPadding(0, Ui.dp(this, 8), 0, Ui.dp(this, 12));
        card.addView(loadStatus);
        loadProgress = new android.widget.ProgressBar(
                this, null, android.R.attr.progressBarStyleHorizontal);
        loadProgress.setMax(100);
        loadProgress.setProgress(0);
        card.addView(loadProgress, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        loadRetry = Ui.button(this, Store.t(this, "Coba lagi", "Try again"), true);
        loadCancel = Ui.button(this, Store.t(this, "Batal", "Cancel"), false);
        loadDismiss = Ui.button(this, Store.t(this, "Sembunyikan", "Hide"), false);
        for (android.widget.Button b : new android.widget.Button[]{loadRetry, loadCancel, loadDismiss}) {
            LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
            lp.setMargins(0, Ui.dp(this, 8), 0, 0);
            b.setLayoutParams(lp);
            card.addView(b);
        }
        loadRetry.setOnClickListener(v -> retryLoad());
        loadCancel.setOnClickListener(v -> cancelLoad());
        loadDismiss.setOnClickListener(v -> hideLoadOverlay());
        scrim.addView(card);
        return scrim;
    }
    private static String hostOf(String url) {
        try {
            String h = Uri.parse(url == null ? "" : url).getHost();
            return h == null || h.isEmpty() ? "muse.ai" : h;
        } catch (Exception e) { return "muse.ai"; }
    }
    /** Muat halaman dimulai: overlay muncul sesudah jeda singkat (anti-kedip). */
    private void onLoadStarted(WebView v, String url) {
        loadView = v;
        loadUrl = url == null ? "" : url;
        loadStartedAt = System.currentTimeMillis();
        loadFinished = false;
        int gen = ++loadGeneration;
        if (loadShowTick != null) ui.removeCallbacks(loadShowTick);
        if (loadTimeoutTick != null) ui.removeCallbacks(loadTimeoutTick);
        loadShowTick = () -> {
            if (gen == loadGeneration && !loadFinished) showLoadOverlay(
                    Store.t(this, "Memuat halaman", "Loading page"),
                    Store.t(this, "Menunggu ", "Waiting for ") + hostOf(loadUrl) + "…",
                    false);
        };
        ui.postDelayed(loadShowTick, 600);
        loadTimeoutTick = () -> {
            if (gen != loadGeneration) return;
            if (Features.loadTimedOut(loadStartedAt, System.currentTimeMillis(), loadFinished)) {
                Store.slotEvent(this, slot(), "auth_fail",
                        Store.t(this, "halaman ", "page ") + hostOf(loadUrl)
                                + Store.t(this, " memuat lebih dari 30 detik",
                                          " took over 30 seconds to load"));
                showLoadOverlay(
                        Store.t(this, "Memuat terlalu lama", "Taking too long"),
                        hostOf(loadUrl) + Store.t(this,
                                " belum selesai dimuat sesudah 30 detik. Periksa koneksi, lalu coba lagi.",
                                " has not finished loading after 30 seconds. Check the connection, then try again."),
                        true);
            }
        };
        ui.postDelayed(loadTimeoutTick, Features.LOAD_TIMEOUT_MS);
    }
    private void onLoadFinished(WebView v, String url) {
        if (v == loadView) {
            loadFinished = true;
            loadGeneration++;
            if (loadShowTick != null) ui.removeCallbacks(loadShowTick);
            if (loadTimeoutTick != null) ui.removeCallbacks(loadTimeoutTick);
            hideLoadOverlay();
        }
        // Deteksi putih kosong: selesai dimuat tapi body praktis tak berisi.
        int gen = loadGeneration;
        ui.postDelayed(() -> {
            if (gen != loadGeneration || v.getUrl() == null
                    || !v.getUrl().equals(url)) return;
            v.evaluateJavascript(Js.BLANK_PROBE, value -> {
                if (gen != loadGeneration) return;
                try {
                    String s = value == null ? "" : value.replace("\"", "");
                    int colon = s.indexOf(':');
                    int textLen = Integer.parseInt(s.substring(0, colon));
                    int elems = Integer.parseInt(s.substring(colon + 1));
                    if (Features.isBlankPage(textLen, elems) && isMuseUrl(url)) {
                        loadView = v; loadUrl = url;
                        Store.slotEvent(this, slot(), "auth_fail",
                                Store.t(this, "halaman ", "page ") + hostOf(url)
                                        + Store.t(this, " tampil kosong", " rendered blank"));
                        showLoadOverlay(
                                Store.t(this, "Halaman kosong", "Blank page"),
                                hostOf(url) + Store.t(this,
                                        " selesai dimuat tetapi tampil kosong. Coba lagi, atau batal untuk kembali.",
                                        " finished loading but rendered blank. Try again, or cancel to go back."),
                                true);
                    }
                } catch (Exception ignored) {}
            });
        }, 4000);
    }
    private void showLoadOverlay(String title, String status, boolean problem) {
        if (loadOverlay == null) return;
        ui.post(() -> {
            loadTitle.setText(title);
            loadHost.setText(hostOf(loadUrl));
            loadStatus.setText(status);
            loadProgress.setVisibility(problem
                    ? android.view.View.GONE : android.view.View.VISIBLE);
            loadDismiss.setVisibility(problem
                    ? android.view.View.VISIBLE : android.view.View.GONE);
            // Overlay "memuat" tidak boleh memblokir sentuhan di rantai
            // redirect login; hanya overlay masalah yang menahan layar.
            if (loadOverlay != null) loadOverlay.setClickable(problem);
            loadOverlay.setVisibility(android.view.View.VISIBLE);
            loadOverlay.bringToFront();
        });
    }
    private void hideLoadOverlay() {
        if (loadOverlay != null) ui.post(() ->
                loadOverlay.setVisibility(android.view.View.GONE));
    }
    private void retryLoad() {
        hideLoadOverlay();
        if (proxyBlocked) { // coba pasang proxy lagi, bukan muat direct
            appliedProxySig = null;
            loadHomePending = true;
            applyProxy();
            return;
        }
        WebView v = loadView != null ? loadView : web;
        if (v == null) return;
        if (loadUrl != null && !loadUrl.isEmpty()
                && classify(Uri.parse(loadUrl)) != Features.NAV_EXTERNAL
                && classify(Uri.parse(loadUrl)) != Features.NAV_BLOCKED)
            v.loadUrl(loadUrl);
        else v.reload();
    }
    private void cancelLoad() {
        hideLoadOverlay();
        loadFinished = true;
        loadGeneration++;
        if (popup != null && loadView == popup) { closePopup(false); return; }
        if (web != null) {
            web.stopLoading();
            if (proxyBlocked) return; // fail-closed: tetap tidak direct
            if (!isMuseUrl(web.getUrl())) {
                if (authFlowActive) endAuthFlow(false);
                web.loadUrl(Store.HOME_URL);
            }
        }
    }

    // ---------- popup OAuth terlihat (dulu tak pernah ditempel ke jendela) ----------
    private void openPopup(WebView popupView) {
        closePopupViewsOnly();
        popup = popupView;
        popupBox = Ui.col(this);
        popupBox.setBackgroundColor(Ui.bg(this));
        LinearLayout bar = Ui.row(this);
        bar.setPadding(Ui.dp(this, 16), Ui.dp(this, 4), Ui.dp(this, 8), Ui.dp(this, 4));
        bar.setMinimumHeight(Ui.dp(this, 48));
        popupHostLabel = Ui.muted(this,
                Store.t(this, "Login · memuat…", "Sign-in · loading…"), 13);
        popupHostLabel.setSingleLine(true);
        popupHostLabel.setEllipsize(android.text.TextUtils.TruncateAt.END);
        bar.addView(popupHostLabel, new LinearLayout.LayoutParams(
                0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        android.widget.Button close = Ui.button(this,
                Store.t(this, "Tutup", "Close"), false);
        close.setContentDescription(Store.t(this, "Tutup jendela login", "Close sign-in window"));
        close.setOnClickListener(v -> closePopup(false));
        bar.addView(close);
        popupBox.addView(bar, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        popupBox.addView(popupView, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f));
        stack.addView(popupBox, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));
        if (loadOverlay != null) loadOverlay.bringToFront();
        beginAuthFlow("");
        setThirdPartyCookies(true);
    }
    private void closePopupViewsOnly() {
        if (popupBox != null && stack != null) stack.removeView(popupBox);
        if (popup != null) {
            try { popup.stopLoading(); popup.destroy(); } catch (Exception ignored) {}
        }
        popup = null;
        popupBox = null;
        popupHostLabel = null;
    }
    /** Popup ditutup (sendiri oleh halaman / tombol Tutup / Batal): probe sesi utama. */
    private void closePopup(boolean finishedByPage) {
        boolean had = popup != null;
        closePopupViewsOnly();
        hideLoadOverlay();
        if (!had) return;
        if (!finishedByPage && authFlowActive) endAuthFlow(false);
        probeAfterAuthReturn();
    }
    /** Sesudah kembali dari auth: probe status berulang sampai tertaut terbukti. */
    private void probeAfterAuthReturn() {
        if (web == null || !isMuseUrl(web.getUrl())) return;
        for (long delay : new long[]{800, 2500, 6000}) {
            ui.postDelayed(() -> {
                if (web != null && jobMode.isEmpty() && isMuseUrl(web.getUrl())) {
                    probeLinkNow();
                    web.evaluateJavascript(Js.WATCH_PROBE, null);
                    web.evaluateJavascript(Js.AVATAR_PROBE, null);
                }
            }, delay);
        }
        ui.postDelayed(this::refreshBarIdentity, 7000);
    }

    // ---------- v1.9.6 probe tertaut tanpa bridge ----------
    /**
     * Akar bug lapangan: sudah masuk chat (Phoenix) tapi bar "belum
     * tertaut" + beranda 0/20. Probe lama (WATCH_PROBE lewat bridge)
     * hanya jalan 3 dtk sesudah onPageFinished dan tiap 60 dtk;
     * transisi login->chat di muse.ai adalah navigasi SPA tanpa
     * onPageFinished baru, dan bridge yang dicabut selama OAuth lalu
     * dipasang lagi tidak terlihat JS sampai reload. Probe ini memakai
     * ValueCallback evaluateJavascript (tanpa bridge) dan berputar
     * rapat selagi belum tertaut, jadi akun yang sudah login sebelum
     * update pun terdeteksi dari sesi cookie yang utuh tanpa login ulang.
     */
    private void scheduleLinkProbe() {
        if (linkTick != null) return;
        linkTick = new Runnable() {
            @Override public void run() {
                probeLinkNow();
                boolean linked = Store.slotUsed(BaseAccountActivity.this, slot())
                        && !Store.work(BaseAccountActivity.this, slot())
                                .optBoolean("expired", false);
                ui.postDelayed(this, linked ? 30_000 : 2_500);
            }
        };
        ui.postDelayed(linkTick, 1_500);
    }

    private void probeLinkNow() {
        if (web == null || !jobMode.isEmpty() || !isMuseUrl(web.getUrl())) return;
        web.evaluateJavascript(Js.LINK_PROBE, value -> {
            if (value == null) return;
            String raw = value.replace("\"", "").trim();
            String[] p = raw.split(";");
            if (p.length < 6) return;
            boolean[] b = new boolean[6];
            for (int i = 0; i < 6; i++) b[i] = "1".equals(p[i].trim());
            applyLinkState(Features.linkState(b[0], b[1], b[2], b[3], b[4], b[5]));
        });
    }

    private void applyLinkState(int state) {
        try { applyLinkStateInner(state); } catch (Exception ignored) {}
    }

    private void applyLinkStateInner(int state) throws Exception {
        if (state == Features.LINK_UNKNOWN) return; // belum cukup bukti
        if (state == Features.LINK_LOGIN) {
            // Halaman login: hanya berarti kedaluwarsa bila slot pernah
            // tertaut; slot baru yang belum login bukan "kedaluwarsa".
            if (!Store.slotUsed(this, slot())) return;
            JSONObject w = Store.work(this, slot());
            if (w.optBoolean("expired", false)) return;
            w.put("expired", true);
            w.put("working", false);
            w.put("checkedAt", System.currentTimeMillis());
            Store.putJson(this, "work_" + slot() + ".json", w);
            Store.slotEvent(this, slot(), "expired",
                    Store.t(this, "sesi kedaluwarsa terdeteksi (halaman login)",
                            "expired session detected (login page)"));
            refreshBarIdentity();
            WidgetProvider.refresh(this);
            return;
        }
        // LINK_LINKED: bukti chat aplikasi di halaman muse.ai.
        boolean wasLinked = Store.slotUsed(this, slot());
        boolean wasExpired = Store.work(this, slot()).optBoolean("expired", false);
        if (wasLinked && !wasExpired) return;
        Store.setSlotUsed(this, slot(), true);
        JSONObject w = Store.work(this, slot());
        w.put("expired", false);
        w.put("checkedAt", System.currentTimeMillis());
        Store.putJson(this, "work_" + slot() + ".json", w);
        Store.slotEvent(this, slot(), "login",
                Store.t(this, "login terdeteksi di halaman akun",
                        "sign-in detected on the account page")
                        + (lastAuthHost.isEmpty() ? ""
                                : Store.t(this, " lewat ", " via ") + lastAuthHost));
        if (authFlowActive) endAuthFlow(true);
        refreshBarIdentity();
        ui.postDelayed(this::refreshBarIdentity, 3000); // avatar menyusul
        if (web != null && isMuseUrl(web.getUrl()))
            web.evaluateJavascript(Js.AVATAR_PROBE, null);
        WidgetProvider.refresh(this);
    }

    /** Buat ulang WebView yang proses renderernya mati; cookie sesi tetap. */
    private void recoverWebView(WebView dead, boolean isPopup) {
        try {
            if (isPopup) {
                closePopupViewsOnly();
                toast(Store.t(this, "Halaman login tertutup karena memori penuh. Coba lagi.",
                        "Login page closed due to low memory. Please retry."));
                return;
            }
            if (dead != web) return; // sudah diganti pemulihan lain
            ViewGroup parent = (ViewGroup) dead.getParent();
            if (parent != null) parent.removeView(dead);
            try { dead.stopLoading(); dead.destroy(); } catch (Exception ignored) {}
            web = new WebView(this);
            configureWebView(web);
            if (stack != null) stack.addView(web, 0, new FrameLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));
            pageReady = false;
            homeLoaded = false;
            toast(Store.t(this, "Halaman dimuat ulang karena memori penuh. Sesi login tetap tersimpan.",
                    "Page reloaded due to low memory. Your login session is kept."));
            loadHome();
        } catch (Exception e) {
            diag("recover-webview gagal: " + e.getMessage());
        }
    }

    private void configureWebView(WebView w) { configureWebView(w, false); }
    private void configureWebView(WebView w, boolean isPopup) {
        WebSettings s = w.getSettings();
        s.setJavaScriptEnabled(true);
        s.setDomStorageEnabled(true);
        s.setDatabaseEnabled(true);
        s.setAllowFileAccess(false);
        s.setAllowContentAccess(false); // A18: halaman tidak perlu akses content://
        // v1.1.0 isolasi: mixed content ditolak. muse.ai dan penyedia
        // login modern semuanya HTTPS; subresource http di halaman https
        // adalah permukaan serangan, bukan kebutuhan alur login.
        s.setMixedContentMode(WebSettings.MIXED_CONTENT_NEVER_ALLOW);
        s.setOffscreenPreRaster(true);
        s.setSafeBrowsingEnabled(true);
        // v1.1.3 Mode Aman per slot: layer software + UA WebView asli
        // (setUserAgentString kustom TIDAK dipanggil sama sekali).
        // Dibaca di sini saja, jadi mengubahnya berlaku sesudah tab
        // akun ditutup lalu dibuka lagi (WebView dibuat ulang).
        boolean safeMode = Store.slotSafeMode(this, slot());
        if (safeMode) w.setLayerType(View.LAYER_TYPE_SOFTWARE, null);
        else s.setUserAgentString(ua());
        s.setUseWideViewPort(Store.slotDesktop(this, slot()));
        s.setLoadWithOverviewMode(Store.slotDesktop(this, slot()));
        s.setSupportMultipleWindows(true);
        s.setJavaScriptCanOpenWindowsAutomatically(true);
        s.setMediaPlaybackRequiresUserGesture(false);
        CookieManager.getInstance().setAcceptCookie(true);
        // v1.1.0 isolasi: cookie pihak ketiga hanya selama alur login /
        // slot belum tertaut (Features.thirdPartyCookiesWanted); sesudah
        // tertaut dimatikan. syncThirdPartyCookies memperbarui tiap
        // navigasi, termasuk menghidupkan lagi saat sesi kedaluwarsa.
        CookieManager.getInstance().setAcceptThirdPartyCookies(w,
                Features.thirdPartyCookiesWanted(Features.NAV_MUSE,
                        Store.slotUsed(this, slot()), authFlowActive));
        // v1.1.2: tanpa LAYER_TYPE_HARDWARE (kilat hitam saat surface
        // dibuat ulang sesudah kembali); latar = warna tema.
        w.setBackgroundColor(Ui.bg(this));
        if (!isPopup) syncBridges(w, Store.HOME_URL);
        else {
            w.removeJavascriptInterface("RemuseBridge");
            w.removeJavascriptInterface("RemuseBlob");
            w.removeJavascriptInterface("RemuseJob");
        }
        w.setWebViewClient(new WebViewClient() {
            @Override public boolean onRenderProcessGone(WebView v, RenderProcessGoneDetail detail) {
                // Proses renderer mati (biasanya kehabisan memori): tanpa ini
                // aplikasi crash/blank. Catat, beri tahu pengguna, buat ulang.
                boolean crashed = detail != null && detail.didCrash();
                diag("render-process-gone popup=" + isPopup + " crash=" + crashed);
                Store.slotEvent(BaseAccountActivity.this, slot(), "render_gone",
                        Store.t(BaseAccountActivity.this,
                                "proses halaman mati, WebView dibuat ulang",
                                "page process died, WebView recreated"));
                ui.post(() -> recoverWebView(v, isPopup));
                return true;
            }
            @Override public boolean shouldOverrideUrlLoading(WebView v, WebResourceRequest req) {
                Uri uri = req.getUrl();
                String url = uri.toString();
                int nav = classify(uri);
                if (!req.isForMainFrame()) {
                    // Subframe (iframe Clerk/Facebook di halaman login):
                    // host auth menyalakan alur auth + cookie pihak ketiga.
                    if (nav == Features.NAV_AUTH) beginAuthFlow(uri.getHost());
                    return false;
                }
                if (nav == Features.NAV_BLOCKED) return true; // javascript:/data:/file: dsb
                if (nav == Features.NAV_EXTERNAL) {
                    // Unduhan https tetap di WebView agar DownloadListener menangani.
                    if ("https".equalsIgnoreCase(uri.getScheme()) && looksLikeDownload(uri))
                        return false;
                    // v1.9.5: konteks login (belum tertaut / alur auth) —
                    // hop https asing adalah perantara rantai OAuth, tetap
                    // di dalam slot tanpa bridge (logika Musenatix: semua
                    // https di dalam). Melemparnya keluar memutus login.
                    if (Features.navStaysInside(nav,
                            "https".equalsIgnoreCase(uri.getScheme()),
                            Store.slotUsed(BaseAccountActivity.this, slot()),
                            authFlowActive)) {
                        beginAuthFlow(uri.getHost());
                        syncBridges(v, url);
                        return false;
                    }
                    // Tautan eksternal saat browsing biasa: browser eksternal.
                    try { startActivity(new Intent(Intent.ACTION_VIEW, uri)); }
                    catch (Exception ignored) {}
                    return true;
                }
                if (nav == Features.NAV_AUTH) beginAuthFlow(uri.getHost());
                // Bridge dicabut sebelum halaman non-Muse dimuat, dipasang
                // lagi hanya di https muse.ai (syncBridges khusus WebView utama).
                syncBridges(v, url);
                return false;
            }
            @Override public void onPageStarted(WebView v, String url, Bitmap favicon) {
                syncBridges(v, url);
                applyTimezoneOverride(v, url);
                if (url == null || url.equals("about:blank")) return;
                Uri uri = Uri.parse(url);
                int nav = classify(uri);
                // v1.9.5 AKAR BUG redirect berputar: redirect server tidak
                // melewati shouldOverrideUrlLoading, jadi guard lama di sini
                // membunuh hop perantara OAuth (host tak dikenal) lalu
                // memuat ulang HOME/goBack — login tak pernah selesai.
                // Sekarang https TIDAK PERNAH diinterupsi di onPageStarted
                // (logika Musenatix); keputusan keluar hanya di
                // shouldOverrideUrlLoading untuk ketukan pengguna. Bridge
                // tetap dicabut di host non-Muse oleh syncBridges di atas.
                if (nav == Features.NAV_BLOCKED) { v.stopLoading(); return; }
                if (nav == Features.NAV_AUTH
                        || (nav == Features.NAV_EXTERNAL
                            && "https".equalsIgnoreCase(uri.getScheme())
                            && (authFlowActive
                                || !Store.slotUsed(BaseAccountActivity.this, slot()))))
                    beginAuthFlow(hostOf(url));
                else if (nav == Features.NAV_MUSE) syncThirdPartyCookies(url);
                if (isPopup) {
                    if (popupHostLabel != null) popupHostLabel.setText(
                            Store.t(BaseAccountActivity.this, "Login · ", "Sign-in · ")
                                    + hostOf(url));
                } else updateOriginLabel(url);
                onLoadStarted(v, url);
            }
            @Override public void onPageFinished(WebView v, String url) {
                onLoadFinished(v, url);
                if (isPopup) {
                    if (popupHostLabel != null) popupHostLabel.setText(
                            Store.t(BaseAccountActivity.this, "Login · ", "Sign-in · ")
                                    + hostOf(url));
                    // Callback OAuth mendarat di muse.ai dalam popup dan
                    // halaman tidak menutup sendiri: tutup popup, muat ulang
                    // utama agar sesi baru terbaca, lalu probe status.
                    if (isMuseUrl(url) && authFlowActive) {
                        ui.postDelayed(() -> {
                            if (popup == v && isMuseUrl(v.getUrl())) {
                                closePopup(true);
                                if (web != null) web.reload();
                            }
                        }, 3000);
                    }
                    return;
                }
                pageReady = true;
                updateOriginLabel(url);
                applyTimezoneOverride(v, url);
                if (!isMuseUrl(url)) return; // probe/hook hanya di halaman Muse
                v.evaluateJavascript(Js.BLOB_HOOK, null);
                // v1.1.3 Enter = baris baru: suntik ulang tiap navigasi
                // selesai (dokumen baru = listener lama hilang).
                v.evaluateJavascript(Js.enterNewline(Store.enterNewline(BaseAccountActivity.this)), null);
                // v1.1.6 observer kuota pola referensi: injeksi tiap
                // halaman muse.ai selesai dimuat; sync awal 1,4 dtk
                // dijadwalkan di dalam JS. Manual yang menunggu
                // (Baca pemakaian dari Monitor) sync langsung.
                selectorProbed = false;
                if (pendingManualUsageSync) {
                    pendingManualUsageSync = false;
                    syncUsageNow(true);
                } else {
                    v.evaluateJavascript(Js.USAGE_OBSERVER_JS, null);
                }
                probeSelectorHealth();
                if (sharePhase == 1) scheduleShareTick(400);
                ui.postDelayed(() -> { if (web != null && isMuseUrl(web.getUrl())) web.evaluateJavascript(Js.AVATAR_PROBE, null); }, 2500);
                // A14: probe login segera sesudah muat agar used hanya dari bukti login.
                // v1.9.6: probe tertaut tanpa bridge berurutan, karena SPA
                // muse.ai merender chat belakangan tanpa onPageFinished baru.
                for (long delay : new long[]{800, 2500, 6000})
                    ui.postDelayed(BaseAccountActivity.this::probeLinkNow, delay);
                ui.postDelayed(() -> {
                    if (web != null && jobMode.isEmpty() && isMuseUrl(web.getUrl()))
                        web.evaluateJavascript(Js.WATCH_PROBE, null);
                }, 3000);
                // Kembali dari alur auth: probe lebih rapat sampai tertaut.
                if (authFlowActive) probeAfterAuthReturn();
                if (!jobMode.isEmpty() && jobPhase == 0) scheduleJobTick(800);
            }
            @Override public void onReceivedError(WebView v, WebResourceRequest req,
                                                  android.webkit.WebResourceError err) {
                if (!req.isForMainFrame()) return;
                loadView = v;
                loadUrl = req.getUrl().toString();
                loadFinished = true;
                loadGeneration++;
                Store.slotEvent(BaseAccountActivity.this, slot(), "auth_fail",
                        Store.t(BaseAccountActivity.this, "gagal memuat ", "failed to load ")
                                + hostOf(loadUrl));
                showLoadOverlay(
                        Store.t(BaseAccountActivity.this, "Gagal memuat", "Failed to load"),
                        hostOf(loadUrl) + Store.t(BaseAccountActivity.this,
                                " tidak bisa dimuat. Periksa koneksi, lalu coba lagi.",
                                " could not be loaded. Check the connection, then try again."),
                        true);
            }
            @Override public void onReceivedHttpError(WebView v, WebResourceRequest req,
                                                      android.webkit.WebResourceResponse resp) {
                if (!req.isForMainFrame() || resp.getStatusCode() < 400) return;
                // Hanya laporkan untuk host auth/Muse: di sanalah halaman
                // error sering tampil putih kosong tanpa penjelasan.
                int nav = classify(req.getUrl());
                // Host auth sering menjawab 4xx sesaat lalu redirect sendiri;
                // overlay di sana memblokir alur. Catat saja, jangan tampilkan.
                if (nav == Features.NAV_AUTH) {
                    Store.slotEvent(BaseAccountActivity.this, slot(), "auth_fail",
                            hostOf(req.getUrl().toString()) + " HTTP " + resp.getStatusCode());
                    return;
                }
                if (nav != Features.NAV_MUSE) return;
                loadView = v;
                loadUrl = req.getUrl().toString();
                Store.slotEvent(BaseAccountActivity.this, slot(), "auth_fail",
                        hostOf(loadUrl) + " HTTP " + resp.getStatusCode());
                showLoadOverlay(
                        Store.t(BaseAccountActivity.this, "Halaman bermasalah", "Page problem"),
                        hostOf(loadUrl) + Store.t(BaseAccountActivity.this,
                                " menjawab HTTP ", " answered HTTP ")
                                + resp.getStatusCode()
                                + Store.t(BaseAccountActivity.this,
                                        ". Coba lagi, atau batal untuk kembali.",
                                        ". Try again, or cancel to go back."),
                        true);
            }
            @Override public void onReceivedHttpAuthRequest(WebView v, HttpAuthHandler handler, String host, String realm) {
                // Kredensial proxy hanya untuk host proxy yang dikonfigurasi sendiri.
                JSONObject p = Store.proxy(BaseAccountActivity.this, slot());
                String user = p.optString("user", "");
                String proxyHost = p.optString("host", "").trim();
                if (p.optBoolean("enabled", false) && !user.isEmpty()
                        && host != null && host.equalsIgnoreCase(proxyHost))
                    handler.proceed(user, p.optString("pass", ""));
                else {
                    if (p.optBoolean("enabled", false) && user.isEmpty()
                            && host != null && host.equalsIgnoreCase(proxyHost))
                        Store.slotEvent(BaseAccountActivity.this, slot(), "proxy_fail",
                                Store.t(BaseAccountActivity.this,
                                        "proxy meminta kredensial tetapi nama pengguna kosong",
                                        "proxy asked for credentials but the username is empty"));
                    handler.cancel();
                }
            }
        });
        w.setWebChromeClient(new WebChromeClient() {
            @Override public boolean onShowFileChooser(WebView v, ValueCallback<Uri[]> cb, FileChooserParams params) {
                if (fileCallback != null) fileCallback.onReceiveValue(null);
                fileCallback = cb;
                Intent pick = new Intent(Intent.ACTION_GET_CONTENT);
                pick.addCategory(Intent.CATEGORY_OPENABLE);
                pick.setType("*/*");
                String[] types = params.getAcceptTypes();
                if (types != null && types.length > 0 && types[0] != null && !types[0].isEmpty())
                    pick.putExtra(Intent.EXTRA_MIME_TYPES, types);
                try { startActivityForResult(Intent.createChooser(pick, Store.t(BaseAccountActivity.this, "Pilih berkas", "Choose file")), 41); }
                catch (Exception e) { fileCallback = null; cb.onReceiveValue(null); }
                return true;
            }
            @Override public void onProgressChanged(WebView v, int progress) {
                if (v == loadView && loadProgress != null)
                    loadProgress.setProgress(progress);
            }
            @Override public void onPermissionRequest(PermissionRequest req) {
                // Kamera/mikrofon hanya untuk origin https muse.ai;
                // host auth (Facebook/Google/Apple) selalu ditolak.
                Uri origin = req.getOrigin();
                if (origin == null || !Features.bridgeAllowed(
                        origin.getScheme(), origin.getHost())) { req.deny(); return; }
                pendingPerm = req;
                ArrayList<String> need = new ArrayList<>();
                for (String r : req.getResources()) {
                    if (PermissionRequest.RESOURCE_VIDEO_CAPTURE.equals(r)
                            && checkSelfPermission(Manifest.permission.CAMERA) != PackageManager.PERMISSION_GRANTED)
                        need.add(Manifest.permission.CAMERA);
                    if (PermissionRequest.RESOURCE_AUDIO_CAPTURE.equals(r)
                            && checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED)
                        need.add(Manifest.permission.RECORD_AUDIO);
                }
                if (need.isEmpty()) req.grant(grantedResources(req));
                else requestPermissions(need.toArray(new String[0]), 42);
            }
            @Override public boolean onCreateWindow(WebView v, boolean dialog, boolean userGesture, android.os.Message resultMsg) {
                // v1.9.5: popup dari popup / popup kedua ditolak (Musenatix
                // sama); dulu popup lama dihancurkan di tengah alur OAuth.
                if (isPopup || popup != null) return false;
                // Popup OAuth (Clerk/Facebook/Google) ditampilkan sungguhan
                // sebagai lapisan di atas WebView utama, berbagi cookie slot
                // yang sama, tanpa bridge. Dulu popup tak pernah ditempel ke
                // jendela sehingga login macet tak terlihat.
                WebView popupView = new WebView(BaseAccountActivity.this);
                configureWebView(popupView, true);
                openPopup(popupView);
                WebView.WebViewTransport transport = (WebView.WebViewTransport) resultMsg.obj;
                transport.setWebView(popupView);
                resultMsg.sendToTarget();
                return true;
            }
            @Override public void onCloseWindow(WebView v) {
                if (v == popup) closePopup(true);
            }
        });
        w.setDownloadListener((url, ua, disposition, mime, len) -> startDownload(url, disposition, mime));
    }

    /** Hanya resource kamera/mikrofon yang dikabulkan, bukan apa pun yang diminta halaman. */
    private static String[] grantedResources(PermissionRequest req) {
        ArrayList<String> out = new ArrayList<>();
        for (String r : req.getResources())
            if (PermissionRequest.RESOURCE_VIDEO_CAPTURE.equals(r)
                    || PermissionRequest.RESOURCE_AUDIO_CAPTURE.equals(r)) out.add(r);
        return out.toArray(new String[0]);
    }

    @Override public void onRequestPermissionsResult(int code, String[] perms, int[] grants) {
        super.onRequestPermissionsResult(code, perms, grants);
        if (code == 42 && pendingPerm != null) {
            boolean ok = grants.length > 0;
            for (int g : grants) if (g != PackageManager.PERMISSION_GRANTED) ok = false;
            String oh = pendingPerm.getOrigin() != null ? pendingPerm.getOrigin().getHost() : null;
            if (ok && isMuseHost(oh)) pendingPerm.grant(grantedResources(pendingPerm));
            else pendingPerm.deny();
            pendingPerm = null;
        }
    }

    @Override protected void onActivityResult(int code, int result, Intent data) {
        super.onActivityResult(code, result, data);
        if (code == 41 && fileCallback != null) {
            Uri[] uris = null;
            if (result == RESULT_OK && data != null && data.getData() != null) uris = new Uri[]{data.getData()};
            fileCallback.onReceiveValue(uris);
            fileCallback = null;
        }
    }

    // ---------- hangat / tutup / reset ----------
    private volatile boolean resumedUi = false;
    private void scheduleHeartbeat() {
        if (heartbeatTick != null) return;
        heartbeatTick = new Runnable() {
            @Override public void run() {
                Store.touchWarm(BaseAccountActivity.this, slot());
                // v1.1.2 RAM otomatis: tab latar idle melewati ambang
                // ditutup sendiri (cookie tetap); peringatan dicatat
                // untuk ditampilkan MainActivity saat dibuka lagi.
                if (!resumedUi && jobMode.isEmpty()
                        && Features.idleExpired(Store.activeAt(BaseAccountActivity.this, slot()),
                                System.currentTimeMillis(), Store.idleMinutes(BaseAccountActivity.this))) {
                    Store.addRamCloseNotice(BaseAccountActivity.this,
                            Store.displayName(BaseAccountActivity.this, slot()));
                    closeWarm();
                    return;
                }
                ui.postDelayed(this, 40_000);
            }
        };
        ui.postDelayed(heartbeatTick, 40_000);
    }
    private void enforceWarmCap() {
        // v1.1.2: penutupan karena batas RAM dicatat sebagai
        // peringatan untuk MainActivity (nama tab + cookie aman).
        java.util.List<String> closed = Store.closeExcessWarmTabs(this, slot());
        if (!closed.isEmpty())
            Store.addRamCloseNotice(this, String.join(", ", closed));
    }
    /** v1.1.2 RAM otomatis: sistem memberi sinyal memori berat ->
     *  tutup tab hangat latar tertua sampai batas adaptif; slot yang
     *  sedang dibuka ini dan slot ber-job tidak ditutup. Peringatan
     *  dicatat untuk MainActivity. */
    @Override public void onTrimMemory(int level) {
        super.onTrimMemory(level);
        if (level < android.content.ComponentCallbacks2.TRIM_MEMORY_RUNNING_LOW) return;
        // Slot ini (keepSlot) dan slot ber-job dilindungi di Store.
        java.util.List<String> closed = Store.closeExcessWarmTabs(this, slot());
        if (!closed.isEmpty())
            Store.addRamCloseNotice(this, String.join(", ", closed));
    }
    private void stopLoops() {
        if (heartbeatTick != null) ui.removeCallbacks(heartbeatTick);
        if (watchTick != null) ui.removeCallbacks(watchTick);
        if (linkTick != null) ui.removeCallbacks(linkTick);
        heartbeatTick = null;
        watchTick = null;
        linkTick = null;
    }
    private void closeWarm() {
        stopProxyBridge(); // slot ditutup: bridge lokal ikut mati
        stopLoops();
        SlotKeepAliveBase.stopFor(this, slot());
        Store.clearWarm(this, slot());
        finishAndRemoveTask();
    }
    private void resetSlot() {
        // A4: tandai persisten DULU; bila proses mati di tengah, reset
        // dilanjutkan paling awal pada buka berikutnya sebelum job apa pun.
        Store.slotEvent(this, slot(), "reset",
                Store.t(this, "akun direset; cookie dan data akun dihapus",
                        "account reset; account cookies and data cleared"));
        Store.setPendingReset(this, slot(), true);
        Store.setSlotUsed(this, slot(), false);
        deleteSlotFiles(slot());
        resetGate = true;
        authFlowActive = false;
        lastAuthHost = "";
        closePopupViewsOnly();
        hideLoadOverlay();
        clearSlotData(() -> {
            Store.setPendingReset(this, slot(), false);
            Store.setSlotUsed(this, slot(), false); // A14
            resetGate = false;
            refreshBarIdentity();
            syncThirdPartyCookies(Store.HOME_URL); // belum tertaut: alur login baru
            web.loadUrl(Store.HOME_URL);
            toast(Store.t(this, "Akun direset", "Account reset"));
        });
    }

    // ---------- probe berkala: notifikasi + status kerja ----------
    private void scheduleWatch() {
        if (watchTick != null) return;
        watchTick = new Runnable() {
            @Override public void run() {
                if (web != null && pageReady && jobMode.isEmpty() && isMuseUrl(web.getUrl())) web.evaluateJavascript(Js.WATCH_PROBE, null);
                ui.postDelayed(this, 60_000);
            }
        };
        ui.postDelayed(watchTick, 20_000);
    }

    public class Bridge {
        @JavascriptInterface public void onAvatar(String json) {
            if (!bridgeOriginOk()) return;
            try {
                JSONObject o = new JSONObject(json);
                String url = o.optString("avatar", "");
                int score = o.optInt("score", 0);
                if (url.isEmpty() || score < 4) return;
                // Nama profil dari alt/aria-label avatar: hanya mengisi nama
                // bawaan "Akun N", tidak menimpa nama pilihan pengguna.
                String profName = Features.cleanProfileName(o.optString("name", ""));
                if (!profName.isEmpty()) {
                    String cur = Store.slotName(BaseAccountActivity.this, slot());
                    String defId = "Akun " + slot();
                    String defEn = "Account " + slot();
                    if (cur.equals(defId) || cur.equals(defEn)) {
                        Store.setSlotName(BaseAccountActivity.this, slot(), profName);
                        refreshBarIdentity();
                    }
                }
                if (Store.customAvatarFile(BaseAccountActivity.this, slot()).exists()) return;
                if (!url.startsWith("https://")) return;
                new Thread(() -> {
                    try {
                        HttpURLConnection conn = (HttpURLConnection) new URL(url).openConnection();
                        conn.setConnectTimeout(15_000);
                        conn.setReadTimeout(15_000);
                        conn.setRequestProperty("User-Agent", ua());
                        String cookie = CookieManager.getInstance().getCookie(url);
                        if (cookie != null) conn.setRequestProperty("Cookie", cookie);
                        if (conn.getContentLengthLong() > AVATAR_MAX) return;
                        byte[] data;
                        try (InputStream in = conn.getInputStream()) {
                            ByteArrayOutputStream bos = new ByteArrayOutputStream();
                            byte[] buf = new byte[16384]; int n; long total = 0;
                            while ((n = in.read(buf)) > 0) {
                                total += n;
                                if (total > AVATAR_MAX) return;
                                bos.write(buf, 0, n);
                            }
                            data = bos.toByteArray();
                        }
                        android.graphics.BitmapFactory.Options bounds =
                                new android.graphics.BitmapFactory.Options();
                        bounds.inJustDecodeBounds = true;
                        android.graphics.BitmapFactory.decodeByteArray(data, 0, data.length, bounds);
                        android.graphics.BitmapFactory.Options opts =
                                new android.graphics.BitmapFactory.Options();
                        opts.inSampleSize = Ui.sampleSize(bounds.outWidth, bounds.outHeight, 320, 320);
                        Bitmap bmp = android.graphics.BitmapFactory.decodeByteArray(data, 0, data.length, opts);
                        if (bmp == null) return;
                        Bitmap sq = Bitmap.createScaledBitmap(bmp, 160, 160, true);
                        try (FileOutputStream out = new FileOutputStream(Store.avatarFile(BaseAccountActivity.this, slot()))) {
                            sq.compress(Bitmap.CompressFormat.PNG, 100, out);
                        }
                    } catch (Exception ignored) {}
                }).start();
            } catch (Exception ignored) {}
        }

        @JavascriptInterface public void onWatch(String json) {
            if (!bridgeOriginOk()) return;
            try {
                JSONObject o = new JSONObject(json);
                // v1.9.6: belum cukup bukti (SPA memuat/landing tamu) —
                // jangan tandai tertaut maupun kedaluwarsa.
                if (o.optBoolean("unknown", false)) return;
                if (!o.optBoolean("login", false)) {
                    // Sesi kedaluwarsa: tandai agar Monitor/kartu membedakannya dari diam.
                    // Slot yang belum pernah tertaut bukan kedaluwarsa.
                    if (!Store.slotUsed(BaseAccountActivity.this, slot())) return;
                    JSONObject w = Store.work(BaseAccountActivity.this, slot());
                    boolean wasExpired = w.optBoolean("expired", false);
                    w.put("expired", true);
                    w.put("working", false);
                    w.put("checkedAt", System.currentTimeMillis());
                    Store.putJson(BaseAccountActivity.this, "work_" + slot() + ".json", w);
                    if (!wasExpired) Store.slotEvent(BaseAccountActivity.this, slot(),
                            "expired",
                            Store.t(BaseAccountActivity.this,
                                    "sesi kedaluwarsa terdeteksi (halaman login)",
                                    "expired session detected (login page)"));
                    return;
                }
                boolean wasLinked = Store.slotUsed(BaseAccountActivity.this, slot());
                boolean wasExpired = Store.work(BaseAccountActivity.this, slot())
                        .optBoolean("expired", false);
                Store.setSlotUsed(BaseAccountActivity.this, slot(), true); // A14: probe login terbukti
                if (!wasLinked || wasExpired) Store.slotEvent(BaseAccountActivity.this,
                        slot(), "login",
                        Store.t(BaseAccountActivity.this,
                                "login terdeteksi di halaman akun",
                                "sign-in detected on the account page")
                                + (lastAuthHost.isEmpty() ? ""
                                        : Store.t(BaseAccountActivity.this,
                                                " lewat ", " via ") + lastAuthHost));
                // Cookie pihak ketiga mati lagi sesudah tertaut terbukti.
                ui.post(() -> {
                    if (authFlowActive) endAuthFlow(true);
                    else syncThirdPartyCookies(web == null ? null : web.getUrl());
                });
                if (!wasLinked || wasExpired) {
                    refreshBarIdentity();
                    ui.postDelayed(BaseAccountActivity.this::refreshBarIdentity, 3000); // avatar menyusul
                }
                String sig = o.optString("sig", "");
                boolean working = o.optBoolean("working", false);
                JSONObject prev = Store.work(BaseAccountActivity.this, slot());
                String prevSig = prev.optString("sig", "");
                long now = System.currentTimeMillis();
                JSONObject w = new JSONObject();
                w.put("sig", sig);
                w.put("working", working);
                w.put("conv", o.optString("conv", ""));
                w.put("expired", false);
                w.put("checkedAt", now);
                w.put("changedAt", sig.equals(prevSig) ? prev.optLong("changedAt", now) : now);
                Store.putJson(BaseAccountActivity.this, "work_" + slot() + ".json", w);
                boolean notifyOn = "1".equals(Store.setting(BaseAccountActivity.this, "acc_notify", "0"));
                if (notifyOn && !prevSig.isEmpty() && !sig.equals(prevSig) && !working) postNewMessageNotification(o.optString("conv", ""));
            } catch (Exception ignored) {}
        }

        /** v1.1.6 hasil observer kuota (pola onUsageParsed referensi). */
        @JavascriptInterface public void onUsageParsed(String json,
                boolean manual, String source) {
            if (!bridgeOriginOk()) return;
            try {
                JSONObject o = new JSONObject(json);
                ui.post(() -> saveUsageParsed(o, manual, source));
            } catch (Exception ignored) {}
        }

        /** v1.1.6 kegagalan sync kuota dengan alasan persis. */
        @JavascriptInterface public void onUsageSyncFailed(String reason,
                boolean manual) {
            if (!bridgeOriginOk()) return;
            ui.post(() -> saveUsageFailure(reason, manual));
        }

        /** v1.1.9 ping awal sync: JS hidup dan bridge terlihat.
         *  Tanpa pemeriksaan origin (ping tak membawa data; observer
         *  hanya terpasang di hostname muse.ai) agar kegagalan
         *  origin tidak menyamar jadi JS mati. Java menahan pause
         *  WebView + memasang watchdog untuk sync otomatis JS yang
         *  sebelumnya tak terlihat Java sama sekali. */
        @JavascriptInterface public void onUsageSyncPing(String kind) {
            ui.post(() -> {
                usageSyncPingAt = System.currentTimeMillis();
                usageSyncInFlight = true;
                usageSyncManual = "manual".equals(kind) || usageSyncManual;
                keepWebAliveForJob();
                writeUsageSyncState("syncing", usageSyncManual, "ping");
                armUsageWatchdog();
            });
        }
    }

    private void postNewMessageNotification(String conv) {
        NotificationManager nm = (NotificationManager) getSystemService(NOTIFICATION_SERVICE);
        if (nm == null) return;
        if (Build.VERSION.SDK_INT >= 26)
            nm.createNotificationChannel(new NotificationChannel("acc", Store.t(this, "Pesan akun", "Account messages"), NotificationManager.IMPORTANCE_DEFAULT));
        Intent open = new Intent(this, Store.accClass(slot()));
        open.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
        PendingIntent pi = PendingIntent.getActivity(this, slot(), open,
                PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE);
        android.app.Notification n = new android.app.Notification.Builder(this, "acc")
                .setSmallIcon(android.R.drawable.ic_dialog_email)
                .setContentTitle(Store.displayName(this, slot()))
                .setContentText(conv.isEmpty() || Store.privacyMode(this)
                        ? Store.t(this, "Ada pesan baru di akun ini", "New message in this account") : conv)
                .setContentIntent(pi).setAutoCancel(true).build();
        try { nm.notify(1000 + slot(), n); } catch (Exception ignored) {}
    }

    // ---------- unduhan ----------
    private void startDownload(String url, String disposition, String mime) {
        String filename = guessFilename(url, disposition, mime);
        String safeMime = sanitizeMime(mime);
        if (url.startsWith("blob:")) {
            String id = "b" + System.currentTimeMillis() + "-" + (int) (Math.random() * 100000);
            web.evaluateJavascript(Js.blobDownload(id, url, filename), null);
            toast(Store.t(this, "Mengunduh ", "Downloading ") + filename);
        } else if (url.startsWith("data:")) {
            // A19: cek panjang SEBELUM decode utuh (anti-OOM).
            int comma = url.indexOf(',');
            if (comma < 0) { logDownloadFail(filename, "data: " + Store.t(this, "format tidak valid", "invalid format")); return; }
            String meta = url.substring(0, comma);
            long payloadLen = url.length() - comma - 1L;
            long estBytes = meta.contains(";base64") ? payloadLen * 3 / 4 : payloadLen;
            if (estBytes > BLOB_MAX) {
                logDownloadFail(filename, Store.t(this, "berkas terlalu besar (batas 500 MB)", "file too large (500 MB limit)"));
                return;
            }
            new Thread(() -> {
                try {
                    byte[] bytes = meta.contains(";base64")
                            ? Base64.decode(url.substring(comma + 1), Base64.DEFAULT)
                            : Uri.decode(url.substring(comma + 1)).getBytes(java.nio.charset.StandardCharsets.UTF_8);
                    if (bytes.length > BLOB_MAX) { logDownloadFail(filename, Store.t(this, "berkas terlalu besar (batas 500 MB)", "file too large (500 MB limit)")); return; }
                    saveToDownloads(bytes, filename, safeMime);
                } catch (Exception e) { logDownloadFail(filename, "data: " + e.getMessage()); }
            }).start();
        } else if (url.startsWith("https://")) {
            new Thread(() -> httpDownload(url, filename, safeMime)).start();
            toast(Store.t(this, "Mengunduh ", "Downloading ") + filename);
        } else if (url.startsWith("http://")) {
            // A19: unduhan http polos ditolak (downgrade), bukan diikuti diam-diam.
            logDownloadFail(filename, Store.t(this, "unduhan http tidak aman ditolak", "insecure http download refused"));
        } else {
            logDownloadFail(filename, Store.t(this, "skema URL tidak didukung", "unsupported URL scheme"));
        }
    }

    /** MIME hanya pola type/subtype bersih; selain itu null (MediaStore menebak). */
    static String sanitizeMime(String mime) {
        if (mime == null) return null;
        String m = mime.split(";")[0].trim().toLowerCase(Locale.US);
        return m.matches("[a-z0-9][a-z0-9.+-]{0,40}/[a-z0-9][a-z0-9.+-]{0,60}") ? m : null;
    }
    /** Ekstensi hanya [a-z0-9]{1,10}; sisanya dibuang jadi bin. */
    static String sanitizeExt(String ext) {
        if (ext == null) return "bin";
        String e = ext.trim().toLowerCase(Locale.US).replaceAll("[^a-z0-9]", "");
        if (e.isEmpty() || e.length() > 10) return "bin";
        if (e.equals("jpeg")) return "jpg";
        return e;
    }
    /** Nama berkas aman: tanpa path/kontrol, ekstensi tersanitasi, maks 120 char. */
    static String sanitizeFilename(String name) {
        String n = name == null ? "" : name.replaceAll("[\\\\/:*?\"<>|\\p{Cntrl}]", "_").trim();
        while (n.startsWith(".")) n = n.substring(1);
        if (n.isEmpty()) n = "unduhan";
        int dot = n.lastIndexOf('.');
        if (dot > 0 && dot < n.length() - 1)
            n = n.substring(0, dot) + "." + sanitizeExt(n.substring(dot + 1));
        if (n.length() > 120) {
            int d = n.lastIndexOf('.');
            String ext = d > 0 ? n.substring(d) : "";
            n = n.substring(0, Math.max(1, 120 - ext.length())) + ext;
        }
        return n;
    }
    /** Host literal privat/loopback/link-local/.local ditolak (SSRF unduhan). */
    static boolean isPrivateHost(String host) {
        if (host == null || host.isEmpty()) return true;
        String h = host.toLowerCase(Locale.US);
        if (h.equals("localhost") || h.endsWith(".local") || h.endsWith(".internal")) return true;
        try {
            java.net.InetAddress[] addrs = java.net.InetAddress.getAllByName(h);
            if (addrs.length == 0) return true;
            for (java.net.InetAddress a : addrs)
                if (a.isLoopbackAddress() || a.isSiteLocalAddress()
                        || a.isLinkLocalAddress() || a.isAnyLocalAddress()
                        || a.isMulticastAddress()) return true;
            return false;
        } catch (Exception e) { return true; }
    }

    private String guessFilename(String url, String disposition, String mime) {
        if (disposition != null) {
            java.util.regex.Matcher m = java.util.regex.Pattern.compile("filename\\*?=(?:UTF-8'')?\"?([^\";]+)\"?").matcher(disposition);
            if (m.find()) return sanitizeFilename(Uri.decode(m.group(1)));
        }
        try {
            String path = Uri.parse(url).getLastPathSegment();
            if (path != null && path.contains(".")) return sanitizeFilename(path);
        } catch (Exception ignored) {}
        String ext = "bin";
        String sm = sanitizeMime(mime);
        if (sm != null) ext = sanitizeExt(sm.substring(sm.indexOf('/') + 1));
        return "remuse-" + System.currentTimeMillis() + "." + ext;
    }

    private void httpDownload(String url, String filename, String mime) {
        String current = url;
        for (int hop = 0; hop <= 10; hop++) {
            try {
                // A19: tiap hop wajib https + host publik (anti downgrade/SSRF LAN).
                Uri cu = Uri.parse(current);
                if (!"https".equalsIgnoreCase(cu.getScheme())) {
                    logDownloadFail(filename, Store.t(this, "redirect ke http ditolak", "redirect to http refused"));
                    return;
                }
                if (isPrivateHost(cu.getHost())) {
                    logDownloadFail(filename, Store.t(this, "host unduhan tidak diizinkan", "download host not allowed"));
                    return;
                }
                HttpURLConnection conn = (HttpURLConnection) new URL(current).openConnection();
                conn.setInstanceFollowRedirects(false);
                conn.setConnectTimeout(15_000);
                conn.setReadTimeout(30_000);
                conn.setRequestProperty("User-Agent", ua());
                String cookie = CookieManager.getInstance().getCookie(current);
                if (cookie != null) conn.setRequestProperty("Cookie", cookie);
                int code = conn.getResponseCode();
                if (code >= 300 && code < 400) {
                    String loc = conn.getHeaderField("Location");
                    conn.disconnect();
                    if (loc == null) { logDownloadFail(filename, Store.t(this, "pengalihan tanpa tujuan", "redirect without a destination")); return; }
                    current = new URL(new URL(current), loc).toString();
                    continue;
                }
                if (code != 200) { conn.disconnect(); logDownloadFail(filename, "HTTP " + code); return; }
                if (conn.getContentLengthLong() > BLOB_MAX) {
                    conn.disconnect();
                    logDownloadFail(filename, Store.t(this, "berkas terlalu besar (batas 500 MB)", "file too large (500 MB limit)"));
                    return;
                }
                // Streaming langsung ke MediaStore per chunk — tidak ditampung di RAM.
                try (InputStream in = conn.getInputStream()) {
                    streamToDownloads(in, filename, mime);
                }
                return;
            } catch (java.net.SocketTimeoutException e) {
                logDownloadFail(filename, Store.t(this, "koneksi kehabisan waktu", "connection timed out"));
                return;
            } catch (Exception e) { logDownloadFail(filename, String.valueOf(e.getMessage())); return; }
        }
        logDownloadFail(filename, Store.t(this, "terlalu banyak redirect", "too many redirects"));
    }

    /** Buat entri Downloads (pending di Android 10+), null bila gagal. */
    private Uri createDownloadEntry(String filename, String mime) {
        ContentValues cv = new ContentValues();
        cv.put(MediaStore.Downloads.DISPLAY_NAME, filename);
        if (mime != null) cv.put(MediaStore.Downloads.MIME_TYPE, mime);
        cv.put(MediaStore.Downloads.RELATIVE_PATH, Environment.DIRECTORY_DOWNLOADS);
        if (Build.VERSION.SDK_INT >= 29) cv.put(MediaStore.Downloads.IS_PENDING, 1);
        return getContentResolver().insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, cv);
    }
    private void finishDownloadEntry(Uri uri, String filename, long size) {
        if (Build.VERSION.SDK_INT >= 29) {
            ContentValues cv = new ContentValues();
            cv.put(MediaStore.Downloads.IS_PENDING, 0);
            try { getContentResolver().update(uri, cv, null, null); } catch (Exception ignored) {}
        }
        String stamp = Features.formatStamp(System.currentTimeMillis(), Store.en(this));
        Store.logDownload(this, stamp + " · " + Store.t(this, "Berhasil", "Succeeded") + " · slot:" + slot() + " · " + filename + " (" + size + " B)");
        toast(Store.t(this, "Tersimpan di Unduhan: ", "Saved to Downloads: ") + filename);
    }
    private void discardDownloadEntry(Uri uri) {
        if (uri != null) try { getContentResolver().delete(uri, null, null); } catch (Exception ignored) {}
    }

    /** Salin stream ke Downloads dengan batas BLOB_MAX; entri gagal dihapus, tidak menyisakan berkas separuh. */
    private void streamToDownloads(InputStream in, String filename, String mime) {
        Uri uri = null;
        try {
            uri = createDownloadEntry(filename, mime);
            if (uri == null) { logDownloadFail(filename, Store.t(this, "penyimpanan Unduhan tidak tersedia", "Downloads storage unavailable")); return; }
            long total = 0;
            try (OutputStream out = getContentResolver().openOutputStream(uri)) {
                if (out == null) { discardDownloadEntry(uri); logDownloadFail(filename, Store.t(this, "berkas tujuan tidak bisa dibuka", "destination file could not be opened")); return; }
                byte[] buf = new byte[65536]; int n;
                while ((n = in.read(buf)) > 0) {
                    total += n;
                    if (total > BLOB_MAX) {
                        discardDownloadEntry(uri);
                        logDownloadFail(filename, Store.t(this, "berkas terlalu besar (batas 500 MB)", "file too large (500 MB limit)"));
                        return;
                    }
                    out.write(buf, 0, n);
                }
            }
            finishDownloadEntry(uri, filename, total);
        } catch (Exception e) {
            discardDownloadEntry(uri);
            logDownloadFail(filename, String.valueOf(e.getMessage()));
        }
    }

    private void saveToDownloads(byte[] bytes, String filename, String mime) {
        streamToDownloads(new java.io.ByteArrayInputStream(bytes), filename, mime);
    }
    private void logDownloadFail(String filename, String reason) {
        String stamp = Features.formatStamp(System.currentTimeMillis(), Store.en(this));
        Store.logDownload(this, stamp + " · " + Store.t(this, "Gagal", "Failed") + " · slot:" + slot() + " · " + filename + " · " + reason);
        toast(Store.t(this, "Unduhan gagal: ", "Download failed: ") + reason);
    }

    public class BlobBridge {
        // A19: state per id unduhan (unduhan bersamaan tidak saling menimpa),
        // finish/error wajib id dikenal + origin Muse.
        private final class BlobState {
            final String filename;
            final FileOutputStream out;
            long received = 0;
            BlobState(String filename, FileOutputStream out) {
                this.filename = filename; this.out = out;
            }
        }
        private final Map<String, BlobState> blobs = new ConcurrentHashMap<>();

        private File partFile(String id) throws Exception {
            File f = new File(getCacheDir(), "blob_" + sanitizeBlobId(id) + ".part");
            if (!getCacheDir().getCanonicalFile().equals(f.getCanonicalFile().getParentFile()))
                throw new SecurityException("path di luar cache");
            return f;
        }

        @JavascriptInterface public boolean onBegin(String id, long total, String name) {
            if (!bridgeOriginOk()) return false;
            String key = sanitizeBlobId(id);
            try {
                if (total < 0 || total > BLOB_MAX) {
                    logDownloadFail(sanitizeFilename(name), Store.t(BaseAccountActivity.this, "berkas terlalu besar (batas 500 MB)", "file too large (500 MB limit)"));
                    return false;
                }
                BlobState prev = blobs.remove(key);
                if (prev != null) { try { prev.out.close(); } catch (Exception ignored) {} deletePart(key); }
                blobs.put(key, new BlobState(sanitizeFilename(name),
                        new FileOutputStream(partFile(key))));
                return true;
            } catch (Exception e) { return false; }
        }
        @JavascriptInterface public boolean onChunk(String id, String base64) {
            if (!bridgeOriginOk() || base64 == null) return false;
            BlobState st = blobs.get(sanitizeBlobId(id));
            if (st == null) return false;
            // Cek panjang terenkode sebelum decode potongan.
            if (base64.length() * 3L / 4 > BLOB_MAX) { failBlob(id, "melebihi batas"); return false; }
            try {
                byte[] b = Base64.decode(base64, Base64.DEFAULT);
                synchronized (st) {
                    st.received += b.length;
                    if (st.received > BLOB_MAX) { failBlob(id, "melebihi batas"); return false; }
                    st.out.write(b);
                }
                return true;
            } catch (Exception e) { return false; }
        }
        @JavascriptInterface public void onFinish(String id) {
            if (!bridgeOriginOk()) return;
            BlobState st = blobs.remove(sanitizeBlobId(id));
            if (st == null) return; // id tak dikenal: abaikan
            try { st.out.close(); } catch (Exception ignored) {}
            String name = st.filename;
            new Thread(() -> {
                File part = null;
                try {
                    part = partFile(id);
                    try (InputStream in = new java.io.FileInputStream(part)) {
                        streamToDownloads(in, name, null);
                    }
                } catch (Exception e) { logDownloadFail(name, String.valueOf(e.getMessage())); }
                finally { if (part != null) part.delete(); }
            }).start();
        }
        @JavascriptInterface public void onError(String id, String message) {
            if (!bridgeOriginOk()) return;
            BlobState st = blobs.remove(sanitizeBlobId(id));
            if (st == null) return;
            try { st.out.close(); } catch (Exception ignored) {}
            deletePart(id);
            logDownloadFail(st.filename, "blob: " + message);
        }
        private void failBlob(String id, String reason) {
            BlobState st = blobs.remove(sanitizeBlobId(id));
            if (st != null) {
                try { st.out.close(); } catch (Exception ignored) {}
                deletePart(id);
                logDownloadFail(st.filename, reason);
            }
        }
        private void deletePart(String id) {
            try { partFile(id).delete(); } catch (Exception ignored) {}
        }
    }

    // ---------- export / import cookie ----------
    private void doExportCookies() {
        CookieManager cm = CookieManager.getInstance();
        JSONObject o = new JSONObject();
        try {
            o.put("slot", slot());
            o.put("name", Store.slotName(this, slot()));
            o.put("url", Store.HOME_URL);
            String cookie = cm.getCookie(Store.HOME_URL);
            o.put("cookie", cookie == null ? "" : cookie);
            String cookieWww = cm.getCookie("https://www.muse.ai");
            o.put("cookie_www", cookieWww == null ? "" : cookieWww);
            o.put("at", System.currentTimeMillis());
            o.put("ok", cookie != null && !cookie.isEmpty());
        } catch (Exception ignored) {}
        Store.putJson(this, "export_" + slot() + ".json", o);
        finishJob(true, "export-ok", "");
    }
    /**
     * Impor cookie bersih v1.1.0: tunggu proxy siap, bersihkan cookie +
     * storage + cache + service worker slot, pasang cookie per domain
     * asalnya, flush, baru muat HOME sekali. Format berkas impor:
     * {cookies:[{domain,path,secure,expiry,name,value}]} atau format lama
     * {cookie, cookie_www}. Hasil dicatat slot event; probe login yang
     * ada memverifikasi sesudah halaman termuat.
     */
    private void doImportCookies() {
        if (importingCookies) return;
        if (!proxyReady || proxyBlocked) { importPending = true; applyProxy(); return; }
        importingCookies = true;
        Store.file(this, "export_" + slot() + ".json").delete(); // ekspor basi tidak ikut
        JSONObject o = Store.json(this, "import_" + slot() + ".json");
        // Kumpulkan baris cookie terstruktur dari format baru / lama.
        java.util.List<String[]> rows = new java.util.ArrayList<>();
        JSONArray arr = o.optJSONArray("cookies");
        if (arr != null) {
            for (int i = 0; i < arr.length(); i++) {
                JSONObject c = arr.optJSONObject(i);
                if (c == null || c.optString("name", "").isEmpty()) continue;
                rows.add(new String[]{c.optString("domain", "muse.ai"),
                        c.optString("path", "/"),
                        c.optBoolean("secure", true) ? "1" : "0",
                        String.valueOf(c.optLong("expiry", 0)),
                        c.optString("name", ""), c.optString("value", ""), "0"});
            }
        }
        if (rows.isEmpty()) {
            rows.addAll(Features.parseCookieHeader(o.optString("cookie", ""), "muse.ai"));
            rows.addAll(Features.parseCookieHeader(o.optString("cookie_www", ""), "www.muse.ai"));
        }
        // Bersihkan sesi lama agar tidak tercampur akun sebelumnya.
        try {
            if (web != null) {
                web.stopLoading();
                web.clearCache(true);
                web.clearHistory();
                web.clearFormData();
                web.evaluateJavascript(
                        "try{navigator.serviceWorker&&navigator.serviceWorker.getRegistrations()"
                        + ".then(function(rs){rs.forEach(function(r){r.unregister();});});"
                        + "window.caches&&caches.keys().then(function(ks){"
                        + "ks.forEach(function(k){caches.delete(k);});});}catch(e){}", null);
            }
            android.webkit.WebStorage.getInstance().deleteAllData();
        } catch (Exception ignored) {}
        CookieManager cm = CookieManager.getInstance();
        cm.setAcceptCookie(true);
        cm.removeAllCookies(done -> {
            int count = 0;
            for (String[] r : rows) {
                String domain = r[0].trim().toLowerCase(Locale.US);
                String bare = domain.startsWith(".") ? domain.substring(1) : domain;
                if (bare.isEmpty() || r[4].isEmpty()) continue;
                StringBuilder cookie = new StringBuilder();
                cookie.append(r[4]).append("=").append(r[5]);
                if (domain.startsWith(".")) cookie.append("; Domain=").append(domain);
                cookie.append("; Path=").append(r[1].isEmpty() ? "/" : r[1]);
                if ("1".equals(r[2])) cookie.append("; Secure");
                long expiry = 0;
                try { expiry = Long.parseLong(r[3]); } catch (Exception ignored) {}
                if (expiry > 0) {
                    java.text.SimpleDateFormat fmt = new java.text.SimpleDateFormat(
                            "EEE, dd MMM yyyy HH:mm:ss 'GMT'", Locale.US);
                    fmt.setTimeZone(java.util.TimeZone.getTimeZone("UTC"));
                    cookie.append("; Expires=").append(fmt.format(
                            new java.util.Date(expiry * 1000L)));
                }
                cm.setCookie("https://" + bare, cookie.toString());
                count++;
            }
            try { cm.flush(); } catch (Exception ignored) {}
            Store.file(this, "import_" + slot() + ".json").delete();
            importingCookies = false;
            homeLoaded = true;
            Store.slotEvent(this, slot(), count > 0 ? "import" : "import_fail",
                    count > 0
                            ? Store.t(this, "cookie impor terpasang (" + count
                                            + "), memverifikasi login",
                                    "imported cookies applied (" + count
                                            + "), verifying sign-in")
                            : Store.t(this, "impor cookie tidak berisi cookie berlaku",
                                    "cookie import contained no valid cookies"));
            if (web != null) web.loadUrl(Store.HOME_URL);
            if (!jobMode.isEmpty()) finishJob(count > 0, "import-" + count, "");
            // Verifikasi login oleh probe yang ada sesudah halaman termuat.
            ui.postDelayed(this::probeLinkNow, 3000);
            ui.postDelayed(this::probeLinkNow, 8000);
        });
    }

    // ---------- mesin job ----------
    /**
     * v1.10.5 overlay tahap mode andal di halaman akun: label tahap +
     * progres n/total, tombol kembali ke asal dan batal aman.
     * Ringkas di bawah (margin 16dp; 320dp: label di atas, dua tombol
     * sebaris di bawahnya, target 48dp, tidak menutup komposer penuh).
     */
    private LinearLayout buildJobOverlay() {
        LinearLayout box = Ui.col(this);
        box.setBackground(Ui.glass(this, Ui.R_CARD));
        box.setPadding(Ui.dp(this, 16), Ui.dp(this, 12),
                Ui.dp(this, 16), Ui.dp(this, 12));
        box.setElevation(Ui.dp(this, 8));
        jobOverlayLabel = Ui.text(this, "", Ui.TYPE_SMALL, true);
        jobOverlayLabel.setMinHeight(Ui.dp(this, 24));
        box.addView(jobOverlayLabel);
        LinearLayout row = Ui.row(this);
        row.setGravity(android.view.Gravity.END);
        jobOverlayCancel = Ui.button(this,
                Store.t(this, "Batalkan", "Cancel"), false);
        jobOverlayCancel.setMinHeight(Ui.dp(this, 48));
        jobOverlayCancel.setOnClickListener(v -> cancelJobFromOverlay());
        row.addView(jobOverlayCancel);
        jobOverlayBack = Ui.button(this,
                Store.t(this, "Kembali ke Talk", "Back to Talk"), true);
        jobOverlayBack.setMinHeight(Ui.dp(this, 48));
        jobOverlayBack.setOnClickListener(v -> {
            diag("overlay kembali-manual job-lanjut");
            jobBackgrounded = true;
            keepWebAliveForJob();
            moveTaskToBack(true);
        });
        row.addView(jobOverlayBack);
        box.addView(row);
        return box;
    }
    private void updateJobOverlay() {
        // v1.1.3: strip pindah akun ikut keadaan job (sembunyi selama
        // job berjalan agar tidak mengganggu; muncul lagi sesudahnya).
        refreshQuickSwitch();
        if (jobOverlay == null) return;
        boolean show = jobReliable && !jobMode.isEmpty();
        if (!show) { jobOverlay.setVisibility(android.view.View.GONE); return; }
        String stage = Features.jobOverlayStage(jobPhase, jobSentVerified, jobClicked);
        jobOverlayLabel.setText(Features.jobOverlayLabel(
                jobIndex, jobTotal, stage, Store.en(this))
                + " · " + Store.displayName(this, slot()));
        if (jobOverlayBack != null) jobOverlayBack.setText("talk".equals(jobOrigin)
                ? Store.t(this, "Kembali ke Talk", "Back to Talk")
                : Store.t(this, "Kembali ke Broadcast", "Back to Broadcast"));
        if (jobOverlayCancel != null) {
            jobOverlayCancel.setEnabled(!jobClicked);
            jobOverlayCancel.setText(jobClicked
                    ? Store.t(this, "Sudah terkirim", "Already sent")
                    : Store.t(this, "Batalkan", "Cancel"));
        }
        if (jobOverlay.getVisibility() != android.view.View.VISIBLE) {
            jobOverlay.setVisibility(android.view.View.VISIBLE);
            if (!Ui.reducedMotion(this)) {
                jobOverlay.setAlpha(0f);
                jobOverlay.setTranslationY(Ui.dp(this, 12));
                jobOverlay.animate().alpha(1f).translationY(0f)
                        .setDuration(180).start();
            }
        }
    }
    /** Batal aman: belum terklik = berhenti + akun sisa dilewati;
     *  sudah terklik tidak pernah dibatalkan/dikirim ulang. */
    private void cancelJobFromOverlay() {
        if (jobMode.isEmpty() || jobClicked) return;
        diag("overlay batal pengguna fase=" + jobPhase);
        try {
            JSONObject o = new JSONObject();
            o.put("at", System.currentTimeMillis());
            Store.putJson(this, "job_cancel_"
                    + jobCancelId.replaceAll("[^A-Za-z0-9_-]", "_") + ".json", o);
        } catch (Exception ignored) {}
        finishJob(false, Store.t(this, "dibatalkan pengguna", "cancelled by user"), "");
    }
    private void writeJobStage(String stage) { writeJobStage(stage, null); }
    private void writeJobStage(String stage, String partial) {
        try {
            JSONObject o = new JSONObject();
            o.put("job", jobId); o.put("slot", slot()); o.put("stage", stage);
            // v1.9.7: teks parsial balasan agar Talk menampilkan
            // "menulis…" berisi, bukan menunggu kosong.
            if (partial != null && !partial.isEmpty())
                o.put("partial", partial.length() > 2000
                        ? partial.substring(0, 2000) : partial);
            o.put("clicked", jobClicked);
            // A11: klik sudah terjadi tapi hasil belum pasti = uncertain;
            // retry wajib konfirmasi pengguna, tidak otomatis.
            o.put("uncertain", jobClicked && !jobSentVerified);
            o.put("at", System.currentTimeMillis());
            Store.putJson(this, "job_stage_" + slot() + ".json", o);
        } catch (Exception ignored) {}
        ui.post(this::updateJobOverlay);
    }
    /** Diagnostik tahap tanpa isi pesan: nama tahap + kode alasan + detik. */
    private void diag(String what) {
        long sec = diagStart > 0 ? (System.currentTimeMillis() - diagStart) / 1000 : 0;
        diagLog.append("+").append(sec).append("s ").append(what).append("\n");
        try { Store.write(this, "diag_" + slot() + ".txt", diagLog.toString()); }
        catch (Exception ignored) {}
    }
    /** WebView slot tetap hidup selama job: tidak di-pause, timer JS
     *  tidak dibekukan, view tetap VISIBLE agar render/polling jalan
     *  sesudah task dikembalikan ke latar. */
    private void keepWebAliveForJob() {
        if (web == null) return;
        try {
            web.setVisibility(android.view.View.VISIBLE);
            web.onResume();
            web.resumeTimers();
        } catch (Exception ignored) {}
    }

    /**
     * v1.10.0: slot dingin yang dibuka khusus job kirim baru kembali
     * ke Talk sesudah halaman siap (komposer terdeteksi, fase >= 1);
     * sebelum itu tetap di depan menyiapkan halaman. Mengembalikan
     * true bila task dikembalikan ke latar.
     */
    private boolean maybeReturnToTalk() {
        if (jobReliable) return false; // andal: tetap di depan sampai selesai
        if (!Features.shouldAutoBackground(hiddenJob, jobBackgrounded,
                !jobMode.isEmpty(),
                Features.coldJobPageReady(jobMode, jobPhase))) return false;
        jobBackgrounded = true;
        keepWebAliveForJob();
        diag("halaman-siap kembali-ke-talk job-di-latar");
        ui.post(() -> moveTaskToBack(true));
        return true;
    }

    private void finishJob(boolean ok, String detail, String reply) {
        diag("selesai ok=" + ok + " fase=" + jobPhase + " detail=" + detail);
        try {
            JSONObject o = new JSONObject();
            o.put("job", jobId); o.put("slot", slot()); o.put("ok", ok);
            o.put("detail", detail); o.put("reply", reply == null ? "" : reply);
            o.put("clicked", jobClicked);
            o.put("uncertain", jobClicked && !ok && !jobSentVerified);
            o.put("at", System.currentTimeMillis());
            Store.putJson(this, "job_result_" + slot() + ".json", o);
        } catch (Exception ignored) {}
        probeLog.append("selesai ok=").append(ok).append(" detail=").append(detail).append("\n");
        Store.write(this, "probe_log_" + slot() + ".txt", probeLog.toString());
        boolean wasReliable = jobReliable;
        boolean moreAccounts = jobIndex + 1 < jobTotal;
        jobMode = "";
        jobToken = "";
        jobReliable = false;
        updateJobOverlay();
        // Kembali ke asal bila halaman dibuka khusus job. Multi-akun
        // andal: akun berikutnya langsung dibawa service ke depan,
        // jadi jangan memantul ke Talk di antara akun.
        if (resumedUi && jobOpenedForJob && !jobBackgrounded
                && (replyRecoveryForeground || hiddenJob || wasReliable)
                && !(wasReliable && moreAccounts)) {
            diag("selesai kembali-ke-" + jobOrigin);
            moveTaskToBack(true);
        }
        hiddenJob = false; jobBackgrounded = false; jobOpenedForJob = false;
        replyRecoveryForeground = false; replyRecoveryStep = 0;
    }

    /** Satu rantai tick saja (A33): panggilan dobel tidak menggandakan kirim. */
    private void scheduleJobTick(long delayMs) {
        if (jobTickPending) return;
        jobTickPending = true;
        String tok = jobToken;
        ui.postDelayed(() -> {
            jobTickPending = false;
            if (tok.equals(jobToken)) jobTick();
        }, delayMs);
    }

    /**
     * v1.9.8: evaluasi skrip job dengan ValueCallback — hasil JSON
     * kembali sebagai nilai skrip, tidak bergantung bridge RemuseJob
     * terlihat JS. Event identik dari bridge+callback didedup di
     * handleJobEvent.
     */
    private void evalJob(String script) {
        if (web == null) return;
        web.evaluateJavascript(script, value -> {
            if (value == null || "null".equals(value)) return;
            try {
                Object v = new org.json.JSONTokener(value).nextValue();
                if (v instanceof String) handleJobEvent((String) v);
            } catch (Exception ignored) {}
        });
    }

    private void jobTick() {
        if (jobMode.isEmpty() || web == null) return;
        if (System.currentTimeMillis() > jobDeadline) {
            // anti-dobel: bila klik kirim sudah terjadi, tandai tidak pasti, jangan ulang
            if (jobPhase == 4 && !replyCandidate.isEmpty()) {
                finishJob(true, "talk".equals(jobMode) ? "talk-ok" : "broadcast-ok",
                        replyCandidate);
                return;
            }
            finishJob(jobSentVerified, jobClicked
                    ? Store.t(this, "waktu habis sesudah kirim, tidak diulang agar tidak dobel", "timed out after sending, not retried to avoid duplicates")
                    : Store.t(this, "waktu habis sebelum kirim", "timed out before sending"), "");
            return;
        }
        // v1.9.8 watchdog fase berbasis WAKTU (bukan hitungan event):
        // fase yang event-nya hilang tidak lagi diam sampai deadline
        // global 240 dtk — gagal jujur per fase, atau naik fase bila
        // klik sudah terjadi (anti-dobel).
        if (jobPhase != jobPhaseSeen) {
            jobPhaseSeen = jobPhase; jobPhaseSince = System.currentTimeMillis();
            diag("fase=" + jobPhase);
        }
        long wd = Features.phaseWatchdogMillis(jobPhase);
        if (wd > 0 && ("talk".equals(jobMode) || "broadcast".equals(jobMode))
                && System.currentTimeMillis() - jobPhaseSince > wd) {
            if (jobPhase == 3 && jobClicked) {
                diag("watchdog verify -> menunggu balasan (klik sudah terjadi)");
                jobPhase = 4; jobAttempts = 0; writeJobStage("menunggu-balasan");
            } else {
                finishJob(false, Store.t(this,
                        "tahap kirim berhenti di fase " + jobPhase + " (lihat Diagnostik)",
                        "sending stalled at phase " + jobPhase + " (see Diagnostics)"), "");
                return;
            }
        }
        switch (jobMode) {
            case "ip":
                web.evaluateJavascript(Js.ipProbe(jobToken), null);
                scheduleJobTick(6000);
                break;
            case "broadcast":
            case "talk":
                if (jobPhase == 0) evalJob(Js.bcDetect(jobToken));
                else if (jobPhase == 5) { /* unggahan berjalan; event attach yang melanjutkan */ }
                else if (jobPhase == 1) {
                    if (("talk".equals(jobMode) || jobWantReply) && baselineReply.isEmpty() && jobAttempts == 0)
                        evalJob(Js.lastReply(jobToken, ""));
                    else if (!jobAttach.isEmpty() && !jobAttachDone) { jobPhase = 5; jobAttempts = 0; sendAttachment(); }
                    else evalJob(Js.bcInsert(jobMessage, jobToken));
                }
                else if (jobPhase == 2) evalJob(Js.bcSend(jobMessage, true, jobClicked, jobToken));
                else if (jobPhase == 3) evalJob(Js.bcVerify(jobMessage, jobClicked, jobToken));
                else if (jobPhase == 4) evalJob(Js.lastReply(jobToken, jobMessage));
                // Interval per fase ala Musenatix (dulu semua 3 dtk:
                // detect->reply minimum 15 dtk walau semua sehat).
                scheduleJobTick(jobPhase == 0 ? 900 : jobPhase == 1 ? 700
                        : jobPhase == 2 ? 1200 : jobPhase == 3 ? 1000 : Features.REPLY_POLL_MS);
                break;
            default:
                finishJob(false, "mode tidak dikenal", "");
        }
    }

    /** Kirim berkas lampiran ke halaman per potongan base64, lalu pasang ke input berkas. */
    private void sendAttachment() {
        File f = Attach.file(this, jobAttach);
        if (f == null) {
            finishJob(false, Store.t(this, "unggahan gambar gagal: berkas lampiran tidak ditemukan",
                    "image upload failed: attachment file not found"), "");
            return;
        }
        writeJobStage("mengunggah-gambar");
        new Thread(() -> {
            try {
                byte[] data;
                try (InputStream in = new java.io.FileInputStream(f)) {
                    ByteArrayOutputStream bos = new ByteArrayOutputStream();
                    byte[] buf = new byte[65536]; int n;
                    while ((n = in.read(buf)) > 0) bos.write(buf, 0, n);
                    data = bos.toByteArray();
                }
                String b64 = Base64.encodeToString(data, Base64.NO_WRAP);
                String tok = jobToken;
                ui.post(() -> web.evaluateJavascript(Js.attachBegin(f.getName(), "image/jpeg", tok), null));
                int chunk = 120_000;
                for (int i = 0; i < b64.length(); i += chunk) {
                    String part = b64.substring(i, Math.min(b64.length(), i + chunk));
                    ui.post(() -> web.evaluateJavascript(Js.attachChunk(part, tok), null));
                    Thread.sleep(60);
                }
                Thread.sleep(300);
                ui.post(() -> evalJob(Js.attachFinish(tok)));
            } catch (Exception e) {
                ui.post(() -> finishJob(false, Store.t(this, "unggahan gambar gagal: ",
                        "image upload failed: ") + e.getMessage(), ""));
            }
        }).start();
    }

    public class JobBridge {
        @JavascriptInterface public void onEvent(String json) {
            if (!bridgeOriginOk()) return;
            ui.post(() -> handleJobEvent(json));
        }
    }

    /**
     * Probe kesehatan selector memakai probe existing Js.bcDetect +
     * Js.bcSend(tanpa klik) dengan token khusus "selector:..." agar
     * hasilnya tidak tertukar event job. Dijalankan sesudah halaman
     * muse.ai selesai dimuat (di halaman pengaturan kolom chat
     * memang tidak ada).
     * Tombol kirim yang nonaktif karena kolom kosong tidak bisa
     * dibedakan probe existing dari tombol hilang tanpa mengklik,
     * jadi sehat = kolom chat terdeteksi dan probe kirim tidak error.
     */
    private void probeSelectorHealth() {
        if (selectorProbed || web == null || !pageReady || !isMuseUrl(web.getUrl())) return;
        String url = web.getUrl() == null ? "" : web.getUrl().toLowerCase(Locale.US);
        // Halaman login/pengaturan: kolom chat memang absen, bukan bukti
        // selector rusak — jangan timpa catatan kesehatan terakhir.
        if (url.contains("login") || url.contains("signin") || url.contains("/auth")
                || url.contains("setting") || url.contains("usage")) return;
        selectorProbed = true;
        String tok = "selector:" + slot() + ":" + System.currentTimeMillis();
        evalJob(Js.bcDetect(tok));
        evalJob(Js.bcSend("", false, false, tok));
    }

    private void handleSelectorEvent(JSONObject o) {
        String step = o.optString("step", "");
        if ("detect".equals(step)) {
            String state = o.optString("state", "");
            if ("login".equals(state)) return; // sesi kedaluwarsa, bukan selector rusak
            boolean ok = "composer".equals(state);
            Jobs.recordSelectorHealth(this, slot(), ok, ok
                    ? Store.t(this, "kolom chat terdeteksi", "chat field detected")
                    : Store.t(this, "kolom chat tidak terdeteksi di halaman ini",
                            "chat field not detected on this page"));
        } else if ("send".equals(step)) {
            // Probe kirim tanpa klik: stillready = tombol kirim ketemu
            // dan aktif, notready = ketemu tapi nonaktif (kolom kosong)
            // — keduanya bukti selector tombol kirim hidup, dicatat
            // sebagai probe "send" ok. Dulu hasil ok ini tidak pernah
            // dicatat, jadi sehat penuh (detect+send) mustahil tercapai
            // dan Monitor selamanya "sehat 0 bermasalah N".
            String reason = o.optString("reason", "");
            if ("stillready".equals(reason) || "notready".equals(reason))
                Jobs.recordSelectorProbe(this, slot(), "send", true,
                        Store.t(this, "tombol kirim terdeteksi",
                                "send button detected"));
            else if ("error".equals(reason))
                Jobs.recordSelectorProbe(this, slot(), "send", false,
                        Store.t(this, "probe tombol kirim gagal",
                                "send-button probe failed"));
            // nocomposer sudah dicatat probe detect.
        }
    }

    /**
     * v1.10.4 eskalasi pemulihan balasan kosong di latar (logika
     * tahap murni di Features.replyRecoveryStep). Anti-dobel mutlak:
     * tidak ada jalur di sini yang mengklik kirim atau memasukkan
     * teks lagi — muat ulang halaman hanya membaca ulang percakapan
     * yang pesannya sudah terkirim terverifikasi. Mengembalikan
     * true bila job diselesaikan (gagal jujur) di sini.
     */
    private boolean maybeEscalateReply(String cleaned, boolean working) {
        long emptyMs = replyPhaseStart > 0
                ? System.currentTimeMillis() - replyPhaseStart : 0;
        int step = Features.replyRecoveryStep(emptyMs,
                cleaned.length() < 2 && replyCandidate.isEmpty(), working);
        if (step <= replyRecoveryStep) return false;
        replyRecoveryStep = step;
        writeJobStage("membangunkan");
        switch (step) {
            case Features.REPLY_RECOVER_WAKE:
                diag("pemulihan=bangunkan-webview kosongMs=" + emptyMs);
                keepWebAliveForJob();
                break;
            case Features.REPLY_RECOVER_RELOAD:
                diag("pemulihan=muat-ulang-halaman kosongMs=" + emptyMs);
                keepWebAliveForJob();
                if (web != null) web.reload();
                break;
            case Features.REPLY_RECOVER_FOREGROUND:
                diag("pemulihan=bawa-ke-depan kosongMs=" + emptyMs);
                replyRecoveryForeground = true;
                keepWebAliveForJob();
                try {
                    Intent front = new Intent(this, getClass());
                    front.addFlags(Intent.FLAG_ACTIVITY_REORDER_TO_FRONT
                            | Intent.FLAG_ACTIVITY_SINGLE_TOP);
                    front.putExtra("from_app", true);
                    front.putExtra("reply_recovery", true);
                    startActivity(front);
                } catch (Exception e) {
                    diag("pemulihan=bawa-ke-depan-gagal " + e.getClass().getSimpleName());
                }
                break;
            case Features.REPLY_RECOVER_GIVE_UP:
                diag("pemulihan=menyerah kosongMs=" + emptyMs);
                finishJob(jobSentVerified,
                        Store.t(this, "terkirim, balasan belum terbaca",
                                "sent, reply not read yet"), "");
                return true;
            default:
                break;
        }
        return false;
    }

    private static String pctText(double pct) {
        String s = String.format(Locale.US, "%.1f", pct);
        return s.endsWith(".0") ? s.substring(0, s.length() - 2) : s;
    }

    // ---------- kuota v1.1.6: observer di halaman hidup ----------
    /** Keadaan sync per slot untuk label Monitor yang segar saja:
     *  usage_sync_<slot>.json {state, at, manual, reason}. */
    private void writeUsageSyncState(String state, boolean manual, String reason) {
        try {
            JSONObject o = new JSONObject();
            o.put("state", state);
            o.put("at", System.currentTimeMillis());
            o.put("manual", manual);
            if (reason != null && !reason.isEmpty()) o.put("reason", reason);
            Store.putJson(this, "usage_sync_" + slot() + ".json", o);
        } catch (Exception ignored) {}
    }

    /**
     * Sync kuota sekarang. v1.2.0 jalur utama NATIVE di proses slot
     * ini (NativeQuota, pola Nexora/multi-akun): tidak bergantung
     * WebView/timer JS yang dibekukan Android di latar (bukti HP
     * v1.1.9 watchdog-ping-ok). JS observer tetap cadangan, hanya
     * bila native gagal DAN halaman akun sedang di depan.
     * Native tidak butuh halaman siap: cookie slot diambil sesaat
     * dari CookieManager, tidak dicatat/diekspor/disimpan.
     */
    private void syncUsageNow(boolean manual) {
        if (usageSyncInFlight) {
            if (manual) pendingManualUsageSync = true;
            return;
        }
        usageSyncInFlight = true;
        usageSyncManual = manual;
        usageSyncPingAt = 0;
        usageSyncEvalValue = "";
        writeUsageSyncState("syncing", manual, "native");
        final int gen = ++usageSyncGen;
        // Cookie sesaat di thread UI; hanya hidup di variabel ini +
        // thread native di bawah, tidak pernah ditulis ke mana pun.
        String cookie = null;
        try {
            CookieManager cm = CookieManager.getInstance();
            cookie = cm.getCookie(Store.HOME_URL);
            // Gabung www.muse.ai seperti ekspor sesi: nama yang belum
            // ada saja, agar header Cookie tidak dobel.
            String www = cm.getCookie("https://www.muse.ai");
            if (www != null && !www.trim().isEmpty()) {
                if (cookie == null || cookie.trim().isEmpty()) cookie = www;
                else {
                    StringBuilder merged = new StringBuilder(cookie);
                    for (String part : www.split(";")) {
                        String kv = part.trim();
                        int eq = kv.indexOf('=');
                        if (eq <= 0) continue;
                        String name = kv.substring(0, eq).trim();
                        if (!cookie.contains(name + "="))
                            merged.append("; ").append(kv);
                    }
                    cookie = merged.toString();
                }
            }
        } catch (Exception ignored) {}
        if (cookie == null || cookie.trim().isEmpty()) {
            saveUsageFailure("no-cookie", manual);
            return;
        }
        // Proxy akun fail-closed: bridge lokal yang sudah jalan
        // dipakai ulang; bridge mati dicoba hidupkan lewat
        // applyProxy; tetap tidak bisa = gagal jujur, TIDAK direct.
        JSONObject p = Store.proxy(this, slot());
        Proxy proxy = Proxy.NO_PROXY;
        String proxyUser = "", proxyPass = "";
        if (p.optBoolean("enabled", false)) {
            String user = p.optString("user", "");
            if (!user.isEmpty()) {
                if (proxyBridge == null || !proxyBridge.isRunning())
                    applyProxy();
                if (proxyBridge != null && proxyBridge.isRunning()) {
                    proxy = new Proxy(Proxy.Type.HTTP, new InetSocketAddress(
                            "127.0.0.1", proxyBridge.localPort()));
                } else {
                    saveUsageFailure("native-proxy-bridge-mati", manual);
                    return;
                }
            } else {
                String host = p.optString("host", "").trim();
                int port = p.optInt("port", 0);
                String type = p.optString("type", "http").trim()
                        .toLowerCase(Locale.US);
                if (host.isEmpty() || port <= 0 || port > 65535
                        || (!"http".equals(type) && !"socks5".equals(type)
                            && !"socks".equals(type))) {
                    saveUsageFailure("native-proxy-invalid", manual);
                    return;
                }
                proxy = new Proxy("http".equals(type)
                        ? Proxy.Type.HTTP : Proxy.Type.SOCKS,
                        new InetSocketAddress(host, port));
            }
            if (proxyBlocked) {
                saveUsageFailure("native-proxy-blocked", manual);
                return;
            }
        }
        final String fCookie = cookie;
        final Proxy fProxy = proxy;
        final String fUser = proxyUser, fPass = proxyPass;
        final String fUa = ua();
        armUsageWatchdog(35_000);
        Thread t = new Thread(() -> {
            NativeQuota.Result r = NativeQuota.fetch(fCookie, fUa, fProxy,
                    fUser, fPass, System.currentTimeMillis() + 26_000);
            ui.post(() -> {
                if (gen != usageSyncGen || !usageSyncInFlight) return;
                if (r.parsed != null) {
                    diag("kuota-native=ok");
                    saveUsageParsed(r.parsed, manual, "data");
                } else if (resumedUi && web != null && pageReady
                        && isMuseUrl(web.getUrl())) {
                    // Cadangan JS observer hanya di halaman depan,
                    // tempat timer JS benar-benar hidup.
                    diag("kuota-native=gagal " + r.reason + " -> js");
                    writeUsageSyncState("syncing", manual,
                            "native:" + r.reason);
                    syncUsageJs(manual, gen);
                } else {
                    saveUsageFailure(r.reason, manual);
                }
            });
        }, "remuse-kuota-native-" + slot());
        t.setDaemon(true);
        t.start();
    }

    /** Cadangan JS observer di halaman depan (jalur v1.1.6-1.1.9). */
    private void syncUsageJs(boolean manual, final int gen) {
        usageSyncPingAt = 0;
        usageSyncEvalValue = "";
        keepWebAliveForJob();
        web.evaluateJavascript(Js.usageSyncNow(manual), value -> {
            if (gen != usageSyncGen) return;
            usageSyncEvalValue = value == null ? "null" : value;
            diag("kuota-eval=" + usageSyncEvalValue);
            writeUsageSyncState("syncing", manual,
                    "eval=" + usageSyncEvalValue);
        });
        // JS mati / bridge tak terlihat ketahuan cepat, bukan 30 dtk.
        ui.postDelayed(() -> {
            if (gen == usageSyncGen && usageSyncInFlight
                    && usageSyncPingAt == 0) {
                saveUsageFailure("js-mati/ping-gagal eval="
                        + (usageSyncEvalValue.isEmpty()
                                ? "tak-ada-callback" : usageSyncEvalValue)
                        + " [step=ping]", manual);
            }
        }, 6_000);
        armUsageWatchdog();
    }

    /** Watchdog 30 dtk, dipasang ulang tiap ping agar sync antre
     *  (manual sesudah otomatis) tidak dibunuh watchdog lama. */
    private void armUsageWatchdog() { armUsageWatchdog(30_000); }

    private void armUsageWatchdog(long delayMs) {
        if (usageWatchdog != null) ui.removeCallbacks(usageWatchdog);
        final int gen = usageSyncGen;
        usageWatchdog = () -> {
            if (gen != usageSyncGen || !usageSyncInFlight) return;
            saveUsageFailure(usageSyncPingAt == 0
                    ? "native-timeout [step=watchdog]"
                    : "timeout@sync-30s;dom [step=watchdog-ping-ok]",
                    usageSyncManual);
        };
        ui.postDelayed(usageWatchdog, delayMs);
    }

    /** Sync selesai: lepas watchdog; pulihkan pause bila di latar
     *  dan tak ada job (kebalikan keepWebAliveForJob di atas). */
    private void finishUsageSync() {
        usageSyncInFlight = false;
        usageSyncManual = false;
        if (usageWatchdog != null) {
            ui.removeCallbacks(usageWatchdog);
            usageWatchdog = null;
        }
        if (!resumedUi && jobMode.isEmpty() && web != null) {
            try { web.onPause(); } catch (Exception ignored) {}
        }
        // Manual yang datang selagi sync berjalan: satu putaran lagi.
        if (pendingManualUsageSync) {
            pendingManualUsageSync = false;
            ui.post(() -> syncUsageNow(true));
        }
    }

    /** Hasil observer kuota (data RSC / pasif / DOM) -> format usage
     *  yang sama seperti sebelumnya agar kartu/Monitor tidak berubah. */
    private void saveUsageParsed(JSONObject o, boolean manual, String source) {
        finishUsageSync();
        try {
            boolean hasWeekly = o.has("weeklyUsedPercent")
                    && !o.isNull("weeklyUsedPercent");
            boolean hasExtra = o.has("additionalUsedPercent")
                    && !o.isNull("additionalUsedPercent");
            if (!hasWeekly && !hasExtra) return;
            JSONObject u = new JSONObject();
            u.put("ok", true);
            u.put("source", "ui".equals(source) ? "ui" : "data");
            u.put("at", System.currentTimeMillis());
            if (hasWeekly) u.put("weeklyUsedPct",
                    Math.max(0, Math.min(100, o.optDouble("weeklyUsedPercent"))));
            String reset = o.optString("weeklyResetText", "").trim();
            if (!reset.isEmpty() && reset.length() <= 64)
                u.put("weeklyReset", reset);
            String plan = o.optString("planName", "").trim();
            if (!plan.isEmpty() && plan.length() <= 40) u.put("plan", plan);
            if (hasExtra) u.put("extraUsedPct",
                    Math.max(0, Math.min(100, o.optDouble("additionalUsedPercent"))));
            String leftText = o.optString("additionalLeftText", "").trim();
            if (!leftText.isEmpty()) {
                long left = Features.extraTokensLeft("(" + leftText + ")");
                if (left < 0) left = Features.parseTokens(leftText);
                if (left >= 0) {
                    u.put("tokensLeft", Features.formatTokens(left, Store.en(this)));
                    u.put("tokensLeftRaw", left);
                } else if (leftText.length() <= 48) {
                    u.put("tokensLeft", leftText);
                }
            }
            if (o.optBoolean("additionalPermanent", false))
                u.put("extraExpiry", Store.t(this,
                        "tidak pernah kedaluwarsa", "never expires"));
            StringBuilder sb = new StringBuilder();
            if (u.has("weeklyUsedPct")) sb.append(Store.t(this,
                    "Batas mingguan terpakai: ", "Weekly limit used: "))
                    .append(pctText(u.optDouble("weeklyUsedPct"))).append("%\n");
            if (!reset.isEmpty()) sb.append(Store.t(this,
                    "Batas mingguan reset: ", "Weekly limit resets: "))
                    .append(reset).append("\n");
            if (!u.optString("tokensLeft", "").isEmpty())
                sb.append(Store.t(this,
                        "Token ekstra tersisa: ", "Extra tokens left: "))
                        .append(u.optString("tokensLeft")).append("\n");
            u.put("summary", sb.toString().trim());
            Store.saveUsage(this, slot(), u);
            writeUsageSyncState("done", manual, "");
            if (manual && resumedUi) toast(Store.t(this,
                    "Kuota terbaca", "Quota read")
                    + (u.has("weeklyUsedPct")
                        ? ": " + Store.t(this, "mingguan ", "weekly ")
                            + pctText(u.optDouble("weeklyUsedPct")) + "%"
                        : ""));
        } catch (Exception ignored) {}
    }

    /** Kegagalan sync SELALU ditulis: angka lama dipertahankan,
     *  ok=false, detail berisi alasan persis + lastAttemptAt segar.
     *  (Job lama mati sebelum menulis, detail membeku berhari-hari.) */
    private void saveUsageFailure(String reason, boolean manual) {
        finishUsageSync();
        try {
            String clean = reason == null || reason.trim().isEmpty()
                    ? "no-subscription;dom" : reason.trim();
            if (clean.length() > 120) clean = clean.substring(0, 120);
            JSONObject prev = Store.usage(this, slot());
            JSONObject fail = prev.length() > 0
                    ? new JSONObject(prev.toString()) : new JSONObject();
            fail.put("ok", false);
            fail.put("lastAttemptAt", System.currentTimeMillis());
            if (fail.optLong("at", 0) <= 0)
                fail.put("at", System.currentTimeMillis());
            fail.put("detail", Store.t(this,
                    "kuota belum terbaca (", "quota not read yet (")
                    + clean + ")");
            Store.saveUsage(this, slot(), fail);
            writeUsageSyncState("failed", manual, clean);
            if (manual && resumedUi) toast(Store.t(this,
                    "Kuota belum terbaca: ", "Quota not read yet: ") + clean);
        } catch (Exception ignored) {}
    }

    private void handleJobEvent(String json) {
        try {
            JSONObject o = new JSONObject(json);
            // v1.7.0: event probe selector berjalan di luar job.
            if (o.optString("job", "").startsWith("selector:")) {
                handleSelectorEvent(o);
                return;
            }
            // v1.1.3: event Bagikan berjalan di luar job kirim.
            if (o.optString("job", "").startsWith("share:")) {
                handleShareEvent(o);
                return;
            }
            if (jobMode.isEmpty()) return;
            // A33: event tanpa token generasi job ini = basi, abaikan.
            if (!jobToken.isEmpty() && !jobToken.equals(o.optString("job", ""))) return;
            String step = o.optString("step", "");
            // Dedup jalur ganda bridge+ValueCallback (event identik <600ms).
            long nowMs = System.currentTimeMillis();
            if (json.equals(lastEventJson) && nowMs - lastEventAt < 600) return;
            lastEventJson = json; lastEventAt = nowMs;
            // Log tanpa isi pesan/balasan: hanya tahap + kode status.
            String summary = step
                    + (o.has("state") ? " state=" + o.optString("state") : "")
                    + (o.has("ok") ? " ok=" + o.optBoolean("ok") : "")
                    + (o.has("reason") ? " reason=" + o.optString("reason") : "")
                    + (o.has("found") ? " found=" + o.optBoolean("found")
                        + " changed=" + o.optBoolean("changed")
                        + " clear=" + (o.optBoolean("composerClear")
                            || o.optBoolean("composerTextGone")) : "")
                    + (o.has("score") ? " score=" + o.optInt("score")
                        + " extra=" + o.optBoolean("extra", false)
                        + " panel=" + o.optBoolean("panel", false)
                        + " src=" + o.optString("src", "") : "")
                    + (o.has("working") ? " working=" + o.optBoolean("working")
                        + " composerReady=" + o.optBoolean("composerReady", false)
                        + " textLen=" + o.optString("text", "").length()
                        + " vis=" + o.optString("vis", "")
                        + " src=" + o.optString("source", "") : "");
            probeLog.append(summary).append("\n");
            diag(summary);
            switch (step) {
                case "ip": {
                    String ip = o.optString("ip", "");
                    JSONObject r = new JSONObject();
                    r.put("ip", ip); r.put("at", System.currentTimeMillis());
                    Store.putJson(this, "ip_" + slot() + ".json", r);
                    finishJob(!ip.isEmpty(), ip.isEmpty() ? o.optString("err", "gagal") : ip, ip);
                    break;
                }
                case "detect": {
                    String state = o.optString("state", "");
                    if ("composer".equals(state)) {
                        boolean wasLinked = Store.slotUsed(this, slot());
                        boolean wasExpired = Store.work(this, slot())
                                .optBoolean("expired", false);
                        Store.setSlotUsed(this, slot(), true); // A14: composer = login terbukti
                        if (!wasLinked || wasExpired) Store.slotEvent(this, slot(),
                                "login",
                                Store.t(this, "login terdeteksi (kolom chat ditemukan)",
                                        "sign-in detected (chat field found)"));
                        jobPhase = 1; jobAttempts = 0; writeJobStage("composer");
                        // Halaman dingin terbukti siap: baru sekarang
                        // kembali ke Talk, sisa job jalan di latar.
                        maybeReturnToTalk();
                    }
                    else if ("login".equals(state)) {
                        try {
                            JSONObject w = Store.work(this, slot());
                            boolean wasExpired = w.optBoolean("expired", false);
                            w.put("expired", true); w.put("working", false);
                            w.put("checkedAt", System.currentTimeMillis());
                            Store.putJson(this, "work_" + slot() + ".json", w);
                            if (!wasExpired) Store.slotEvent(this, slot(), "expired",
                                    Store.t(this,
                                            "sesi kedaluwarsa terdeteksi saat kirim (halaman login)",
                                            "expired session detected while sending (login page)"));
                        } catch (Exception ignored) {}
                        finishJob(false, Store.t(this, "akun belum login", "account not signed in"), "");
                    }
                    else if (++jobAttempts > 40) finishJob(false, Store.t(this, "halaman akun belum siap", "account page not ready"), "");
                    break;
                }
                case "reply": {
                    String text = o.optString("text", "").trim();
                    boolean working = o.optBoolean("working", false);
                    boolean composerReady = o.optBoolean("composerReady", false);
                    if (jobPhase == 1) { baselineReply = text; jobAttempts = 1; break; }
                    if (jobPhase == 4) {
                        if (replyPhaseStart == 0) {
                            replyPhaseStart = System.currentTimeMillis();
                            diag("reply-mulai");
                        }
                        String cleaned = Features.extractReply(
                                baselineReply, text, jobMessage);
                        // v1.10.4: balasan mulai masuk sesudah halaman
                        // dibawa ke depan untuk pemulihan = kembali ke
                        // Talk, sisa polling jalan di latar lagi.
                        if (!jobReliable && replyRecoveryForeground && (working || cleaned.length() >= 2)) {
                            replyRecoveryForeground = false;
                            jobBackgrounded = true;
                            keepWebAliveForJob();
                            diag("pemulihan balasan-mulai kembali-ke-talk");
                            ui.post(() -> moveTaskToBack(true));
                        }
                        if (maybeEscalateReply(cleaned, working)) break;
                        if (cleaned.length() >= 2) {
                            if (replyFirstTextAt == 0) {
                                replyFirstTextAt = System.currentTimeMillis();
                                diag("reply-teks-pertama len=" + cleaned.length()
                                        + " sesudahReplyMs=" + (replyFirstTextAt - replyPhaseStart));
                            }
                            if (cleaned.equals(replyCandidate)) {
                                replyStablePolls++;
                                if (!replyStableLogged && replyStablePolls >= 2) {
                                    replyStableLogged = true;
                                    diag("reply-stabil len=" + cleaned.length()
                                            + " working=" + working
                                            + " composerReady=" + composerReady);
                                }
                            } else { replyCandidate = cleaned; replyStablePolls = 0; replyStableLogged = false; }
                            writeJobStage("menunggu-balasan", cleaned);
                        } else {
                            // v1.10.1: kandidat kosong/penanda saja
                            // ("Still sending"): stabilitas di-reset dan
                            // parsial lama dibersihkan dari bubble Talk.
                            replyStablePolls = 0;
                            writeJobStage(replyRecoveryStep > 0
                                    ? "membangunkan" : "menunggu-balasan");
                        }
                        int verdict = Features.replyVerdict(baselineReply, text,
                                jobMessage, working, replyStablePolls, composerReady);
                        if (verdict == Features.REPLY_DONE)
                            finishJob(true,
                                    "talk".equals(jobMode) ? "talk-ok" : "broadcast-ok",
                                    cleaned);
                        else if (System.currentTimeMillis() > jobDeadline - 6000)
                            finishJob(jobSentVerified || !replyCandidate.isEmpty(),
                                    replyCandidate.isEmpty()
                                            ? Store.t(this, "terkirim, balasan belum terbaca", "sent, reply not read yet")
                                            : ("talk".equals(jobMode) ? "talk-ok" : "broadcast-ok"),
                                    replyCandidate);
                    }
                    break;
                }
                case "attach": {
                    if (o.optBoolean("ok", false)) {
                        jobAttachDone = true; jobPhase = 1; jobAttempts = 1;
                        writeJobStage("lampiran-ok");
                        // beri waktu pratinjau lampiran muncul sebelum teks dimasukkan
                        String tok2 = jobToken;
                        ui.postDelayed(() -> {
                            if (tok2.equals(jobToken) && jobPhase == 1)
                                evalJob(Js.bcInsert(jobMessage, tok2));
                        }, 1500);
                    } else if (++jobAttempts > 2) {
                        finishJob(false, Store.t(this, "unggahan gambar gagal: ",
                                "image upload failed: ") + o.optString("reason", "?"), "");
                    }
                    break;
                }
                case "insert": {
                    if (o.optBoolean("ok", false)) { jobPhase = 2; jobAttempts = 0; writeJobStage("insert-ok"); }
                    else if ("draft".equals(o.optString("reason", ""))) {
                        // A33: composer berisi draft pengguna; jangan ditimpa.
                        finishJob(false, Store.t(this,
                                "kolom tulis akun berisi draft yang belum terkirim; kirim/hapus draft itu dulu",
                                "the account message field holds an unsent draft; send or clear it first"), "");
                    }
                    else if (++jobAttempts > 12) finishJob(false, Store.t(this, "teks tidak masuk kolom tulis akun", "text did not enter the account message field"), "");
                    break;
                }
                case "send": {
                    if (o.optBoolean("clicked", false)) { jobClicked = true; writeJobStage("clicked"); }
                    if (o.optBoolean("ok", false)) { jobPhase = 3; jobAttempts = 0; }
                    else if (++jobAttempts > 18) {
                        if (jobClicked) { jobPhase = 3; jobAttempts = 0; }
                        else finishJob(false, Store.t(this, "tombol kirim tidak aktif", "send button not active"), "");
                    }
                    break;
                }
                case "verify": {
                    boolean found = o.optBoolean("found", false);
                    boolean clear = o.optBoolean("composerClear", false)
                            || o.optBoolean("composerTextGone", false);
                    boolean changed = o.optBoolean("changed", false);
                    verifyFoundStreak = found ? verifyFoundStreak + 1 : 0;
                    if (Features.verifySent(found, changed, clear, jobClicked,
                            verifyFoundStreak)) {
                        jobSentVerified = true;
                        if ("talk".equals(jobMode) || jobWantReply) { jobPhase = 4; jobAttempts = 0; writeJobStage("menunggu-balasan"); }
                        else finishJob(true, "broadcast-ok", "");
                    } else if (++jobAttempts > 25) {
                        if (jobClicked) {
                            jobSentVerified = false;
                            if ("talk".equals(jobMode) || jobWantReply) { jobPhase = 4; jobAttempts = 0; }
                            else finishJob(false, Store.t(this, "terkirim belum terverifikasi, tidak diulang agar tidak dobel",
                                    "sent but not verified, not retried to avoid duplicates"), "");
                        } else finishJob(false, Store.t(this, "pesan belum terkirim", "message not sent yet"), "");
                    }
                    break;
                }
            }
        } catch (Exception e) {
            probeLog.append("event-error ").append(e.getMessage()).append("\n");
        }
    }

    // ---------- v1.1.3 pindah akun cepat (panel bawah halaman akun) ----------
    /**
     * Strip avatar+nama akun tertaut di bawah halaman akun; ketuk
     * langsung pindah ke slot itu (intent from_app, sama seperti buka
     * dari layar utama) tanpa menutup tab ini. Akun aktif ditandai
     * (latar aksen + "akun aktif" untuk TalkBack) dan tidak bisa
     * diketuk. Sembunyi bila akun tertaut <2 atau job berjalan,
     * agar tidak mengganggu pengiriman/pembacaan balasan.
     */
    private void refreshQuickSwitch() {
        if (quickSwitchScroll == null || quickSwitchRow == null) return;
        java.util.List<Integer> linked = Store.orderedUsedSlots(this);
        if (!jobMode.isEmpty() || linked.size() < 2) {
            quickSwitchScroll.setVisibility(View.GONE);
            return;
        }
        quickSwitchScroll.setVisibility(View.VISIBLE);
        quickSwitchRow.removeAllViews();
        for (int target : linked) {
            boolean active = target == slot();
            LinearLayout chip = Ui.row(this);
            chip.setMinimumHeight(Ui.dp(this, 48));
            chip.setPadding(Ui.dp(this, 8), Ui.dp(this, 6),
                    Ui.dp(this, 12), Ui.dp(this, 6));
            chip.setBackground(active
                    ? Ui.rounded(Ui.ACCENT, Ui.R_PILL, this)
                    : Ui.glass(this, Ui.R_PILL));
            chip.setSelected(active);
            chip.setContentDescription(Store.displayName(this, target)
                    + (active
                            ? Store.t(this, ", akun aktif", ", active account")
                            : Store.t(this, ", pindah ke akun ini", ", switch to this account")));
            chip.addView(Ui.avatar(this, target, 32));
            android.widget.TextView name = Ui.text(this,
                    Store.displayName(this, target), 13, active);
            name.setSingleLine(true);
            name.setEllipsize(android.text.TextUtils.TruncateAt.END);
            name.setMaxWidth(Ui.dp(this, 110));
            name.setPadding(Ui.dp(this, 8), 0, 0, 0);
            if (active) name.setTextColor(android.graphics.Color.WHITE);
            chip.addView(name);
            LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
            lp.setMargins(0, 0, Ui.dp(this, 8), 0);
            chip.setLayoutParams(lp);
            if (!active) {
                chip.setClickable(true);
                chip.setFocusable(true);
                Ui.pressFeedback(chip);
                chip.setOnClickListener(v -> {
                    if (!jobMode.isEmpty()) return; // jangan ganggu job
                    Intent i = new Intent(this, Store.accClass(target));
                    i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
                    i.putExtra("from_app", true);
                    startActivity(i);
                });
            }
            quickSwitchRow.addView(chip);
        }
        Ui.applyFonts(quickSwitchRow);
    }

    // ---------- v1.1.3 Bagikan dari aplikasi lain ----------
    /**
     * Antrekan teks/gambar bagikan untuk kolom chat slot ini. Tidak
     * pernah auto-kirim: teks ditambahkan ke kolom chat (draft yang
     * ada dipertahankan), gambar dilampirkan, pengguna mengirim
     * sendiri. Bagikan kedua selagi yang pertama menunggu digabung.
     */
    private void queueShare(String text, String attach) {
        String cleanText = text == null ? "" : text.trim();
        String cleanAttach = attach == null ? "" : attach.trim();
        if (cleanText.isEmpty() && cleanAttach.isEmpty()) return;
        if (sharePhase != 0) {
            if (!cleanText.isEmpty())
                shareText = shareText.isEmpty() ? cleanText
                        : shareText + "\n" + cleanText;
            if (!cleanAttach.isEmpty() && shareAttach.isEmpty())
                shareAttach = cleanAttach;
            scheduleShareTick(400);
            return;
        }
        shareText = cleanText;
        shareAttach = cleanAttach;
        shareToken = "share:" + slot() + ":" + System.currentTimeMillis();
        sharePhase = 1;
        shareAttempts = 0;
        shareAttachAttempts = 0;
        shareAttachOk = false;
        shareTextOk = false;
        shareLoginToasted = false;
        scheduleShareTick(600);
    }

    private void scheduleShareTick(long delayMs) {
        if (shareTickPending || sharePhase == 0) return;
        shareTickPending = true;
        String tok = shareToken;
        ui.postDelayed(() -> {
            shareTickPending = false;
            if (tok.equals(shareToken)) shareTick();
        }, delayMs);
    }

    private void shareTick() {
        if (sharePhase != 1) return;
        // Tunggu PIN terbuka / job lain selesai tanpa membakar batas:
        // dua keadaan itu memang harus didahulukan.
        if (pinDialogPending || !jobMode.isEmpty()) {
            scheduleShareTick(1500);
            return;
        }
        if (web == null || !pageReady || !isMuseUrl(web.getUrl())) {
            if (++shareAttempts > 100) {
                failShare(Store.t(this,
                        "Bagikan belum bisa dimasukkan: halaman akun belum siap. Buka akunnya, lalu bagikan lagi.",
                        "Share could not be inserted yet: the account page is not ready. Open the account, then share again."));
                return;
            }
            scheduleShareTick(1500);
            return;
        }
        evalJob(Js.bcDetect(shareToken));
    }

    private void handleShareEvent(JSONObject o) {
        if (!shareToken.equals(o.optString("job", ""))) return; // basi
        String step = o.optString("step", "");
        // Penjaga fase sekaligus mendedup event ganda bridge+callback.
        if ("detect".equals(step) && sharePhase == 1) {
            String state = o.optString("state", "");
            if ("composer".equals(state)) {
                shareAttempts = 0;
                proceedShare();
            } else if ("login".equals(state)) {
                // Akun kedaluwarsa: tunggu pengguna masuk, jangan gagal.
                shareAttempts = 0;
                if (!shareLoginToasted) {
                    shareLoginToasted = true;
                    toast(Store.t(this,
                            "Bagikan menunggu: masuk dulu ke akun ini, isi bagikan dimasukkan sesudahnya.",
                            "Share waiting: sign in to this account first; the shared content is inserted afterwards."));
                }
                scheduleShareTick(2500);
            } else if (++shareAttempts > 60) {
                failShare(Store.t(this,
                        "Bagikan belum bisa dimasukkan: kolom chat tidak ditemukan di halaman akun.",
                        "Share could not be inserted: no chat field found on the account page."));
            } else scheduleShareTick(1500);
        } else if ("attach".equals(step) && sharePhase == 2) {
            if (o.optBoolean("ok", false)) {
                shareAttachOk = true;
                // Beri waktu pratinjau lampiran muncul sebelum teks masuk.
                String tok = shareToken;
                ui.postDelayed(() -> {
                    if (!tok.equals(shareToken) || sharePhase != 2) return;
                    if (!shareText.isEmpty() && !shareTextOk) {
                        sharePhase = 3;
                        evalJob(Js.shareInsert(shareText, shareToken));
                    } else finishShare();
                }, 1200);
            } else if (++shareAttachAttempts <= 2) {
                sharePhase = 1;
                scheduleShareTick(1200);
            } else {
                // Gambar menyerah, teks tetap diteruskan (jujur di toast akhir).
                shareAttach = "";
                sharePhase = 1;
                toast(Store.t(this,
                        "Gambar bagikan gagal dilampirkan ke kolom chat.",
                        "The shared image could not be attached in the chat field."));
                scheduleShareTick(400);
            }
        } else if ("share-insert".equals(step) && sharePhase == 3) {
            if (o.optBoolean("ok", false)) {
                shareTextOk = true;
                finishShare();
            } else if (++shareAttempts > 8) {
                failShare(Store.t(this,
                        "Teks bagikan gagal masuk kolom chat. Salin manual dari aplikasi pengirim bila perlu.",
                        "The shared text could not enter the chat field. Copy it manually from the sending app if needed."));
            } else {
                sharePhase = 1;
                scheduleShareTick(1500);
            }
        }
    }

    /** Kolom chat terbukti ada: lampiran dulu (pola job), baru teks. */
    private void proceedShare() {
        if (!shareAttach.isEmpty() && !shareAttachOk) {
            sharePhase = 2;
            sendShareAttachment();
        } else if (!shareText.isEmpty() && !shareTextOk) {
            sharePhase = 3;
            evalJob(Js.shareInsert(shareText, shareToken));
        } else finishShare();
    }

    /** Kirim berkas gambar bagikan ke halaman per potongan base64,
     *  mekanisme attach yang sama dengan job Broadcast/Talk. */
    private void sendShareAttachment() {
        File f = Attach.file(this, shareAttach);
        if (f == null) {
            shareAttach = "";
            toast(Store.t(this,
                    "Gambar bagikan gagal dilampirkan: berkas tidak ditemukan.",
                    "The shared image could not be attached: file not found."));
            sharePhase = 1;
            scheduleShareTick(400);
            return;
        }
        String tok = shareToken;
        new Thread(() -> {
            try {
                byte[] data;
                try (InputStream in = new java.io.FileInputStream(f)) {
                    ByteArrayOutputStream bos = new ByteArrayOutputStream();
                    byte[] buf = new byte[65536]; int n;
                    while ((n = in.read(buf)) > 0) bos.write(buf, 0, n);
                    data = bos.toByteArray();
                }
                String b64 = Base64.encodeToString(data, Base64.NO_WRAP);
                ui.post(() -> { if (web != null) web.evaluateJavascript(
                        Js.attachBegin(f.getName(), "image/jpeg", tok), null); });
                int chunk = 120_000;
                for (int i = 0; i < b64.length(); i += chunk) {
                    String part = b64.substring(i, Math.min(b64.length(), i + chunk));
                    ui.post(() -> { if (web != null) web.evaluateJavascript(
                            Js.attachChunk(part, tok), null); });
                    Thread.sleep(60);
                }
                Thread.sleep(300);
                ui.post(() -> evalJob(Js.attachFinish(tok)));
            } catch (Exception e) {
                ui.post(() -> {
                    if (!tok.equals(shareToken) || sharePhase != 2) return;
                    shareAttach = "";
                    toast(Store.t(this,
                            "Gambar bagikan gagal dilampirkan ke kolom chat.",
                            "The shared image could not be attached in the chat field."));
                    sharePhase = 1;
                    scheduleShareTick(400);
                });
            }
        }).start();
    }

    private void finishShare() {
        boolean text = shareTextOk;
        boolean image = shareAttachOk;
        clearShare();
        if (text && image) toast(Store.t(this,
                "Teks + gambar bagikan sudah di kolom chat — belum terkirim. Periksa, lalu kirim sendiri.",
                "Shared text + image are in the chat field — not sent yet. Check, then send it yourself."));
        else if (text) toast(Store.t(this,
                "Teks bagikan sudah di kolom chat — belum terkirim. Periksa, lalu kirim sendiri.",
                "Shared text is in the chat field — not sent yet. Check, then send it yourself."));
        else if (image) toast(Store.t(this,
                "Gambar bagikan sudah terlampir di kolom chat — belum terkirim. Periksa, lalu kirim sendiri.",
                "Shared image is attached in the chat field — not sent yet. Check, then send it yourself."));
    }

    private void failShare(String message) {
        clearShare();
        toast(message);
    }

    private void clearShare() {
        sharePhase = 0;
        shareToken = "";
        shareText = "";
        shareAttach = "";
        shareAttempts = 0;
        shareAttachAttempts = 0;
        shareAttachOk = false;
        shareTextOk = false;
    }

    private void toast(String s) { ui.post(() -> Toast.makeText(this, s, Toast.LENGTH_SHORT).show()); }

    @Override public void onBackPressed() {
        if (popup != null) {
            if (popup.canGoBack()) popup.goBack();
            else closePopup(false);
        }
        else if (web != null && web.canGoBack()) web.goBack();
        else moveTaskToBack(true);
    }
    @Override protected void onResume() {
        super.onResume();
        resumedUi = true;
        if (jobMode.isEmpty()) applyProxy(); // konfigurasi proxy segar
        // v1.10.0: slot dingin yang dibuka khusus job kirim DITUNGGU
        // siap di depan (komposer terdeteksi) baru kembali ke Talk;
        // langsung kembali (v1.9.9) membuat WebView tak termuat di
        // latar dan detect unknown selamanya. Buka manual sesudah
        // dikembalikan = pengguna mengambil alih, tidak dilawan.
        if (jobReliable && !jobMode.isEmpty()) {
            keepWebAliveForJob();
            updateJobOverlay();
            scheduleJobTick(300);
        } else if (replyRecoveryForeground && !jobMode.isEmpty()) {
            // v1.10.4: halaman dibawa ke depan khusus pemulihan
            // balasan; tetap di depan sampai balasan mulai masuk
            // (jalur reply yang mengembalikan ke Talk), jangan
            // dianggap pengguna mengambil alih.
            keepWebAliveForJob();
            scheduleJobTick(300);
        } else if (!maybeReturnToTalk()) {
            if (!jobMode.isEmpty() && jobBackgrounded) {
                hiddenJob = false;
            } else if (hiddenJob && !jobMode.isEmpty()
                    && !Features.coldJobPageReady(jobMode, jobPhase)) {
                diag("menyiapkan-halaman-di-depan");
                writeJobStage("menyiapkan");
                keepWebAliveForJob();
                scheduleJobTick(300);
            }
        }
        Store.touchActive(this, slot());
        Store.touchWarm(this, slot());
        if (web != null) web.onResume();
        // v1.1.3: saklar Enter mungkin diubah di Pengaturan selagi tab
        // hangat; suntik ulang benderanya + segarkan strip pindah akun.
        if (web != null && pageReady && isMuseUrl(web.getUrl()))
            web.evaluateJavascript(Js.enterNewline(Store.enterNewline(this)), null);
        // v1.1.6 tab hangat dibuka lagi: sync kuota langsung di
        // halaman hidup (pola referensi), tanpa antrean/gerbang.
        // Selama job kirim berjalan jangan menambah fetch.
        if (jobMode.isEmpty() && pageReady && web != null
                && isMuseUrl(web.getUrl())) {
            boolean manual = pendingManualUsageSync;
            pendingManualUsageSync = false;
            syncUsageNow(manual);
        }
        refreshQuickSwitch();
        if (sharePhase == 1) scheduleShareTick(600);
        updateOriginLabel(web == null ? null : web.getUrl());
        // v1.9.6: kembali ke halaman akun = probe tertaut lagi (sesi yang
        // sudah masuk sebelum update terdeteksi tanpa login ulang).
        ui.postDelayed(this::probeLinkNow, 600);
        ui.postDelayed(this::probeLinkNow, 2500);
        // A3: gerbang PIN tiap kembali ke layar akun (kunci otomatis),
        // kecuali job latar yang sedang berjalan / dialog sudah tampil.
        if (jobMode.isEmpty() && !pinDialogPending) {
            pinDialogPending = true;
            boolean ok = PinGate.guardOnResume(this,
                    () -> { pinDialogPending = false; loadHome(); },
                    () -> { pinDialogPending = false; moveTaskToBack(true); });
            if (ok) pinDialogPending = false;
        }
    }
    @Override protected void onPause() {
        // v1.9.6: probe terakhir sebelum pergi agar beranda (render saat
        // onResume MainActivity) membaca status tertaut yang segar.
        probeLinkNow();
        super.onPause();
        resumedUi = false;
        Store.touchActive(this, slot());
        // Selama job berjalan WebView tidak di-pause dan timer JS
        // tidak dibekukan, agar polling fase lanjut di latar.
        if (web != null && jobMode.isEmpty() && !usageSyncInFlight) web.onPause();
        else if (!jobMode.isEmpty() || usageSyncInFlight) keepWebAliveForJob();
        CookieManager.getInstance().flush();
    }
    @Override protected void onDestroy() {
        stopProxyBridge();
        // v1.9.8: slot mati di tengah job tidak lagi membuat service
        // menunggu 260 dtk — tulis hasil gagal jujur (clicked dibawa).
        if (!jobMode.isEmpty()) {
            String m = jobMode; jobMode = "";
            try {
                JSONObject o = new JSONObject();
                o.put("job", jobId); o.put("slot", slot()); o.put("ok", false);
                o.put("detail", Store.t(this, "halaman akun tertutup saat proses berjalan",
                        "account page closed while processing"));
                o.put("reply", ""); o.put("clicked", jobClicked);
                o.put("uncertain", jobClicked && !jobSentVerified);
                o.put("at", System.currentTimeMillis());
                Store.putJson(this, "job_result_" + slot() + ".json", o);
                diag("destroy mode=" + m + " fase=" + jobPhase);
            } catch (Exception ignored) {}
        }
        clearShare(); // v1.1.3: antrean Bagikan tidak lanjut sesudah slot mati
        stopLoops(); // A13: heartbeat/watch berhenti
        if (loadShowTick != null) ui.removeCallbacks(loadShowTick);
        if (loadTimeoutTick != null) ui.removeCallbacks(loadTimeoutTick);
        closePopupViewsOnly();
        if (receiver != null) try { unregisterReceiver(receiver); } catch (Exception ignored) {}
        Store.clearWarm(this, slot());
        if (web != null) {
            try {
                ViewGroup parent = (ViewGroup) web.getParent();
                if (parent != null) parent.removeView(web);
                web.stopLoading();
                web.clearHistory();
                web.removeAllViews();
                web.destroy();
            } catch (Exception ignored) {}
            web = null;
        }
        super.onDestroy();
    }
}
