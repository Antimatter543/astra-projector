package local.astra.media;

import android.media.MediaDataSource;
import java.io.IOException;
import java.io.InputStream;
import java.net.HttpURLConnection;
import java.util.Iterator;
import java.util.LinkedHashMap;

/**
 * Byte-range MediaDataSource backed by the fixed loopback / pinned-TLS client.
 * Uses an aligned multi-block LRU cache (32 x 128 KiB = 4 MiB) so MP4 moov
 * tables, video chunks, and audio chunks stay hot simultaneously without
 * cache thrashing across interleaved tracks.
 */
final class HttpRangeMediaDataSource extends MediaDataSource {
    private static final int BLOCK_SIZE = 128 * 1024;
    private static final int MAX_BLOCKS = 32;
    private static final long MAX_SIZE = 64L * 1024 * 1024 * 1024;

    private final String path;
    private final LinkedHashMap<Long, byte[]> lru = new LinkedHashMap<>(MAX_BLOCKS + 4, 0.75f, true);
    private long totalSize = -1;
    private volatile boolean closed;
    private volatile boolean failed;
    private volatile HttpURLConnection active;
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

    @Override public synchronized long getSize() throws IOException {
        if (closed) throw new IOException("Closed");
        if (totalSize >= 0) return totalSize;
        HttpURLConnection conn = null;
        try {
            conn = CatalogClient.open(path, "HEAD", 4000, 6000);
            active = conn;
            if (closed) throw new IOException("Closed");
            if (conn.getResponseCode() != 200) throw new IOException("Unexpected status");
            String type = conn.getHeaderField("Content-Type");
            if (type == null || !type.startsWith("video/mp4")) throw new IOException("Unexpected type");
            long length = number(conn.getHeaderField("Content-Length"));
            if (length <= 0 || length > MAX_SIZE) throw new IOException("Unexpected size");
            totalSize = length;
            return length;
        } catch (IOException | RuntimeException e) {
            throw fail();
        } finally {
            active = null;
            if (conn != null) conn.disconnect();
        }
    }

    @Override public synchronized int readAt(long position, byte[] buffer, int offset, int size)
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
            byte[] block = lru.get(blockIndex);
            if (block == null) {
                block = fetchBlock(blockIndex, total);
                if (closed) throw new IOException("Closed");
                lru.put(blockIndex, block);
                while (lru.size() > MAX_BLOCKS) {
                    Iterator<Long> it = lru.keySet().iterator();
                    Long victim = it.next();
                    // Keep block 0 (moov metadata) hot whenever possible.
                    if (victim == 0L && it.hasNext()) victim = it.next();
                    lru.remove(victim);
                }
            }
            int blockOffset = (int) (at - blockIndex * (long) BLOCK_SIZE);
            int avail = block.length - blockOffset;
            if (avail <= 0) break;
            int n = Math.min(size - done, avail);
            System.arraycopy(block, blockOffset, buffer, offset + done, n);
            done += n;
        }
        return done == 0 ? -1 : done;
    }

    private byte[] fetchBlock(long blockIndex, long total) throws IOException {
        long start = blockIndex * (long) BLOCK_SIZE;
        int want = (int) Math.min(BLOCK_SIZE, total - start);
        long end = start + want - 1;
        byte[] data = new byte[want];
        HttpURLConnection conn = null;
        try {
            conn = CatalogClient.open(path, "GET", 4000, 6000);
            conn.setRequestProperty("Range", "bytes=" + start + "-" + end);
            active = conn;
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
            return data;
        } catch (IOException | RuntimeException e) {
            throw fail();
        } finally {
            active = null;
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
        HttpURLConnection conn = active;
        if (conn != null) conn.disconnect();
        synchronized (this) {
            lru.clear();
        }
    }
}
