package chickpkg.pkg;

import chickpkg.ipfs.PathSafety;
import chickpkg.ipfs.KuboClient;
import chickpkg.toml.TomlCodec;
import chickpkg.json.JsonCodec;
import chickpkg.util.AtomicFiles;
import chickpkg.util.DebugLog;

import java.io.IOException;
import java.net.URI;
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

    public enum SubscriptionMode { full_install, index_only }
    public enum SourceKind { snapshot, subscription }

    public record Subscription(String id, String name, String source, boolean enabled,
            SourceKind sourceKind, SubscriptionMode mode) {
        public Subscription(String id, String name, String source, boolean enabled) {
            this(id, name, source, enabled, inferKind(source), SubscriptionMode.full_install);
        }

        static SourceKind inferKind(String source) {
            try {
                if ("cid".equals(KuboClient.parseAddress(source).kind())) return SourceKind.snapshot;
            } catch (IOException ignored) {
                // Address errors are reported by sync.
            }
            return SourceKind.subscription;
        }

        public Map<String, Object> toMap() {
            var item = new LinkedHashMap<String, Object>();
            item.put("id", id);
            item.put("name", name);
            item.put("source", source);
            item.put("enabled", enabled);
            item.put("source_kind", sourceKind.name());
            item.put("mode", mode.name());
            return item;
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
            return fromMap(TomlCodec.parse(Files.readString(toml, StandardCharsets.UTF_8)));
        }
        Path file = dataDir.resolve("config.json");
        if (!Files.isRegularFile(file, LinkOption.NOFOLLOW_LINKS)) {
            return new ChickPkgConfig();
        }
        String text = Files.readString(file, StandardCharsets.UTF_8);
        Map<String, Object> obj = JsonCodec.parseObject(text);
        ChickPkgConfig cfg = new ChickPkgConfig();
        cfg.setEndpoint(JsonCodec.asString(obj, "kuboEndpoint"));
        cfg.kuboBearerToken = nonNull(JsonCodec.asString(obj, "kuboBearerToken"));
        cfg.ipfsRoot = nonBlank(JsonCodec.asString(obj, "ipfsRoot"), DEFAULT_IPFS_ROOT);
        cfg.includeBga = boolOr(JsonCodec.asBoolean(obj, "includeBga"), true);
        cfg.preserveOrig = boolOr(JsonCodec.asBoolean(obj, "preserveOrig"), true);
        cfg.localNodeOnly = boolOr(JsonCodec.asBoolean(obj, "localNodeOnly"), true);
        cfg.trustlessGateway = nonNull(JsonCodec.asString(obj, "trustlessGateway"));
        List<Object> rawSubs = JsonCodec.asList(obj, "subscriptions");
        if (rawSubs != null) {
            for (Object item : rawSubs) {
                if (!(item instanceof Map<?, ?> m)) continue;
                @SuppressWarnings("unchecked")
                Map<String, Object> sm = (Map<String, Object>) m;
                String id = JsonCodec.asString(sm, "id");
                String name = JsonCodec.asString(sm, "name");
                String address = JsonCodec.asString(sm, "address");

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
            if (id.isBlank() || source.isBlank() || !ids.add(id.toLowerCase(Locale.ROOT))
                    || !names.add(name.toLowerCase(Locale.ROOT)))
                throw new IOException("Missing or duplicate subscription: " + id);
            try {
                SourceKind kind = SourceKind.valueOf(field(sub, "source_kind", Subscription.inferKind(source).name()));
                SubscriptionMode mode = SubscriptionMode.valueOf(field(sub, "mode", SubscriptionMode.full_install.name()));
                cfg.subscriptions.add(new Subscription(id, name, source, field(sub, "enabled", true), kind, mode));
            } catch (IllegalArgumentException e) {
                throw new IOException("Invalid source_kind or mode for " + id, e);
            }
        }
        return cfg;
    }

    public Map<String, Object> toMap(State state) {
        Map<String, Object> root = new LinkedHashMap<>();
        Map<String, Object> kuboMap = new LinkedHashMap<>();
        kuboMap.put("rpc_url", automatic && discovered.equals(kuboEndpoint) ? "" : kuboEndpoint);
        kuboMap.put("auth_token_env", authTokenEnv);
        root.put("kubo", kuboMap);
        Map<String, Object> policyMap = new LinkedHashMap<>();
        policyMap.put("gateway_fallback", gatewayFallback);
        policyMap.put("debug_log", debugLog);
        policyMap.put("seeding", seeding.name());
        policyMap.put("include_bga", includeBga);
        policyMap.put("preserve_orig", preserveOrig);
        policyMap.put("ipfs_root", ipfsRoot);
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
        return root;
    }

    public static void validateNewSubscriptionId(String id) throws IOException {
        if (id == null || id.isBlank() || !id.equals(id.strip()) || id.regionMatches(true, 0, "cid-", 0, 4)
                || id.contains("/") || id.contains("\\") || id.contains("..") || id.chars().anyMatch(Character::isISOControl))
            throw new IOException("Invalid or reserved subscription ID");
        PathSafety.validatePackageName(id);
    }

    public static PackageLifecycle lifecycleOf(Subscription sub, State.PackageRecord rec) {
        if (rec != null && (rec.lifecycle == PackageLifecycle.RECOVERY_PENDING
                || rec.lifecycle == PackageLifecycle.CLEANUP_PENDING)) return rec.lifecycle;
        if (!sub.enabled()) return PackageLifecycle.DISABLED;
        if (rec == null) return PackageLifecycle.UNINSTALLED;
        boolean partial = "PARTIAL".equals(rec.installedScope);
        if ((!nonNull(rec.lastCid).isBlank() || partial && !nonNull(rec.resolvedCid).isBlank())
                && (rec.lifecycle == PackageLifecycle.INSTALLED
                || rec.lifecycle == PackageLifecycle.UPDATE_AVAILABLE || rec.lifecycle == PackageLifecycle.DISABLED)) {
            try {
                var target = KuboClient.parseAddress(sub.source());
                if ("cid".equals(target.kind()) && !target.target().equals(rec.lastCid)
                        && !(partial && target.target().equals(rec.resolvedCid)))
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
        try (var lock = AtomicFiles.acquireDataLock(dataDir)) {
            saveLocked(dataDir);
        } catch (Exception e) {
            throw new IOException(e.getMessage(), e);
        }
    }

    @FunctionalInterface
    public interface Edit { void apply(ChickPkgConfig cfg) throws IOException; }

    /** Loads, edits, validates and saves the configuration under the data lock. */
    public static ChickPkgConfig update(Path dataDir, Edit edit) throws IOException {
        try (var lock = AtomicFiles.acquireDataLock(dataDir)) {
            var cfg = load(dataDir);
            edit.apply(cfg);
            cfg.saveLocked(dataDir);
            return cfg;
        }
    }

    // Caller holds the data lock throughout the read-modify-write operation.
    void saveLocked(Path dataDir) throws IOException {
        // Legacy IDs may be retained, but never introduced through a new save or edit.
        Set<String> existingIds = new HashSet<>();
        ChickPkgConfig previous = load(dataDir);
        for (var sub : previous.subscriptions) existingIds.add(sub.id());
        for (var sub : subscriptions) {
            if (!existingIds.contains(sub.id())) validateNewSubscriptionId(sub.id());
        }
        Map<String, Object> expected = toMap(null);
        fromMap(expected);
        Path configFile = dataDir.resolve("config.toml");
        String existing = Files.isRegularFile(configFile, LinkOption.NOFOLLOW_LINKS)
                ? Files.readString(configFile, StandardCharsets.UTF_8) : null;
        String out = TomlCodec.updateConfigDocument(existing, TomlCodec.asTable(expected, "kubo"),
                TomlCodec.asTable(expected, "policy"), TomlCodec.asTableArray(expected, "subscriptions"));
        if (!fromMap(TomlCodec.parse(out)).toMap(null).equals(expected)) {
            throw new IOException("Generated config.toml does not match requested configuration");
        }
        if (hasPendingJournal(dataDir)) {
            // Fails closed on a corrupt journal before anything is written.
            State.load(dataDir);
            if (!nonBlank(previous.ipfsRoot, DEFAULT_IPFS_ROOT).equals(nonBlank(ipfsRoot, DEFAULT_IPFS_ROOT))) {
                throw new IOException(
                        "Pending tx.journal exists; recover or quarantine the journal before changing ipfs_root");
            }
        }
        writeAtomicDurable(configFile, out);
        // Journal overlays (RECOVERY_PENDING/CLEANUP_PENDING, synthetic stubs) must never reach state.json.
        updateSubscriptions(State.loadSnapshot(dataDir), dataDir);
    }

    /** True when an unfinished install transaction journal is present. Read-only. */
    public static boolean hasPendingJournal(Path dataDir) {
        return dataDir != null && Files.isRegularFile(dataDir.resolve("tx.journal"), LinkOption.NOFOLLOW_LINKS);
    }

    public Path resolveIpfsRoot(Path gameBaseDir) {
        Path configured = Path.of(nonBlank(ipfsRoot, DEFAULT_IPFS_ROOT));
        if (configured.isAbsolute()) return configured.normalize();
        return gameBaseDir.toAbsolutePath().normalize().resolve(configured).normalize();
    }

    public static void writeAtomicDurable(Path target, String content) throws IOException {
        AtomicFiles.writeAtomicDurable(target, content);
    }

    public static void moveWithBackoff(Path src, Path dst) throws IOException {
        AtomicFiles.moveWithBackoff(src, dst);
    }

    public static void copyWithBackoff(Path src, Path dst) throws IOException {
        AtomicFiles.copyWithBackoff(src, dst);
    }

    public static boolean deleteWithBackoff(Path target) throws IOException {
        return AtomicFiles.deleteWithBackoff(target);
    }

    public static java.io.Closeable acquireDataLock(Path dataDir) throws IOException {
        return AtomicFiles.acquireDataLock(dataDir, 0L, null);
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

        public static final class SubpackageRecord {
            public String id = "";
            public String path = "";
            public String lastCid = "";
            public String trustedIpnsId = "";
            public long signedAtEpochMs;
            public String authenticatedPackageId = "";
            public String keyScope = "";
            public Map<String, ManagedFile> files = new LinkedHashMap<>();
            public Map<String, SubpackageRecord> subpackages = new LinkedHashMap<>();

            public Map<String, Object> toMap() {
                Map<String, Object> m = new LinkedHashMap<>();
                m.put("id", id);
                m.put("path", path);
                m.put("lastCid", lastCid == null ? "" : lastCid);
                m.put("trustedIpnsId", trustedIpnsId == null ? "" : trustedIpnsId);
                m.put("signedAtEpochMs", signedAtEpochMs);
                m.put("authenticatedPackageId", authenticatedPackageId == null ? "" : authenticatedPackageId);
                m.put("keyScope", keyScope == null ? "" : keyScope);
                Map<String, Object> fm = new LinkedHashMap<>();
                for (var e : files.entrySet()) fm.put(e.getKey(), e.getValue().toMap());
                m.put("files", fm);
                if (!subpackages.isEmpty()) {
                    m.put("subpackages", encode(subpackages, SubpackageRecord::toMap));
                }
                return m;
            }

            public static SubpackageRecord fromMap(String key, Map<String, Object> sm) throws IOException {
                SubpackageRecord r = new SubpackageRecord();
                r.id = nonBlank(JsonCodec.asString(sm, "id"), key);
                String rawPath = nonBlank(JsonCodec.asString(sm, "path"), r.id);
                r.path = PathSafety.normalizeRelativePath(rawPath);
                r.lastCid = nonNull(JsonCodec.asString(sm, "lastCid"));
                r.trustedIpnsId = nonNull(JsonCodec.asString(sm, "trustedIpnsId"));
                Long signedAt = JsonCodec.asLong(sm, "signedAtEpochMs");
                r.signedAtEpochMs = signedAt == null ? 0L : signedAt;
                r.authenticatedPackageId = nonNull(JsonCodec.asString(sm, "authenticatedPackageId"));
                r.keyScope = nonNull(JsonCodec.asString(sm, "keyScope"));
                decodeManagedFiles(JsonCodec.asObject(sm, "files"), r.files);
                decodeSubpackages(JsonCodec.asObject(sm, "subpackages"), r.subpackages);
                return r;
            }

            public void collectMountedFiles(String prefix, Map<String, ManagedFile> out) {
                for (var e : files.entrySet()) {
                    out.put(prefix + "/" + e.getKey(), e.getValue());
                }
                for (var child : subpackages.values()) {
                    String childMount = child.path == null || child.path.isBlank() ? child.id : child.path;
                    child.collectMountedFiles(prefix + "/" + childMount, out);
                }
            }
        }

        private static void decodeManagedFiles(Map<String, Object> fm, Map<String, ManagedFile> out) throws IOException {
            if (fm == null) return;
            for (var fe : fm.entrySet()) {
                if (!(fe.getValue() instanceof Map<?, ?> fObj)) continue;
                @SuppressWarnings("unchecked")
                Map<String, Object> fMap = (Map<String, Object>) fObj;
                String rel = PathSafety.normalizeRelativePath(fe.getKey());
                String sha = nonNull(JsonCodec.asString(fMap, "sha256"));
                Long sz = JsonCodec.asLong(fMap, "fileSize");
                ChickPkgManifest.Category cat = ChickPkgManifest.Category.parse(JsonCodec.asString(fMap, "category"));
                boolean pres = Boolean.TRUE.equals(JsonCodec.asBoolean(fMap, "preserve"));
                out.put(rel, new ManagedFile(sha, sz == null ? -1L : sz, cat, pres,
                        FileState.parse(JsonCodec.asString(fMap, "state"))));
            }
        }

        private static void decodeSubpackages(Map<String, Object> subs, Map<String, SubpackageRecord> out) throws IOException {
            if (subs == null) return;
            for (var se : subs.entrySet()) {
                if (!(se.getValue() instanceof Map<?, ?> sObj)) {
                    throw new IOException("Corrupt state.json: expected object at subpackages." + se.getKey());
                }
                @SuppressWarnings("unchecked")
                Map<String, Object> sMap = (Map<String, Object>) sObj;
                SubpackageRecord child = SubpackageRecord.fromMap(se.getKey(), sMap);
                out.put(child.id, child);
            }
        }

        public static final class SharedAssetRecord {
            public String sha256 = "";
            public long fileSize = -1L;
            public Set<String> owners = new LinkedHashSet<>();

            public SharedAssetRecord() {}

            public SharedAssetRecord(String sha256, long fileSize, Collection<String> owners) {
                this.sha256 = sha256 == null ? "" : sha256.trim().toLowerCase(Locale.ROOT);
                this.fileSize = fileSize;
                if (owners != null) this.owners.addAll(owners);
            }

            public int refCount() {
                return owners.size();
            }

            public Map<String, Object> toMap() {
                Map<String, Object> m = new LinkedHashMap<>();
                m.put("sha256", sha256);
                m.put("fileSize", fileSize);
                List<String> sortedOwners = new ArrayList<>(owners);
                Collections.sort(sortedOwners);
                m.put("owners", sortedOwners);
                m.put("refCount", sortedOwners.size());
                return m;
            }

            public static SharedAssetRecord fromMap(String key, Map<String, Object> m) {
                String sha = nonBlank(JsonCodec.asString(m, "sha256"), key).toLowerCase(Locale.ROOT);
                if (!SharedAssetStore.isValidSha256(sha)) {
                    throw new IllegalArgumentException("Invalid shared asset sha256: " + sha);
                }
                Long sz = JsonCodec.asLong(m, "fileSize");
                List<String> ownerList = new ArrayList<>();
                if (m.get("owners") instanceof List<?> rawOwners) {
                    for (Object o : rawOwners) {
                        if (o instanceof String s && !s.isBlank()) ownerList.add(s);
                    }
                }
                return new SharedAssetRecord(sha, sz == null ? -1L : sz, ownerList);
            }
        }

        public static final class PackageRecord {
            private static final Set<String> KNOWN_FIELDS = Set.of(
                    "id", "origin", "name", "installRoot", "address", "lifecycle", "trustedIpnsId",
                    "signedAtEpochMs", "authenticatedPackageId", "signedFilesDigest", "keyScope", "lastCid",
                    "installedScope", "resolvedCid", "resolvedAtEpochMs", "stale", "pendingIndexCid",
                    "directPins", "pinnedCid", "includeBga", "tracksExclusions", "lastSyncEpochMs", "files",
                    "subpackages", "chartHashIndex", "delegatedIpns", "sourceKind");
            private final Map<String, Object> extraFields = new LinkedHashMap<>();
            public String id;
            public String origin = "SUBSCRIPTION";
            public String name;
            public String installRoot = "";
            public String address;
            public String lastCid;
            public String installedScope = "";
            public String resolvedCid = "";
            public long resolvedAtEpochMs;
            public boolean stale;
            public String pendingIndexCid = "";
            public String trustedIpnsId = "";
            public long signedAtEpochMs;
            public String authenticatedPackageId = "";
            public String signedFilesDigest = "";
            public String keyScope = "";
            public String delegatedIpns = "";
            public String sourceKind = "";
            public PackageLifecycle lifecycle = PackageLifecycle.UNINSTALLED;

            public SeedingState seedingState() {
                if (!nonNull(pinnedCid).isBlank() && !directPins.contains(pinnedCid)) return SeedingState.PINNED_FULL;
                return directPins.isEmpty() ? SeedingState.UNPINNED : SeedingState.PINNED_INSTALLED;
            }
            public String pinnedCid;
            public List<String> directPins = new ArrayList<>();
            public boolean includeBga = true;
            public boolean tracksExclusions;
            public long lastSyncEpochMs;
            public Map<String, ManagedFile> files = new LinkedHashMap<>();
            public Map<String, SubpackageRecord> subpackages = new LinkedHashMap<>();
            public Map<String, String> chartHashIndex = new LinkedHashMap<>();

            public Map<String, ManagedFile> collectAllManagedFiles() {
                Map<String, ManagedFile> all = new LinkedHashMap<>(files);
                for (var child : subpackages.values()) {
                    String mount = child.path == null || child.path.isBlank() ? child.id : child.path;
                    child.collectMountedFiles(mount, all);
                }
                return all;
            }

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
                if (!signedFilesDigest.isBlank()) m.put("signedFilesDigest", signedFilesDigest);
                m.put("keyScope", keyScope);
                if (delegatedIpns != null && !delegatedIpns.isBlank()) m.put("delegatedIpns", delegatedIpns);
                if (sourceKind != null && !sourceKind.isBlank()) m.put("sourceKind", sourceKind);
                m.put("lastCid", lastCid == null ? "" : lastCid);
                if (!installedScope.isEmpty()) m.put("installedScope", installedScope);
                if (!resolvedCid.isEmpty()) m.put("resolvedCid", resolvedCid);
                if (resolvedAtEpochMs > 0) m.put("resolvedAtEpochMs", resolvedAtEpochMs);
                if (stale) m.put("stale", true);
                if (!pendingIndexCid.isEmpty()) m.put("pendingIndexCid", pendingIndexCid);
                m.put("directPins", List.copyOf(directPins));
                m.put("pinnedCid", pinnedCid == null ? "" : pinnedCid);
                m.put("includeBga", includeBga);
                m.put("tracksExclusions", tracksExclusions);
                m.put("lastSyncEpochMs", lastSyncEpochMs);
                Map<String, Object> fm = new LinkedHashMap<>();
                for (var e : files.entrySet()) fm.put(e.getKey(), e.getValue().toMap());
                m.put("files", fm);
                if (!subpackages.isEmpty()) {
                    m.put("subpackages", encode(subpackages, SubpackageRecord::toMap));
                }
                m.put("chartHashIndex", new LinkedHashMap<>(chartHashIndex));
                extraFields.forEach(m::putIfAbsent);
                return m;
            }

            public static PackageRecord fromMap(String key, Map<String, Object> pm) throws IOException {
                PackageRecord r = new PackageRecord();
                r.id = nonBlank(JsonCodec.asString(pm, "id"), key);
                r.origin = nonBlank(JsonCodec.asString(pm, "origin"), r.id.startsWith("cid-") ? "ON_DEMAND" : "SUBSCRIPTION");
                r.name = nonBlank(JsonCodec.asString(pm, "name"), r.id);
                r.installRoot = nonNull(JsonCodec.asString(pm, "installRoot"));
                r.address = nonNull(JsonCodec.asString(pm, "address"));
                r.lastCid = nonNull(JsonCodec.asString(pm, "lastCid"));
                r.trustedIpnsId = nonNull(JsonCodec.asString(pm, "trustedIpnsId"));
                Long signedAt = JsonCodec.asLong(pm, "signedAtEpochMs");
                r.signedAtEpochMs = signedAt == null ? 0L : signedAt;
                r.authenticatedPackageId = nonNull(JsonCodec.asString(pm, "authenticatedPackageId"));
                r.signedFilesDigest = nonNull(JsonCodec.asString(pm, "signedFilesDigest"));
                String scope = nonNull(JsonCodec.asString(pm, "installedScope"));
                if (Set.of("FULL", "NON_BGA", "PARTIAL").contains(scope)) r.installedScope = scope;
                r.resolvedCid = nonNull(JsonCodec.asString(pm, "resolvedCid"));
                r.resolvedAtEpochMs = Math.max(0L, number(pm, "resolvedAtEpochMs"));
                r.stale = Boolean.TRUE.equals(JsonCodec.asBoolean(pm, "stale"));
                r.pendingIndexCid = nonNull(JsonCodec.asString(pm, "pendingIndexCid"));
                r.keyScope = nonNull(JsonCodec.asString(pm, "keyScope"));
                r.delegatedIpns = nonNull(JsonCodec.asString(pm, "delegatedIpns"));
                r.sourceKind = nonNull(JsonCodec.asString(pm, "sourceKind"));
                r.lifecycle = PackageLifecycle.valueOf(nonBlank(JsonCodec.asString(pm, "lifecycle"),
                        r.lastCid.isBlank() ? "UNINSTALLED" : "INSTALLED"));
                r.directPins = readPins(pm);
                r.pinnedCid = nonNull(JsonCodec.asString(pm, "pinnedCid"));
                r.tracksExclusions = Boolean.TRUE.equals(pm.get("tracksExclusions"));
                r.includeBga = boolOr(JsonCodec.asBoolean(pm, "includeBga"), true);
                Long ts = JsonCodec.asLong(pm, "lastSyncEpochMs");
                r.lastSyncEpochMs = ts == null ? 0L : ts;
                decodeManagedFiles(JsonCodec.asObject(pm, "files"), r.files);
                decodeSubpackages(JsonCodec.asObject(pm, "subpackages"), r.subpackages);
                Map<String, Object> idx = JsonCodec.asObject(pm, "chartHashIndex");
                if (idx != null) {
                    for (var ie : idx.entrySet()) {
                        if (ie.getValue() instanceof String s) r.chartHashIndex.put(ie.getKey(), s);
                    }
                }
                pm.forEach((field, value) -> {
                    if (!KNOWN_FIELDS.contains(field)) r.extraFields.put(field, value);
                });
                return r;
            }
        }

        public static final int STATE_SCHEMA_VERSION = 2;
        private static final Set<String> V2_ONLY_FIELDS = Set.of("lastActivePeerId", "keyExportPendingPeerId",
                "lastReconciledEpochMs", "published", "kuboPeers", "legacyUnattributed", "sharedAssets");

        private static long number(Map<String, Object> m, String key) {
            Long value = JsonCodec.asLong(m, key);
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
            var records = JsonCodec.asObject(root, field);
            if (records == null) throw new IOException("Corrupt state.json: expected object for " + field);
            for (String key : records.keySet()) {
                var record = JsonCodec.asObject(records, key);
                if (record == null) throw new IOException("Corrupt state.json: expected object at " + field + "." + key);
                try {
                    target.put(key, reader.apply(key, record));
                } catch (IllegalArgumentException e) {
                    throw new IOException("Corrupt state.json entry " + field + "." + key + ": " + e.getMessage(), e);
                }
            }
        }

        public static final class PublishedRecord {
            private static final Set<String> KNOWN_FIELDS = Set.of(
                    "id", "name", "version", "localDir", "cid", "ipnsId", "ipnsPublished", "keyName",
                    "keyId", "signerIpnsId", "ipnsKeyId", "ipnsKeyName",
                    "publishedAtEpochMs", "publishedFilesDigest", "signedAtEpochMs", "cidProfile",
                    "lastPublishedIpnsId", "lastSignerIpnsId");
            private final Map<String, Object> extraFields = new LinkedHashMap<>();
            public String id = "";
            public String name = "";
            public String version = "";
            public String localDir = "";
            public String cid = "";
            public String ipnsId = "";
            public boolean ipnsPublished;
            public String keyName = "";
            public String keyId = "";
            public String signerIpnsId = "";
            public String ipnsKeyId = "";
            public String ipnsKeyName = "";
            public long publishedAtEpochMs;
            public String publishedFilesDigest = "";
            public long signedAtEpochMs = 0L;
            public String cidProfile = "";
            public String lastPublishedIpnsId = "";
            public String lastSignerIpnsId = "";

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
                if (keyId != null && !keyId.isBlank()) m.put("keyId", keyId);
                if (signerIpnsId != null && !signerIpnsId.isBlank()) m.put("signerIpnsId", signerIpnsId);
                if (ipnsKeyId != null && !ipnsKeyId.isBlank()) m.put("ipnsKeyId", ipnsKeyId);
                if (ipnsKeyName != null && !ipnsKeyName.isBlank()) m.put("ipnsKeyName", ipnsKeyName);
                m.put("publishedAtEpochMs", publishedAtEpochMs);
                if (!publishedFilesDigest.isBlank()) m.put("publishedFilesDigest", publishedFilesDigest);
                if (signedAtEpochMs > 0) m.put("signedAtEpochMs", signedAtEpochMs);
                if (!cidProfile.isBlank()) m.put("cidProfile", cidProfile);
                if (lastPublishedIpnsId != null && !lastPublishedIpnsId.isBlank())
                    m.put("lastPublishedIpnsId", lastPublishedIpnsId);
                if (lastSignerIpnsId != null && !lastSignerIpnsId.isBlank()) m.put("lastSignerIpnsId", lastSignerIpnsId);
                extraFields.forEach(m::putIfAbsent);
                return m;
            }

            public static PublishedRecord fromMap(String key, Map<String, Object> m) {
                var r = new PublishedRecord();
                r.id = nonBlank(JsonCodec.asString(m, "id"), key);
                r.name = nonNull(JsonCodec.asString(m, "name"));
                r.version = nonNull(JsonCodec.asString(m, "version"));
                r.localDir = nonNull(JsonCodec.asString(m, "localDir"));
                r.cid = nonNull(JsonCodec.asString(m, "cid"));
                r.ipnsId = nonNull(JsonCodec.asString(m, "ipnsId"));
                r.ipnsPublished = Boolean.TRUE.equals(m.get("ipnsPublished"));
                r.keyName = nonNull(JsonCodec.asString(m, "keyName"));
                r.keyId = nonBlank(JsonCodec.asString(m, "keyId"), r.keyName);
                r.signerIpnsId = nonNull(JsonCodec.asString(m, "signerIpnsId"));
                r.ipnsKeyId = nonNull(JsonCodec.asString(m, "ipnsKeyId"));
                r.ipnsKeyName = nonNull(JsonCodec.asString(m, "ipnsKeyName"));
                r.publishedAtEpochMs = number(m, "publishedAtEpochMs");
                r.publishedFilesDigest = nonNull(JsonCodec.asString(m, "publishedFilesDigest"));
                r.signedAtEpochMs = number(m, "signedAtEpochMs");
                r.cidProfile = nonNull(JsonCodec.asString(m, "cidProfile"));
                r.lastPublishedIpnsId = nonNull(JsonCodec.asString(m, "lastPublishedIpnsId"));
                r.lastSignerIpnsId = nonNull(JsonCodec.asString(m, "lastSignerIpnsId"));
                m.forEach((field, value) -> {
                    if (!KNOWN_FIELDS.contains(field)) r.extraFields.put(field, value);
                });
                return r;
            }
        }

        public static final class PeerPinRecord {
            private static final Set<String> KNOWN_FIELDS = Set.of(
                    "pinnedCid", "directPins", "resolvedPins", "mfsPath", "mfsCid");
            private final Map<String, Object> extraFields = new LinkedHashMap<>();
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
                extraFields.forEach(m::putIfAbsent);
                return m;
            }

            public static PeerPinRecord fromMap(Map<String, Object> m) {
                var r = new PeerPinRecord();
                r.pinnedCid = nonNull(JsonCodec.asString(m, "pinnedCid"));
                r.directPins = readPins(m);
                Map<String, Object> rp = JsonCodec.asObject(m, "resolvedPins");
                if (rp != null) {
                    for (var e : rp.entrySet()) {
                        if (e.getValue() instanceof String s && !s.isBlank()) r.resolvedPins.put(e.getKey(), s);
                    }
                }
                r.mfsPath = nonNull(JsonCodec.asString(m, "mfsPath"));
                r.mfsCid = nonNull(JsonCodec.asString(m, "mfsCid"));
                m.forEach((field, value) -> {
                    if (!KNOWN_FIELDS.contains(field)) r.extraFields.put(field, value);
                });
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
                return new LegacyPinRecord(JsonCodec.asString(m, "pinnedCid"), readPins(m));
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
        public final Map<String, SharedAssetRecord> sharedAssets = new LinkedHashMap<>();
        private final Map<String, Object> extraFields = new LinkedHashMap<>();

        public void addAssetOwner(String sha256, long fileSize, String ownerKey) {
            if (!SharedAssetStore.isValidSha256(sha256) || ownerKey == null || ownerKey.isBlank()) return;
            String norm = sha256.trim().toLowerCase(Locale.ROOT);
            var rec = sharedAssets.computeIfAbsent(norm, k -> new SharedAssetRecord(k, fileSize, List.of()));
            if (fileSize >= 0) rec.fileSize = fileSize;
            rec.owners.add(ownerKey);
        }

        /** Removes all shared-asset owner references belonging to {@code packageId} (parent and all children). Returns hashes whose refcount dropped to zero. */
        public Set<String> removeAssetOwnersForPackage(String packageId) {
            Set<String> unreferenced = new LinkedHashSet<>();
            if (packageId == null || packageId.isBlank()) return unreferenced;
            Iterator<Map.Entry<String, SharedAssetRecord>> it = sharedAssets.entrySet().iterator();
            while (it.hasNext()) {
                var e = it.next();
                e.getValue().owners.removeIf(owner -> SharedAssetStore.ownerBelongsToPackage(owner, packageId));
                if (e.getValue().owners.isEmpty()) {
                    unreferenced.add(e.getKey());
                    it.remove();
                }
            }
            return unreferenced;
        }

        public Map<String, Object> snapshotSharedAssets() {
            return encode(sharedAssets, SharedAssetRecord::toMap);
        }

        public void restoreSharedAssets(Map<String, Object> snapshot) throws IOException {
            sharedAssets.clear();
            if (snapshot == null) return;
            for (String key : snapshot.keySet()) {
                var record = JsonCodec.asObject(snapshot, key);
                if (record == null) throw new IOException("Corrupt sharedAssets snapshot at " + key);
                try {
                    SharedAssetRecord rec = SharedAssetRecord.fromMap(key, record);
                    if (!rec.owners.isEmpty()) {
                        sharedAssets.put(rec.sha256, rec);
                    }
                } catch (IllegalArgumentException e) {
                    throw new IOException("Corrupt sharedAssets entry " + key + ": " + e.getMessage(), e);
                }
            }
        }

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

        private boolean legacyOwns(String cid) {
            for (var legacy : legacyUnattributed.values()) {
                if (cid.equals(legacy.pinnedCid) || legacy.directPins.contains(cid)) return true;
            }
            return false;
        }

        public boolean isCidPinnedByOther(String peerId, OwnerKey exclude, String cid) {
            if (cid == null || cid.isBlank()) return false;
            if (peerId == null || peerId.isBlank()) return isCidPinnedByOther(exclude, cid);
            return legacyOwns(cid) || anyOther(peerId, exclude, r -> cid.equals(r.pinnedCid)
                    || r.directPins.contains(cid) || r.resolvedPins.containsValue(cid));
        }

        public boolean isCidPinnedByAny(String peerId, String cid) {
            if (cid == null || cid.isBlank()) return false;
            if (isCidPinnedByOther(peerId, (OwnerKey) null, cid)) return true;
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
            if (legacyOwns(cid)) return true;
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
                    var tx = WalUpdater.parseJournal(Files.readString(journal, StandardCharsets.UTF_8));
                    String stageStr = JsonCodec.asString(tx, "stage");
                    String id = JsonCodec.asString(tx, "packageId");
                    if (id != null && !id.isBlank()) {
                        var rec = state.packages.computeIfAbsent(id, key -> {
                            var pending = new PackageRecord();
                            pending.id = key;
                            pending.name = JsonCodec.asString(tx, "packageName");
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
            JsonCodec.VersionedObject parsed;
            try {
                parsed = JsonCodec.parseObjectWithExactIntField(
                        Files.readString(file, StandardCharsets.UTF_8), "schemaVersion");
            } catch (IOException e) {
                throw new IOException("Corrupt state.json: " + e.getMessage(), e);
            }
            Map<String, Object> root = parsed.object();
            int parsedVersion;
            if (parsed.fieldPresent()) {
                long sv = parsed.exactIntValue();
                if (sv < 1L || sv > STATE_SCHEMA_VERSION) {
                    throw new IOException("Unsupported state.json schemaVersion: " + sv);
                }
                parsedVersion = (int) sv;
            } else {
                parsedVersion = 1;
            }
            if (parsedVersion == 1 && !Collections.disjoint(root.keySet(), V2_ONLY_FIELDS)) {
                throw new IOException(parsed.fieldPresent()
                        ? "Invalid state.json: schemaVersion 1 cannot contain v2 fields"
                        : "Corrupt state.json: missing schemaVersion with v2 fields");
            }
            st.loadedSchemaVersion = parsedVersion;
            if (st.loadedSchemaVersion == 2) {
                st.lastActivePeerId = nonNull(JsonCodec.asString(root, "lastActivePeerId"));
                st.keyExportPendingPeerId = nonNull(JsonCodec.asString(root, "keyExportPendingPeerId"));
                st.lastReconciledEpochMs = number(root, "lastReconciledEpochMs");
                decode(root, "published", st.published, PublishedRecord::fromMap);
                decodeKuboPeers(root, st.kuboPeers);
                decode(root, "legacyUnattributed", st.legacyUnattributed, (key, m) -> LegacyPinRecord.fromMap(m));
                decode(root, "sharedAssets", st.sharedAssets, SharedAssetRecord::fromMap);
            }
            for (var e : root.entrySet()) {
                if (!e.getKey().equals("schemaVersion") && !e.getKey().equals("packages")
                        && !V2_ONLY_FIELDS.contains(e.getKey())) {
                    st.extraFields.put(e.getKey(), e.getValue());
                }
            }
            if (!root.containsKey("packages") || root.get("packages") == null) return st;
            Map<String, Object> pkgs = JsonCodec.asObject(root, "packages");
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
            var records = JsonCodec.asObject(root, "kuboPeers");
            if (records == null) throw new IOException("Corrupt state.json: expected object for kuboPeers");
            for (String key : records.keySet()) {
                var record = JsonCodec.asObject(records, key);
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
            if (!sharedAssets.isEmpty()) {
                root.put("sharedAssets", encode(sharedAssets, SharedAssetRecord::toMap));
            }
            extraFields.forEach(root::putIfAbsent);
            writeAtomicDurable(file, JsonCodec.stringifyPretty(root));
            if (migratingV1) {
                DebugLog.log("state.migrate", "from=1 to=" + STATE_SCHEMA_VERSION
                        + " legacyUnattributed=" + legacyUnattributed.size()
                        + " backupCreated=" + backupCreated);
            }
            loadedSchemaVersion = STATE_SCHEMA_VERSION;
        }
    }
}
