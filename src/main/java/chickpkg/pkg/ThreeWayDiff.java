package chickpkg.pkg;

import chickpkg.ipfs.PathSafety;

import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.attribute.BasicFileAttributes;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.*;

/**
 * OSTree-style 3-way SHA-256 diff planner:
 * - H1 == H2 with local edits -> keep user's local edit untouched
 * - Case-only renames (A.bms -> a.bms) -> handled safely on both case-insensitive (NTFS/APFS) and case-sensitive (POSIX) filesystems
 * - Policy exclusions can be restored while user deletions remain absent
 */
public final class ThreeWayDiff {

    public enum ActionKind {
        DOWNLOAD_NEW,
        DOWNLOAD_UPDATE,
        BACKUP_ORIG_AND_UPDATE,
        KEEP_UNCHANGED_UPSTREAM_LOCAL_EDIT,
        SKIP_PRESERVED_CONFLICT,
        SKIP_DELETED_BGA,
        SKIP_EXCLUDED_BGA,
        DELETE_MANAGED,
        KEEP_MODIFIED_ON_REMOVAL
    }

    public record PlannedAction(String path, ActionKind kind, ChickPkgManifest.FileEntry targetFile, String detail) {}

    public record DiffPlan(List<PlannedAction> actions, List<String> warnings, long estimatedDownloadBytes) {
        public List<PlannedAction> downloads() {
            return actions.stream().filter(a ->
                    a.kind() == ActionKind.DOWNLOAD_NEW
                    || a.kind() == ActionKind.DOWNLOAD_UPDATE
                    || a.kind() == ActionKind.BACKUP_ORIG_AND_UPDATE).toList();
        }

        public List<PlannedAction> deletions() {
            return actions.stream().filter(a -> a.kind() == ActionKind.DELETE_MANAGED).toList();
        }

        public Set<String> excludedBgaPaths() {
            Set<String> set = new HashSet<>();
            for (PlannedAction a : actions) {
                if (a.kind() == ActionKind.SKIP_EXCLUDED_BGA
                        || (a.kind() == ActionKind.DELETE_MANAGED && a.targetFile() != null)) set.add(a.path());
            }
            return set;
        }
    }

    private ThreeWayDiff() {}

    private static BasicFileAttributes readRegularAttrs(Path path) {
        try {
            BasicFileAttributes attrs = Files.readAttributes(path, BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS);
            return attrs.isRegularFile() ? attrs : null;
        } catch (IOException e) {
            return null;
        }
    }

    public static DiffPlan compute(
            Map<String, ChickPkgConfig.State.ManagedFile> prevFiles,
            Map<String, ChickPkgManifest.FileEntry> nextFiles,
            Path packageDir,
            boolean includeBga,
            boolean preserveOrig
    ) throws IOException {
        return compute(prevFiles, nextFiles, packageDir, includeBga, preserveOrig, Map.of());
    }

    static DiffPlan compute(Map<String, ChickPkgConfig.State.ManagedFile> prevFiles,
            Map<String, ChickPkgManifest.FileEntry> nextFiles, Path packageDir, boolean includeBga,
            boolean preserveOrig, Map<String, PackageIndexStore.CachedStat> cache) throws IOException {
        Map<String, ChickPkgConfig.State.ManagedFile> prev = prevFiles == null ? Map.of() : prevFiles;
        // Case-insensitive lookup for case-only rename detection
        Map<String, String> prevLowerToExact = new HashMap<>();
        for (String k : prev.keySet()) prevLowerToExact.put(k.toLowerCase(Locale.ROOT), k);
        Map<String, String> nextLowerToExact = new HashMap<>();
        for (String k : nextFiles.keySet()) nextLowerToExact.put(k.toLowerCase(Locale.ROOT), k);

        List<PlannedAction> actions = new ArrayList<>();
        List<String> warnings = new ArrayList<>();
        long downloadBytes = 0;

        for (ChickPkgManifest.FileEntry next : nextFiles.values()) {
            String rel = next.path();
            String ciPrev = null;
            ChickPkgConfig.State.ManagedFile old = prev.get(rel);
            if (old == null) {
                ciPrev = prevLowerToExact.get(rel.toLowerCase(Locale.ROOT));
                if (ciPrev != null) old = prev.get(ciPrev);
            }
            Path localPath = PathSafety.resolveContained(packageDir, rel);
            BasicFileAttributes localAttrs = readRegularAttrs(localPath);
            boolean existsLocal = localAttrs != null;
            // Hints may skip an unchanged file only. Never authorize an overwrite or deletion from a stat.
            var hint = cache.get(rel);
            if (hint != null && existsLocal && old != null && old.state() == ChickPkgConfig.FileState.MANAGED
                    && (includeBga || next.category() != ChickPkgManifest.Category.BGA)
                    && hint.sha256().equalsIgnoreCase(old.sha256()) && hint.sha256().equalsIgnoreCase(next.sha256())
                    && hint.size() == next.fileSize() && localAttrs.size() == hint.size()
                    && localAttrs.lastModifiedTime().toMillis() == hint.mtimeMs())
                continue;

            // On case-sensitive filesystems, a case-only rename has localPath absent while oldPath still exists.
            Path oldPath = null;
            BasicFileAttributes oldAttrs = null;
            if (!existsLocal && ciPrev != null && !ciPrev.equals(rel)) {
                oldPath = PathSafety.resolveContained(packageDir, ciPrev);
                oldAttrs = readRegularAttrs(oldPath);
            }

            String localSha = null;
            boolean targetShaKnown = next.sha256() != null && !next.sha256().isBlank();
            boolean oldShaKnown = old != null && old.sha256() != null && !old.sha256().isBlank();

            if (next.category() == ChickPkgManifest.Category.BGA) {
                if (!existsLocal && oldAttrs == null && old != null && old.category() == ChickPkgManifest.Category.BGA
                        && old.state() != ChickPkgConfig.FileState.EXCLUDED_BY_POLICY) {
                    actions.add(new PlannedAction(rel, ActionKind.SKIP_DELETED_BGA, next, "User deleted BGA"));
                    continue;
                }
                if (includeBga && existsLocal && old != null && old.sha256().isBlank()) {
                    boolean matchesTarget = targetShaKnown
                            && (next.fileSize() < 0 || localAttrs.size() == next.fileSize());
                    if (matchesTarget) {
                        localSha = sha256OfFile(localPath);
                        matchesTarget = next.sha256().equalsIgnoreCase(localSha);
                    }
                    if (!matchesTarget) {
                        actions.add(new PlannedAction(rel, ActionKind.SKIP_PRESERVED_CONFLICT, next, "Unverified local BGA kept"));
                        continue;
                    }
                }
                if (!includeBga) {
                    if (!existsLocal) {
                        actions.add(new PlannedAction(rel, ActionKind.SKIP_EXCLUDED_BGA, next, "BGA disabled"));
                    } else if (old != null && old.category() == ChickPkgManifest.Category.BGA
                            && old.state() == ChickPkgConfig.FileState.MANAGED
                            && oldShaKnown
                            && (old.fileSize() < 0 || localAttrs.size() == old.fileSize())) {
                        if (localSha == null) localSha = sha256OfFile(localPath);
                        if (localSha.equalsIgnoreCase(old.sha256())) {
                            actions.add(new PlannedAction(rel, ActionKind.DELETE_MANAGED, next, "BGA disabled"));
                        } else {
                            actions.add(new PlannedAction(rel, ActionKind.SKIP_PRESERVED_CONFLICT, next, "Local BGA kept"));
                        }
                    } else {
                        actions.add(new PlannedAction(rel, ActionKind.SKIP_PRESERVED_CONFLICT, next, "Local BGA kept"));
                    }
                    continue;
                }
            }

            if (existsLocal && targetShaKnown && (next.fileSize() < 0 || localAttrs.size() == next.fileSize())) {
                if (localSha == null) localSha = sha256OfFile(localPath);
                if (next.sha256().equalsIgnoreCase(localSha)) {
                    continue;
                }
            }

            if (old == null) {
                if (!existsLocal) {
                    actions.add(new PlannedAction(rel, ActionKind.DOWNLOAD_NEW, next, "New file"));
                    downloadBytes = Math.addExact(downloadBytes, Math.max(0, next.fileSize()));
                } else if (next.preserve()) {
                    actions.add(new PlannedAction(rel, ActionKind.SKIP_PRESERVED_CONFLICT, next, "Existing untracked file preserved"));
                    warnings.add("Preserved existing local file (preserve=true): " + rel);
                } else if (preserveOrig) {
                    actions.add(new PlannedAction(rel, ActionKind.BACKUP_ORIG_AND_UPDATE, next, "Backup existing file to .orig"));
                    downloadBytes = Math.addExact(downloadBytes, Math.max(0, next.fileSize()));
                    warnings.add("Local file differs from new package; backing up to .orig: " + rel);
                } else {
                    actions.add(new PlannedAction(rel, ActionKind.SKIP_PRESERVED_CONFLICT, next, "Local file conflict skipped"));
                    warnings.add("Skipped conflicting local file: " + rel);
                }
                continue;
            }

            // Case-only rename on a case-sensitive filesystem: inspect oldPath for local edits before downloading.
            if (!existsLocal && oldAttrs != null) {
                boolean oldMatchesPrev = oldShaKnown
                        && (old.fileSize() < 0 || oldAttrs.size() == old.fileSize())
                        && old.sha256().equalsIgnoreCase(sha256OfFile(oldPath));
                if (oldMatchesPrev) {
                    actions.add(new PlannedAction(rel, ActionKind.DOWNLOAD_UPDATE, next, "Update H1->H2"));
                    downloadBytes = Math.addExact(downloadBytes, Math.max(0, next.fileSize()));
                } else if (oldShaKnown && targetShaKnown && old.sha256().equalsIgnoreCase(next.sha256())) {
                    actions.add(new PlannedAction(rel, ActionKind.KEEP_UNCHANGED_UPSTREAM_LOCAL_EDIT, next, "Upstream unchanged; keeping user edit"));
                } else if (next.preserve()) {
                    actions.add(new PlannedAction(rel, ActionKind.SKIP_PRESERVED_CONFLICT, next, "User edit preserved (preserve=true)"));
                    warnings.add("Preserved user-modified file (preserve=true): " + rel);
                } else if (preserveOrig) {
                    actions.add(new PlannedAction(rel, ActionKind.BACKUP_ORIG_AND_UPDATE, next, "User edit backed up to .orig"));
                    downloadBytes = Math.addExact(downloadBytes, Math.max(0, next.fileSize()));
                    warnings.add("User-modified file backed up to .orig before update: " + rel);
                } else {
                    actions.add(new PlannedAction(rel, ActionKind.SKIP_PRESERVED_CONFLICT, next, "User edit kept (preserveOrig=false)"));
                    warnings.add("Kept user-modified file: " + rel);
                }
                continue;
            }

            // Upstream unchanged (H1 == H2) and local file exists (user edited it) -> keep user edit untouched!
            if (existsLocal && oldShaKnown && targetShaKnown && old.sha256().equalsIgnoreCase(next.sha256())) {
                actions.add(new PlannedAction(rel, ActionKind.KEEP_UNCHANGED_UPSTREAM_LOCAL_EDIT, next, "Upstream unchanged; keeping user edit"));
                continue;
            }

            boolean localMatchesPrev = false;
            if (existsLocal && oldShaKnown && (old.fileSize() < 0 || localAttrs.size() == old.fileSize())) {
                if (localSha == null) localSha = sha256OfFile(localPath);
                localMatchesPrev = old.sha256().equalsIgnoreCase(localSha);
            }
            if (!existsLocal || localMatchesPrev) {
                actions.add(new PlannedAction(rel, ActionKind.DOWNLOAD_UPDATE, next, "Update H1->H2"));
                downloadBytes = Math.addExact(downloadBytes, Math.max(0, next.fileSize()));
            } else {
                if (next.preserve()) {
                    actions.add(new PlannedAction(rel, ActionKind.SKIP_PRESERVED_CONFLICT, next, "User edit preserved (preserve=true)"));
                    warnings.add("Preserved user-modified file (preserve=true): " + rel);
                } else if (preserveOrig) {
                    actions.add(new PlannedAction(rel, ActionKind.BACKUP_ORIG_AND_UPDATE, next, "User edit backed up to .orig"));
                    downloadBytes = Math.addExact(downloadBytes, Math.max(0, next.fileSize()));
                    warnings.add("User-modified file backed up to .orig before update: " + rel);
                } else {
                    actions.add(new PlannedAction(rel, ActionKind.SKIP_PRESERVED_CONFLICT, next, "User edit kept (preserveOrig=false)"));
                    warnings.add("Kept user-modified file: " + rel);
                }
            }
        }

        // Files present in H1 but removed in H2 (skip case-only renames only when both paths refer to the same physical regular file)
        boolean removedChart = false;
        for (var entry : prev.entrySet()) {
            String rel = entry.getKey();
            if (nextFiles.containsKey(rel)) continue;
            ChickPkgConfig.State.ManagedFile old = entry.getValue();
            Path localPath = PathSafety.resolveContained(packageDir, rel);
            BasicFileAttributes localAttrs = readRegularAttrs(localPath);
            if (localAttrs == null) continue;
            String nextExact = nextLowerToExact.get(rel.toLowerCase(Locale.ROOT));
            if (nextExact != null) {
                Path nextPath = PathSafety.resolveContained(packageDir, nextExact);
                BasicFileAttributes nextAttrs = readRegularAttrs(nextPath);
                if (nextAttrs != null && Files.isSameFile(localPath, nextPath)) {
                    // Case-only rename on case-insensitive FS (NTFS/APFS): same physical file, do NOT delete!
                    continue;
                }
            }
            boolean oldShaKnown = old.sha256() != null && !old.sha256().isBlank();
            boolean matchesOld = oldShaKnown
                    && (old.fileSize() < 0 || localAttrs.size() == old.fileSize())
                    && old.sha256().equalsIgnoreCase(sha256OfFile(localPath));
            if (matchesOld) {
                actions.add(new PlannedAction(rel, ActionKind.DELETE_MANAGED, null, "Removed in new manifest"));
                if (PathSafety.isChartPath(rel)) removedChart = true;
            } else {
                actions.add(new PlannedAction(rel, ActionKind.KEEP_MODIFIED_ON_REMOVAL, null, "User modified removed file; kept"));
                warnings.add("Package removed file but local edits exist; keeping: " + rel);
            }
        }
        if (removedChart) {
            warnings.add("Charts were removed from " + packageDir + ". Run Song DB Update in beatoraja launcher to clear stale DB entries.");
        }

        return new DiffPlan(List.copyOf(actions), List.copyOf(warnings), downloadBytes);
    }

    static String sha256OfText(String text) {
        try {
            MessageDigest md = MessageDigest.getInstance("SHA-256");
            return HexFormat.of().formatHex(md.digest(text.getBytes(java.nio.charset.StandardCharsets.UTF_8)));
        } catch (NoSuchAlgorithmException e) {
            throw new AssertionError(e);
        }
    }

    public static String sha256OfFile(Path file) throws IOException {
        return hashFile(file, false).sha256();
    }

    record Hashes(String sha256, String md5) {}

    /** MD5 is a legacy chart lookup key. SHA-256 authenticates the same bytes. */
    @SuppressWarnings("java:S4790")
    static Hashes hashFile(Path file, boolean chart) throws IOException {
        try {
            MessageDigest md = MessageDigest.getInstance("SHA-256");
            MessageDigest legacy = chart ? MessageDigest.getInstance("MD5") : null;
            byte[] buf = new byte[64 * 1024];
            try (InputStream in = Files.newInputStream(file, LinkOption.NOFOLLOW_LINKS)) {
                int n;
                while ((n = in.read(buf)) > 0) {
                    md.update(buf, 0, n);
                    if (legacy != null) legacy.update(buf, 0, n);
                }
            }
            return new Hashes(HexFormat.of().formatHex(md.digest()),
                    legacy == null ? "" : HexFormat.of().formatHex(legacy.digest()));
        } catch (NoSuchAlgorithmException e) {
            throw new AssertionError(e);
        }
    }
}
