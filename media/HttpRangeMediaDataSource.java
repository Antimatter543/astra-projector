package local.astra.media;

import android.media.MediaDataSource;
import java.io.IOException;
import java.io.InputStream;
import java.net.HttpURLConnection;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.ThreadFactory;

/**
 * Byte-range MediaDataSource backed by the fixed loopback / pinned-TLS client.
 *
 * Uses 512 KiB aligned blocks (24-block / 12 MiB LRU) plus a background read-ahead
 * prefetcher (3 blocks = 1.5 MiB lookahead) over pooled HTTP/1.1 keep-alive TLS sockets,
 * so the hardware decoder receives smooth 0 ms RAM cache hits even across Wi-Fi power-save
 * jitter while keeping block 0 (MP4 moov metadata) hot in RAM.
 */
final class HttpRangeMediaDataSource extends MediaDataSource {
    private static final int BLOCK_SIZE = 512 * 1024;
    private static final int MAX_BLOCKS = 24;
    private static final int PREFETCH_AHEAD = 3;
    private static final long MAX_SIZE = 64L * 1024 * 1024 * 1024;

    private static final class Slot {
        boolean done;
        byte[] data;
        IOException error;
    }

    private final String path;
    private final Object cacheLock = new Object();
    private final LinkedHashMap<Long, byte[]> lru = new LinkedHashMap<>(MAX_BLOCKS + 4, 0.75f, true);
    private final Map<Long, Slot> inFlight = new HashMap<>();
    private final Set<HttpURLConnection> openConns = Collections.synchronizedSet(new HashSet<HttpURLConnection>());
    private final ExecutorService prefetcher = Executors.newSingleThreadExecutor(new ThreadFactory() {
        @Override public Thread newThread(Runnable r) {
            Thread t = new Thread(r, "astra-prefetch");
            t.setDaemon(true);
            return t;
        }
    });

    private volatile long totalSize = -1;
    private volatile boolean closed;
    private volatile boolean failed;
    private volatile Runnable failureListener;

    HttpRangeMediaDataSource(String token, String itemId) {
        if (!CatalogClient.validToken(token) || !CatalogClient.validItem(itemId)) {
            throw new IllegalArgumentException("Invalid session item");
        }
        path = "/" + token + "/" + itemId;
    }

    /** Runs on a media thread the first time a request fails while the source is still open. */
    void setFailureListener(Runnable listener) { failureListener = listener; }

    boolean hasFailed() { return failed; }

    @Override public long getSize() throws IOException {
        if (closed) throw new IOException("Closed");
        long cached = totalSize;
        if (cached >= 0) return cached;
        synchronized (cacheLock) {
            if (closed) throw new IOException("Closed");
            if (totalSize >= 0) return totalSize;
        }
        HttpURLConnection conn = null;
        boolean ok = false;
        try {
            conn = CatalogClient.open(path, "HEAD", 4000, 8000);
            openConns.add(conn);
            if (closed) throw new IOException("Closed");
            if (conn.getResponseCode() != 200) throw new IOException("Unexpected status");
            String type = conn.getHeaderField("Content-Type");
            if (type == null || !type.startsWith("video/mp4")) throw new IOException("Unexpected type");
            long length = number(conn.getHeaderField("Content-Length"));
            if (length <= 0 || length > MAX_SIZE) throw new IOException("Unexpected size");
            try (InputStream in = conn.getInputStream()) {
                // Drain/close cleanly so Android returns the keep-alive TLS socket to the pool.
            }
            ok = true;
            synchronized (cacheLock) {
                totalSize = length;
            }
            return length;
        } catch (IOException | RuntimeException e) {
            throw fail();
        } finally {
            if (conn != null) {
                openConns.remove(conn);
                if (!ok) conn.disconnect();
            }
        }
    }

    @Override public int readAt(long position, byte[] buffer, int offset, int size)
            throws IOException {
        if (closed) throw new IOException("Closed");
        if (position < 0 || offset < 0 || size < 0 || size > buffer.length - offset) {
            throw new IOException("Invalid read");
        }
        if (size == 0) return 0;
        long total = getSize();
        if (position >= total) return -1;

        int done = 0;
        while (done < size && position + done < total) {
            long at = position + done;
            long blockIndex = at / BLOCK_SIZE;
            byte[] block = getOrFetchBlock(blockIndex, total, true);
            schedulePrefetch(blockIndex, total);
            int blockOffset = (int) (at - blockIndex * (long) BLOCK_SIZE);
            int avail = block.length - blockOffset;
            if (avail <= 0) break;
            int n = Math.min(size - done, avail);
            System.arraycopy(block, blockOffset, buffer, offset + done, n);
            done += n;
        }
        return done == 0 ? -1 : done;
    }

    private void schedulePrefetch(long currentBlock, final long total) {
        if (closed || failed) return;
        long maxBlock = (total - 1) / BLOCK_SIZE;
        for (int step = 1; step <= PREFETCH_AHEAD; step++) {
            final long next = currentBlock + step;
            if (next > maxBlock) break;
            synchronized (cacheLock) {
                if (lru.containsKey(next) || inFlight.containsKey(next)) continue;
            }
            try {
                prefetcher.execute(new Runnable() {
                    @Override public void run() {
                        if (closed || failed) return;
                        try {
                            getOrFetchBlock(next, total, false);
                        } catch (IOException ignored) {
                            // Prefetch errors are best-effort; foreground readAt handles hard failure.
                        }
                    }
                });
            } catch (RuntimeException ignored) {
                return;
            }
        }
    }

    private byte[] getOrFetchBlock(long blockIndex, long total, boolean reportFailure) throws IOException {
        Slot slot;
        boolean owner = false;
        synchronized (cacheLock) {
            if (closed) throw new IOException("Closed");
            byte[] hit = lru.get(blockIndex);
            if (hit != null) return hit;
            slot = inFlight.get(blockIndex);
            if (slot == null) {
                slot = new Slot();
                inFlight.put(blockIndex, slot);
                owner = true;
            }
        }

        if (!owner) {
            synchronized (slot) {
                while (!slot.done && !closed) {
                    try {
                        slot.wait(500);
                    } catch (InterruptedException e) {
                        Thread.currentThread().interrupt();
                        throw new IOException("Interrupted");
                    }
                }
                if (closed) throw new IOException("Closed");
                if (slot.data != null) return slot.data;
            }
            // If a background prefetch failed earlier, retry once synchronously for foreground reads.
            if (!reportFailure) throw new IOException("Prefetch failed");
            return getOrFetchBlock(blockIndex, total, true);
        }

        byte[] data = null;
        IOException err = null;
        try {
            data = fetchBlock(blockIndex, total);
        } catch (IOException e) {
            err = e;
        }

        synchronized (cacheLock) {
            inFlight.remove(blockIndex);
            if (data != null && !closed) {
                lru.put(blockIndex, data);
                while (lru.size() > MAX_BLOCKS) {
                    Iterator<Long> it = lru.keySet().iterator();
                    Long victim = it.next();
                    // Keep block 0 (moov metadata) hot whenever possible.
                    if (victim == 0L && it.hasNext()) victim = it.next();
                    lru.remove(victim);
                }
            }
        }
        synchronized (slot) {
            slot.data = data;
            slot.error = err;
            slot.done = true;
            slot.notifyAll();
        }
        if (closed) throw new IOException("Closed");
        if (data != null) return data;
        if (reportFailure) throw fail();
        throw err != null ? err : new IOException("Fetch failed");
    }

    private byte[] fetchBlock(long blockIndex, long total) throws IOException {
        long start = blockIndex * (long) BLOCK_SIZE;
        int want = (int) Math.min(BLOCK_SIZE, total - start);
        long end = start + want - 1;
        byte[] data = new byte[want];
        HttpURLConnection conn = null;
        boolean ok = false;
        try {
            conn = CatalogClient.open(path, "GET", 4000, 10000);
            conn.setRequestProperty("Range", "bytes=" + start + "-" + end);
            openConns.add(conn);
            if (closed) throw new IOException("Closed");
            int status = conn.getResponseCode();
            if (status == 206) {
                String range = conn.getHeaderField("Content-Range");
                if (range == null || !range.startsWith("bytes " + start + "-" + end + "/")) {
                    throw new IOException("Unexpected range");
                }
            } else if (status != 200 || start != 0 || total > BLOCK_SIZE) {
                throw new IOException("Unexpected status");
            }
            int got = 0;
            try (InputStream in = conn.getInputStream()) {
                while (got < want) {
                    if (closed) throw new IOException("Closed");
                    int n = in.read(data, got, want - got);
                    if (n < 0) throw new IOException("Truncated response");
                    got += n;
                }
            }
            ok = true;
            return data;
        } catch (IOException | RuntimeException e) {
            throw (e instanceof IOException) ? (IOException) e : new IOException(e);
        } finally {
            if (conn != null) {
                openConns.remove(conn);
                if (!ok) conn.disconnect();
            }
        }
    }

    private IOException fail() {
        if (!closed && !failed) {
            failed = true;
            Runnable listener = failureListener;
            if (listener != null) listener.run();
        }
        return new IOException(closed ? "Closed" : "Laptop unavailable");
    }

    private static long number(String text) {
        if (text == null || !text.matches("[0-9]{1,18}")) return -1;
        return Long.parseLong(text);
    }

    @Override public void close() {
        closed = true;
        failureListener = null;
        prefetcher.shutdownNow();
        HttpURLConnection[] snapshot;
        synchronized (openConns) {
            snapshot = openConns.toArray(new HttpURLConnection[0]);
            openConns.clear();
        }
        for (HttpURLConnection conn : snapshot) {
            try { conn.disconnect(); } catch (RuntimeException ignored) {}
        }
        synchronized (cacheLock) {
            lru.clear();
            for (Slot slot : inFlight.values()) {
                synchronized (slot) {
                    slot.done = true;
                    slot.notifyAll();
                }
            }
            inFlight.clear();
        }
    }
}
