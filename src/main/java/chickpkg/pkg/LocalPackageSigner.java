package chickpkg.pkg;

import chickpkg.crypto.ChickPkgKeyStore;
import chickpkg.crypto.KeyScope;
import chickpkg.crypto.PackageSigner;
import chickpkg.crypto.PackageSigner.AuthoringState;
import chickpkg.crypto.PackageSigner.SignedEnvelope;
import chickpkg.crypto.PackageSigner.VerificationResult;
import chickpkg.crypto.PublisherProfileMeta;
import chickpkg.ipfs.KuboClient;
import chickpkg.util.AtomicFiles;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Objects;

/**
 * Signs and verifies a package folder: scans it with {@link BgaClassifier}, feeds the pure value records to the
 * offline {@link PackageSigner} core, and embeds the {@code chick-pkg-sig-v4} signature inside {@code chick-pkg-index.json}.
 */
public final class LocalPackageSigner {
    private LocalPackageSigner() {}

    /** Covers the TOML and payload, excluding derived index and obsolete signature metadata. */
    public static String computeFilesDigest(Map<String, ChickPkgManifest.FileEntry> files) {
        List<PackageSigner.DigestEntry> entries = new ArrayList<>(files.size());
        for (var e : files.entrySet()) {
            if (PackageSigner.OBSOLETE_SIG_FILE_NAME.equalsIgnoreCase(e.getKey())
                    || ChickPkgIndex.FILE_NAME.equalsIgnoreCase(e.getKey())) continue;
            ChickPkgManifest.FileEntry f = e.getValue();
            entries.add(new PackageSigner.DigestEntry(f.path(), f.fileSize(), f.sha256(),
                    f.category().wireValue(), f.preserve()));
        }
        return PackageSigner.computeFilesDigest(entries);
    }

    /**
     * Scans a local package directory, enforces offline {@code publisher} key scope, optionally embeds
     * {@code delegated_ipns} (2nd-tier package IPNS key {@code k51...}), signs canonical v4 payload,
     * and writes the signed {@code chick-pkg-index.json} atomically.
     */
    public static SignedEnvelope signLocalPackage(Path packageDir, ChickPkgKeyStore.KeyRecord key) throws IOException {
        return signLocalPackage(packageDir, null, key, 0L, "");
    }

    public static SignedEnvelope signLocalPackage(Path packageDir, Path dataDir, ChickPkgKeyStore.KeyRecord key,
            long minPreviousSignedAt) throws IOException {
        return signLocalPackage(packageDir, dataDir, key, minPreviousSignedAt, "");
    }

    public static SignedEnvelope signLocalPackage(Path packageDir, Path dataDir, ChickPkgKeyStore.KeyRecord key,
            long minPreviousSignedAt, String delegatedIpns) throws IOException {
        String cleanDelegated = PackageSigner.checkSigningKey(key, delegatedIpns);
        Path normRoot = packageDir.toAbsolutePath().normalize();
        var scanned = BgaClassifier.scanLocalPackage(normRoot, dataDir);
        ChickPkgToml meta = scanned.metadata();
        if (meta.keyScope != null && meta.keyScope != KeyScope.publisher) {
            throw new IOException(ChickPkgKeyStore.ERR_SIGNING_REQUIRES_PUBLISHER);
        }
        String filesDigest = computeFilesDigest(scanned.files());
        Path indexPath = normRoot.resolve(ChickPkgIndex.FILE_NAME);
        long previous = minPreviousSignedAt;
        if (Files.isRegularFile(indexPath, LinkOption.NOFOLLOW_LINKS)) {
            try {
                var existing = ChickPkgIndex.parse(Files.readString(indexPath, StandardCharsets.UTF_8));
                if (existing.signature() != null) {
                    previous = Math.max(previous, existing.signature().signedAtEpochMs());
                }
            } catch (IOException | IllegalArgumentException ignored) {
                // A corrupt index or signature can be repaired by signing again.
            }
        }
        if (previous == Long.MAX_VALUE) throw new IOException("Signature timestamp overflow");
        long now = Math.max(System.currentTimeMillis(), previous + 1);
        SignedEnvelope env = PackageSigner.sign(key, meta.id, meta.version, meta.packageKind.wireValue(),
                filesDigest, meta.sabunBinding, meta.subpackages, cleanDelegated, now);
        ChickPkgIndex signedIndex = ChickPkgIndex.fromScan(scanned, normRoot).withSignature(env);
        String indexJson = signedIndex.toJson();
        if (indexJson.getBytes(StandardCharsets.UTF_8).length > KuboClient.MAX_MANIFEST_BYTES) {
            throw new IOException("Package index exceeds size limit");
        }
        AtomicFiles.writeAtomicDurable(indexPath, indexJson);
        var verification = verifyLocalPackage(normRoot, key.ipnsId(), cleanDelegated.isBlank() ? null : cleanDelegated);
        var reread = ChickPkgIndex.parse(Files.readString(indexPath, StandardCharsets.UTF_8));
        if (!verification.valid() || !env.equals(reread.signature()))
            throw new IOException("Signature self-verification failed: " + verification.reason());
        if (dataDir != null) {
            try {
                ChickPkgKeyStore.touchProfileUsage(dataDir, key.keyId(), PublisherProfileMeta.SyncState.LOCAL_ONLY);
            } catch (IOException ignored) {
                // Usage timestamp is non-critical metadata.
            }
        }
        return env;
    }

    public static SignedEnvelope canReuseExistingSignature(Path packageDir, BgaClassifier.ClassifiedPackage scan,
            ChickPkgKeyStore.KeyRecord key) throws IOException {
        return canReuseExistingSignature(packageDir, scan, key, "");
    }

    public static SignedEnvelope canReuseExistingSignature(Path packageDir, BgaClassifier.ClassifiedPackage scan,
            ChickPkgKeyStore.KeyRecord key, String requestedDelegatedIpns) throws IOException {
        if (key.keyScope() != KeyScope.publisher) return null;
        String wantedDelegated = requestedDelegatedIpns == null ? "" : requestedDelegatedIpns;
        Path path = packageDir.resolve(ChickPkgIndex.FILE_NAME);
        if (!Files.isRegularFile(path, LinkOption.NOFOLLOW_LINKS)) return null;
        try {
            var existing = ChickPkgIndex.parse(Files.readString(path, StandardCharsets.UTF_8));
            var env = existing.signature();
            if (env == null) return null;
            if (!env.publicKeyB64().equals(key.publicKeyB64()) || !env.ipnsId().equals(key.ipnsId())
                    || !env.keyAlgo().equals(key.keyAlgo()) || !env.keyFormat().equals(key.keyFormat())
                    || env.keyScope() != KeyScope.publisher
                    || !env.delegatedIpns().equals(wantedDelegated)) return null;
            return verifyScan(env, scan, key.ipnsId(), wantedDelegated.isBlank() ? null : wantedDelegated).valid()
                    ? env : null;
        } catch (IOException | IllegalArgumentException invalid) {
            return null;
        }
    }

    /** Verifies a local package directory against its embedded signature in chick-pkg-index.json and optional trusted key/IPNS ID. */
    public static VerificationResult verifyLocalPackage(Path packageDir, String trustedKeyOrIpns) throws IOException {
        return verifyLocalPackage(packageDir, trustedKeyOrIpns, null);
    }

    public static VerificationResult verifyLocalPackage(Path packageDir, String trustedKeyOrIpns,
            String expectedDelegatedIpns) throws IOException {
        Path root = packageDir.toAbsolutePath().normalize();
        BgaClassifier.ClassifiedPackage scanned = BgaClassifier.scanLocalPackage(root);
        Path indexFile = root.resolve(ChickPkgIndex.FILE_NAME);
        KeyScope declared = Objects.requireNonNullElse(scanned.metadata().keyScope, KeyScope.publisher);
        if (!Files.isRegularFile(indexFile, LinkOption.NOFOLLOW_LINKS)) {
            return new VerificationResult(false, "Unsigned package (no " + ChickPkgIndex.FILE_NAME + ")",
                    "", "", declared, AuthoringState.INDEXED);
        }
        try {
            ChickPkgIndex idx = ChickPkgIndex.parse(Files.readString(indexFile, StandardCharsets.UTF_8));
            if (idx.signature() == null) {
                return new VerificationResult(false,
                        "Unsigned package (no embedded signature in " + ChickPkgIndex.FILE_NAME + ")",
                        "", "", declared, AuthoringState.INDEXED);
            }
            return verifyScan(idx.signature(), scanned, trustedKeyOrIpns, expectedDelegatedIpns);
        } catch (IOException | IllegalArgumentException e) {
            return new VerificationResult(false, Objects.toString(e.getMessage(), "Invalid signature"), "", "",
                    declared, AuthoringState.INVALID);
        }
    }

    /** Evaluates Layer 3 authoring state for a local package directory. */
    public static AuthoringState evaluateAuthoringState(Path packageDir) throws IOException {
        Path root = packageDir.toAbsolutePath().normalize();
        if (!Files.isRegularFile(root.resolve(ChickPkgToml.FILE_NAME), LinkOption.NOFOLLOW_LINKS)) {
            return AuthoringState.DRAFT;
        }
        if (!Files.isRegularFile(root.resolve(ChickPkgIndex.FILE_NAME), LinkOption.NOFOLLOW_LINKS)) {
            return AuthoringState.INDEXED;
        }
        return verifyLocalPackage(root, null).authoringState();
    }

    private static VerificationResult verifyScan(SignedEnvelope env, BgaClassifier.ClassifiedPackage scan,
            String trusted, String expectedDelegatedIpns) throws IOException {
        var meta = scan.metadata();
        return PackageSigner.verifyEnvelope(env, meta.id, meta.version, meta.packageKind.wireValue(),
                meta.keyScope, computeFilesDigest(scan.files()), meta.sabunBinding, meta.subpackages,
                trusted, expectedDelegatedIpns);
    }
}
