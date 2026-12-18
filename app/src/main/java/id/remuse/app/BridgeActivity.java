package id.remuse.app;

import android.app.Activity;
import android.content.ClipData;
import android.content.ClipboardManager;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.view.View;
import android.view.ViewGroup;
import android.widget.Button;
import android.widget.EditText;
import android.widget.HorizontalScrollView;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;
import android.widget.Toast;
import org.json.JSONArray;
import org.json.JSONObject;
import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Date;
import java.util.List;
import java.util.Locale;
import java.util.TimeZone;

/**
 * Ruangan Muse Talk Bridge (Supabase pengguna sendiri): baca/kirim
 * teks, anggota online/terakhir terlihat, reaksi emoji, balas
 * kutipan, sebutan @anggota, cari pesan, penanda pesan baru,
 * refresh berkala hemat fingerprint. Akun Remuse dapat membalas di
 * ruangan ini lewat job Talk (mode Andal/Latar dihormati, balasan
 * diposting kembali ke Bridge).
 *
 * Paket v1.1.3 item 17+18: bila server sudah menjalankan
 * supabase-talk-bridge.sql (tabel mt_*), ruangan jadi multi-ruang
 * dinamis + delta sync: buat/gabung ruangan, undangan, pin, tugas
 * sederhana, tombstone hapus, kick, nama dilindungi. Bila belum,
 * UI jujur menampilkan mode dokumen lama (satu ruangan, persis
 * seperti sebelumnya) + langkah migrasi SQL. Batas: teks saja
 * (lampiran belum bisa diunggah), polling berkala.
 */
public class BridgeActivity extends Activity {
    private final Handler ui = new Handler(Looper.getMainLooper());
    private LinearLayout messages;
    private ScrollView scroll;
    private TextView status;
    private TextView noticeLine;
    private LinearLayout roomRow;
    private TextView membersLine;
    private String currentRoom = Bridge.DEFAULT_ROOM;
    private int bridgeMode = Bridge.MODE_DOC;
    private JSONArray bridgeRooms;
    private TextView quoteBar;
    private EditText input;
    private EditText searchInput;
    private JSONObject doc;
    private long replyToId = 0;
    private String replyToLabel = "";
    private boolean busy = false;
    private boolean pinPending = false;
    private Runnable pollTick;
    private long lastReadIdAtOpen = 0;
    private static final String[] EMOJIS = {"🔥", "👍", "❤️", "😂", "🙏", "👀"};

    private String t(String id, String en) { return Store.t(this, id, en); }
    private void toast(String s) { Toast.makeText(this, s, Toast.LENGTH_SHORT).show(); }

    @Override public boolean dispatchTouchEvent(android.view.MotionEvent e) {
        if (e.getActionMasked() == android.view.MotionEvent.ACTION_DOWN) {
            Ui.lastTouchX = e.getRawX(); Ui.lastTouchY = e.getRawY();
        }
        return super.dispatchTouchEvent(e);
    }

    @Override protected void onCreate(Bundle saved) {
        super.onCreate(saved);
        pinPending = true;
        if (!PinGate.guard(this, getIntent() != null
                        && getIntent().getBooleanExtra("from_app", false),
                this::recreate, this::finish)) return;
        pinPending = false;
        String savedRoom = Store.setting(this, "bridge_room", Bridge.DEFAULT_ROOM);
        if (Bridge.slugOk(savedRoom)) currentRoom = savedRoom;
        try {
            lastReadIdAtOpen = Long.parseLong(Store.setting(this,
                    "bridge_last_read_" + currentRoom,
                    Store.setting(this, "bridge_last_read_id", "0")));
        } catch (Exception ignored) {}
        LinearLayout root = Ui.col(this);
        Ui.applyWallpaper(this, root);
        root.setPadding(0, Ui.dp(this, 8), 0, Ui.dp(this, 8));
        Ui.applyInsetsIme(root);
        LinearLayout inner = Ui.centeredColumn(this);
        root.addView(inner);
        LinearLayout header = Ui.row(this);
        header.setPadding(Ui.dp(this, 8), Ui.dp(this, 4), Ui.dp(this, 16), 0);
        Button back = Ui.iconButton(this, Ui.I_CHEVRON, t("Kembali", "Back"), false);
        back.setRotation(180f);
        back.setOnClickListener(v -> finish());
        header.addView(back);
        TextView title = Ui.text(this, "Muse Talk Bridge", 17, true);
        title.setSingleLine(true);
        title.setEllipsize(android.text.TextUtils.TruncateAt.END);
        title.setPadding(Ui.dp(this, 8), 0, 0, 0);
        header.addView(title, new LinearLayout.LayoutParams(
                0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        Button refresh = Ui.iconButton(this, Ui.I_SYNC,
                t("Muat ulang ruangan Bridge", "Reload Bridge room"), false);
        refresh.setOnClickListener(v -> load(true));
        header.addView(refresh);
        inner.addView(header);
        // Chip ruangan + aksi ruangan (item 17). Di mode dokumen lama
        // chip hanya ruangan umum dan aksi menolak dengan jujur.
        HorizontalScrollView roomScroll = new HorizontalScrollView(this);
        roomScroll.setHorizontalScrollBarEnabled(false);
        roomScroll.setPadding(Ui.dp(this, 16), Ui.dp(this, 4), Ui.dp(this, 16), 0);
        roomRow = Ui.row(this);
        roomScroll.addView(roomRow);
        inner.addView(roomScroll);
        LinearLayout roomActions = Ui.row(this);
        roomActions.setPadding(Ui.dp(this, 16), Ui.dp(this, 2), Ui.dp(this, 16), 0);
        Button createRoom = Ui.chipButton(this, t("+ Ruangan", "+ Room"), false);
        createRoom.setContentDescription(t("Buat ruangan Bridge baru", "Create a new Bridge room"));
        createRoom.setOnClickListener(v -> createRoomDialog());
        roomActions.addView(createRoom);
        Button joinRoom = Ui.chipButton(this, t("Gabung", "Join"), false);
        joinRoom.setContentDescription(t("Gabung ruangan Bridge dengan kode undangan",
                "Join a Bridge room with an invite code"));
        joinRoom.setOnClickListener(v -> joinRoomDialog());
        roomActions.addView(joinRoom);
        Button invite = Ui.chipButton(this, t("Undangan", "Invite"), false);
        invite.setContentDescription(t("Salin undangan ruangan ini", "Copy this room's invite"));
        invite.setOnClickListener(v -> inviteDialog());
        roomActions.addView(invite);
        Button membersBtn = Ui.chipButton(this, t("Anggota", "Members"), false);
        membersBtn.setContentDescription(t("Kelola anggota ruangan ini",
                "Manage this room's members"));
        membersBtn.setOnClickListener(v -> membersDialog());
        roomActions.addView(membersBtn);
        Button pinnedBtn = Ui.chipButton(this, t("Pin", "Pinned"), false);
        pinnedBtn.setContentDescription(t("Lihat pesan terpin dan tugas",
                "View pinned messages and tasks"));
        pinnedBtn.setOnClickListener(v -> pinnedDialog());
        roomActions.addView(pinnedBtn);
        inner.addView(roomActions);
        noticeLine = Ui.muted(this, "", 12);
        noticeLine.setPadding(Ui.dp(this, 16), Ui.dp(this, 2), Ui.dp(this, 16), 0);
        noticeLine.setVisibility(View.GONE);
        inner.addView(noticeLine);
        membersLine = Ui.muted(this, "", 12);
        membersLine.setPadding(Ui.dp(this, 16), Ui.dp(this, 2), Ui.dp(this, 16), 0);
        inner.addView(membersLine);
        status = Ui.muted(this, "", 12);
        status.setPadding(Ui.dp(this, 16), Ui.dp(this, 2), Ui.dp(this, 16), Ui.dp(this, 4));
        status.setAccessibilityLiveRegion(View.ACCESSIBILITY_LIVE_REGION_POLITE);
        inner.addView(status);
        LinearLayout searchRow = Ui.row(this);
        searchRow.setPadding(Ui.dp(this, 16), 0, Ui.dp(this, 16), Ui.dp(this, 4));
        searchInput = new EditText(this);
        searchInput.setHint(t("Cari pesan di ruangan…", "Search messages in the room…"));
        searchInput.setContentDescription(t("Cari pesan Bridge", "Search Bridge messages"));
        searchInput.setSingleLine(true);
        Ui.input(searchInput);
        searchInput.addTextChangedListener(new android.text.TextWatcher() {
            public void beforeTextChanged(CharSequence s, int a, int b, int c) {}
            public void onTextChanged(CharSequence s, int a, int b, int c) {}
            public void afterTextChanged(android.text.Editable e) { render(); }
        });
        searchRow.addView(searchInput, new LinearLayout.LayoutParams(
                0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        inner.addView(searchRow);

        scroll = new ScrollView(this);
        messages = Ui.col(this);
        messages.setPadding(0, Ui.dp(this, 8), 0, Ui.dp(this, 16));
        scroll.setFillViewport(true);
        scroll.addView(messages);
        inner.addView(scroll, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f));

        quoteBar = Ui.muted(this, "", 13);
        quoteBar.setPadding(Ui.dp(this, 16), Ui.dp(this, 6), Ui.dp(this, 16), Ui.dp(this, 6));
        quoteBar.setMinHeight(Ui.dp(this, 48));
        quoteBar.setVisibility(View.GONE);
        quoteBar.setFocusable(true);
        Ui.roleButton(quoteBar);
        quoteBar.setOnClickListener(v -> clearQuote());
        inner.addView(quoteBar);

        LinearLayout compose = Ui.col(this);
        compose.setPadding(Ui.dp(this, 16), Ui.dp(this, 4), Ui.dp(this, 16), Ui.dp(this, 12));
        HorizontalScrollView mentionScroll = new HorizontalScrollView(this);
        mentionScroll.setHorizontalScrollBarEnabled(false);
        LinearLayout mentionRow = Ui.row(this);
        mentionRow.setId(View.generateViewId());
        mentionScroll.addView(mentionRow);
        mentionScroll.setTag("mentionRow");
        compose.addView(mentionScroll);
        LinearLayout inputRow = Ui.row(this);
        LinearLayout.LayoutParams irLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        irLp.setMargins(0, Ui.dp(this, 8), 0, 0);
        inputRow.setLayoutParams(irLp);
        input = new EditText(this);
        input.setHint(t("Tulis pesan… (@anggota)", "Message… (@member)"));
        input.setContentDescription(t("Kolom pesan Bridge", "Bridge message field"));
        Ui.input(input);
        input.setSingleLine(false);
        input.setMinLines(1);
        input.setMaxLines(5);
        inputRow.addView(input, new LinearLayout.LayoutParams(
                0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        Button send = Ui.button(this, t("Kirim", "Send"), true);
        Ui.setIconText(send, Ui.I_SEND, t("Kirim", "Send"));
        send.setOnClickListener(v -> doSend());
        inputRow.addView(send);
        compose.addView(inputRow);
        inner.addView(compose);
        setContentView(root);
        Ui.applyFonts(root);
        if (!Bridge.configured(this)) {
            status.setText(t("Bridge belum diatur. Buka Pengaturan > Muse Talk Bridge untuk mengisi URL Supabase dan kunci anon Anda sendiri. Teks saja, tanpa gambar/berkas. Multi-ruang aktif sesudah supabase-talk-bridge.sql dijalankan di Supabase Anda.",
                    "Bridge is not configured yet. Open Settings > Muse Talk Bridge to enter your own Supabase URL and anon key. Text only, no images/files. Multi-room activates after supabase-talk-bridge.sql is run in your Supabase."));
            render();
        } else {
            load(true);
        }
        pollTick = new Runnable() {
            @Override public void run() {
                if (Bridge.configured(BridgeActivity.this) && !busy) load(false);
                ui.postDelayed(this, 8000);
            }
        };
        ui.postDelayed(pollTick, 8000);
    }

    @Override protected void onDestroy() {
        if (pollTick != null) ui.removeCallbacks(pollTick);
        super.onDestroy();
    }

    private void load(boolean announce) {
        if (busy) return;
        busy = true;
        if (announce) status.setText(t("Memuat ruangan Bridge…", "Loading Bridge room…"));
        String room = currentRoom;
        new Thread(() -> {
            // Muat ulang manual juga mendeteksi ulang mode, agar
            // sesudah SQL migrasi dijalankan mode langsung naik.
            Bridge.Result r = Bridge.loadRoom(this, room, announce);
            ui.post(() -> {
                busy = false;
                applyResult(r, announce);
            });
        }).start();
    }

    private void applyResult(Bridge.Result r, boolean announce) {
        if (!r.error.isEmpty()) { status.setText(r.error); return; }
        bridgeMode = r.mode;
        bridgeRooms = r.rooms;
        if (r.room != null && Bridge.slugOk(r.room)
                && !r.room.equals(currentRoom)) {
            currentRoom = r.room;
            Store.setSetting(this, "bridge_room", currentRoom);
            clearQuote();
            try {
                lastReadIdAtOpen = Long.parseLong(Store.setting(this,
                        "bridge_last_read_" + currentRoom, "0"));
            } catch (Exception ignored) { lastReadIdAtOpen = 0; }
        }
        if (noticeLine != null) {
            noticeLine.setText(r.notice == null ? "" : r.notice);
            noticeLine.setVisibility(r.notice == null || r.notice.isEmpty()
                    ? View.GONE : View.VISIBLE);
        }
        if (r.doc == null) {
            // Hanya mode dokumen lama: dokumen belum dibuat di server.
            status.setText(t("Dokumen ruangan belum ada di server. Ketuk muat ulang untuk membuatnya sebagai pemilik ruangan.",
                    "The room document does not exist on the server yet. Tap reload to create it as room owner."));
            new Thread(() -> {
                Bridge.Result w = Bridge.write(this, null, null, null);
                ui.post(() -> {
                    if (!w.error.isEmpty()) status.setText(w.error);
                    else { doc = w.doc; status.setText(""); render(); }
                });
            }).start();
            return;
        }
        boolean firstDoc = doc == null;
        doc = r.doc;
        // Polling tanpa perubahan tidak menggambar ulang daftar pesan
        // (agar posisi baca tidak terlempar ke bawah tiap 8 detik);
        // chip ruangan tetap diperbarui.
        if (announce || firstDoc || !r.unchanged) render();
        else renderRoomChips();
        if (announce) status.setText("");
    }

    /** Jalankan operasi Bridge di latar, tampilkan hasilnya. */
    private interface BridgeOp { Bridge.Result run(); }
    private void runOp(String busyText, BridgeOp op) {
        if (busy) return;
        if (!Bridge.configured(this)) {
            toast(t("Atur Bridge dulu di Pengaturan", "Set up Bridge in Settings first"));
            return;
        }
        busy = true;
        if (busyText != null) status.setText(busyText);
        new Thread(() -> {
            Bridge.Result r = op.run();
            ui.post(() -> {
                busy = false;
                applyResult(r, true);
            });
        }).start();
    }

    private void doSend() {
        String text = input.getText().toString().trim();
        if (text.isEmpty() || busy) return;
        if (!Bridge.configured(this)) {
            toast(t("Atur Bridge dulu di Pengaturan", "Set up Bridge in Settings first"));
            return;
        }
        busy = true;
        status.setText(t("Mengirim ke ruangan Bridge…", "Sending to the Bridge room…"));
        long replyTo = replyToId;
        String room = currentRoom;
        new Thread(() -> {
            Bridge.Result r = Bridge.send(this, room, text, replyTo);
            ui.post(() -> {
                busy = false;
                if (!r.error.isEmpty()) { status.setText(r.error); return; }
                input.setText("");
                clearQuote();
                applyResult(r, true);
            });
        }).start();
    }

    private void clearQuote() {
        replyToId = 0;
        replyToLabel = "";
        if (quoteBar != null) quoteBar.setVisibility(View.GONE);
    }
    private void setQuote(JSONObject m) {
        replyToId = m.optLong("id", 0);
        replyToLabel = m.optString("from", "?") + ": "
                + m.optString("text", "").replace("\n", " ");
        if (replyToLabel.length() > 90) replyToLabel = replyToLabel.substring(0, 90) + "…";
        quoteBar.setText(t("Membalas ", "Replying to ") + replyToLabel
                + t("  (ketuk untuk batal)", "  (tap to cancel)"));
        quoteBar.setContentDescription(t("Membalas ", "Replying to ") + replyToLabel
                + t(". Ketuk untuk membatalkan kutipan.", ". Tap to cancel the quote."));
        quoteBar.setVisibility(View.VISIBLE);
        input.requestFocus();
    }

    private String timeLabel(String iso) {
        try {
            SimpleDateFormat in = new SimpleDateFormat(
                    "yyyy-MM-dd'T'HH:mm:ss.SSS'Z'", Locale.US);
            in.setTimeZone(TimeZone.getTimeZone("UTC"));
            Date d = in.parse(iso);
            if (d == null) return "";
            return new SimpleDateFormat(Store.en(this) ? "HH:mm" : "HH.mm",
                    Locale.US).format(d);
        } catch (Exception e) { return ""; }
    }
    private long isoMillis(String iso) {
        try {
            SimpleDateFormat in = new SimpleDateFormat(
                    "yyyy-MM-dd'T'HH:mm:ss.SSS'Z'", Locale.US);
            in.setTimeZone(TimeZone.getTimeZone("UTC"));
            Date d = in.parse(iso);
            return d == null ? 0 : d.getTime();
        } catch (Exception e) { return 0; }
    }

    private void render() {
        if (messages == null) return;
        messages.removeAllViews();
        if (doc == null) {
            renderRoomChips();
            messages.addView(Ui.emptyState(this, Ui.I_COMMENTS,
                    t("Ruangan Bridge belum termuat", "Bridge room not loaded yet"),
                    Bridge.configured(this)
                            ? t("Menunggu data dari Supabase Anda.", "Waiting for data from your Supabase.")
                            : t("Atur URL Supabase dan kunci anon di Pengaturan.", "Set the Supabase URL and anon key in Settings."),
                    null, null));
            return;
        }
        renderRoomChips();
        // Anggota + chip sebutan.
        JSONArray members = doc.optJSONArray("members");
        StringBuilder mb = new StringBuilder();
        List<String> memberNames = new ArrayList<>();
        long now = System.currentTimeMillis();
        for (int i = 0; members != null && i < members.length(); i++) {
            JSONObject m = members.optJSONObject(i);
            if (m == null || m.optString("name", "").isEmpty()) continue;
            String name = m.optString("name");
            if (!m.optBoolean("kicked", false)) memberNames.add(name);
            long seen = isoMillis(m.optString("lastSeen", ""));
            boolean online = seen > 0 && now - seen < 90_000;
            if (mb.length() > 0) mb.append(" · ");
            mb.append(name);
            if (m.optBoolean("protected", false)) mb.append(" 🛡");
            if (m.optBoolean("kicked", false))
                mb.append(t(" (dikeluarkan)", " (removed)"));
            else
                mb.append(online
                        ? t(" (online)", " (online)")
                        : seen > 0 ? t(" (terakhir ", " (last seen ") + timeLabel(m.optString("lastSeen")) + ")"
                        : "");
        }
        membersLine.setText(t("Anggota: ", "Members: ") + mb);
        View mentionScroll = findMentionScroll();
        if (mentionScroll instanceof HorizontalScrollView) {
            LinearLayout row = (LinearLayout) ((HorizontalScrollView) mentionScroll).getChildAt(0);
            row.removeAllViews();
            for (String name : memberNames) {
                if (name.equals(Bridge.displayName(this))) continue;
                Button chip = Ui.chipButton(this, "@" + name, false);
                chip.setContentDescription(t("Sebut ", "Mention ") + name);
                chip.setOnClickListener(v -> {
                    String cur = input.getText().toString();
                    input.setText((cur.isEmpty() || cur.endsWith(" ") ? cur : cur + " ")
                            + "@" + name + " ");
                    input.setSelection(input.getText().length());
                    input.requestFocus();
                });
                row.addView(chip);
            }
        }
        String query = searchInput == null ? ""
                : searchInput.getText().toString().trim().toLowerCase(Locale.US);
        List<JSONObject> visible = Bridge.visibleMessages(doc, currentRoom);
        if (bridgeMode == Bridge.MODE_MT && query.isEmpty() && !visible.isEmpty()) {
            Button older = Ui.chipButton(this,
                    t("Muat pesan lebih lama", "Load older messages"), false);
            older.setContentDescription(t("Muat 200 pesan lebih lama dari server",
                    "Load 200 older messages from the server"));
            String room = currentRoom;
            older.setOnClickListener(v -> runOp(
                    t("Memuat pesan lama…", "Loading older messages…"),
                    () -> Bridge.loadOlder(this, room)));
            LinearLayout olderRow = Ui.row(this);
            olderRow.setGravity(android.view.Gravity.CENTER);
            olderRow.addView(older);
            messages.addView(olderRow);
        }
        java.util.Map<Long, JSONObject> byId = new java.util.HashMap<>();
        for (JSONObject m : visible) byId.put(m.optLong("id", 0), m);
        boolean dividerShown = false;
        long maxId = 0;
        int shown = 0;
        for (JSONObject m : visible) {
            maxId = Math.max(maxId, m.optLong("id", 0));
            if (!query.isEmpty()
                    && !(m.optString("text", "").toLowerCase(Locale.US).contains(query)
                    || m.optString("from", "").toLowerCase(Locale.US).contains(query)))
                continue;
            if (!dividerShown && lastReadIdAtOpen > 0
                    && m.optLong("id", 0) > lastReadIdAtOpen && query.isEmpty()) {
                dividerShown = true;
                TextView div = Ui.muted(this, "— " + t("pesan baru", "new messages") + " —", 12);
                div.setGravity(android.view.Gravity.CENTER);
                div.setPadding(Ui.dp(this, 16), Ui.dp(this, 8), Ui.dp(this, 16), Ui.dp(this, 8));
                messages.addView(div);
            }
            shown++;
            messages.addView(bubble(m, byId));
        }
        if (shown == 0) {
            messages.addView(Ui.emptyState(this, Ui.I_COMMENTS,
                    query.isEmpty() ? t("Ruangan masih kosong", "The room is empty")
                            : t("Tidak ada hasil", "No results"),
                    query.isEmpty()
                            ? t("Kirim pesan pertama ke ruangan bersama ini.", "Send the first message to this shared room.")
                            : t("Tidak ada pesan yang cocok dengan pencarian.", "No messages match the search."),
                    null, null));
        }
        if (maxId > 0) {
            Store.setSetting(this, "bridge_last_read_" + currentRoom,
                    String.valueOf(maxId));
            if (Bridge.DEFAULT_ROOM.equals(currentRoom))
                Store.setSetting(this, "bridge_last_read_id", String.valueOf(maxId));
        }
        scroll.post(() -> scroll.fullScroll(View.FOCUS_DOWN));
    }

    private View findMentionScroll() {
        // Cari HorizontalScrollView bertanda mentionRow di pohon tampilan.
        return findByTag(getWindow().getDecorView(), "mentionRow");
    }
    private View findByTag(View v, String tag) {
        if (tag.equals(v.getTag())) return v;
        if (v instanceof ViewGroup) {
            ViewGroup g = (ViewGroup) v;
            for (int i = 0; i < g.getChildCount(); i++) {
                View found = findByTag(g.getChildAt(i), tag);
                if (found != null) return found;
            }
        }
        return null;
    }

    private View bubble(JSONObject m, java.util.Map<Long, JSONObject> byId) {
        String from = m.optString("from", "?");
        boolean own = from.equals(Bridge.displayName(this));
        LinearLayout wrap = Ui.col(this);
        wrap.setGravity(own ? android.view.Gravity.END : android.view.Gravity.START);
        LinearLayout.LayoutParams wrapLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        wrapLp.setMargins(Ui.dp(this, 16), Ui.dp(this, 3), Ui.dp(this, 16), Ui.dp(this, 3));
        wrap.setLayoutParams(wrapLp);
        LinearLayout c = Ui.col(this);
        c.setBackground(Ui.bubbleDrawable(this, own));
        c.setPadding(Ui.dp(this, 12), Ui.dp(this, 8), Ui.dp(this, 12), Ui.dp(this, 8));
        c.setLayoutParams(new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        int textMax = Ui.dp(this, Features.bubbleMaxWidthDp(Ui.screenWidthDp(this)) - 24);
        LinearLayout head = Ui.row(this);
        TextView name = Ui.text(this, from, 13, true);
        name.setSingleLine(true);
        name.setEllipsize(android.text.TextUtils.TruncateAt.END);
        name.setMaxWidth(Ui.dp(this, 180));
        head.addView(name);
        head.addView(Ui.muted(this, "  " + timeLabel(m.optString("ts", "")), 11));
        c.addView(head);
        JSONObject quoted = m.optLong("replyTo", 0) > 0 ? byId.get(m.optLong("replyTo")) : null;
        if (quoted != null) {
            String q = quoted.optString("from", "?") + ": "
                    + quoted.optString("text", "").replace("\n", " ");
            if (q.length() > 110) q = q.substring(0, 110) + "…";
            TextView quote = Ui.muted(this, "↩ " + q, 12);
            quote.setMaxWidth(textMax);
            quote.setPadding(0, Ui.dp(this, 2), 0, Ui.dp(this, 2));
            c.addView(quote);
        }
        TextView body = Ui.text(this, m.optBoolean("deleted", false)
                ? t("(pesan ditarik)", "(message withdrawn)")
                : m.optString("text", ""), 15, false);
        body.setTextIsSelectable(true);
        body.setMaxWidth(textMax);
        body.setPadding(0, Ui.dp(this, 2), 0, 0);
        c.addView(body);
        StringBuilder badge = new StringBuilder();
        if (m.optBoolean("pinned", false))
            badge.append(t("📌 Terpin", "📌 Pinned"));
        String task = m.optString("task", "");
        if ("open".equals(task)) {
            if (badge.length() > 0) badge.append("  ·  ");
            badge.append(t("☐ Tugas", "☐ Task"));
        } else if ("done".equals(task)) {
            if (badge.length() > 0) badge.append("  ·  ");
            badge.append(t("☑ Tugas selesai", "☑ Task done"));
        }
        String attName = m.optString("attachmentName", "");
        if (!attName.isEmpty()) {
            if (badge.length() > 0) badge.append("  ·  ");
            badge.append(t("📎 Lampiran: ", "📎 Attachment: ")).append(attName)
                    .append(t(" (unggah/unduh berkas belum ada di Remuse)",
                            " (file upload/download is not in Remuse yet)"));
        }
        if (badge.length() > 0) {
            TextView bv = Ui.muted(this, badge.toString(), 12);
            bv.setMaxWidth(textMax);
            bv.setPadding(0, Ui.dp(this, 4), 0, 0);
            c.addView(bv);
        }
        JSONObject reactions = m.optJSONObject("reactions");
        if (reactions != null && reactions.length() > 0) {
            StringBuilder rb = new StringBuilder();
            java.util.Iterator<String> keys = reactions.keys();
            while (keys.hasNext()) {
                String emoji = keys.next();
                JSONArray users = reactions.optJSONArray(emoji);
                int n = users == null ? 0 : users.length();
                if (n == 0) continue;
                if (rb.length() > 0) rb.append("  ");
                rb.append(emoji).append(" ").append(n);
            }
            if (rb.length() > 0) {
                TextView rv = Ui.muted(this, rb.toString(), 13);
                rv.setPadding(0, Ui.dp(this, 4), 0, 0);
                c.addView(rv);
            }
        }
        wrap.addView(c);
        LinearLayout actions = Ui.row(this);
        actions.setGravity(own ? android.view.Gravity.END : android.view.Gravity.START);
        final String key = Bridge.messageKey(m);
        final String text = m.optString("text", "");
        Button react = Ui.smallIconButton(this, Ui.I_BELL,
                t("Beri reaksi emoji", "React with emoji"), false);
        react.setOnClickListener(v -> Ui.dialog(this)
                .setTitle(t("Reaksi", "Reaction"))
                .setItems(EMOJIS, (d, which) -> toggleReaction(key, EMOJIS[which]))
                .show());
        actions.addView(react);
        Button reply = Ui.smallIconButton(this, Ui.I_COMMENTS,
                t("Balas dengan kutipan", "Reply with quote"), false);
        reply.setOnClickListener(v -> setQuote(m));
        actions.addView(reply);
        Button copy = Ui.smallIconButton(this, Ui.I_COPY,
                t("Salin pesan", "Copy message"), false);
        copy.setOnClickListener(v -> {
            ClipboardManager cm = (ClipboardManager) getSystemService(CLIPBOARD_SERVICE);
            if (cm != null) cm.setPrimaryClip(ClipData.newPlainText("Muse Talk Bridge", text));
            toast(t("Pesan disalin", "Message copied"));
        });
        actions.addView(copy);
        if (bridgeMode == Bridge.MODE_MT && !m.optBoolean("deleted", false)) {
            String room = currentRoom;
            Button pin = Ui.smallIconButton(this, Ui.I_PIN,
                    m.optBoolean("pinned", false)
                            ? t("Lepas pin pesan", "Unpin message")
                            : t("Pin pesan", "Pin message"), false);
            pin.setOnClickListener(v -> runOp(null,
                    () -> Bridge.mtMessageAction(this, room, key, "pin")));
            actions.addView(pin);
            Button taskBtn = Ui.smallIconButton(this, Ui.I_CHECK,
                    t("Tugas: jadikan tugas / selesai / lepas",
                            "Task: make task / done / clear"), false);
            taskBtn.setOnClickListener(v -> runOp(null,
                    () -> Bridge.mtMessageAction(this, room, key, "task")));
            actions.addView(taskBtn);
            if (own) {
                Button del = Ui.smallIconButton(this, Ui.I_TRASH,
                        t("Tarik pesan ini", "Withdraw this message"), false);
                del.setOnClickListener(v -> Ui.dialog(this)
                        .setTitle(t("Tarik pesan?", "Withdraw message?"))
                        .setMessage(t("Pesan menjadi tanda terhapus (tombstone) untuk semua anggota. Isi dikosongkan di server.",
                                "The message becomes a tombstone for all members. Its content is cleared on the server."))
                        .setPositiveButton(t("Tarik", "Withdraw"), (d, w) -> runOp(null,
                                () -> Bridge.mtMessageAction(this, room, key, "delete")))
                        .setNegativeButton(t("Batal", "Cancel"), null)
                        .show());
                actions.addView(del);
            }
        }
        if (!own && !text.isEmpty()) {
            Button account = Ui.smallIconButton(this, Ui.I_BOLT,
                    t("Minta akun Remuse membalas di ruangan ini",
                            "Ask a Remuse account to reply in this room"), true);
            account.setOnClickListener(v -> askAccountReply(m));
            actions.addView(account);
        }
        wrap.addView(actions);
        return wrap;
    }

    private void toggleReaction(String key, String emoji) {
        String room = currentRoom;
        runOp(null, () -> Bridge.toggleReaction(this, room, key, emoji));
    }

    /** Akun Remuse membalas pesan Bridge lewat job Talk; balasan diposting kembali. */
    private void askAccountReply(JSONObject m) {
        List<Integer> slots = new ArrayList<>();
        List<String> labels = new ArrayList<>();
        for (int slot = 1; slot <= Store.SLOT_TOTAL; slot++) {
            if (!Store.slotUsed(this, slot)) continue;
            slots.add(slot);
            labels.add(Store.displayName(this, slot));
        }
        if (slots.isEmpty()) {
            toast(t("Belum ada akun tertaut", "No linked accounts yet"));
            return;
        }
        Ui.dialog(this)
                .setTitle(t("Akun yang membalas", "Account that replies"))
                .setItems(labels.toArray(new String[0]), (d, which) -> {
                    int slot = slots.get(which);
                    String prompt = "[Muse Talk Bridge · " + m.optString("from", "?")
                            + "] " + m.optString("text", "");
                    JSONObject extra = new JSONObject();
                    try {
                        extra.put("room", "bridge");
                        extra.put("bridge", true);
                        extra.put("bridgeReplyTo", m.optLong("id", 0));
                        extra.put("bridgeRoom", currentRoom);
                    } catch (Exception ignored) {}
                    String jobId = Jobs.start(this, "talk", prompt,
                            java.util.Collections.singletonList(slot), extra);
                    if (jobId == null) {
                        toast(t("Antrean proses penuh. Tunggu proses berjalan selesai, lalu coba lagi.",
                                "Process queue is full. Wait for the running process, then try again."));
                        return;
                    }
                    status.setText(t("Meminta ", "Asking ") + Store.displayName(this, slot)
                            + t(" membalas… balasan masuk ke ruangan ini.",
                                    " to reply… the reply will land in this room."));
                }).show();
    }

    // ---- Multi-ruang (item 17): chip + dialog ruangan ----

    private void renderRoomChips() {
        if (roomRow == null) return;
        roomRow.removeAllViews();
        if (bridgeMode != Bridge.MODE_MT || bridgeRooms == null) {
            String title = doc == null ? "Muse Talk"
                    : doc.optString("roomName", "Muse Talk");
            Button chip = Ui.chipButton(this, title, true);
            chip.setContentDescription(t("Ruangan ", "Room ") + title
                    + t(", mode dokumen lama satu ruangan",
                            ", legacy document mode, one room"));
            roomRow.addView(chip);
            return;
        }
        for (int i = 0; i < bridgeRooms.length(); i++) {
            JSONObject room = bridgeRooms.optJSONObject(i);
            if (room == null) continue;
            String slug = room.optString("slug", "");
            if (!Bridge.slugOk(slug)) continue;
            boolean active = slug.equals(currentRoom);
            Button chip = Ui.chipButton(this,
                    room.optString("title", slug), active);
            chip.setContentDescription(t("Buka ruangan ", "Open room ")
                    + room.optString("title", slug));
            chip.setOnClickListener(v -> {
                if (slug.equals(currentRoom) || busy) return;
                currentRoom = slug;
                Store.setSetting(this, "bridge_room", slug);
                clearQuote();
                doc = null;
                render();
                load(true);
            });
            roomRow.addView(chip);
        }
    }

    private EditText dialogField(LinearLayout form, String label, String hint) {
        TextView l = Ui.muted(this, label, 13);
        l.setPadding(0, Ui.dp(this, 8), 0, Ui.dp(this, 2));
        form.addView(l);
        EditText e = new EditText(this);
        e.setHint(hint);
        e.setSingleLine(true);
        e.setContentDescription(label);
        Ui.input(e);
        form.addView(e);
        return e;
    }

    private void migrationHintDialog(String actionId, String actionEn) {
        Ui.dialog(this)
                .setTitle(t(actionId, actionEn))
                .setMessage(t("Fitur ini perlu mode multi-ruang (mt_*). Server Anda masih mode dokumen lama — ruangan sekarang tetap jalan persis seperti sebelumnya.\n\nLangkah migrasi:\n1. Buka proyek Supabase Anda > SQL Editor > New query.\n2. Tempel seluruh isi file supabase-talk-bridge.sql dari repo Remuse, lalu Run (aman diulang; pesan lama ikut pindah ke ruangan \"umum\", dokumen lama tidak dihapus).\n3. Kembali ke sini dan ketuk muat ulang.\n\nSesudah migrasi semua klien Bridge harus versi baru; klien lama yang masih menulis dokumen lama membuat ruangan terbelah.",
                        "This feature needs multi-room mode (mt_*). Your server is still in legacy document mode — the current room keeps working exactly as before.\n\nMigration steps:\n1. Open your Supabase project > SQL Editor > New query.\n2. Paste the whole supabase-talk-bridge.sql file from the Remuse repo, then Run (safe to re-run; old messages move to the \"umum\" room, the legacy document is not deleted).\n3. Come back here and tap reload.\n\nAfter migration every Bridge client must be the new version; an old client still writing the legacy document splits the room."))
                .setPositiveButton(t("Mengerti", "Got it"), null)
                .show();
    }

    private void createRoomDialog() {
        if (bridgeMode != Bridge.MODE_MT) {
            migrationHintDialog("Buat ruangan", "Create room");
            return;
        }
        LinearLayout form = Ui.col(this);
        EditText name = dialogField(form, t("Nama ruangan baru", "New room name"),
                t("mis. Proyek Website", "e.g. Website Project"));
        form.addView(Ui.muted(this, t(
                "Ruangan dibuat di server Supabase Anda sendiri. Undangan berisi URL server + kode ruangan; kunci anon tetap harus dibagikan terpisah dan adalah kunci ruangan penuh.",
                "The room is created on your own Supabase server. The invite carries the server URL + room code; the anon key must still be shared separately and is a full room key."), 12));
        Ui.dialog(this)
                .setTitle(t("Buat ruangan", "Create room"))
                .setView(form)
                .setPositiveButton(t("Buat", "Create"), (d, w) -> {
                    String title = name.getText().toString().trim();
                    if (title.isEmpty()) {
                        toast(t("Nama ruangan kosong", "Room name is empty"));
                        return;
                    }
                    runOp(t("Membuat ruangan…", "Creating room…"),
                            () -> Bridge.createRoom(this, title));
                })
                .setNegativeButton(t("Batal", "Cancel"), null)
                .show();
    }

    private void joinRoomDialog() {
        if (bridgeMode != Bridge.MODE_MT) {
            migrationHintDialog("Gabung ruangan", "Join room");
            return;
        }
        LinearLayout form = Ui.col(this);
        EditText slug = dialogField(form, t("Kode ruangan", "Room code"),
                t("dari undangan, mis. proyek-website", "from the invite, e.g. website-project"));
        EditText code = dialogField(form, t("Kode undangan", "Invite code"),
                t("dari undangan", "from the invite"));
        form.addView(Ui.muted(this, t(
                "Jujur: kode undangan dicek di aplikasi dan hanya pengaman sosial. Kunci keamanan sebenarnya adalah kunci anon server ini — siapa pun pemegangnya bisa masuk semua ruangan.",
                "Honestly: the invite code is checked in the app and is only a social guard. The real security key is this server's anon key — anyone holding it can enter every room."), 12));
        Ui.dialog(this)
                .setTitle(t("Gabung ruangan", "Join room"))
                .setView(form)
                .setPositiveButton(t("Gabung", "Join"), (d, w) -> runOp(
                        t("Bergabung…", "Joining…"),
                        () -> Bridge.joinRoom(this,
                                slug.getText().toString(), code.getText().toString())))
                .setNegativeButton(t("Batal", "Cancel"), null)
                .show();
    }

    private void inviteDialog() {
        if (bridgeMode != Bridge.MODE_MT) {
            migrationHintDialog("Undangan ruangan", "Room invite");
            return;
        }
        String invite = Bridge.inviteText(this, doc, currentRoom);
        Ui.dialog(this)
                .setTitle(t("Undangan ruangan", "Room invite"))
                .setMessage(invite)
                .setPositiveButton(t("Salin undangan", "Copy invite"), (d, w) -> {
                    ClipboardManager cm = (ClipboardManager)
                            getSystemService(CLIPBOARD_SERVICE);
                    if (cm != null)
                        cm.setPrimaryClip(ClipData.newPlainText(
                                "Undangan Muse Talk Bridge", invite));
                    toast(t("Undangan disalin. Ingat: kunci anon = kunci ruangan penuh.",
                            "Invite copied. Remember: the anon key is a full room key."));
                })
                .setNeutralButton(t("Ganti kode undangan", "Rotate invite code"),
                        (d, w) -> {
                            String room = currentRoom;
                            runOp(null, () -> Bridge.rotateInvite(this, room));
                        })
                .setNegativeButton(t("Tutup", "Close"), null)
                .show();
    }

    private void membersDialog() {
        if (bridgeMode != Bridge.MODE_MT) {
            migrationHintDialog("Anggota ruangan", "Room members");
            return;
        }
        JSONArray members = doc == null ? null : doc.optJSONArray("members");
        List<String> names = new ArrayList<>();
        List<String> labels = new ArrayList<>();
        String me = Bridge.displayName(this);
        for (int i = 0; members != null && i < members.length(); i++) {
            JSONObject m = members.optJSONObject(i);
            if (m == null || m.optString("name", "").isEmpty()) continue;
            String name = m.optString("name");
            names.add(name);
            StringBuilder label = new StringBuilder(name);
            if (name.equals(me)) label.append(t(" (Anda)", " (you)"));
            if (m.optBoolean("protected", false))
                label.append(t(" · dilindungi 🛡", " · protected 🛡"));
            if (m.optBoolean("kicked", false))
                label.append(t(" · dikeluarkan", " · removed"));
            labels.add(label.toString());
        }
        if (names.isEmpty()) {
            toast(t("Belum ada anggota terbaca", "No members loaded yet"));
            return;
        }
        Ui.dialog(this)
                .setTitle(t("Anggota ruangan", "Room members"))
                .setItems(labels.toArray(new String[0]), (d, which) -> {
                    String name = names.get(which);
                    JSONObject target = null;
                    for (int i = 0; members != null && i < members.length(); i++) {
                        JSONObject m = members.optJSONObject(i);
                        if (m != null && name.equals(m.optString("name", "")))
                            target = m;
                    }
                    boolean kicked = target != null && target.optBoolean("kicked", false);
                    boolean prot = target != null && target.optBoolean("protected", false);
                    List<String> actions = new ArrayList<>();
                    List<String> codes = new ArrayList<>();
                    if (name.equals(me) && !prot) {
                        actions.add(t("Lindungi nama saya 🛡", "Protect my name 🛡"));
                        codes.add("protect");
                    }
                    if (!name.equals(me) && !kicked) {
                        actions.add(t("Keluarkan dari ruangan (kick)",
                                "Remove from room (kick)"));
                        codes.add("kick");
                    }
                    if (!name.equals(me) && kicked) {
                        actions.add(t("Izinkan masuk lagi", "Allow back in"));
                        codes.add("unkick");
                    }
                    if (actions.isEmpty()) {
                        toast(prot
                                ? t("Nama dilindungi: tidak bisa di-kick lewat aplikasi.",
                                        "Protected name: cannot be kicked from the app.")
                                : t("Tidak ada aksi untuk anggota ini.",
                                        "No actions for this member."));
                        return;
                    }
                    String room = currentRoom;
                    Ui.dialog(this)
                            .setTitle(name)
                            .setMessage(t("Jujur: kick adalah pengaman sosial di aplikasi yang jujur — kunci anon tetap kunci ruangan penuh. Nama dilindungi ditolak database untuk di-kick.",
                                    "Honestly: kick is a social guard in honest apps — the anon key is still a full room key. Protected names are refused kick by the database."))
                            .setItems(actions.toArray(new String[0]), (d2, w2) ->
                                    runOp(null, () -> Bridge.memberAction(
                                            this, room, name, codes.get(w2))))
                            .show();
                })
                .show();
    }

    private void pinnedDialog() {
        if (bridgeMode != Bridge.MODE_MT) {
            migrationHintDialog("Pin & tugas", "Pins & tasks");
            return;
        }
        List<JSONObject> visible = Bridge.visibleMessages(doc, currentRoom);
        StringBuilder sb = new StringBuilder();
        for (JSONObject m : visible) {
            boolean pinned = m.optBoolean("pinned", false);
            String task = m.optString("task", "");
            if (!pinned && task.isEmpty()) continue;
            if (sb.length() > 0) sb.append("\n\n");
            if (pinned) sb.append("📌 ");
            if ("open".equals(task)) sb.append("☐ ");
            else if ("done".equals(task)) sb.append("☑ ");
            sb.append(m.optString("from", "?")).append(": ")
                    .append(m.optBoolean("deleted", false)
                            ? t("(pesan ditarik)", "(message withdrawn)")
                            : m.optString("text", ""));
        }
        Ui.dialog(this)
                .setTitle(t("Pin & tugas ruangan ini", "Pins & tasks in this room"))
                .setMessage(sb.length() == 0
                        ? t("Belum ada pesan terpin atau tugas. Gunakan tombol pin/centang pada pesan.",
                                "No pinned messages or tasks yet. Use the pin/check buttons on a message.")
                        : sb.toString())
                .setPositiveButton(t("Tutup", "Close"), null)
                .show();
    }
}
