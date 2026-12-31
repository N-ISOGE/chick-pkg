package chickpkg;

import chickpkg.crypto.ChickPkgKeyStore;
import chickpkg.crypto.PackageSigner;
import chickpkg.crypto.PublisherProfileMeta;
import chickpkg.crypto.KeyScope;
import chickpkg.ipfs.KuboClient;
import chickpkg.pkg.BgaClassifier;
import chickpkg.pkg.ChartDownloadService;
import chickpkg.pkg.LocalPackageSigner;
import chickpkg.json.JsonCodec;
import chickpkg.pkg.ChickPkgConfig;
import chickpkg.pkg.PackageService;
import chickpkg.pkg.PackagePublisher;
import chickpkg.pkg.WalUpdater;
import chickpkg.rpc.StdioDaemon;
import chickpkg.util.DebugLog;

import java.io.IOException;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.*;

/**
 * Entrypoint for chick-pkg:
 * - --stdio : protocol v1 persistent JSON-RPC 2.0 daemon
 * - --gui   : standalone JavaFX 17 settings & publishing window
 * - --cli   : one-shot JSON commands
 */
public final class Main {

    public static void main(String[] args) {
        PrintStream rawOut = System.out;
        // Redirect System.out to stderr immediately so nothing can pollute NDJSON stdout.
        System.setOut(System.err);

        boolean stdio = Arrays.asList(args).contains("--stdio");
        PrintStream errors = stdio ? System.err : rawOut;
        boolean gui = false;
        String cliCommand = null;
        Map<String, String> options = new HashMap<>();

        for (int i = 0; i < args.length; i++) {
            String option = args[i];
            switch (option) {
                case "--stdio" -> { }
                case "--gui" -> gui = true;
                case "--allow-republish-change", "--ipns", "--no-mfs", "--no-seeding", "--verify-hashes",
                        "--include-parent", "--keep-pins", "--allow-offline", "--published" ->
                        options.put(option, "true");
                case "--cid", "--data-dir", "--game-dir", "--cli", "--name", "--key", "--ipns-key", "--rotate-from",
                        "--expires-in", "--scope", "--bind-package", "--passphrase-env", "--code", "--trusted",
                        "--dir", "--id", "--lifetime", "--confirm-peer", "--sha256", "--md5", "--mode",
                        "--address", "--locale" -> {
                    if (i + 1 >= args.length || args[i + 1].startsWith("--")) {
                        writeJson(errors, Map.of("ok", false, "error", "Missing option value: " + option));
                        System.exit(2);
                    }
                    String value = args[++i];
                    if ("--cli".equals(option)) cliCommand = value;
                    else options.put(option, value);
                }
                default -> {
                    writeJson(errors, Map.of("ok", false, "error", "Unknown option: " + option));
                    System.exit(2);
                }
            }
        }

        try {
            String dataPath = options.remove("--data-dir");
            String gamePath = options.remove("--game-dir");
            Path dataDir = dataPath == null ? ChickPkgConfig.defaultDataDir() : Path.of(dataPath).toAbsolutePath().normalize();
            Path gameBaseDir = gamePath == null ? inferGameBaseDir() : Path.of(gamePath).toAbsolutePath().normalize();
            String runMode = stdio ? "stdio" : gui ? "gui" : "cli";
            if (stdio && !options.isEmpty())
                throw new IOException("Invalid option for --stdio: " + options.keySet().iterator().next());
            if ("cli".equals(runMode) && cliCommand != null) validateOptions(cliCommand, options);
            boolean debugEnabled = false;
            try {
                boolean readOnly = "cli".equals(runMode) && cliCommand != null && switch (cliCommand) {
                    case "status", "lookup", "verify-offline", "config-get", "key-list", "inspect" -> true;
                    default -> false;
                };
                debugEnabled = !readOnly && ChickPkgConfig.load(dataDir).debugLog;
            } catch (IOException ignored) {}
            DebugLog.configure(dataDir, runMode, debugEnabled);
            DebugLog.log("startup", "mode=" + runMode + " dataDir=" + dataDir + " gameRoot=" + gameBaseDir
                    + " locale=" + Locale.getDefault() + (cliCommand == null ? "" : " cmd=" + cliCommand));
            if (stdio) {
                new StdioDaemon(dataDir, gameBaseDir, System.in, rawOut, System.err).run();
                return;
            }
            if (gui) {
                chickpkg.ui.ChickPkgGui.launch(dataDir, gameBaseDir, options.get("--locale"));
                return;
            }
            if (cliCommand != null) {
                runCli(cliCommand, dataDir, gameBaseDir, rawOut, options);
                return;
            }
            printUsage();
            System.exit(2);
        } catch (Exception e) {
            Map<String, Object> err = new LinkedHashMap<>();
            err.put("ok", false);
            if (e instanceof PackagePublisher.PartialPublishException partial) {
                err.put("partial", true);
                err.put("reason", partial.reason().name());
                err.put("partialResult", partial.partialResult().toMap());
            }
            err.put("error", e.getMessage() == null ? e.getClass().getSimpleName() : e.getMessage());
            writeJson(errors, err);
            System.exit(1);
        }
    }

    /** Reads chick-pkg.toml, or synthesizes defaults from the folder name when it is absent. */
    public static Map<String, Object> readMetadata(Path dir) throws IOException {
        return PackagePublisher.readMetadata(dir);
    }

    /** Imports a keystore key into Kubo; returns true when Kubo already holds the same key. */
    public static boolean importKeyToKubo(PackageService svc, ChickPkgKeyStore.KeyRecord key) throws IOException {
        return svc.importKeyToKubo(key, null);
    }

    private static void writeJson(PrintStream out, Map<String, Object> result) {
        out.writeBytes((JsonCodec.stringify(result) + "\n").getBytes(StandardCharsets.UTF_8));
        out.flush();
    }

    private static void validateOptions(String cmd, Map<String, String> options) throws IOException {
        Set<String> allowed = switch (cmd) {
            case "key-gen" -> Set.of("--name", "--scope", "--bind-package");
            case "key-rename" -> Set.of("--id", "--name");
            case "key-delete", "sync", "freeze-to-cid" -> Set.of("--id");
            case "key-export-recovery" -> Set.of("--id", "--passphrase-env");
            case "key-import-recovery" -> Set.of("--code", "--passphrase-env");
            case "key-import-kubo" -> Set.of("--name", "--id", "--confirm-peer");
            case "meta-get", "meta-save", "scan-local" -> Set.of("--dir");
            case "sign" -> Set.of("--dir", "--key", "--ipns-key", "--rotate-from", "--expires-in");
            case "verify-sig" -> Set.of("--dir", "--trusted");
            case "publish" -> Set.of("--dir", "--key", "--rotate-from", "--ipns", "--ipns-key", "--lifetime",
                    "--expires-in", "--confirm-peer", "--allow-republish-change", "--no-seeding", "--no-mfs");
            case "publish-ipns-only" -> Set.of("--id", "--cid", "--key", "--ipns-key", "--lifetime", "--confirm-peer");
            case "reconcile" -> Set.of("--id", "--verify-hashes");
            case "peer-ack" -> Set.of("--confirm-peer");
            case "unpin" -> Set.of("--id", "--scope");
            case "remove" -> Set.of("--id", "--keep-pins", "--allow-offline");
            case "mfs-detach" -> Set.of("--id", "--published");
            case "inspect" -> Set.of("--id", "--address");
            case "lookup" -> Set.of("--sha256", "--md5", "--include-parent");
            case "verify-offline" -> Set.of("--id", "--mode");
            default -> Set.of();
        };
        for (String option : options.keySet()) {
            if (!allowed.contains(option)) throw new IOException("Invalid option for " + cmd + ": " + option);
            if ("publish".equals(cmd) && !options.containsKey("--ipns")
                    && Set.of("--ipns-key", "--lifetime", "--confirm-peer").contains(option))
                throw new IOException(option + " requires --ipns for publish");
        }
    }

    private static void runCli(String cmd, Path dataDir, Path gameBaseDir, PrintStream out,
            Map<String, String> options) throws IOException {
        String targetId = options.get("--id");
        Path scanDir = options.containsKey("--dir") ? Path.of(options.get("--dir")) : null;
        PackageService svc = new PackageService(dataDir, gameBaseDir);
        Map<String, Object> resp = new LinkedHashMap<>();
        switch (cmd) {
            case "config-get" -> {
                resp.put("ok", true);
                resp.putAll(ChickPkgConfig.load(dataDir).toMap(ChickPkgConfig.State.load(dataDir)));
            }
            case "config-set" -> {
                var json = JsonCodec.parseObject(new String(System.in.readAllBytes(), StandardCharsets.UTF_8));
                if (!json.keySet().containsAll(List.of("kubo", "policy", "subscriptions")))
                    throw new IOException("Missing configuration sections");
                // config-get omits [ui]; a round trip must not reset the stored locale.
                ChickPkgConfig.replace(dataDir, json);
                resp.put("ok", true);
            }
            case "key-gen" -> {
                resp.put("ok", true);
                resp.putAll(ChickPkgKeyStore.generateKey(dataDir, options.get("--name"),
                        KeyScope.parse(options.get("--scope")),
                        options.get("--bind-package")).toPublicMap());
            }
            case "key-list" -> {
                resp.put("ok", true);
                resp.put("keys", ChickPkgKeyStore.listProfiles(dataDir).stream()
                        .map(PublisherProfileMeta::toPublicMap).toList());
            }
            case "key-rename" -> {
                if (targetId == null || targetId.isBlank() || options.getOrDefault("--name", "").isBlank()) {
                    throw new IOException("--id and --name are required for key-rename");
                }
                var updated = ChickPkgKeyStore.renameProfile(dataDir, targetId, options.get("--name"));
                resp.put("ok", true);
                resp.put("key", updated.toPublicMap());
            }
            case "key-delete" -> {
                if (targetId == null || targetId.isBlank()) {
                    throw new IOException("--id is required for key-delete");
                }
                var meta = ChickPkgKeyStore.loadProfileMeta(dataDir, targetId);
                ChickPkgKeyStore.deleteProfile(dataDir, meta.keyId());
                resp.put("ok", true);
                resp.put("id", meta.keyId());
            }
            case "key-export-recovery" -> {
                if (targetId == null || targetId.isBlank()) {
                    throw new IOException("--id is required for key-export-recovery");
                }
                char[] pass = readPassphraseEnv(options.get("--passphrase-env"));
                try {
                    String code = ChickPkgKeyStore.exportRecoveryCode(dataDir, targetId, pass);
                    resp.put("ok", true);
                    resp.put("recoveryCode", code);
                } finally {
                    Arrays.fill(pass, '\0');
                }
            }
            case "key-import-recovery" -> {
                String code = options.get("--code");
                if (code == null || code.isBlank()) {
                    throw new IOException("--code is required for key-import-recovery");
                }
                char[] pass = readPassphraseEnv(options.get("--passphrase-env"));
                try {
                    var meta = ChickPkgKeyStore.importRecoveryCode(dataDir, code, pass);
                    resp.put("ok", true);
                    resp.put("key", meta.toPublicMap());
                } finally {
                    Arrays.fill(pass, '\0');
                }
            }
            case "key-import-kubo" -> {
                String keyRef = options.get("--name");
                if (keyRef == null || keyRef.isBlank()) keyRef = targetId;
                var key = ChickPkgKeyStore.loadKey(dataDir, keyRef);
                String confirmPeer = options.get("--confirm-peer");
                PackageService.KeyExportApproval approval = confirmPeer == null || confirmPeer.isBlank()
                        ? null : new PackageService.KeyExportApproval(null, confirmPeer.trim(), false);
                boolean alreadyPresent = svc.importKeyToKubo(key, approval);
                resp.put("ok", true);
                resp.put("already_present", alreadyPresent);
                resp.putAll(key.toPublicMap());
            }
            case "meta-get" -> {
                if (scanDir == null) throw new IOException("--dir is required");
                resp.putAll(readMetadata(scanDir));
            }
            case "meta-save" -> {
                if (scanDir == null) throw new IOException("--dir is required");
                var json = JsonCodec.parseObject(new String(System.in.readAllBytes(), StandardCharsets.UTF_8));
                var authors = JsonCodec.asList(json, "authors");
                if (authors == null || !authors.stream().allMatch(String.class::isInstance))
                    throw new IOException("authors must be an array of strings");
                String event = JsonCodec.asString(json, "event");
                Boolean preserve = JsonCodec.asBoolean(json, "preserve_stagefile");
                Boolean absorb = JsonCodec.asBoolean(json, "absorb_nested");
                if ((json.containsKey("event") && event == null) || preserve == null
                        || (json.containsKey("absorb_nested") && absorb == null))
                    throw new IOException("Expected string event and boolean preserve_stagefile / absorb_nested");
                String id = JsonCodec.asString(json, "id");
                String name = JsonCodec.asString(json, "name");
                String version = JsonCodec.asString(json, "version");
                var names = authors.stream().map(String.class::cast).toList();
                String expectedHash = JsonCodec.asString(json, "source_sha256");
                if (json.containsKey("source_sha256") && expectedHash == null)
                    throw new IOException("Expected string source_sha256");
                Path path = PackagePublisher.writeMetadataToml(scanDir, id, name, version, names, event,
                        preserve.booleanValue(), absorb, expectedHash);
                resp.put("ok", true);
                resp.put("path", path.toString());
            }
            case "publish" -> {
                if (scanDir == null || options.getOrDefault("--key", "").isBlank())
                    throw new IOException("--dir and --key are required for publish");
                String confirmPeer = options.get("--confirm-peer");
                PackageService.KeyExportApproval approval = confirmPeer == null || confirmPeer.isBlank()
                        ? null : new PackageService.KeyExportApproval(null, confirmPeer.trim(), false);
                boolean keepSeedingAndMfs = !options.containsKey("--no-mfs") && !options.containsKey("--no-seeding");
                Long expiresInMs = parseDurationMsOptional(options.get("--expires-in"));
                var result = PackagePublisher.publish(dataDir, gameBaseDir, scanDir,
                        options.get("--key"), options.get("--rotate-from"), options.get("--ipns-key"),
                        keepSeedingAndMfs, options.containsKey("--ipns"), options.get("--lifetime"), expiresInMs,
                        approval, new KuboClient.CancellationToken(), System.err::println, null,
                        options.containsKey("--allow-republish-change"));
                resp.put("ok", true);
                resp.putAll(result.toMap());
            }
            case "publish-ipns-only" -> {
                String ipnsKeyRef = options.getOrDefault("--ipns-key", options.getOrDefault("--key", ""));
                if (targetId == null || targetId.isBlank() || ipnsKeyRef.isBlank()
                        || options.getOrDefault("--cid", "").isBlank())
                    throw new IOException("--id, --cid and --ipns-key are required for publish-ipns-only");
                String peer = options.get("--confirm-peer");
                var approval = peer == null || peer.isBlank() ? null
                        : new PackageService.KeyExportApproval(null, peer.trim(), false);
                String ipns = PackagePublisher.publishIpnsOnly(dataDir, gameBaseDir, targetId, options.get("--cid"),
                        ipnsKeyRef, options.get("--lifetime"), approval, new KuboClient.CancellationToken(),
                        System.err::println);
                resp.put("ok", true);
                resp.put("id", targetId);
                resp.put("cid", options.get("--cid"));
                resp.put("ipnsId", ipns);
                resp.put("ipnsPublished", true);
            }
            case "sign" -> {
                if (scanDir == null) throw new IOException("--dir is required");
                var publisherKey = ChickPkgKeyStore.loadKey(dataDir, options.get("--key"));
                String delegatedIpns = "";
                String ipnsKeyRef = options.get("--ipns-key");
                if (ipnsKeyRef != null && !ipnsKeyRef.isBlank()) {
                    var ipnsKey = ChickPkgKeyStore.loadKey(dataDir, ipnsKeyRef);
                    if (ipnsKey.keyScope() != KeyScope.package_scope) {
                        throw new IOException("IPNS delegation requires a package key");
                    }
                    if (publisherKey.keyScope() != KeyScope.publisher)
                        throw new IOException(ChickPkgKeyStore.ERR_SIGNING_REQUIRES_PUBLISHER);
                    var meta = BgaClassifier.scanLocalPackage(scanDir, dataDir).metadata();
                    if (meta.keyScope != null && meta.keyScope != KeyScope.publisher)
                        throw new IOException(ChickPkgKeyStore.ERR_SIGNING_REQUIRES_PUBLISHER);
                    var bound = ChickPkgKeyStore.bindPackageId(dataDir, ipnsKey.keyId(), meta.id);
                    if (!bound.ipnsId().equals(ipnsKey.ipnsId())) throw new IOException("Keystore key changed");
                    delegatedIpns = bound.ipnsId();
                }
                PackageSigner.KeyRotation keyRotation = null;
                String rotateFrom = options.get("--rotate-from");
                if (rotateFrom != null && !rotateFrom.isBlank()) {
                    var prevKey = ChickPkgKeyStore.loadKey(dataDir, rotateFrom);
                    keyRotation = PackageSigner.createKeyRotation(prevKey, publisherKey, System.currentTimeMillis());
                }
                Long expiresInMs = parseDurationMsOptional(options.get("--expires-in"));
                Long explicitExpiresAt = null;
                if (expiresInMs != null) {
                    explicitExpiresAt = expiresInMs == 0L ? 0L : Math.addExact(System.currentTimeMillis(), expiresInMs);
                }
                var envelope = LocalPackageSigner.signLocalPackage(scanDir, dataDir, publisherKey, 0L,
                        delegatedIpns, explicitExpiresAt, keyRotation);
                resp.put("ok", true);
                resp.putAll(envelope.toMap());
                resp.put("authoring_state", PackageSigner.AuthoringState.SIGNED.name());
            }
            case "verify-sig" -> {
                if (scanDir == null) throw new IOException("--dir is required");
                try {
                    var result = LocalPackageSigner.verifyLocalPackage(scanDir, options.get("--trusted"));
                    resp.put("ok", result.valid());
                    resp.put("valid", result.valid());
                    resp.put("reason", result.reason());
                    resp.put("ipns_id", result.ipnsId());
                    resp.put("key_scope", result.keyScope().wireValue());
                    resp.put("authoring_state", result.authoringState().name());
                } catch (IOException | IllegalArgumentException e) {
                    resp.put("ok", false);
                    resp.put("valid", false);
                    resp.put("reason", Objects.toString(e.getMessage(), "Invalid signature"));
                    resp.put("ipns_id", "");
                    resp.put("key_scope", "");
                    resp.put("authoring_state", PackageSigner.AuthoringState.INVALID.name());
                }
            }
            case "scan-local" -> {
                if (scanDir == null) throw new IOException("--dir is required");
                var scan = BgaClassifier.scanLocalPackage(scanDir, dataDir);
                resp.put("ok", true);
                resp.put("id", scan.metadata().id);
                resp.put("name", scan.metadata().name);
                resp.put("version", scan.metadata().version);
                resp.put("ignored_count", scan.ignoredPaths().size());
                resp.put("song_dirs", scan.songDirs());
                resp.put("excluded_nested", scan.excludedNestedPackages());
                resp.put("authoring_state", LocalPackageSigner.evaluateAuthoringState(scanDir).name());
                resp.put("excludedNestedPackages", scan.excludedNestedPackages());
                resp.put("warnings", scan.cp932Warnings());
                resp.put("files", scan.files().values().stream().map(f -> Map.of("path", f.path(),
                        "category", f.category().wireValue(), "sha256", f.sha256(), "fileSize", f.fileSize(),
                        "preserve", f.preserve())).toList());
            }
            case "version-check" -> {
                KuboClient.VersionInfo ver = svc.checkVersion();
                resp.put("ok", true);
                resp.put("version", ver.version());
                resp.put("commit", ver.commit());
                resp.put("endpoint", ver.endpoint().toString());
            }
            case "status" -> {
                ChickPkgConfig cfg = ChickPkgConfig.load(dataDir);
                ChickPkgConfig.State st = ChickPkgConfig.State.load(dataDir);
                List<Map<String, Object>> items = new ArrayList<>();
                for (ChickPkgConfig.Subscription sub : cfg.subscriptions) {
                    ChickPkgConfig.State.PackageRecord rec = st.packages.get(sub.id());
                    var pinView = st.packagePinView(rec);
                    Map<String, Object> item = new LinkedHashMap<>();
                    item.put("id", sub.id());
                    item.put("name", sub.name());
                    item.put("address", sub.source());
                    item.put("sourceKind", sub.sourceKind().name());
                    item.put("lifecycle", ChickPkgConfig.lifecycleOf(sub, rec).name());
                    item.put("seedingState", pinView.seedingState().name());
                    item.put("trustedIpnsId", rec == null ? "" : rec.trustedIpnsId);
                    item.put("keyScope", rec == null ? "" : rec.keyScope);
                    item.put("lastCid", rec == null ? "" : rec.lastCid);
                    item.put("resolvedCid", rec == null ? "" : rec.resolvedCid);
                    item.put("signedExpiresAtEpochMs", rec == null ? 0L : rec.signedExpiresAtEpochMs);
                    item.put("stale", rec != null && rec.stale);
                    item.put("pinnedCid", pinView.pinnedCid());
                    item.put("lastSyncEpochMs", rec == null ? 0L : rec.lastSyncEpochMs);
                    items.add(item);
                }
                resp.put("ok", true);
                resp.put("activePeerId", st.lastActivePeerId == null ? "" : st.lastActivePeerId);
                resp.put("subscriptions", items);
            }
            case "sync" -> {
                List<PackageService.SyncSummary> summaries = svc.syncSubscriptions(
                        targetId, new KuboClient.CancellationToken(), null);
                resp.put("ok", true);
                resp.put("results", summaries.stream().map(PackageService.SyncSummary::toMap).toList());
            }
            case "freeze-to-cid" -> {
                if (targetId == null || targetId.isBlank()) throw new IOException("--id is required for freeze-to-cid");
                String archiveCid = svc.freezeSubscriptionToArchiveCid(targetId);
                resp.put("ok", true);
                resp.put("id", targetId);
                resp.put("archiveCid", archiveCid);
                resp.put("sourceKind", ChickPkgConfig.SourceKind.snapshot.name());
            }
            case "reconcile" -> {
                resp.put("ok", true);
                resp.putAll(svc.reconcile(targetId, options.containsKey("--verify-hashes"),
                        new KuboClient.CancellationToken()).toMap());
            }
            case "peer-ack" -> {
                String acked = svc.acknowledgePeer(options.get("--confirm-peer"));
                resp.put("ok", true);
                resp.put("peerId", acked);
            }
            case "unpin" -> {
                if (targetId == null || targetId.isBlank()) {
                    throw new IOException("--id is required for unpin");
                }
                String rawScope = options.get("--scope");
                PackageService.UnpinScope scope = rawScope == null || rawScope.isBlank()
                        ? PackageService.UnpinScope.BOTH
                        : switch (rawScope.trim().toLowerCase(Locale.ROOT)) {
                            case "both" -> PackageService.UnpinScope.BOTH;
                            case "subscription_only", "subscription" -> PackageService.UnpinScope.SUBSCRIPTION_ONLY;
                            case "published_only", "published" -> PackageService.UnpinScope.PUBLISHED_ONLY;
                            default -> throw new IOException("Invalid --scope: " + rawScope);
                        };
                var result = svc.unpinTarget(targetId, scope);
                resp.put("pinsRemoved", result.pinsRemoved());
                resp.put("mfsRemoved", result.mfsRemoved());
                resp.put("mfsDriftBlocked", result.mfsDriftBlocked());
                resp.put("warning", result.warning());
                resp.put("verified", result.verified());
                resp.put("ownershipReleased", result.ownershipReleased());
                resp.put("peerKnown", result.peerKnown());
                resp.put("seedingState", result.seedingState());
                // Unknown targets and unavailable peers report UNKNOWN; never a fabricated success.
                resp.put("ok", !"UNKNOWN".equalsIgnoreCase(result.seedingState()));
                resp.put("id", targetId);
            }
            case "remove" -> {
                if (targetId == null || targetId.isBlank()) throw new IOException("--id is required for remove");
                var result = svc.removeSubscription(targetId, options.containsKey("--allow-offline"), null,
                        !options.containsKey("--keep-pins"));
                resp.put("ok", !"Unknown subscription".equals(result.warning()));
                resp.put("id", result.id());
                resp.put("releasePins", !options.containsKey("--keep-pins"));
                resp.put("deletedDir", result.deletedDir() == null ? "" : result.deletedDir().toString());
                resp.put("filesDeleted", result.filesDeleted());
                resp.put("pinsRemoved", result.pinsRemoved());
                resp.put("mfsRemoved", result.mfsRemoved());
                resp.put("mfsDriftBlocked", result.mfsDriftBlocked());
                resp.put("kuboOfflineSkipped", result.kuboOfflineSkipped());
                resp.put("warning", result.warning());
            }
            case "mfs-detach" -> {
                if (targetId == null || targetId.isBlank()) throw new IOException("--id is required for mfs-detach");
                boolean published = options.containsKey("--published");
                svc.detachMfsDrift(targetId, published);
                resp.put("ok", true);
                resp.put("id", targetId);
                resp.put("published", published);
                resp.put("detached", true);
            }
            case "journal-quarantine" -> {
                Path moved = PackageService.quarantineCorruptJournal(dataDir);
                resp.put("ok", true);
                resp.put("quarantinedPath", moved.toString());
            }
            case "recover" -> {
                try (var lock = ChickPkgConfig.acquireDataLock(dataDir)) {
                    var cfg = ChickPkgConfig.load(dataDir);
                    var updater = new WalUpdater(dataDir, cfg.resolveIpfsRoot(gameBaseDir), null);
                    resp.put("recovered", updater.recoverIfNeeded());
                    resp.put("ok", true);
                }
            }
            case "inspect" -> {
                String address = options.get("--address");
                if ((address == null || address.isBlank()) && targetId != null && !targetId.isBlank()) {
                    address = ChickPkgConfig.load(dataDir).subscriptions.stream()
                            .filter(s -> s.id().equals(targetId)).map(ChickPkgConfig.Subscription::source)
                            .findFirst().orElseThrow(() -> new IOException("Unknown subscription: " + targetId));
                }
                if (address == null || address.isBlank()) throw new IOException("--address or --id is required for inspect");
                resp.putAll(svc.inspectRemote(address));
            }
            case "lookup" -> {
                // Same lock-free, write-free lookup as the chart.resolve RPC.
                var result = ChartDownloadService.readOnly(dataDir, gameBaseDir).resolveReadOnly(
                        options.get("--sha256"), options.get("--md5"), options.containsKey("--include-parent"));
                resp.put("ok", true);
                resp.putAll(result.toMap());
            }
            case "verify-offline" -> {
                if (targetId == null || targetId.isBlank()) throw new IOException("--id is required for verify-offline");
                String rawMode = options.getOrDefault("--mode", "full");
                var mode = switch (rawMode.trim().toLowerCase(Locale.ROOT)) {
                    case "full" -> PackageService.OfflineVerifyMode.FULL;
                    case "non_bga" -> PackageService.OfflineVerifyMode.NON_BGA;
                    case "installed_only" -> PackageService.OfflineVerifyMode.INSTALLED_ONLY;
                    default -> throw new IOException("Invalid --mode: " + rawMode);
                };
                var result = svc.verifyOffline(targetId, mode);
                resp.put("ok", result.status() == PackageService.OfflineVerifyStatus.PASS);
                resp.put("id", result.id());
                resp.put("mode", result.mode().name().toLowerCase(Locale.ROOT));
                resp.put("status", result.status().name());
                resp.put("detail", result.detail());
                resp.put("driftFiles", result.driftFiles());
                resp.put("missingFiles", result.missingFiles());
                resp.put("tamperedFiles", result.tamperedFiles());
            }
            default -> throw new IOException("Unknown --cli command: " + cmd);
        }
        writeJson(out, resp);
        if (Boolean.FALSE.equals(resp.get("valid"))
                || Set.of("verify-offline", "inspect", "unpin", "remove").contains(cmd) && Boolean.FALSE.equals(resp.get("ok")))
            System.exit(1);
    }

    private static Long parseDurationMsOptional(String raw) throws IOException {
        if (raw == null || raw.isBlank()) return null;
        String s = raw.trim().toLowerCase(Locale.ROOT);
        if ("0".equals(s)) return 0L;
        if (s.length() < 2) throw new IOException("Invalid duration: " + raw);
        char unit = s.charAt(s.length() - 1);
        long multiplier = switch (unit) {
            case 's' -> 1_000L;
            case 'm' -> 60_000L;
            case 'h' -> 3_600_000L;
            case 'd' -> 86_400_000L;
            default -> throw new IOException("Invalid duration unit (expected s, m, h, d, or 0): " + raw);
        };
        long amount;
        try {
            amount = Long.parseLong(s.substring(0, s.length() - 1));
        } catch (NumberFormatException e) {
            throw new IOException("Invalid duration: " + raw, e);
        }
        if (amount < 0) throw new IOException("Invalid duration: " + raw);
        try {
            return Math.multiplyExact(amount, multiplier);
        } catch (ArithmeticException e) {
            throw new IOException("Duration overflow: " + raw, e);
        }
    }

    private static char[] readPassphraseEnv(String envName) throws IOException {
        if (envName == null || envName.isBlank()) {
            throw new IOException("--passphrase-env is required");
        }
        String cleanEnv = envName.trim();
        if (!cleanEnv.matches("[A-Za-z_][A-Za-z0-9_]{0,127}")) {
            throw new IOException("Invalid --passphrase-env variable name");
        }
        String raw = System.getenv(cleanEnv);
        if (raw == null || raw.length() < 8) {
            throw new IOException("Environment variable " + cleanEnv + " must be set and at least 8 characters");
        }
        return raw.toCharArray();
    }

    private static void printUsage() {
        System.err.println("Usage: chickpkg.Main --stdio | --gui | --cli <version-check|status|sync|freeze-to-cid|reconcile|peer-ack|unpin|remove|mfs-detach|journal-quarantine|config-get|config-set|scan-local|meta-get|meta-save|key-gen|key-list|key-rename|key-delete|key-export-recovery|key-import-recovery|key-import-kubo|sign|verify-sig|publish|publish-ipns-only|recover|inspect|lookup|verify-offline> [--id <id>] [--data-dir <dir>] [--game-dir <dir>]");
        System.err.println("  --gui [--locale ko|ja|en]  (else CHICK_PKG_LOCALE / -Dchickpkg.locale, config.toml [ui] locale, host config, JVM default)");
        System.err.println("  --cli inspect --address <ipns://k51...|example.org|bafy...>  (or --id <subscription>)");
        System.err.println("  --cli freeze-to-cid --id <id>  (freeze subscription to its last verified archive CID snapshot)");
        System.err.println("  --cli recover  (offline journal recovery)");
        System.err.println("  --cli key-gen --name <displayName> [--scope publisher|package] [--bind-package <id>]");
        System.err.println("  --cli key-rename --id <keyIdOrName> --name <newDisplayName>");
        System.err.println("  --cli key-delete --id <keyIdOrName>");
        System.err.println("  --cli key-export-recovery --id <keyIdOrName> --passphrase-env <ENV>");
        System.err.println("  --cli key-import-recovery --code <code> --passphrase-env <ENV>");
        System.err.println("  --cli key-import-kubo --name <packageKeyOrId> [--confirm-peer <peerId>]");
        System.err.println("  --cli sign --dir <path> --key <publisherKey> [--ipns-key <packageKey>] [--rotate-from <oldPublisherKey>] [--expires-in <30d|720h|0>]");
        System.err.println("  --cli publish --dir <path> --key <publisherKey> [--rotate-from <oldPublisherKey>] [--ipns --ipns-key <packageKey>] [--expires-in <30d|720h|0>] [--no-seeding|--no-mfs] [--lifetime 8760h] [--allow-republish-change] [--confirm-peer <peerId>]");
        System.err.println("  --cli publish-ipns-only --id <id> --cid <cid> --ipns-key <packageKey> [--lifetime 8760h] [--confirm-peer <peerId>]");
        System.err.println("  --cli reconcile [--id <id>] [--verify-hashes]");
        System.err.println("  --cli remove --id <id> [--keep-pins] [--allow-offline]");
        System.err.println("  --cli mfs-detach --id <id> [--published]");
        System.err.println("  --cli journal-quarantine");
        System.err.println("  --cli lookup [--sha256 <64hex>] [--md5 <32hex>] [--include-parent]");
        System.err.println("  --cli verify-offline --id <id> [--mode full|non_bga|installed_only]");
    }

    /**
     * When started from tools/chick-pkg/, the beatoraja root is two directories up;
     * otherwise falls back to current working directory.
     */
    private static Path inferGameBaseDir() {
        Path cwd = Path.of("").toAbsolutePath().normalize();
        if (ChickPkgConfig.isToolBundleDir(cwd)) {
            return cwd.getParent().getParent();
        }
        return cwd;
    }
}
