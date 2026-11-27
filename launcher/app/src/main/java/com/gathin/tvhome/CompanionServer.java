package com.gathin.tvhome;

import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.net.Uri;
import android.os.SystemClock;
import android.util.Log;

import org.json.JSONException;
import org.json.JSONObject;

import java.io.BufferedInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.Inet4Address;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.net.SocketTimeoutException;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.util.Locale;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.SynchronousQueue;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;

/**
 * The phone remote's way into the TV: a tiny HTTP server on the TV's Tailscale address only (never on home Wi-Fi),
 * answering only Tailscale addresses, and after pairing only the paired phone (its Tailscale address plus a secret
 * token). Read-only Now Playing plus a few supervision actions; no ADB, no other server.
 *
 * Pairing: the phone asks for a code (POST /v1/pair/start), the TV shows 6 digits on screen, the phone sends them
 * back (POST /v1/pair/finish) and gets a token. Someone has to be at the TV to read the code. Pairing again replaces
 * the old phone.
 *
 *   GET  /v1/hello                      {"app":"tvhome","paired":true}            (no token)
 *   POST /v1/pair/start                 shows the code on the TV                  (no token)
 *   POST /v1/pair/finish {"code":"…"}   {"token":"…"}                            (no token)
 *   GET  /v1/now?since=N                Now Playing; waits up to 25 s for a change newer than N
 *   GET  /v1/art                        JPEG of the current artwork (404 when none)
 *   POST /v1/pause | /v1/play           pause, or resume when paused
 *   POST /v1/stop                       pause and go to this home screen
 *   POST /v1/open {"url":"…"}           open a YouTube link in YouTube
 *   POST /v1/warn {"text":"…"}          pause and show a full-screen message; /v1/warn/clear closes it
 */
final class CompanionServer {

    static final int PORT = 8765;
    private static final String TAG = "Companion";
    private static final String PREFS = "companion";
    private static final long WAIT_MS = 25_000;
    private static final long CODE_LIFETIME_MS = 3 * 60_000;
    private static final int MAX_CODE_TRIES = 5;
    private static final int MAX_BODY = 8 * 1024;

    private final Context ctx;
    private final SecureRandom random = new SecureRandom();
    private final ExecutorService workers = new ThreadPoolExecutor(0, 6, 30, TimeUnit.SECONDS,
            new SynchronousQueue<>(), new ThreadPoolExecutor.AbortPolicy());
    private volatile boolean running;
    private volatile ServerSocket socket;
    private Thread acceptor;

    // Pairing code currently on screen.
    private String code;
    private long codeUntil;
    private int codeTries;

    CompanionServer(Context ctx) {
        this.ctx = ctx;
    }

    void start() {
        running = true;
        acceptor = new Thread(this::acceptLoop, "companion");
        acceptor.setPriority(Thread.MIN_PRIORITY);
        acceptor.start();
    }

    void stop() {
        running = false;
        closeSocket();
        if (acceptor != null) acceptor.interrupt();
        workers.shutdownNow();
    }

    // ---- listening on the Tailscale address, following it as Tailscale comes and goes ----------------

    private void acceptLoop() {
        Inet4Address bound = null;
        while (running) {
            Inet4Address addr = Tailnet.address();
            if (addr == null || !addr.equals(bound)) {
                closeSocket();
                bound = null;
                if (addr != null) {
                    try {
                        ServerSocket s = new ServerSocket();
                        s.setReuseAddress(true);
                        s.bind(new InetSocketAddress(addr, PORT), 8);
                        s.setSoTimeout(20_000);   // wake up now and then to check the address again
                        socket = s;
                        bound = addr;
                        Log.i(TAG, "listening on " + addr.getHostAddress() + ":" + PORT);
                    } catch (IOException e) {
                        Log.w(TAG, "can't listen on " + addr.getHostAddress(), e);
                    }
                }
            }
            ServerSocket s = socket;
            if (s == null) {
                sleep(20_000);
                continue;
            }
            try {
                Socket client = s.accept();
                try {
                    workers.execute(() -> serve(client));
                } catch (RuntimeException busy) {
                    closeQuietly(client);
                }
            } catch (SocketTimeoutException ignored) {
            } catch (IOException e) {
                if (running) Log.i(TAG, "listener closed: " + e.getMessage());
                closeSocket();
                bound = null;
                sleep(2_000);
            }
        }
    }

    private void closeSocket() {
        ServerSocket s = socket;
        socket = null;
        if (s != null) {
            try {
                s.close();
            } catch (IOException ignored) {
            }
        }
    }

    private static void sleep(long ms) {
        try {
            Thread.sleep(ms);
        } catch (InterruptedException ignored) {
        }
    }

    // ---- one request -------------------------------------------------------------------------------

    private static final class Request {
        String method, path, query, token;
        byte[] body = new byte[0];
        InetAddress from;
    }

    private void serve(Socket client) {
        try (Socket c = client) {
            c.setSoTimeout(10_000);
            InetAddress from = c.getInetAddress();
            if (!Tailnet.isTailnet(from)) return;   // only Tailscale peers, never anything else
            Request r = read(c.getInputStream());
            if (r == null) return;
            r.from = from;
            c.setSoTimeout((int) WAIT_MS + 10_000);
            handle(r, c.getOutputStream());
        } catch (IOException e) {
            Log.d(TAG, "request failed: " + e.getMessage());
        } catch (RuntimeException e) {
            Log.w(TAG, "request failed", e);
        }
    }

    private static Request read(InputStream raw) throws IOException {
        InputStream in = new BufferedInputStream(raw);
        String line = readLine(in);
        if (line == null) return null;
        String[] parts = line.split(" ");
        if (parts.length < 2) return null;
        Request r = new Request();
        r.method = parts[0];
        String target = parts[1];
        int q = target.indexOf('?');
        r.path = q < 0 ? target : target.substring(0, q);
        r.query = q < 0 ? "" : target.substring(q + 1);
        int length = 0;
        for (int i = 0; i < 50; i++) {
            String h = readLine(in);
            if (h == null || h.isEmpty()) break;
            int colon = h.indexOf(':');
            if (colon < 0) continue;
            String name = h.substring(0, colon).trim().toLowerCase(Locale.ROOT);
            String value = h.substring(colon + 1).trim();
            if (name.equals("content-length")) length = Integer.parseInt(value);
            else if (name.equals("authorization") && value.startsWith("Bearer ")) r.token = value.substring(7).trim();
        }
        if (length < 0 || length > MAX_BODY) return null;
        r.body = new byte[length];
        int got = 0;
        while (got < length) {
            int n = in.read(r.body, got, length - got);
            if (n < 0) return null;
            got += n;
        }
        return r;
    }

    private static String readLine(InputStream in) throws IOException {
        ByteArrayOutputStream b = new ByteArrayOutputStream();
        int ch;
        while ((ch = in.read()) >= 0) {
            if (ch == '\n') break;
            if (ch != '\r') b.write(ch);
            if (b.size() > 4096) return null;
        }
        if (ch < 0 && b.size() == 0) return null;
        return b.toString("UTF-8");
    }

    private void handle(Request r, OutputStream out) throws IOException {
        String route = r.method + " " + r.path;
        try {
            switch (route) {
                case "GET /v1/hello":
                    json(out, 200, new JSONObject().put("app", "tvhome").put("paired", pairedIp() != null));
                    return;
                case "POST /v1/pair/start":
                    startPairing();
                    json(out, 200, new JSONObject().put("description", "code shown on the TV"));
                    return;
                case "POST /v1/pair/finish":
                    finishPairing(r, out);
                    return;
                default:
            }
            if (!authorized(r)) {
                json(out, 401, new JSONObject().put("description", "not paired"));
                return;
            }
            switch (route) {
                case "GET /v1/now": {
                    long since = 0;
                    for (String kv : r.query.split("&")) if (kv.startsWith("since=")) since = parseLong(kv.substring(6));
                    NowPlayingService.Snapshot s = NowPlayingService.awaitChange(since, WAIT_MS);
                    json(out, 200, toJson(s));
                    return;
                }
                case "GET /v1/art": {
                    byte[] jpg = NowPlayingService.art();
                    if (jpg == null) json(out, 404, new JSONObject().put("description", "no picture"));
                    else send(out, 200, "image/jpeg", jpg);
                    return;
                }
                case "POST /v1/pause":
                    ok(out, NowPlayingService.pause());
                    return;
                case "POST /v1/play":
                    ok(out, NowPlayingService.play());
                    return;
                case "POST /v1/stop":
                    NowPlayingService.pause();
                    NowPlayingService.launch(ctx, new Intent(ctx, MainActivity.class));
                    ok(out, true);
                    return;
                case "POST /v1/open": {
                    Uri uri = youtubeLink(body(r).optString("url"));
                    if (uri == null) {
                        json(out, 400, new JSONObject().put("description", "not a YouTube link"));
                        return;
                    }
                    WarningActivity.close();
                    NowPlayingService.launch(ctx, new Intent(Intent.ACTION_VIEW, uri)
                            .setPackage(NowPlayingService.YOUTUBE));
                    ok(out, true);
                    return;
                }
                case "POST /v1/warn": {
                    String text = body(r).optString("text").trim();
                    if (text.isEmpty()) text = "This video isn't suitable. Please choose something else.";
                    if (text.length() > 200) text = text.substring(0, 200);
                    NowPlayingService.pause();
                    WarningActivity.show(ctx, WarningActivity.KIND_WARNING, text);
                    ok(out, true);
                    return;
                }
                case "POST /v1/warn/clear":
                    WarningActivity.close();
                    ok(out, true);
                    return;
                default:
                    json(out, 404, new JSONObject().put("description", "unknown"));
            }
        } catch (JSONException e) {
            json(out, 400, "{\"description\":\"bad request\"}");
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    private static JSONObject toJson(NowPlayingService.Snapshot s) throws JSONException {
        return new JSONObject()
                .put("version", s.version)
                .put("listening", NowPlayingService.isRunning())
                .put("app", s.app == null ? JSONObject.NULL : s.app)
                .put("title", s.title == null ? JSONObject.NULL : s.title)
                .put("channel", s.channel == null ? JSONObject.NULL : s.channel)
                .put("state", s.state)
                .put("mediaId", s.mediaId == null ? JSONObject.NULL : s.mediaId)
                .put("positionMs", s.positionMs)
                .put("positionAt", s.positionAt)
                .put("durationMs", s.durationMs)
                .put("updatedAt", s.updatedAt)
                .put("art", s.artVersion)
                .put("keys", s.keys);
    }

    /** Only https YouTube links (youtube.com, youtu.be), so the phone can't open anything else on the TV. */
    static Uri youtubeLink(String s) {
        if (s == null) return null;
        Uri u = Uri.parse(s.trim());
        String host = u.getHost() == null ? "" : u.getHost().toLowerCase(Locale.ROOT);
        boolean yt = host.equals("youtube.com") || host.endsWith(".youtube.com") || host.equals("youtu.be");
        return yt && "https".equalsIgnoreCase(u.getScheme()) ? u : null;
    }

    // ---- pairing -----------------------------------------------------------------------------------

    private synchronized void startPairing() {
        code = String.format(Locale.ROOT, "%06d", random.nextInt(1_000_000));
        codeUntil = SystemClock.uptimeMillis() + CODE_LIFETIME_MS;
        codeTries = 0;
        Log.i(TAG, "pairing code shown");
        WarningActivity.show(ctx, WarningActivity.KIND_PAIR, code.substring(0, 3) + " " + code.substring(3));
    }

    private void finishPairing(Request r, OutputStream out) throws IOException, JSONException {
        String typed = body(r).optString("code").replaceAll("\\D", "");
        String token;
        synchronized (this) {
            boolean live = code != null && SystemClock.uptimeMillis() < codeUntil;
            if (!live || ++codeTries > MAX_CODE_TRIES) {
                code = null;
                json(out, 403, new JSONObject().put("description", "code expired"));
                return;
            }
            if (!MessageDigest.isEqual(code.getBytes(StandardCharsets.UTF_8), typed.getBytes(StandardCharsets.UTF_8))) {
                json(out, 403, new JSONObject().put("description", "wrong code"));
                return;
            }
            code = null;
            byte[] t = new byte[32];
            random.nextBytes(t);
            token = hex(t);
            prefs().edit()
                    .putString("phone_ip", r.from.getHostAddress())
                    .putString("token_sha256", hex(sha256(token)))
                    .apply();
        }
        Log.i(TAG, "paired with " + r.from.getHostAddress());
        WarningActivity.close();
        json(out, 200, new JSONObject().put("token", token));
    }

    private boolean authorized(Request r) {
        String ip = pairedIp(), hash = prefs().getString("token_sha256", null);
        if (ip == null || hash == null || r.token == null) return false;
        if (!ip.equals(r.from.getHostAddress())) return false;
        return MessageDigest.isEqual(hash.getBytes(StandardCharsets.US_ASCII),
                hex(sha256(r.token)).getBytes(StandardCharsets.US_ASCII));
    }

    private String pairedIp() {
        return prefs().getString("phone_ip", null);
    }

    private SharedPreferences prefs() {
        return ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE);
    }

    // ---- small helpers -----------------------------------------------------------------------------

    private static JSONObject body(Request r) throws JSONException {
        if (r.body.length == 0) return new JSONObject();
        return new JSONObject(new String(r.body, StandardCharsets.UTF_8));
    }

    private static void ok(OutputStream out, boolean done) throws IOException {
        json(out, done ? 200 : 409, done ? "{\"description\":\"OK\"}" : "{\"description\":\"nothing playing\"}");
    }

    private static void json(OutputStream out, int status, JSONObject o) throws IOException {
        json(out, status, o.toString());
    }

    private static void json(OutputStream out, int status, String body) throws IOException {
        send(out, status, "application/json; charset=utf-8", body.getBytes(StandardCharsets.UTF_8));
    }

    private static void send(OutputStream out, int status, String type, byte[] body) throws IOException {
        String head = "HTTP/1.1 " + status + " " + (status == 200 ? "OK" : "Error") + "\r\n"
                + "Content-Type: " + type + "\r\n"
                + "Content-Length: " + body.length + "\r\n"
                + "Cache-Control: no-store\r\n"
                + "Connection: close\r\n\r\n";
        out.write(head.getBytes(StandardCharsets.US_ASCII));
        out.write(body);
        out.flush();
    }

    private static long parseLong(String s) {
        try {
            return Long.parseLong(s);
        } catch (NumberFormatException e) {
            return 0;
        }
    }

    private static byte[] sha256(String s) {
        try {
            return MessageDigest.getInstance("SHA-256").digest(s.getBytes(StandardCharsets.UTF_8));
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }

    private static String hex(byte[] b) {
        StringBuilder sb = new StringBuilder(b.length * 2);
        for (byte x : b) sb.append(String.format(Locale.ROOT, "%02x", x));
        return sb.toString();
    }

    private static void closeQuietly(Socket s) {
        try {
            s.close();
        } catch (IOException ignored) {
        }
    }
}
