package chickpkg.pkg;

import chickpkg.ipfs.PathSafety;
import chickpkg.ipfs.KuboClient;
import chickpkg.toml.MiniToml;
import chickpkg.json.MiniJson;
import chickpkg.util.DebugLog;

import java.io.IOException;
import java.net.URI;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.channels.FileLock;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.util.*;

/**
 * Persistent configuration (~/.chick-pkg/config.toml), state (~/.chick-pkg/state.json),
 * pending-added outbox, and NTFS-resilient atomic file helpers.
 */
public final class ChickPkgConfig {
    public static final String DEFAULT_KUBO_ENDPOINT = "http://127.0.0.1:5001";
    public static final String DEFAULT_IPFS_ROOT = "ipfs";
    private static final long[] NTFS_BACKOFF_MS = { 50, 100, 200, 400, 800 };

    public record Subscription(String id, String name, String source, boolean enabled) {
        public Map<String, Object> toMap() {
            return new LinkedHashMap<>(Map.of("id", id, "name", name, "source", source, "enabled", enabled));
        }
    }

    public enum PackageLifecycle {
        UNINSTALLED, SYNCING, APPLYING, INSTALLED, UPDATE_AVAILABLE, CLEANUP_PENDING, RECOVERY_PENDING, DISABLED
    }
    public enum SeedingState { UNPINNED, PINNED_INSTALLED, PINNED_FULL }
    public enum FileState {
        MANAGED, MODIFIED_BY_USER, EXCLUDED_BY_POLICY, USER_DELETED, UNTRACKED;

        static FileState parse(String value) {
            return value == null || value.isBlank() || value.equals("INSTALLED") ? MANAGED : valueOf(value);
        }
    }
    public enum Seeding { none, installed_only, full_pack }
    public Seeding seeding = Seeding.none;
    public boolean gatewayFallback;
    public boolean debugLog;
    public String authTokenEnv = "";
    private final String discovered = KuboClient.discoverLoopbackEndpoints(
            System.getenv("IPFS_PATH"), System.getProperty("user.home")).get(0).toString();
    private boolean automatic = true;
    public String kuboEndpoint = discovered;
    public String kuboBearerToken = "";
    public String ipfsRoot = DEFAULT_IPFS_ROOT;
    public boolean includeBga = true;
    public boolean preserveOrig = true;
    public boolean localNodeOnly = true;
    public String trustlessGateway = "";
    public List<Subscription> subscriptions = new ArrayList<>();
    private final Map<String, Object> extraTables = new LinkedHashMap<>();
    private final Map<String, Object> extraKubo = new LinkedHashMap<>();
    private final Map<String, Object> extraPolicy = new LinkedHashMap<>();

    public static boolean isToolBundleDir(Path dir) {
        if (dir == null) return false;
        Path norm = dir.toAbsolutePath().normalize();
        return norm.getFileName() != null && "chick-pkg".equals(norm.getFileName().toString())
                && norm.getParent() != null && "tools".equals(norm.getParent().getFileName().toString())
                && norm.getParent().getParent() != null;
    }

    public static Path defaultDataDir() {
        return defaultDataDir(Path.of("").toAbsolutePath().normalize());
    }

    public static Path defaultDataDir(Path cwd) {
        String env = System.getenv("CHICK_PKG_HOME");
        if (env != null && !env.isBlank()) return Path.of(env).toAbsolutePath().normalize();
        String prop = System.getProperty("chickpkg.home");
        if (prop != null && !prop.isBlank()) return Path.of(prop).toAbsolutePath().normalize();
        if (isToolBundleDir(cwd)) {
            return cwd.toAbsolutePath().normalize().resolve("data");
        }
        return Path.of(System.getProperty("user.home"), ".chick-pkg").toAbsolutePath().normalize();
    }

    public static ChickPkgConfig load(Path dataDir) throws IOException {
        Path toml = dataDir.resolve("config.toml");
        if (Files.isRegularFile(toml, LinkOption.NOFOLLOW_LINKS)) {
            return fromMap(MiniToml.parse(Files.readString(toml)));
        }
        Path file = dataDir.resolve("config.json");
        if (!Files.isRegularFile(file, LinkOption.NOFOLLOW_LINKS)) {
            return new ChickPkgConfig();
        }
        String text = Files.readString(file, StandardCharsets.UTF_8);
        Map<String, Object> obj = MiniJson.parseObject(text);
        ChickPkgConfig cfg = new ChickPkgConfig();
        cfg.setEndpoint(MiniJson.asString(obj, "kuboEndpoint"));
        cfg.kuboBearerToken = nonNull(MiniJson.asString(obj, "kuboBearerToken"));
        cfg.ipfsRoot = nonBlank(MiniJson.asString(obj, "ipfsRoot"), DEFAULT_IPFS_ROOT);
        cfg.includeBga = boolOr(MiniJson.asBoolean(obj, "includeBga"), true);
        cfg.preserveOrig = boolOr(MiniJson.asBoolean(obj, "preserveOrig"), true);
        cfg.localNodeOnly = boolOr(MiniJson.asBoolean(obj, "localNodeOnly"), true);
        cfg.trustlessGateway = nonNull(MiniJson.asString(obj, "trustlessGateway"));
        List<Object> rawSubs = MiniJson.asList(obj, "subscriptions");
        if (rawSubs != null) {
            for (Object item : rawSubs) {
                if (!(item instanceof Map<?, ?> m)) continue;
                @SuppressWarnings("unchecked")
                Map<String, Object> sm = (Map<String, Object>) m;
                String id = MiniJson.asString(sm, "id");
                String name = MiniJson.asString(sm, "name");
                String address = MiniJson.asString(sm, "address");

                if (id != null && !id.isBlank() && address != null && !address.isBlank()) {
                    cfg.subscriptions.add(new Subscription(id.trim(), nonBlank(name, id.trim()), address.trim(), true));
                }
            }
        }
        return cfg;
    }

    private void setEndpoint(String value) {
        automatic = value == null || value.isBlank();
        kuboEndpoint = nonBlank(value, discovered);
    }

    private static <T> T field(Map<?, ?> map, String key, T fallback) throws IOException {
        if (!map.containsKey(key)) return fallback;
        Object value = map.get(key);
        if (!fallback.getClass().isInstance(value)) throw new IOException("Invalid " + key);
        @SuppressWarnings("unchecked") T result = (T) value;
        return result;
    }

    public static ChickPkgConfig fromMap(Map<String, Object> root) throws IOException {
        ChickPkgConfig cfg = new ChickPkgConfig();
        if (!(root.getOrDefault("kubo", Map.of()) instanceof Map<?, ?> k)
                || !(root.getOrDefault("policy", Map.of()) instanceof Map<?, ?> p)
                || !(root.getOrDefault("subscriptions", List.of()) instanceof List<?> subs))
            throw new IOException("Invalid configuration tables");
        cfg.setEndpoint(field(k, "rpc_url", ""));
        if (!cfg.automatic) {
            try {
                KuboClient.validateEndpoint(URI.create(cfg.kuboEndpoint));
            } catch (IllegalArgumentException e) {
                // URI parse errors may include credentials from the input.
                throw new IOException("Invalid kubo.rpc_url: expected HTTP or HTTPS with a host and no credentials");
            }
        }
        cfg.localNodeOnly = cfg.automatic;
        cfg.authTokenEnv = field(k, "auth_token_env", "").trim();
        if (!cfg.authTokenEnv.isEmpty()) {
            if (!cfg.authTokenEnv.matches("[A-Za-z_][A-Za-z0-9_]{0,127}")) {
                throw new IOException("Invalid auth_token_env: expected an environment variable name ([A-Za-z_][A-Za-z0-9_]*), not a raw token value");
            }
            cfg.kuboBearerToken = nonNull(System.getenv(cfg.authTokenEnv));
        }
        cfg.gatewayFallback = field(p, "gateway_fallback", false);
        cfg.debugLog = field(p, "debug_log", false);
        cfg.includeBga = field(p, "include_bga", true);
        cfg.preserveOrig = field(p, "preserve_orig", true);
        cfg.ipfsRoot = nonBlank(field(p, "ipfs_root", ""), DEFAULT_IPFS_ROOT);
        try {
            cfg.seeding = Seeding.valueOf(field(p, "seeding", "none"));
        } catch (IllegalArgumentException e) {
            throw new IOException("Invalid seeding policy", e);
        }
        Set<String> ids = new HashSet<>();
        Set<String> names = new HashSet<>();
        for (Object item : subs) {
            if (!(item instanceof Map<?, ?> sub)) throw new IOException("Invalid subscription");
            String id = field(sub, "id", "").trim();
            String name = PathSafety.validatePackageName(nonBlank(field(sub, "name", ""), id));
            String source = field(sub, "source", "").trim();
            if (id.isBlank() || source.isBlank() || !ids.add(id) || !names.add(name.toLowerCase(Locale.ROOT)))
                throw new IOException("Missing or duplicate subscription: " + id);
            cfg.subscriptions.add(new Subscription(id, name, source, field(sub, "enabled", true)));
        }
        for (var e : root.entrySet()) {
            if (!Set.of("kubo", "policy", "subscriptions").contains(e.getKey())) {
                cfg.extraTables.put(e.getKey(), e.getValue());
            }
        }
        for (var e : k.entrySet()) {
            if (e.getKey() instanceof String key && !Set.of("rpc_url", "auth_token_env").contains(key)) {
                cfg.extraKubo.put(key, e.getValue());
            }
        }
        for (var e : p.entrySet()) {
            if (e.getKey() instanceof String key && !Set.of("gateway_fallback", "debug_log", "seeding", "include_bga",
                    "preserve_orig", "ipfs_root").contains(key)) {
                cfg.extraPolicy.put(key, e.getValue());
            }
        }
        return cfg;
    }

    public Map<String, Object> toMap(State state) {
        Map<String, Object> root = new LinkedHashMap<>();
        Map<String, Object> kuboMap = new LinkedHashMap<>();
        kuboMap.put("rpc_url", automatic && discovered.equals(kuboEndpoint) ? "" : kuboEndpoint);
        kuboMap.put("auth_token_env", authTokenEnv);
        extraKubo.forEach(kuboMap::putIfAbsent);
        root.put("kubo", kuboMap);
        Map<String, Object> policyMap = new LinkedHashMap<>();
        policyMap.put("gateway_fallback", gatewayFallback);
        policyMap.put("debug_log", debugLog);
        policyMap.put("seeding", seeding.name());
        policyMap.put("include_bga", includeBga);
        policyMap.put("preserve_orig", preserveOrig);
        policyMap.put("ipfs_root", ipfsRoot);
        extraPolicy.forEach(policyMap::putIfAbsent);
        root.put("policy", policyMap);
        List<Map<String, Object>> subs = new ArrayList<>();
        for (Subscription sub : subscriptions) {
            var item = sub.toMap();
            if (state != null) {
                var rec = state.packages.get(sub.id());
                item.put("lifecycle", lifecycleOf(sub, rec).name());
                item.put("seeding_state", rec == null ? "UNPINNED" : rec.seedingState().name());
                item.put("last_cid", rec == null ? "" : nonNull(rec.lastCid));
                item.put("pinned_cid", rec == null ? "" : nonNull(rec.pinnedCid));
            }
            subs.add(item);
        }
        root.put("subscriptions", subs);
        extraTables.forEach(root::putIfAbsent);
        return root;
    }

    public static PackageLifecycle lifecycleOf(Subscription sub, State.PackageRecord rec) {
        if (rec != null && (rec.lifecycle == PackageLifecycle.RECOVERY_PENDING
                || rec.lifecycle == PackageLifecycle.CLEANUP_PENDING)) return rec.lifecycle;
        if (!sub.enabled()) return PackageLifecycle.DISABLED;
        if (rec == null) return PackageLifecycle.UNINSTALLED;
        if (!nonNull(rec.lastCid).isBlank() && (rec.lifecycle == PackageLifecycle.INSTALLED
                || rec.lifecycle == PackageLifecycle.UPDATE_AVAILABLE || rec.lifecycle == PackageLifecycle.DISABLED)) {
            try {
                var target = KuboClient.parseAddress(sub.source());
                if ("cid".equals(target.kind()) && !target.target().equals(rec.lastCid))
                    return PackageLifecycle.UPDATE_AVAILABLE;
            } catch (IOException ignored) {
                // Sync reports invalid addresses. Status still describes the installed copy.
            }
            return PackageLifecycle.INSTALLED;
        }
        if (rec.lifecycle == PackageLifecycle.DISABLED)
            return PackageLifecycle.UNINSTALLED;
        return rec.lifecycle;
    }

    public void updateSubscriptions(State state, Path dataDir) throws IOException {
        boolean changed = false;
        for (var sub : subscriptions) {
            var rec = state.packages.get(sub.id());
            if (rec == null && sub.enabled()) continue;
            if (rec == null) {
                rec = new State.PackageRecord();
                rec.id = sub.id();
                rec.name = sub.name();
                rec.address = sub.source();
                state.packages.put(rec.id, rec);
            }
            var next = lifecycleOf(sub, rec);
            changed |= next != rec.lifecycle;
            rec.lifecycle = next;
        }
        if (changed) state.save(dataDir);
    }

    public void save(Path dataDir) throws IOException {
        try (var lock = acquireDataLock(dataDir)) {
            saveLocked(dataDir);
        } catch (Exception e) {
            throw new IOException(e.getMessage(), e);
        }
    }

    @FunctionalInterface
    public interface Edit { void apply(ChickPkgConfig cfg) throws IOException; }

    /** Loads, edits, validates and saves the configuration under the data lock. */
    public static ChickPkgConfig update(Path dataDir, Edit edit) throws IOException {
        try (var lock = acquireDataLock(dataDir)) {
            var cfg = load(dataDir);
            edit.apply(cfg);
            fromMap(cfg.toMap(null));
            cfg.saveLocked(dataDir);
            return cfg;
        }
    }

    // Caller holds the data lock throughout the read-modify-write operation.
    void saveLocked(Path dataDir) throws IOException {
        writeAtomicDurable(dataDir.resolve("config.toml"), MiniToml.stringify(toMap(null)));
        updateSubscriptions(State.load(dataDir), dataDir);
    }

    public Path resolveIpfsRoot(Path gameBaseDir) {
        Path configured = Path.of(nonBlank(ipfsRoot, DEFAULT_IPFS_ROOT));
        if (configured.isAbsolute()) return configured.normalize();
        return gameBaseDir.toAbsolutePath().normalize().resolve(configured).normalize();
    }

    public static void writeAtomicDurable(Path target, String content) throws IOException {
        Files.createDirectories(target.getParent());
        Path tmp = target.resolveSibling(target.getFileName() + ".tmp." + UUID.randomUUID());
        byte[] bytes = content.getBytes(StandardCharsets.UTF_8);
        try {
            try (FileChannel ch = FileChannel.open(tmp,
                    StandardOpenOption.CREATE_NEW, StandardOpenOption.WRITE)) {
                ByteBuffer bb = ByteBuffer.wrap(bytes);
                while (bb.hasRemaining()) ch.write(bb);
                ch.force(true);
            }
            moveWithBackoff(tmp, target);
        } finally {
            deleteWithBackoff(tmp);
        }
    }

    public static void moveWithBackoff(Path src, Path dst) throws IOException {
        retryNtfs(() -> {
            try {
                Files.move(src, dst, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
            } catch (AtomicMoveNotSupportedException ex) {
                Files.move(src, dst, StandardCopyOption.REPLACE_EXISTING);
            }
        });
    }

    public static void copyWithBackoff(Path src, Path dst) throws IOException {
        retryNtfs(() -> Files.copy(src, dst, StandardCopyOption.REPLACE_EXISTING));
    }

    public static boolean deleteWithBackoff(Path target) throws IOException {
        boolean[] deleted = {false};
        retryNtfs(() -> deleted[0] = Files.deleteIfExists(target));
        return deleted[0];
    }

    @FunctionalInterface
    private interface IoOp { void run() throws IOException; }

    private static void retryNtfs(IoOp op) throws IOException {
        IOException last = null;
        for (int attempt = 0; attempt <= NTFS_BACKOFF_MS.length; attempt++) {
            try {
                op.run();
                return;
            } catch (FileSystemException e) {
                last = e;
                if (attempt == NTFS_BACKOFF_MS.length) break;
                try {
                    Thread.sleep(NTFS_BACKOFF_MS[attempt]);
                } catch (InterruptedException ie) {
                    Thread.currentThread().interrupt();
                    throw new IOException("Interrupted during NTFS backoff retry", ie);
                }
            }
        }
        throw last;
    }

    public static java.io.Closeable acquireDataLock(Path dataDir) throws IOException {
        Files.createDirectories(dataDir);
        Path lockFile = dataDir.resolve("chick-pkg.lock");
        FileChannel ch = FileChannel.open(lockFile, StandardOpenOption.CREATE, StandardOpenOption.WRITE);
        FileLock lock;
        try {
            lock = ch.tryLock();
        } catch (java.nio.channels.OverlappingFileLockException ex) {
            ch.close();
            DebugLog.log("lock.contention", "kind=in_jvm file=" + lockFile.getFileName());
            throw new IOException("Another chick-pkg operation is already in progress in this JVM", ex);
        } catch (IOException | RuntimeException ex) {
            ch.close();
            throw ex;
        }
        if (lock == null) {
            ch.close();
            DebugLog.log("lock.contention", "kind=cross_proc file=" + lockFile.getFileName());
            throw new IOException("Another chick-pkg operation is already in progress (" + lockFile + ")");
        }
        return () -> {
            try { lock.release(); } finally { ch.close(); }
        };
    }

    /** Appends synced chart paths for subsequent --stdio library/added delivery. */
    public static void appendPendingAddedCharts(Path dataDir, List<Path> charts) throws IOException {
        try (java.io.Closeable lock = acquireDataLock(dataDir)) {
            appendPendingAddedChartsLocked(dataDir, charts);
        }
    }

    /** Caller holds the data lock for the entire append. */
    static void appendPendingAddedChartsLocked(Path dataDir, List<Path> charts) throws IOException {
        if (charts == null || charts.isEmpty()) return;
        Files.createDirectories(dataDir);
        Path outbox = dataDir.resolve("pending-added.jsonl");
        StringBuilder sb = new StringBuilder();
        for (Path p : charts) {
            sb.append(p.toAbsolutePath().normalize()).append('\n');
        }
        Files.writeString(outbox, sb.toString(), StandardCharsets.UTF_8,
                StandardOpenOption.CREATE, StandardOpenOption.APPEND);
    }

    public static List<Path> drainPendingAddedCharts(Path dataDir) throws IOException {
        try (var ignored = acquireDataLock(dataDir)) {
            Path outbox = dataDir.resolve("pending-added.jsonl");
            if (!Files.isRegularFile(outbox, LinkOption.NOFOLLOW_LINKS)) return List.of();
            List<String> lines = Files.readAllLines(outbox, StandardCharsets.UTF_8);
            List<Path> out = new ArrayList<>();
            for (String l : lines) {
                if (!l.isBlank()) out.add(Path.of(l.trim()));
            }
            deleteWithBackoff(outbox);
            return out;
        }
    }

    private static String nonNull(String s) { return s == null ? "" : s.trim(); }
    private static String nonBlank(String s, String fallback) { return s == null || s.isBlank() ? fallback : s.trim(); }
    private static boolean boolOr(Boolean b, boolean fallback) { return b == null ? fallback : b; }

    public static final class State {
        public record ManagedFile(String sha256, long fileSize, ChickPkgManifest.Category category, boolean preserve, FileState state) {
            public ManagedFile(String sha256, long fileSize, ChickPkgManifest.Category category, boolean preserve) {
                this(sha256, fileSize, category, preserve, FileState.MANAGED);
            }
            public Map<String, Object> toMap() {
                Map<String, Object> m = new LinkedHashMap<>();
                m.put("sha256", sha256);
                m.put("fileSize", fileSize);
                m.put("category", category.wireValue());
                m.put("preserve", preserve);
                m.put("state", state.name());
                return m;
            }
        }

        public static final class PackageRecord {
            public String id;
            public String origin = "SUBSCRIPTION";
            public String name;
            public String installRoot = "";
            public String address;
            public String lastCid;
            public String trustedIpnsId = "";
            public long signedAtEpochMs;
            public String authenticatedPackageId = "";
            public String keyScope = "";
            public PackageLifecycle lifecycle = PackageLifecycle.UNINSTALLED;

            public SeedingState seedingState() {
                if (!directPins.isEmpty()) return SeedingState.PINNED_INSTALLED;
                return nonNull(pinnedCid).isBlank() ? SeedingState.UNPINNED : SeedingState.PINNED_FULL;
            }
            public String pinnedCid;
            public List<String> directPins = new ArrayList<>();
            public boolean includeBga = true;
            public boolean tracksExclusions;
            public long lastSyncEpochMs;
            public Map<String, ManagedFile> files = new LinkedHashMap<>();
            public Map<String, String> chartHashIndex = new LinkedHashMap<>();

            public Map<String, Object> toMap() {
                Map<String, Object> m = new LinkedHashMap<>();
                m.put("id", id);
                m.put("origin", origin);
                m.put("name", name);
                if (installRoot != null && !installRoot.isBlank()) m.put("installRoot", installRoot);
                m.put("address", address == null ? "" : address);
                m.put("lifecycle", lifecycle.name());
                m.put("trustedIpnsId", trustedIpnsId);
                m.put("signedAtEpochMs", signedAtEpochMs);
                m.put("authenticatedPackageId", authenticatedPackageId);
                m.put("keyScope", keyScope);
                m.put("lastCid", lastCid == null ? "" : lastCid);
                m.put("directPins", List.copyOf(directPins));
                m.put("pinnedCid", pinnedCid == null ? "" : pinnedCid);
                m.put("includeBga", includeBga);
                m.put("tracksExclusions", tracksExclusions);
                m.put("lastSyncEpochMs", lastSyncEpochMs);
                Map<String, Object> fm = new LinkedHashMap<>();
                for (var e : files.entrySet()) fm.put(e.getKey(), e.getValue().toMap());
                m.put("files", fm);
                m.put("chartHashIndex", new LinkedHashMap<>(chartHashIndex));
                return m;
            }

            public static PackageRecord fromMap(String key, Map<String, Object> pm) throws IOException {
                PackageRecord r = new PackageRecord();
                r.id = nonBlank(MiniJson.asString(pm, "id"), key);
                r.origin = nonBlank(MiniJson.asString(pm, "origin"), r.id.startsWith("cid-") ? "ON_DEMAND" : "SUBSCRIPTION");
                r.name = nonBlank(MiniJson.asString(pm, "name"), r.id);
                r.installRoot = nonNull(MiniJson.asString(pm, "installRoot"));
                r.address = nonNull(MiniJson.asString(pm, "address"));
                r.lastCid = nonNull(MiniJson.asString(pm, "lastCid"));
                r.trustedIpnsId = nonNull(MiniJson.asString(pm, "trustedIpnsId"));
                Long signedAt = MiniJson.asLong(pm, "signedAtEpochMs");
                r.signedAtEpochMs = signedAt == null ? 0L : signedAt;
                r.authenticatedPackageId = nonNull(MiniJson.asString(pm, "authenticatedPackageId"));
                r.keyScope = nonNull(MiniJson.asString(pm, "keyScope"));
                r.lifecycle = PackageLifecycle.valueOf(nonBlank(MiniJson.asString(pm, "lifecycle"),
                        r.lastCid.isBlank() ? "UNINSTALLED" : "INSTALLED"));
                r.directPins = readPins(pm);
                r.pinnedCid = nonNull(MiniJson.asString(pm, "pinnedCid"));
                r.tracksExclusions = Boolean.TRUE.equals(pm.get("tracksExclusions"));
                r.includeBga = boolOr(MiniJson.asBoolean(pm, "includeBga"), true);
                Long ts = MiniJson.asLong(pm, "lastSyncEpochMs");
                r.lastSyncEpochMs = ts == null ? 0L : ts;
                Map<String, Object> fm = MiniJson.asObject(pm, "files");
                if (fm != null) {
                    for (var fe : fm.entrySet()) {
                        if (!(fe.getValue() instanceof Map<?, ?> fObj)) continue;
                        @SuppressWarnings("unchecked")
                        Map<String, Object> fMap = (Map<String, Object>) fObj;
                        String rel = PathSafety.normalizeRelativePath(fe.getKey());
                        String sha = nonNull(MiniJson.asString(fMap, "sha256"));
                        Long sz = MiniJson.asLong(fMap, "fileSize");
                        ChickPkgManifest.Category cat = ChickPkgManifest.Category.parse(MiniJson.asString(fMap, "category"));
                        boolean pres = Boolean.TRUE.equals(MiniJson.asBoolean(fMap, "preserve"));
                        r.files.put(rel, new ManagedFile(sha, sz == null ? -1L : sz, cat, pres,
                                FileState.parse(MiniJson.asString(fMap, "state"))));
                    }
                }
                Map<String, Object> idx = MiniJson.asObject(pm, "chartHashIndex");
                if (idx != null) {
                    for (var ie : idx.entrySet()) {
                        if (ie.getValue() instanceof String s) r.chartHashIndex.put(ie.getKey(), s);
                    }
                }
                return r;
            }
        }

        public static final int STATE_SCHEMA_VERSION = 2;

        private static long number(Map<String, Object> m, String key) {
            Long value = MiniJson.asLong(m, key);
            return value == null ? 0L : value;
        }

        private static List<String> readPins(Map<String, Object> m) {
            List<String> result = new ArrayList<>();
            if (m.get("directPins") instanceof List<?> pins) {
                for (Object pin : pins) if (pin instanceof String cid) result.add(cid);
            }
            return result;
        }

        private static <T> Map<String, Object> encode(Map<String, T> records,
                java.util.function.Function<T, Map<String, Object>> writer) {
            Map<String, Object> result = new LinkedHashMap<>();
            records.forEach((key, record) -> result.put(key, writer.apply(record)));
            return result;
        }

        private static <T> void decode(Map<String, Object> root, String field, Map<String, T> target,
                java.util.function.BiFunction<String, Map<String, Object>, T> reader) throws IOException {
            if (!root.containsKey(field) || root.get(field) == null) return;
            var records = MiniJson.asObject(root, field);
            if (records == null) throw new IOException("Corrupt state.json: expected object for " + field);
            for (String key : records.keySet()) {
                var record = MiniJson.asObject(records, key);
                if (record == null) throw new IOException("Corrupt state.json: expected object at " + field + "." + key);
                try {
                    target.put(key, reader.apply(key, record));
                } catch (IllegalArgumentException e) {
                    throw new IOException("Corrupt state.json entry " + field + "." + key + ": " + e.getMessage(), e);
                }
            }
        }

        public static final class PublishedRecord {
            public String id = "";
            public String name = "";
            public String version = "";
            public String localDir = "";
            public String cid = "";
            public String ipnsId = "";
            public boolean ipnsPublished;
            public String keyName = "";
            public long publishedAtEpochMs;

            public Map<String, Object> toMap() {
                Map<String, Object> m = new LinkedHashMap<>();
                m.put("id", id);
                m.put("name", name);
                m.put("version", version);
                m.put("localDir", localDir);
                m.put("cid", cid);
                m.put("ipnsId", ipnsId);
                m.put("ipnsPublished", ipnsPublished);
                m.put("keyName", keyName);
                m.put("publishedAtEpochMs", publishedAtEpochMs);
                return m;
            }

            public static PublishedRecord fromMap(String key, Map<String, Object> m) {
                var r = new PublishedRecord();
                r.id = nonBlank(MiniJson.asString(m, "id"), key);
                r.name = nonNull(MiniJson.asString(m, "name"));
                r.version = nonNull(MiniJson.asString(m, "version"));
                r.localDir = nonNull(MiniJson.asString(m, "localDir"));
                r.cid = nonNull(MiniJson.asString(m, "cid"));
                r.ipnsId = nonNull(MiniJson.asString(m, "ipnsId"));
                r.ipnsPublished = Boolean.TRUE.equals(m.get("ipnsPublished"));
                r.keyName = nonNull(MiniJson.asString(m, "keyName"));
                r.publishedAtEpochMs = number(m, "publishedAtEpochMs");
                return r;
            }
        }

        public static final class PeerPinRecord {
            public String pinnedCid = "";
            public List<String> directPins = new ArrayList<>();
            public Map<String, String> resolvedPins = new LinkedHashMap<>();
            public String mfsPath = "";
            public String mfsCid = "";

            public boolean isEmpty() {
                return pinnedCid.isBlank() && directPins.isEmpty() && resolvedPins.isEmpty()
                        && mfsPath.isBlank() && mfsCid.isBlank();
            }

            public Map<String, Object> toMap() {
                Map<String, Object> m = new LinkedHashMap<>();
                m.put("pinnedCid", pinnedCid);
                m.put("directPins", List.copyOf(directPins));
                if (!resolvedPins.isEmpty()) m.put("resolvedPins", new LinkedHashMap<>(resolvedPins));
                m.put("mfsPath", mfsPath);
                m.put("mfsCid", mfsCid);
                return m;
            }

            public static PeerPinRecord fromMap(Map<String, Object> m) {
                var r = new PeerPinRecord();
                r.pinnedCid = nonNull(MiniJson.asString(m, "pinnedCid"));
                r.directPins = readPins(m);
                Map<String, Object> rp = MiniJson.asObject(m, "resolvedPins");
                if (rp != null) {
                    for (var e : rp.entrySet()) {
                        if (e.getValue() instanceof String s && !s.isBlank()) r.resolvedPins.put(e.getKey(), s);
                    }
                }
                r.mfsPath = nonNull(MiniJson.asString(m, "mfsPath"));
                r.mfsCid = nonNull(MiniJson.asString(m, "mfsCid"));
                return r;
            }
        }

        public static final class PeerKuboState {
            public final Map<String, PeerPinRecord> packages = new LinkedHashMap<>();
            public final Map<String, PeerPinRecord> published = new LinkedHashMap<>();

            public Map<String, Object> toMap() {
                Map<String, Object> m = new LinkedHashMap<>();
                m.put("packages", encode(packages, PeerPinRecord::toMap));
                m.put("published", encode(published, PeerPinRecord::toMap));
                return m;
            }

            public static PeerKuboState fromMap(Map<String, Object> m) throws IOException {
                var peer = new PeerKuboState();
                decode(m, "packages", peer.packages, (key, item) -> PeerPinRecord.fromMap(item));
                decode(m, "published", peer.published, (key, item) -> PeerPinRecord.fromMap(item));
                return peer;
            }
        }

        public static final class LegacyPinRecord {
            public String pinnedCid = "";
            public List<String> directPins = new ArrayList<>();

            public LegacyPinRecord() {}

            public LegacyPinRecord(String pinnedCid, List<String> directPins) {
                this.pinnedCid = nonNull(pinnedCid);
                this.directPins = new ArrayList<>(directPins);
            }

            public Map<String, Object> toMap() {
                Map<String, Object> m = new LinkedHashMap<>();
                m.put("pinnedCid", pinnedCid);
                m.put("directPins", List.copyOf(directPins));
                return m;
            }

            public static LegacyPinRecord fromMap(Map<String, Object> m) {
                return new LegacyPinRecord(MiniJson.asString(m, "pinnedCid"), readPins(m));
            }
        }

        public enum OwnerKind { SUBSCRIPTION, ON_DEMAND, PUBLISHED }

        public record OwnerKey(OwnerKind kind, String id) {
            public OwnerKey {
                Objects.requireNonNull(kind, "kind");
                id = id == null ? "" : id;
            }
            public boolean isPublished() { return kind == OwnerKind.PUBLISHED; }
        }

        public int loadedSchemaVersion = STATE_SCHEMA_VERSION;
        public String lastActivePeerId = "";
        public String keyExportPendingPeerId = "";
        public long lastReconciledEpochMs = 0L;
        public final Map<String, PublishedRecord> published = new LinkedHashMap<>();
        public final Map<String, PeerKuboState> kuboPeers = new LinkedHashMap<>();
        public final Map<String, LegacyPinRecord> legacyUnattributed = new LinkedHashMap<>();
        private final Map<String, Object> extraFields = new LinkedHashMap<>();

        public PeerKuboState peerState(String peerId) {
            if (peerId == null || peerId.isBlank()) return null;
            return kuboPeers.computeIfAbsent(peerId, key -> new PeerKuboState());
        }

        private boolean anyOther(String peerId, OwnerKey exclude, java.util.function.Predicate<PeerPinRecord> matches) {
            if (peerId == null || peerId.isBlank()) return false;
            var peer = kuboPeers.get(peerId);
            if (peer == null) return false;
            for (var e : peer.packages.entrySet()) {
                boolean same = exclude != null && !exclude.isPublished() && e.getKey().equals(exclude.id());
                if (!same && matches.test(e.getValue())) return true;
            }
            for (var e : peer.published.entrySet()) {
                boolean same = exclude != null && exclude.isPublished() && e.getKey().equals(exclude.id());
                if (!same && matches.test(e.getValue())) return true;
            }
            return false;
        }

        public boolean isCidPinnedByOther(String peerId, OwnerKey exclude, String cid) {
            if (cid == null || cid.isBlank()) return false;
            if (peerId == null || peerId.isBlank()) return isCidPinnedByOther(exclude, cid);
            return anyOther(peerId, exclude, r -> cid.equals(r.pinnedCid)
                    || r.directPins.contains(cid) || r.resolvedPins.containsValue(cid));
        }

        public boolean isCidPinnedByAny(String peerId, String cid) {
            if (cid == null || cid.isBlank()) return false;
            if (isCidPinnedByOther(peerId, (OwnerKey) null, cid)) return true;
            for (var legacy : legacyUnattributed.values()) {
                if (cid.equals(legacy.pinnedCid) || legacy.directPins.contains(cid)) return true;
            }
            for (var pub : published.values()) {
                if (cid.equals(pub.cid)) return true;
            }
            return false;
        }

        public boolean isMfsPathUsedByOther(String peerId, OwnerKey exclude, String mfsPath) {
            return mfsPath != null && !mfsPath.isBlank() && anyOther(peerId, exclude, r -> mfsPath.equals(r.mfsPath));
        }

        public final Map<String, PackageRecord> packages = new LinkedHashMap<>();

        public boolean isCidPinnedByOther(OwnerKey exclude, String cid) {
            if (cid == null || cid.isBlank()) return false;
            for (var e : packages.entrySet()) {
                if (exclude != null && !exclude.isPublished() && e.getKey().equals(exclude.id())) continue;
                if (cid.equals(e.getValue().pinnedCid) || e.getValue().directPins.contains(cid)) return true;
            }
            for (var e : published.entrySet()) {
                if (exclude != null && exclude.isPublished() && e.getKey().equals(exclude.id())) continue;
                if (cid.equals(e.getValue().cid)) return true;
            }
            for (var peer : kuboPeers.values()) {
                for (var e : peer.packages.entrySet()) {
                    if (exclude != null && !exclude.isPublished() && e.getKey().equals(exclude.id())) continue;
                    if (cid.equals(e.getValue().pinnedCid) || e.getValue().directPins.contains(cid)
                            || e.getValue().resolvedPins.containsValue(cid)) return true;
                }
                for (var e : peer.published.entrySet()) {
                    if (exclude != null && exclude.isPublished() && e.getKey().equals(exclude.id())) continue;
                    if (cid.equals(e.getValue().pinnedCid) || e.getValue().directPins.contains(cid)
                            || e.getValue().resolvedPins.containsValue(cid)) return true;
                }
            }
            return false;
        }

        public static State load(Path dataDir) throws IOException {
            State state = loadSnapshot(dataDir);
            // The journal is authoritative across crashes between the two atomic writes.
            Path journal = dataDir.resolve("tx.journal");
            if (Files.isRegularFile(journal, LinkOption.NOFOLLOW_LINKS)) {
                try {
                    Map<String, Object> tx;
                    try {
                        tx = MiniJson.parseObject(Files.readString(journal, StandardCharsets.UTF_8));
                    } catch (IllegalArgumentException e) {
                        throw new IOException("Corrupt tx.journal: " + e.getMessage(), e);
                    }
                    if (tx.containsKey("schemaVersion")) {
                        Object rawJv = tx.get("schemaVersion");
                        if (!(rawJv instanceof Number jn) || jn instanceof Double || jn instanceof Float
                                || (jn.longValue() != 2L && jn.longValue() != 3L)) {
                            throw new IOException("Unsupported tx.journal schemaVersion: " + rawJv);
                        }
                    }
                    String stageStr = MiniJson.asString(tx, "stage");
                    if (stageStr == null || !Set.of("STAGING", "BACKUP_OLD", "MOVED_NEW", "COMMITTED", "ROLLED_BACK").contains(stageStr)) {
                        throw new IOException("Corrupt tx.journal stage: " + stageStr);
                    }
                    String id = MiniJson.asString(tx, "packageId");
                    if (id != null && !id.isBlank()) {
                        var rec = state.packages.computeIfAbsent(id, key -> {
                            var pending = new PackageRecord();
                            pending.id = key;
                            pending.name = MiniJson.asString(tx, "packageName");
                            return pending;
                        });
                        rec.lifecycle = ("COMMITTED".equals(stageStr) || "ROLLED_BACK".equals(stageStr))
                                ? PackageLifecycle.CLEANUP_PENDING : PackageLifecycle.RECOVERY_PENDING;
                    }
                } catch (NoSuchFileException ignored) {
                    return loadSnapshot(dataDir);
                }
            }
            return state;
        }

        static State loadSnapshot(Path dataDir) throws IOException {
            Path file = dataDir.resolve("state.json");
            State st = new State();
            if (!Files.isRegularFile(file, LinkOption.NOFOLLOW_LINKS)) return st;
            Map<String, Object> root;
            try {
                root = MiniJson.parseObject(Files.readString(file, StandardCharsets.UTF_8));
            } catch (IllegalArgumentException e) {
                throw new IOException("Corrupt state.json: " + e.getMessage(), e);
            }
            int parsedVersion;
            if (root.containsKey("schemaVersion")) {
                Object rawSv = root.get("schemaVersion");
                if (!(rawSv instanceof Number num) || num instanceof Double || num instanceof Float) {
                    throw new IOException("Invalid state.json schemaVersion: " + rawSv);
                }
                long sv = num.longValue();
                if (sv < 1L || sv > STATE_SCHEMA_VERSION) {
                    throw new IOException("Unsupported state.json schemaVersion: " + sv);
                }
                parsedVersion = (int) sv;
            } else {
                if (root.containsKey("kuboPeers") || root.containsKey("published") || root.containsKey("legacyUnattributed")) {
                    throw new IOException("Corrupt state.json: missing schemaVersion with v2 fields");
                }
                parsedVersion = 1;
            }
            if (parsedVersion == 1 && (root.containsKey("kuboPeers") || root.containsKey("published")
                    || root.containsKey("legacyUnattributed"))) {
                throw new IOException("Invalid state.json: schemaVersion 1 cannot contain v2 fields");
            }
            st.loadedSchemaVersion = parsedVersion;
            if (st.loadedSchemaVersion == 2) {
                st.lastActivePeerId = nonNull(MiniJson.asString(root, "lastActivePeerId"));
                st.keyExportPendingPeerId = nonNull(MiniJson.asString(root, "keyExportPendingPeerId"));
                st.lastReconciledEpochMs = number(root, "lastReconciledEpochMs");
                decode(root, "published", st.published, PublishedRecord::fromMap);
                decodeKuboPeers(root, st.kuboPeers);
                decode(root, "legacyUnattributed", st.legacyUnattributed, (key, m) -> LegacyPinRecord.fromMap(m));
            }
            for (var e : root.entrySet()) {
                if (!Set.of("schemaVersion", "lastActivePeerId", "keyExportPendingPeerId", "lastReconciledEpochMs",
                        "packages", "published", "kuboPeers", "legacyUnattributed").contains(e.getKey())) {
                    st.extraFields.put(e.getKey(), e.getValue());
                }
            }
            if (!root.containsKey("packages") || root.get("packages") == null) return st;
            Map<String, Object> pkgs = MiniJson.asObject(root, "packages");
            if (pkgs == null) throw new IOException("Corrupt state.json: expected object for packages");
            for (var e : pkgs.entrySet()) {
                if (!(e.getValue() instanceof Map<?, ?> m)) {
                    throw new IOException("Corrupt state.json: expected object at packages." + e.getKey());
                }
                @SuppressWarnings("unchecked")
                Map<String, Object> pm = (Map<String, Object>) m;
                PackageRecord r;
                try {
                    r = PackageRecord.fromMap(e.getKey(), pm);
                } catch (IllegalArgumentException ex) {
                    throw new IOException("Corrupt state.json entry packages." + e.getKey() + ": " + ex.getMessage(), ex);
                }
                st.packages.put(r.id, r);
                if (st.loadedSchemaVersion == 1 && (!r.pinnedCid.isBlank() || !r.directPins.isEmpty())) {
                    st.legacyUnattributed.put(r.id, new LegacyPinRecord(r.pinnedCid, r.directPins));
                }
            }
            return st;
        }

        private static void decodeKuboPeers(Map<String, Object> root, Map<String, PeerKuboState> target)
                throws IOException {
            if (!root.containsKey("kuboPeers") || root.get("kuboPeers") == null) return;
            var records = MiniJson.asObject(root, "kuboPeers");
            if (records == null) throw new IOException("Corrupt state.json: expected object for kuboPeers");
            for (String key : records.keySet()) {
                var record = MiniJson.asObject(records, key);
                if (record == null) throw new IOException("Corrupt state.json: expected object at kuboPeers." + key);
                target.put(key, PeerKuboState.fromMap(record));
            }
        }

        public void save(Path dataDir) throws IOException {
            Map<String, Object> root = new LinkedHashMap<>();
            Path file = dataDir.resolve("state.json");
            Path backup = dataDir.resolve("state.json.v1.bak");
            boolean migratingV1 = loadedSchemaVersion == 1;
            boolean backupCreated = false;
            if (migratingV1 && Files.notExists(backup, LinkOption.NOFOLLOW_LINKS)
                    && Files.isRegularFile(file, LinkOption.NOFOLLOW_LINKS)) {
                Files.copy(file, backup);
                backupCreated = true;
            }
            root.put("schemaVersion", STATE_SCHEMA_VERSION);
            root.put("lastActivePeerId", lastActivePeerId);
            if (!keyExportPendingPeerId.isBlank()) root.put("keyExportPendingPeerId", keyExportPendingPeerId);
            root.put("lastReconciledEpochMs", lastReconciledEpochMs);
            root.put("packages", encode(packages, PackageRecord::toMap));
            root.put("published", encode(published, PublishedRecord::toMap));
            root.put("kuboPeers", encode(kuboPeers, PeerKuboState::toMap));
            root.put("legacyUnattributed", encode(legacyUnattributed, LegacyPinRecord::toMap));
            extraFields.forEach(root::putIfAbsent);
            writeAtomicDurable(file, MiniJson.stringifyPretty(root));
            if (migratingV1) {
                DebugLog.log("state.migrate", "from=1 to=" + STATE_SCHEMA_VERSION
                        + " legacyUnattributed=" + legacyUnattributed.size()
                        + " backupCreated=" + backupCreated);
            }
            loadedSchemaVersion = STATE_SCHEMA_VERSION;
        }
    }
}
