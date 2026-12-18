package id.remuse.app;

import org.json.JSONArray;
import org.json.JSONObject;
import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.Proxy;
import java.net.SocketTimeoutException;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Base64;
import java.util.Date;
import java.util.Iterator;
import java.util.List;
import java.util.Locale;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Pembaca kuota NATIVE di proses slot (v1.2.0, pola NexoraTalk /
 * multi-akun-ai, ditulis ulang sendiri).
 *
 * Kenapa native: arsitektur Remuse satu slot = satu proses; Android
 * membekukan WebView + timer JS slot di latar, jadi fetch kuota dari
 * JS tidak pernah melapor (bukti HP v1.1.9:
 * timeout@sync-30s [step=watchdog-ping-ok] — ping sampai, kerja
 * fetch tidak selesai). Referensi yang sukses menghindari itu:
 * RH Tech satu proses WebView hangat; Nexora/multi-akun membaca
 * kuota native di luar WebView. Jalur ini mengikuti yang kedua,
 * tetapi TANPA menyimpan cookie: cookie diambil sesaat dari
 * CookieManager slot ini saat sync, dipakai untuk request ini saja,
 * tidak dicatat ke log/file, tidak diekspor, tidak dikirim ke mana
 * pun selain muse.ai (lewat proxy akun bila aktif, fail-closed
 * diputuskan pemanggil).
 *
 * Protokol (sama seperti referensi): POST https://muse.ai/
 * header next-action + Accept: text/x-component, body
 * [{"includeAgreement":true}]. Action id bawaan 40e0249e... dicoba
 * dulu, lalu 406cd444...; keduanya gagal -> discovery dari HTML
 * beranda, maks 12 berkas /_next/static/*.js, cari
 * fetchSubscriptionAction; id segar di-cache di memori proses saja.
 * Timeout connect/read 8 dtk per request, anggaran total dibatasi
 * pemanggil lewat deadline agar watchdog tidak menembak duluan.
 * Alasan gagal persis: native-http-<kode>, native-timeout,
 * native-network:<kelas>, native-no-subscription (no-cookie dan
 * native-proxy-* diputuskan pemanggil sebelum request).
 */
final class NativeQuota {
    private NativeQuota() {}

    static final String ACTION_ID_PRIMARY =
            "40e0249eeae158685b6a8d0c3b203f53dd4f2c7d63";
    static final String ACTION_ID_FALLBACK =
            "406cd44441421b58cea8309747129141947de9f499";
    private static final int TIMEOUT_MS = 8_000;
    // Header persis referensi Nexora/multi-akun (protocol_muse.rs
    // muse_headers + protocol_client.rs CHROME_UA): UA desktop Mac
    // Chrome 136 tetap, BUKAN UA WebView slot, plus sec-ch-ua /
    // sec-fetch. v1.2.0 hanya mengirim Cookie/Accept/Content-Type/
    // next-action/Origin/Referer + UA Android slot -> 403 WAF di HP.
    // Referensi tidak mengirim RSC, Next-Router-State-Tree, maupun
    // Accept-Language, jadi kita juga tidak.
    static final String CHROME_UA =
            "Mozilla/5.0 (Macintosh; Intel Mac OS X 10_15_7) "
            + "AppleWebKit/537.36 (KHTML, like Gecko) "
            + "Chrome/136.0.0.0 Safari/537.36";
    private static final int BODY_CAP = 2 * 1024 * 1024;
    private static volatile String cachedActionId = null;

    static final class Result {
        final JSONObject parsed; // bentuk sama seperti emit JS observer
        final String reason;     // alasan persis bila parsed == null
        Result(JSONObject parsed, String reason) {
            this.parsed = parsed;
            this.reason = reason;
        }
    }

    /**
     * Baca kuota sekarang. Wajib dipanggil dari thread latar.
     * proxy = Proxy.NO_PROXY hanya bila proxy akun memang mati;
     * pemanggil bertanggung jawab fail-closed (tidak pernah direct
     * selagi proxy akun aktif). proxyUser/proxyPass hanya untuk
     * Proxy-Authorization pada proxy HTTP upstream langsung; jalur
     * bridge lokal tidak membutuhkannya.
     */
    static Result fetch(String cookie, String userAgent, Proxy proxy,
                        String proxyUser, String proxyPass, long deadlineMs) {
        return fetch(cookie, userAgent, proxy, proxyUser, proxyPass,
                deadlineMs, "https://muse.ai");
    }

    static Result fetch(String cookie, String userAgent, Proxy proxy,
                        String proxyUser, String proxyPass, long deadlineMs,
                        String baseUrl) {
        String auth = authCheck(cookie, proxy, proxyUser, proxyPass,
                deadlineMs, baseUrl);
        if (auth != null) return new Result(null, auth);
        String lastReason = "native-no-subscription";
        List<String> ids = new ArrayList<>();
        String cached = cachedActionId;
        if (cached != null && !cached.isEmpty()) ids.add(cached);
        if (!ids.contains(ACTION_ID_PRIMARY)) ids.add(ACTION_ID_PRIMARY);
        if (!ids.contains(ACTION_ID_FALLBACK)) ids.add(ACTION_ID_FALLBACK);
        boolean saw409 = false;
        for (String id : ids) {
            if (System.currentTimeMillis() > deadlineMs) break;
            Result r = postAction(cookie, userAgent, proxy, proxyUser,
                    proxyPass, deadlineMs, baseUrl, id, true);
            if (r.parsed != null) {
                cachedActionId = id;
                return r;
            }
            lastReason = r.reason;
            if (lastReason.startsWith("native-timeout")
                    || lastReason.startsWith("native-network")) return r;
            if ("native-http-409".equals(lastReason)) { saw409 = true; break; }
        }
        // 409 = action id basi/konflik deployment (bukti HP v1.2.2):
        // WAJIB discovery segar dari bundle lalu retry id baru, bukan
        // mengulang id bawaan lain yang sama-sama basi. Varian
        // includeAgreement:false dicoba untuk id segar (pola RH Tech)
        // sebelum true (pola Nexora/multi-akun).
        if (saw409) {
            cachedActionId = null;
            String found = discoverActionId(cookie, userAgent, proxy,
                    proxyUser, proxyPass, deadlineMs, baseUrl);
            if (found != null && !ids.contains(found)) {
                for (boolean agree : new boolean[]{false, true}) {
                    if (System.currentTimeMillis() > deadlineMs) break;
                    Result r = postAction(cookie, userAgent, proxy,
                            proxyUser, proxyPass, deadlineMs, baseUrl,
                            found, agree);
                    if (r.parsed != null) {
                        cachedActionId = found;
                        return r;
                    }
                    lastReason = r.reason;
                    if (lastReason.startsWith("native-timeout")
                            || lastReason.startsWith("native-network"))
                        return r;
                }
                return new Result(null, lastReason + " [409-discovery-id-baru-gagal]");
            }
            // Discovery tidak menemukan id baru: varian false id
            // bawaan sebagai usaha terakhir, alasan menyebutnya.
            for (String id : ids) {
                if (System.currentTimeMillis() > deadlineMs) break;
                Result r = postAction(cookie, userAgent, proxy, proxyUser,
                        proxyPass, deadlineMs, baseUrl, id, false);
                if (r.parsed != null) {
                    cachedActionId = id;
                    return r;
                }
                lastReason = r.reason;
            }
            return new Result(null, lastReason
                    + " [409-discovery-tidak-ketemu-id-baru]");
        }
        // Bukan 409: discovery belakangan seperti referensi.
        if (System.currentTimeMillis() + 4_000 < deadlineMs) {
            String found = discoverActionId(cookie, userAgent, proxy,
                    proxyUser, proxyPass, deadlineMs, baseUrl);
            if (found != null && !ids.contains(found)
                    && System.currentTimeMillis() < deadlineMs) {
                Result r = postAction(cookie, userAgent, proxy, proxyUser,
                        proxyPass, deadlineMs, baseUrl, found, true);
                if (r.parsed != null) {
                    cachedActionId = found;
                    return r;
                }
                lastReason = r.reason;
            }
        }
        return new Result(null, lastReason);
    }

    /** muse_headers referensi persis; accept dioverride pemanggil. */
    private static void museHeaders(HttpURLConnection c, String cookie,
                                    String accept) {
        c.setRequestProperty("Cookie", cookie);
        c.setRequestProperty("Origin", "https://muse.ai");
        c.setRequestProperty("Referer", "https://muse.ai/");
        c.setRequestProperty("Accept", accept);
        c.setRequestProperty("sec-ch-ua",
                "\"Chromium\";v=\"136\", \"Google Chrome\";v=\"136\", "
                + "\"Not.A/Brand\";v=\"99\"");
        c.setRequestProperty("sec-ch-ua-mobile", "?0");
        c.setRequestProperty("sec-ch-ua-platform", "\"macOS\"");
        c.setRequestProperty("sec-fetch-site", "same-origin");
        c.setRequestProperty("sec-fetch-mode", "cors");
        c.setRequestProperty("sec-fetch-dest", "empty");
        c.setRequestProperty("User-Agent", CHROME_UA);
    }

    /**
     * Auth check dulu seperti fetch_account_status referensi:
     * POST /api/auth/check {} -> 401/403 berarti sesi kedaluwarsa
     * (native-auth-<kode>), dibedakan dari 403 WAF pada action.
     * Kegagalan jaringan/timeout tidak menghalangi percobaan kuota.
     */
    private static String authCheck(String cookie, Proxy proxy,
                                    String proxyUser, String proxyPass,
                                    long deadlineMs, String baseUrl) {
        HttpURLConnection c = null;
        try {
            c = open(baseUrl + "/api/auth/check", proxy, proxyUser,
                    proxyPass, deadlineMs);
            c.setRequestMethod("POST");
            c.setDoOutput(true);
            museHeaders(c, cookie, "application/json");
            c.setRequestProperty("Content-Type", "application/json");
            byte[] body = "{}".getBytes(StandardCharsets.UTF_8);
            c.setFixedLengthStreamingMode(body.length);
            try (OutputStream os = c.getOutputStream()) { os.write(body); }
            int code = c.getResponseCode();
            readBody(c, code);
            if (code == 401 || code == 403) return "native-auth-" + code;
            return null;
        } catch (Exception e) {
            return null;
        } finally {
            if (c != null) c.disconnect();
        }
    }

    private static Result postAction(String cookie, String userAgent,
                                     Proxy proxy, String proxyUser,
                                     String proxyPass, long deadlineMs,
                                     String baseUrl, String actionId,
                                     boolean includeAgreement) {
        HttpURLConnection c = null;
        try {
            c = open(baseUrl + "/", proxy, proxyUser, proxyPass, deadlineMs);
            c.setRequestMethod("POST");
            c.setDoOutput(true);
            museHeaders(c, cookie, "text/x-component");
            c.setRequestProperty("Content-Type", "text/plain;charset=UTF-8");
            c.setRequestProperty("next-action", actionId);
            byte[] body = ("[{\"includeAgreement\":"
                    + includeAgreement + "}]")
                    .getBytes(StandardCharsets.UTF_8);
            c.setFixedLengthStreamingMode(body.length);
            try (OutputStream os = c.getOutputStream()) { os.write(body); }
            int code = c.getResponseCode();
            String text = readBody(c, code);
            JSONObject parsed = parseRsc(text);
            if (parsed != null) return new Result(parsed, "");
            if (code != 200) return new Result(null, "native-http-" + code);
            return new Result(null, "native-no-subscription");
        } catch (SocketTimeoutException e) {
            return new Result(null, "native-timeout");
        } catch (Exception e) {
            return new Result(null,
                    "native-network:" + e.getClass().getSimpleName());
        } finally {
            if (c != null) c.disconnect();
        }
    }

    /** Discovery: HTML beranda -> maks 12 bundle /_next/static/*.js. */
    private static String discoverActionId(String cookie, String userAgent,
                                           Proxy proxy, String proxyUser,
                                           String proxyPass, long deadlineMs,
                                           String baseUrl) {
        String html = getText(baseUrl + "/", cookie, userAgent, proxy,
                proxyUser, proxyPass, deadlineMs);
        if (html == null) return null;
        String direct = findActionId(html);
        if (direct != null) return direct;
        // Semua kemunculan /_next/static/*.js di HTML (src, preload
        // href, RSC payload), dedup, maks 24 — referensi memindai
        // kemunculan, bukan hanya atribut src.
        Matcher m = Pattern.compile(
                "(/_next/static/[^\"']+\\.js[^\"']*)").matcher(html);
        List<String> paths = new ArrayList<>();
        while (m.find() && paths.size() < 24) {
            String path = m.group(1).replace("\\u0026", "&");
            if (!paths.contains(path)) paths.add(path);
        }
        for (String path : paths) {
            if (System.currentTimeMillis() + 1_500 > deadlineMs) break;
            String js = getText(baseUrl + path, cookie, userAgent, proxy,
                    proxyUser, proxyPass, deadlineMs);
            if (js == null) continue;
            String found = findActionId(js);
            if (found != null) return found;
        }
        return null;
    }

    /**
     * Action id fetchSubscriptionAction di dalam bundle: hex 32-64
     * terpetik di dekat nama action (jendela 220 char, pola
     * referensi), termasuk bentuk createServerReference("id",...).
     */
    static String findActionId(String text) {
        // Persis extract_muse_sub_action_id_from_script referensi:
        // jendela 220 char SEBELUM nama action, sesudah
        // createServerReference terakhir di jendela itu, ambil hex
        // 32-64 terakhir. Cara lama (hex pertama dalam ±220) bisa
        // mengambil id action lain -> POST-nya 409.
        if (text == null) return null;
        String needle = "fetchSubscriptionAction";
        int pos = text.indexOf(needle);
        while (pos >= 0) {
            int start = Math.max(0, pos - 220);
            String slice = text.substring(start, pos);
            int ref = slice.lastIndexOf("createServerReference");
            String tail = ref >= 0 ? slice.substring(ref) : slice;
            String[] parts = tail.split("\"");
            for (int i = parts.length - 1; i >= 0; i--) {
                String part = parts[i];
                if (part.length() >= 32 && part.length() <= 64
                        && part.matches("[0-9a-fA-F]+")) return part;
            }
            pos = text.indexOf(needle, pos + needle.length());
        }
        return null;
    }

    private static String getText(String url, String cookie, String userAgent,
                                  Proxy proxy, String proxyUser,
                                  String proxyPass, long deadlineMs) {
        HttpURLConnection c = null;
        try {
            c = open(url, proxy, proxyUser, proxyPass, deadlineMs);
            c.setRequestMethod("GET");
            museHeaders(c, cookie == null ? "" : cookie,
                    "application/json");
            int code = c.getResponseCode();
            if (code != 200) return null;
            return readBody(c, code);
        } catch (Exception e) {
            return null;
        } finally {
            if (c != null) c.disconnect();
        }
    }

    private static HttpURLConnection open(String url, Proxy proxy,
                                          String proxyUser, String proxyPass,
                                          long deadlineMs) throws Exception {
        long remain = deadlineMs - System.currentTimeMillis();
        int timeout = (int) Math.max(1_000, Math.min(TIMEOUT_MS, remain));
        HttpURLConnection c = (HttpURLConnection)
                new URL(url).openConnection(proxy == null ? Proxy.NO_PROXY : proxy);
        c.setConnectTimeout(timeout);
        c.setReadTimeout(timeout);
        c.setInstanceFollowRedirects(false);
        if (proxyUser != null && !proxyUser.isEmpty()
                && proxy != null && proxy.type() == Proxy.Type.HTTP) {
            String cred = proxyUser + ":" + (proxyPass == null ? "" : proxyPass);
            c.setRequestProperty("Proxy-Authorization", "Basic "
                    + Base64.getEncoder().encodeToString(
                            cred.getBytes(StandardCharsets.UTF_8)));
        }
        return c;
    }

    private static String readBody(HttpURLConnection c, int code) {
        InputStream in = null;
        try {
            in = code >= 400 ? c.getErrorStream() : c.getInputStream();
            if (in == null) return "";
            ByteArrayOutputStream out = new ByteArrayOutputStream();
            byte[] buf = new byte[8192];
            int n;
            while ((n = in.read(buf)) > 0) {
                out.write(buf, 0, n);
                if (out.size() > BODY_CAP) break;
            }
            return new String(out.toByteArray(), StandardCharsets.UTF_8);
        } catch (Exception e) {
            return "";
        } finally {
            if (in != null) try { in.close(); } catch (Exception ignored) {}
        }
    }

    // ---------- parse RSC (cermin parseSubscriptionObject JS) ----------

    /** RSC per baris JSON; cari rekursif objek subscription. */
    static JSONObject parseRsc(String text) {
        if (text == null || !text.contains("\"subscription\"")) return null;
        for (String raw : text.split("\\r?\\n")) {
            String line = raw.trim();
            int colon = line.indexOf(':');
            String json = colon > 0 && colon <= 4
                    ? line.substring(colon + 1) : line;
            if (!json.startsWith("{")) continue;
            try {
                JSONObject sub = findSubscription(new JSONObject(json));
                if (sub != null) {
                    JSONObject parsed = parseSubscription(sub);
                    if (parsed != null) return parsed;
                }
            } catch (Exception ignored) {}
        }
        return null;
    }

    private static JSONObject findSubscription(Object node) {
        if (node instanceof JSONObject) {
            JSONObject o = (JSONObject) node;
            JSONObject sub = o.optJSONObject("subscription");
            if (sub != null && (sub.has("usage")
                    || sub.has("usageRowValueLabel")
                    || sub.has("topupRowValueLabel"))) return sub;
            Iterator<String> keys = o.keys();
            while (keys.hasNext()) {
                JSONObject found = findSubscription(o.opt(keys.next()));
                if (found != null) return found;
            }
        } else if (node instanceof JSONArray) {
            JSONArray a = (JSONArray) node;
            for (int i = 0; i < a.length(); i++) {
                JSONObject found = findSubscription(a.opt(i));
                if (found != null) return found;
            }
        }
        return null;
    }

    /** Bentuk hasil sama persis emit JS observer agar
     *  saveUsageParsed + format usage lama tidak berubah. */
    static JSONObject parseSubscription(JSONObject sub) {
        try {
            JSONObject usage = sub.optJSONObject("usage");
            if (usage == null) usage = new JSONObject();
            Integer weeklyPct = null;
            if (usage.has("percentUsed") && !usage.isNull("percentUsed"))
                weeklyPct = (int) Math.round(usage.optDouble("percentUsed"));
            if (weeklyPct == null) {
                Matcher wm = Pattern.compile("(\\d{1,3})\\s*%")
                        .matcher(sub.optString("usageRowValueLabel", ""));
                if (wm.find()) weeklyPct = Integer.parseInt(wm.group(1));
            }

            String resetText = sub.optString("statusSubtitle", "").trim();
            if (!resetText.isEmpty()) {
                resetText = resetText
                        .replaceFirst("(?i)^weekly\\s+limit\\s+resets?(?:\\s+on)?\\s+", "")
                        .replaceFirst("(?i)^batas\\s+mingguan\\s+(?:diatur\\s+ulang|reset)(?:\\s+pada)?\\s+", "")
                        .replaceFirst("(?i)^resets?(?:\\s+on)?\\s+", "")
                        .replaceFirst("(?i)^diatur\\s+ulang(?:\\s+pada)?\\s+", "")
                        .trim();
            } else if (usage.has("resetsAt") && !usage.isNull("resetsAt")) {
                long at = usage.optLong("resetsAt", 0);
                if (at > 0) {
                    long ms = at > 1_000_000_000_000L ? at : at * 1000;
                    resetText = new SimpleDateFormat("MMM d", Locale.US)
                            .format(new Date(ms));
                }
            }

            String planName = sub.optString("usageRowLabel", "").trim();
            if (planName.isEmpty()) {
                JSONObject tier = sub.optJSONObject("tier");
                if (tier != null) planName = tier.optString("name", "").trim();
            }

            Integer addPct = null;
            String addLeft = "";
            String topupLabel = sub.optString("topupRowValueLabel", "").trim();
            if (!topupLabel.isEmpty()) {
                Matcher am = Pattern.compile(
                        "(\\d{1,3})\\s*%\\s*(?:used|digunakan|terpakai)"
                                + "(?:\\s*\\(([^)]+)\\))?",
                        Pattern.CASE_INSENSITIVE).matcher(topupLabel);
                if (am.find()) {
                    addPct = Integer.parseInt(am.group(1));
                    if (am.group(2) != null) addLeft = am.group(2).trim();
                } else {
                    addLeft = topupLabel;
                }
            }
            double topupTotal = sub.optDouble("topupTotal", 0);
            double topupBalance = sub.optDouble("topupBalance", 0);
            if (addPct == null && topupTotal > 0
                    && sub.has("topupBalance") && !sub.isNull("topupBalance"))
                addPct = (int) Math.max(0, Math.min(100,
                        Math.round((1 - topupBalance / topupTotal) * 100)));
            if (addLeft.isEmpty() && topupBalance > 0)
                addLeft = String.valueOf(Math.round(topupBalance));
            boolean addPermanent = topupTotal > 0 || topupBalance > 0
                    || !sub.optString("topupRowLabel", "").trim().isEmpty();

            if (weeklyPct == null && addPct == null) return null;
            JSONObject out = new JSONObject();
            out.put("planName", planName);
            if (weeklyPct != null) out.put("weeklyUsedPercent", weeklyPct);
            out.put("weeklyResetText", resetText);
            if (addPct != null) out.put("additionalUsedPercent", addPct);
            out.put("additionalLeftText", addLeft);
            out.put("additionalPermanent", addPermanent);
            return out;
        } catch (Exception e) {
            return null;
        }
    }
}
