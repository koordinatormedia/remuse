package id.remuse.app;

import java.io.BufferedInputStream;
import java.io.ByteArrayOutputStream;
import java.io.EOFException;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Base64;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Semaphore;
import java.util.function.Consumer;

/**
 * Bridge proxy lokal per slot (v1.1.3, pola proxy bridge multi-akun-ai,
 * ditulis ulang sendiri): server HTTP kecil di 127.0.0.1 port acak yang
 * menyuntikkan kredensial ke proxy upstream, karena WebView/ProxyController
 * tidak bisa memberi username/password ke proxy.
 *
 * WebView diarahkan ke bridge ini tanpa login; bridge meneruskan ke
 * upstream HTTP (Proxy-Authorization: Basic) atau SOCKS5 (auth
 * username/password RFC 1929, nama domain dikirim ke proxy agar DNS
 * tidak bocor lokal). Mendukung CONNECT (HTTPS/WSS) dan HTTP biasa.
 *
 * Fail-closed: bridge/upstream gagal -> klien menerima 502 dan koneksi
 * ditutup; bridge tidak pernah meneruskan langsung ke tujuan. Kredensial
 * hanya hidup di memori objek ini, tidak pernah ditulis ke log/event
 * (listener hanya menerima kategori kegagalan tanpa host/kredensial).
 *
 * Catatan jujur: aplikasi lain di HP yang menemukan port acak ini bisa
 * ikut memakai proxy upstream selama slot terbuka (TCP lokal tidak punya
 * identitas pemanggil, dan WebView tidak bisa login ke bridge). Port
 * acak + bridge dimatikan saat slot ditutup/proxy berubah memperkecil,
 * bukan menghilangkan, risiko itu.
 *
 * Java murni (tanpa Android) agar bisa diuji di JVM.
 */
final class ProxyBridge {
    private static final int MAX_CONNECTIONS = 64;
    private static final int HEADER_MAX = 64 * 1024;
    private static final int CONNECT_TIMEOUT_MS = 15_000;
    private static final int HANDSHAKE_TIMEOUT_MS = 30_000;
    // Idle tunnel (mis. WebSocket/streaming diam) diputus sesudah ini;
    // Chromium membuka koneksi baru bila masih butuh.
    private static final int TUNNEL_IDLE_MS = 15 * 60_000;

    private final boolean socks;
    private final String upstreamHost;
    private final int upstreamPort;
    private final String user;
    private final String pass;
    private final Consumer<String> onFailure; // boleh null; tanpa kredensial
    private final Semaphore slots = new Semaphore(MAX_CONNECTIONS);
    private final Set<Socket> active = ConcurrentHashMap.newKeySet();
    private volatile ServerSocket server;
    private volatile boolean running = false;

    ProxyBridge(String type, String host, int port, String user, String pass,
                Consumer<String> onFailure) {
        String t = type == null ? "http" : type.trim().toLowerCase(Locale.US);
        this.socks = "socks5".equals(t) || "socks".equals(t);
        this.upstreamHost = host == null ? "" : host.trim();
        this.upstreamPort = port;
        this.user = user == null ? "" : user;
        this.pass = pass == null ? "" : pass;
        this.onFailure = onFailure;
    }

    /** Bind 127.0.0.1 port acak + thread accept. Lempar bila gagal bind. */
    synchronized int start() throws IOException {
        if (running) return server.getLocalPort();
        if (upstreamHost.isEmpty() || upstreamPort < 1 || upstreamPort > 65535)
            throw new IOException("upstream tidak valid");
        if (socks && (user.getBytes(StandardCharsets.UTF_8).length > 255
                || pass.getBytes(StandardCharsets.UTF_8).length > 255))
            throw new IOException("kredensial SOCKS5 terlalu panjang");
        ServerSocket s = new ServerSocket();
        s.setReuseAddress(false);
        s.bind(new InetSocketAddress(InetAddress.getByName("127.0.0.1"), 0), 64);
        server = s;
        running = true;
        Thread accept = new Thread(this::acceptLoop, "remuse-proxy-bridge");
        accept.setDaemon(true);
        accept.start();
        return s.getLocalPort();
    }

    boolean isRunning() {
        ServerSocket s = server;
        return running && s != null && !s.isClosed();
    }

    int localPort() {
        ServerSocket s = server;
        return s == null ? -1 : s.getLocalPort();
    }

    /** Matikan bridge + semua koneksi aktif (slot tutup/proxy berubah). */
    synchronized void stop() {
        running = false;
        ServerSocket s = server;
        server = null;
        if (s != null) try { s.close(); } catch (IOException ignored) {}
        for (Socket sock : active) closeQuietly(sock);
        active.clear();
    }

    private void acceptLoop() {
        while (running) {
            Socket client;
            try {
                ServerSocket s = server;
                if (s == null) break;
                client = s.accept();
            } catch (IOException e) {
                if (running) notifyFailure("bridge-accept-gagal");
                break; // server tertutup (stop) atau rusak: jangan direct
            }
            if (!slots.tryAcquire()) { // batas thread: tolak, jangan antre tanpa batas
                closeQuietly(client);
                continue;
            }
            active.add(client);
            Thread t = new Thread(() -> {
                try { handle(client); }
                finally {
                    active.remove(client);
                    closeQuietly(client);
                    slots.release();
                }
            }, "remuse-proxy-conn");
            t.setDaemon(true);
            t.start();
        }
    }

    private void handle(Socket client) {
        Socket upstream = null;
        try {
            client.setTcpNoDelay(true);
            client.setSoTimeout(HANDSHAKE_TIMEOUT_MS);
            BufferedInputStream cin = new BufferedInputStream(client.getInputStream());
            String head = readHeaderBlock(cin);
            if (head == null) return; // klien pergi sebelum request utuh
            Request req = Request.parse(head);
            if (req == null) { sendError(client, 400); return; }
            boolean connect = "CONNECT".equals(req.method);
            Target target = connect
                    ? Target.parseAuthority(req.target, 443)
                    : Target.parseHttpTarget(req.target, req.header("host"));
            if (target == null) { sendError(client, 400); return; }

            upstream = new Socket();
            active.add(upstream);
            upstream.setTcpNoDelay(true);
            upstream.connect(new InetSocketAddress(upstreamHost, upstreamPort),
                    CONNECT_TIMEOUT_MS);
            upstream.setSoTimeout(HANDSHAKE_TIMEOUT_MS);
            BufferedInputStream uin = new BufferedInputStream(upstream.getInputStream());
            OutputStream uout = upstream.getOutputStream();

            if (socks) {
                socksConnect(uin, uout, target);
                if (connect) {
                    writeAscii(client.getOutputStream(),
                            "HTTP/1.1 200 Connection Established\r\n\r\n");
                } else {
                    uout.write(req.rewriteForOrigin(target).getBytes(StandardCharsets.ISO_8859_1));
                    uout.flush();
                }
                tunnel(client, cin, upstream, uin);
            } else if (connect) {
                StringBuilder sb = new StringBuilder();
                sb.append("CONNECT ").append(target.authority()).append(" HTTP/1.1\r\n");
                sb.append("Host: ").append(target.authority()).append("\r\n");
                sb.append("Proxy-Authorization: ").append(basicAuth()).append("\r\n");
                sb.append("Proxy-Connection: close\r\n\r\n");
                uout.write(sb.toString().getBytes(StandardCharsets.ISO_8859_1));
                uout.flush();
                int status = readResponseStatus(uin);
                if (status != 200) {
                    notifyFailure(status == 407
                            ? "upstream-menolak-kredensial-407"
                            : "upstream-connect-ditolak-" + status);
                    sendError(client, 502);
                    return;
                }
                writeAscii(client.getOutputStream(),
                        "HTTP/1.1 200 Connection Established\r\n\r\n");
                tunnel(client, cin, upstream, uin);
            } else {
                uout.write(req.forwardToHttpProxy(basicAuth())
                        .getBytes(StandardCharsets.ISO_8859_1));
                uout.flush();
                forwardHttpResponse(client, cin, upstream, uin);
            }
        } catch (BridgeFailure e) {
            notifyFailure(e.category);
            sendErrorQuietly(client, 502);
        } catch (IOException e) {
            // Upstream tidak terjangkau/timeout/reset: 502, tidak direct.
            if (running) notifyFailure("upstream-gagal-" + e.getClass().getSimpleName());
            sendErrorQuietly(client, 502);
        } catch (RuntimeException e) {
            if (running) notifyFailure("bridge-error-" + e.getClass().getSimpleName());
            sendErrorQuietly(client, 502);
        } finally {
            if (upstream != null) {
                active.remove(upstream);
                closeQuietly(upstream);
            }
        }
    }

    /**
     * HTTP biasa via upstream HTTP: badan request dipompa di thread
     * terpisah selagi header respons dibaca di sini, agar 407 upstream
     * diubah jadi 502 jujur (WebView tidak diminta login ke bridge) dan
     * respons 1xx (100 Continue) diteruskan sebelum respons akhir.
     */
    private void forwardHttpResponse(Socket client, BufferedInputStream cin,
                                     Socket upstream, BufferedInputStream uin)
            throws IOException {
        // Badan request boleh mengalir lama; timeout handshake hanya
        // untuk header respons upstream.
        client.setSoTimeout(TUNNEL_IDLE_MS);
        Thread up = pumpThread(cin, client, upstream);
        OutputStream cout = client.getOutputStream();
        try {
            for (int interim = 0; ; interim++) {
                String head = readHeaderBlock(uin);
                if (head == null) throw new EOFException("upstream menutup tanpa respons");
                int status = statusOf(head);
                if (status == 407) {
                    notifyFailure("upstream-menolak-kredensial-407");
                    sendError(client, 502);
                    return;
                }
                cout.write(head.getBytes(StandardCharsets.ISO_8859_1));
                cout.flush();
                boolean isInterim = status >= 100 && status < 200 && status != 101;
                if (!isInterim || interim >= 4) break;
            }
            upstream.setSoTimeout(TUNNEL_IDLE_MS);
            pump(uin, upstream, client);
        } finally {
            closeQuietly(client);
            closeQuietly(upstream);
            joinQuietly(up);
        }
    }

    /** Pompa dua arah sampai salah satu sisi tutup/idle timeout. */
    private void tunnel(Socket client, BufferedInputStream cin,
                        Socket upstream, BufferedInputStream uin) {
        try {
            client.setSoTimeout(TUNNEL_IDLE_MS);
            upstream.setSoTimeout(TUNNEL_IDLE_MS);
        } catch (IOException ignored) {}
        Thread up = pumpThread(cin, client, upstream);
        pump(uin, upstream, client);
        closeQuietly(client);
        closeQuietly(upstream);
        joinQuietly(up);
    }

    private Thread pumpThread(InputStream in, Socket from, Socket to) {
        Thread t = new Thread(() -> pump(in, from, to), "remuse-proxy-pump");
        t.setDaemon(true);
        t.start();
        return t;
    }

    private static void pump(InputStream in, Socket from, Socket to) {
        byte[] buf = new byte[16 * 1024];
        try {
            OutputStream out = to.getOutputStream();
            int n;
            while ((n = in.read(buf)) >= 0) {
                if (n == 0) continue;
                out.write(buf, 0, n);
                out.flush();
            }
            try { to.shutdownOutput(); } catch (IOException ignored) {}
        } catch (IOException e) {
            // Timeout idle/reset/tutup paksa: akhiri kedua arah.
            closeQuietly(from);
            closeQuietly(to);
        }
    }

    // ---------- SOCKS5 (RFC 1928 + auth RFC 1929) ----------

    private void socksConnect(BufferedInputStream uin, OutputStream uout,
                              Target target) throws IOException {
        boolean auth = !user.isEmpty();
        uout.write(auth ? new byte[]{5, 2, 0, 2} : new byte[]{5, 1, 0});
        uout.flush();
        byte[] greet = readExactly(uin, 2);
        if (greet[0] != 5) throw new BridgeFailure("socks-bukan-socks5");
        if (greet[1] == 2) {
            if (!auth) throw new BridgeFailure("socks-minta-auth");
            byte[] u = user.getBytes(StandardCharsets.UTF_8);
            byte[] p = pass.getBytes(StandardCharsets.UTF_8);
            ByteArrayOutputStream b = new ByteArrayOutputStream();
            b.write(1); b.write(u.length); b.write(u);
            b.write(p.length); b.write(p);
            uout.write(b.toByteArray());
            uout.flush();
            byte[] reply = readExactly(uin, 2);
            if (reply[1] != 0) throw new BridgeFailure("socks-kredensial-ditolak");
        } else if (greet[1] != 0) {
            throw new BridgeFailure("socks-metode-auth-tidak-didukung");
        }
        ByteArrayOutputStream b = new ByteArrayOutputStream();
        b.write(5); b.write(1); b.write(0); // CONNECT
        String host = target.host;
        if (isIpv4(host)) {
            b.write(1);
            for (String part : host.split("\\.")) b.write(Integer.parseInt(part));
        } else if (host.contains(":")) { // literal IPv6, tanpa DNS
            byte[] addr = InetAddress.getByName(host).getAddress();
            if (addr.length != 16) throw new BridgeFailure("socks-alamat-tidak-valid");
            b.write(4); b.write(addr);
        } else { // domain: DNS diselesaikan di proxy, tidak bocor lokal
            byte[] name = host.getBytes(StandardCharsets.UTF_8);
            if (name.length == 0 || name.length > 255)
                throw new BridgeFailure("socks-alamat-tidak-valid");
            b.write(3); b.write(name.length); b.write(name);
        }
        b.write((target.port >>> 8) & 0xFF);
        b.write(target.port & 0xFF);
        uout.write(b.toByteArray());
        uout.flush();
        byte[] head = readExactly(uin, 4);
        if (head[0] != 5) throw new BridgeFailure("socks-bukan-socks5");
        int rep = head[1] & 0xFF;
        int atyp = head[3] & 0xFF;
        int addrLen;
        if (atyp == 1) addrLen = 4;
        else if (atyp == 4) addrLen = 16;
        else if (atyp == 3) addrLen = readExactly(uin, 1)[0] & 0xFF;
        else throw new BridgeFailure("socks-balasan-tidak-valid");
        readExactly(uin, addrLen + 2); // alamat+port ikatan, dibuang
        if (rep != 0) throw new BridgeFailure("socks-connect-ditolak-" + rep);
    }

    private static boolean isIpv4(String host) {
        String[] parts = host.split("\\.", -1);
        if (parts.length != 4) return false;
        for (String part : parts) {
            if (part.isEmpty() || part.length() > 3) return false;
            for (int i = 0; i < part.length(); i++)
                if (!Character.isDigit(part.charAt(i))) return false;
            if (Integer.parseInt(part) > 255) return false;
        }
        return true;
    }

    // ---------- bantu HTTP ----------

    private String basicAuth() {
        String raw = user + ":" + pass;
        return "Basic " + Base64.getEncoder()
                .encodeToString(raw.getBytes(StandardCharsets.UTF_8));
    }

    /** Baca blok header sampai baris kosong; null bila EOF sebelum utuh. */
    private static String readHeaderBlock(InputStream in) throws IOException {
        ByteArrayOutputStream b = new ByteArrayOutputStream(1024);
        int state = 0; // kemajuan pencocokan \r\n\r\n atau \n\n
        int c;
        while ((c = in.read()) >= 0) {
            b.write(c);
            if (b.size() > HEADER_MAX) throw new IOException("header terlalu besar");
            if (c == '\r') { if (state == 0 || state == 2) state++; else state = 1; }
            else if (c == '\n') {
                if (state == 1) state = 2;
                else if (state == 3 || state == 2) {
                    // state 2 dari "\n" sesudah "\r\n" baris kosong versi LF
                    if (state == 3) break;
                    // "\r\n\n": terima juga
                    break;
                } else state = 2;
                // "\n\n" murni: state 2 lalu '\n' lagi tertangkap cabang state==2
            } else state = 0;
        }
        if (c < 0) return null;
        return b.toString(StandardCharsets.ISO_8859_1.name());
    }

    private static int statusOf(String head) {
        // "HTTP/1.1 200 ..." -> 200; -1 bila tidak terbaca
        try {
            int sp1 = head.indexOf(' ');
            int sp2 = head.indexOf(' ', sp1 + 1);
            if (sp1 < 0 || sp2 < 0) return -1;
            return Integer.parseInt(head.substring(sp1 + 1, sp2).trim());
        } catch (RuntimeException e) { return -1; }
    }

    private int readResponseStatus(BufferedInputStream uin) throws IOException {
        for (int i = 0; i < 5; i++) {
            String head = readHeaderBlock(uin);
            if (head == null) throw new EOFException("upstream menutup tanpa respons");
            int status = statusOf(head);
            if (status >= 100 && status < 200) continue; // interim, baca berikutnya
            return status;
        }
        return -1;
    }

    private static byte[] readExactly(InputStream in, int n) throws IOException {
        byte[] buf = new byte[n];
        int off = 0;
        while (off < n) {
            int r = in.read(buf, off, n - off);
            if (r < 0) throw new EOFException("upstream menutup di tengah handshake");
            off += r;
        }
        return buf;
    }

    private void notifyFailure(String category) {
        Consumer<String> cb = onFailure;
        if (cb == null) return;
        try { cb.accept(category); } catch (RuntimeException ignored) {}
    }

    private static void writeAscii(OutputStream out, String s) throws IOException {
        out.write(s.getBytes(StandardCharsets.ISO_8859_1));
        out.flush();
    }

    private static void sendError(Socket client, int status) throws IOException {
        String reason = status == 400 ? "Bad Request" : "Bad Gateway";
        String body = status == 400
                ? "Permintaan proxy tidak valid.\n"
                : "Proxy upstream tidak terjangkau atau menolak koneksi. "
                        + "Halaman tidak dimuat langsung.\n";
        byte[] bodyBytes = body.getBytes(StandardCharsets.UTF_8);
        OutputStream out = client.getOutputStream();
        writeAscii(out, "HTTP/1.1 " + status + " " + reason + "\r\n"
                + "Content-Type: text/plain; charset=utf-8\r\n"
                + "Content-Length: " + bodyBytes.length + "\r\n"
                + "Connection: close\r\n\r\n");
        out.write(bodyBytes);
        out.flush();
    }

    private static void sendErrorQuietly(Socket client, int status) {
        try { sendError(client, status); } catch (IOException ignored) {}
    }

    private static void closeQuietly(Socket s) {
        if (s != null) try { s.close(); } catch (IOException ignored) {}
    }

    private static void joinQuietly(Thread t) {
        try { t.join(2_000); } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    /** Kegagalan berkategori untuk log jujur; tidak membawa kredensial. */
    private static final class BridgeFailure extends IOException {
        final String category;
        BridgeFailure(String category) { super(category); this.category = category; }
    }

    /** Tujuan akhir (host/port) + bentuk origin untuk HTTP biasa. */
    private static final class Target {
        final String host;
        final int port;
        final String originForm;

        private Target(String host, int port, String originForm) {
            this.host = host;
            this.port = port;
            this.originForm = originForm;
        }

        /** "host:port" bersih (IPv6 berkurung, tanpa userinfo). */
        String authority() {
            return (host.contains(":") ? "[" + host + "]" : host) + ":" + port;
        }

        /** "host:port" / "[ipv6]:port" / "host" (port bawaan). */
        static Target parseAuthority(String authority, int defaultPort) {
            if (authority == null) return null;
            String a = authority.trim();
            int at = a.lastIndexOf('@');
            if (at >= 0) a = a.substring(at + 1); // userinfo tidak diteruskan
            String host;
            int port = defaultPort;
            if (a.startsWith("[")) {
                int close = a.indexOf(']');
                if (close < 0) return null;
                host = a.substring(1, close);
                String rest = a.substring(close + 1);
                if (rest.startsWith(":")) {
                    port = parsePort(rest.substring(1));
                    if (port < 0) return null;
                } else if (!rest.isEmpty()) return null;
            } else {
                int colon = a.lastIndexOf(':');
                if (colon >= 0 && a.indexOf(':') == colon) {
                    host = a.substring(0, colon);
                    port = parsePort(a.substring(colon + 1));
                    if (port < 0) return null;
                } else host = a; // tanpa port, atau IPv6 tanpa kurung (jarang)
            }
            host = host.trim();
            if (host.isEmpty() || host.contains(" ") || host.contains("/")) return null;
            return new Target(host, port, "/");
        }

        /** Target HTTP biasa: absolute-form, origin-form, atau "*". */
        static Target parseHttpTarget(String target, String hostHeader) {
            if (target == null || target.isEmpty()) return null;
            int schemeEnd = target.indexOf("://");
            if (schemeEnd > 0) {
                String scheme = target.substring(0, schemeEnd)
                        .toLowerCase(Locale.US);
                if (!"http".equals(scheme)) return null; // https wajib CONNECT
                String rest = target.substring(schemeEnd + 3);
                int slash = rest.indexOf('/');
                int q = rest.indexOf('?');
                int authEnd = rest.length();
                if (slash >= 0) authEnd = Math.min(authEnd, slash);
                if (q >= 0) authEnd = Math.min(authEnd, q);
                Target t = parseAuthority(rest.substring(0, authEnd), 80);
                if (t == null) return null;
                String origin = authEnd < rest.length() ? rest.substring(authEnd) : "/";
                if (origin.startsWith("?")) origin = "/" + origin;
                return new Target(t.host, t.port, origin);
            }
            if (target.startsWith("/") || "*".equals(target)) {
                Target t = parseAuthority(hostHeader, 80);
                if (t == null) return null;
                return new Target(t.host, t.port, target);
            }
            return null;
        }

        private static int parsePort(String s) {
            try {
                int p = Integer.parseInt(s.trim());
                return p >= 1 && p <= 65535 ? p : -1;
            } catch (RuntimeException e) { return -1; }
        }
    }

    /** Request klien yang sudah terparse; header asli dipertahankan urutannya. */
    private static final class Request {
        final String method;
        final String target;
        final String version;
        final List<String[]> headers; // {nama, nilai}

        private Request(String method, String target, String version,
                        List<String[]> headers) {
            this.method = method;
            this.target = target;
            this.version = version;
            this.headers = headers;
        }

        static Request parse(String head) {
            String[] lines = head.split("\r\n|\n", -1);
            if (lines.length == 0) return null;
            String[] first = lines[0].trim().split(" +", -1);
            if (first.length != 3 || !first[2].startsWith("HTTP/")) return null;
            String method = first[0].toUpperCase(Locale.US);
            if (!method.matches("[A-Z][A-Z0-9_-]*")) return null;
            List<String[]> headers = new ArrayList<>();
            for (int i = 1; i < lines.length; i++) {
                String line = lines[i];
                if (line.isEmpty()) break;
                if ((line.startsWith(" ") || line.startsWith("\t"))
                        && !headers.isEmpty()) { // lipatan header lama
                    String[] last = headers.get(headers.size() - 1);
                    last[1] = last[1] + " " + line.trim();
                    continue;
                }
                int colon = line.indexOf(':');
                if (colon <= 0) return null;
                headers.add(new String[]{
                        line.substring(0, colon).trim(),
                        line.substring(colon + 1).trim()});
            }
            return new Request(method, first[1], first[2], headers);
        }

        String header(String name) {
            for (String[] h : headers)
                if (h[0].equalsIgnoreCase(name)) return h[1];
            return null;
        }

        private boolean isUpgrade() {
            String up = header("upgrade");
            String conn = header("connection");
            return up != null && conn != null
                    && conn.toLowerCase(Locale.US).contains("upgrade");
        }

        /**
         * Teruskan ke upstream HTTP apa adanya (absolute-form), suntik
         * Proxy-Authorization, buang Proxy-Authorization/Proxy-Connection
         * dari klien. Connection: close dipaksa (kecuali Upgrade) agar
         * request berikutnya di koneksi yang sama tidak lolos tanpa auth.
         */
        String forwardToHttpProxy(String basicAuth) {
            boolean upgrade = isUpgrade();
            StringBuilder sb = new StringBuilder();
            sb.append(method).append(' ').append(target).append(' ')
                    .append(version).append("\r\n");
            for (String[] h : headers) {
                String n = h[0].toLowerCase(Locale.US);
                if (n.equals("proxy-authorization") || n.equals("proxy-connection"))
                    continue;
                if (n.equals("connection") && !upgrade) continue;
                sb.append(h[0]).append(": ").append(h[1]).append("\r\n");
            }
            sb.append("Proxy-Authorization: ").append(basicAuth).append("\r\n");
            if (!upgrade) {
                sb.append("Proxy-Connection: close\r\n");
                sb.append("Connection: close\r\n");
            }
            sb.append("\r\n");
            return sb.toString();
        }

        /** Bentuk origin-form untuk tujuan akhir lewat SOCKS5. */
        String rewriteForOrigin(Target target) {
            boolean upgrade = isUpgrade();
            StringBuilder sb = new StringBuilder();
            sb.append(method).append(' ').append(target.originForm).append(' ')
                    .append(version).append("\r\n");
            boolean hasHost = false;
            for (String[] h : headers) {
                String n = h[0].toLowerCase(Locale.US);
                if (n.equals("proxy-authorization") || n.equals("proxy-connection"))
                    continue;
                if (n.equals("connection") && !upgrade) continue;
                if (n.equals("host")) hasHost = true;
                sb.append(h[0]).append(": ").append(h[1]).append("\r\n");
            }
            if (!hasHost) {
                String host = target.host.contains(":")
                        ? "[" + target.host + "]" : target.host;
                if (target.port != 80) host += ":" + target.port;
                sb.append("Host: ").append(host).append("\r\n");
            }
            if (!upgrade) sb.append("Connection: close\r\n");
            sb.append("\r\n");
            return sb.toString();
        }
    }
}
