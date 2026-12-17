package local.astra.media;

import java.io.Closeable;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.util.Arrays;
import java.util.Collections;
import java.util.Locale;
import java.util.Set;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ThreadFactory;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * In-app loopback bridge between MediaPlayer and the laptop's live cast.
 *
 * MediaPlayer can play HLS only from a URL, and a URL fetch would use the system trust store,
 * which cannot accept our self-signed pinned certificate. Rather than weaken PinTrust or install
 * a CA, the player is pointed at this relay on 127.0.0.1 and every byte is fetched upstream by
 * CatalogClient.fetchCastArtifact, so the pinned transport stays the only way out of the app.
 *
 * The relay serves exactly two shapes of path under a random per-instance secret, and only the
 * playlist and segment names the laptop itself allows. The secret keeps other apps on the
 * projector from reading the stream off the loopback port.
 */
final class CastRelay implements Closeable {
    /** MediaPlayer fetches the playlist and one or two segments at a time; four leaves headroom. */
    private static final int WORKERS = 4, BACKLOG = 8;
    private static final int READ_TIMEOUT_MS = 5000, MAX_HEAD = 4096;
    /** Three playlist polls in a row, about six seconds of a 2 s segment stream, means it is gone. */
    private static final int FAIL_LIMIT = 3;
    /**
     * A live playlist gains a segment every 2 s. One that has not changed for this long is a cast
     * whose encoder died and left its files behind, which would otherwise freeze on the last frame.
     */
    private static final long STALE_NANOS = TimeUnit.SECONDS.toNanos(20);
    private static final Pattern REQUEST =
            Pattern.compile("GET /([0-9a-f]{32})/([A-Za-z0-9_.]{1,32}) HTTP/1\\.[01]");
    private static final Pattern RANGE = Pattern.compile("bytes=([0-9]{1,9})-([0-9]{0,9})");
    private static final Pattern SEGMENT = Pattern.compile("seg_[0-9]{1,6}\\.ts");
    private static final String PLAYLIST = "stream.m3u8";

    private final String token, secret;
    private final ServerSocket server;
    private final ThreadPoolExecutor pool;
    private final Set<Socket> open = Collections.newSetFromMap(new ConcurrentHashMap<Socket, Boolean>());
    private final AtomicInteger playlistFailures = new AtomicInteger();
    private final AtomicBoolean notified = new AtomicBoolean();
    private final Object staleLock = new Object();
    private byte[] lastPlaylist;
    private long lastChangeNanos;
    private volatile Runnable onFailure;
    private volatile boolean closed;

    /** Binds and starts accepting. onFailure may be null; it runs once, on a relay thread. */
    CastRelay(String token, Runnable onFailure) throws IOException {
        if (!CatalogClient.validToken(token)) throw new IOException("Invalid session");
        this.token = token;
        this.onFailure = onFailure;
        byte[] random = new byte[16];
        new SecureRandom().nextBytes(random);
        StringBuilder hex = new StringBuilder(32);
        for (byte b : random) hex.append(Character.forDigit((b >> 4) & 15, 16)).append(Character.forDigit(b & 15, 16));
        secret = hex.toString();
        // Port 0 picks a free port; the literal address keeps the listener off every real interface.
        server = new ServerSocket(0, BACKLOG, InetAddress.getByName("127.0.0.1"));
        final AtomicInteger serial = new AtomicInteger();
        pool = new ThreadPoolExecutor(WORKERS, WORKERS, 10, TimeUnit.SECONDS,
                new ArrayBlockingQueue<Runnable>(BACKLOG), new ThreadFactory() {
                    @Override public Thread newThread(Runnable r) {
                        Thread thread = new Thread(r, "astra-cast-relay-" + serial.incrementAndGet());
                        thread.setDaemon(true);
                        return thread;
                    }
                });
        pool.allowCoreThreadTimeOut(true);
        Thread acceptor = new Thread(new Runnable() {
            @Override public void run() { accept(); }
        }, "astra-cast-relay");
        acceptor.setDaemon(true);
        acceptor.start();
    }

    /** The only URL MediaPlayer is ever given. Segment names in the playlist resolve beside it. */
    String playlistUrl() {
        return "http://127.0.0.1:" + server.getLocalPort() + "/" + secret + "/" + PLAYLIST;
    }

    private void accept() {
        while (!closed) {
            final Socket socket;
            try {
                socket = server.accept();
            } catch (IOException e) {
                if (closed) return;
                continue;
            }
            open.add(socket);
            try {
                pool.execute(new Runnable() {
                    @Override public void run() { serve(socket); }
                });
            } catch (RejectedExecutionException e) {
                // Saturated or shutting down: drop the connection rather than queue without bound.
                drop(socket);
            }
        }
    }

    private void drop(Socket socket) {
        open.remove(socket);
        try {
            socket.close();
        } catch (IOException e) {
            // Already gone.
        }
    }

    private void serve(Socket socket) {
        try {
            if (closed || !socket.getInetAddress().isLoopbackAddress()) return;
            socket.setSoTimeout(READ_TIMEOUT_MS);
            String head = head(socket.getInputStream());
            OutputStream out = socket.getOutputStream();
            int eol = head == null ? -1 : head.indexOf("\r\n");
            Matcher request = eol < 0 ? null : REQUEST.matcher(head.substring(0, eol));
            // The secret is compared in constant time so a local app cannot guess it byte by byte.
            if (request == null || !request.matches() || !MessageDigest.isEqual(
                    request.group(1).getBytes(StandardCharsets.US_ASCII), secret.getBytes(StandardCharsets.US_ASCII))
                    || !CatalogClient.CAST_ARTIFACT.matcher(request.group(2)).matches()) {
                status(out, "404 Not Found");
                return;
            }
            String name = request.group(2);
            boolean playlist = PLAYLIST.equals(name);
            byte[] body;
            try {
                body = CatalogClient.fetchCastArtifact(token, name);
                if (playlist && !safePlaylist(body)) throw new IOException("Unsafe playlist");
            } catch (IOException | RuntimeException e) {
                // A segment can vanish as the window rolls on; only the playlist says the cast is over.
                if (playlist && playlistFailures.incrementAndGet() >= FAIL_LIMIT) fail();
                status(out, "502 Bad Gateway");
                return;
            }
            if (playlist) {
                playlistFailures.set(0);
                if (stale(body)) fail();
            }
            write(out, body, playlist ? "application/vnd.apple.mpegurl" : "video/mp2t", range(head));
        } catch (IOException | RuntimeException e) {
            // The player went away or sent nothing in time. Nothing to report.
        } finally {
            drop(socket);
        }
    }

    /** The request head up to the blank line, or null if it is too long, too slow or cut short. */
    private static String head(InputStream in) throws IOException {
        byte[] buffer = new byte[MAX_HEAD];
        int length = 0;
        long deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(READ_TIMEOUT_MS);
        while (length < MAX_HEAD) {
            // One byte at a time so nothing past the head is consumed. Heads are a few hundred bytes.
            int b = in.read();
            if (b < 0 || System.nanoTime() > deadline) return null;
            buffer[length++] = (byte) b;
            if (length >= 4 && buffer[length - 4] == '\r' && buffer[length - 3] == '\n'
                    && buffer[length - 2] == '\r' && buffer[length - 1] == '\n') {
                return new String(buffer, 0, length, StandardCharsets.ISO_8859_1);
            }
        }
        return null;
    }

    /**
     * MediaPlayer follows whatever URL a playlist names, with the system trust store. So a playlist
     * is passed on only if every entry is a bare segment name and no tag carries a URI (a key or
     * init-section fetch). The laptop's FFmpeg never writes either; anything else is refused whole.
     */
    private static boolean safePlaylist(byte[] body) {
        String text = new String(body, StandardCharsets.UTF_8);
        if (!text.startsWith("#EXTM3U")) return false;
        for (String raw : text.split("\n")) {
            String line = raw.trim();
            if (line.isEmpty()) continue;
            if (line.charAt(0) == '#') {
                if (line.toUpperCase(Locale.ROOT).contains("URI=")) return false;
            } else if (!SEGMENT.matcher(line).matches()) {
                return false;
            }
        }
        return true;
    }

    private boolean stale(byte[] body) {
        long now = System.nanoTime();
        synchronized (staleLock) {
            if (lastPlaylist == null || !Arrays.equals(lastPlaylist, body)) {
                lastPlaylist = body;
                lastChangeNanos = now;
                return false;
            }
            return now - lastChangeNanos > STALE_NANOS;
        }
    }

    private void fail() {
        Runnable listener = onFailure;
        if (listener != null && !closed && notified.compareAndSet(false, true)) listener.run();
    }

    /** Start and end of a satisfiable Range header, or null to send the whole body. */
    private static int[] range(String head) {
        for (String line : head.split("\r\n")) {
            if (!line.regionMatches(true, 0, "Range:", 0, 6)) continue;
            Matcher m = RANGE.matcher(line.substring(6).trim());
            if (!m.matches()) return null;
            int start = Integer.parseInt(m.group(1));
            int end = m.group(2).isEmpty() ? Integer.MAX_VALUE : Integer.parseInt(m.group(2));
            return new int[]{start, end};
        }
        return null;
    }

    /**
     * A whole file is the normal case. Android's HTTP source reconnects with "Range: bytes=N-"
     * after a dropped read and treats anything but 206 as fatal, so that one form is honoured too.
     */
    private static void write(OutputStream out, byte[] body, String type, int[] range) throws IOException {
        int start = 0, end = body.length - 1;
        String line = "200 OK", extra = "";
        if (range != null) {
            if (range[0] >= body.length || range[1] < range[0]) {
                status(out, "416 Range Not Satisfiable");
                return;
            }
            start = range[0];
            end = Math.min(range[1], body.length - 1);
            line = "206 Partial Content";
            extra = "Content-Range: bytes " + start + "-" + end + "/" + body.length + "\r\n";
        }
        int count = end - start + 1;
        out.write(("HTTP/1.1 " + line + "\r\nContent-Type: " + type + "\r\nContent-Length: " + count + "\r\n"
                + extra + "Cache-Control: no-store\r\nConnection: close\r\n\r\n").getBytes(StandardCharsets.US_ASCII));
        out.write(body, start, count);
        out.flush();
    }

    private static void status(OutputStream out, String line) throws IOException {
        out.write(("HTTP/1.1 " + line + "\r\nContent-Length: 0\r\nCache-Control: no-store\r\n"
                + "Connection: close\r\n\r\n").getBytes(StandardCharsets.US_ASCII));
        out.flush();
    }

    /**
     * Stops accepting, drops every open connection and ends the workers. Safe to call twice. A
     * worker still inside an upstream fetch is a daemon bounded by CatalogClient's timeouts.
     */
    @Override public void close() {
        if (closed) return;
        closed = true;
        onFailure = null;
        try {
            server.close();
        } catch (IOException e) {
            // Nothing left to release.
        }
        pool.shutdownNow();
        for (Socket socket : open) drop(socket);
    }
}
