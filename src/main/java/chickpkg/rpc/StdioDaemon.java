package chickpkg.rpc;

import chickpkg.ipfs.KuboClient;
import chickpkg.json.JsonCodec;
import chickpkg.pkg.ChartDownloadService;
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
    public static final long SHUTDOWN_BUDGET_MS = 5_000L;

    public static final int ERR_METHOD_NOT_FOUND = -32601;
    public static final int ERR_INVALID_PARAMS = -32602;
    public static final int ERR_NOT_FOUND = -32001;
    public static final int ERR_POLICY_REFUSED = -32002;
    public static final int ERR_NETWORK = -32003;
    public static final int ERR_PLACEMENT = -32004;
    public static final int ERR_CANCELLED = -32800;

    private final Path dataDir;
    private final Path gameBaseDir;
    private final BufferedReader in;
    private final OutputStream protocolOut;
    private final PrintStream logOut;
    private final PackageService service;
    private final ExecutorService downloadWorker;
    // Serializes the L0 transfer writers (download, pack.syncNow). Maintenance jobs (reconcile,
    // pin/unpin) hold L0 only briefly and run on their own worker so they never block a download.
    private final ExecutorService maintenanceWorker = Executors.newSingleThreadExecutor(task -> {
        Thread thread = new Thread(task, "chickpkg-maintenance-worker");
        thread.setDaemon(true);
        return thread;
    });
    private final ExecutorService controls = Executors.newFixedThreadPool(2, task -> {
        Thread thread = new Thread(task, "chickpkg-control");
        thread.setDaemon(true);
        return thread;
    });
    private final ScheduledExecutorService deadlines = Executors.newSingleThreadScheduledExecutor();
    private final Map<Object, KuboClient.CancellationToken> activeDownloads = new ConcurrentHashMap<>();
    private final Map<String, KuboClient.CancellationToken> jobs = new ConcurrentHashMap<>();
    private final AtomicBoolean shuttingDown = new AtomicBoolean(false);
    private final AtomicLong shutdownDeadlineNanos = new AtomicLong();
    // Control requests still owed a response, keyed by their identity-compared completion flag.
    private final Map<AtomicBoolean, Object> pendingControls = new ConcurrentHashMap<>();
    private volatile boolean libraryAddedSupported;

    public StdioDaemon(
            Path dataDir,
            Path gameBaseDir,
            InputStream stdin,
            OutputStream stdout,
            PrintStream stderr
    ) {
        this.dataDir = dataDir;
        this.gameBaseDir = gameBaseDir;
        this.in = new BufferedReader(new InputStreamReader(stdin, StandardCharsets.UTF_8));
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
            while (!shuttingDown.get() && (line = readBoundedLine(in, MAX_LINE_BYTES)) != null) {
                if (line.isBlank()) continue;
                handleLine(line);
            }
        } finally {
            controls.shutdown();
            try {
                // Shares the single shutdown budget already partly spent on the workers.
                controls.awaitTermination(remainingShutdownMs(Long.MAX_VALUE), TimeUnit.MILLISECONDS);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            } finally {
                controls.shutdownNow();
                deadlines.shutdownNow();
                // The budget ran out before the per-request deadline: still answer each request exactly once.
                for (var done : List.copyOf(pendingControls.keySet())) {
                    Object pendingId = pendingControls.get(done);
                    if (pendingId != null && finishControl(done))
                        sendError(pendingId, ERR_NETWORK, "Control request timed out", null);
                }
                cancelAllActive();
                cancelAllJobs();
                downloadWorker.shutdownNow();
                maintenanceWorker.shutdownNow();
            }
        }
    }

    /**
     * Reads one LF-terminated line (CR before LF stripped) of at most {@code maxChars} characters.
     * An oversized line is discarded through its terminating newline, logged, and reported as blank
     * so the caller skips it without a response. Returns null at end of stream.
     */
    private static String readBoundedLine(Reader reader, int maxChars) throws IOException {
        StringBuilder sb = new StringBuilder();
        boolean oversized = false;
        long discarded = 0;
        int c;
        while ((c = reader.read()) != -1) {
            if (c == '\n') break;
            if (oversized) {
                discarded++;
            } else if (sb.length() >= maxChars) {
                oversized = true;
                discarded = sb.length() + 1L;
                sb.setLength(0);
                sb.trimToSize();
            } else {
                sb.append((char) c);
            }
        }
        if (oversized) {
            DebugLog.log("rpc.line.oversized", "discardedChars=" + discarded + " limit=" + maxChars);
            return "";
        }
        if (c == -1 && sb.length() == 0) return null;
        int len = sb.length();
        if (len > 0 && sb.charAt(len - 1) == '\r') sb.setLength(len - 1);
        return sb.toString();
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
            case "ipfs.healthCheck", "pack.syncNow", "pack.reconcile", "pack.recover", "ipfs.pinControl" ->
                    handleControl(id, method, params == null ? Map.of() : params);
            case "chart.resolve" -> handleResolve(id, params);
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

    /**
     * pack.syncNow runs as a job on the download worker (it holds L0 across transfer/pin, like download);
     * reconcile and pin/unpin run on the maintenance worker; list and health stay bounded controls.
     */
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
            acceptJob(id, token, maintenanceWorker, () -> service.reconcile(subscription, verify, token).toMap());
        } else if ("pack.syncNow".equals(method)) {
            var token = new KuboClient.CancellationToken();
            DebugLog.log("rpc.sync.accept", "target=" + Objects.toString(subscription, "*"));
            acceptJob(id, token, downloadWorker, () -> {
                var results = service.syncSubscriptions(subscription, token, null);
                return Map.of("packages", results.size(), "warnings",
                        results.stream().flatMap(r -> r.warnings().stream()).limit(20).toList());
            });
        } else if ("pack.recover".equals(method)) {
            DebugLog.log("rpc.recover.start", "dataDir=" + dataDir);
            runControl(id, () -> {
                boolean recovered = service.recoverIfNeeded();
                boolean stillPending = ChickPkgConfig.hasPendingJournal(dataDir);
                Map<String, Object> out = new LinkedHashMap<>();
                out.put("ok", true);
                out.put("recovered", recovered);
                out.put("recoveryPending", stillPending);
                return out;
            }, () -> {
                if (libraryAddedSupported && !ChickPkgConfig.hasPendingJournal(dataDir)) {
                    drainAndEmitPendingCharts();
                }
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
            var token = new KuboClient.CancellationToken();
            DebugLog.log("rpc.unpin.accept", "target=" + subscription + " scope=" + scope);
            acceptJob(id, token, maintenanceWorker, () -> {
                var res = service.unpinTarget(subscription, scope);
                Map<String, Object> out = new LinkedHashMap<>();
                // Unknown targets and unavailable peers report UNKNOWN, never a fabricated UNPINNED.
                out.put("ok", !"UNKNOWN".equals(res.seedingState()));
                out.put("id", res.id());
                out.put("seedingState", res.seedingState());
                out.put("pinsRemoved", res.pinsRemoved());
                out.put("mfsRemoved", res.mfsRemoved());
                out.put("mfsDriftBlocked", res.mfsDriftBlocked());
                out.put("verified", res.verified());
                out.put("ownershipReleased", res.ownershipReleased());
                out.put("peerKnown", res.peerKnown());
                out.put("warning", res.warning());
                return out;
            });
        } else if ("pin".equals(action) && cid != null && KuboClient.isValidCid(cid)) {
            var token = new KuboClient.CancellationToken();
            acceptJob(id, token, maintenanceWorker, () -> {
                try (var client = service.openKubo()) {
                    client.pinAdd(cid, true, token);
                    return Map.of("ok", true, "cid", cid, "seedingState", "PINNED_FULL");
                }
            });
        } else if ("unpin".equals(action) && cid != null && KuboClient.isValidCid(cid)) {
            var token = new KuboClient.CancellationToken();
            DebugLog.log("rpc.unpin.accept", "cid=" + cid);
            acceptJob(id, token, maintenanceWorker, () -> {
                service.unpinRawCid(cid);
                token.throwIfCancelled();
                KuboClient.PinKind actual;
                try (var client = service.openKubo()) {
                    actual = client.pinType(cid);
                }
                String seeding = switch (actual) {
                    case ABSENT -> "UNPINNED";
                    case RECURSIVE -> "PINNED_FULL";
                    case DIRECT -> "PINNED_INSTALLED";
                    case INDIRECT, UNKNOWN -> "UNKNOWN";
                };
                Map<String, Object> out = new LinkedHashMap<>();
                out.put("ok", actual == KuboClient.PinKind.ABSENT);
                out.put("cid", cid);
                out.put("seedingState", seeding);
                out.put("verified", actual != KuboClient.PinKind.UNKNOWN);
                out.put("pinKind", actual.name());
                return out;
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

    /** Lock-free chart lookup on the control lane; never queued behind downloads. */
    private void handleResolve(Object id, Map<String, Object> params) {
        if (id == null) return;
        Map<String, Object> p = params == null ? Map.of() : params;
        Object sha = p.get("sha256");
        Object md5 = p.get("md5");
        Object parent = p.get("includeParent");
        String sha256;
        String md5Hex;
        try {
            if (sha != null && !(sha instanceof String) || md5 != null && !(md5 instanceof String))
                throw new IllegalArgumentException("sha256 and md5 must be strings");
            if (parent != null && !(parent instanceof Boolean))
                throw new IllegalArgumentException("includeParent must be a boolean");
            sha256 = ChartDownloadService.normalizeHash((String) sha, 64, "sha256");
            md5Hex = ChartDownloadService.normalizeHash((String) md5, 32, "md5");
            if (sha256 == null && md5Hex == null) throw new IllegalArgumentException("sha256 or md5 is required");
        } catch (IllegalArgumentException e) {
            sendError(id, ERR_INVALID_PARAMS, e.getMessage(), null);
            return;
        }
        boolean includeParent = Boolean.TRUE.equals(parent);
        runControl(id, () -> boundedResolution(id, ChartDownloadService.readOnly(dataDir, gameBaseDir)
                .resolveReadOnly(sha256, md5Hex, includeParent)));
    }

    /** Halves the candidate list (marking it truncated) until the response frame fits in 1 MiB. */
    private static Map<String, Object> boundedResolution(Object id, ChartDownloadService.Resolution resolution) {
        while (true) {
            Map<String, Object> result = resolution.toMap();
            Map<String, Object> msg = new LinkedHashMap<>();
            msg.put("jsonrpc", "2.0");
            msg.put("id", id);
            msg.put("result", result);
            int bytes = JsonCodec.stringify(msg).getBytes(StandardCharsets.UTF_8).length + 1;
            if (bytes <= MAX_LINE_BYTES || resolution.candidates().isEmpty()) return result;
            resolution = resolution.limit(resolution.candidates().size() / 2);
        }
    }

    /** Claims the single response slot of a control request. */
    private boolean finishControl(AtomicBoolean done) {
        if (!done.compareAndSet(false, true)) return false;
        pendingControls.remove(done);
        return true;
    }

    private void runControl(Object id, Callable<Object> op) {
        runControl(id, op, null);
    }

    private void runControl(Object id, Callable<Object> op, Runnable afterSend) {
        AtomicBoolean done = new AtomicBoolean();
        pendingControls.put(done, id);
        Future<?> task = controls.submit(() -> {
            try {
                Object result = op.call();
                if (finishControl(done)) {
                    if (!trySendResult(id, result)) {
                        sendError(id, ERR_PLACEMENT, "Control response too large", null);
                    } else if (afterSend != null) {
                        afterSend.run();
                    }
                }
            } catch (Exception e) {
                if (finishControl(done)) {
                    int code = e instanceof PackageService.PolicyRefusedException ? ERR_POLICY_REFUSED : ERR_NETWORK;
                    sendError(id, code, e.getMessage(), null);
                }
            }
        });
        deadlines.schedule(() -> {
            if (finishControl(done)) {
                task.cancel(false);
                sendError(id, ERR_NETWORK, "Control request timed out", null);
            }
        }, 9, TimeUnit.SECONDS);
    }

    private void acceptJob(Object id, KuboClient.CancellationToken token, ExecutorService worker, Callable<Object> work) {
        String jobId = UUID.randomUUID().toString();
        jobs.put(jobId, token);
        sendResult(id, Map.of("accepted", true, "jobId", jobId, "jobState", JobState.ACCEPTED.name()));
        worker.execute(() -> {
            DebugLog.setContext("job=" + jobId);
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
                DebugLog.clearContext();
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

    /**
     * Non-blocking and read-only apart from the pending-added drain: never runs journal recovery.
     * A notification (no id) applies capabilities but receives no response.
     */
    private void handleInitialize(Object id, Map<String, Object> params) {
        Long proto = JsonCodec.asLong(params, "protocolVersion");
        if (proto != null && proto.intValue() != 1) {
            if (id != null) sendError(id, ERR_INVALID_PARAMS, "Unsupported protocolVersion: " + proto, null);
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

        boolean recoveryPending = ChickPkgConfig.hasPendingJournal(dataDir);
        if (recoveryPending) {
            logOut.println("WARNING: pending transaction journal (tx.journal) detected; deferring library/added drain until recovery completes");
        }
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("maxConcurrent", 1);
        result.put("recoveryPending", recoveryPending);
        if (resolvedIpfsRoot != null) {
            result.put("ipfsRoot", resolvedIpfsRoot.toString());
            result.put("ipfsRootCovered", ipfsRootCovered);
        }
        DebugLog.log("rpc.initialize", "bmsRoots=" + (JsonCodec.asList(params, "bmsRoots") == null ? 0 : JsonCodec.asList(params, "bmsRoots").size())
                + " ipfsRoot=" + resolvedIpfsRoot + " covered=" + ipfsRootCovered + " libraryAdded=" + libraryAddedSupported
                + " recoveryPending=" + recoveryPending + " notification=" + (id == null));
        if (id != null) sendResult(id, result);

        // Flush any charts synced via launcher CLI since last session. Deferred while a journal is pending:
        // the queued paths may belong to a transaction that recovery is about to roll back.
        if (libraryAddedSupported && !recoveryPending) {
            drainAndEmitPendingCharts();
        }
    }

    private void drainAndEmitPendingCharts() {
        try {
            List<Path> pending = ChickPkgConfig.drainPendingAddedCharts(dataDir);
            if (!pending.isEmpty()) emitLibraryAdded(pending);
        } catch (IOException e) {
            logOut.println("WARNING: failed to drain pending library/added queue: " + e.getMessage());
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
            DebugLog.setContext("dl=" + id);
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
            } catch (ChartDownloadService.DataLockBusyException e) {
                DebugLog.logElapsed("rpc.download.err", t0, "id=" + id + " code=" + ERR_PLACEMENT + " msg=" + e.getMessage());
                sendError(id, ERR_PLACEMENT, e.getMessage(), fallbackUrl);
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
                DebugLog.clearContext();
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
        shuttingDown.set(true);
        remainingShutdownMs(0L); // starts the shared shutdown clock
        downloadWorker.shutdown();
        maintenanceWorker.shutdown();
        try {
            if (!awaitWorkers(remainingShutdownMs(250))) {
                cancelAllActive();
                if (!awaitWorkers(remainingShutdownMs(1750))) {
                    cancelAllJobs();
                    downloadWorker.shutdownNow();
                    maintenanceWorker.shutdownNow();
                    awaitWorkers(remainingShutdownMs(1500));
                }
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            cancelAllActive();
            cancelAllJobs();
            downloadWorker.shutdownNow();
            maintenanceWorker.shutdownNow();
        }
        if (id != null) {
            sendResult(id, Map.of());
        }
    }

    /**
     * Milliseconds left in the single {@link #SHUTDOWN_BUDGET_MS} budget shared by the workers and the
     * control pool, capped at {@code capMs}. The clock starts on the first call.
     */
    private long remainingShutdownMs(long capMs) {
        shutdownDeadlineNanos.compareAndSet(0L,
                System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(SHUTDOWN_BUDGET_MS));
        long left = TimeUnit.NANOSECONDS.toMillis(shutdownDeadlineNanos.get() - System.nanoTime());
        return Math.max(0L, Math.min(capMs, left));
    }

    /** Waits for both workers within one shared budget. */
    private boolean awaitWorkers(long budgetMs) throws InterruptedException {
        long deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(budgetMs);
        boolean downloads = downloadWorker.awaitTermination(budgetMs, TimeUnit.MILLISECONDS);
        long remaining = Math.max(0L, deadline - System.nanoTime());
        return maintenanceWorker.awaitTermination(remaining, TimeUnit.NANOSECONDS) && downloads;
    }

    private void cancelAllActive() {
        for (KuboClient.CancellationToken t : activeDownloads.values()) {
            t.cancel();
        }
    }

    private void cancelAllJobs() {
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
