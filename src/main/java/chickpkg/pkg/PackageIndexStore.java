package chickpkg.pkg;

import chickpkg.ipfs.PathSafety;
import chickpkg.json.JsonCodec;
import chickpkg.util.AtomicFiles;

import java.io.IOException;
import java.nio.file.*;
import java.util.*;

/** Per-subscription metadata. Generation writers and readers share the service data lock. */
public final class PackageIndexStore {
    private PackageIndexStore() {}

    public record StoredIndex(String id, String rootCid, long resolvedAtEpochMs, boolean signed, boolean stale,
            String signerIpnsId, long signedAtEpochMs, String signedFilesDigest, ChickPkgIndex index) {
        Map<String, Object> toMap() {
            var map = new LinkedHashMap<String, Object>();
            map.put("id", id);
            map.put("rootCid", rootCid);
            map.put("resolvedAtEpochMs", resolvedAtEpochMs);
            map.put("signed", signed);
            map.put("stale", stale);
            map.put("signerIpnsId", signerIpnsId);
            map.put("signedAtEpochMs", signedAtEpochMs);
            map.put("signedFilesDigest", signedFilesDigest);
            map.put("index", index.toMap());
            return map;
        }
    }

    public record CachedStat(long size, long mtimeMs, String sha256) {}
    public record StatCache(String rootCid, String signedFilesDigest, String ipfsRoot,
            Map<String, CachedStat> entries) {
        public StatCache {
            entries = Map.copyOf(entries);
        }
    }

    private static Path artifact(Path dataDir, String folder, String id) throws IOException {
        if (!PathSafety.validatePackageName(id).equals(id))
            throw new IOException("Invalid package artifact id");
        Path dir = PathSafety.validateContainedChildDir(dataDir, folder);
        return PathSafety.resolveContained(dir, id + ".json");
    }

    static void validateGenerationPaths(Path dataDir, String id) throws IOException {
        for (String folder : List.of("indexes", "signatures")) {
            Path path = artifact(dataDir, folder, id);
            if (Files.exists(path, LinkOption.NOFOLLOW_LINKS) && !Files.isRegularFile(path, LinkOption.NOFOLLOW_LINKS))
                throw new IOException("Invalid generation path: " + path);
        }
    }

    private static Optional<String> read(Path file) throws IOException {
        if (Files.notExists(file, LinkOption.NOFOLLOW_LINKS)) return Optional.empty();
        if (!Files.isRegularFile(file, LinkOption.NOFOLLOW_LINKS)) throw new IOException("Invalid artifact: " + file);
        return Optional.of(Files.readString(file));
    }

    public static void saveVerifiedGeneration(Path dataDir, StoredIndex stored, String rawSignatureJson)
            throws IOException {
        String id = stored.id();
        Path index = artifact(dataDir, "indexes", id);
        Path signature = artifact(dataDir, "signatures", id);
        if (stored.signed() != (rawSignatureJson != null)) throw new IOException("Incomplete generation");
        String json = JsonCodec.stringifyPretty(stored.toMap());
        var previous = read(signature);
        invalidateStatCache(dataDir, id);
        // Publish the index last. A crash between replacements leaves a detectable incomplete pair.
        writeSignature(signature, rawSignatureJson);
        try {
            AtomicFiles.writeAtomicDurable(index, json);
        } catch (IOException failure) {
            try {
                writeSignature(signature, previous.orElse(null));
            } catch (IOException restore) {
                failure.addSuppressed(restore);
            }
            throw failure;
        }
    }

    private static void writeSignature(Path path, String text) throws IOException {
        if (text == null) AtomicFiles.deleteWithBackoff(path);
        else AtomicFiles.writeAtomicDurable(path, text);
    }

    public static Optional<StoredIndex> loadIndex(Path dataDir, String id) throws IOException {
        var json = read(artifact(dataDir, "indexes", id));
        if (json.isEmpty()) return Optional.empty();
        try {
            var map = JsonCodec.parseObject(json.get());
            if (!id.equals(map.get("id")) || !(map.get("rootCid") instanceof String cid) || cid.isBlank()
                    || !(map.get("resolvedAtEpochMs") instanceof Long resolved) || resolved < 0
                    || !(map.get("signed") instanceof Boolean signed) || !(map.get("stale") instanceof Boolean stale)
                    || !(map.get("signerIpnsId") instanceof String signer)
                    || !(map.get("signedAtEpochMs") instanceof Long signedAt) || signedAt < 0
                    || !(map.get("signedFilesDigest") instanceof String digest))
                throw new IOException("Invalid stored index for " + id);
            var index = ChickPkgIndex.fromMap(JsonCodec.asObject(map, "index"));
            return Optional.of(new StoredIndex(id, cid, resolved, signed, stale, signer, signedAt, digest, index));
        } catch (IllegalArgumentException e) {
            throw new IOException("Invalid stored package index", e);
        }
    }

    public static Optional<String> loadSignature(Path dataDir, String id) throws IOException {
        return read(artifact(dataDir, "signatures", id));
    }

    public static void markStale(Path dataDir, String id) throws IOException {
        setStale(dataDir, id, true);
    }

    public static void clearStale(Path dataDir, String id) throws IOException {
        setStale(dataDir, id, false);
    }

    private static void setStale(Path dataDir, String id, boolean stale) throws IOException {
        var current = loadIndex(dataDir, id);
        if (current.isEmpty() || current.get().stale() == stale) return;
        var map = current.get().toMap();
        map.put("stale", stale);
        AtomicFiles.writeAtomicDurable(artifact(dataDir, "indexes", id), JsonCodec.stringifyPretty(map));
    }

    public static void deletePackageArtifacts(Path dataDir, String id) throws IOException {
        invalidateStatCache(dataDir, id);
        AtomicFiles.deleteWithBackoff(artifact(dataDir, "indexes", id));
        AtomicFiles.deleteWithBackoff(artifact(dataDir, "signatures", id));
    }

    public static Map<String, CachedStat> loadStatCache(Path dataDir, String id, String expectedRootCid,
            String expectedDigest, String expectedIpfsRoot) {
        try {
            var json = read(artifact(dataDir, "cache", id));
            if (json.isEmpty()) return Map.of();
            var map = JsonCodec.parseObject(json.get());
            if (!expectedRootCid.equals(map.get("rootCid")) || !expectedDigest.equals(map.get("signedFilesDigest"))
                    || !expectedIpfsRoot.equals(map.get("ipfsRoot"))) return Map.of();
            var entries = JsonCodec.asObject(map, "entries");
            if (entries == null) return Map.of();
            var result = new HashMap<String, CachedStat>();
            for (var entry : entries.entrySet()) {
                String path = entry.getKey();
                if (!path.equals(PathSafety.normalizeRelativePath(path)) || !(entry.getValue() instanceof Map<?, ?> stat)
                        || !(stat.get("size") instanceof Long size) || size < 0
                        || !(stat.get("mtimeMs") instanceof Long mtime)
                        || !(stat.get("sha256") instanceof String sha) || !sha.matches("[0-9a-fA-F]{64}"))
                    return Map.of();
                result.put(path, new CachedStat(size, mtime, sha));
            }
            PathSafety.checkCaseCollisions(result.keySet());
            return Map.copyOf(result);
        } catch (IOException | RuntimeException ignored) {
            return Map.of();
        }
    }

    public static void saveStatCache(Path dataDir, String id, StatCache cache) {
        try {
            var entries = new LinkedHashMap<String, Object>();
            cache.entries().forEach((path, stat) -> entries.put(path, Map.of(
                    "size", stat.size(), "mtimeMs", stat.mtimeMs(), "sha256", stat.sha256())));
            var map = Map.of("rootCid", cache.rootCid(), "signedFilesDigest", cache.signedFilesDigest(),
                    "ipfsRoot", cache.ipfsRoot(), "entries", entries);
            AtomicFiles.writeAtomicDurable(artifact(dataDir, "cache", id), JsonCodec.stringify(map));
        } catch (IOException | RuntimeException ignored) {
            // Cache availability never gates installation.
        }
    }

    public static void invalidateStatCache(Path dataDir, String id) {
        try {
            Files.deleteIfExists(artifact(dataDir, "cache", id));
        } catch (IOException | RuntimeException ignored) {
            // A cache hit can only skip work for an unchanged, managed file.
        }
    }
}
