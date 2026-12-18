package local.astra.media;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.Proxy;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.security.cert.Certificate;
import java.security.cert.CertificateException;
import java.security.cert.CertificateExpiredException;
import java.security.cert.CertificateNotYetValidException;
import java.security.cert.X509Certificate;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.Executor;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.regex.Pattern;
import javax.net.ssl.HostnameVerifier;
import javax.net.ssl.HttpsURLConnection;
import javax.net.ssl.SSLContext;
import javax.net.ssl.SSLHandshakeException;
import javax.net.ssl.SSLPeerUnverifiedException;
import javax.net.ssl.SSLSession;
import javax.net.ssl.SSLSocketFactory;
import javax.net.ssl.TrustManager;
import javax.net.ssl.X509TrustManager;
import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

/**
 * Talks to the laptop session through one of three fixed endpoints chosen by SessionStore.Mode.
 * No caller can supply a host or URL. Nothing here is logged, and tokens only ever appear in paths.
 *
 * Speaks to both servers: tools/media.py (v1: pair, catalog, ranges) and tools/astra_server.py
 * (schema 2: adds thumb, subtitles, progress, revoke, live cast). The v2-only calls are skipped on
 * a v1 server; the cast calls are only reached once a catalog has announced cast_active.
 */
final class CatalogClient {
    private static final String LOOPBACK = "127.0.0.1", PROJLAB = "10.77.42.1";
    private static final int HTTP_PORT = 18080, TLS_PORT = 18443;
    private static final int MAX_ITEMS = 100, MAX_CATALOG = 262144, MAX_THUMB = 65536;
    private static final int MAX_SUBTITLES = 524288, MAX_CUES = 4000;
    private static final long MAX_MS = 48L * 3600 * 1000;
    /** A 2 s 720p segment is about 0.8 MiB at the laptop's 3 Mbit/s; 8 MiB leaves room for bursts. */
    private static final int MAX_CAST_SEGMENT = 8 * 1024 * 1024, MAX_CAST_PLAYLIST = 65536;
    /** The only two shapes of live-cast file the laptop serves, as tools/cast.py SEGMENT_NAME_RE. */
    static final Pattern CAST_ARTIFACT = Pattern.compile("(?:stream\\.m3u8|seg_[0-9]{1,6}\\.ts)");
    /** The laptop's own allowlist (tools/cast.py ALLOWED_WINDOW_CONTROLS). Nothing else is ever sent. */
    private static final Set<String> CAST_ACTIONS = new HashSet<>(Arrays.asList(
            "play_pause", "seek_back", "seek_forward", "vol_up", "vol_down", "fullscreen"));
    private static final Pattern CODE = Pattern.compile("[0-9]{6}");
    private static final Pattern TOKEN = Pattern.compile("[A-Za-z0-9_-]{16,128}");
    private static final Pattern ITEM = Pattern.compile("[0-9a-f]{32}");
    /** A typed short pin (first 48 bits) or the full 256-bit pin baked into the build. */
    private static final Pattern PIN = Pattern.compile("[0-9a-f]{12}|[0-9a-f]{64}");

    /**
     * One SSLSocketFactory per pin, reused across connections. The server closes every connection,
     * so each 128 KiB media block is a new TLS connection: a shared context lets them resume the
     * TLS session instead of paying a full handshake per block.
     */
    private static final Object TLS_LOCK = new Object();
    private static String cachedPin;
    private static SSLSocketFactory cachedFactory;
    private static String cachedVerifierKey;
    private static HostnameVerifier cachedVerifier;

    /** Schema announced by the paired server. Below 2 the v2-only endpoints are never called. */
    private static volatile int serverSchema;

    /**
     * Serial worker for progress reports, quiet catalog refreshes and revoke. One thread on purpose:
     * the progress report queued when the player pauses must reach the laptop before the catalog
     * refresh queued when the library resumes, or Continue Watching would show stale progress.
     * The queue is bounded and drops the oldest job, so a dead laptop cannot pile work up.
     */
    private static final ThreadPoolExecutor BACKGROUND = new ThreadPoolExecutor(1, 1, 30, TimeUnit.SECONDS,
            new ArrayBlockingQueue<Runnable>(8), new ThreadPoolExecutor.DiscardOldestPolicy());
    static { BACKGROUND.allowCoreThreadTimeOut(true); }

    static final class Item {
        final String id, title, kind, series;
        final int season, episode, year;
        final long durationMs, positionMs;
        final boolean hasThumb, hasSubtitle;

        Item(String id, String title, String kind, String series, int season, int episode, int year,
                long durationMs, long positionMs, boolean hasThumb, boolean hasSubtitle) {
            this.id = id;
            this.title = title;
            this.kind = kind;
            this.series = series;
            this.season = season;
            this.episode = episode;
            this.year = year;
            this.durationMs = durationMs;
            this.positionMs = positionMs;
            this.hasThumb = hasThumb;
            this.hasSubtitle = hasSubtitle;
        }
    }

    static final class Catalog {
        final int schema;
        final List<Item> items;
        final List<String> continueWatchingIds;
        /** The laptop is casting a window right now. False on a v1 server, which never says so. */
        final boolean castActive;
        final String castTitle;

        Catalog(int schema, List<Item> items, List<String> continueWatchingIds, boolean castActive,
                String castTitle) {
            this.schema = schema;
            this.items = items;
            this.continueWatchingIds = continueWatchingIds;
            this.castActive = castActive;
            this.castTitle = castTitle;
        }
    }

    static final class SubtitleCue {
        final long startMs, endMs;
        final String text;

        SubtitleCue(long startMs, long endMs, String text) {
            this.startMs = startMs;
            this.endMs = endMs;
            this.text = text;
        }
    }

    /** The laptop answered and refused the pairing code. */
    static final class RejectedException extends IOException {
        RejectedException() { super("Pairing refused"); }
    }

    /** The server key does not match the typed or baked pin. */
    static final class PinMismatchException extends CertificateException {
        PinMismatchException() { super("Pin mismatch"); }
    }

    private CatalogClient() {}

    static boolean validCode(String code) { return code != null && CODE.matcher(code).matches(); }
    static boolean validToken(String token) { return token != null && TOKEN.matcher(token).matches(); }
    static boolean validItem(String id) { return id != null && ITEM.matcher(id).matches(); }
    /** True for a 12-hex typed pin or a 64-hex baked pin, lowercase. */
    static boolean validPin(String pin) { return pin != null && PIN.matcher(pin).matches(); }

    /** A full pin must equal the key hash. A short pin must be its first 12 characters. */
    private static boolean pinMatches(String spkiHex, String pin) {
        if (spkiHex == null || pin == null) return false;
        if (pin.length() == 64) return spkiHex.equals(pin);
        return pin.length() == 12 && spkiHex.startsWith(pin);
    }

    static Executor background() { return BACKGROUND; }

    /**
     * The only place a connection is created, for this class and for HttpRangeMediaDataSource.
     * The endpoint comes from the session mode alone; the path is appended to it.
     */
    static HttpURLConnection open(String path, String method, int connectMs, int readMs) throws IOException {
        if (path == null || !path.startsWith("/")) throw new IOException("Invalid path");
        final String host;
        final boolean tls;
        switch (SessionStore.getMode()) {
            case PROJLAB_TLS: host = PROJLAB; tls = true; break;
            case LOOPBACK_TLS: host = LOOPBACK; tls = true; break;
            default: host = LOOPBACK; tls = false; break;
        }
        int port = tls ? TLS_PORT : HTTP_PORT;
        URL url = new URL((tls ? "https://" : "http://") + host + ":" + port + path);
        if (!host.equals(url.getHost()) || url.getPort() != port) throw new IOException("Invalid path");
        HttpURLConnection conn = (HttpURLConnection) url.openConnection(Proxy.NO_PROXY);
        if (tls) {
            final String pin = SessionStore.getPinHex();
            if (!validPin(pin) || !(conn instanceof HttpsURLConnection)) throw new IOException("Invalid pin");
            HttpsURLConnection https = (HttpsURLConnection) conn;
            https.setSSLSocketFactory(pinned(pin));
            // Cache the HostnameVerifier alongside SSLSocketFactory so Android OkHttp reuses the
            // warm pinned-TLS keep-alive socket instead of handshaking on every Range block.
            https.setHostnameVerifier(pinnedVerifier(host, pin));
        }
        conn.setInstanceFollowRedirects(false);
        conn.setUseCaches(false);
        conn.setConnectTimeout(connectMs);
        conn.setReadTimeout(readMs);
        conn.setRequestMethod(method);
        conn.setRequestProperty("Accept-Encoding", "identity");
        return conn;
    }

    private static HostnameVerifier pinnedVerifier(final String host, final String pin) {
        final String key = host + "|" + pin;
        synchronized (TLS_LOCK) {
            if (cachedVerifier != null && key.equals(cachedVerifierKey)) return cachedVerifier;
            cachedVerifier = new HostnameVerifier() {
                @Override public boolean verify(String hostname, SSLSession session) {
                    if (!host.equals(hostname)) return false;
                    try {
                        Certificate[] chain = session.getPeerCertificates();
                        return chain.length > 0 && chain[0] instanceof X509Certificate
                                && pinMatches(spkiHex((X509Certificate) chain[0]), pin);
                    } catch (SSLPeerUnverifiedException | CertificateException e) {
                        return false;
                    }
                }
            };
            cachedVerifierKey = key;
            return cachedVerifier;
        }
    }

    private static SSLSocketFactory pinned(String pin) throws IOException {
        synchronized (TLS_LOCK) {
            if (cachedFactory != null && pin.equals(cachedPin)) return cachedFactory;
            try {
                SSLContext context = SSLContext.getInstance("TLSv1.2");
                context.init(null, new TrustManager[]{new PinTrust(pin)}, null);
                cachedFactory = context.getSocketFactory();
                cachedPin = pin;
                return cachedFactory;
            } catch (GeneralSecurityException e) {
                throw new IOException("TLS unavailable");
            }
        }
    }

    /** Lowercase hex SHA-256 of the DER SubjectPublicKeyInfo, as tools/tls_session.py computes it. */
    private static String spkiHex(X509Certificate cert) throws CertificateException {
        byte[] digest;
        try {
            digest = MessageDigest.getInstance("SHA-256").digest(cert.getPublicKey().getEncoded());
        } catch (NoSuchAlgorithmException e) {
            throw new CertificateException("No digest");
        }
        StringBuilder hex = new StringBuilder(64);
        for (byte b : digest) hex.append(Character.forDigit((b >> 4) & 15, 16)).append(Character.forDigit(b & 15, 16));
        return hex.toString();
    }

    /** Trusts exactly one thing: a leaf whose public key hashes to the typed or baked pin. */
    private static final class PinTrust implements X509TrustManager {
        private final String pin;

        PinTrust(String pin) { this.pin = pin; }

        @Override public void checkServerTrusted(X509Certificate[] chain, String authType) throws CertificateException {
            if (chain == null || chain.length == 0 || chain[0] == null) throw new CertificateException("No certificate");
            // Offline projectors without NTP can boot with a 1970/2025 RTC, so trust is anchored
            // strictly to the user-verified SHA-256 SPKI pin while the laptop enforces session TTL.
            if (!pinMatches(spkiHex(chain[0]), pin)) throw new PinMismatchException();
        }

        @Override public void checkClientTrusted(X509Certificate[] chain, String authType) throws CertificateException {
            throw new CertificateException("Not a server");
        }

        @Override public X509Certificate[] getAcceptedIssuers() { return new X509Certificate[0]; }
    }

    /**
     * True when a failed call was the pin check. The TLS stack wraps our exception, and not every
     * version keeps the exact class, so any certificate refusal that is not a date problem counts.
     */
    static boolean isPinMismatch(Throwable error) {
        if (!(error instanceof SSLHandshakeException)) return false;
        Throwable cause = error;
        for (int depth = 0; cause != null && depth < 8; depth++, cause = cause.getCause()) {
            if (cause instanceof CertificateExpiredException || cause instanceof CertificateNotYetValidException) {
                return false;
            }
            if (cause instanceof CertificateException) return true;
        }
        return false;
    }

    static String pair(String code) throws IOException {
        if (!validCode(code)) throw new RejectedException();
        serverSchema = 0;
        byte[] body = ("{\"code\":\"" + code + "\"}").getBytes(StandardCharsets.UTF_8);
        HttpURLConnection conn = open("/pair", "POST", 4000, 5000);
        try {
            post(conn, body);
            int status = conn.getResponseCode();
            if (status == 403) throw new RejectedException();
            if (status != 200) throw new IOException("Unexpected status");
            JSONObject reply = new JSONObject(text(conn, 4096));
            String token = reply.optString("token", "");
            if (reply.optInt("version", 0) != 1 || !validToken(token)) throw new IOException("Invalid reply");
            serverSchema = Math.max(1, reply.optInt("schema", 1));
            return token;
        } catch (JSONException e) {
            throw new IOException("Invalid reply");
        } finally {
            conn.disconnect();
        }
    }

    static Catalog fetchCatalog(String token) throws IOException {
        if (!validToken(token)) throw new IOException("Invalid session");
        HttpURLConnection conn = open("/" + token + "/catalog", "GET", 4000, 8000);
        try {
            if (conn.getResponseCode() != 200) throw new IOException("Unexpected status");
            JSONObject reply = new JSONObject(text(conn, MAX_CATALOG));
            if (reply.optInt("version", 0) != 1) throw new IOException("Invalid catalog");
            int schema = Math.max(1, reply.optInt("schema", 1));
            JSONArray array = reply.getJSONArray("items");
            if (array.length() > MAX_ITEMS) throw new IOException("Invalid catalog");
            List<Item> items = new ArrayList<>();
            Set<String> known = new HashSet<>();
            for (int i = 0; i < array.length(); i++) {
                Item item = item(array.getJSONObject(i));
                if (known.add(item.id)) items.add(item);
            }
            List<String> resume = new ArrayList<>();
            JSONArray watching = reply.optJSONArray("continue_watching");
            if (watching != null) for (int i = 0; i < watching.length() && i < MAX_ITEMS; i++) {
                String id = watching.optString(i, "");
                if (validItem(id) && known.contains(id) && !resume.contains(id)) resume.add(id);
            }
            serverSchema = schema;
            return new Catalog(schema, items, resume, reply.optBoolean("cast_active", false),
                    clean(string(reply, "cast_title"), 120));
        } catch (JSONException e) {
            throw new IOException("Invalid catalog");
        } finally {
            conn.disconnect();
        }
    }

    /** Every v2 field is optional, so a v1 entry of just id and title parses to safe defaults. */
    private static Item item(JSONObject entry) throws IOException {
        String id = entry.optString("id", "");
        if (!validItem(id)) throw new IOException("Invalid catalog");
        String kind = string(entry, "kind");
        if (!"movie".equals(kind) && !"episode".equals(kind)) kind = "";
        long duration = bounded(entry.optLong("duration_ms", 0), MAX_MS);
        long position = bounded(entry.optLong("position_ms", 0), duration > 0 ? duration : MAX_MS);
        return new Item(id, cleanTitle(string(entry, "title")), kind, clean(string(entry, "series"), 80),
                (int) bounded(entry.optLong("season", 0), 9999), (int) bounded(entry.optLong("episode", 0), 9999),
                (int) bounded(entry.optLong("year", 0), 9999), duration, position,
                entry.optBoolean("has_thumb", false), entry.optBoolean("has_subtitle", false));
    }

    /** JPEG bytes for a card, or null when there is none or anything goes wrong. */
    static byte[] fetchThumbnail(String token, String itemId) {
        if (serverSchema < 2 || !validToken(token) || !validItem(itemId)) return null;
        HttpURLConnection conn = null;
        try {
            conn = open("/" + token + "/" + itemId + "/thumb", "GET", 4000, 6000);
            if (conn.getResponseCode() != 200) return null;
            String type = conn.getHeaderField("Content-Type");
            if (type == null || !type.startsWith("image/jpeg")) return null;
            byte[] data = bytes(conn, MAX_THUMB);
            return data.length == 0 ? null : data;
        } catch (IOException | RuntimeException e) {
            return null;
        } finally {
            if (conn != null) conn.disconnect();
        }
    }

    /** Cues sorted by start time. Empty when there are none or anything goes wrong. */
    static List<SubtitleCue> fetchSubtitles(String token, String itemId) {
        List<SubtitleCue> cues = new ArrayList<>();
        if (serverSchema < 2 || !validToken(token) || !validItem(itemId)) return cues;
        HttpURLConnection conn = null;
        try {
            conn = open("/" + token + "/" + itemId + "/subtitles", "GET", 4000, 8000);
            if (conn.getResponseCode() != 200) return cues;
            JSONObject reply = new JSONObject(text(conn, MAX_SUBTITLES));
            JSONArray array = reply.optJSONArray("cues");
            if (reply.optInt("version", 0) != 1 || array == null) return cues;
            for (int i = 0; i < array.length() && cues.size() < MAX_CUES; i++) {
                JSONObject entry = array.optJSONObject(i);
                if (entry == null) continue;
                long start = entry.optLong("start_ms", -1), end = entry.optLong("end_ms", -1);
                String body = cleanCue(string(entry, "text"));
                if (start < 0 || end <= start || end > MAX_MS || body.isEmpty()) continue;
                cues.add(new SubtitleCue(start, end, body));
            }
            // The player binary-searches by start time, so the order is enforced here.
            Collections.sort(cues, new Comparator<SubtitleCue>() {
                @Override public int compare(SubtitleCue a, SubtitleCue b) { return Long.compare(a.startMs, b.startMs); }
            });
            return cues;
        } catch (IOException | JSONException | RuntimeException e) {
            return new ArrayList<>();
        } finally {
            if (conn != null) conn.disconnect();
        }
    }

    /** Best effort. Any failure, including 404 or 501 from an older server, is ignored. */
    static void reportProgress(String token, String itemId, long positionMs, long durationMs) {
        if (serverSchema < 2 || !validToken(token) || !validItem(itemId)) return;
        byte[] body = ("{\"position_ms\":" + bounded(positionMs, MAX_MS) + ",\"duration_ms\":"
                + bounded(durationMs, MAX_MS) + "}").getBytes(StandardCharsets.UTF_8);
        send("/" + token + "/" + itemId + "/progress", body);
    }

    /** Best effort. Asks the laptop to forget the token when the viewer disconnects. */
    static void revokeSession(String token) {
        if (serverSchema < 2 || !validToken(token)) return;
        send("/" + token + "/revoke", new byte[0]);
    }

    /**
     * One live-cast file: the rolling playlist or a numbered MPEG-TS segment. It goes through
     * open() like every other call, so it is pinned, proxy-free and never follows a redirect.
     * CastRelay is the only caller: MediaPlayer cannot speak our pinned TLS itself.
     */
    static byte[] fetchCastArtifact(String token, String name) throws IOException {
        if (!validToken(token)) throw new IOException("Invalid session");
        if (name == null || !CAST_ARTIFACT.matcher(name).matches()) throw new IOException("Invalid cast artifact");
        HttpURLConnection conn = open("/" + token + "/cast/" + name, "GET", 4000, 8000);
        try {
            if (conn.getResponseCode() != 200) throw new IOException("Unexpected status");
            return bytes(conn, name.endsWith(".m3u8") ? MAX_CAST_PLAYLIST : MAX_CAST_SEGMENT);
        } finally {
            conn.disconnect();
        }
    }

    /** Best effort. One allowlisted key for the cast window; the laptop rate-limits and re-checks it. */
    static void sendCastControl(String token, String action) {
        if (!validToken(token) || action == null || !CAST_ACTIONS.contains(action)) return;
        send("/" + token + "/cast/control", ("{\"action\":\"" + action + "\"}").getBytes(StandardCharsets.UTF_8));
    }

    private static void send(String path, byte[] body) {
        HttpURLConnection conn = null;
        try {
            conn = open(path, "POST", 3000, 4000);
            post(conn, body);
            conn.getResponseCode();
        } catch (IOException | RuntimeException e) {
            // Nothing depends on the reply.
        } finally {
            if (conn != null) conn.disconnect();
        }
    }

    private static void post(HttpURLConnection conn, byte[] body) throws IOException {
        conn.setDoOutput(true);
        conn.setFixedLengthStreamingMode(body.length);
        conn.setRequestProperty("Content-Type", "application/json");
        try (OutputStream out = conn.getOutputStream()) { out.write(body); }
    }

    private static long bounded(long value, long max) { return Math.max(0, Math.min(value, max)); }

    /** optString turns a JSON null into the word "null", so null is handled first. */
    private static String string(JSONObject entry, String key) {
        return entry.isNull(key) ? "" : entry.optString(key, "");
    }

    /** Plain text for the canvas: no control, format or broken surrogate characters. */
    static String cleanTitle(String raw) {
        String title = clean(raw, 120);
        return title.isEmpty() ? "Untitled" : title;
    }

    private static String clean(String raw, int max) {
        StringBuilder out = new StringBuilder();
        int count = 0;
        if (raw != null) for (int i = 0; i < raw.length() && count < max; ) {
            int cp = raw.codePointAt(i);
            i += Character.charCount(cp);
            int type = Character.getType(cp);
            if (Character.isISOControl(cp) || type == Character.FORMAT || type == Character.SURROGATE
                    || type == Character.LINE_SEPARATOR || type == Character.PARAGRAPH_SEPARATOR
                    || type == Character.PRIVATE_USE || type == Character.UNASSIGNED) continue;
            if (out.length() == 0 && Character.isWhitespace(cp)) continue;
            out.appendCodePoint(cp);
            count++;
        }
        return out.toString().trim();
    }

    /** Up to four clean lines joined by a newline, the only control character a cue keeps. */
    private static String cleanCue(String raw) {
        StringBuilder out = new StringBuilder();
        int lines = 0;
        for (String line : raw.split("\n")) {
            String text = clean(line, 100);
            if (text.isEmpty()) continue;
            if (lines++ > 0) out.append('\n');
            out.append(text);
            if (lines == 4) break;
        }
        return out.toString();
    }

    private static byte[] bytes(HttpURLConnection conn, int limit) throws IOException {
        ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        byte[] block = new byte[4096];
        try (InputStream in = conn.getInputStream()) {
            for (int n; (n = in.read(block)) != -1; ) {
                if (bytes.size() + n > limit) throw new IOException("Response too large");
                bytes.write(block, 0, n);
            }
        }
        return bytes.toByteArray();
    }

    private static String text(HttpURLConnection conn, int limit) throws IOException {
        return new String(bytes(conn, limit), StandardCharsets.UTF_8);
    }
}
