package chickpkg.ipfs;

import chickpkg.json.JsonCodec;
import chickpkg.util.DebugLog;

import java.io.BufferedInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.util.function.BiConsumer;
import java.net.InetAddress;
import java.net.ProtocolException;
import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.net.http.HttpTimeoutException;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Duration;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Thin Java 17 Kubo HTTP RPC v0 client (POST /api/v0/*):
 * - Single shared process-wide HttpClient (avoids JDK 17 HttpClient leak)
 * - Watchdog-guarded streaming for both success and error response bodies
 * - Loopback enforcement for localNodeOnly policy and safe Bearer token handling
 * - POST-only endpoints, ls?size=false, safe pin/update with pin/ls pre-check fallback
 */
public final class KuboClient implements AutoCloseable {
    private static final HttpClient SHARED_HTTP = HttpClient.newBuilder()
            .connectTimeout(Duration.ofSeconds(3))
            .followRedirects(HttpClient.Redirect.NEVER)
            .build();
    private static final ScheduledExecutorService SHARED_WATCHDOG = createSharedWatchdog();
    private static final ArrayBlockingQueue<byte[]> READ_BUFFER_POOL = new ArrayBlockingQueue<>(8);
    private static final int READ_BUFFER_SIZE = 64 * 1024;
    private static final Pattern CID_PATTERN = Pattern.compile("Qm[1-9A-HJ-NP-Za-km-z]{44}|b[a-z2-7]{50,128}");
    private static final Pattern IPFS_PATH = Pattern.compile("(?:^|/)ipfs/([^/?#]+)");
    private static final Pattern IPNS_PATH = Pattern.compile("(?:^|/)ipns/([^/?#]+)");
    private static final Pattern MULTIADDR =
            Pattern.compile("/(ip4|ip6|dns4|dns6|dns)/([^/]+)/tcp/(\\d{1,5})(?:/http)?/?");

    public static final Duration DEFAULT_CONTROL_TIMEOUT = Duration.ofSeconds(10);
    public static final Duration DEFAULT_RESOLVE_TIMEOUT = Duration.ofSeconds(30);
    public static final Duration DEFAULT_PUBLISH_TIMEOUT = Duration.ofMinutes(5);
    public static final Duration DEFAULT_STREAM_IDLE_TIMEOUT = Duration.ofSeconds(30);
    public static final long MAX_MANIFEST_BYTES = 16L * 1024 * 1024;
    public static final long MAX_CONTROL_RESPONSE_BYTES = MAX_MANIFEST_BYTES;

    private static ScheduledExecutorService createSharedWatchdog() {
        ScheduledThreadPoolExecutor exec = new ScheduledThreadPoolExecutor(1, r -> {
            Thread t = new Thread(r, "chickpkg-kubo-watchdog");
            t.setDaemon(true);
            return t;
        });
        exec.setRemoveOnCancelPolicy(true);
        return exec;
    }

    public record VersionInfo(String version, String commit, URI endpoint) {}

    public record LsLink(String name, String hash, int type, long size) {
        /** Kubo UnixFS ls type: 1 = Directory, 2 = File, 0 = Unspecified */
        public boolean isDirectory() { return type == 1; }
        public boolean isFile() { return type == 2; }
        public boolean isUnknownType() { return type == 0; }
    }

    public record CatResult(long bytes, String sha256) {}

    public record ParsedAddress(String kind, String target) {}

    @FunctionalInterface
    public interface ProgressCallback {
        void onBytes(long bytesWritten);
        default void onFile(int completedFiles, int totalFiles, long totalBytes) {
            onBytes(totalBytes);
        }
    }

    /** Thread-safe cancellation token with race-free listener registration. */
    public static final class CancellationToken {
        private boolean cancelled = false;
        private final List<Runnable> listeners = new ArrayList<>();

        public synchronized boolean isCancelled() { return cancelled; }

        public void cancel() {
            List<Runnable> snapshot;
            synchronized (this) {
                if (cancelled) return;
                cancelled = true;
                snapshot = new ArrayList<>(listeners);
                listeners.clear();
            }
            for (Runnable r : snapshot) {
                try { r.run(); } catch (Throwable ignored) {}
            }
        }

        public AutoCloseable onCancel(Runnable r) {
            boolean alreadyCancelled;
            synchronized (this) {
                alreadyCancelled = cancelled;
                if (!alreadyCancelled) listeners.add(r);
            }
            if (alreadyCancelled) {
                try { r.run(); } catch (Throwable ignored) {}
                return () -> {};
            }
            return () -> {
                synchronized (this) {
                    listeners.remove(r);
                }
            };
        }

        public void throwIfCancelled() throws CancelledException {
            if (isCancelled()) throw new CancelledException();
        }
    }

    private final URI endpoint;
    private final String hostPort;
    private final String bearerToken;
    private final HttpClient http;
    private final Duration controlTimeout;
    private final Duration streamIdleTimeout;

    public KuboClient(URI endpoint, String bearerToken) {
        this(endpoint, bearerToken, false, DEFAULT_CONTROL_TIMEOUT, DEFAULT_STREAM_IDLE_TIMEOUT);
    }

    public KuboClient(URI endpoint, String bearerToken, Duration controlTimeout, Duration streamIdleTimeout) {
        this(endpoint, bearerToken, false, controlTimeout, streamIdleTimeout);
    }

    public static void validateEndpoint(URI endpoint) {
        if (endpoint == null) throw new IllegalArgumentException("Kubo endpoint is null");
        if (endpoint.getUserInfo() != null) throw new IllegalArgumentException("Kubo endpoint must not contain credentials");
        if (endpoint.getHost() == null || endpoint.getHost().isBlank())
            throw new IllegalArgumentException("Kubo endpoint requires a host");
        String scheme = endpoint.getScheme();
        if (!"http".equalsIgnoreCase(scheme) && !"https".equalsIgnoreCase(scheme)) {
            throw new IllegalArgumentException("Kubo endpoint requires HTTP or HTTPS");
        }
    }

    public KuboClient(URI endpoint, String bearerToken, boolean enforceLoopback, Duration controlTimeout, Duration streamIdleTimeout) {
        validateEndpoint(endpoint);
        String scheme = endpoint.getScheme();
        boolean loopback = isLoopbackUri(endpoint);
        if (enforceLoopback && !loopback) {
            throw new IllegalArgumentException("Non-loopback Kubo endpoint rejected while localNodeOnly=true: " + endpoint);
        }
        String tok = bearerToken == null ? "" : bearerToken.trim();
        if (!tok.isEmpty() && !loopback && !"https".equalsIgnoreCase(scheme)) {
            throw new IllegalArgumentException("Refusing to send Bearer token over plain HTTP to non-loopback endpoint: " + endpoint);
        }
        this.endpoint = endpoint;
        this.hostPort = endpoint.getHost() + (endpoint.getPort() > 0 ? ":" + endpoint.getPort() : "");
        this.bearerToken = tok;
        this.controlTimeout = controlTimeout;
        this.streamIdleTimeout = streamIdleTimeout;
        this.http = SHARED_HTTP;
    }

    public URI endpoint() { return endpoint; }

    /** True for this client's HTTP request timeout, so callers classify failures without java.net.http types. */
    public static boolean isHttpTimeout(Throwable t) {
        return t instanceof HttpTimeoutException;
    }

    public static boolean isLoopbackUri(URI uri) {
        if (uri == null) return false;
        String host = uri.getHost();
        if (host == null || host.isBlank()) return false;
        if (host.equalsIgnoreCase("localhost")) return true;
        String stripped = host.startsWith("[") && host.endsWith("]") ? host.substring(1, host.length() - 1) : host;
        if (stripped.matches("\\d{1,3}(\\.\\d{1,3}){3}") || stripped.contains(":")) {
            return isLoopbackLiteral(stripped);
        }
        return false;
    }

    public static boolean isValidCid(String s) {
        return s != null && CID_PATTERN.matcher(s).matches();
    }

    public static ParsedAddress parseAddress(String raw) throws IOException {
        if (raw == null || raw.isBlank()) throw new IOException("Empty IPFS address");
        String s = raw.trim();
        if (s.regionMatches(true, 0, "ipfs://", 0, 7)) {
            String cid = stripSuffix(s.substring(7));
            if (isValidCid(cid)) return new ParsedAddress("cid", cid);
            throw new IOException("Invalid ipfs:// CID: " + raw);
        }
        if (s.regionMatches(true, 0, "ipns://", 0, 7)) {
            return classifyIpnsTarget(stripSuffix(s.substring(7)));
        }
        Matcher mIpfs = IPFS_PATH.matcher(s);
        if (mIpfs.find()) {
            String cid = mIpfs.group(1);
            if (isValidCid(cid)) return new ParsedAddress("cid", cid);
            throw new IOException("Invalid /ipfs/ CID: " + raw);
        }
        Matcher mIpns = IPNS_PATH.matcher(s);
        if (mIpns.find()) {
            return classifyIpnsTarget(mIpns.group(1));
        }
        if (isValidCid(s)) {
            return new ParsedAddress("cid", s);
        }
        if (s.startsWith("_dnslink.")) {
            return classifyIpnsTarget(s.substring("_dnslink.".length()));
        }
        if (s.contains(".") && !s.contains("/") && !s.contains(" ") && !s.contains("://")) {
            return classifyIpnsTarget(s);
        }
        if (s.startsWith("k51")) {
            return classifyIpnsTarget(s);
        }
        throw new IOException("Unrecognized CID / IPNS / DNSLink address: " + raw);
    }

    private static ParsedAddress classifyIpnsTarget(String target) throws IOException {
        if (target == null || target.isBlank() || target.contains("..") || hasUnsafeTargetChar(target)) {
            throw new IOException("Invalid IPNS/DNSLink target: " + target);
        }
        if (target.contains(".") && !target.startsWith("k51") && !target.startsWith("k2k4")) {
            return new ParsedAddress("dnslink", target);
        }
        IpnsId.decode(target);
        return new ParsedAddress("ipns", target);
    }

    private static boolean hasUnsafeTargetChar(String target) {
        for (int i = 0; i < target.length(); i++) {
            char c = target.charAt(i);
            if (c <= 0x20 || c == 0x7F || Character.isWhitespace(c)
                    || c == '/' || c == '\\' || c == '?' || c == '#') {
                return true;
            }
        }
        return false;
    }

    private static String stripSuffix(String s) {
        int end = s.length();
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            if (c == '/' || c == '?' || c == '#') {
                end = i;
                break;
            }
        }
        return s.substring(0, end);
    }

    public static List<URI> discoverLoopbackEndpoints(String ipfsPathEnv, String userHome) {
        List<URI> result = new ArrayList<>();
        if (ipfsPathEnv != null && !ipfsPathEnv.isBlank()) {
            addApiFile(result, Path.of(ipfsPathEnv, "api"));
        }
        if (userHome != null && !userHome.isBlank()) {
            addApiFile(result, Path.of(userHome, ".ipfs", "api"));
        }
        if (result.isEmpty()) addApiFile(result, Path.of("/api"));
        URI fallback = URI.create("http://127.0.0.1:5001");
        if (!result.contains(fallback)) result.add(fallback);
        return List.copyOf(result);
    }

    private static void addApiFile(List<URI> result, Path file) {
        try {
            if (Files.isRegularFile(file, LinkOption.NOFOLLOW_LINKS)) {
                String raw = Files.readString(file, StandardCharsets.UTF_8).trim();
                if (raw.matches("127[.]0[.]0[.]1:[0-9]{1,5}"))
                    raw = "/ip4/127.0.0.1/tcp/" + raw.substring(raw.indexOf(':') + 1);
                URI uri = apiFromMultiaddr(raw);
                if (uri != null && !result.contains(uri)) result.add(uri);
            }
        } catch (IOException ignored) {}
    }

    public static URI apiFromMultiaddr(String multiaddr) {
        Matcher m = MULTIADDR.matcher(multiaddr == null ? "" : multiaddr);
        if (!m.matches()) return null;
        String proto = m.group(1);
        String host = m.group(2);
        int port = Integer.parseInt(m.group(3));
        if (port < 1 || port > 65535) return null;
        boolean loopback;
        if (proto.startsWith("dns")) {
            loopback = host.equalsIgnoreCase("localhost");
        } else if (proto.equals("ip4")) {
            loopback = host.matches("\\d{1,3}(\\.\\d{1,3}){3}") && isLoopbackLiteral(host);
        } else {
            loopback = host.contains(":") && isLoopbackLiteral(host);
        }
        if (!loopback) return null;
        return URI.create("http://" + (host.contains(":") ? "[" + host + "]" : host) + ":" + port);
    }

    private static boolean isLoopbackLiteral(String host) {
        try {
            return InetAddress.getByName(host).isLoopbackAddress();
        } catch (IOException e) {
            return false;
        }
    }

    public VersionInfo version() throws IOException {
        Map<String, Object> obj = postJson("/api/v0/version", controlTimeout);
        String ver = JsonCodec.asString(obj, "Version");
        String commit = JsonCodec.asString(obj, "Commit");
        if (ver == null || ver.isBlank()) throw new IOException("Missing Version in /api/v0/version response");
        return new VersionInfo(ver, commit == null ? "" : commit, endpoint);
    }

    public enum NodeState { ONLINE, DEGRADED, OFFLINE }

    public Map<String, Object> healthCheck() throws IOException {
        String version = "";
        NodeState state;
        try {
            version = version().version();
            state = diagnosticHealthy() ? NodeState.ONLINE : NodeState.DEGRADED;
        } catch (IOException | IllegalArgumentException e) {
            if (Thread.currentThread().isInterrupted()) throw new IOException(e);
            state = e instanceof KuboHttpException || e instanceof IllegalArgumentException
                    ? NodeState.DEGRADED : NodeState.OFFLINE;
        }
        return Map.of("healthy", state == NodeState.ONLINE, "version", version,
                "endpoint", endpoint.toString(), "nodeState", state.name());
    }

    private boolean diagnosticHealthy() throws IOException {
        var response = sendRaw(buildPost("/api/v0/diag/healthy", controlTimeout));
        String body = response.body().trim();
        boolean healthy = response.statusCode() == 200 && !body.equalsIgnoreCase("false");
        if (healthy && body.startsWith("{")) {
            var status = JsonCodec.parseObject(body);
            healthy = !Boolean.FALSE.equals(status.get("Healthy")) && !Boolean.FALSE.equals(status.get("healthy"));
        }
        return healthy;
    }

    public String keyImportPkcs8Pem(String keyName, String pemText) throws IOException {
        URI ep = Objects.requireNonNull(this.endpoint, "endpoint");
        if (!isLoopbackUri(ep) && (!"https".equalsIgnoreCase(ep.getScheme()) || bearerToken.isEmpty()))
            throw new IOException("Refusing private-key import over non-loopback endpoint without authenticated HTTPS: " + ep);
        String boundary = "chickpkg-" + UUID.randomUUID();
        String body = "--" + boundary + "\r\nContent-Disposition: form-data; name=\"file\"; filename=\"key.pem\"\r\n"
                + "Content-Type: application/octet-stream\r\n\r\n" + pemText + "\r\n--" + boundary + "--\r\n";
        var base = buildPost("/api/v0/key/import?arg=" + enc(keyName) + "&format=pem-pkcs8-cleartext", controlTimeout);
        var request = HttpRequest.newBuilder(base, (k, v) -> true)
                .header("Content-Type", "multipart/form-data; boundary=" + boundary)
                .POST(HttpRequest.BodyPublishers.ofString(body)).build();
        var response = sendRaw(request);
        // Never surface a server response that could echo private material.
        if (response.statusCode() != 200) throw new IOException("Key import HTTP " + response.statusCode());
        try {
            String id = JsonCodec.asString(JsonCodec.parseObject(response.body()), "Id");
            if (id != null && !id.isBlank()) return id;
        } catch (IllegalArgumentException ignored) {}
        throw new IOException("Invalid key import response");
    }

    @FunctionalInterface
    public interface UploadProgress {
        void onStream(int fileIndex, int totalFiles, long bytesSent, String path);
    }

    public String addDirectory(Path rootDir, List<String> relativePaths, boolean pin,
            CancellationToken cancel, BiConsumer<Integer, String> progress) throws IOException {
        return addDirectory(rootDir, relativePaths, pin, cancel, progress, null);
    }

    public String addDirectory(Path rootDir, List<String> relativePaths, boolean pin,
            CancellationToken cancel, BiConsumer<Integer, String> progress, UploadProgress uploadProgress) throws IOException {
        return addDirectoryMeasured(rootDir, relativePaths, pin, cancel, progress, uploadProgress).cid();
    }

    public record DirectoryUpload(String cid, Map<String, String> streamedDigests, Map<String, Long> streamedSizes) {}

    public DirectoryUpload addDirectoryMeasured(Path rootDir, List<String> relativePaths, boolean pin,
            CancellationToken cancel, BiConsumer<Integer, String> progress, UploadProgress uploadProgress) throws IOException {
        CancellationToken token = cancel == null ? new CancellationToken() : cancel;
        token.throwIfCancelled();
        String boundary = "chickpkg-" + UUID.randomUUID();
        List<String> normalizedPaths = new ArrayList<>(relativePaths.size());
        for (String relative : relativePaths) {
            token.throwIfCancelled();
            String path = PathSafety.normalizeRelativePath(relative);
            Path file = PathSafety.resolveContained(rootDir, path);
            if (!Files.isRegularFile(file, LinkOption.NOFOLLOW_LINKS))
                throw new IOException("Expected a regular file: " + path);
            normalizedPaths.add(path);
        }
        // Kubo can wait for the entire upload before returning response headers.
        Duration timeout = Duration.ofHours(24);
        var base = buildPost("/api/v0/add?wrap-with-directory=true&cid-version=1&raw-leaves=true"
                + "&chunker=size-1048576&hash=sha2-256&trickle=false"
                + "&max-file-links=1024&max-directory-links=0&max-hamt-fanout=256&pin=" + pin, timeout);
        var activeStream = new java.util.concurrent.atomic.AtomicReference<MultipartDirectoryStream>();
        AutoCloseable cancelStream = token.onCancel(() -> {
            MultipartDirectoryStream s = activeStream.getAndSet(null);
            if (s != null) s.close();
        });
        var request = HttpRequest.newBuilder(base, (k, v) -> true)
                .header("Content-Type", "multipart/form-data; boundary=" + boundary)
                .POST(HttpRequest.BodyPublishers.ofInputStream(() -> {
                    MultipartDirectoryStream s = new MultipartDirectoryStream(
                            rootDir, normalizedPaths, boundary, token, uploadProgress);
                    MultipartDirectoryStream prev = activeStream.getAndSet(s);
                    if (prev != null) prev.close();
                    if (token.isCancelled()) s.close();
                    return new BufferedInputStream(s, 256 * 1024);
                }))
                .build();
        try {
            var response = sendStream(request, token, timeout);
            try (InputStream body = response.body()) {
                checkStreamErrorHeaders(response);
                AddResponse lines = new AddResponse(progress);
                streamWithWatchdog(body, token, lines::accept);
                lines.finishLine();
                token.throwIfCancelled();
                if (lines.root == null || lines.root.isBlank()) throw new IOException("Missing Kubo root CID");
                var stream = activeStream.get();
                if (stream == null || !stream.finishedFiles()) throw new IOException("Incomplete directory upload");
                return new DirectoryUpload(lines.root, stream.streamedDigests(), stream.streamedSizes());
            }
        } finally {
            try { cancelStream.close(); } catch (Exception ignored) {}
            MultipartDirectoryStream s = activeStream.getAndSet(null);
            if (s != null) s.close();
        }
    }

    private static final class AddResponse {
        private final ByteArrayOutputStream line = new ByteArrayOutputStream();
        private final BiConsumer<Integer, String> progress;
        private int index;
        private String root;

        AddResponse(BiConsumer<Integer, String> progress) { this.progress = progress; }

        void accept(byte[] bytes, int length) throws IOException {
            int start = 0;
            for (int i = 0; i < length; i++) {
                if (bytes[i] == '\n') {
                    int chunkLen = i - start;
                    if (chunkLen > 0) {
                        if (line.size() + chunkLen > 1024 * 1024) throw new IOException("Oversized Kubo add response line");
                        line.write(bytes, start, chunkLen);
                    }
                    finishLine();
                    start = i + 1;
                }
            }
            int remaining = length - start;
            if (remaining > 0) {
                if (line.size() + remaining > 1024 * 1024) throw new IOException("Oversized Kubo add response line");
                line.write(bytes, start, remaining);
            }
        }

        void finishLine() throws IOException {
            String json = line.toString(StandardCharsets.UTF_8);
            line.reset();
            if (json.isBlank()) return;
            try {
                var entry = JsonCodec.parseObject(json);
                String name = JsonCodec.asString(entry, "Name");
                if (name == null) throw new IOException("Missing Kubo add entry name");
                if (name.isEmpty()) root = JsonCodec.asString(entry, "Hash");
                if (progress != null) progress.accept(++index, name);
            } catch (IllegalArgumentException e) {
                throw new IOException("Invalid Kubo add response", e);
            }
        }
    }

    public String namePublish(String cid, String keyName, String lifetime) throws IOException {
        return namePublish(cid, keyName, lifetime, null);
    }

    public static final class RemoteOutcomeUnknownException extends IOException {
        RemoteOutcomeUnknownException(IOException cause) {
            super("IPNS response lost, remote outcome unknown", cause);
        }
    }

    public String namePublish(String cid, String keyName, String lifetime, CancellationToken cancel) throws IOException {
        String path = "/api/v0/name/publish?arg=" + enc("/ipfs/" + cid)
                + "&key=" + enc(keyName) + "&lifetime=" + enc(lifetime);
        var request = buildPost(path, DEFAULT_PUBLISH_TIMEOUT);
        RawResponse response;
        try {
            response = sendRawCancellable(request, cancel, DEFAULT_PUBLISH_TIMEOUT);
        } catch (CancelledException | java.net.ConnectException e) {
            throw e;
        } catch (IOException e) {
            throw new RemoteOutcomeUnknownException(e);
        }
        var result = responseJson(response, path);
        if (result.containsKey("Value") && !("/ipfs/" + cid).equals(result.get("Value")))
            throw new IOException("Published IPNS value does not match requested CID");
        String name = JsonCodec.asString(result, "Name");
        if (name == null || name.isBlank()) throw new IOException("Missing published IPNS name");
        return name;
    }

    /**
     * Exposes a pinned root CID under Kubo MFS (e.g. {@code /chick-pkg/<name>}) so it appears immediately
     * in IPFS Desktop's Files tab without duplicating any stored blocks.
     */
    public String mfsLink(String mfsDir, String entryName, String cid) throws IOException {
        String safeEntry = PathSafety.validatePackageName(entryName);
        String dir = mfsDir == null || mfsDir.isBlank() ? "/chick-pkg" : mfsDir.trim();
        if (!dir.startsWith("/")) dir = "/" + dir;
        while (dir.length() > 1 && dir.endsWith("/")) dir = dir.substring(0, dir.length() - 1);
        return mfsLinkPath("/".equals(dir) ? "/" + safeEntry : dir + "/" + safeEntry, cid);
    }

    private static String normalizeMfsPath(String mfsPath, boolean allowRoot) throws IOException {
        if (mfsPath == null || !mfsPath.startsWith("/") || mfsPath.contains("\\")
                || mfsPath.contains("//") || mfsPath.chars().anyMatch(c -> c < 0x20)
                || (!allowRoot && mfsPath.equals("/"))) {
            throw new IOException("Invalid MFS path");
        }
        for (String segment : mfsPath.split("/")) {
            if (segment.equals(".") || segment.equals("..")) throw new IOException("Invalid MFS segment");
        }
        return mfsPath.length() > 1 && mfsPath.endsWith("/")
                ? mfsPath.substring(0, mfsPath.length() - 1) : mfsPath;
    }

    private static boolean missingMfsEntry(RawResponse res) {
        if (res.statusCode() == 404) return true;
        String msg = res.body().toLowerCase(Locale.ROOT);
        return res.statusCode() == 500 && (msg.contains("does not exist") || msg.contains("not found"));
    }

    public Optional<String> filesStat(String mfsPath) throws IOException {
        String path = normalizeMfsPath(mfsPath, true);
        var res = sendRaw(buildPost("/api/v0/files/stat?arg=" + enc(path), controlTimeout));
        if (missingMfsEntry(res)) return Optional.empty();
        String hash = JsonCodec.asString(responseJson(res, "files/stat"), "Hash");
        if (!isValidCid(hash)) throw new IOException("Invalid CID in files/stat response");
        return Optional.of(hash);
    }

    public void filesRm(String mfsPath) throws IOException {
        filesRmInternal(normalizeMfsPath(mfsPath, false), null);
    }

    /**
     * Re-checks files/stat immediately before files/rm and refuses removal if the entry's CID changed.
     * Returns true when absent or removed, false when blocked by an external CID mismatch.
     */
    public boolean filesRmIfMatches(String mfsPath, String expectedCid) throws IOException {
        return filesRmInternal(normalizeMfsPath(mfsPath, false), Objects.requireNonNull(expectedCid, "expectedCid"));
    }

    private boolean filesRmInternal(String path, String expectedCid) throws IOException {
        Optional<String> current = filesStat(path);
        if (current.isEmpty()) return true;
        if (expectedCid != null && !expectedCid.equals(current.get())) return false;
        try {
            var res = sendRaw(buildPost("/api/v0/files/rm?arg=" + enc(path) + "&recursive=true", controlTimeout));
            if (res.statusCode() != 200 && !missingMfsEntry(res)) {
                throw new IOException("Kubo files/rm failed: HTTP " + res.statusCode() + " " + truncate(res.body()));
            }
            return true;
        } catch (IOException e) {
            if (isTrailerProtocolError(e) && filesStat(path).isEmpty()) return true;
            throw e;
        }
    }

    public String mfsLinkPath(String targetPath, String cid) throws IOException {
        if (!isValidCid(cid)) throw new IOException("Invalid CID for MFS link: " + cid);
        String target = normalizeMfsPath(targetPath, false);
        return mfsLinkPathChecked(target, cid, filesStat(target));
    }

    public String mfsLinkPathChecked(String targetPath, String cid, Optional<String> existing) throws IOException {
        if (!isValidCid(cid)) throw new IOException("Invalid CID for MFS link: " + cid);
        String target = normalizeMfsPath(targetPath, false);
        if (existing != null && existing.isPresent() && cid.equals(existing.get())) {
            return target;
        }
        String dir = target.substring(0, Math.max(1, target.lastIndexOf('/')));
        var mkdir = sendRaw(buildPost("/api/v0/files/mkdir?arg=" + enc(dir) + "&parents=true", controlTimeout));
        if (mkdir.statusCode() != 200) {
            throw new IOException("Kubo files/mkdir failed: HTTP " + mkdir.statusCode() + " " + truncate(mkdir.body()));
        }
        if (existing != null && existing.isPresent()) {
            if (!filesRmIfMatches(target, existing.get())) {
                throw new IOException("DRIFT_MFS: MFS entry changed concurrently at " + target);
            }
        }
        var cp = sendRaw(buildPost("/api/v0/files/cp?arg=" + enc("/ipfs/" + cid) + "&arg=" + enc(target), controlTimeout));
        if (cp.statusCode() != 200) {
            throw new IOException("Kubo files/cp failed: HTTP " + cp.statusCode() + " " + truncate(cp.body()));
        }
        return target;
    }

    public void keyRemove(String keyName) throws IOException {
        var res = sendRaw(buildPost("/api/v0/key/rm?arg=" + enc(keyName), controlTimeout));
        String msg = res.body().toLowerCase(Locale.ROOT);
        if (res.statusCode() == 200 || res.statusCode() == 404 || (res.statusCode() == 500
                && (msg.contains("not found") || msg.contains("not exist") || msg.contains("not-exist")
                    || msg.contains("no key named") || msg.contains("no such key")))) return;
        throw new IOException("Key removal HTTP " + res.statusCode());
    }

    public Map<String, String> keyList() throws IOException {
        var keys = JsonCodec.asList(postJson("/api/v0/key/list", controlTimeout), "Keys");
        Map<String, String> result = new LinkedHashMap<>();
        if (keys != null) for (Object item : keys) {
            if (!(item instanceof Map<?, ?> key) || !(key.get("Name") instanceof String name)
                    || !(key.get("Id") instanceof String id)) throw new IOException("Invalid Kubo key entry");
            result.put(name, id);
        }
        return result;
    }

    public CatResult hashFile(String path, long limit, CancellationToken cancel) throws IOException {
        var response = sendStream(buildPost("/api/v0/cat?arg=" + enc(path), controlTimeout), cancel);
        var digest = sha256Digest();
        long[] size = {0};
        try (var in = response.body()) {
            streamWithWatchdog(in, cancel, (bytes, n) -> {
                if ((size[0] += n) > limit) throw new IOException("Signed package exceeds download limit");
                digest.update(bytes, 0, n);
            });
            checkStreamErrorHeaders(response);
        }
        return new CatResult(size[0], HexFormat.of().formatHex(digest.digest()));
    }

    public Map<String, Object> pinList() throws IOException {
        Map<String, Object> merged = new LinkedHashMap<>();
        Map<String, Object> direct = JsonCodec.asObject(postJson("/api/v0/pin/ls?type=direct", controlTimeout), "Keys");
        if (direct != null) merged.putAll(direct);
        Map<String, Object> recursive = JsonCodec.asObject(postJson("/api/v0/pin/ls?type=recursive", controlTimeout), "Keys");
        if (recursive != null) merged.putAll(recursive);
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("Keys", merged);
        return out;
    }

    public void pinAddFile(String cid) throws IOException {
        pinAdd(cid, false);
    }

    public String peerId() throws IOException {
        return tryPeerId().orElseThrow(() -> new IOException("Kubo /api/v0/id unavailable"));
    }

    public Optional<String> tryPeerId() throws IOException {
        var res = sendRaw(buildPost("/api/v0/id", controlTimeout));
        if (res.statusCode() == 404 || res.statusCode() == 405 || res.statusCode() == 501) return Optional.empty();
        var obj = responseJson(res, "id");
        String id = JsonCodec.asString(obj, "ID");
        if (id == null || id.isBlank()) throw new IOException("Missing ID in /api/v0/id response");
        return Optional.of(id);
    }

    public String resolveName(String nameOrPath) throws IOException {
        return resolveName(nameOrPath, false, null);
    }

    /** Same as {@link #resolveName(String)}, cancellable via token. */
    public String resolveName(String nameOrPath, CancellationToken cancel) throws IOException {
        return resolveName(nameOrPath, false, cancel);
    }

    public String resolveName(String nameOrPath, boolean nocache, CancellationToken cancel) throws IOException {
        String arg = nameOrPath.startsWith("/ipns/") ? nameOrPath : "/ipns/" + nameOrPath;
        Map<String, Object> obj = postJson("/api/v0/name/resolve?arg=" + enc(arg) + (nocache ? "&nocache=true" : ""),
                DEFAULT_RESOLVE_TIMEOUT, cancel);
        String path = JsonCodec.asString(obj, "Path");
        if (path == null) throw new IOException("Missing Path in /api/v0/name/resolve response");
        ParsedAddress parsed = parseAddress(path);
        if (!"cid".equals(parsed.kind())) {
            throw new IOException("name/resolve did not return an /ipfs/ CID: " + path);
        }
        return parsed.target();
    }

    /** UnixFS files can have child blocks. Only a typed link or stat identifies a directory. */
    public boolean isDirectory(LsLink link) throws IOException {
        if (link.isFile()) return false;
        if (link.isDirectory()) return true;
        if (link.isUnknownType() && isValidCid(link.hash())) {
            var stat = postJson("/api/v0/files/stat?arg=" + enc("/ipfs/" + link.hash()), controlTimeout);
            String type = JsonCodec.asString(stat, "Type");
            if ("file".equals(type)) return false;
            if ("directory".equals(type)) return true;
        }
        throw new IOException("Unverified UnixFS type: " + link.name());
    }

    /** Default fast listing with size=false&resolve-type=false. */
    public List<LsLink> listDir(String cidOrSubpath) throws IOException {
        return listDir(cidOrSubpath, false);
    }

    /**
     * Lists directory links with size=false (avoids recursive stat latency).
     * Pass resolveType=true when traversing plain directories to resolve link types.
     */
    public List<LsLink> listDir(String cidOrSubpath, boolean resolveType) throws IOException {
        return listDir(cidOrSubpath, resolveType, null);
    }

    /** Same as {@link #listDir(String, boolean)}, cancellable via token. */
    public List<LsLink> listDir(String cidOrSubpath, boolean resolveType, CancellationToken cancel) throws IOException {
        String path = "/api/v0/ls?arg=" + enc(cidOrSubpath) + "&size=false&resolve-type=" + resolveType;
        Map<String, Object> obj = postJson(path, DEFAULT_RESOLVE_TIMEOUT, cancel);
        List<Object> objects = JsonCodec.asList(obj, "Objects");
        if (objects == null || objects.isEmpty()) return List.of();
        List<LsLink> links = new ArrayList<>();
        for (Object item : objects) {
            if (!(item instanceof Map<?, ?> m)) continue;
            @SuppressWarnings("unchecked")
            List<Object> rawLinks = JsonCodec.asList((Map<String, Object>) m, "Links");
            if (rawLinks == null) continue;
            for (Object lObj : rawLinks) {
                if (!(lObj instanceof Map<?, ?> lm)) continue;
                @SuppressWarnings("unchecked")
                Map<String, Object> linkMap = (Map<String, Object>) lm;
                String name = JsonCodec.asString(linkMap, "Name");
                String hash = JsonCodec.asString(linkMap, "Hash");
                Long type = JsonCodec.asLong(linkMap, "Type");
                Long size = JsonCodec.asLong(linkMap, "Size");
                if (name != null && hash != null) {
                    links.add(new LsLink(name, hash, type == null ? 0 : type.intValue(), size == null ? -1 : size));
                }
            }
        }
        return links;
    }

    /**
     * Queries exact file size via POST /api/v0/files/stat?arg=/ipfs/<cidPath> (used to verify legacy cat EOF size
     * when no manifest hash/size is available). Returns -1 if stat is unsupported by endpoint.
     */
    public long statFileSize(String cidPath) {
        try {
            String arg = cidPath.startsWith("/ipfs/") ? cidPath : "/ipfs/" + cidPath;
            Map<String, Object> obj = postJson("/api/v0/files/stat?arg=" + enc(arg), controlTimeout);
            Long size = JsonCodec.asLong(obj, "Size");
            return size == null ? -1L : size;
        } catch (IOException ignored) {
            return -1L;
        }
    }

    public String catString(String cidPath, long maxBytes, CancellationToken cancel) throws IOException {
        return new String(catBytes(cidPath, Math.min(maxBytes, MAX_MANIFEST_BYTES), cancel), StandardCharsets.UTF_8);
    }

    public byte[] catBytes(String cidPath, long limit, CancellationToken cancel) throws IOException {
        HttpRequest req = buildPost("/api/v0/cat?arg=" + enc(cidPath), controlTimeout);
        HttpResponse<InputStream> res = sendStream(req, cancel);
        long contentLengthHeader = res.headers().firstValueAsLong("Content-Length").orElse(-1L);
        try (InputStream in = res.body()) {
            if (contentLengthHeader > limit) {
                throw new IOException("Content exceeds limit of " + limit + " bytes (Content-Length=" + contentLengthHeader + ")");
            }
            int initialCap = contentLengthHeader >= 0
                    ? (int) Math.min(contentLengthHeader, Math.min(limit, Integer.MAX_VALUE - 8))
                    : 4096;
            ByteArrayOutputStream out = new ByteArrayOutputStream(initialCap);
            streamWithWatchdog(in, cancel, (buf, n) -> {
                if (out.size() + n > limit) {
                    throw new IOException("Content exceeds limit of " + limit + " bytes");
                }
                out.write(buf, 0, n);
            });
            checkStreamErrorHeaders(res);
            return out.toByteArray();
        }
    }

    public CatResult catToFile(
            String cidPath,
            Path destFile,
            long maxBytes,
            Long expectedSize,
            String expectedSha256,
            CancellationToken cancel,
            ProgressCallback progress
    ) throws IOException {
        return catToFile(cidPath, destFile, maxBytes, expectedSize, expectedSha256, cancel, progress, true);
    }

    public CatResult catToFile(
            String cidPath,
            Path destFile,
            long maxBytes,
            Long expectedSize,
            String expectedSha256,
            CancellationToken cancel,
            ProgressCallback progress,
            boolean durable
    ) throws IOException {
        HttpRequest req = buildPost("/api/v0/cat?arg=" + enc(cidPath), controlTimeout);
        HttpResponse<InputStream> res = sendStream(req, cancel);
        long contentLengthHeader = res.headers().firstValueAsLong("Content-Length").orElse(-1L);
        MessageDigest digest = sha256Digest();
        long[] written = {0L};
        try (InputStream in = res.body()) {
            if (contentLengthHeader >= 0) {
                if (contentLengthHeader > maxBytes) {
                    throw new IOException("File exceeds maximum allowed size (" + maxBytes + " bytes): " + cidPath
                            + " (Content-Length=" + contentLengthHeader + ")");
                }
                if (expectedSize != null && expectedSize >= 0 && contentLengthHeader != expectedSize) {
                    throw new IOException("Size mismatch for " + cidPath + ": expected " + expectedSize
                            + ", Content-Length=" + contentLengthHeader);
                }
            }
            Files.createDirectories(destFile.getParent());
            try (FileChannel ch = FileChannel.open(destFile,
                    StandardOpenOption.CREATE, StandardOpenOption.TRUNCATE_EXISTING, StandardOpenOption.WRITE)) {
                streamWithWatchdog(in, cancel, (buf, n) -> {
                    if (expectedSize != null && expectedSize >= 0 && n > expectedSize - written[0])
                        throw new IOException("Size mismatch for " + cidPath + ": stream exceeds " + expectedSize);
                    written[0] = Math.addExact(written[0], n);
                    if (written[0] > maxBytes) {
                        throw new IOException("File exceeds maximum allowed size (" + maxBytes + " bytes): " + cidPath);
                    }
                    digest.update(buf, 0, n);
                    ByteBuffer bb = ByteBuffer.wrap(buf, 0, n);
                    while (bb.hasRemaining()) ch.write(bb);
                    if (progress != null) progress.onBytes(written[0]);
                });
                checkStreamErrorHeaders(res);
                if (durable) ch.force(true);
            } catch (IOException | RuntimeException e) {
                try { Files.deleteIfExists(destFile); } catch (IOException ignored) {}
                throw e;
            }
        }
        String actualSha = HexFormat.of().formatHex(digest.digest());
        if (contentLengthHeader >= 0 && written[0] != contentLengthHeader) {
            try { Files.deleteIfExists(destFile); } catch (IOException ignored) {}
            throw new IOException("Truncated Kubo stream for " + cidPath + ": Content-Length=" + contentLengthHeader + ", got=" + written[0]);
        }
        if (expectedSize != null && expectedSize >= 0 && written[0] != expectedSize) {
            try { Files.deleteIfExists(destFile); } catch (IOException ignored) {}
            throw new IOException("Size mismatch for " + cidPath + ": expected " + expectedSize + ", got " + written[0]);
        }
        if (expectedSha256 != null && !expectedSha256.isBlank() && !expectedSha256.equalsIgnoreCase(actualSha)) {
            try { Files.deleteIfExists(destFile); } catch (IOException ignored) {}
            throw new IOException("SHA-256 mismatch for " + cidPath + ": expected " + expectedSha256 + ", got " + actualSha);
        }
        return new CatResult(written[0], actualSha);
    }

    public enum PinKind { ABSENT, DIRECT, RECURSIVE, INDIRECT, UNKNOWN }

    public boolean isRecursivelyPinned(String cid) throws IOException {
        return isValidCid(cid) && pinKeys(cid, "recursive").containsKey(cid);
    }

    public boolean isPinned(String cidOrPath, boolean recursiveOnly) throws IOException {
        if (!pinKeys(cidOrPath, "recursive").isEmpty()) return true;
        return !recursiveOnly && !pinKeys(cidOrPath, "direct").isEmpty();
    }

    /**
     * Checks a list of pin targets in multi-arg batches using O(1) explicit pin types
     * ({@code recursive} / {@code direct}, never {@code all} which traverses indirect DAGs)
     * and falls back to per-target checks only for chunks reporting a missing pin.
     */
    public Set<String> findMissingPins(List<String> targets, boolean recursiveOnly, CancellationToken cancel)
            throws IOException {
        if (targets == null || targets.isEmpty()) return new LinkedHashSet<>();
        Set<String> missingRecursive = findMissingPinsByType(targets, "recursive", cancel);
        if (recursiveOnly || missingRecursive.isEmpty()) return missingRecursive;
        return findMissingPinsByType(new ArrayList<>(missingRecursive), "direct", cancel);
    }

    private Set<String> findMissingPinsByType(List<String> targets, String type, CancellationToken cancel)
            throws IOException {
        Set<String> missing = new LinkedHashSet<>();
        if (targets.size() == 1) {
            if (cancel != null) cancel.throwIfCancelled();
            String single = targets.get(0);
            if (pinKeys(single, type).isEmpty()) missing.add(single);
            return missing;
        }
        int idx = 0;
        while (idx < targets.size()) {
            if (cancel != null) cancel.throwIfCancelled();
            List<String> chunk = new ArrayList<>();
            StringBuilder query = new StringBuilder("/api/v0/pin/ls?type=").append(type);
            while (idx < targets.size() && chunk.size() < 64) {
                String t = targets.get(idx);
                String part = "&arg=" + enc(t);
                if (!chunk.isEmpty() && query.length() + part.length() > 6000) break;
                query.append(part);
                chunk.add(t);
                idx++;
            }
            RawResponse res = sendRaw(buildPost(query.toString(), controlTimeout));
            if (res.statusCode() == 200) {
                Map<String, Object> obj = responseJson(res, "pin/ls");
                Map<String, Object> keys = JsonCodec.asObject(obj, "Keys");
                if (keys != null && !keys.isEmpty()) {
                    continue;
                }
                for (String t : chunk) {
                    if (cancel != null) cancel.throwIfCancelled();
                    if (pinKeys(t, type).isEmpty()) missing.add(t);
                }
                continue;
            }
            String body = res.body() == null ? "" : res.body().toLowerCase(Locale.ROOT);
            if ((res.statusCode() == 500 && body.contains("not pinned")) || res.statusCode() == 400) {
                for (String t : chunk) {
                    if (cancel != null) cancel.throwIfCancelled();
                    if (pinKeys(t, type).isEmpty()) missing.add(t);
                }
            } else {
                responseJson(res, "pin/ls");
            }
        }
        return missing;
    }

    /** Single-target pin/ls reports the resolved CID as the key, even for a path argument. */
    public Optional<String> resolvedPinCid(String path) throws IOException {
        var keys = pinKeys(path, "recursive");
        if (keys.isEmpty()) keys = pinKeys(path, "direct");
        if (keys.size() != 1) return Optional.empty();
        String cid = keys.keySet().iterator().next();
        return isValidCid(cid) ? Optional.of(cid) : Optional.empty();
    }

    /** Probes explicit pin kinds ({@code recursive}, then {@code direct}) without triggering Kubo's {@code type=all} indirect DAG scan. */
    public PinKind pinType(String cidOrPath) throws IOException {
        PinKind rec = classifyPinKeys(pinKeys(cidOrPath, "recursive"));
        if (rec == PinKind.RECURSIVE || rec == PinKind.DIRECT) return rec;
        PinKind dir = classifyPinKeys(pinKeys(cidOrPath, "direct"));
        if (dir == PinKind.RECURSIVE || dir == PinKind.DIRECT) return dir;
        return rec != PinKind.ABSENT ? rec : dir;
    }

    private static PinKind classifyPinKeys(Map<String, Object> keys) {
        if (keys.isEmpty()) return PinKind.ABSENT;
        PinKind found = PinKind.UNKNOWN;
        for (Object value : keys.values()) {
            if (!(value instanceof Map<?, ?> info)) continue;
            String type = info.get("Type") == null ? "" : info.get("Type").toString().toLowerCase(Locale.ROOT);
            if ("recursive".equals(type)) return PinKind.RECURSIVE;
            if ("direct".equals(type)) found = PinKind.DIRECT;
            else if (("indirect".equals(type) || type.startsWith("indirect ")) && found == PinKind.UNKNOWN) {
                found = PinKind.INDIRECT;
            }
        }
        return found;
    }

    private Map<String, Object> pinKeys(String cid, String type) throws IOException {
        if (cid == null || cid.isBlank()) throw new IOException("Missing pin target");
        HttpRequest req = buildPost("/api/v0/pin/ls?arg=" + enc(cid) + "&type=" + type, controlTimeout);
        RawResponse res = sendRaw(req);
        if (res.statusCode() == 500 && res.body() != null && res.body().toLowerCase(Locale.ROOT).contains("not pinned")) {
            return Map.of();
        }
        Map<String, Object> obj = responseJson(res, "pin/ls");
        Map<String, Object> keys = JsonCodec.asObject(obj, "Keys");
        return keys == null ? Map.of() : keys;
    }

    public void pinAdd(String cid) throws IOException {
        pinAdd(cid, true, null);
    }

    public void pinAdd(String cidOrPath, boolean recursive) throws IOException {
        pinAdd(cidOrPath, recursive, null);
    }

    public void pinAdd(String cidOrPath, boolean recursive, CancellationToken cancel) throws IOException {
        pinAddResolved(cidOrPath, recursive, cancel);
    }

    /** Pins a CID or IPFS path and returns the resolved CIDs reported in Kubo's {@code Pins[]} array. */
    public List<String> pinAddResolved(String cidOrPath, boolean recursive, CancellationToken cancel) throws IOException {
        HttpRequest req = buildPost("/api/v0/pin/add?arg=" + enc(cidOrPath) + "&recursive=" + recursive,
                DEFAULT_RESOLVE_TIMEOUT);
        var res = cancel == null ? sendRaw(req) : sendRawCancellable(req, cancel, DEFAULT_RESOLVE_TIMEOUT);
        if (res.statusCode() == 500 && res.body().toLowerCase(Locale.ROOT).contains("already pinned")) {
            return isValidCid(cidOrPath) ? List.of(cidOrPath) : List.of();
        }
        Map<String, Object> obj = responseJson(res, "pin/add");
        List<Object> rawPins = JsonCodec.asList(obj, "Pins");
        List<String> resolved = new ArrayList<>();
        if (rawPins != null) {
            for (Object item : rawPins) {
                if (item instanceof String s && isValidCid(s)) resolved.add(s);
            }
        }
        return resolved;
    }

    public void pinRemove(String cid) throws IOException {
        pinRemove(cid, true);
    }

    public void pinRemove(String cidOrPath, boolean recursive) throws IOException {
        HttpRequest req = buildPost("/api/v0/pin/rm?arg=" + enc(cidOrPath) + "&recursive=" + recursive, controlTimeout);
        RawResponse res = sendRaw(req);
        if (res.statusCode() == 200) return;
        if (res.statusCode() == 500 && res.body() != null && res.body().toLowerCase(Locale.ROOT).contains("not pinned")) {
            return;
        }
        throw new IOException("Kubo pin/rm failed: HTTP " + res.statusCode() + " " + truncate(res.body()));
    }

    /**
     * Migrates a pin safely. When oldCidShared is true, keeps oldCid pinned and only adds newCid.
     */
    public void pinUpdateSafe(String oldCid, String newCid, boolean oldCidShared) throws IOException {
        if (!isValidCid(newCid)) throw new IOException("Invalid target pin CID: " + newCid);
        if (oldCid != null && oldCid.equals(newCid)) {
            if (!isRecursivelyPinned(newCid)) pinAdd(newCid);
            return;
        }
        if (oldCidShared || oldCid == null || !isValidCid(oldCid)) {
            pinAdd(newCid);
            return;
        }
        if (isRecursivelyPinned(oldCid)) {
            postJson("/api/v0/pin/update?arg=" + enc(oldCid) + "&arg=" + enc(newCid) + "&unpin=true",
                    DEFAULT_RESOLVE_TIMEOUT);
        } else {
            pinAdd(newCid);
            try { pinRemove(oldCid); } catch (IOException ignored) {}
        }
    }

    public void pinUpdateSafe(String oldCid, String newCid) throws IOException {
        pinUpdateSafe(oldCid, newCid, false);
    }

    static URI resolveApiUri(URI baseEndpoint, String apiPathAndQuery) {
        String prefix = baseEndpoint.getRawPath();
        int end = prefix.length();
        while (end > 0 && prefix.charAt(end - 1) == '/') end--;
        String suffix = apiPathAndQuery.startsWith("/") ? apiPathAndQuery : "/" + apiPathAndQuery;
        return URI.create(baseEndpoint.getScheme() + "://" + baseEndpoint.getRawAuthority()
                + prefix.substring(0, end) + suffix);
    }

    private HttpRequest buildPost(String pathAndQuery, Duration timeout) {
        HttpRequest.Builder b = HttpRequest.newBuilder(resolveApiUri(endpoint, pathAndQuery))
                .timeout(timeout)
                .POST(HttpRequest.BodyPublishers.noBody());
        if (!bearerToken.isEmpty()) b.header("Authorization", "Bearer " + bearerToken);
        return b.build();
    }

    private static final class KuboHttpException extends IOException {
        KuboHttpException(String message) { super(message); }
    }

    private Map<String, Object> postJson(String pathAndQuery, Duration timeout) throws IOException {
        return postJson(pathAndQuery, timeout, null);
    }

    private record RawResponse(int statusCode, String body) {}

    private Map<String, Object> postJson(String pathAndQuery, Duration timeout, CancellationToken cancel)
            throws IOException {
        HttpRequest req = buildPost(pathAndQuery, timeout);
        RawResponse res;
        if (cancel == null) {
            res = sendRaw(req);
        } else {
            try {
                res = sendRawCancellable(req, cancel, timeout);
            } catch (IOException e) {
                // The JDK client may report a cancelled exchange as a wrapped CancellationException.
                if (!cancel.isCancelled() || e instanceof CancelledException) throw e;
                var cancelled = new CancelledException();
                cancelled.addSuppressed(e);
                throw cancelled;
            }
        }
        return responseJson(res, pathAndQuery);
    }

    private static Map<String, Object> responseJson(RawResponse res, String pathAndQuery) throws IOException {
        if (res.statusCode() != 200) {
            throw new KuboHttpException("Kubo HTTP " + res.statusCode() + " at " + pathAndQuery + ": " + truncate(res.body()));
        }
        try {
            return JsonCodec.parseObject(res.body());
        } catch (IllegalArgumentException e) {
            throw new IOException("Invalid JSON at " + pathAndQuery, e);
        }
    }

    private static boolean isTrailerProtocolError(Throwable t) {
        for (Throwable cur = t; cur != null; cur = cur.getCause()) {
            if (cur instanceof ProtocolException) {
                String msg = cur.getMessage();
                if (msg != null && (msg.contains("CR expected") || msg.toLowerCase(Locale.ROOT).contains("chunk"))) {
                    return true;
                }
            }
        }
        return false;
    }

    private static boolean isBulkKuboPath(String path) {
        return path != null && (path.endsWith("/api/v0/cat")
                || path.endsWith("/api/v0/pin/add")
                || path.endsWith("/api/v0/pin/ls"));
    }

    private void logKuboResponse(String event, long t0, String path, int status) {
        if (!DebugLog.isEnabled()) return;
        long ms = Math.max(0L, (System.nanoTime() - t0) / 1_000_000L);
        if (status == 200 && isBulkKuboPath(path) && ms < DebugLog.SLOW_THRESHOLD_MS) return;
        DebugLog.log(event, "host=" + hostPort + " path=" + path + " status=" + status + " elapsedMs=" + ms);
    }

    private RawResponse sendRaw(HttpRequest req) throws IOException {
        return sendRaw(req, MAX_CONTROL_RESPONSE_BYTES);
    }

    private RawResponse sendRaw(HttpRequest req, long maxBytes) throws IOException {
        long t0 = DebugLog.isEnabled() ? System.nanoTime() : 0L;
        String path = req.uri().getPath();
        try {
            HttpResponse<InputStream> res = http.send(req, HttpResponse.BodyHandlers.ofInputStream());
            String body = readBoundedResponse(res, path, maxBytes, null);
            logKuboResponse("kubo.http", t0, path, res.statusCode());
            return new RawResponse(res.statusCode(), body);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            DebugLog.logError("kubo.http host=" + hostPort + " path=" + path, t0, e);
            throw new IOException("Interrupted calling Kubo", e);
        } catch (IOException e) {
            DebugLog.logError("kubo.http host=" + hostPort + " path=" + path, t0, e);
            if (isTrailerProtocolError(e)) {
                throw new IOException("Kubo stream trailer error (X-Stream-Error): " + e.getMessage(), e);
            }
            throw e;
        }
    }

    private RawResponse sendRawCancellable(HttpRequest req, CancellationToken cancel, Duration timeout)
            throws IOException {
        return sendRawCancellable(req, cancel, timeout, MAX_CONTROL_RESPONSE_BYTES);
    }

    private RawResponse sendRawCancellable(HttpRequest req, CancellationToken cancel, Duration timeout, long maxBytes)
            throws IOException {
        if (cancel != null) cancel.throwIfCancelled();
        long t0 = DebugLog.isEnabled() ? System.nanoTime() : 0L;
        String path = req.uri().getPath();
        CompletableFuture<HttpResponse<InputStream>> fut = http.sendAsync(req, HttpResponse.BodyHandlers.ofInputStream());
        AutoCloseable reg = cancel == null ? () -> {} : cancel.onCancel(() -> fut.cancel(true));
        try {
            HttpResponse<InputStream> res = fut.get(timeout.toMillis() + 1000, TimeUnit.MILLISECONDS);
            String body = readBoundedResponse(res, path, maxBytes, cancel);
            logKuboResponse("kubo.http", t0, path, res.statusCode());
            return new RawResponse(res.statusCode(), body);
        } catch (CancellationException e) {
            DebugLog.logElapsed("kubo.http.cancelled", t0, "host=" + hostPort + " path=" + path);
            throw new CancelledException();
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            fut.cancel(true);
            DebugLog.logError("kubo.http host=" + hostPort + " path=" + path, t0, e);
            throw new IOException("Interrupted calling Kubo", e);
        } catch (TimeoutException e) {
            fut.cancel(true);
            DebugLog.logError("kubo.http host=" + hostPort + " path=" + path, t0, e);
            throw new IOException("Timed out calling Kubo");
        } catch (ExecutionException e) {
            DebugLog.logError("kubo.http host=" + hostPort + " path=" + path, t0, e.getCause());
            if (isTrailerProtocolError(e.getCause())) {
                throw new IOException("Kubo stream trailer error (X-Stream-Error): " + e.getCause().getMessage(), e.getCause());
            }
            if (e.getCause() instanceof IOException io) throw io;
            throw new IOException("Kubo request error: " + e.getCause(), e.getCause());
        } catch (IOException e) {
            DebugLog.logError("kubo.http host=" + hostPort + " path=" + path, t0, e);
            if (isTrailerProtocolError(e)) {
                throw new IOException("Kubo stream trailer error (X-Stream-Error): " + e.getMessage(), e);
            }
            throw e;
        } finally {
            try { reg.close(); } catch (Exception ignored) {}
        }
    }

    private String readBoundedResponse(HttpResponse<InputStream> res, String path, long maxBytes, CancellationToken cancel)
            throws IOException {
        long contentLengthHeader = res.headers().firstValueAsLong("Content-Length").orElse(-1L);
        try (InputStream in = res.body()) {
            if (contentLengthHeader > maxBytes) {
                throw new IOException("Kubo response at " + path + " exceeds limit of " + maxBytes
                        + " bytes (Content-Length=" + contentLengthHeader + ")");
            }
            int initialCap = contentLengthHeader >= 0
                    ? (int) Math.min(contentLengthHeader, Math.min(maxBytes, 1024 * 1024))
                    : 4096;
            ByteArrayOutputStream out = new ByteArrayOutputStream(initialCap);
            streamWithWatchdog(in, cancel, (buf, n) -> {
                if (out.size() + n > maxBytes) {
                    throw new IOException("Kubo response at " + path + " exceeds limit of " + maxBytes + " bytes");
                }
                out.write(buf, 0, n);
            });
            return out.toString(StandardCharsets.UTF_8);
        }
    }

    private HttpResponse<InputStream> sendStream(HttpRequest req, CancellationToken cancel) throws IOException {
        return sendStream(req, cancel, controlTimeout);
    }

    private HttpResponse<InputStream> sendStream(HttpRequest req, CancellationToken cancel, Duration headerTimeout) throws IOException {
        if (cancel != null) cancel.throwIfCancelled();
        long t0 = DebugLog.isEnabled() ? System.nanoTime() : 0L;
        String path = req.uri().getPath();
        CompletableFuture<HttpResponse<InputStream>> fut = http.sendAsync(req, HttpResponse.BodyHandlers.ofInputStream());
        AutoCloseable reg = cancel == null ? () -> {} : cancel.onCancel(() -> fut.cancel(true));
        try {
            HttpResponse<InputStream> res = fut.get(headerTimeout.toMillis() + 1000, TimeUnit.MILLISECONDS);
            logKuboResponse("kubo.stream", t0, path, res.statusCode());
            if (res.statusCode() != 200) {
                ByteArrayOutputStream errBuf = new ByteArrayOutputStream();
                try (InputStream body = res.body()) {
                    streamWithWatchdog(body, cancel, (buf, n) -> {
                        int allow = Math.min(n, 512 - errBuf.size());
                        if (allow > 0) errBuf.write(buf, 0, allow);
                    });
                } catch (IOException ignored) {}
                throw new IOException("Kubo HTTP " + res.statusCode() + ": " + truncate(errBuf.toString(StandardCharsets.UTF_8)));
            }
            return res;
        } catch (CancellationException e) {
            DebugLog.logElapsed("kubo.stream.cancelled", t0, "host=" + hostPort + " path=" + path);
            throw new CancelledException();
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            fut.cancel(true);
            DebugLog.logError("kubo.stream host=" + hostPort + " path=" + path, t0, e);
            throw new IOException("Interrupted", e);
        } catch (TimeoutException e) {
            fut.cancel(true);
            DebugLog.logError("kubo.stream host=" + hostPort + " path=" + path, t0, e);
            throw new IOException("Timed out waiting for Kubo response headers");
        } catch (ExecutionException e) {
            DebugLog.logError("kubo.stream host=" + hostPort + " path=" + path, t0, e.getCause());
            if (e.getCause() instanceof IOException io) throw io;
            throw new IOException("Kubo stream error: " + e.getCause(), e.getCause());
        } finally {
            try { reg.close(); } catch (Exception ignored) {}
        }
    }

    @FunctionalInterface
    private interface ChunkConsumer {
        void accept(byte[] buf, int len) throws IOException;
    }

    private void streamWithWatchdog(InputStream in, CancellationToken cancel, ChunkConsumer consumer) throws IOException {
        AtomicLong lastActivityNanos = new AtomicLong(System.nanoTime());
        AtomicBoolean timedOut = new AtomicBoolean(false);
        long idleNanos = streamIdleTimeout.toNanos();
        long checkMs = Math.max(50L, Math.min(500L, streamIdleTimeout.toMillis() / 4));
        ScheduledFuture<?> guard = SHARED_WATCHDOG.scheduleAtFixedRate(() -> {
            if (System.nanoTime() - lastActivityNanos.get() > idleNanos) {
                timedOut.set(true);
                try { in.close(); } catch (IOException ignored) {}
            }
        }, checkMs, checkMs, TimeUnit.MILLISECONDS);
        AutoCloseable cancelReg = cancel == null ? () -> {} : cancel.onCancel(() -> {
            try { in.close(); } catch (IOException ignored) {}
        });
        byte[] buf = READ_BUFFER_POOL.poll();
        if (buf == null) buf = new byte[READ_BUFFER_SIZE];
        try {
            int n;
            while ((n = in.read(buf)) >= 0) {
                if (cancel != null) cancel.throwIfCancelled();
                if (n > 0) {
                    lastActivityNanos.set(System.nanoTime());
                    consumer.accept(buf, n);
                }
            }
            if (timedOut.get()) {
                throw new IOException("Kubo stream stalled beyond " + streamIdleTimeout.toMillis() + " ms");
            }
            if (cancel != null) cancel.throwIfCancelled();
        } catch (IOException e) {
            if (timedOut.get()) {
                throw new IOException("Kubo stream stalled beyond " + streamIdleTimeout.toMillis() + " ms", e);
            }
            if (cancel != null && cancel.isCancelled()) throw new CancelledException();
            throw e;
        } finally {
            READ_BUFFER_POOL.offer(buf);
            guard.cancel(false);
            try { cancelReg.close(); } catch (Exception ignored) {}
        }
    }

    private static void checkStreamErrorHeaders(HttpResponse<?> res) throws IOException {
        Optional<String> streamErr = res.headers().firstValue("X-Stream-Error");
        if (streamErr.isPresent() && !streamErr.get().isBlank()) {
            throw new IOException("Kubo stream error: " + streamErr.get());
        }
    }

    private static String enc(String value) {
        return URLEncoder.encode(value, StandardCharsets.UTF_8);
    }

    private static String truncate(String s) {
        if (s == null) return "";
        String flat = s.replaceAll("\\s+", " ").trim();
        return flat.length() <= 200 ? flat : flat.substring(0, 200);
    }

    private static MessageDigest sha256Digest() {
        try {
            return MessageDigest.getInstance("SHA-256");
        } catch (NoSuchAlgorithmException e) {
            throw new AssertionError(e);
        }
    }

    @Override
    public void close() {
        // SHARED_HTTP and SHARED_WATCHDOG are process-wide daemons; closing a client must not shut them down.
    }

    public static final class CancelledException extends IOException {
        public CancelledException() { super("Cancelled"); }
    }
}
