package id.remuse.app;

import android.content.Context;
import org.json.JSONArray;
import org.json.JSONObject;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Date;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.TimeZone;
import java.util.UUID;

/**
 * Klien Muse Talk Bridge: ruangan bersama di Supabase milik pengguna
 * sendiri. Format dokumen museBridge kompatibel dengan repo
 * fnatyx/musetalk-bridge (MIT) — perilaku/format dipelajari, kode
 * tidak disalin. Kunci anon tersimpan terenkripsi Keystore
 * (Extras.secret), tidak ikut ekspor; kunci service-role ditolak.
 *
 * Paket v1.1.3 item 17+18: dua mode server, SATU mode aktif per
 * server, tidak pernah dicampur (mencampur = ruangan terbelah):
 *  - Mode dokumen lama: tabel app_data kunci museBridge, satu
 *    ruangan, tulis baca-gabung-verifikasi berulang (union per cid +
 *    anggota), refresh hemat RPC fingerprint. Persis perilaku lama.
 *  - Mode mt_*: tabel per pesan (mt_rooms/mt_members/mt_messages/
 *    mt_reactions) sesudah pengguna menjalankan
 *    supabase-talk-bridge.sql di proyek Supabase-nya. Multi-ruang
 *    dinamis, delta sync (fingerprint RPC + pesan berubah saja),
 *    presence lewat mt_members.last_seen_at, pin, tugas sederhana,
 *    tombstone hapus, kick, nama dilindungi, undangan per ruangan.
 * Mode dideteksi dengan probe mt_rooms: 200 = mt_*, 404/PGRST205 =
 * dokumen lama. Hasil mt_* disintesis ke bentuk dokumen lama
 * (members/messages/reactions) agar tampilan lama tidak berubah.
 *
 * Batas jujur: teks saja (kolom attachment disiapkan, unggah berkas
 * belum ada; nama lampiran dari klien lain hanya ditampilkan),
 * polling berkala, kunci anon = kunci ruangan penuh (siapa pun
 * pemegang URL + kunci anon bisa baca/tulis dan menyamar; kode
 * undangan/kick/nama dilindungi adalah pengaman sosial, bukan
 * autentikasi — kecuali kick atas nama dilindungi ditolak trigger
 * database).
 */
public final class Bridge {
    private Bridge() {}
    static final String DOC_KEY = "museBridge";
    private static String cachedHash = null;
    private static String cachedJson = null;

    static String baseUrl(Context c) {
        String u = Store.setting(c, "bridge_url", "").trim();
        while (u.endsWith("/")) u = u.substring(0, u.length() - 1);
        return u;
    }
    static String displayName(Context c) {
        String n = Store.setting(c, "bridge_name", "").trim();
        return n.isEmpty() ? "Remuse" : n;
    }
    static boolean configured(Context c) {
        return Features.httpsUrlOk(baseUrl(c))
                && Features.bridgeKeyKind(Extras.secret(c, "bridge_anon")) == 1;
    }

    private static HttpURLConnection conn(Context c, String path, String method)
            throws Exception {
        HttpURLConnection conn = (HttpURLConnection)
                new URL(baseUrl(c) + path).openConnection();
        conn.setConnectTimeout(15000);
        conn.setReadTimeout(30000);
        conn.setRequestMethod(method);
        conn.setInstanceFollowRedirects(false);
        String key = Extras.secret(c, "bridge_anon");
        conn.setRequestProperty("apikey", key);
        conn.setRequestProperty("Authorization", "Bearer " + key);
        conn.setRequestProperty("Content-Type", "application/json; charset=utf-8");
        conn.setRequestProperty("User-Agent", "RemusePro");
        return conn;
    }
    private static String readCapped(InputStream in, int cap) throws Exception {
        java.io.ByteArrayOutputStream bos = new java.io.ByteArrayOutputStream();
        byte[] buf = new byte[16384];
        int n;
        while ((n = in.read(buf)) > 0) {
            if (bos.size() + n > cap) return null;
            bos.write(buf, 0, n);
        }
        return bos.toString(StandardCharsets.UTF_8.name());
    }
    private static String errorText(Context c, int code, String body) {
        if (code == 401 || code == 403)
            return Store.t(c, "Kunci anon ditolak server. Salin ulang kunci anon dari Project Settings > API.",
                    "Anon key refused by the server. Copy the anon key again from Project Settings > API.");
        if (code == 404 || (body != null && (body.contains("app_data") || body.contains("PGRST205"))))
            return Store.t(c, "Tabel app_data belum ada. Jalankan SQL setup Bridge di Supabase dulu.",
                    "Table app_data is missing. Run the Bridge setup SQL in Supabase first.");
        return Store.t(c, "Server Supabase mengembalikan error ", "Supabase server returned error ") + code + ".";
    }

    static final int MODE_DOC = 0;
    static final int MODE_MT = 1;
    static final String DEFAULT_ROOM = "umum";

    static final class Result {
        JSONObject doc; String error = ""; boolean unchanged = false;
        int mode = MODE_DOC;
        String room = DEFAULT_ROOM;
        JSONArray rooms;      // [{slug,title,invite_code}] mode mt_*; null mode dokumen
        String notice = "";   // pemberitahuan jujur untuk UI (mis. belum migrasi)
        boolean kicked = false;
    }

    private static String fingerprint(Context c) {
        try {
            HttpURLConnection conn = conn(c, "/rest/v1/rpc/muse_bridge_fingerprint", "POST");
            conn.setDoOutput(true);
            byte[] data = ("{\"doc_key\":\"" + DOC_KEY + "\"}").getBytes(StandardCharsets.UTF_8);
            try (OutputStream out = conn.getOutputStream()) { out.write(data); }
            if (conn.getResponseCode() != 200) return null;
            String body = readCapped(conn.getInputStream(), 65536);
            JSONArray rows = new JSONArray(body == null ? "[]" : body);
            if (rows.length() == 0) return null;
            String h = rows.optJSONObject(0) == null ? ""
                    : rows.optJSONObject(0).optString("doc_hash", "");
            return h.isEmpty() ? null : h;
        } catch (Exception e) { return null; }
    }

    /** Baca dokumen; unchanged=true bila fingerprint sama dengan cache. */
    static Result fetch(Context c) {
        Result r = new Result();
        if (!configured(c)) {
            r.error = Store.t(c, "Bridge belum diatur (URL Supabase + kunci anon).",
                    "Bridge is not configured yet (Supabase URL + anon key).");
            return r;
        }
        try {
            String hash = fingerprint(c);
            if (hash != null && hash.equals(cachedHash) && cachedJson != null) {
                r.doc = new JSONObject(cachedJson);
                r.unchanged = true;
                return r;
            }
            HttpURLConnection conn = conn(c,
                    "/rest/v1/app_data?key=eq." + DOC_KEY + "&select=value", "GET");
            int code = conn.getResponseCode();
            if (code != 200) {
                String body = "";
                try { body = readCapped(conn.getErrorStream(), 65536); } catch (Exception ignored) {}
                r.error = errorText(c, code, body);
                return r;
            }
            String body = readCapped(conn.getInputStream(), 17 * 1024 * 1024);
            if (body == null) {
                r.error = Store.t(c, "Dokumen Bridge terlalu besar.", "Bridge document is too large.");
                return r;
            }
            JSONArray rows = new JSONArray(body);
            if (rows.length() == 0) { r.doc = null; return r; } // belum dibuat
            String value = rows.optJSONObject(0).optString("value", "");
            cachedJson = value;
            cachedHash = hash;
            r.doc = normalize(new JSONObject(value));
            return r;
        } catch (Exception e) {
            r.error = Store.t(c, "Server Supabase tidak terjangkau. Periksa alamat proyek dan koneksi internet.",
                    "Supabase server unreachable. Check the project address and internet connection.");
            return r;
        }
    }

    static JSONObject normalize(JSONObject doc) {
        JSONObject d = doc == null ? new JSONObject() : doc;
        try {
            if (!d.has("seq")) d.put("seq", 0);
            if (!(d.opt("members") instanceof JSONArray)) d.put("members", new JSONArray());
            if (!(d.opt("messages") instanceof JSONArray)) d.put("messages", new JSONArray());
            if (!(d.opt("stok") instanceof JSONArray)) d.put("stok", new JSONArray());
            if (!(d.opt("monitor") instanceof JSONObject)) d.put("monitor", new JSONObject());
            if (d.optString("roomName", "").trim().isEmpty()) d.put("roomName", "Muse Talk");
        } catch (Exception ignored) {}
        return d;
    }

    private static JSONObject emptyDoc(Context c) {
        JSONObject d = normalize(new JSONObject());
        try {
            JSONObject me = new JSONObject();
            me.put("name", displayName(c));
            me.put("role", "Owner");
            me.put("lastSeen", isoNow());
            d.getJSONArray("members").put(me);
        } catch (Exception ignored) {}
        return d;
    }

    static String isoNow() {
        SimpleDateFormat f = new SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss.SSS'Z'", Locale.US);
        f.setTimeZone(TimeZone.getTimeZone("UTC"));
        return f.format(new Date());
    }

    private static String postDoc(Context c, JSONObject doc) {
        try {
            HttpURLConnection conn = conn(c, "/rest/v1/app_data", "POST");
            conn.setDoOutput(true);
            conn.setRequestProperty("Prefer", "resolution=merge-duplicates,return=minimal");
            JSONObject row = new JSONObject();
            row.put("key", DOC_KEY);
            row.put("value", doc.toString());
            byte[] data = new JSONArray().put(row).toString().getBytes(StandardCharsets.UTF_8);
            try (OutputStream out = conn.getOutputStream()) { out.write(data); }
            int code = conn.getResponseCode();
            if (code < 200 || code >= 300) {
                String body = "";
                try { body = readCapped(conn.getErrorStream(), 65536); } catch (Exception ignored) {}
                return errorText(c, code, body);
            }
            cachedJson = doc.toString();
            cachedHash = null;
            return "";
        } catch (Exception e) {
            return Store.t(c, "Server Supabase tidak terjangkau saat menyimpan.",
                    "Supabase server unreachable while saving.");
        }
    }

    /** Gabung anggota per nama; lastSeen terbaru menang, field lain dipertahankan. */
    private static JSONArray unionMembers(Context c, JSONArray a, JSONArray b) {
        List<JSONObject> order = new ArrayList<>();
        java.util.Map<String, JSONObject> byName = new java.util.LinkedHashMap<>();
        for (JSONArray arr : new JSONArray[]{a, b}) {
            if (arr == null) continue;
            for (int i = 0; i < arr.length(); i++) {
                JSONObject m = arr.optJSONObject(i);
                if (m == null || m.optString("name", "").isEmpty()) continue;
                String name = m.optString("name");
                JSONObject prev = byName.get(name);
                if (prev == null) {
                    byName.put(name, m);
                    order.add(m);
                } else if (m.optString("lastSeen", "").compareTo(
                        prev.optString("lastSeen", "")) > 0) {
                    try { prev.put("lastSeen", m.optString("lastSeen")); }
                    catch (Exception ignored) {}
                }
            }
        }
        if (!byName.containsKey(displayName(c))) {
            JSONObject me = new JSONObject();
            try {
                me.put("name", displayName(c));
                me.put("role", "Owner");
                me.put("lastSeen", isoNow());
            } catch (Exception ignored) {}
            order.add(me);
        }
        JSONArray out = new JSONArray();
        for (JSONObject m : order) out.put(m);
        return out;
    }

    /** Gabung pesan per cid (tanpa cid dipertahankan), urut id. */
    private static JSONArray unionMessages(JSONArray a, JSONArray b, JSONObject add) {
        List<JSONObject> noCid = new ArrayList<>();
        java.util.Map<String, JSONObject> byCid = new java.util.LinkedHashMap<>();
        for (JSONArray arr : new JSONArray[]{a, b}) {
            if (arr == null) continue;
            for (int i = 0; i < arr.length(); i++) {
                JSONObject m = arr.optJSONObject(i);
                if (m == null) continue;
                String cid = m.optString("cid", "");
                if (!cid.isEmpty()) byCid.putIfAbsent(cid, m);
                else noCid.add(m);
            }
        }
        if (add != null) byCid.putIfAbsent(add.optString("cid", ""), add);
        List<JSONObject> all = new ArrayList<>(noCid);
        all.addAll(byCid.values());
        all.sort((x, y) -> Long.compare(x.optLong("id", 0), y.optLong("id", 0)));
        JSONArray out = new JSONArray();
        for (JSONObject m : all) out.put(m);
        return out;
    }

    interface Apply { void apply(JSONObject doc) throws Exception; }
    interface Verify { boolean ok(JSONObject doc); }

    /**
     * Tulis dengan baca-gabung-verifikasi maks 3 percobaan: pesan yang
     * masuk di antara bacaan tidak tertimpa (union per cid).
     */
    static Result write(Context c, JSONObject desiredMessage, Apply apply, Verify verify) {
        Result last = new Result();
        for (int attempt = 0; attempt < 3; attempt++) {
            Result fetched = fetch(c);
            if (!fetched.error.isEmpty()) return fetched;
            JSONObject fresh = fetched.doc == null ? emptyDoc(c) : normalize(fetched.doc);
            JSONObject toAdd = null;
            if (desiredMessage != null) {
                boolean already = false;
                JSONArray msgs = fresh.optJSONArray("messages");
                long maxId = fresh.optLong("seq", 0);
                for (int i = 0; msgs != null && i < msgs.length(); i++) {
                    JSONObject m = msgs.optJSONObject(i);
                    if (m == null) continue;
                    if (desiredMessage.optString("cid").equals(m.optString("cid"))) already = true;
                    maxId = Math.max(maxId, m.optLong("id", 0));
                }
                if (!already) {
                    try {
                        toAdd = new JSONObject(desiredMessage.toString());
                        toAdd.put("id", maxId + 1);
                    } catch (Exception ignored) {}
                }
            }
            Result latestR = fetch(c);
            JSONObject latest = latestR.doc == null ? fresh : normalize(latestR.doc);
            JSONObject doc = latest;
            try {
                doc.put("members", unionMembers(c,
                        latest.optJSONArray("members"), fresh.optJSONArray("members")));
                doc.put("messages", unionMessages(
                        latest.optJSONArray("messages"), fresh.optJSONArray("messages"), toAdd));
                long seq = Math.max(latest.optLong("seq", 0), fresh.optLong("seq", 0));
                JSONArray msgs = doc.optJSONArray("messages");
                for (int i = 0; msgs != null && i < msgs.length(); i++) {
                    JSONObject m = msgs.optJSONObject(i);
                    if (m != null) seq = Math.max(seq, m.optLong("id", 0));
                }
                doc.put("seq", seq);
                // Sentuh lastSeen sendiri agar status online jujur.
                JSONArray members = doc.optJSONArray("members");
                for (int i = 0; members != null && i < members.length(); i++) {
                    JSONObject m = members.optJSONObject(i);
                    if (m != null && displayName(c).equals(m.optString("name")))
                        m.put("lastSeen", isoNow());
                }
                if (apply != null) apply.apply(doc);
            } catch (Exception e) {
                last.error = String.valueOf(e.getMessage());
                return last;
            }
            String err = postDoc(c, doc);
            if (!err.isEmpty()) { last.error = err; return last; }
            cachedHash = null;
            Result verified = fetch(c);
            if (!verified.error.isEmpty() || verified.doc == null) continue;
            boolean memberOk = false, messageOk = desiredMessage == null;
            JSONArray members = verified.doc.optJSONArray("members");
            for (int i = 0; members != null && i < members.length(); i++) {
                JSONObject m = members.optJSONObject(i);
                if (m != null && displayName(c).equals(m.optString("name"))) memberOk = true;
            }
            JSONArray msgs = verified.doc.optJSONArray("messages");
            for (int i = 0; desiredMessage != null && msgs != null && i < msgs.length(); i++) {
                JSONObject m = msgs.optJSONObject(i);
                if (m != null && desiredMessage.optString("cid").equals(m.optString("cid")))
                    messageOk = true;
            }
            boolean customOk = verify == null || verify.ok(verified.doc);
            if (memberOk && messageOk && customOk) return verified;
            last = verified;
        }
        last.error = Store.t(c, "Tulisan tertimpa beberapa kali dan belum terverifikasi. Coba lagi sebentar lagi.",
                "The write was overwritten several times and is not verified yet. Try again shortly.");
        return last;
    }

    static JSONObject newMessage(String from, String text, long replyToId) {
        JSONObject m = new JSONObject();
        try {
            m.put("from", from);
            m.put("text", text);
            m.put("kind", "chat");
            m.put("room", "umum");
            m.put("ts", isoNow());
            m.put("cid", from + "-" + System.currentTimeMillis() + "-"
                    + UUID.randomUUID().toString().substring(0, 8));
            if (replyToId > 0) m.put("replyTo", replyToId);
        } catch (Exception ignored) {}
        return m;
    }

    static Result send(Context c, String room, String text, long replyToId) {
        if (detectMode(c, false) == MODE_MT)
            return mtSend(c, room, displayName(c), text, replyToId);
        return write(c, newMessage(displayName(c), text, replyToId), null, null);
    }

    /** Posting sebagai nama akun Remuse (balasan akun di ruangan Bridge). */
    static Result postAs(Context c, String from, String text, long replyToId) {
        return postAs(c, DEFAULT_ROOM, from, text, replyToId);
    }
    static Result postAs(Context c, String room, String from, String text, long replyToId) {
        if (!configured(c)) {
            Result r = new Result();
            r.error = "bridge-not-configured";
            return r;
        }
        if (detectMode(c, false) == MODE_MT)
            return mtSend(c, room, from, text, replyToId);
        return write(c, newMessage(from, text, replyToId), null, null);
    }

    static Result toggleReaction(Context c, String room, String messageKey, String emoji) {
        if (detectMode(c, false) == MODE_MT)
            return mtToggleReaction(c, room, messageKey, emoji);
        return toggleReactionDoc(c, messageKey, emoji);
    }

    private static Result toggleReactionDoc(Context c, String messageKey, String emoji) {
        final String me = displayName(c);
        // Tentukan arah dari dokumen terakhir yang diketahui.
        Result cur = fetch(c);
        if (!cur.error.isEmpty()) return cur;
        boolean desired = true;
        if (cur.doc != null) {
            JSONObject target = findMessage(cur.doc, messageKey);
            if (target != null) {
                JSONObject reactions = target.optJSONObject("reactions");
                JSONArray users = reactions == null ? null : reactions.optJSONArray(emoji);
                for (int i = 0; users != null && i < users.length(); i++)
                    if (me.equals(users.optString(i))) desired = false;
            }
        }
        final boolean want = desired;
        return write(c, null, doc -> {
            JSONObject target = findMessage(doc, messageKey);
            if (target == null) throw new Exception(Store.t(c,
                    "Pesan reaksi tidak ditemukan lagi.", "The reacted message is gone."));
            JSONObject reactions = target.optJSONObject("reactions");
            if (reactions == null) reactions = new JSONObject();
            JSONArray users = reactions.optJSONArray(emoji);
            List<String> list = new ArrayList<>();
            for (int i = 0; users != null && i < users.length(); i++) list.add(users.optString(i));
            list = Features.toggleReactionUsers(list, me);
            // toggleReactionUsers membalik; paksa ke arah yang diinginkan
            // bila dokumen berubah di antara bacaan.
            if (want && !list.contains(me)) list.add(me);
            if (!want) list.remove(me);
            if (list.isEmpty()) reactions.remove(emoji);
            else reactions.put(emoji, new JSONArray(list));
            if (reactions.length() == 0) target.remove("reactions");
            else target.put("reactions", reactions);
        }, doc -> {
            JSONObject target = findMessage(doc, messageKey);
            if (target == null) return false;
            JSONObject reactions = target.optJSONObject("reactions");
            JSONArray users = reactions == null ? null : reactions.optJSONArray(emoji);
            boolean has = false;
            for (int i = 0; users != null && i < users.length(); i++)
                if (me.equals(users.optString(i))) has = true;
            return has == want;
        });
    }

    static JSONObject findMessage(JSONObject doc, String key) {
        JSONArray msgs = doc == null ? null : doc.optJSONArray("messages");
        for (int i = 0; msgs != null && i < msgs.length(); i++) {
            JSONObject m = msgs.optJSONObject(i);
            if (m != null && key.equals(messageKey(m))) return m;
        }
        return null;
    }
    static String messageKey(JSONObject m) {
        String cid = m.optString("cid", "");
        return cid.isEmpty() ? "id-" + m.optLong("id", 0) : cid;
    }
    static List<JSONObject> visibleMessages(JSONObject doc) {
        return visibleMessages(doc, DEFAULT_ROOM);
    }
    static List<JSONObject> visibleMessages(JSONObject doc, String room) {
        List<JSONObject> out = new ArrayList<>();
        JSONArray msgs = doc == null ? null : doc.optJSONArray("messages");
        Set<String> seen = new HashSet<>();
        for (int i = 0; msgs != null && i < msgs.length(); i++) {
            JSONObject m = msgs.optJSONObject(i);
            if (m == null) continue;
            String mRoom = m.optString("room", "");
            boolean roomOk = DEFAULT_ROOM.equals(room)
                    ? Features.bridgeVisible(m.optString("kind", ""), mRoom)
                    : "chat".equals(m.optString("kind", "")) && room.equals(mRoom);
            if (!roomOk) continue;
            if (!seen.add(messageKey(m))) continue;
            out.add(m);
        }
        out.sort((x, y) -> Long.compare(x.optLong("id", 0), y.optLong("id", 0)));
        return out;
    }
    /**
     * Uji koneksi + deteksi mode. Mode mt_*: baca daftar ruangan.
     * Mode dokumen: baca dokumen (membuatnya bila belum ada, seperti
     * web) persis perilaku lama, plus pemberitahuan migrasi jujur.
     */
    static String test(Context c) {
        if (!configured(c))
            return Store.t(c, "Isi URL Supabase HTTPS dan kunci anon dulu.",
                    "Fill in the HTTPS Supabase URL and anon key first.");
        int mode = detectMode(c, true);
        if (mode == MODE_MT) {
            Result r = loadRoom(c, DEFAULT_ROOM, true);
            if (!r.error.isEmpty()) return r.error;
            int roomCount = r.rooms == null ? 0 : r.rooms.length();
            int members = r.doc == null || r.doc.optJSONArray("members") == null
                    ? 0 : r.doc.optJSONArray("members").length();
            return Store.t(c, "Terhubung (mode multi-ruang mt_*). ",
                    "Connected (multi-room mt_* mode). ")
                    + roomCount + Store.t(c, " ruangan, ruangan \"", " rooms, room \"")
                    + (r.doc == null ? "Muse Talk" : r.doc.optString("roomName", "Muse Talk"))
                    + Store.t(c, "\", ", "\", ") + members
                    + Store.t(c, " anggota.", " members.");
        }
        Result r = write(c, null, null, null);
        if (!r.error.isEmpty()) return r.error;
        int members = r.doc == null || r.doc.optJSONArray("members") == null
                ? 0 : r.doc.optJSONArray("members").length();
        return Store.t(c, "Terhubung (mode dokumen lama, satu ruangan). Ruangan \"",
                "Connected (legacy document mode, one room). Room \"")
                + (r.doc == null ? "Muse Talk" : r.doc.optString("roomName", "Muse Talk"))
                + Store.t(c, "\", ", "\", ") + members
                + Store.t(c, " anggota. Untuk multi-ruang + delta sync, jalankan supabase-talk-bridge.sql di Supabase SQL Editor proyek Anda, lalu uji lagi.",
                        " members. For multi-room + delta sync, run supabase-talk-bridge.sql in your Supabase project's SQL Editor, then test again.");
    }

    // =================================================================
    // Lapisan mt_* (item 17+18). Semua operasi ruangan di bawah hanya
    // jalan bila server terdeteksi mode mt_*; mode dokumen menolak
    // dengan jujur, tidak pernah menulis ke dua jalur sekaligus.
    // =================================================================

    private static int cachedMode = -1;
    private static String cachedModeFor = "";
    private static long cachedModeAt = 0;

    /**
     * Deteksi mode server: probe mt_rooms.
     * 200 -> mt_*; 404/PGRST205/tabel tidak ada -> dokumen lama;
     * 401/403 -> kunci ditolak, jangan menebak mode (pakai cache bila
     * ada, selain itu dokumen lama agar error kunci tampil seperti
     * dulu); jaringan gagal -> cache terakhir untuk URL ini, selain
     * itu dokumen lama. Hasil di-cache 60 detik per URL; force untuk
     * muat ulang manual/uji koneksi sesudah migrasi SQL.
     */
    static synchronized int detectMode(Context c, boolean force) {
        if (!configured(c)) return MODE_DOC;
        String url = baseUrl(c);
        long now = System.currentTimeMillis();
        if (!force && cachedMode >= 0 && url.equals(cachedModeFor)
                && now - cachedModeAt < 60_000)
            return cachedMode;
        int mode = -1;
        try {
            HttpURLConnection conn = conn(c,
                    "/rest/v1/mt_rooms?select=slug&limit=1", "GET");
            int code = conn.getResponseCode();
            if (code == 200) {
                readCapped(conn.getInputStream(), 65536);
                mode = MODE_MT;
            } else {
                String body = "";
                try { body = readCapped(conn.getErrorStream(), 65536); }
                catch (Exception ignored) {}
                if (code == 404 || (body != null && (body.contains("PGRST205")
                        || body.contains("mt_rooms") || body.contains("42P01"))))
                    mode = MODE_DOC;
            }
        } catch (Exception ignored) {}
        if (mode < 0) {
            // Tidak meyakinkan: pertahankan mode terakhir server ini.
            String saved = Store.setting(c, "bridge_mode_url", "");
            if (url.equals(saved))
                mode = "mt".equals(Store.setting(c, "bridge_mode", "")) ? MODE_MT : MODE_DOC;
            else
                mode = MODE_DOC;
            return mode;
        }
        cachedMode = mode;
        cachedModeFor = url;
        cachedModeAt = now;
        Store.setSetting(c, "bridge_mode_url", url);
        Store.setSetting(c, "bridge_mode", mode == MODE_MT ? "mt" : "doc");
        return mode;
    }

    private static final class HttpRes {
        int code = 0; String body = "";
    }
    private static HttpRes request(Context c, String path, String method,
                                   String jsonBody, String prefer) {
        HttpRes r = new HttpRes();
        try {
            HttpURLConnection conn = conn(c, path, method);
            if (prefer != null) conn.setRequestProperty("Prefer", prefer);
            if (jsonBody != null) {
                conn.setDoOutput(true);
                byte[] data = jsonBody.getBytes(StandardCharsets.UTF_8);
                try (OutputStream out = conn.getOutputStream()) { out.write(data); }
            }
            r.code = conn.getResponseCode();
            InputStream in = r.code >= 200 && r.code < 300
                    ? conn.getInputStream() : conn.getErrorStream();
            String body = in == null ? "" : readCapped(in, 8 * 1024 * 1024);
            r.body = body == null ? "" : body;
            if (body == null) r.code = -2; // terlalu besar
        } catch (Exception e) {
            r.code = -1; // jaringan
        }
        return r;
    }
    private static String httpError(Context c, HttpRes r) {
        if (r.code == -1)
            return Store.t(c, "Server Supabase tidak terjangkau. Periksa alamat proyek dan koneksi internet.",
                    "Supabase server unreachable. Check the project address and internet connection.");
        if (r.code == -2)
            return Store.t(c, "Data ruangan terlalu besar untuk dibaca sekaligus.",
                    "Room data is too large to read at once.");
        if (r.code == 401 || r.code == 403)
            return Store.t(c, "Kunci anon ditolak server. Salin ulang kunci anon dari Project Settings > API.",
                    "Anon key refused by the server. Copy the anon key again from Project Settings > API.");
        if (r.code == 404 || r.body.contains("PGRST205") || r.body.contains("42P01")) {
            cachedMode = -1; // paksa deteksi ulang; mungkin SQL belum dijalankan
            return Store.t(c, "Tabel mt_* belum ada di server. Jalankan supabase-talk-bridge.sql di Supabase SQL Editor, lalu muat ulang. Ruangan dokumen lama tetap aman.",
                    "The mt_* tables are not on the server yet. Run supabase-talk-bridge.sql in the Supabase SQL Editor, then reload. The legacy document room stays safe.");
        }
        return Store.t(c, "Server Supabase mengembalikan error ", "Supabase server returned error ")
                + r.code + ".";
    }
    private static String enc(String s) {
        try {
            return java.net.URLEncoder.encode(s == null ? "" : s, "UTF-8")
                    .replace("+", "%20");
        } catch (Exception e) { return ""; }
    }
    static boolean slugOk(String slug) {
        return slug != null && slug.matches("[a-z0-9][a-z0-9-]{0,47}");
    }
    private static String randomCode(int n) {
        String chars = "abcdefghjkmnpqrstuvwxyz23456789";
        java.security.SecureRandom rnd = new java.security.SecureRandom();
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < n; i++) sb.append(chars.charAt(rnd.nextInt(chars.length())));
        return sb.toString();
    }

    // Cache delta per ruangan yang sedang dibuka.
    private static String mtRoom = "";
    private static final java.util.Map<String, JSONObject> mtByCid =
            new java.util.LinkedHashMap<>();
    private static long mtLastId = 0;
    private static String mtLastSync = "";
    private static String mtFingerprint = "";
    private static long mtPresenceAt = 0;
    private static boolean mtLoaded = false;
    private static java.util.Map<String, JSONObject> mtReactionsCache =
            new java.util.HashMap<>();

    private static synchronized void mtResetCache(String room) {
        mtRoom = room;
        mtByCid.clear();
        mtLastId = 0;
        mtLastSync = "";
        mtFingerprint = "";
        mtPresenceAt = 0;
        mtLoaded = false;
        mtReactionsCache = new java.util.HashMap<>();
    }

    /** Muat ruangan aktif sesuai mode server; satu pintu untuk UI. */
    static Result loadRoom(Context c, String room, boolean forceDetect) {
        String slug = slugOk(room) ? room : DEFAULT_ROOM;
        if (!configured(c)) {
            Result r = new Result();
            r.room = slug;
            r.error = Store.t(c, "Bridge belum diatur (URL Supabase + kunci anon).",
                    "Bridge is not configured yet (Supabase URL + anon key).");
            return r;
        }
        if (detectMode(c, forceDetect) == MODE_MT) return mtLoad(c, slug, false);
        Result r = fetch(c);
        r.mode = MODE_DOC;
        r.room = DEFAULT_ROOM;
        r.notice = Store.t(c,
                "Mode dokumen lama: satu ruangan. Untuk multi-ruang, pin, tugas, dan delta sync, jalankan supabase-talk-bridge.sql di Supabase SQL Editor proyek Anda lalu muat ulang. Ruangan ini tetap jalan seperti sekarang.",
                "Legacy document mode: one room. For multi-room, pins, tasks, and delta sync, run supabase-talk-bridge.sql in your Supabase project's SQL Editor, then reload. This room keeps working as it does now.");
        return r;
    }

    /** Muat pesan lebih lama dari yang tertua di cache (mode mt_*). */
    static Result loadOlder(Context c, String room) {
        if (detectMode(c, false) != MODE_MT) return loadRoom(c, room, false);
        return mtLoad(c, slugOk(room) ? room : DEFAULT_ROOM, true);
    }

    private static String mtFingerprintNow(Context c, String room) {
        HttpRes r = request(c, "/rest/v1/rpc/mt_fingerprint", "POST",
                "{\"p_room\":\"" + room + "\"}", null);
        if (r.code != 200) return null;
        try {
            JSONArray rows = new JSONArray(r.body);
            JSONObject o = rows.optJSONObject(0);
            if (o == null) return null;
            return o.optLong("msg_count", 0) + "/" + o.optLong("max_id", 0) + "/"
                    + o.optString("max_updated", "") + "/"
                    + o.optLong("reaction_count", 0) + "/" + o.optLong("member_count", 0);
        } catch (Exception e) { return null; }
    }

    private static void mtPresence(Context c, String room, String name, boolean force) {
        long now = System.currentTimeMillis();
        synchronized (Bridge.class) {
            if (!force && room.equals(mtRoom) && now - mtPresenceAt < 30_000) return;
            mtPresenceAt = now;
        }
        try {
            JSONObject row = new JSONObject();
            row.put("room", room);
            row.put("name", name);
            row.put("last_seen_at", isoNow());
            request(c, "/rest/v1/mt_members?on_conflict=room,name", "POST",
                    new JSONArray().put(row).toString(),
                    "resolution=merge-duplicates,return=minimal");
        } catch (Exception ignored) {}
    }

    private static JSONObject mtRowToMessage(JSONObject row, String room) {
        JSONObject m = new JSONObject();
        try {
            m.put("id", row.optLong("id", 0));
            m.put("cid", row.optString("cid", ""));
            m.put("from", row.optString("sender", "?"));
            m.put("kind", row.optString("kind", "chat"));
            m.put("room", room);
            boolean deleted = !row.isNull("deleted_at")
                    && !row.optString("deleted_at", "").isEmpty()
                    && !"null".equals(row.optString("deleted_at", ""));
            m.put("deleted", deleted);
            m.put("text", deleted ? "" : row.optString("body", ""));
            m.put("ts", mtIso(row.optString("created_at", "")));
            if (!row.isNull("reply_to_id") && row.optLong("reply_to_id", 0) > 0)
                m.put("replyTo", row.optLong("reply_to_id", 0));
            m.put("pinned", row.optBoolean("pinned", false));
            String task = row.isNull("task_status") ? "" : row.optString("task_status", "");
            if ("open".equals(task) || "done".equals(task)) m.put("task", task);
            JSONObject att = row.optJSONObject("attachment");
            if (att != null && !att.optString("name", "").isEmpty())
                m.put("attachmentName", att.optString("name", ""));
        } catch (Exception ignored) {}
        return m;
    }
    /** Samakan format waktu PostgREST (+00:00) ke format dokumen lama (Z). */
    private static String mtIso(String iso) {
        if (iso == null || iso.isEmpty()) return isoNow();
        String s = iso.replace("+00:00", "Z");
        // Potong pecahan detik berlebih: yyyy-MM-dd'T'HH:mm:ss.SSS'Z'
        int dot = s.indexOf('.');
        if (dot > 0 && s.endsWith("Z") && s.length() > dot + 5)
            s = s.substring(0, dot + 4) + "Z";
        if (!s.contains(".")) s = s.replace("Z", ".000Z");
        return s;
    }
    private static String isoMinusSeconds(String iso, int seconds) {
        try {
            SimpleDateFormat f = new SimpleDateFormat(
                    "yyyy-MM-dd'T'HH:mm:ss.SSS'Z'", Locale.US);
            f.setTimeZone(TimeZone.getTimeZone("UTC"));
            Date d = f.parse(mtIso(iso));
            if (d == null) return iso;
            return f.format(new Date(d.getTime() - seconds * 1000L));
        } catch (Exception e) { return iso; }
    }

    private static synchronized Result mtLoad(Context c, String room, boolean older) {
        Result r = new Result();
        r.mode = MODE_MT;
        r.room = room;
        String me = displayName(c);
        if (!room.equals(mtRoom)) mtResetCache(room);
        // Daftar ruangan (sekalian judul + kode undangan ruangan ini).
        HttpRes roomsRes = request(c,
                "/rest/v1/mt_rooms?select=slug,title,created_by,invite_code"
                        + "&archived=eq.false&order=created_at.asc&limit=200",
                "GET", null, null);
        if (roomsRes.code != 200) { r.error = httpError(c, roomsRes); return r; }
        JSONArray rooms;
        try { rooms = new JSONArray(roomsRes.body); }
        catch (Exception e) { r.error = httpError(c, roomsRes); return r; }
        r.rooms = rooms;
        JSONObject roomRow = null;
        for (int i = 0; i < rooms.length(); i++) {
            JSONObject o = rooms.optJSONObject(i);
            if (o != null && room.equals(o.optString("slug", ""))) roomRow = o;
        }
        if (roomRow == null) {
            r.error = Store.t(c, "Ruangan \"", "Room \"") + room
                    + Store.t(c, "\" tidak ada di server. Pilih ruangan lain atau buat ruangan baru.",
                            "\" does not exist on the server. Pick another room or create a new one.");
            return r;
        }
        // Presence + anggota (kick/nama dilindungi dibaca dari sini).
        mtPresence(c, room, me, false);
        HttpRes membersRes = request(c,
                "/rest/v1/mt_members?room=eq." + enc(room)
                        + "&select=name,role,protected,kicked,last_seen_at"
                        + "&order=joined_at.asc&limit=500",
                "GET", null, null);
        if (membersRes.code != 200) { r.error = httpError(c, membersRes); return r; }
        JSONArray memberRows;
        try { memberRows = new JSONArray(membersRes.body); }
        catch (Exception e) { r.error = httpError(c, membersRes); return r; }
        JSONArray members = new JSONArray();
        for (int i = 0; i < memberRows.length(); i++) {
            JSONObject o = memberRows.optJSONObject(i);
            if (o == null || o.optString("name", "").isEmpty()) continue;
            JSONObject m = new JSONObject();
            try {
                m.put("name", o.optString("name", ""));
                m.put("role", o.optString("role", "member"));
                m.put("protected", o.optBoolean("protected", false));
                m.put("kicked", o.optBoolean("kicked", false));
                m.put("lastSeen", o.isNull("last_seen_at") ? ""
                        : mtIso(o.optString("last_seen_at", "")));
            } catch (Exception ignored) {}
            members.put(m);
            if (me.equals(o.optString("name", "")) && o.optBoolean("kicked", false))
                r.kicked = true;
        }
        // Delta sync: fingerprint dulu, ambil pesan hanya bila berubah.
        String fp = mtFingerprintNow(c, room);
        boolean firstLoad = !mtLoaded;
        if (older) {
            long oldest = Long.MAX_VALUE;
            for (JSONObject m : mtByCid.values())
                oldest = Math.min(oldest, m.optLong("id", Long.MAX_VALUE));
            if (oldest == Long.MAX_VALUE) oldest = 0;
            HttpRes olderRes = request(c, mtMessagesPath(room)
                    + "&id=lt." + oldest + "&order=id.desc&limit=200",
                    "GET", null, null);
            if (olderRes.code != 200) { r.error = httpError(c, olderRes); return r; }
            int added = mtMergeRows(olderRes.body, room);
            r.notice = added == 0
                    ? Store.t(c, "Sudah pesan tertua di ruangan ini.",
                            "Already at the oldest message in this room.")
                    : "";
        } else if (firstLoad || fp == null || !fp.equals(mtFingerprint)) {
            String path;
            if (firstLoad) {
                path = mtMessagesPath(room) + "&order=id.desc&limit=200";
            } else {
                path = mtMessagesPath(room)
                        + "&or=(id.gt." + mtLastId + ",updated_at.gt."
                        + enc(isoMinusSeconds(mtLastSync, 2)) + ")"
                        + "&order=id.asc&limit=500";
            }
            HttpRes msgRes = request(c, path, "GET", null, null);
            if (msgRes.code != 200) { r.error = httpError(c, msgRes); return r; }
            mtMergeRows(msgRes.body, room);
            mtLoaded = true;
            if (fp != null) mtFingerprint = fp;
        } else {
            r.unchanged = true;
        }
        // Reaksi ruangan (kecil; diambil ulang tiap muat agar toggle
        // anggota lain terlihat — batas jujur 2000 baris).
        java.util.Map<String, JSONObject> reactionsByCid = mtReactionsCache;
        HttpRes reactRes = r.unchanged ? null : request(c,
                "/rest/v1/mt_reactions?room=eq." + enc(room)
                        + "&select=message_cid,emoji,member_name&limit=2000",
                "GET", null, null);
        if (reactRes != null && reactRes.code == 200) {
            reactionsByCid = new java.util.HashMap<>();
            try {
                JSONArray rows = new JSONArray(reactRes.body);
                for (int i = 0; i < rows.length(); i++) {
                    JSONObject o = rows.optJSONObject(i);
                    if (o == null) continue;
                    String cid = o.optString("message_cid", "");
                    String emoji = o.optString("emoji", "");
                    String who = o.optString("member_name", "");
                    if (cid.isEmpty() || emoji.isEmpty() || who.isEmpty()) continue;
                    JSONObject byEmoji = reactionsByCid.get(cid);
                    if (byEmoji == null) {
                        byEmoji = new JSONObject();
                        reactionsByCid.put(cid, byEmoji);
                    }
                    JSONArray users = byEmoji.optJSONArray(emoji);
                    if (users == null) {
                        users = new JSONArray();
                        byEmoji.put(emoji, users);
                    }
                    users.put(who);
                }
            } catch (Exception ignored) {}
            mtReactionsCache = reactionsByCid;
        }
        // Sintesis dokumen bentuk lama untuk tampilan yang sudah ada.
        List<JSONObject> msgs = new ArrayList<>(mtByCid.values());
        msgs.sort((x, y) -> Long.compare(x.optLong("id", 0), y.optLong("id", 0)));
        JSONArray messages = new JSONArray();
        long seq = 0;
        for (JSONObject m : msgs) {
            try {
                JSONObject copy = new JSONObject(m.toString());
                JSONObject reactions = reactionsByCid.get(copy.optString("cid", ""));
                if (reactions != null && reactions.length() > 0)
                    copy.put("reactions", reactions);
                messages.put(copy);
                seq = Math.max(seq, copy.optLong("id", 0));
            } catch (Exception ignored) {}
        }
        JSONObject doc = new JSONObject();
        try {
            doc.put("seq", seq);
            doc.put("roomName", roomRow.optString("title", room));
            doc.put("roomSlug", room);
            doc.put("inviteCode", roomRow.optString("invite_code", ""));
            doc.put("members", members);
            doc.put("messages", messages);
            doc.put("stok", new JSONArray());
            doc.put("monitor", new JSONObject());
        } catch (Exception ignored) {}
        r.doc = doc;
        if (r.kicked)
            r.notice = Store.t(c,
                    "Anda dikeluarkan dari ruangan ini oleh anggota lain. Anda masih bisa membaca, tetapi tidak bisa mengirim dari aplikasi ini. (Pengaman sosial: kunci anon tetap kunci ruangan penuh.)",
                    "You were removed from this room by another member. You can still read, but cannot send from this app. (Social guard: the anon key is still a full room key.)");
        return r;
    }
    private static String mtMessagesPath(String room) {
        return "/rest/v1/mt_messages?room=eq." + enc(room)
                + "&select=id,cid,sender,kind,body,reply_to_id,pinned,"
                + "task_status,attachment,created_at,updated_at,deleted_at";
    }
    /** Gabung baris pesan ke cache delta; kembalikan jumlah baris baru. */
    private static int mtMergeRows(String body, String room) {
        int added = 0;
        try {
            JSONArray rows = new JSONArray(body);
            for (int i = 0; i < rows.length(); i++) {
                JSONObject row = rows.optJSONObject(i);
                if (row == null) continue;
                JSONObject m = mtRowToMessage(row, room);
                String cid = m.optString("cid", "");
                if (cid.isEmpty()) continue;
                if (!mtByCid.containsKey(cid)) added++;
                mtByCid.put(cid, m);
                mtLastId = Math.max(mtLastId, m.optLong("id", 0));
                String upd = mtIso(row.optString("updated_at", ""));
                if (upd.compareTo(mtLastSync) > 0) mtLastSync = upd;
            }
        } catch (Exception ignored) {}
        return added;
    }

    private static Result mtSend(Context c, String room, String from,
                                 String text, long replyToId) {
        String slug = slugOk(room) ? room : DEFAULT_ROOM;
        Result check = mtLoad(c, slug, false);
        if (!check.error.isEmpty()) return check;
        if (check.kicked && from.equals(displayName(c))) {
            check.error = Store.t(c,
                    "Anda dikeluarkan dari ruangan ini, pesan tidak dikirim.",
                    "You were removed from this room; the message was not sent.");
            return check;
        }
        mtPresence(c, slug, from, true);
        JSONObject row = new JSONObject();
        try {
            row.put("room", slug);
            row.put("cid", from + "-" + System.currentTimeMillis() + "-"
                    + UUID.randomUUID().toString().substring(0, 8));
            row.put("sender", from);
            row.put("kind", "chat");
            row.put("body", text);
            if (replyToId > 0) row.put("reply_to_id", replyToId);
        } catch (Exception ignored) {}
        HttpRes res = request(c, "/rest/v1/mt_messages", "POST",
                new JSONArray().put(row).toString(), "return=representation");
        if (res.code < 200 || res.code >= 300) {
            Result r = new Result();
            r.mode = MODE_MT; r.room = slug;
            r.error = httpError(c, res);
            return r;
        }
        synchronized (Bridge.class) {
            if (slug.equals(mtRoom)) {
                mtMergeRows(res.body, slug);
                mtFingerprint = ""; // paksa delta berikutnya
            }
        }
        return mtLoad(c, slug, false);
    }

    private static Result mtToggleReaction(Context c, String room,
                                           String messageKey, String emoji) {
        String slug = slugOk(room) ? room : DEFAULT_ROOM;
        String me = displayName(c);
        Result cur = mtLoad(c, slug, false);
        if (!cur.error.isEmpty()) return cur;
        boolean has = false;
        JSONObject target = findMessage(cur.doc, messageKey);
        if (target != null) {
            JSONObject reactions = target.optJSONObject("reactions");
            JSONArray users = reactions == null ? null : reactions.optJSONArray(emoji);
            for (int i = 0; users != null && i < users.length(); i++)
                if (me.equals(users.optString(i))) has = true;
        }
        HttpRes res;
        if (has) {
            res = request(c, "/rest/v1/mt_reactions?message_cid=eq." + enc(messageKey)
                    + "&emoji=eq." + enc(emoji) + "&member_name=eq." + enc(me),
                    "DELETE", null, "return=minimal");
        } else {
            JSONObject row = new JSONObject();
            try {
                row.put("room", slug);
                row.put("message_cid", messageKey);
                row.put("emoji", emoji);
                row.put("member_name", me);
            } catch (Exception ignored) {}
            res = request(c, "/rest/v1/mt_reactions", "POST",
                    new JSONArray().put(row).toString(),
                    "resolution=ignore-duplicates,return=minimal");
        }
        if (res.code < 200 || res.code >= 300) {
            Result r = new Result();
            r.mode = MODE_MT; r.room = slug;
            r.error = httpError(c, res);
            return r;
        }
        synchronized (Bridge.class) { mtFingerprint = ""; }
        return mtLoad(c, slug, false);
    }

    /** Operasi pesan mt_*: pin / tugas / tombstone hapus. */
    static Result mtMessageAction(Context c, String room, String messageKey,
                                  String action) {
        String slug = slugOk(room) ? room : DEFAULT_ROOM;
        if (detectMode(c, false) != MODE_MT) {
            Result r = loadRoom(c, slug, false);
            r.error = Store.t(c,
                    "Pin/tugas/hapus perlu mode multi-ruang. Jalankan supabase-talk-bridge.sql di Supabase SQL Editor dulu.",
                    "Pin/task/delete need multi-room mode. Run supabase-talk-bridge.sql in the Supabase SQL Editor first.");
            return r;
        }
        Result cur = mtLoad(c, slug, false);
        if (!cur.error.isEmpty()) return cur;
        JSONObject target = findMessage(cur.doc, messageKey);
        if (target == null) {
            cur.error = Store.t(c, "Pesan tidak ditemukan lagi.",
                    "The message is gone.");
            return cur;
        }
        JSONObject patch = new JSONObject();
        try {
            if ("pin".equals(action)) patch.put("pinned", !target.optBoolean("pinned", false));
            else if ("task".equals(action)) {
                String task = target.optString("task", "");
                if (task.isEmpty()) patch.put("task_status", "open");
                else if ("open".equals(task)) patch.put("task_status", "done");
                else patch.put("task_status", JSONObject.NULL);
            } else if ("delete".equals(action)) {
                if (!displayName(c).equals(target.optString("from", ""))) {
                    cur.error = Store.t(c, "Hanya pengirim yang bisa menarik pesannya dari aplikasi ini.",
                            "Only the sender can withdraw their message from this app.");
                    return cur;
                }
                patch.put("deleted_at", isoNow());
                patch.put("body", "");
            } else {
                cur.error = Store.t(c, "Aksi tidak dikenal.", "Unknown action.");
                return cur;
            }
        } catch (Exception ignored) {}
        HttpRes res = request(c, "/rest/v1/mt_messages?cid=eq." + enc(messageKey),
                "PATCH", patch.toString(), "return=minimal");
        if (res.code < 200 || res.code >= 300) {
            Result r = new Result();
            r.mode = MODE_MT; r.room = slug;
            r.error = httpError(c, res);
            return r;
        }
        synchronized (Bridge.class) { mtFingerprint = ""; }
        return mtLoad(c, slug, false);
    }

    /** Buat ruangan baru (mode mt_* saja). Slug dari judul + acak bila bentrok. */
    static Result createRoom(Context c, String title) {
        Result r = new Result();
        r.mode = MODE_MT;
        if (detectMode(c, false) != MODE_MT) {
            r.mode = MODE_DOC;
            r.error = Store.t(c,
                    "Buat ruangan perlu mode multi-ruang. Jalankan supabase-talk-bridge.sql di Supabase SQL Editor proyek Anda, lalu muat ulang.",
                    "Creating rooms needs multi-room mode. Run supabase-talk-bridge.sql in your Supabase project's SQL Editor, then reload.");
            return r;
        }
        String cleanTitle = title == null ? "" : title.trim();
        if (cleanTitle.isEmpty()) {
            r.error = Store.t(c, "Nama ruangan kosong.", "Room name is empty.");
            return r;
        }
        String base = cleanTitle.toLowerCase(Locale.US)
                .replaceAll("[^a-z0-9]+", "-").replaceAll("^-+|-+$", "");
        if (base.isEmpty()) base = "ruangan";
        if (base.length() > 40) base = base.substring(0, 40).replaceAll("-+$", "");
        for (int attempt = 0; attempt < 4; attempt++) {
            String slug = attempt == 0 ? base : base + "-" + randomCode(4);
            JSONObject row = new JSONObject();
            try {
                row.put("slug", slug);
                row.put("title", cleanTitle);
                row.put("created_by", displayName(c));
                row.put("invite_code", randomCode(8));
            } catch (Exception ignored) {}
            HttpRes res = request(c, "/rest/v1/mt_rooms", "POST",
                    new JSONArray().put(row).toString(), "return=representation");
            if (res.code == 409) continue; // slug bentrok, coba suffix acak
            if (res.code < 200 || res.code >= 300) {
                r.error = httpError(c, res);
                return r;
            }
            try {
                JSONObject member = new JSONObject();
                member.put("room", slug);
                member.put("name", displayName(c));
                member.put("role", "owner");
                member.put("last_seen_at", isoNow());
                request(c, "/rest/v1/mt_members?on_conflict=room,name", "POST",
                        new JSONArray().put(member).toString(),
                        "resolution=merge-duplicates,return=minimal");
            } catch (Exception ignored) {}
            Result loaded = mtLoad(c, slug, false);
            loaded.notice = Store.t(c, "Ruangan \"", "Room \"") + cleanTitle
                    + Store.t(c, "\" dibuat. Bagikan undangan dari tombol Undangan — ingat, kunci anon adalah kunci ruangan penuh.",
                            "\" created. Share the invite from the Invite button — remember, the anon key is a full room key.");
            return loaded;
        }
        r.error = Store.t(c, "Nama ruangan bentrok terus. Coba nama lain.",
                "Room name keeps colliding. Try another name.");
        return r;
    }

    /**
     * Gabung ruangan lewat slug + kode undangan. Jujur: kode dicek di
     * aplikasi; pemegang kunci anon bisa membaca kode itu dari server,
     * jadi ini pengaman sosial, bukan kunci keamanan.
     */
    static Result joinRoom(Context c, String slugInput, String code) {
        Result r = new Result();
        r.mode = MODE_MT;
        String slug = slugInput == null ? "" : slugInput.trim().toLowerCase(Locale.US);
        if (detectMode(c, false) != MODE_MT) {
            r.mode = MODE_DOC;
            r.error = Store.t(c,
                    "Gabung ruangan perlu mode multi-ruang (SQL supabase-talk-bridge.sql belum dijalankan di server ini).",
                    "Joining rooms needs multi-room mode (supabase-talk-bridge.sql has not been run on this server).");
            return r;
        }
        if (!slugOk(slug)) {
            r.error = Store.t(c, "Kode ruangan tidak sah.", "Invalid room code.");
            return r;
        }
        HttpRes res = request(c, "/rest/v1/mt_rooms?slug=eq." + enc(slug)
                + "&select=slug,title,invite_code,archived", "GET", null, null);
        if (res.code != 200) { r.error = httpError(c, res); return r; }
        JSONObject roomRow = null;
        try {
            JSONArray rows = new JSONArray(res.body);
            if (rows.length() > 0) roomRow = rows.optJSONObject(0);
        } catch (Exception ignored) {}
        if (roomRow == null || roomRow.optBoolean("archived", false)) {
            r.error = Store.t(c, "Ruangan tidak ditemukan di server ini.",
                    "Room not found on this server.");
            return r;
        }
        String expected = roomRow.optString("invite_code", "");
        String given = code == null ? "" : code.trim();
        if (!expected.isEmpty() && !expected.equals(given)) {
            r.error = Store.t(c, "Kode undangan salah. Minta undangan terbaru dari anggota ruangan.",
                    "Wrong invite code. Ask a room member for the latest invite.");
            return r;
        }
        mtPresence(c, slug, displayName(c), true);
        Result loaded = mtLoad(c, slug, false);
        if (loaded.error.isEmpty())
            loaded.notice = Store.t(c, "Bergabung ke ruangan \"", "Joined room \"")
                    + roomRow.optString("title", slug) + "\".";
        return loaded;
    }

    /** Teks undangan siap salin; memperingatkan kunci anon = kunci ruangan. */
    static String inviteText(Context c, JSONObject doc, String room) {
        String title = doc == null ? room : doc.optString("roomName", room);
        String code = doc == null ? "" : doc.optString("inviteCode", "");
        StringBuilder sb = new StringBuilder();
        sb.append(Store.t(c, "Undangan ruangan Muse Talk Bridge \"",
                "Muse Talk Bridge room invite \"")).append(title).append("\"\n");
        sb.append(Store.t(c, "Server Supabase: ", "Supabase server: "))
                .append(baseUrl(c)).append("\n");
        sb.append(Store.t(c, "Kode ruangan: ", "Room code: ")).append(room).append("\n");
        if (!code.isEmpty())
            sb.append(Store.t(c, "Kode undangan: ", "Invite code: ")).append(code).append("\n");
        sb.append(Store.t(c,
                "Di Remuse: Pengaturan > Muse Talk Bridge isi URL di atas + kunci anon dari pemilik server, buka ruangan, lalu Gabung ruangan dengan kode di atas.\nPERINGATAN: kunci anon adalah KUNCI RUANGAN PENUH — siapa pun pemegangnya bisa membaca/menulis semua ruangan dan menyamar nama siapa pun. Bagikan hanya ke orang yang Anda percaya penuh, jangan unggah ke tempat publik.",
                "In Remuse: Settings > Muse Talk Bridge, enter the URL above + the anon key from the server owner, open the room, then Join room with the codes above.\nWARNING: the anon key is a FULL ROOM KEY — anyone holding it can read/write every room and impersonate any name. Share only with people you fully trust; never post it publicly."));
        return sb.toString();
    }

    /** Ganti kode undangan ruangan (undangan lama berhenti berlaku di aplikasi). */
    static Result rotateInvite(Context c, String room) {
        String slug = slugOk(room) ? room : DEFAULT_ROOM;
        if (detectMode(c, false) != MODE_MT) return loadRoom(c, slug, false);
        JSONObject patch = new JSONObject();
        try { patch.put("invite_code", randomCode(8)); } catch (Exception ignored) {}
        HttpRes res = request(c, "/rest/v1/mt_rooms?slug=eq." + enc(slug),
                "PATCH", patch.toString(), "return=minimal");
        if (res.code < 200 || res.code >= 300) {
            Result r = new Result();
            r.mode = MODE_MT; r.room = slug;
            r.error = httpError(c, res);
            return r;
        }
        Result loaded = mtLoad(c, slug, false);
        loaded.notice = Store.t(c,
                "Kode undangan diganti. Undangan lama tidak berlaku lagi di aplikasi (kunci anon tetap kunci ruangan penuh).",
                "Invite code rotated. Old invites no longer work in the app (the anon key is still a full room key).");
        return loaded;
    }

    /**
     * Kick / batal kick anggota, atau lindungi nama sendiri.
     * Nama dilindungi tidak bisa di-kick (trigger database menolak);
     * kick sendiri hanya pengaman sosial di aplikasi jujur.
     */
    static Result memberAction(Context c, String room, String name, String action) {
        String slug = slugOk(room) ? room : DEFAULT_ROOM;
        if (detectMode(c, false) != MODE_MT) {
            Result r = loadRoom(c, slug, false);
            r.error = Store.t(c,
                    "Kick/nama dilindungi perlu mode multi-ruang (SQL supabase-talk-bridge.sql belum dijalankan).",
                    "Kick/protected names need multi-room mode (supabase-talk-bridge.sql has not been run).");
            return r;
        }
        JSONObject patch = new JSONObject();
        try {
            if ("kick".equals(action)) patch.put("kicked", true);
            else if ("unkick".equals(action)) patch.put("kicked", false);
            else if ("protect".equals(action)) patch.put("protected", true);
            else {
                Result r = new Result();
                r.mode = MODE_MT; r.room = slug;
                r.error = Store.t(c, "Aksi tidak dikenal.", "Unknown action.");
                return r;
            }
        } catch (Exception ignored) {}
        HttpRes res = request(c, "/rest/v1/mt_members?room=eq." + enc(slug)
                + "&name=eq." + enc(name), "PATCH", patch.toString(),
                "return=minimal");
        if (res.code < 200 || res.code >= 300) {
            Result r = new Result();
            r.mode = MODE_MT; r.room = slug;
            r.error = res.body != null && res.body.contains("dilindungi")
                    ? Store.t(c, "Nama itu dilindungi dan tidak bisa di-kick/diubah lewat aplikasi. Pemilik server bisa mengubahnya di Supabase SQL Editor.",
                            "That name is protected and cannot be kicked/changed from the app. The server owner can change it in the Supabase SQL Editor.")
                    : httpError(c, res);
            return r;
        }
        synchronized (Bridge.class) { mtFingerprint = ""; }
        Result loaded = mtLoad(c, slug, false);
        if ("protect".equals(action))
            loaded.notice = Store.t(c,
                    "Nama Anda dilindungi di ruangan ini: tidak bisa di-kick lewat aplikasi. Jujur: ini tidak membuktikan identitas — pemegang kunci anon tetap bisa memakai nama Anda.",
                    "Your name is protected in this room: it cannot be kicked from the app. Honestly: this does not prove identity — anyone with the anon key can still use your name.");
        return loaded;
    }
}
