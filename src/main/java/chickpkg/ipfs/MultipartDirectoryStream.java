package chickpkg.ipfs;

import java.io.IOException;
import java.io.InputStream;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.List;
import java.util.Objects;
import java.util.concurrent.atomic.AtomicReference;

/**
 * Streams an entire directory multipart/form-data payload through a single InputStream
 * (one open file at a time, filling caller buffers across small files to eliminate per-file
 * BodyPublisher overhead while reporting real-time upload progress and honoring cancellation).
 */
final class MultipartDirectoryStream extends InputStream {
    record FileEntry(String normalizedPath, Path resolvedPath) {}

    private static final byte[] CRLF = "\r\n".getBytes(StandardCharsets.US_ASCII);
    private final List<FileEntry> entries;
    private final String boundary;
    private final byte[] closingBoundary;
    private final KuboClient.CancellationToken token;
    private final KuboClient.UploadProgress uploadProgress;
    private int nextIndex;
    private byte[] buf = new byte[0];
    private int bufPos;
    private final AtomicReference<InputStream> currentFile = new AtomicReference<>();
    private String currentPath = "";
    private long sentBytes;
    private final Map<String, String> digests = new LinkedHashMap<>();
    private final Map<String, Long> sizes = new LinkedHashMap<>();
    private final MessageDigest digest;
    private long fileBytes;

    Map<String, String> streamedDigests() { return Map.copyOf(digests); }
    Map<String, Long> streamedSizes() { return Map.copyOf(sizes); }

    private volatile boolean closingQueued;
    boolean finishedFiles() { return closingQueued; }
    private volatile boolean closed;

    MultipartDirectoryStream(List<FileEntry> entries, String boundary,
            KuboClient.CancellationToken token, KuboClient.UploadProgress uploadProgress, boolean computeDigests) {
        if (computeDigests) {
            try {
                digest = MessageDigest.getInstance("SHA-256");
            } catch (NoSuchAlgorithmException e) {
                throw new AssertionError(e);
            }
        } else {
            digest = null;
        }
        this.entries = entries;
        this.boundary = boundary;
        this.closingBoundary = ("--" + boundary + "--\r\n").getBytes(StandardCharsets.US_ASCII);
        this.token = token;
        this.uploadProgress = uploadProgress;
    }

    @Override
    public int read() throws IOException {
        byte[] one = new byte[1];
        int n = read(one, 0, 1);
        return n < 0 ? -1 : (one[0] & 0xFF);
    }

    @Override
    public int read(byte[] dst, int off, int len) throws IOException {
        Objects.checkFromIndexSize(off, len, dst.length);
        if (len == 0) return 0;
        int total = 0;
        try {
            while (total < len) {
                token.throwIfCancelled();
                if (closed) return total > 0 ? total : -1;
                if (bufPos < buf.length) {
                    int n = Math.min(len - total, buf.length - bufPos);
                    System.arraycopy(buf, bufPos, dst, off + total, n);
                    bufPos += n;
                    total += n;
                    continue;
                }
                InputStream active = currentFile.get();
                if (active != null) {
                    int n = active.read(dst, off + total, len - total);
                    if (n > 0) {
                        if (digest != null) {
                            digest.update(dst, off + total, n);
                        }
                        fileBytes += n;
                        total += n;
                        sentBytes += n;
                        if (uploadProgress != null) {
                            uploadProgress.onStream(nextIndex, entries.size(), sentBytes, currentPath);
                        }
                        continue;
                    }
                    if (digest != null) {
                        digests.put(currentPath, HexFormat.of().formatHex(digest.digest()));
                    }
                    sizes.put(currentPath, fileBytes);
                    fileBytes = 0;
                    closeCurrentFile();
                    buf = CRLF;
                    bufPos = 0;
                    continue;
                }
                if (nextIndex < entries.size()) {
                    FileEntry entry = entries.get(nextIndex++);
                    currentPath = entry.normalizedPath();
                    Path file = entry.resolvedPath();
                    String encoded = URLEncoder.encode(currentPath, StandardCharsets.UTF_8)
                            .replace("%2F", "/").replace("+", "%20")
                            .replace("*", "%2A").replace("%7E", "~");
                    buf = ("--" + boundary
                            + "\r\nContent-Disposition: form-data; name=\"file\"; filename=\"" + encoded
                            + "\"\r\nContent-Type: application/octet-stream\r\n\r\n").getBytes(StandardCharsets.UTF_8);
                    bufPos = 0;
                    InputStream opened = Files.newInputStream(file, LinkOption.NOFOLLOW_LINKS);
                    InputStream prev = currentFile.getAndSet(opened);
                    if (prev != null) {
                        try { prev.close(); } catch (IOException ignored) {}
                    }
                    if (closed || token.isCancelled()) {
                        closeCurrentFile();
                        token.throwIfCancelled();
                        return total > 0 ? total : -1;
                    }
                    if (uploadProgress != null) {
                        uploadProgress.onStream(nextIndex, entries.size(), sentBytes, currentPath);
                    }
                    continue;
                }
                if (!closingQueued) {
                    closingQueued = true;
                    buf = closingBoundary;
                    bufPos = 0;
                    continue;
                }
                break;
            }
        } catch (IOException | RuntimeException e) {
            closeCurrentFile();
            throw e;
        }
        return total > 0 ? total : -1;
    }

    private void closeCurrentFile() {
        InputStream in = currentFile.getAndSet(null);
        if (in != null) {
            try { in.close(); } catch (IOException ignored) {}
        }
    }

    @Override
    public void close() {
        closed = true;
        closeCurrentFile();
    }
}
