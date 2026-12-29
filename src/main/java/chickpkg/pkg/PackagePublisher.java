package chickpkg.pkg;

import chickpkg.crypto.ChickPkgKeyStore;
import chickpkg.crypto.PackageSigner;
import chickpkg.ipfs.KuboClient;
import chickpkg.ipfs.PathSafety;
import chickpkg.toml.TomlCodec;
import chickpkg.util.DebugLog;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.LocalDate;
import java.time.format.DateTimeFormatter;
import java.util.*;
import java.util.function.Consumer;

public final class PackagePublisher {
    public static final String DEFAULT_MFS_DIR = "/chick-pkg";

    private PackagePublisher() {}

    public enum PublishStage { SIGNING, UPLOADING, MFS_LINKING, IPNS_PUBLISHING }

    @FunctionalInterface
    public interface PublishProgress {
        void onStage(PublishStage stage, int done, int total, long bytes, long totalBytes, String detail);
    }

    public record PublishResult(String id, String name, String version, String cid, String ipnsId,
            boolean ipnsPublished, int fileCount, long totalBytes, String keyName, String mfsPath,
            List<String> warnings) {
        public PublishResult {
            warnings = warnings == null ? List.of() : List.copyOf(warnings);
        }

        public PublishResult(String id, String name, String version, String cid, String ipnsId,
                boolean ipnsPublished, int fileCount, long totalBytes, String keyName, String mfsPath) {
            this(id, name, version, cid, ipnsId, ipnsPublished, fileCount, totalBytes, keyName, mfsPath, List.of());
        }

        public Map<String, Object> toMap() {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("id", id);
            m.put("name", name);
            m.put("version", version);
            m.put("cid", cid);
            m.put("ipnsId", ipnsId);
            m.put("ipnsPublished", ipnsPublished);
            m.put("fileCount", fileCount);
            m.put("totalBytes", totalBytes);
            m.put("keyName", keyName);
            m.put("mfsPath", mfsPath == null ? "" : mfsPath);
            if (!warnings.isEmpty()) m.put("warnings", warnings);
            return m;
        }
    }

    /** Thrown when CID upload & local state succeeded but a later step (e.g. IPNS publish) failed. */
    public static final class PartialPublishException extends IOException {
        private final PublishResult partialResult;

        public PartialPublishException(String message, PublishResult partialResult, Throwable cause) {
            super(message, cause);
            this.partialResult = Objects.requireNonNull(partialResult);
        }

        public PublishResult partialResult() {
            return partialResult;
        }
    }

    /** Reads chick-pkg.toml, or synthesizes defaults from the folder name when it is absent. */
    public static Map<String, Object> readMetadata(Path dir) throws IOException {
        if (!Files.isDirectory(dir)) throw new IOException("Select an existing package folder");
        Path file = PathSafety.resolveContained(dir, ChickPkgToml.FILE_NAME);
        if (!Files.notExists(file)) {
            var meta = ChickPkgToml.parse(Files.readString(file));
            return Map.of("ok", true, "exists", true, "id", meta.id, "name", meta.name,
                    "version", meta.version, "authors", meta.authors, "event", meta.event,
                    "preserve_stagefile", meta.preserveStagefile);
        }

        String base = Objects.toString(dir.toAbsolutePath().normalize().getFileName(), "pack");
        String slug = base.toLowerCase(Locale.ROOT).replaceAll("[^a-z0-9]+", "-").replaceAll("^-|-$", "");
        String id = slug.isEmpty() ? "pack-" + Integer.toHexString(base.hashCode())
                : slug.substring(0, Math.min(64, slug.length())).replaceFirst("-$", "");
        String name;
        try {
            name = PathSafety.validatePackageName(base);
        } catch (IOException invalid) {
            name = id;
        }
        return Map.of("ok", true, "exists", false, "id", id, "name", name,
                "version", LocalDate.now().format(DateTimeFormatter.ofPattern("y-M-d")) + "-r1",
                "authors", List.of(), "event", "", "preserve_stagefile", true);
    }

    public static Path writeMetadataToml(Path packageDir, String id, String name, String version,
            List<String> authors, String event, boolean preserveStagefile) throws IOException {
        if (!Files.isDirectory(packageDir)) throw new IOException("Select an existing package folder");
        if (id == null || id.isBlank() || name == null || name.isBlank() || version == null || version.isBlank())
            throw new IOException("Package ID, name and version are required");
        Path target = PathSafety.resolveContained(packageDir, ChickPkgToml.FILE_NAME);
        String existing = Files.exists(target) ? Files.readString(target, StandardCharsets.UTF_8) : null;
        if (existing != null) {
            Map<String, Object> existingMap = TomlCodec.parse(existing);
            if (existingMap.containsKey("schema")
                    && !Long.valueOf(ChickPkgToml.SCHEMA_VERSION).equals(existingMap.get("schema"))) {
                throw new IOException("Unsupported package schema");
            }
        }
        Map<String, Object> updates = new LinkedHashMap<>();
        updates.put("schema", ChickPkgToml.SCHEMA_VERSION);
        updates.put("id", id);
        updates.put("name", name.trim());
        updates.put("version", version.trim());
        updates.put("authors", authors == null ? List.of() : authors);
        updates.put("event", Objects.requireNonNullElse(event, ""));
        updates.put("preserve_stagefile", preserveStagefile);
        String text = TomlCodec.updateTable(existing, updates,
                List.of(List.of("meta", "authors"), List.of("meta", "event")));
        ChickPkgToml parsed = ChickPkgToml.parse(text);
        if (!parsed.id.equals(id) || !parsed.name.equals(updates.get("name"))
                || !parsed.version.equals(updates.get("version")) || !parsed.authors.equals(updates.get("authors"))
                || !parsed.event.equals(updates.get("event")) || parsed.preserveStagefile != preserveStagefile) {
            throw new IOException("Generated chick-pkg.toml does not match requested metadata");
        }
        ChickPkgConfig.writeAtomicDurable(target, text);
        ChickPkgToml.parse(Files.readString(target, StandardCharsets.UTF_8));
        return target;
    }

    public static PublishResult publish(Path dataDir, Path gameDir, Path packageDir, String keyName,
            boolean publishIpns, String ipnsLifetime, KuboClient.CancellationToken cancel,
            Consumer<String> log) throws IOException {
        return publish(dataDir, gameDir, packageDir, keyName, true, publishIpns, ipnsLifetime, cancel, log);
    }

    public static PublishResult publish(Path dataDir, Path gameDir, Path packageDir, String keyName,
            boolean keepSeedingAndMfs, boolean publishIpns, String ipnsLifetime,
            KuboClient.CancellationToken cancel, Consumer<String> log) throws IOException {
        return publish(dataDir, gameDir, packageDir, keyName, keepSeedingAndMfs, publishIpns, ipnsLifetime,
                null, cancel, log);
    }

    public static PublishResult publish(Path dataDir, Path gameDir, Path packageDir, String keyName,
            boolean keepSeedingAndMfs, boolean publishIpns, String ipnsLifetime,
            PackageService.KeyExportApproval approval,
            KuboClient.CancellationToken cancel, Consumer<String> log) throws IOException {
        return publish(dataDir, gameDir, packageDir, keyName, keepSeedingAndMfs, publishIpns, ipnsLifetime,
                approval, cancel, log, null);
    }

    public static PublishResult publish(Path dataDir, Path gameDir, Path packageDir, String keyName,
            boolean keepSeedingAndMfs, boolean publishIpns, String ipnsLifetime,
            PackageService.KeyExportApproval approval,
            KuboClient.CancellationToken cancel, Consumer<String> log, PublishProgress progress) throws IOException {
        long t0 = DebugLog.isEnabled() ? System.nanoTime() : 0L;
        var token = cancel == null ? new KuboClient.CancellationToken() : cancel;
        Consumer<String> report = log == null ? ignored -> {} : log;
        PublishProgress stage = progress == null ? (s, d, t, b, tb, m) -> {} : progress;
        token.throwIfCancelled();
        var key = ChickPkgKeyStore.loadKey(dataDir, keyName);
        if (dataDir.toRealPath().startsWith(packageDir.toRealPath()))
            throw new IOException("Keep the signing keystore outside the package folder");
        // Fail fast on corrupt state.json or tx.journal before uploading.
        ChickPkgConfig.State.load(dataDir);
        stage.onStage(PublishStage.SIGNING, 0, 0, 0L, 0L, String.valueOf(packageDir.getFileName()));
        report.accept("Signing " + packageDir.getFileName());
        var signature = PackageSigner.signLocalPackage(packageDir, key);
        token.throwIfCancelled();
        var scan = BgaClassifier.scanLocalPackage(packageDir);
        if (!signature.filesDigest().equals(PackageSigner.computeFilesDigest(scan.files())))
            throw new IOException("Package changed while signing");
        var paths = new ArrayList<>(scan.files().keySet());
        paths.add(PackageSigner.SIG_FILE_NAME);
        Collections.sort(paths);
        long totalBytes = Files.size(PathSafety.resolveContained(packageDir, PackageSigner.SIG_FILE_NAME));
        for (var entry : scan.files().values()) {
            totalBytes += entry.fileSize();
        }
        final long finalTotalBytes = totalBytes;
        stage.onStage(PublishStage.UPLOADING, 0, paths.size(), 0L, finalTotalBytes, "");
        report.accept("Uploading " + paths.size() + " files (" + totalBytes + " bytes)");
        var cfg = ChickPkgConfig.load(dataDir);
        try (var kubo = new PackageService(dataDir, gameDir).openKubo(cfg)) {
            String cid = kubo.addDirectory(packageDir, paths, keepSeedingAndMfs, token,
                    (index, path) -> report.accept(index + " " + path),
                    (fileIdx, totalFiles, sent, path) -> stage.onStage(
                            PublishStage.UPLOADING, fileIdx, totalFiles, sent, finalTotalBytes, path));
            var afterScan = BgaClassifier.scanLocalPackage(packageDir);
            if (!signature.filesDigest().equals(PackageSigner.computeFilesDigest(afterScan.files()))) {
                throw new IOException("Package changed while uploading");
            }
            report.accept("CID " + cid);
            var meta = scan.metadata();
            String ipnsId = key.ipnsId();
            String mfsPath = "";
            List<String> warnings = new ArrayList<>();

            // Persist CID, pins, and MFS BEFORE IPNS publish so an IPNS failure never loses the uploaded CID.
            stage.onStage(PublishStage.MFS_LINKING, paths.size(), paths.size(), finalTotalBytes, finalTotalBytes, cid);
            ChickPkgConfig.State prePublishState;
            try (var lock = ChickPkgConfig.acquireMetadataLock(
                    dataDir, chickpkg.util.AtomicFiles.DEFAULT_METADATA_LOCK_TIMEOUT_MS, token)) {
                ChickPkgConfig.State.load(dataDir);
                prePublishState = ChickPkgConfig.State.loadSnapshot(dataDir);
            }
            String peerId = kubo.tryPeerId().orElse("");
            var pub = new ChickPkgConfig.State.PublishedRecord();
            pub.id = meta.id;
            pub.name = meta.name;
            pub.version = meta.version;
            pub.localDir = packageDir.toAbsolutePath().normalize().toString();
            pub.cid = cid;
            pub.keyName = key.name();
            pub.ipnsId = ipnsId;
            pub.ipnsPublished = false;
            pub.publishedAtEpochMs = System.currentTimeMillis();
            ChickPkgConfig.State.PeerPinRecord updatedPins = null;
            if (!peerId.isBlank()) {
                var owner = new ChickPkgConfig.State.OwnerKey(ChickPkgConfig.State.OwnerKind.PUBLISHED, meta.id);
                var peer = prePublishState.peerState(peerId);
                var pins = peer.published.computeIfAbsent(meta.id, k -> new ChickPkgConfig.State.PeerPinRecord());
                // Diff previous published pin against the new CID under OwnerKey(PUBLISHED, id).
                try {
                    PinOwnership.replacePins(kubo, prePublishState, peerId, owner, pins,
                            keepSeedingAndMfs ? cid : "", Set.of(), keepSeedingAndMfs, token);
                } catch (IOException e) {
                    String w = "Previous pin cleanup skipped: " + e.getMessage();
                    warnings.add(w);
                    report.accept(w);
                    pins.pinnedCid = keepSeedingAndMfs ? cid : "";
                    pins.directPins.clear();
                }
                if (keepSeedingAndMfs) {
                    String path = DEFAULT_MFS_DIR + "/pub/" + meta.id;
                    try {
                        String expected = path.equals(pins.mfsPath) ? pins.mfsCid : "";
                        if (!prePublishState.isMfsPathUsedByOther(peerId, owner, path)
                                && PinOwnership.safeMfsLink(kubo, path, expected, cid)) {
                            pins.mfsPath = path;
                            pins.mfsCid = cid;
                            mfsPath = path;
                            report.accept("MFS " + path);
                        } else {
                            pins.mfsPath = path;
                            pins.mfsCid = "";
                            String w = "DRIFT_MFS: refused to replace " + path;
                            warnings.add(w);
                            report.accept(w);
                        }
                    } catch (IOException e) {
                        String w = "MFS skipped: " + e.getMessage();
                        warnings.add(w);
                        report.accept(w);
                    }
                } else if (!pins.mfsPath.isBlank()) {
                    try {
                        if (!PinOwnership.removeLink(kubo, prePublishState, peerId, owner, pins)) {
                            String w = "DRIFT_MFS: refused to remove " + pins.mfsPath;
                            warnings.add(w);
                            report.accept(w);
                        }
                    } catch (IOException e) {
                        String w = "MFS removal skipped: " + e.getMessage();
                        warnings.add(w);
                        report.accept(w);
                    }
                }
                updatedPins = ChickPkgConfig.State.PeerPinRecord.fromMap(pins.toMap());
            }
            final ChickPkgConfig.State.PeerPinRecord finalPins = updatedPins;
            try (var lock = ChickPkgConfig.acquireMetadataLock(
                    dataDir, chickpkg.util.AtomicFiles.DEFAULT_METADATA_LOCK_TIMEOUT_MS, token)) {
                ChickPkgConfig.State.load(dataDir);
                var state = ChickPkgConfig.State.loadSnapshot(dataDir);
                state.published.put(meta.id, pub);
                if (!peerId.isBlank()) {
                    if (state.lastActivePeerId.isBlank()) {
                        state.lastActivePeerId = peerId;
                    }
                    if (finalPins != null) {
                        state.peerState(peerId).published.put(meta.id, finalPins);
                    }
                }
                state.save(dataDir);
            }

            var partial = new PublishResult(meta.id, meta.name, meta.version, cid, ipnsId, false,
                    paths.size(), totalBytes, key.name(), mfsPath, warnings);
            if (!publishIpns) {
                DebugLog.logElapsed("publish.done", t0, "id=" + meta.id + " cid=" + cid
                        + " files=" + paths.size() + " bytes=" + totalBytes
                        + " ipns=false mfs=" + mfsPath + " warnings=" + warnings.size());
                return partial;
            }

            stage.onStage(PublishStage.IPNS_PUBLISHING, paths.size(), paths.size(), finalTotalBytes, finalTotalBytes, key.name());
            try {
                ipnsId = publishIpnsWithKubo(dataDir, cfg, kubo, meta.id, cid, key, ipnsLifetime, approval, token);
                report.accept("IPNS " + ipnsId);
            } catch (IOException e) {
                DebugLog.logElapsed("publish.partial", t0, "id=" + meta.id + " cid=" + cid
                        + " stage=IPNS_PUBLISHING err=" + e.getClass().getSimpleName() + ":" + e.getMessage());
                throw new PartialPublishException(
                        "IPNS publish failed (CID already uploaded: " + cid + "): " + e.getMessage(), partial, e);
            }
            var full = new PublishResult(meta.id, meta.name, meta.version, cid, ipnsId, true,
                    paths.size(), totalBytes, key.name(), mfsPath, warnings);
            DebugLog.logElapsed("publish.done", t0, "id=" + meta.id + " cid=" + cid
                    + " files=" + paths.size() + " bytes=" + totalBytes
                    + " ipns=true mfs=" + mfsPath + " warnings=" + warnings.size());
            return full;
        }
    }

    /** Publishes an already-uploaded CID to IPNS without re-uploading package files. */
    public static String publishIpnsOnly(Path dataDir, Path gameDir, String packageId, String cid, String keyName,
            String ipnsLifetime, PackageService.KeyExportApproval approval,
            KuboClient.CancellationToken cancel, Consumer<String> log) throws IOException {
        long t0 = DebugLog.isEnabled() ? System.nanoTime() : 0L;
        if (!KuboClient.isValidCid(cid)) throw new IOException("Invalid CID for IPNS publish: " + cid);
        var token = cancel == null ? new KuboClient.CancellationToken() : cancel;
        Consumer<String> report = log == null ? ignored -> {} : log;
        token.throwIfCancelled();
        var key = ChickPkgKeyStore.loadKey(dataDir, keyName);
        var cfg = ChickPkgConfig.load(dataDir);
        // Prevent a stale Retry IPNS action from rolling IPNS back to an older CID.
        var preState = ChickPkgConfig.State.load(dataDir);
        if (packageId != null && !packageId.isBlank()) {
            var currentPub = preState.published.get(packageId);
            if (currentPub != null && !currentPub.cid.isBlank() && !cid.equals(currentPub.cid)) {
                throw new IOException("Refusing stale IPNS publish: latest published CID for '" + packageId
                        + "' is " + currentPub.cid + ", not " + cid);
            }
            if (currentPub != null && !currentPub.keyName.isBlank() && !key.name().equals(currentPub.keyName)) {
                throw new IOException("Refusing IPNS publish with mismatched key '" + key.name()
                        + "' (expected '" + currentPub.keyName + "')");
            }
        }
        try (var kubo = new PackageService(dataDir, gameDir).openKubo(cfg)) {
            String ipnsId = publishIpnsWithKubo(dataDir, cfg, kubo, packageId, cid, key, ipnsLifetime, approval, token);
            report.accept("IPNS " + ipnsId);
            DebugLog.logElapsed("publish.ipns_only", t0, "id=" + Objects.toString(packageId, "")
                    + " cid=" + cid + " ipns=" + ipnsId);
            return ipnsId;
        } catch (IOException e) {
            DebugLog.logError("publish.ipns_only id=" + Objects.toString(packageId, "") + " cid=" + cid, t0, e);
            throw e;
        }
    }

    private static String publishIpnsWithKubo(Path dataDir, ChickPkgConfig cfg, KuboClient kubo,
            String packageId, String cid, ChickPkgKeyStore.KeyRecord key, String ipnsLifetime,
            PackageService.KeyExportApproval approval, KuboClient.CancellationToken token) throws IOException {
        token.throwIfCancelled();
        String ipnsId = key.ipnsId();
        String existing = kubo.keyList().get(key.name());
        if (existing != null && !ipnsId.equals(existing)) {
            throw new IOException("Kubo already has a different key named '" + key.name() + "'");
        }
        String confirmedPeer = "";
        if (existing == null) {
            token.throwIfCancelled();
            var currentState = ChickPkgConfig.State.loadSnapshot(dataDir);
            confirmedPeer = PackageService.verifyKeyExportTarget(kubo, cfg, currentState, approval);
            String imported = kubo.keyImportPkcs8Pem(key.name(), ChickPkgKeyStore.toPkcs8Pem(key));
            if (!ipnsId.equals(imported)) throw new IOException("Imported Kubo key ID mismatch");
        }
        token.throwIfCancelled();
        String lifetime = ipnsLifetime == null || ipnsLifetime.isBlank() ? "8760h" : ipnsLifetime;
        ipnsId = kubo.namePublish(cid, key.name(), lifetime);
        try (var lock = ChickPkgConfig.acquireMetadataLock(
                dataDir, chickpkg.util.AtomicFiles.DEFAULT_METADATA_LOCK_TIMEOUT_MS, token)) {
            ChickPkgConfig.State.load(dataDir);
            var state = ChickPkgConfig.State.loadSnapshot(dataDir);
            var pub = packageId == null ? null : state.published.get(packageId);
            if (pub != null && cid.equals(pub.cid)) {
                pub.ipnsId = ipnsId;
                pub.ipnsPublished = true;
            }
            if (!confirmedPeer.isBlank()) {
                state.lastActivePeerId = confirmedPeer;
                if (confirmedPeer.equals(state.keyExportPendingPeerId)) state.keyExportPendingPeerId = "";
            }
            state.save(dataDir);
        }
        return ipnsId;
    }

    public static void addCidSubscription(Path dataDir, String id, String name, String address) throws IOException {
        if (!"cid".equals(KuboClient.parseAddress(address).kind())) throw new IOException("Expected a CID");
        if (id == null || id.isBlank()) throw new IOException("Missing subscription ID");
        try (var lock = ChickPkgConfig.acquireMetadataLock(dataDir)) {
            var cfg = ChickPkgConfig.load(dataDir);
            var sub = new ChickPkgConfig.Subscription(id.trim(), PathSafety.validatePackageName(name),
                    address.trim(), true);
            cfg.subscriptions.removeIf(old -> old.id().equals(sub.id()));
            cfg.subscriptions.add(sub);
            ChickPkgConfig.fromMap(cfg.toMap(null));
            cfg.saveLocked(dataDir);
        }
    }
}
