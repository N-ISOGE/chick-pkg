package chickpkg.pkg;

import chickpkg.crypto.ChickPkgKeyStore;
import chickpkg.crypto.PackageSigner;
import chickpkg.crypto.PublisherProfileMeta;
import chickpkg.ipfs.KuboClient;
import chickpkg.ipfs.PathSafety;
import chickpkg.toml.TomlCodec;
import chickpkg.util.AtomicFiles;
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

    public enum PublishState { UNPUBLISHED, UPLOADING, CID_COMMITTED, PUBLISHED_CID, PARTIAL_CID_ONLY, PUBLISHED_IPNS }
    public enum PublishOutcomeReason { OK, CANCELLED, REMOTE_OUTCOME_UNKNOWN, FAILED }

    public enum PublishStage { SIGNING, UPLOADING, MFS_LINKING, IPNS_PUBLISHING }

    @FunctionalInterface
    public interface PublishProgress {
        void onStage(PublishStage stage, int done, int total, long bytes, long totalBytes, String detail);

        /** The CID is durable and callers can offer an independent IPNS retry. */
        default void onCidCommitted(PublishResult result) {}

        /** Structured progress/warning event for localized UIs. */
        default void onMessage(LocalizedMessage message) {}
    }

    public record PublishResult(String id, String name, String version, String cid, String ipnsId,
            boolean ipnsPublished, int fileCount, long totalBytes, String keyName, String mfsPath,
            List<String> warnings, String keyId, String signerIpnsId, String ipnsKeyId, String ipnsKeyName,
            List<LocalizedMessage> warningMessages) {
        public PublishResult {
            ipnsId = ipnsId == null ? "" : ipnsId;
            warnings = warnings == null ? List.of() : List.copyOf(warnings);
            keyId = keyId == null ? "" : keyId;
            signerIpnsId = signerIpnsId == null ? "" : signerIpnsId;
            ipnsKeyId = ipnsKeyId == null ? "" : ipnsKeyId;
            ipnsKeyName = ipnsKeyName == null ? "" : ipnsKeyName;
            warningMessages = warningMessages == null ? List.of() : List.copyOf(warningMessages);
        }

        public PublishResult(String id, String name, String version, String cid, String ipnsId,
                boolean ipnsPublished, int fileCount, long totalBytes, String keyName, String mfsPath,
                List<String> warnings, String keyId, String signerIpnsId, String ipnsKeyId, String ipnsKeyName) {
            this(id, name, version, cid, ipnsId, ipnsPublished, fileCount, totalBytes, keyName, mfsPath,
                    warnings, keyId, signerIpnsId, ipnsKeyId, ipnsKeyName, List.of());
        }

        public PublishResult(String id, String name, String version, String cid, String ipnsId,
                boolean ipnsPublished, int fileCount, long totalBytes, String keyName, String mfsPath,
                List<String> warnings) {
            this(id, name, version, cid, ipnsId, ipnsPublished, fileCount, totalBytes, keyName, mfsPath,
                    warnings, "", "", "", "", List.of());
        }

        public PublishResult(String id, String name, String version, String cid, String ipnsId,
                boolean ipnsPublished, int fileCount, long totalBytes, String keyName, String mfsPath) {
            this(id, name, version, cid, ipnsId, ipnsPublished, fileCount, totalBytes, keyName, mfsPath,
                    List.of(), "", "", "", "", List.of());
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
            if (!keyId.isBlank()) m.put("keyId", keyId);
            if (!signerIpnsId.isBlank()) m.put("signerIpnsId", signerIpnsId);
            if (!ipnsKeyId.isBlank()) m.put("ipnsKeyId", ipnsKeyId);
            if (!ipnsKeyName.isBlank()) m.put("ipnsKeyName", ipnsKeyName);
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

        public PublishOutcomeReason reason() {
            if (getCause() instanceof KuboClient.CancelledException) return PublishOutcomeReason.CANCELLED;
            if (getCause() instanceof KuboClient.RemoteOutcomeUnknownException) return PublishOutcomeReason.REMOTE_OUTCOME_UNKNOWN;
            return PublishOutcomeReason.FAILED;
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
            String source = Files.readString(file);
            var meta = ChickPkgToml.parse(source);
            return Map.of("ok", true, "exists", true, "id", meta.id, "name", meta.name,
                    "version", meta.version, "authors", meta.authors, "event", meta.event,
                    "preserve_stagefile", meta.preserveStagefile, "absorb_nested", meta.absorbNested,
                    "source_sha256", ThreeWayDiff.sha256OfText(source));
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
                "authors", List.of(), "event", "", "preserve_stagefile", true, "absorb_nested", false, "source_sha256", "");
    }

    public static Path writeMetadataToml(Path packageDir, String id, String name, String version,
            List<String> authors, String event, boolean preserveStagefile) throws IOException {
        return updateMetadata(packageDir, id, name, version, authors, event, preserveStagefile, null, null);
    }

    public static Path writeMetadataToml(Path packageDir, String id, String name, String version,
            List<String> authors, String event, boolean preserveStagefile, boolean absorbNested) throws IOException {
        return writeMetadataToml(packageDir, id, name, version, authors, event, preserveStagefile, absorbNested, null);
    }

    public static Path writeMetadataToml(Path packageDir, String id, String name, String version,
            List<String> authors, String event, boolean preserveStagefile, boolean absorbNested,
            String expectedSourceSha256) throws IOException {
        return updateMetadata(packageDir, id, name, version, authors, event, preserveStagefile, absorbNested, expectedSourceSha256);
    }

    private static synchronized Path updateMetadata(Path packageDir, String id, String name, String version,
            List<String> authors, String event, boolean preserveStagefile, Boolean absorbNested,
            String expectedSourceSha256) throws IOException {
        if (!Files.isDirectory(packageDir)) throw new IOException("Select an existing package folder");
        if (id == null || id.isBlank() || name == null || name.isBlank() || version == null || version.isBlank())
            throw new IOException("Package ID, name and version are required");
        Path target = PathSafety.resolveContained(packageDir, ChickPkgToml.FILE_NAME);
        String existing = Files.exists(target) ? Files.readString(target, StandardCharsets.UTF_8) : null;
        String sourceHash = existing == null ? "" : ThreeWayDiff.sha256OfText(existing);
        if (expectedSourceSha256 != null && !expectedSourceSha256.equals(sourceHash))
            throw new IOException("Metadata changed since it was loaded");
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
        var removals = new ArrayList<>(List.of(List.of("meta", "authors"), List.of("meta", "event")));
        if (event == null || event.isBlank()) removals.add(List.of("event"));
        else updates.put("event", event);
        updates.put("preserve_stagefile", preserveStagefile);
        if (absorbNested != null) updates.put("absorb_nested", absorbNested);
        String text = TomlCodec.updateTable(existing, updates, removals);
        ChickPkgToml parsed = ChickPkgToml.parse(text);
        if (!parsed.id.equals(id) || !parsed.name.equals(updates.get("name"))
                || !parsed.version.equals(updates.get("version")) || !parsed.authors.equals(updates.get("authors"))
                || !parsed.event.equals(updates.getOrDefault("event", "")) || parsed.preserveStagefile != preserveStagefile
                || (absorbNested != null && parsed.absorbNested != absorbNested)) {
            throw new IOException("Generated chick-pkg.toml does not match requested metadata");
        }
        if (!sourceHash.equals(Files.notExists(target) ? "" : ThreeWayDiff.sha256OfFile(target)))
            throw new IOException("Metadata changed while saving");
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
        return publish(dataDir, gameDir, packageDir, keyName, keepSeedingAndMfs, publishIpns, ipnsLifetime,
                approval, cancel, log, progress, false);
    }

    public static PublishResult publish(Path dataDir, Path gameDir, Path packageDir, String keyName,
            boolean keepSeedingAndMfs, boolean publishIpns, String ipnsLifetime,
            PackageService.KeyExportApproval approval, KuboClient.CancellationToken cancel,
            Consumer<String> log, PublishProgress progress, boolean allowRepublishOverwrite) throws IOException {
        return publish(dataDir, gameDir, packageDir, keyName, null, keepSeedingAndMfs, publishIpns, ipnsLifetime,
                approval, cancel, log, progress, allowRepublishOverwrite);
    }

    public static PublishResult publish(Path dataDir, Path gameDir, Path packageDir,
            String publisherKeyRef, String ipnsKeyRef,
            boolean keepSeedingAndMfs, boolean publishIpns, String ipnsLifetime,
            PackageService.KeyExportApproval approval, KuboClient.CancellationToken cancel,
            Consumer<String> log, PublishProgress progress, boolean allowRepublishOverwrite) throws IOException {
        long t0 = DebugLog.isEnabled() ? System.nanoTime() : 0L;
        var token = cancel == null ? new KuboClient.CancellationToken() : cancel;
        Consumer<String> report = log == null ? ignored -> {} : log;
        PublishProgress stage = progress == null ? (s, d, t, b, tb, m) -> {} : progress;
        token.throwIfCancelled();
        var publisherKey = ChickPkgKeyStore.loadKey(dataDir, publisherKeyRef);
        if (publisherKey.keyScope() != ChickPkgToml.KeyScope.publisher) {
            throw new IOException(ChickPkgKeyStore.ERR_SIGNING_REQUIRES_PUBLISHER);
        }
        ChickPkgKeyStore.KeyRecord ipnsKey = null;
        String requestedDelegatedIpns = "";
        if (publishIpns) {
            if (ipnsKeyRef == null || ipnsKeyRef.isBlank()) {
                throw new IOException("IPNS publishing requires a package key (--ipns-key)");
            }
            ipnsKey = ChickPkgKeyStore.loadKey(dataDir, ipnsKeyRef);
            if (ipnsKey.keyScope() != ChickPkgToml.KeyScope.package_scope) {
                throw new IOException("IPNS publishing requires a package key");
            }
            requestedDelegatedIpns = ipnsKey.ipnsId();
        }
        var initial = ChickPkgConfig.State.load(dataDir);
        String dirName = String.valueOf(packageDir.getFileName());
        stage.onStage(PublishStage.SIGNING, 0, 0, 0L, 0L, dirName);
        String signingMsg = "Signing " + dirName;
        stage.onMessage(LocalizedMessage.of("msg.publish.signing", signingMsg, dirName));
        report.accept(signingMsg);
        var scan = BgaClassifier.scanLocalPackage(packageDir, dataDir);
        var meta = scan.metadata();
        if (meta.hasUnresolvedSubpackages()) throw new IOException("Cannot publish unresolved subpackages");
        if (ipnsKey != null && !ipnsKey.boundPackageId().isBlank() && !meta.id.equals(ipnsKey.boundPackageId())) {
            throw new IOException("Key already bound to " + ipnsKey.boundPackageId());
        }
        var previous = initial.published.get(meta.id);
        checkRepublish(previous, publisherKey, ipnsKey, packageDir, allowRepublishOverwrite);
        if (ipnsKey != null && ipnsKey.boundPackageId().isBlank()) {
            var bound = ChickPkgKeyStore.bindPackageId(dataDir, ipnsKey.keyId(), meta.id);
            if (!ipnsKey.ipnsId().equals(bound.ipnsId())) throw new IOException("Keystore key changed");
            ipnsKey = bound;
        }
        String indexText = ChickPkgIndex.fromScan(scan, packageDir).toJson();
        int indexBytes = indexText.getBytes(StandardCharsets.UTF_8).length;
        if (indexBytes > KuboClient.MAX_MANIFEST_BYTES) throw new IOException("Package index exceeds size limit");
        AtomicFiles.writeAtomicDurable(PathSafety.resolveContained(packageDir, ChickPkgIndex.FILE_NAME), indexText);
        long lastSigned = previous == null ? 0L : previous.signedAtEpochMs;
        var signature = PackageSigner.canReuseExistingSignature(packageDir, scan, publisherKey, requestedDelegatedIpns);
        if (signature == null || signature.signedAtEpochMs() < lastSigned
                || (signature.signedAtEpochMs() == lastSigned && !signature.filesDigest().equals(previous.publishedFilesDigest))) {
            signature = PackageSigner.signLocalPackage(packageDir, dataDir, publisherKey, lastSigned, requestedDelegatedIpns);
        }
        token.throwIfCancelled();
        String signatureText = Files.readString(PathSafety.resolveContained(packageDir, PackageSigner.SIG_FILE_NAME));
        if (!signature.equals(PackageSigner.parseEnvelope(signatureText))
                || !signature.filesDigest().equals(PackageSigner.computeFilesDigest(scan.files())))
            throw new IOException("Package changed while signing");
        var paths = new ArrayList<>(scan.files().keySet());
        paths.add(ChickPkgIndex.FILE_NAME);
        paths.add(PackageSigner.SIG_FILE_NAME);
        Collections.sort(paths);
        long totalBytes = (long) indexBytes + signatureText.getBytes(StandardCharsets.UTF_8).length;
        for (var entry : scan.files().values()) {
            totalBytes += entry.fileSize();
        }
        final long finalTotalBytes = totalBytes;
        var cfg = ChickPkgConfig.load(dataDir);
        try (var kubo = new PackageService(dataDir, gameDir).openKubo(cfg)) {
            String expectedPeer = keepSeedingAndMfs ? kubo.tryPeerId().orElse("") : "";
            if (keepSeedingAndMfs && expectedPeer.isBlank())
                throw new IOException("Cannot identify Kubo peer for pin ownership");
            stage.onStage(PublishStage.UPLOADING, 0, paths.size(), 0L, finalTotalBytes, "");
            String uploadMsg = "Uploading " + paths.size() + " files (" + totalBytes + " bytes)";
            stage.onMessage(LocalizedMessage.of("msg.publish.uploading", uploadMsg, paths.size(), totalBytes));
            report.accept(uploadMsg);
            var upload = kubo.addDirectoryMeasured(packageDir, paths, false, token,
                    (index, path) -> report.accept(index + " " + path),
                    (fileIdx, totalFiles, sent, path) -> stage.onStage(
                            PublishStage.UPLOADING, fileIdx, totalFiles, sent, finalTotalBytes, path));
            String cid = upload.cid();
            if (!KuboClient.isValidCid(cid)) throw new IOException("Invalid uploaded CID");
            // The scan digest already matches the envelope. Require every streamed byte count and hash to match it.
            for (var file : scan.files().values()) {
                if (!file.sha256().equals(upload.streamedDigests().get(file.path()))
                        || !Objects.equals(file.fileSize(), upload.streamedSizes().get(file.path())))
                    throw new IOException("Package changed while uploading: " + file.path());
            }
            if (!ThreeWayDiff.sha256OfText(signatureText).equals(upload.streamedDigests().get(PackageSigner.SIG_FILE_NAME)))
                throw new IOException("Signature changed while uploading");
            if (!ThreeWayDiff.sha256OfText(indexText).equals(upload.streamedDigests().get(ChickPkgIndex.FILE_NAME))
                    || !Objects.equals((long) indexBytes, upload.streamedSizes().get(ChickPkgIndex.FILE_NAME)))
                throw new IOException("Index changed while uploading");
            String cidMsg = "CID " + cid;
            stage.onMessage(LocalizedMessage.of("msg.publish.cid", cidMsg, cid));
            report.accept(cidMsg);
            String ipnsId = requestedDelegatedIpns;
            String ipnsKeyId = ipnsKey == null ? "" : ipnsKey.keyId();
            String ipnsKeyName = ipnsKey == null ? "" : ipnsKey.kuboKeyName();
            String mfsPath = "";
            List<String> warnings = new ArrayList<>();
            List<LocalizedMessage> warningMessages = new ArrayList<>();

            // Persist CID, pins, and MFS BEFORE IPNS publish so an IPNS failure never loses the uploaded CID.
            stage.onStage(PublishStage.MFS_LINKING, paths.size(), paths.size(), finalTotalBytes, finalTotalBytes, cid);
            try (var lock = AtomicFiles.acquireDataLock(dataDir, AtomicFiles.DEFAULT_LOCK_WAIT_MS, token::isCancelled)) {
                ChickPkgConfig.State.load(dataDir);
                var state = ChickPkgConfig.State.loadSnapshot(dataDir);
                var latest = state.published.get(meta.id);
                checkRepublish(latest, publisherKey, ipnsKey, packageDir, allowRepublishOverwrite);
                if (latest != null && (latest.signedAtEpochMs > signature.signedAtEpochMs()
                        || (latest.signedAtEpochMs == signature.signedAtEpochMs()
                            && !latest.publishedFilesDigest.equals(signature.filesDigest()))))
                    throw new IOException("A newer publication was committed during upload");
                token.throwIfCancelled();
                String peerId = kubo.tryPeerId().orElse("");
                if (keepSeedingAndMfs && !expectedPeer.equals(peerId))
                    throw new IOException("Kubo peer changed during upload");
                var pub = latest == null ? new ChickPkgConfig.State.PublishedRecord() : latest;
                pub.id = meta.id;
                pub.name = meta.name;
                pub.version = meta.version;
                pub.localDir = packageDir.toAbsolutePath().normalize().toString();
                pub.cid = cid;
                pub.keyId = publisherKey.keyId();
                pub.keyName = publisherKey.displayName();
                pub.signerIpnsId = publisherKey.ipnsId();
                pub.lastSignerIpnsId = pub.signerIpnsId;
                // Preserve the previous pointer even when upgrading during a CID-only upload.
                if (pub.lastPublishedIpnsId.isBlank()) pub.lastPublishedIpnsId = pub.ipnsId;
                pub.ipnsKeyId = ipnsKeyId;
                pub.ipnsKeyName = ipnsKeyName;
                pub.ipnsId = ipnsId;
                pub.ipnsPublished = false;
                pub.publishedAtEpochMs = System.currentTimeMillis();
                pub.publishedFilesDigest = signature.filesDigest();
                pub.signedAtEpochMs = signature.signedAtEpochMs();
                pub.cidProfile = "kubo-v0-rawleaves-cidv1-1m";
                state.published.put(meta.id, pub);
                if (peerId.isBlank()) state.save(dataDir);
                else mfsPath = commitPins(dataDir, kubo, state, peerId, pub, keepSeedingAndMfs, token, warnings, warningMessages);
            }
            if (!mfsPath.isBlank()) {
                String mfsMsg = "MFS " + mfsPath;
                stage.onMessage(LocalizedMessage.of("msg.publish.mfs", mfsMsg, mfsPath));
                report.accept(mfsMsg);
            }
            warningMessages.forEach(stage::onMessage);
            warnings.forEach(report);

            var partial = new PublishResult(meta.id, meta.name, meta.version, cid, ipnsId, false,
                    paths.size(), totalBytes, publisherKey.displayName(), mfsPath, warnings,
                    publisherKey.keyId(), publisherKey.ipnsId(), ipnsKeyId, ipnsKeyName, warningMessages);
            stage.onCidCommitted(partial);
            String committedMsg = "CID_COMMITTED " + cid;
            stage.onMessage(LocalizedMessage.of("msg.publish.cidCommitted", committedMsg, cid));
            report.accept(committedMsg);
            if (!publishIpns) {
                DebugLog.logElapsed("publish.done", t0, "id=" + meta.id + " cid=" + cid
                        + " files=" + paths.size() + " bytes=" + totalBytes
                        + " ipns=false mfs=" + mfsPath + " warnings=" + warnings.size());
                return partial;
            }

            stage.onStage(PublishStage.IPNS_PUBLISHING, paths.size(), paths.size(), finalTotalBytes, finalTotalBytes,
                    ipnsKey.kuboKeyName());
            try {
                if (!publishIpnsWithKubo(dataDir, cfg, kubo, meta.id, cid, ipnsKey, ipnsLifetime, approval, token)) {
                    String warning = "IPNS_STALE: publication changed during name/publish for " + meta.id;
                    LocalizedMessage staleMsg = LocalizedMessage.of("msg.publish.ipnsStale", warning, meta.id);
                    stage.onMessage(staleMsg);
                    report.accept(warning);
                    warnings.add(warning);
                    warningMessages.add(staleMsg);
                    return new PublishResult(meta.id, meta.name, meta.version, cid, ipnsId, false,
                            paths.size(), totalBytes, publisherKey.displayName(), mfsPath, warnings,
                            publisherKey.keyId(), publisherKey.ipnsId(), ipnsKeyId, ipnsKeyName, warningMessages);
                }
                String ipnsMsg = "IPNS " + ipnsId;
                stage.onMessage(LocalizedMessage.of("msg.publish.ipns", ipnsMsg, ipnsId));
                report.accept(ipnsMsg);
            } catch (IOException e) {
                DebugLog.logElapsed("publish.partial", t0, "id=" + meta.id + " cid=" + cid
                        + " stage=IPNS_PUBLISHING err=" + e.getClass().getSimpleName() + ":" + e.getMessage());
                throw new PartialPublishException(
                        "IPNS publish failed (CID already uploaded: " + cid + "): " + e.getMessage(), partial, e);
            }
            var full = new PublishResult(meta.id, meta.name, meta.version, cid, ipnsId, true,
                    paths.size(), totalBytes, publisherKey.displayName(), mfsPath, warnings,
                    publisherKey.keyId(), publisherKey.ipnsId(), ipnsKeyId, ipnsKeyName, warningMessages);
            DebugLog.logElapsed("publish.done", t0, "id=" + meta.id + " cid=" + cid
                    + " files=" + paths.size() + " bytes=" + totalBytes
                    + " ipns=true mfs=" + mfsPath + " warnings=" + warnings.size());
            return full;
        }
    }

    private static void checkRepublish(ChickPkgConfig.State.PublishedRecord old,
            ChickPkgKeyStore.KeyRecord publisherKey, ChickPkgKeyStore.KeyRecord ipnsKey,
            Path dir, boolean allowChange) throws IOException {
        if (old == null || allowChange) return;
        boolean dirChanged = !dir.toAbsolutePath().normalize()
                .equals(Path.of(old.localDir).toAbsolutePath().normalize());
        String previousKey = old.keyId.isBlank() ? old.keyName : old.keyId;
        boolean publisherChanged = !previousKey.isBlank() && !publisherKey.keyId().equals(previousKey)
                || !old.signerIpnsId.isBlank() && !publisherKey.ipnsId().equals(old.signerIpnsId)
                || !old.lastSignerIpnsId.isBlank() && !publisherKey.ipnsId().equals(old.lastSignerIpnsId);
        // A pending pointer also needs protection before the first successful name/publish.
        String previousPointerKey = old.ipnsKeyId.isBlank() ? old.ipnsKeyName : old.ipnsKeyId;
        boolean ipnsKeyChanged = ipnsKey != null && (
                !old.lastPublishedIpnsId.isBlank() && !ipnsKey.ipnsId().equals(old.lastPublishedIpnsId)
                || !old.ipnsId.isBlank() && !ipnsKey.ipnsId().equals(old.ipnsId)
                || !old.ipnsId.isBlank() && !previousPointerKey.isBlank()
                    && !ipnsKey.keyId().equals(previousPointerKey) && !ipnsKey.kuboKeyName().equals(previousPointerKey));
        if (dirChanged || publisherChanged || ipnsKeyChanged) {
            throw new IOException("Changing publication key or folder requires --allow-republish-change");
        }
    }

    /** Called under the data lock. Compensate failed commits without removing pre-existing or shared pins. */
    private static String commitPins(Path dataDir, KuboClient kubo, ChickPkgConfig.State state, String peerId,
            ChickPkgConfig.State.PublishedRecord pub, boolean keep, KuboClient.CancellationToken token,
            List<String> warnings, List<LocalizedMessage> warningMessages) throws IOException {
        if (state.lastActivePeerId.isBlank()) state.lastActivePeerId = peerId;
        var owner = new ChickPkgConfig.State.OwnerKey(ChickPkgConfig.State.OwnerKind.PUBLISHED, pub.id);
        var pins = state.peerState(peerId).published.computeIfAbsent(pub.id, k -> new ChickPkgConfig.State.PeerPinRecord());
        String oldPin = pins.pinnedCid;
        String oldPath = pins.mfsPath;
        String oldLink = pins.mfsCid;
        String path = DEFAULT_MFS_DIR + "/pub/" + pub.id;
        boolean newPin = keep && !pub.cid.equals(oldPin) && !state.isCidPinnedByOther(peerId, owner, pub.cid);
        var prior = newPin ? kubo.pinType(pub.cid) : KuboClient.PinKind.RECURSIVE;
        token.throwIfCancelled();
        try {
            int beforeWarnings = warnings.size();
            PinOwnership.replacePins(kubo, state, peerId, owner, pins, keep ? pub.cid : "", Set.of(), token, warnings);
            for (int i = beforeWarnings; i < warnings.size(); i++) {
                warningMessages.add(LocalizedMessage.fallbackOnly(warnings.get(i)));
            }
            if (keep) {
                String expected = path.equals(oldPath) ? oldLink : "";
                if (!state.isMfsPathUsedByOther(peerId, owner, path)
                        && PinOwnership.safeMfsLink(kubo, path, expected, pub.cid)) {
                    pins.mfsPath = path;
                    pins.mfsCid = pub.cid;
                } else {
                    if (pins.mfsPath.isBlank()) pins.mfsPath = path;
                    String warning = "DRIFT_MFS: refused to replace " + path;
                    warnings.add(warning);
                    warningMessages.add(LocalizedMessage.of("msg.publish.mfsRefusedReplace", warning, path));
                }
            } else if (!PinOwnership.removeLink(kubo, state, peerId, owner, pins)) {
                String warning = "DRIFT_MFS: overlapping or foreign entry, refused to remove " + oldPath;
                warnings.add(warning);
                warningMessages.add(LocalizedMessage.of("msg.publish.mfsRefusedRemove", warning, oldPath));
            }
            state.save(dataDir);
            return keep && pub.cid.equals(pins.mfsCid) ? path : "";
        } catch (IOException failure) {
            try {
                if (!oldPin.isBlank() && !oldPin.equals(keep ? pub.cid : "")) kubo.pinAdd(oldPin);
            } catch (IOException recovery) {
                failure.addSuppressed(recovery);
            }
            try {
                if (!oldLink.isBlank() && !oldPath.isBlank()) {
                    var actual = kubo.filesStat(oldPath);
                    if (actual.isEmpty() || pub.cid.equals(actual.get())) {
                        kubo.mfsLinkPathChecked(oldPath, oldLink, actual);
                    } else if (!oldLink.equals(actual.get())) {
                        String warning = "DRIFT_MFS: preserved foreign entry during rollback at " + oldPath;
                        warnings.add(warning);
                        warningMessages.add(LocalizedMessage.of("msg.publish.mfsPreservedRollback", warning, oldPath));
                        DebugLog.log("publish.rollback", warning);
                        failure.addSuppressed(new IOException(warning));
                    }
                } else if (oldLink.isBlank() && pub.cid.equals(pins.mfsCid)) {
                    PinOwnership.safeMfsRemove(kubo, path, pub.cid);
                }
            } catch (IOException recovery) {
                DebugLog.logError("publish.rollback.mfs", recovery);
                failure.addSuppressed(recovery);
            }
            if (prior == KuboClient.PinKind.ABSENT || prior == KuboClient.PinKind.INDIRECT || prior == KuboClient.PinKind.DIRECT) {
                try {
                    kubo.pinRemove(pub.cid);
                    if (prior == KuboClient.PinKind.DIRECT) kubo.pinAdd(pub.cid, false);
                } catch (IOException recovery) {
                    failure.addSuppressed(recovery);
                }
            }
            throw failure;
        }
    }

    /** Publishes an already-uploaded CID to IPNS without re-uploading package files. */
    public static String publishIpnsOnly(Path dataDir, Path gameDir, String packageId, String cid, String ipnsKeyRef,
            String ipnsLifetime, PackageService.KeyExportApproval approval,
            KuboClient.CancellationToken cancel, Consumer<String> log) throws IOException {
        long t0 = DebugLog.isEnabled() ? System.nanoTime() : 0L;
        if (!KuboClient.isValidCid(cid)) throw new IOException("Invalid CID for IPNS publish: " + cid);
        var token = cancel == null ? new KuboClient.CancellationToken() : cancel;
        Consumer<String> report = log == null ? ignored -> {} : log;
        token.throwIfCancelled();
        var ipnsKey = ChickPkgKeyStore.loadKey(dataDir, ipnsKeyRef);
        if (ipnsKey.keyScope() != ChickPkgToml.KeyScope.package_scope) {
            throw new IOException("IPNS publishing requires a package key");
        }
        if (!ipnsKey.boundPackageId().isBlank() && packageId != null && !packageId.isBlank()
                && !packageId.equals(ipnsKey.boundPackageId())) {
            throw new IOException("Key already bound to " + ipnsKey.boundPackageId());
        }
        var cfg = ChickPkgConfig.load(dataDir);
        try (var kubo = new PackageService(dataDir, gameDir).openKubo(cfg)) {
            if (!publishIpnsWithKubo(dataDir, cfg, kubo, packageId, cid, ipnsKey, ipnsLifetime, approval, token)) {
                String warning = "IPNS_STALE: publication changed during name/publish for " + packageId;
                report.accept(warning);
                throw new IOException(warning);
            }
            String ipnsId = ipnsKey.ipnsId();
            report.accept("IPNS " + ipnsId);
            DebugLog.logElapsed("publish.ipns_only", t0, "id=" + Objects.toString(packageId, "")
                    + " cid=" + cid + " ipns=" + ipnsId);
            return ipnsId;
        } catch (IOException e) {
            DebugLog.logError("publish.ipns_only id=" + Objects.toString(packageId, "") + " cid=" + cid, t0, e);
            throw e;
        }
    }

    private static boolean matchesPublishedIpnsKey(ChickPkgConfig.State.PublishedRecord pub,
            ChickPkgKeyStore.KeyRecord ipnsKey) {
        if (pub == null || !ipnsKey.ipnsId().equals(pub.ipnsId)) return false;
        if (pub.ipnsKeyId != null && !pub.ipnsKeyId.isBlank()) {
            return ipnsKey.keyId().equals(pub.ipnsKeyId);
        }
        if (pub.ipnsKeyName != null && !pub.ipnsKeyName.isBlank()) {
            return ipnsKey.kuboKeyName().equals(pub.ipnsKeyName);
        }
        String fallbackKeyId = (pub.keyId == null || pub.keyId.isBlank()) ? pub.keyName : pub.keyId;
        return ipnsKey.keyId().equals(fallbackKeyId);
    }

    private static ChickPkgConfig.State.PublishedRecord requireCurrentPublication(ChickPkgConfig.State state,
            String packageId, String cid, ChickPkgKeyStore.KeyRecord ipnsKey) throws IOException {
        if (ipnsKey.keyScope() != ChickPkgToml.KeyScope.package_scope) {
            throw new IOException("IPNS publishing requires a package key");
        }
        if (!ipnsKey.boundPackageId().isBlank() && !ipnsKey.boundPackageId().equals(packageId)) {
            throw new IOException("Key already bound to " + ipnsKey.boundPackageId());
        }
        var pub = state.published.get(packageId);
        if (pub == null || !cid.equals(pub.cid)) throw new IOException("Refusing stale IPNS publish for " + packageId);
        if (!matchesPublishedIpnsKey(pub, ipnsKey))
            throw new IOException("Refusing IPNS publish with mismatched key");
        if (!ipnsKey.boundPackageId().equals(packageId))
            throw new IOException("IPNS publishing requires a package key bound to " + packageId);
        return pub;
    }

    private static boolean publishIpnsWithKubo(Path dataDir, ChickPkgConfig cfg, KuboClient kubo,
            String packageId, String cid, ChickPkgKeyStore.KeyRecord ipnsKey, String ipnsLifetime,
            PackageService.KeyExportApproval approval, KuboClient.CancellationToken token) throws IOException {
        if (ipnsKey.keyScope() != ChickPkgToml.KeyScope.package_scope) {
            throw new IOException("IPNS publishing requires a package key");
        }
        token.throwIfCancelled();
        try (var ipns = AtomicFiles.acquireIpnsLock(dataDir, ipnsKey.ipnsId(), token::isCancelled)) {
            return publishIpnsLocked(dataDir, cfg, kubo, packageId, cid, ipnsKey, ipnsLifetime, approval, token);
        } catch (java.io.InterruptedIOException e) {
            token.throwIfCancelled();
            throw e;
        }
    }

    private static boolean publishIpnsLocked(Path dataDir, ChickPkgConfig cfg, KuboClient kubo,
            String packageId, String cid, ChickPkgKeyStore.KeyRecord ipnsKey, String ipnsLifetime,
            PackageService.KeyExportApproval approval, KuboClient.CancellationToken token) throws IOException {
        try (var lock = AtomicFiles.acquireDataLock(dataDir, AtomicFiles.DEFAULT_LOCK_WAIT_MS, token::isCancelled)) {
            requireCurrentPublication(ChickPkgConfig.State.load(dataDir), packageId, cid, ipnsKey);
        }
        token.throwIfCancelled();
        String ipnsId = ipnsKey.ipnsId();
        String kuboKeyName = ipnsKey.kuboKeyName();
        String existing = kubo.keyList().get(kuboKeyName);
        if (existing != null && !ipnsId.equals(existing)) {
            throw new IOException("Kubo already has a different key named '" + kuboKeyName + "'");
        }
        String confirmedPeer = "";
        if (existing == null) {
            token.throwIfCancelled();
            var currentState = ChickPkgConfig.State.loadSnapshot(dataDir);
            confirmedPeer = PackageService.verifyKeyExportTarget(kubo, cfg, currentState, approval);
            String imported = kubo.keyImportPkcs8Pem(kuboKeyName, ChickPkgKeyStore.toPkcs8Pem(ipnsKey));
            if (!ipnsId.equals(imported)) throw new IOException("Imported Kubo key ID mismatch");
        }
        // The key is present even if name/publish is later cancelled or fails.
        try {
            ChickPkgKeyStore.touchProfileUsage(dataDir, ipnsKey.keyId(), PublisherProfileMeta.SyncState.SYNCED_KUBO);
        } catch (IOException ignored) {
            // Usage and sync state metadata update is non-critical.
        }
        token.throwIfCancelled();
        String lifetime = ipnsLifetime == null || ipnsLifetime.isBlank() ? "8760h" : ipnsLifetime;
        if (!ipnsId.equals(kubo.namePublish(cid, kuboKeyName, lifetime, token)))
            throw new IOException("Published IPNS name does not match signing key");
        try (var lock = AtomicFiles.acquireDataLock(dataDir, AtomicFiles.DEFAULT_LOCK_WAIT_MS, token::isCancelled)) {
            ChickPkgConfig.State.load(dataDir);
            var state = ChickPkgConfig.State.loadSnapshot(dataDir);
            var pub = state.published.get(packageId);
            if (pub == null || !cid.equals(pub.cid) || !matchesPublishedIpnsKey(pub, ipnsKey)) {
                DebugLog.log("publish.ipns", "IPNS_STALE id=" + packageId + " cid=" + cid);
                return false;
            }
            pub.ipnsPublished = true;
            pub.lastPublishedIpnsId = ipnsId;
            if (!pub.signerIpnsId.isBlank()) pub.lastSignerIpnsId = pub.signerIpnsId;
            if (!confirmedPeer.isBlank()) {
                if (state.lastActivePeerId.isBlank()) state.lastActivePeerId = confirmedPeer;
                if (confirmedPeer.equals(state.keyExportPendingPeerId)) state.keyExportPendingPeerId = "";
            }
            state.save(dataDir);
        }
        return true;
    }

    public static void addCidSubscription(Path dataDir, String id, String name, String address) throws IOException {
        if (!"cid".equals(KuboClient.parseAddress(address).kind())) throw new IOException("Expected a CID");
        ChickPkgConfig.validateNewSubscriptionId(id);
        try (var lock = AtomicFiles.acquireDataLock(dataDir)) {
            var cfg = ChickPkgConfig.load(dataDir);
            var sub = new ChickPkgConfig.Subscription(id, PathSafety.validatePackageName(name),
                    address.trim(), true);
            cfg.subscriptions.removeIf(old -> old.id().equals(sub.id()));
            cfg.subscriptions.add(sub);
            ChickPkgConfig.fromMap(cfg.toMap(null));
            cfg.saveLocked(dataDir);
        }
    }
}
