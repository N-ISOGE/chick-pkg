package chickpkg.pkg;

import chickpkg.crypto.PackageSigner;
import chickpkg.ipfs.KuboClient;
import chickpkg.ipfs.PathSafety;
import chickpkg.util.DebugLog;

import java.io.IOException;
import java.io.InputStream;
import java.nio.file.*;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.*;

/**
 * On-demand protocol v1 chart download & append-diff coordinator extracted from {@link PackageService}.
 * Handles local chart index lookup, source resolution seam, zero-trace staging verification,
 * and atomic append-diff placement with rollback.
 */
final class ChartDownloadService {
    private static final long MAX_CHART_BYTES = 16L * 1024 * 1024;

    private final PackageService service;
    private final Path dataDir;
    private final Path gameBaseDir;
    private final ChickPkgManifest.Limits limits;

    ChartDownloadService(PackageService service, Path dataDir, Path gameBaseDir, ChickPkgManifest.Limits limits) {
        this.service = service;
        this.dataDir = dataDir;
        this.gameBaseDir = gameBaseDir;
        this.limits = limits;
    }

    private record ChartSource(String ipfsHint, String appendIpfsHint, List<String> parentMd5) {
        boolean isEmpty() {
            return (ipfsHint == null || ipfsHint.isBlank()) && (appendIpfsHint == null || appendIpfsHint.isBlank());
        }
    }

    /** Thin source-resolution seam for on-demand song.download (future subscribed-manifest lazy lookup hooks here). */
    private ChartSource resolveChartSource(
            ChickPkgConfig cfg,
            ChickPkgConfig.State state,
            String sha256,
            String md5,
            String ipfsHint,
            String appendIpfsHint,
            List<String> parentMd5
    ) {
        return new ChartSource(ipfsHint, appendIpfsHint, parentMd5 == null ? List.of() : parentMd5);
    }

    private static String shortHash(String hash) {
        if (hash == null || hash.isBlank()) return "-";
        String s = hash.trim();
        return s.length() <= 12 ? s : s.substring(0, 12);
    }

    /**
     * Handles an on-demand protocol v1 download request safely:
     * - Fast-fails with NotFoundException (0 Kubo RPCs) when no local match or IPFS source exists
     * - Verifies signed packages when chick-pkg.sig.json is present
     * - Verifies requested chart hash in staging BEFORE committing folder, state, pin, or MFS (zero trace on mismatch)
     * - On-demand CID downloads own their own cid-<prefix> folder (prevents remote manifest hijacking existing folders)
     * - appendIpfs stages all files, verifies requested chart hash first, indexes committed charts, and backs up collisions
     */
    PackageService.DownloadOutcome downloadByRequest(
            String sha256,
            String md5,
            String ipfsHint,
            String appendIpfsHint,
            List<String> parentMd5,
            KuboClient.CancellationToken cancel,
            KuboClient.ProgressCallback progress
    ) throws IOException {
        long t0 = DebugLog.isEnabled() ? System.nanoTime() : 0L;
        try (AutoCloseable ignored = ChickPkgConfig.acquireDataLock(dataDir)) {
            ChickPkgConfig cfg = service.config();
            Path ipfsRoot = cfg.resolveIpfsRoot(gameBaseDir);
            PathSafety.rejectSymlinkOrReparsePoint(ipfsRoot);
            Files.createDirectories(ipfsRoot);

            new WalUpdater(dataDir, ipfsRoot, null).recoverIfNeeded();
            ChickPkgConfig.State state = ChickPkgConfig.State.load(dataDir);
            Path existing = findExistingChart(state, ipfsRoot, sha256, md5);
            if (existing != null) {
                DebugLog.logElapsed("download.route", t0, "branch=local_hit sha256=" + shortHash(sha256)
                        + " md5=" + shortHash(md5));
                return new PackageService.DownloadOutcome(List.of(existing), List.of(existing));
            }

            ChartSource source = resolveChartSource(cfg, state, sha256, md5, ipfsHint, appendIpfsHint, parentMd5);
            if (source.isEmpty()) {
                DebugLog.logElapsed("download.route", t0, "branch=fast_not_found sha256=" + shortHash(sha256)
                        + " md5=" + shortHash(md5));
                throw new PackageService.NotFoundException("No IPFS hint or subscribed package match for requested chart");
            }
            boolean hasIpfsSrc = source.ipfsHint() != null && !source.ipfsHint().isBlank();
            boolean hasAppendSrc = source.appendIpfsHint() != null && !source.appendIpfsHint().isBlank();
            String branch = (hasIpfsSrc && hasAppendSrc) ? "hints_ipfs+append"
                    : hasIpfsSrc ? "hints_ipfs" : "hints_append";
            DebugLog.log("download.route", "branch=" + branch + " sha256=" + shortHash(sha256)
                    + " md5=" + shortHash(md5));

            try (KuboClient kubo = service.openKubo(cfg)) {
                WalUpdater updater = new WalUpdater(dataDir, ipfsRoot, kubo, limits, WalUpdater.FaultInjector.NONE);
                updater.recoverIfNeeded();

                Path baseDir = null;
                List<Path> allCharts = new ArrayList<>();
                String resolvedIpfs = source.ipfsHint();
                String resolvedAppend = source.appendIpfsHint();
                boolean hasAppend = resolvedAppend != null && !resolvedAppend.isBlank();

                if (resolvedIpfs != null && !resolvedIpfs.isBlank()) {
                    KuboClient.ParsedAddress parsed = KuboClient.parseAddress(resolvedIpfs);
                    String cid = "cid".equals(parsed.kind()) ? parsed.target() : kubo.resolveName(parsed.target());
                    // Derive folder strictly from cid-<prefix>, NOT remote manifest.name
                    String pkgId = "cid-" + cid.substring(0, Math.min(16, cid.length()));
                    ChickPkgConfig.State.PackageRecord existingRec = state.packages.get(pkgId);
                    ChickPkgConfig.State.PackageRecord rec = existingRec == null
                            ? new ChickPkgConfig.State.PackageRecord()
                            : ChickPkgConfig.State.PackageRecord.fromMap(pkgId, existingRec.toMap());
                    if (existingRec == null || rec.origin == null || rec.origin.isBlank()) {
                        rec.origin = "ON_DEMAND";
                    }
                    rec.id = pkgId;
                    rec.name = pkgId;
                    rec.address = resolvedIpfs;
                    inheritPriorNameTrust(state, parsed, rec);
                    String trusted = "ipns".equals(parsed.kind()) && parsed.target().startsWith("k51")
                            ? parsed.target() : rec.trustedIpnsId;
                    var topLinks = kubo.listDir(cid, false);
                    boolean signed = topLinks.stream().anyMatch(l -> PackageSigner.SIG_FILE_NAME.equalsIgnoreCase(l.name()));
                    if (!signed && !trusted.isBlank()) throw new IOException("Missing signature for trusted package");
                    ChickPkgManifest manifest = service.readManifest(kubo, cid, pkgId, pkgId, cancel, topLinks,
                            signed ? rec : null, trusted);
                    baseDir = PathSafety.validateContainedChildDir(ipfsRoot, pkgId);
                    final Path targetBaseDir = baseDir;
                    ThreeWayDiff.DiffPlan plan = ThreeWayDiff.compute(rec.files, manifest.files, baseDir, cfg.includeBga, cfg.preserveOrig);
                    WalUpdater.StagingVerifier verifier = hasAppend ? WalUpdater.StagingVerifier.NONE : payloadDir -> {
                        Set<String> replaced = new HashSet<>();
                        for (var a : plan.downloads()) replaced.add(a.path().toLowerCase(Locale.ROOT));
                        for (var a : plan.deletions()) replaced.add(a.path().toLowerCase(Locale.ROOT));
                        List<Path> candidates = new ArrayList<>();
                        collectChartsUnder(payloadDir, candidates);
                        if (Files.isDirectory(targetBaseDir, LinkOption.NOFOLLOW_LINKS)) {
                            List<Path> existingCharts = new ArrayList<>();
                            collectChartsUnder(targetBaseDir, existingCharts);
                            Path normBase = targetBaseDir.toAbsolutePath().normalize();
                            for (Path ep : existingCharts) {
                                String rel = normBase.relativize(ep.toAbsolutePath().normalize()).toString().replace('\\', '/');
                                if (!replaced.contains(rel.toLowerCase(Locale.ROOT))) candidates.add(ep);
                            }
                        }
                        for (Path p : candidates) {
                            if (matchesChartHash(p, sha256, md5)) return;
                        }
                        throw new PackageService.NotFoundException("Downloaded IPFS content did not contain requested chart hash");
                    };
                    WalUpdater.ApplyResult applied;
                    try {
                        applied = updater.apply(state, rec, cid, manifest, plan, cfg.seeding,
                                cfg.includeBga, cancel, progress, verifier);
                    } catch (IOException | RuntimeException failure) {
                        try {
                            updater.recoverIfNeeded();
                        } catch (IOException | RuntimeException recovery) {
                            failure.addSuppressed(recovery);
                        }
                        throw failure;
                    }
                    allCharts.addAll(applied.addedOrUpdatedCharts());
                    collectChartsUnder(baseDir, allCharts);
                }

                if (hasAppend) {
                    if (baseDir == null) {
                        baseDir = findBaseFolderByParentMd5(state, ipfsRoot, source.parentMd5());
                    }
                    if (baseDir == null) {
                        throw new PackageService.PolicyRefusedException("Diff package requires base song folder (org_md5 not found locally)");
                    }
                    List<Path> diffCharts = stageAndCommitAppendIpfs(
                            kubo, ipfsRoot, baseDir, resolvedAppend, sha256, md5, cfg.preserveOrig, cancel, progress);
                    indexAppendedCharts(state, ipfsRoot, baseDir, diffCharts);
                    allCharts.addAll(diffCharts);
                }

                LinkedHashSet<Path> uniqueAll = new LinkedHashSet<>(allCharts);
                List<Path> matched = new ArrayList<>();
                for (Path p : uniqueAll) {
                    if (matchesChartHash(p, sha256, md5)) {
                        matched.add(p);
                    }
                }
                if (matched.isEmpty()) {
                    throw new PackageService.NotFoundException("Downloaded IPFS content did not contain requested chart hash");
                }
                return new PackageService.DownloadOutcome(List.copyOf(matched), new ArrayList<>(uniqueAll));
            }
        } catch (IOException e) {
            throw e;
        } catch (Exception e) {
            throw new IOException(e.getMessage(), e);
        }
    }

    /**
     * Carries forward prior trust metadata (signer IPNS ID, authenticated package ID, and latest
     * signed timestamp) onto the isolated candidate record when a mutable IPNS/DNSLink hint
     * resolves to a different CID than an earlier on-demand download from the same name.
     */
    private static void inheritPriorNameTrust(
            ChickPkgConfig.State state,
            KuboClient.ParsedAddress parsed,
            ChickPkgConfig.State.PackageRecord candidate
    ) {
        if ("cid".equals(parsed.kind())) return;
        for (ChickPkgConfig.State.PackageRecord prior : state.packages.values()) {
            if (!"ON_DEMAND".equals(prior.origin) || prior.address == null || prior.address.isBlank()) continue;
            KuboClient.ParsedAddress priorAddr;
            try {
                priorAddr = KuboClient.parseAddress(prior.address);
            } catch (IOException ignored) {
                continue;
            }
            if (!parsed.kind().equals(priorAddr.kind())) continue;
            boolean sameTarget = "dnslink".equals(parsed.kind())
                    ? parsed.target().equalsIgnoreCase(priorAddr.target())
                    : parsed.target().equals(priorAddr.target());
            if (!sameTarget) continue;
            if (candidate.trustedIpnsId.isBlank() && prior.trustedIpnsId != null && !prior.trustedIpnsId.isBlank()) {
                candidate.trustedIpnsId = prior.trustedIpnsId;
            }
            if (candidate.authenticatedPackageId.isBlank()
                    && prior.authenticatedPackageId != null && !prior.authenticatedPackageId.isBlank()) {
                candidate.authenticatedPackageId = prior.authenticatedPackageId;
            }
            if (prior.signedAtEpochMs > candidate.signedAtEpochMs) {
                candidate.signedAtEpochMs = prior.signedAtEpochMs;
            }
        }
    }

    private void indexAppendedCharts(ChickPkgConfig.State state, Path ipfsRoot, Path baseDir, List<Path> diffCharts)
            throws IOException {
        if (diffCharts == null || diffCharts.isEmpty()) return;
        Path normBase = baseDir.toAbsolutePath().normalize();
        ChickPkgConfig.State.PackageRecord owner = null;
        Path ownerDir = null;
        for (var rec : state.packages.values()) {
            if (rec.name == null || rec.name.isBlank()) continue;
            try {
                Path candidate = PathSafety.validateContainedChildDir(ipfsRoot, rec.name).toAbsolutePath().normalize();
                if (normBase.equals(candidate) || normBase.startsWith(candidate)) {
                    owner = rec;
                    ownerDir = candidate;
                    break;
                }
            } catch (IOException ignored) {}
        }
        if (owner == null || ownerDir == null) return;
        boolean updated = false;
        for (Path chart : diffCharts) {
            Path normChart = chart.toAbsolutePath().normalize();
            if (!normChart.startsWith(ownerDir) || !Files.isRegularFile(normChart, LinkOption.NOFOLLOW_LINKS)) continue;
            String rel = ownerDir.relativize(normChart).toString().replace('\\', '/');
            owner.chartHashIndex.put("sha256:" + ThreeWayDiff.sha256OfFile(normChart), rel);
            owner.chartHashIndex.put("md5:" + PackageService.md5OfFile(normChart), rel);
            updated = true;
        }
        if (updated) state.save(dataDir);
    }

    /**
     * Stages an entire appendIpfs diff (single file or nested directory) in an isolated staging dir,
     * verifies the requested chart hash BEFORE touching baseDir, backs up colliding files to .orig if enabled,
     * and rolls back earlier moves if the commit fails.
     */
    private List<Path> stageAndCommitAppendIpfs(
            KuboClient kubo,
            Path ipfsRoot,
            Path baseDir,
            String appendIpfsHint,
            String sha256,
            String md5,
            boolean preserveOrig,
            KuboClient.CancellationToken cancel,
            KuboClient.ProgressCallback progress
    ) throws IOException {
        PathSafety.rejectSymlinkOrReparsePoint(baseDir);
        KuboClient.ParsedAddress diffAddr = KuboClient.parseAddress(appendIpfsHint);
        String diffCid = "cid".equals(diffAddr.kind()) ? diffAddr.target() : kubo.resolveName(diffAddr.target());
        String stageName = ".staging-diff-" + diffCid.substring(0, Math.min(16, diffCid.length()));
        Path stagingDir = PathSafety.validateContainedChildDir(ipfsRoot, stageName);
        WalUpdater.deleteTree(stagingDir);
        Files.createDirectories(stagingDir);

        Map<String, Path> stagedRelToFile = new LinkedHashMap<>();
        try {
            List<KuboClient.LsLink> links = kubo.listDir(diffCid, true);
            long cumulative = 0;
            if (links.isEmpty()) {
                Path tmp = stagingDir.resolve("single-payload");
                KuboClient.CatResult res = kubo.catToFile(diffCid, tmp, MAX_CHART_BYTES, null, null, cancel, progress);
                cumulative += res.bytes();
                String ext = looksLikeJson(tmp) ? ".bmson" : ".bms";
                String rel = PathSafety.normalizeRelativePath(diffCid.substring(0, Math.min(20, diffCid.length())) + ext);
                Path finalStaged = PathSafety.resolveContained(stagingDir, rel);
                ChickPkgConfig.moveWithBackoff(tmp, finalStaged);
                stagedRelToFile.put(rel, finalStaged);
            } else {
                Map<String, ChickPkgManifest.FileEntry> tree = new LinkedHashMap<>();
                service.walkLsTree(kubo, diffCid, "", tree, new ArrayList<>());
                PathSafety.checkCaseCollisions(tree.keySet());
                for (String rel : tree.keySet()) {
                    if (cancel != null) cancel.throwIfCancelled();
                    long remaining = limits.maxPackageDownloadBytes() - cumulative;
                    Path staged = PathSafety.resolveContained(stagingDir, rel);
                    long statSize = kubo.statFileSize(diffCid + "/" + rel);
                    KuboClient.CatResult res = kubo.catToFile(
                            diffCid + "/" + rel, staged, Math.min(limits.maxSingleFileBytes(), remaining),
                            statSize >= 0 ? statSize : null, null, cancel, progress);
                    cumulative += res.bytes();
                    stagedRelToFile.put(rel, staged);
                }
            }

            // Verify requested chart hash inside staging BEFORE modifying baseDir!
            boolean hasMatch = false;
            for (var e : stagedRelToFile.entrySet()) {
                if (PathSafety.isChartPath(e.getKey()) && matchesChartHash(e.getValue(), sha256, md5)) {
                    hasMatch = true;
                    break;
                }
            }
            if (!hasMatch) {
                DebugLog.log("staging.verify", "kind=append cid=" + diffCid + " outcome=fail cleaned=true");
                throw new PackageService.NotFoundException("appendIpfs payload did not contain requested chart hash");
            }
            DebugLog.log("staging.verify", "kind=append cid=" + diffCid + " outcome=pass");

            return commitAppend(baseDir, stagedRelToFile, preserveOrig);
        } finally {
            WalUpdater.deleteTree(stagingDir);
        }
    }

    private record AppendMove(Path staged, Path target, Path backup) {}

    @FunctionalInterface
    private interface UndoAppend {
        void run() throws IOException;
    }

    private static List<Path> commitAppend(Path baseDir, Map<String, Path> staged, boolean preserveOrig)
            throws IOException {
        List<AppendMove> moves = new ArrayList<>();
        List<Path> charts = new ArrayList<>();
        Set<Path> backups = new HashSet<>();
        Set<Path> directories = new LinkedHashSet<>();
        for (var entry : staged.entrySet()) {
            Path target = PathSafety.resolveContained(baseDir, entry.getKey());
            collectMissingParents(target.getParent(), directories);
            Path backup = null;
            if (Files.exists(target, LinkOption.NOFOLLOW_LINKS)) {
                if (!preserveOrig || !Files.isRegularFile(target, LinkOption.NOFOLLOW_LINKS)) {
                    throw new PackageService.PolicyRefusedException("Refusing to overwrite existing file in base folder: " + entry.getKey());
                }
                backup = WalUpdater.nextOrigPath(target);
                backups.add(backup);
            }
            moves.add(new AppendMove(entry.getValue(), target, backup));
            if (PathSafety.isChartPath(entry.getKey())) charts.add(target.toAbsolutePath().normalize());
        }

        for (AppendMove move : moves) {
            if (backups.contains(move.target()) || (move.backup() != null && directories.contains(move.backup()))) {
                throw new IOException("Append conflicts with backup: " + move.target());
            }
        }
        applyAppend(moves, directories);
        return charts;
    }

    private static void collectMissingParents(Path parent, Set<Path> directories) throws IOException {
        Deque<Path> missing = new ArrayDeque<>();
        while (!directories.contains(parent) && Files.notExists(parent, LinkOption.NOFOLLOW_LINKS)) {
            missing.push(parent);
            parent = parent.getParent();
        }
        if (!directories.contains(parent) && !Files.isDirectory(parent, LinkOption.NOFOLLOW_LINKS)) {
            throw new NotDirectoryException(parent.toString());
        }
        directories.addAll(missing);
    }

    private static void applyAppend(List<AppendMove> moves, Set<Path> directories) throws IOException {
        Deque<UndoAppend> undo = new ArrayDeque<>();
        try {
            for (Path dir : directories) {
                Files.createDirectory(dir);
                undo.push(() -> ChickPkgConfig.deleteWithBackoff(dir));
            }
            for (AppendMove move : moves) {
                Path target = move.target();
                if (move.backup() != null) {
                    Files.move(target, move.backup());
                    undo.push(() -> ChickPkgConfig.moveWithBackoff(move.backup(), target));
                }
                Files.move(move.staged(), target);
                if (move.backup() == null) undo.push(() -> ChickPkgConfig.deleteWithBackoff(target));
            }
        } catch (IOException | RuntimeException failure) {
            for (UndoAppend action : undo) {
                try {
                    action.run();
                } catch (IOException | RuntimeException rollback) {
                    failure.addSuppressed(rollback);
                }
            }
            throw failure;
        }
    }

    private static Path findExistingChart(ChickPkgConfig.State state, Path ipfsRoot, String sha256, String md5) {
        for (ChickPkgConfig.State.PackageRecord rec : state.packages.values()) {
            String rel = null;
            if (sha256 != null) rel = rec.chartHashIndex.get("sha256:" + sha256.toLowerCase(Locale.ROOT));
            if (rel == null && md5 != null) rel = rec.chartHashIndex.get("md5:" + md5.toLowerCase(Locale.ROOT));
            if (rel != null) {
                try {
                    Path p = PathSafety.resolveContained(ipfsRoot.resolve(rec.name), rel);
                    if (Files.isRegularFile(p, LinkOption.NOFOLLOW_LINKS) && matchesChartHash(p, sha256, md5)) {
                        return p.toAbsolutePath().normalize();
                    }
                } catch (IOException ignored) {}
            }
        }
        return null;
    }

    private static Path findBaseFolderByParentMd5(ChickPkgConfig.State state, Path ipfsRoot, List<String> parentMd5) {
        if (parentMd5 == null || parentMd5.isEmpty()) return null;
        for (String h : parentMd5) {
            Path p = findExistingChart(state, ipfsRoot, null, h);
            if (p != null) return p.getParent();
        }
        return null;
    }

    private static void collectChartsUnder(Path dir, List<Path> out) throws IOException {
        if (!Files.isDirectory(dir, LinkOption.NOFOLLOW_LINKS)) return;
        try (var walk = Files.walk(dir)) {
            walk.filter(p -> Files.isRegularFile(p, LinkOption.NOFOLLOW_LINKS))
                    .filter(p -> PathSafety.isChartPath(p.getFileName().toString()))
                    .map(p -> p.toAbsolutePath().normalize())
                    .forEach(out::add);
        }
    }

    /** Skips optional UTF-8 BOM (EF BB BF) and leading whitespace before checking for JSON '{'. */
    private static boolean looksLikeJson(Path file) throws IOException {
        try (InputStream in = Files.newInputStream(file, LinkOption.NOFOLLOW_LINKS)) {
            byte[] head = in.readNBytes(64);
            int idx = 0;
            if (head.length >= 3 && (head[0] & 0xFF) == 0xEF && (head[1] & 0xFF) == 0xBB && (head[2] & 0xFF) == 0xBF) {
                idx = 3;
            }
            while (idx < head.length) {
                int b = head[idx++] & 0xFF;
                if (b == ' ' || b == '\t' || b == '\r' || b == '\n') continue;
                return b == '{';
            }
        }
        return false;
    }

    private static boolean matchesChartHash(Path file, String sha256, String md5) {
        try {
            if (Files.size(file) > MAX_CHART_BYTES) return false;
            if (sha256 == null || sha256.isBlank()) {
                return md5 != null && md5.equalsIgnoreCase(PackageService.md5OfFile(file));
            }
            MessageDigest s256 = MessageDigest.getInstance("SHA-256");
            byte[] buf = new byte[64 * 1024];
            try (InputStream in = Files.newInputStream(file, LinkOption.NOFOLLOW_LINKS)) {
                int n;
                while ((n = in.read(buf)) > 0) s256.update(buf, 0, n);
            }
            return sha256.equalsIgnoreCase(HexFormat.of().formatHex(s256.digest()));
        } catch (IOException | NoSuchAlgorithmException e) {
            return false;
        }
    }
}
