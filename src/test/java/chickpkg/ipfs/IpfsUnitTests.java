package chickpkg.ipfs;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.util.HexFormat;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;

/** Direct unit tests for package-private MultipartDirectoryStream in chickpkg.ipfs. */
public final class IpfsUnitTests {
    private IpfsUnitTests() {}

    public static void runAll() throws Exception {
        testMultipartDirectoryStream();
    }

    private static void check(boolean cond, String msg) {
        if (!cond) throw new AssertionError(msg);
    }

    private static String sha256(String content) throws Exception {
        return HexFormat.of().formatHex(
                MessageDigest.getInstance("SHA-256").digest(content.getBytes(StandardCharsets.UTF_8)));
    }

    private static void testMultipartDirectoryStream() throws Exception {
        Path root = Files.createTempDirectory("chickpkg-multipart-");
        try {
            Files.createDirectories(root.resolve("song dir"));
            String contentA = "alpha-payload-content";
            String contentB = "beta-payload-with-more-bytes-1234567890";
            Files.writeString(root.resolve("song dir/chart +1.bms"), contentA, StandardCharsets.UTF_8);
            Files.writeString(root.resolve("meta.txt"), contentB, StandardCharsets.UTF_8);

            List<String> relPaths = List.of("song dir/chart +1.bms", "meta.txt");
            AtomicInteger progressCalls = new AtomicInteger();
            AtomicLong lastSent = new AtomicLong();
            var token = new KuboClient.CancellationToken();
            String boundary = "test-boundary-123";

            ByteArrayOutputStream out = new ByteArrayOutputStream();
            try (var stream = new MultipartDirectoryStream(root, relPaths, boundary, token,
                    (fileIdx, totalFiles, sentBytes, path) -> {
                        progressCalls.incrementAndGet();
                        lastSent.set(sentBytes);
                    })) {
                // Read first byte via single-byte read()
                int first = stream.read();
                check(first >= 0, "single-byte read returned data");
                out.write(first);
                // Read remainder in small chunks to exercise buffer boundaries across files
                byte[] buf = new byte[13];
                int n;
                while ((n = stream.read(buf, 0, buf.length)) >= 0) {
                    out.write(buf, 0, n);
                }
                check(stream.finishedFiles(), "finishedFiles true after EOF");
                check(sha256(contentA).equals(stream.streamedDigests().get("song dir/chart +1.bms")),
                        "streamed digest matches file A");
                check(sha256(contentB).equals(stream.streamedDigests().get("meta.txt")),
                        "streamed digest matches file B");
                check(contentA.length() == stream.streamedSizes().get("song dir/chart +1.bms"),
                        "streamed size matches file A");
                check(contentB.length() == stream.streamedSizes().get("meta.txt"),
                        "streamed size matches file B");
            }
            String body = out.toString(StandardCharsets.UTF_8);
            check(body.contains("filename=\"song%20dir/chart%20%2B1.bms\""), "filename URL-encoded with / preserved");
            check(body.contains("filename=\"meta.txt\""), "second filename present");
            check(body.contains(contentA) && body.contains(contentB), "file payloads present");
            check(body.endsWith("--" + boundary + "--\r\n"), "closing multipart boundary present");
            check(progressCalls.get() >= 2 && lastSent.get() == contentA.length() + contentB.length(),
                    "upload progress reported total streamed bytes");

            // Cancellation stops streaming immediately
            var cancelled = new KuboClient.CancellationToken();
            cancelled.cancel();
            boolean threwCancel = false;
            try (var stream = new MultipartDirectoryStream(root, relPaths, boundary, cancelled, null)) {
                stream.read(new byte[16], 0, 16);
            } catch (KuboClient.CancelledException expected) {
                threwCancel = true;
            }
            check(threwCancel, "cancelled token aborts MultipartDirectoryStream");

            // Non-regular file (directory) is rejected
            boolean threwDir = false;
            try (var stream = new MultipartDirectoryStream(root, List.of("song dir"), boundary,
                    new KuboClient.CancellationToken(), null)) {
                stream.read(new byte[32], 0, 32);
            } catch (IOException expected) {
                threwDir = true;
            }
            check(threwDir, "directory path rejected as non-regular file");
        } finally {
            try (var walk = Files.walk(root)) {
                walk.sorted(java.util.Comparator.reverseOrder()).forEach(p -> {
                    try { Files.deleteIfExists(p); } catch (IOException ignored) {}
                });
            }
        }
    }
}
