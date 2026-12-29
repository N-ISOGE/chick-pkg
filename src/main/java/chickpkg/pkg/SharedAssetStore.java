package chickpkg.pkg;

import chickpkg.ipfs.PathSafety;

import java.io.IOException;
import java.nio.file.*;
import java.util.Locale;
import java.util.UUID;
import java.util.regex.Pattern;

/**
 * Content-addressed shared asset store under {@code <ipfsRoot>/.assets/<sha256[0..1]>/<sha256>}.
 * Uses hard links (with copy fallback) so identical files shared across parent/child/sibling packages
 * consume a single physical copy on disk without introducing symlinks rejected by {@link PathSafety}.
 */
final class SharedAssetStore {
    static final String ASSETS_DIR_NAME = ".assets";
    private static final Pattern HEX_SHA256 = Pattern.compile("[0-9a-f]{64}");

    private SharedAssetStore() {}

    static boolean isValidSha256(String sha256) {
        return sha256 != null && HEX_SHA256.matcher(sha256.trim().toLowerCase(Locale.ROOT)).matches();
    }

    static String normalizeSha256(String sha256) throws IOException {
        if (!isValidSha256(sha256)) {
            throw new IOException("Invalid SHA-256 hash: " + sha256);
        }
        return sha256.trim().toLowerCase(Locale.ROOT);
    }

    static String parentFileOwnerKey(String packageId, String relPath) {
        return packageId + ":" + relPath;
    }

    static String childFileOwnerKey(String packageId, String subIdChain, String childRelPath) {
        return packageId + "/" + subIdChain + ":" + childRelPath;
    }

    static boolean ownerBelongsToPackage(String ownerKey, String packageId) {
        if (ownerKey == null || packageId == null || packageId.isBlank()) return false;
        return ownerKey.startsWith(packageId + ":") || ownerKey.startsWith(packageId + "/");
    }

    static Path blobPath(Path ipfsRoot, String sha256) throws IOException {
        String norm = normalizeSha256(sha256);
        Path assetsDir = PathSafety.validateContainedChildDir(ipfsRoot, ASSETS_DIR_NAME);
        return PathSafety.resolveContained(assetsDir, norm.substring(0, 2) + "/" + norm);
    }

    /** Returns true iff the content-addressed blob exists as a regular file and its actual SHA-256 matches. */
    static boolean hasValidBlob(Path ipfsRoot, String sha256) throws IOException {
        if (!isValidSha256(sha256)) return false;
        Path blob = blobPath(ipfsRoot, sha256);
        if (!Files.isRegularFile(blob, LinkOption.NOFOLLOW_LINKS)) return false;
        return ThreeWayDiff.sha256OfFile(blob).equalsIgnoreCase(sha256);
    }

    /** Hard-links {@code dst} to the validated blob in {@code .assets} (falling back to copy if unsupported). */
    static void linkOrCopyFromBlob(Path ipfsRoot, String sha256, Path dst) throws IOException {
        Path blob = blobPath(ipfsRoot, sha256);
        Files.createDirectories(dst.getParent());
        if (Files.exists(dst, LinkOption.NOFOLLOW_LINKS)) {
            ChickPkgConfig.deleteWithBackoff(dst);
        }
        try {
            Files.createLink(dst, blob);
        } catch (UnsupportedOperationException | IOException e) {
            ChickPkgConfig.copyWithBackoff(blob, dst);
        }
    }

    /**
     * Ensures {@code .assets/<prefix>/<sha256>} contains a valid blob copied/linked from {@code src},
     * and replaces {@code src} with a hard link to the blob when possible so subsequent atomic moves
     * into {@code packageDir} share the single physical inode.
     *
     * @return {@code true} if a new blob file was created in {@code .assets}, {@code false} if a valid blob already existed.
     */
    static boolean materializeBlobAndLink(Path ipfsRoot, String sha256, Path src) throws IOException {
        String norm = normalizeSha256(sha256);
        Path blob = blobPath(ipfsRoot, norm);
        boolean created = false;
        if (!hasValidBlob(ipfsRoot, norm)) {
            Files.createDirectories(blob.getParent());
            Path tmp = blob.resolveSibling(norm + ".tmp-" + UUID.randomUUID());
            try {
                try {
                    Files.createLink(tmp, src);
                } catch (UnsupportedOperationException | IOException linkErr) {
                    ChickPkgConfig.copyWithBackoff(src, tmp);
                }
                ChickPkgConfig.moveWithBackoff(tmp, blob);
                created = true;
            } finally {
                Files.deleteIfExists(tmp);
            }
        }
        // Ensure src itself points to the shared blob inode when hard links are supported.
        try {
            if (!Files.isSameFile(src, blob)) {
                Path relink = src.resolveSibling(src.getFileName().toString() + ".lnk-" + UUID.randomUUID());
                try {
                    Files.createLink(relink, blob);
                    ChickPkgConfig.moveWithBackoff(relink, src);
                } finally {
                    Files.deleteIfExists(relink);
                }
            }
        } catch (UnsupportedOperationException | IOException ignored) {
            // Filesystem does not support hard links; keep independent copy at src.
        }
        return created;
    }

    /** Deletes the physical blob only when no owners remain in {@code state.sharedAssets}. */
    static boolean deleteBlobIfUnreferenced(Path ipfsRoot, ChickPkgConfig.State state, String sha256) throws IOException {
        if (!isValidSha256(sha256)) return false;
        String norm = sha256.trim().toLowerCase(Locale.ROOT);
        var rec = state == null ? null : state.sharedAssets.get(norm);
        if (rec != null && !rec.owners.isEmpty()) return false;
        Path blob = blobPath(ipfsRoot, norm);
        if (!Files.exists(blob, LinkOption.NOFOLLOW_LINKS)) return false;
        boolean deleted = ChickPkgConfig.deleteWithBackoff(blob);
        // Best-effort cleanup of empty 2-char shard directory
        Path shardDir = blob.getParent();
        if (shardDir != null && Files.isDirectory(shardDir, LinkOption.NOFOLLOW_LINKS)) {
            try (var entries = Files.list(shardDir)) {
                if (entries.findAny().isEmpty()) {
                    Files.deleteIfExists(shardDir);
                }
            } catch (IOException ignored) {}
        }
        return deleted;
    }
}
