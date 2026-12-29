package chickpkg.rpc;

import chickpkg.ipfs.KuboClient;
import chickpkg.json.JsonCodec;
import chickpkg.pkg.ChickPkgConfig;
import chickpkg.pkg.PackageService;
import chickpkg.util.DebugLog;

import java.io.*;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;

/**
 * Protocol v1 NDJSON JSON-RPC 2.0 persistent daemon (--stdio):
 * - Bounded responses (never silently drops oversized responses)
 * - Clean shutdown awaiting worker termination within 5s host budget
 * - Flushes pending launcher-synced charts via library/added when negotiated
 */
public final class StdioDaemon {
    public enum JobState { ACCEPTED, RUNNING, SUCCEEDED, FAILED, CANCELLED }
    public static final int MAX_LINE_BYTES = 1 << 20;      // 1 MiB
    public static final int MAX_LIBRARY_FILES = 10_000;
    public static final long PROGRESS_INTERVAL_MS = 100L;
    private static final long SHUTDOWN_BUDGET_MS = 4500L;
    private static final long SHUTDOWN_DRAIN_MS = 1000L;

    public static final int ERR_METHOD_NOT_FOUND = -32601;
    public static final int ERR_INVALID_PARAMS = -32602;
    public static final int ERR_NOT_FOUND = -32001;
    public static final int ERR_POLICY_REFUSED = -32002;
    public static final int ERR_NETWORK = -32003;
    public static final int ERR_PLACEMENT = -32004;
    public static final int ERR_CANCELLED = -32800;

    private final Path dataDir;
    private final Path gameBaseDir;
    private final BufferedInputStream in;
    private final OutputStream protocolOut;
    private final PrintStream logOut;
    private final PackageService service;
    private final ExecutorService downloadWorker;
    private final ExecutorService controls = Executors.newFixedThreadPool(2, task -> {
        Thread thread = new Thread(task, "chickpkg-control");
        thread.setDaemon(true);
        return thread;
    });
    private final ScheduledExecutorService deadlines = Executors.newSingleThreadScheduledExecutor();
    private final Map<Object, KuboClient.CancellationToken> activeDownloads = new ConcurrentHashMap<>();
    private final Map<String, KuboClient.CancellationToken> jobs = new ConcurrentHashMap<>();
    private final AtomicBoolean shuttingDown = new AtomicBoolean(false);
    private volatile boolean libraryAddedSupported;
    private boolean hasShutdownDeadline;
    private long shutdownDeadlineNanos;

    public StdioDaemon(
            Path dataDir,
            Path gameBaseDir,
            InputStream stdin,
            OutputStream stdout,
            PrintStream stderr
    ) {
        this.dataDir = dataDir;
        this.gameBaseDir = gameBaseDir;
        this.in = new BufferedInputStream(stdin);
        this.protocolOut = stdout;
        this.logOut = stderr;
        this.service = new PackageService(dataDir, gameBaseDir);
        this.downloadWorker = Executors.newSingleThreadExecutor(r -> {
            Thread t = new Thread(r, "chickpkg-download-worker");
            t.setDaemon(true);
            return t;
        });
    }

    public void run() throws IOException {
        try {
            String line;
            while (!shuttingDown.get() && (line = readBoundedLine()) != null) {
                if (line.isBlank()) continue;
                handleLine(line);
            }
        } finally {
            long deadlineNanos = ensureShutdownDeadline();
            shuttingDown.set(true);
            if (!downloadWorker.isShutdown()) {
                shutdownDownloadWorker(deadlineNanos);
            }
            controls.shutdown();
            try {
                long remainingMs = remainingMillis(deadlineNanos);
                if (remainingMs > 0L) {
                    controls.awaitTermination(remainingMs, TimeUnit.MILLISECONDS);
                }
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            } finally {
                controls.shutdownNow();
                deadlines.shutdownNow();
                cancelAllActive();
                downloadWorker.shutdownNow();
            }
        }
    }

    private String readBoundedLine() throws IOException {
        ByteArrayOutputStream buf = new ByteArrayOutputStream(256);
        while (!shuttingDown.get()) {
            buf.reset();
            boolean oversized = false;
            boolean sawAnyByte = false;
            boolean sawNewline = false;
            int b;
            while ((b = in.read()) != -1) {
                sawAnyByte = true;
                if (b == '\n') {
                    sawNewline = true;
                    break;
                }
                if (!oversized) {
                    int size = buf.size();
                    if (size < MAX_LINE_BYTES || (size == MAX_LINE_BYTES && b == '\r')) {
                        buf.write(b);
                    } else {
                        oversized = true;
                        buf.reset();
                    }
                }
            }
            if (!sawAnyByte) {
                return null;
            }
            if (!oversized) {
                byte[] raw = buf.toByteArray();
                int len = raw.length;
                if (sawNewline && len > 0 && raw[len - 1] == '\r') {
                    len--;
                }
                if (len > MAX_LINE_BYTES) {
                    oversized = true;
                } else {
                    return new String(raw, 0, len, StandardCharsets.UTF_8);
                }
            }
            logOut.println("ERROR: Ignored inbound JSON-RPC line exceeding " + MAX_LINE_BYTES + " bytes");
            if (!sawNewline) {
                return null;
            }
        }
        return null;
    }

    private void handleLine(String line) {
        Map<String, Object> msg;
        try {
            msg = JsonCodec.parseObject(line);
        } catch (IllegalArgumentException e) {
            logOut.println("Invalid JSON-RPC line: " + e.getMessage());
            return;
        }
        String method = JsonCodec.asString(msg, "method");
        Object id = msg.get("id");
        Map<String, Object> params = JsonCodec.asObject(msg, "params");

        if (method == null) return;

        switch (method) {
            case "initialize" -> handleInitialize(id, params);
            case "ipfs.healthCheck", "pack.syncNow", "pack.reconcile", "ipfs.pinControl" ->
                    handleControl(id, method, params == null ? Map.of() : params);
            case "download" -> handleDownload(id, params);
            case "$/cancelRequest" -> handleCancel(params);
            case "shutdown" -> handleShutdown(id);
            default -> {
                if (id != null) {
                    sendError(id, ERR_METHOD_NOT_FOUND, "Method not found: " + method, null);
                }
            }
        }
    }

    private void handleControl(Object id, String method, Map<String, Object> params) {
        if (id == null) return;
        String target = JsonCodec.asString(params, "id");
        if (target == null) target = JsonCodec.asString(params, "subscriptionId");
        final String subscription = target;
        String action = JsonCodec.asString(params, "action");
        String cid = JsonCodec.asString(params, "cid");
        if (("pack.syncNow".equals(method) || "pack.reconcile".equals(method))
                && (params.containsKey("id") || params.containsKey("subscriptionId"))
                && (subscription == null || subscription.isBlank())) {
            sendError(id, ERR_INVALID_PARAMS, "Invalid subscription id", null);
            return;
        }
        if ("pack.reconcile".equals(method)) {
            var token = new KuboClient.CancellationToken();
            boolean verify = Boolean.TRUE.equals(params.get("verifyHashes"));
            DebugLog.log("rpc.reconcile.accept", "target=" + Objects.toString(subscription, "*") + " verify=" + verify);
            acceptJob(id, token, () -> service.reconcile(subscription, verify, token).toMap());
        } else if ("pack.syncNow".equals(method)) {
            var token = new KuboClient.CancellationToken();
            DebugLog.log("rpc.sync.accept", "target=" + Objects.toString(subscription, "*"));
            acceptJob(id, token, () -> {
                var results = service.syncSubscriptions(subscription, token, null);
                return Map.of("packages", results.size(), "warnings",
                        results.stream().flatMap(r -> r.warnings().stream()).limit(20).toList());
            });
        } else if ("ipfs.healthCheck".equals(method)) {
            runControl(id, () -> {
                try (var client = service.openKubo()) { return client.healthCheck(); }
            });
        } else if ("list".equals(action)) {
            runControl(id, () -> {
                try (var client = service.openKubo()) {
                    var pins = client.pinList();
                    var keys = JsonCodec.asObject(pins, "Keys");
                    Map<String, String> states = new LinkedHashMap<>();
                    if (keys != null) keys.forEach((key, value) -> {
                        if (value instanceof Map<?, ?> info) {
                            if ("recursive".equals(info.get("Type"))) states.put(key, "PINNED_FULL");
                            if ("direct".equals(info.get("Type"))) states.put(key, "PINNED_INSTALLED");
                        }
                    });
                    pins.put("seedingStates", states);
                    if (cid != null) pins.put("seedingState", states.getOrDefault(cid, "UNPINNED"));
                    return pins;
                }
            });
        } else if ("unpin".equals(action) && subscription != null && !subscription.isBlank()) {
            PackageService.UnpinScope scope = parseUnpinScope(params);
            if (scope == null) {
                sendError(id, ERR_INVALID_PARAMS, "Invalid unpin scope: " + params.get("scope"), null);
                return;
            }
            runControl(id, () -> {
                var res = service.unpinTarget(subscription, scope);
                Map<String, Object> out = new LinkedHashMap<>();
                out.put("ok", true);
                out.put("id", res.id());
                out.put("seedingState", res.mfsDriftBlocked() ? "DRIFT_MFS" : "UNPINNED");
                out.put("pinsRemoved", res.pinsRemoved());
                out.put("mfsRemoved", res.mfsRemoved());
                out.put("mfsDriftBlocked", res.mfsDriftBlocked());
                out.put("warning", res.warning());
                return out;
            });
        } else if ("pin".equals(action) && cid != null && KuboClient.isValidCid(cid)) {
            var token = new KuboClient.CancellationToken();
            acceptJob(id, token, () -> {
                try (var client = service.openKubo()) {
                    client.pinAdd(cid, true, token);
                    return Map.of("ok", true, "cid", cid, "seedingState", "PINNED_FULL");
                }
            });
        } else if ("unpin".equals(action) && cid != null && KuboClient.isValidCid(cid)) {
            runControl(id, () -> {
                service.unpinRawCid(cid);
                return Map.of("ok", true, "cid", cid, "seedingState", "UNPINNED");
            });
        } else {
            sendError(id, ERR_INVALID_PARAMS, "Expected list, pin or unpin with a valid target", null);
        }
    }

    private static PackageService.UnpinScope parseUnpinScope(Map<String, Object> params) {
        if (params == null || !params.containsKey("scope") || params.get("scope") == null) {
            return PackageService.UnpinScope.BOTH;
        }
        if (!(params.get("scope") instanceof String raw) || raw.isBlank()) return null;
        return switch (raw.trim().toLowerCase(Locale.ROOT)) {
            case "both" -> PackageService.UnpinScope.BOTH;
            case "subscription_only", "subscription" -> PackageService.UnpinScope.SUBSCRIPTION_ONLY;
            case "published_only", "published" -> PackageService.UnpinScope.PUBLISHED_ONLY;
            default -> null;
        };
    }

    private void runControl(Object id, Callable<Object> op) {
        AtomicBoolean done = new AtomicBoolean();
        Future<?> task = controls.submit(() -> {
            try {
                Object result = op.call();
                if (done.compareAndSet(false, true) && !trySendResult(id, result))
                    sendError(id, ERR_PLACEMENT, "Control response too large", null);
            } catch (Exception e) {
                if (done.compareAndSet(false, true)) {
                    int code = e instanceof PackageService.PolicyRefusedException ? ERR_POLICY_REFUSED : ERR_NETWORK;
                    sendError(id, code, e.getMessage(), null);
                }
            }
        });
        deadlines.schedule(() -> {
            if (done.compareAndSet(false, true)) {
                task.cancel(false);
                sendError(id, ERR_NETWORK, "Control request timed out", null);
            }
        }, 9, TimeUnit.SECONDS);
    }

    private void acceptJob(Object id, KuboClient.CancellationToken token, Callable<Object> work) {
        String jobId = UUID.randomUUID().toString();
        jobs.put(jobId, token);
        sendResult(id, Map.of("accepted", true, "jobId", jobId, "jobState", JobState.ACCEPTED.name()));
        downloadWorker.execute(() -> {
            try {
                sendBoundedJobStatus(jobId, "running", JobState.RUNNING, null, null);
                token.throwIfCancelled();
                Object result = work.call();
                sendBoundedJobStatus(jobId, "completed", JobState.SUCCEEDED, result, null);
            } catch (Exception e) {
                boolean cancelled = e instanceof KuboClient.CancelledException || e instanceof CancellationException || e instanceof InterruptedException
                        || Thread.currentThread().isInterrupted();
                sendBoundedJobStatus(jobId, cancelled ? "cancelled" : "failed",
                        cancelled ? JobState.CANCELLED : JobState.FAILED, null, truncateMessage(e.getMessage()));
            } finally {
                jobs.remove(jobId);
            }
        });
    }

    private void sendBoundedJobStatus(String jobId, String status, JobState jobState, Object result, String error) {
        Map<String, Object> params = new LinkedHashMap<>();
        params.put("jobId", jobId);
        params.put("status", status);
        params.put("jobState", jobState.name());
        if (result != null) params.put("result", result);
        if (error != null) params.put("error", error);
        if (trySendNotification("chickpkg/jobStatus", params)) return;
        Map<String, Object> fallback = new LinkedHashMap<>();
        fallback.put("jobId", jobId);
        fallback.put("status", status);
        fallback.put("jobState", jobState.name());
        fallback.put("truncated", true);
        if (error != null) fallback.put("error", error);
        trySendNotification("chickpkg/jobStatus", fallback);
    }

    private void handleInitialize(Object id, Map<String, Object> params) {
        Long proto = JsonCodec.asLong(params, "protocolVersion");
        if (proto != null && proto.intValue() != 1) {
            sendError(id, ERR_INVALID_PARAMS, "Unsupported protocolVersion: " + proto, null);
            return;
        }
        Map<String, Object> caps = JsonCodec.asObject(params, "capabilities");
        libraryAddedSupported = Boolean.TRUE.equals(JsonCodec.asBoolean(caps, "libraryAdded"));

        Path resolvedIpfsRoot = null;
        boolean ipfsRootCovered = false;
        try {
            ChickPkgConfig cfg = ChickPkgConfig.load(dataDir);
            Path ipfsRoot = cfg.resolveIpfsRoot(gameBaseDir);
            resolvedIpfsRoot = ipfsRoot;
            List<Object> roots = JsonCodec.asList(params, "bmsRoots");
            if (roots != null) {
                for (Object r : roots) {
                    if (r instanceof String s && !s.isBlank()) {
                        try {
                            Path rootPath = Path.of(s).toAbsolutePath().normalize();
                            if (ipfsRoot.equals(rootPath) || ipfsRoot.startsWith(rootPath)) {
                                ipfsRootCovered = true;
                                break;
                            }
                        } catch (Exception ignored) {}
                    }
                }
            }
            if (!ipfsRootCovered) {
                logOut.println("WARNING: bmsRoots does not include chick-pkg placement root: " + ipfsRoot);
            }
        } catch (IOException e) {
            logOut.println("WARNING: failed to inspect config during initialize: " + e.getMessage());
        }

        Map<String, Object> result = new LinkedHashMap<>();
        result.put("maxConcurrent", 1);
        if (resolvedIpfsRoot != null) {
            result.put("ipfsRoot", resolvedIpfsRoot.toString());
            result.put("ipfsRootCovered", ipfsRootCovered);
        }
        DebugLog.log("rpc.initialize", "bmsRoots=" + (JsonCodec.asList(params, "bmsRoots") == null ? 0 : JsonCodec.asList(params, "bmsRoots").size())
                + " ipfsRoot=" + resolvedIpfsRoot + " covered=" + ipfsRootCovered + " libraryAdded=" + libraryAddedSupported);
        sendResult(id, result);

        // Flush any charts synced via launcher CLI since last session
        if (libraryAddedSupported) {
            try {
                List<Path> pending = ChickPkgConfig.drainPendingAddedCharts(dataDir);
                if (!pending.isEmpty()) emitLibraryAdded(pending);
            } catch (IOException e) {
                logOut.println("WARNING: failed to drain pending library/added queue: " + e.getMessage());
            }
        }
    }

    private void handleDownload(Object id, Map<String, Object> params) {
        if (id == null) return;
        String sha256 = JsonCodec.asString(params, "sha256");
        String md5 = JsonCodec.asString(params, "md5");
        if ((sha256 == null || sha256.isBlank()) && (md5 == null || md5.isBlank())) {
            sendError(id, ERR_INVALID_PARAMS, "sha256 or md5 is required", null);
            return;
        }
        Map<String, Object> hints = JsonCodec.asObject(params, "hints");
        String ipfsHint = JsonCodec.asString(hints, "ipfs");
        String appendIpfsHint = JsonCodec.asString(hints, "appendIpfs");
        String fallbackUrl = JsonCodec.asString(hints, "url");
        List<String> parentMd5 = new ArrayList<>();
        List<Object> rawParents = JsonCodec.asList(hints, "parentMd5");
        if (rawParents != null) {
            for (Object o : rawParents) {
                if (o instanceof String s && !s.isBlank()) parentMd5.add(s);
            }
        }

        KuboClient.CancellationToken token = new KuboClient.CancellationToken();
        activeDownloads.put(id, token);
        AtomicLong lastProgressMs = new AtomicLong(0);

        downloadWorker.execute(() -> {
            long t0 = DebugLog.isEnabled() ? System.nanoTime() : 0L;
            DebugLog.log("rpc.download.start", "id=" + id
                    + " hasSha256=" + (sha256 != null && !sha256.isBlank())
                    + " hasMd5=" + (md5 != null && !md5.isBlank())
                    + " hasIpfs=" + (ipfsHint != null && !ipfsHint.isBlank())
                    + " hasAppend=" + (appendIpfsHint != null && !appendIpfsHint.isBlank())
                    + " hasFallback=" + (fallbackUrl != null && !fallbackUrl.isBlank()));
            try {
                token.throwIfCancelled();
                KuboClient.ProgressCallback progress = bytes -> {
                    long now = System.currentTimeMillis();
                    long prev = lastProgressMs.get();
                    if (now - prev >= PROGRESS_INTERVAL_MS && lastProgressMs.compareAndSet(prev, now)) {
                        Map<String, Object> p = new LinkedHashMap<>();
                        p.put("id", id);
                        p.put("receivedBytes", bytes);
                        p.put("message", "Downloading from IPFS");
                        sendNotification("download/progress", p);
                    }
                };
                PackageService.DownloadOutcome outcome = service.downloadByRequest(
                        sha256, md5, ipfsHint, appendIpfsHint, parentMd5, token, progress);
                DebugLog.logElapsed("rpc.download.ok", t0, "id=" + id
                        + " matched=" + outcome.matchedCharts().size() + " total=" + outcome.allCharts().size());
                sendBoundedDownloadResult(id, outcome, fallbackUrl);
            } catch (KuboClient.CancelledException e) {
                DebugLog.logElapsed("rpc.download.err", t0, "id=" + id + " code=" + ERR_CANCELLED);
                sendError(id, ERR_CANCELLED, "Download cancelled", null);
            } catch (PackageService.NotFoundException e) {
                DebugLog.logElapsed("rpc.download.err", t0, "id=" + id + " code=" + ERR_NOT_FOUND + " msg=" + e.getMessage());
                sendError(id, ERR_NOT_FOUND, e.getMessage(), fallbackUrl);
            } catch (PackageService.PolicyRefusedException e) {
                DebugLog.logElapsed("rpc.download.err", t0, "id=" + id + " code=" + ERR_POLICY_REFUSED + " msg=" + e.getMessage());
                sendError(id, ERR_POLICY_REFUSED, e.getMessage(), fallbackUrl);
            } catch (IOException e) {
                boolean net = isNetworkLike(e);
                int code = net ? ERR_NETWORK : ERR_PLACEMENT;
                String msg = e.getMessage();
                if ((msg == null || msg.isBlank()) && net) {
                    msg = "Kubo unreachable (" + e.getClass().getSimpleName() + ")";
                }
                DebugLog.logElapsed("rpc.download.err", t0, "id=" + id + " code=" + code + " msg=" + msg);
                sendError(id, code, msg, fallbackUrl);
            } catch (RuntimeException e) {
                DebugLog.logError("rpc.download.err id=" + id, t0, e);
                sendError(id, ERR_PLACEMENT, "Internal error: " + e.getMessage(), fallbackUrl);
            } finally {
                activeDownloads.remove(id, token);
            }
        });
    }

    /**
     * Guarantees every download request receives a response <= 1 MiB:
     * places requested matchedCharts first so capping at MAX_LIBRARY_FILES never drops them.
     */
    private void sendBoundedDownloadResult(Object id, PackageService.DownloadOutcome outcome, String fallbackUrl) {
        LinkedHashSet<String> prioritized = new LinkedHashSet<>();
        outcome.matchedCharts().forEach(p -> prioritized.add(p.toString()));
        outcome.allCharts().forEach(p -> prioritized.add(p.toString()));
        List<String> all = prioritized.stream().limit(MAX_LIBRARY_FILES).toList();
        if (trySendResult(id, Map.of("files", all))) return;

        List<String> matchedOnly = outcome.matchedCharts().stream().map(Path::toString).limit(MAX_LIBRARY_FILES).toList();
        if (trySendResult(id, Map.of("files", matchedOnly))) return;

        sendError(id, ERR_PLACEMENT, "Download response exceeded 1 MiB protocol frame limit", fallbackUrl);
    }

    private void handleCancel(Map<String, Object> params) {
        Object targetId = params == null ? null : params.get("id");
        if (targetId == null) return;
        DebugLog.log("rpc.cancel", "id=" + targetId);
        KuboClient.CancellationToken token = activeDownloads.get(targetId);
        if (token == null && targetId instanceof String jobId) token = jobs.get(jobId);
        if (token != null) token.cancel();
    }

    private void handleShutdown(Object id) {
        DebugLog.log("rpc.shutdown", "activeDownloads=" + activeDownloads.size() + " jobs=" + jobs.size());
        long deadlineNanos = ensureShutdownDeadline();
        shuttingDown.set(true);
        shutdownDownloadWorker(deadlineNanos);
        if (id != null) {
            sendResult(id, Map.of());
        }
    }

    private long ensureShutdownDeadline() {
        if (!hasShutdownDeadline) {
            shutdownDeadlineNanos = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(SHUTDOWN_BUDGET_MS);
            hasShutdownDeadline = true;
        }
        return shutdownDeadlineNanos;
    }

    private static long remainingMillis(long deadlineNanos) {
        long remainingNanos = deadlineNanos - System.nanoTime();
        return remainingNanos <= 0L ? 0L : TimeUnit.NANOSECONDS.toMillis(remainingNanos);
    }

    private void shutdownDownloadWorker(long deadlineNanos) {
        downloadWorker.shutdown();
        try {
            long drainMs = Math.min(SHUTDOWN_DRAIN_MS, remainingMillis(deadlineNanos));
            if (drainMs == 0L || !downloadWorker.awaitTermination(drainMs, TimeUnit.MILLISECONDS)) {
                cancelAllActive();
                long cancelWaitMs = Math.min(1500L, remainingMillis(deadlineNanos));
                if (cancelWaitMs == 0L || !downloadWorker.awaitTermination(cancelWaitMs, TimeUnit.MILLISECONDS)) {
                    downloadWorker.shutdownNow();
                    long forceWaitMs = Math.min(500L, remainingMillis(deadlineNanos));
                    if (forceWaitMs > 0L) {
                        downloadWorker.awaitTermination(forceWaitMs, TimeUnit.MILLISECONDS);
                    }
                }
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            cancelAllActive();
            downloadWorker.shutdownNow();
        }
    }

    private void cancelAllActive() {
        for (KuboClient.CancellationToken t : activeDownloads.values()) {
            t.cancel();
        }
        for (KuboClient.CancellationToken t : jobs.values()) {
            t.cancel();
        }
    }

    public void emitLibraryAdded(List<Path> chartFiles) {
        if (!libraryAddedSupported || chartFiles == null || chartFiles.isEmpty()) return;
        for (String line : buildLibraryAddedLines(chartFiles)) {
            writeRawLine(line);
        }
    }

    public static List<String> buildLibraryAddedLines(List<Path> chartFiles) {
        return buildLibraryAddedLines(chartFiles, MAX_LIBRARY_FILES, MAX_LINE_BYTES);
    }

    public static List<String> buildLibraryAddedLines(List<Path> chartFiles, int maxFilesPerLine, int maxLineBytes) {
        List<String> lines = new ArrayList<>();
        List<String> batch = new ArrayList<>();
        for (Path p : chartFiles) {
            String abs = p.toAbsolutePath().normalize().toString();
            batch.add(abs);
            String candidate = formatLibraryAdded(batch);
            int byteLen = candidate.getBytes(StandardCharsets.UTF_8).length + 1;
            if (batch.size() > maxFilesPerLine || byteLen > maxLineBytes) {
                batch.remove(batch.size() - 1);
                if (!batch.isEmpty()) {
                    lines.add(formatLibraryAdded(batch));
                    batch.clear();
                }
                batch.add(abs);
                String single = formatLibraryAdded(batch);
                if (single.getBytes(StandardCharsets.UTF_8).length + 1 > maxLineBytes) {
                    batch.clear();
                }
            }
        }
        if (!batch.isEmpty()) {
            lines.add(formatLibraryAdded(batch));
        }
        return lines;
    }

    private static String formatLibraryAdded(List<String> paths) {
        Map<String, Object> params = new LinkedHashMap<>();
        params.put("files", paths);
        Map<String, Object> msg = new LinkedHashMap<>();
        msg.put("jsonrpc", "2.0");
        msg.put("method", "library/added");
        msg.put("params", params);
        return JsonCodec.stringify(msg);
    }

    private boolean trySendResult(Object id, Object result) {
        Map<String, Object> msg = new LinkedHashMap<>();
        msg.put("jsonrpc", "2.0");
        msg.put("id", id);
        msg.put("result", result);
        return writeRawLine(JsonCodec.stringify(msg));
    }

    private void sendResult(Object id, Object result) {
        trySendResult(id, result);
    }

    private void sendError(Object id, int code, String message, String fallbackUrl) {
        Map<String, Object> err = new LinkedHashMap<>();
        err.put("code", code);
        err.put("message", truncateMessage(message));
        if (fallbackUrl != null && (fallbackUrl.startsWith("http://") || fallbackUrl.startsWith("https://"))) {
            Map<String, Object> data = new LinkedHashMap<>();
            data.put("fallbackUrl", fallbackUrl);
            err.put("data", data);
        }
        Map<String, Object> msg = new LinkedHashMap<>();
        msg.put("jsonrpc", "2.0");
        msg.put("id", id);
        msg.put("error", err);
        if (!writeRawLine(JsonCodec.stringify(msg)) && err.remove("data") != null) {
            writeRawLine(JsonCodec.stringify(msg));
        }
    }

    private boolean trySendNotification(String method, Map<String, Object> params) {
        Map<String, Object> msg = new LinkedHashMap<>();
        msg.put("jsonrpc", "2.0");
        msg.put("method", method);
        msg.put("params", params);
        return writeRawLine(JsonCodec.stringify(msg));
    }

    private void sendNotification(String method, Map<String, Object> params) {
        trySendNotification(method, params);
    }

    private synchronized boolean writeRawLine(String jsonLine) {
        try {
            byte[] bytes = (jsonLine + "\n").getBytes(StandardCharsets.UTF_8);
            if (bytes.length > MAX_LINE_BYTES) {
                logOut.println("ERROR: Refused to emit JSON-RPC line exceeding 1 MiB (" + bytes.length + " bytes)");
                return false;
            }
            protocolOut.write(bytes);
            protocolOut.flush();
            return true;
        } catch (IOException e) {
            shuttingDown.set(true);
            return false;
        }
    }

    private static boolean isNetworkLike(IOException e) {
        for (Throwable t = e; t != null; t = t.getCause()) {
            if (t instanceof java.net.SocketException || t instanceof java.net.UnknownHostException
                    || t instanceof java.net.http.HttpTimeoutException || t instanceof java.net.ProtocolException
                    || t instanceof javax.net.ssl.SSLException) {
                return true;
            }
            String msg = t.getMessage() == null ? "" : t.getMessage().toLowerCase(Locale.ROOT);
            if (msg.contains("kubo") || msg.contains("connect") || msg.contains("timed out")
                    || msg.contains("http ") || msg.contains("stalled") || msg.contains("connection refused")) {
                return true;
            }
        }
        return false;
    }

    private static String truncateMessage(String s) {
        if (s == null) return "Error";
        String clean = s.replaceAll("\\p{Cntrl}", " ").trim();
        return clean.length() <= 200 ? clean : clean.substring(0, 200);
    }
}
