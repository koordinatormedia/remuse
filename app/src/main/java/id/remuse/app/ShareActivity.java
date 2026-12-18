package id.remuse.app;

import android.app.Activity;
import android.content.ClipData;
import android.content.Intent;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.view.ViewGroup;
import android.widget.Button;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;
import android.widget.Toast;
import java.util.List;

/**
 * v1.1.3 menerima "Bagikan" (ACTION_SEND teks/gambar) dari aplikasi
 * lain: pilih akun tertaut tujuan, lalu teks masuk kolom chat akun
 * itu dan gambar dilampirkan di kolom yang sama — TIDAK terkirim
 * otomatis; pengguna memeriksa dan mengirim sendiri. Gerbang PIN
 * berlaku penuh (pintu luar, tanpa from_app).
 */
public class ShareActivity extends Activity {
    /** Batas teks bagikan yang diteruskan ke kolom chat. */
    private static final int TEXT_CAP = 20_000;
    private boolean pinPending = false;
    private boolean saving = false;
    private String shareText = "";
    private boolean textTruncated = false;
    private Uri shareImage = null;

    private String t(String id, String en) { return Store.t(this, id, en); }

    /** Titik sentuh segar untuk spring dialog (bukan titik basi). */
    @Override public boolean dispatchTouchEvent(android.view.MotionEvent e) {
        if (e.getActionMasked() == android.view.MotionEvent.ACTION_DOWN) {
            Ui.lastTouchX = e.getRawX(); Ui.lastTouchY = e.getRawY();
        }
        return super.dispatchTouchEvent(e);
    }

    @Override protected void onCreate(Bundle saved) {
        super.onCreate(saved);
        parseShare(getIntent());
        // Pintu luar: PIN dulu, isi bagikan tidak ditampilkan sebelum terbuka.
        pinPending = true;
        if (!PinGate.guard(this, false, this::recreate, this::finish)) return;
        pinPending = false;
        buildUi();
    }

    @Override protected void onNewIntent(Intent intent) {
        super.onNewIntent(intent);
        setIntent(intent);
        parseShare(intent);
        saving = false;
        if (!pinPending) buildUi();
    }

    @Override protected void onResume() {
        super.onResume();
        if (!pinPending) {
            pinPending = true;
            if (PinGate.guardOnResume(this, () -> pinPending = false,
                    () -> { pinPending = false; finish(); })) pinPending = false;
        }
    }

    /** Baca teks (+judul) dan gambar dari intent bagikan, defensif. */
    private void parseShare(Intent intent) {
        shareText = "";
        textTruncated = false;
        shareImage = null;
        if (intent == null) return;
        try {
            CharSequence text = intent.getCharSequenceExtra(Intent.EXTRA_TEXT);
            CharSequence subject = intent.getCharSequenceExtra(Intent.EXTRA_SUBJECT);
            String body = text == null ? "" : text.toString().trim();
            String title = subject == null ? "" : subject.toString().trim();
            if (!title.isEmpty() && !body.contains(title))
                body = body.isEmpty() ? title : title + "\n" + body;
            if (body.length() > TEXT_CAP) {
                body = body.substring(0, TEXT_CAP);
                textTruncated = true;
            }
            shareText = body;
        } catch (Exception ignored) {}
        try {
            Uri stream = null;
            if (Build.VERSION.SDK_INT >= 33)
                stream = intent.getParcelableExtra(Intent.EXTRA_STREAM, Uri.class);
            else {
                Object raw = intent.getParcelableExtra(Intent.EXTRA_STREAM);
                if (raw instanceof Uri) stream = (Uri) raw;
            }
            if (stream == null) {
                // Sebagian aplikasi hanya menaruh gambar di ClipData.
                ClipData clip = intent.getClipData();
                if (clip != null && clip.getItemCount() > 0)
                    stream = clip.getItemAt(0).getUri();
            }
            String type = intent.getType();
            if (stream != null && (type == null || type.startsWith("image/")))
                shareImage = stream;
        } catch (Exception ignored) {}
    }

    private void buildUi() {
        LinearLayout root = Ui.col(this);
        Ui.applyWallpaper(this, root);
        root.setPadding(0, Ui.dp(this, 8), 0, Ui.dp(this, 8));
        Ui.applyInsets(root);
        LinearLayout inner = Ui.centeredColumn(this);
        root.addView(inner);
        LinearLayout header = Ui.row(this);
        header.setPadding(Ui.dp(this, 8), Ui.dp(this, 4), Ui.dp(this, 16), 0);
        Button back = Ui.iconButton(this, Ui.I_CHEVRON, t("Tutup", "Close"), false);
        back.setRotation(180f);
        back.setOnClickListener(v -> finish());
        header.addView(back);
        TextView title = Ui.text(this, t("Bagikan ke Remuse", "Share to Remuse"), 17, true);
        title.setSingleLine(true);
        title.setEllipsize(android.text.TextUtils.TruncateAt.END);
        title.setPadding(Ui.dp(this, 8), 0, 0, 0);
        header.addView(title, new LinearLayout.LayoutParams(
                0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        inner.addView(header);
        TextView sub = Ui.muted(this, t(
                "Pilih akun tujuan. Isi bagikan masuk kolom chat akun itu dan tidak terkirim otomatis — periksa dulu, lalu kirim dengan tombol kirim di halaman akun.",
                "Choose the destination account. The shared content goes into that account's chat field and is not sent automatically — check it first, then send with the send button on the account page."), 13);
        sub.setPadding(Ui.dp(this, 16), Ui.dp(this, 4), Ui.dp(this, 16), Ui.dp(this, 8));
        inner.addView(sub);
        android.view.View privacyBanner = Ui.privacyBanner(this, null);
        if (privacyBanner != null) inner.addView(privacyBanner);
        ScrollView scroll = new ScrollView(this);
        LinearLayout content = Ui.col(this);
        content.setPadding(0, Ui.dp(this, 4), 0, Ui.dp(this, 24));
        scroll.addView(content);
        scroll.setFillViewport(true);
        inner.addView(scroll, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f));

        if (shareText.isEmpty() && shareImage == null) {
            content.addView(Ui.emptyState(this, Ui.I_SEND,
                    t("Tidak ada isi bagikan", "Nothing was shared"),
                    t("Aplikasi pengirim tidak menyertakan teks atau gambar yang bisa dibaca Remuse. Coba bagikan lagi dari aplikasi itu.",
                            "The sending app included no text or image Remuse can read. Try sharing again from that app."),
                    null, null));
            setContentView(root);
            Ui.applyFonts(root);
            return;
        }

        // Pratinjau isi bagikan (jujur: teks dipotong bila kepanjangan).
        LinearLayout preview = Ui.cardView(this);
        preview.addView(Ui.text(this, t("Isi bagikan", "Shared content"), 15, true));
        if (!shareText.isEmpty()) {
            String shown = shareText.length() > 600
                    ? shareText.substring(0, 600) + "…" : shareText;
            TextView body = Ui.muted(this, shown, 13);
            body.setTextIsSelectable(true);
            preview.addView(body);
            if (textTruncated)
                preview.addView(Ui.muted(this, t(
                        "Teks sangat panjang: hanya " + TEXT_CAP + " karakter pertama yang diteruskan.",
                        "Very long text: only the first " + TEXT_CAP + " characters are passed on."), 12));
        }
        if (shareImage != null)
            preview.addView(Ui.muted(this, t(
                    "Gambar ikut dilampirkan ke kolom chat akun tujuan.",
                    "The image will be attached in the destination account's chat field."), 13));
        content.addView(preview);

        List<Integer> linked = Store.orderedUsedSlots(this);
        if (linked.isEmpty()) {
            LinearLayout card = Ui.cardView(this);
            card.addView(Ui.text(this, t("Belum ada akun tertaut", "No linked accounts yet"), 15, true));
            card.addView(Ui.muted(this, t(
                    "Tautkan satu akun Muse dulu di Remuse, lalu bagikan lagi.",
                    "Link a Muse account in Remuse first, then share again."), 13));
            Button open = Ui.button(this, t("Buka Remuse", "Open Remuse"), true);
            open.setOnClickListener(v -> {
                startActivity(new Intent(this, MainActivity.class));
                finish();
            });
            card.addView(open);
            content.addView(card);
        } else {
            LinearLayout card = Ui.cardView(this);
            card.addView(Ui.text(this, t("Kirim ke akun", "Send to account"), 15, true));
            for (int slot : linked) card.addView(accountRow(slot));
            content.addView(card);
        }
        setContentView(root);
        Ui.applyFonts(root); // Inter ke teks yang dibangun langsung
    }

    private android.view.View accountRow(int slot) {
        LinearLayout row = Ui.row(this);
        row.setMinimumHeight(Ui.dp(this, 56));
        row.setPadding(0, Ui.dp(this, 6), 0, Ui.dp(this, 6));
        row.setClickable(true);
        row.setFocusable(true);
        row.setContentDescription(t("Bagikan ke ", "Share to ") + Store.displayName(this, slot));
        row.addView(Ui.avatar(this, slot, 40));
        TextView name = Ui.text(this, Store.displayName(this, slot), 15, false);
        name.setSingleLine(true);
        name.setEllipsize(android.text.TextUtils.TruncateAt.END);
        name.setPadding(Ui.dp(this, 12), 0, Ui.dp(this, 8), 0);
        row.addView(name, new LinearLayout.LayoutParams(
                0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        row.addView(Ui.icon(this, Ui.I_CHEVRON, 16, Ui.muted(this)));
        Ui.pressFeedback(row);
        row.setOnClickListener(v -> pickAccount(slot));
        return row;
    }

    /**
     * Gambar disalin dulu ke berkas lampiran aplikasi (izin baca Uri
     * hanya berlaku untuk activity ini), baru akun tujuan dibuka
     * dengan teks + nama berkas lampiran. Gagal menyalin gambar =
     * jujur di toast, teks tetap diteruskan.
     */
    private void pickAccount(int slot) {
        if (saving) return;
        saving = true;
        final String text = shareText;
        final Uri image = shareImage;
        if (image == null) {
            openAccount(slot, text, "");
            return;
        }
        Toast.makeText(this, t("Menyiapkan gambar…", "Preparing image…"),
                Toast.LENGTH_SHORT).show();
        new Thread(() -> {
            String attach = Attach.savePicked(this, image);
            runOnUiThread(() -> {
                if (isFinishing()) return;
                if (attach == null)
                    Toast.makeText(this, t(
                            "Gambar gagal dilampirkan; teks saja yang diteruskan.",
                            "The image could not be attached; only the text is passed on."),
                            Toast.LENGTH_LONG).show();
                openAccount(slot, text, attach == null ? "" : attach);
            });
        }).start();
    }

    private void openAccount(int slot, String text, String attach) {
        Intent i = new Intent(this, Store.accClass(slot));
        i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
        // PIN sudah dilewati di layar ini; from_app sama seperti buka
        // akun dari layar utama.
        i.putExtra("from_app", true);
        if (!text.isEmpty()) i.putExtra("share_text", text);
        if (!attach.isEmpty()) i.putExtra("share_attach", attach);
        startActivity(i);
        finish();
    }
}
