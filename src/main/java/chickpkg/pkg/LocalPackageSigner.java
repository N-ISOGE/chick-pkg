package chickpkg.pkg;

import chickpkg.crypto.ChickPkgKeyStore;
import chickpkg.crypto.KeyScope;
import chickpkg.crypto.PackageSigner;
import chickpkg.crypto.PackageSigner.AuthoringState;
import chickpkg.crypto.PackageSigner.SignedEnvelope;
import chickpkg.crypto.PackageSigner.VerificationResult;
import chickpkg.crypto.PublisherProfileMeta;
import chickpkg.ipfs.KuboClient;
import chickpkg.ipfs.PathSafety;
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
 * offline {@link PackageSigner} core, and atomically replaces the index with its embedded signature.
 */
public final class LocalPackageSigner {
    private LocalPackageSigner() {}

    /** Covers the TOML and payload, excluding derived index and signature metadata. */
    public static String computeFilesDigest(Map<String, ChickPkgManifest.FileEntry> files) {
        List<PackageSigner.DigestEntry> entries = new ArrayList<>(files.size());
        for (var e : files.entrySet()) {
            if (ChickPkgIndex.FILE_NAME.equalsIgnoreCase(e.getKey())) continue;
            ChickPkgManifest.FileEntry f = e.getValue();
            entries.add(new PackageSigner.DigestEntry(f.path(), f.fileSize(), f.sha256(),
                    f.category().wireValue(), f.preserve()));
        }
        return PackageSigner.computeFilesDigest(entries);
    }

    public static SignedEnvelope signLocalPackage(Path packageDir, ChickPkgKeyStore.KeyRecord key) throws IOException {
        return signLocalPackage(packageDir, null, key, 0L, "");
    }

    public static SignedEnvelope signLocalPackage(Path packageDir, Path dataDir, ChickPkgKeyStore.KeyRecord key,
            long minPreviousSignedAt) throws IOException {
        return signLocalPackage(packageDir, dataDir, key, minPreviousSignedAt, "");
    }

    public static SignedEnvelope signLocalPackage(Path packageDir, Path dataDir, ChickPkgKeyStore.KeyRecord key,
            long minPreviousSignedAt, String delegatedIpns) throws IOException {
        var scan = BgaClassifier.scanLocalPackage(packageDir, dataDir);
        return signScan(packageDir, dataDir, scan, key, minPreviousSignedAt, delegatedIpns);
    }

    public static SignedEnvelope signLocalPackage(Path packageDir, Path dataDir,
            BgaClassifier.ClassifiedPackage scanned, ChickPkgKeyStore.KeyRecord key,
            long minPreviousSignedAt, String delegatedIpns) throws IOException {
        return signScan(packageDir, dataDir, Objects.requireNonNull(scanned, "scanned"),
                key, minPreviousSignedAt, delegatedIpns);
    }

    /** Commit a package key binding only after the saved index has passed self-verification. */
    public static SignedEnvelope signWithKeys(Path packageDir, Path dataDir, ChickPkgKeyStore.KeyRecord publisher,
            ChickPkgKeyStore.KeyRecord pointer) throws IOException {
        if (publisher.keyScope() != KeyScope.publisher)
            throw new IOException(ChickPkgKeyStore.ERR_SIGNING_REQUIRES_PUBLISHER);
        var scan = BgaClassifier.scanLocalPackage(packageDir, dataDir);
        String id = scan.metadata().id;
        if (pointer != null) {
            if (pointer.keyScope() != KeyScope.package_scope)
                throw new IOException("IPNS delegation requires a package key");
            ChickPkgKeyStore.checkBinding(dataDir, pointer, id);
        }
        var previous = ChickPkgConfig.State.loadSnapshot(dataDir).published.get(id);
        var signed = signScan(packageDir, dataDir, scan, publisher, previous == null ? 0 : previous.signedAtEpochMs,
                pointer == null ? "" : pointer.ipnsId());
        if (pointer != null) ChickPkgKeyStore.bindPackageId(dataDir, pointer, id);
        return signed;
    }

    static SignedEnvelope signScan(Path packageDir, Path dataDir, BgaClassifier.ClassifiedPackage scan,
            ChickPkgKeyStore.KeyRecord key, long minPreviousSignedAt, String delegatedIpns) throws IOException {
        Path path = PathSafety.resolveContained(packageDir, ChickPkgIndex.FILE_NAME);
        var index = ChickPkgIndex.fromScan(scan, packageDir);
        long previous = minPreviousSignedAt;
        if (Files.isRegularFile(path, LinkOption.NOFOLLOW_LINKS)) {
            try {
                var existing = readIndex(path).signature();
                if (existing != null) previous = Math.max(previous, existing.signedAtEpochMs());
            } catch (IOException invalid) {
                // An explicit sign can repair a malformed index.
            }
        }
        if (previous == Long.MAX_VALUE) throw new IOException("Signature timestamp overflow");
        long now = Math.max(System.currentTimeMillis(), previous + 1);
        var env = PackageSigner.sign(key, index.id(), index.version(), index.packageKind(), index.filesDigest(),
                index.chartsDigest(), index.sabun(), index.subpackages(), delegatedIpns, now);
        String json = index.withSignature(env).toJson();
        if (json.getBytes(StandardCharsets.UTF_8).length > KuboClient.MAX_MANIFEST_BYTES)
            throw new IOException("Package index exceeds size limit");
        AtomicFiles.writeAtomicDurable(path, json);
        String saved = readJson(path);
        if (!json.equals(saved) || !ChickPkgIndex.parse(saved).verify(key.ipnsId(), delegatedIpns).valid())
            throw new IOException("Signature self-verification failed");
        if (dataDir != null) {
            try {
                ChickPkgKeyStore.touchProfileUsage(dataDir, key.keyId(), PublisherProfileMeta.SyncState.LOCAL_ONLY);
            } catch (IOException ignored) {
                // Usage timestamp is non-critical metadata.
            }
        }
        return env;
    }

    private static ChickPkgIndex readIndex(Path path) throws IOException {
        return ChickPkgIndex.parse(readJson(path));
    }

    private static String readJson(Path path) throws IOException {
        if (Files.size(path) > KuboClient.MAX_MANIFEST_BYTES) throw new IOException("Package index exceeds size limit");
        return Files.readString(path);
    }

    public static SignedEnvelope canReuseExistingSignature(Path packageDir, BgaClassifier.ClassifiedPackage scan,
            ChickPkgKeyStore.KeyRecord key) throws IOException {
        return canReuseExistingSignature(packageDir, scan, key, "");
    }

    public static SignedEnvelope canReuseExistingSignature(Path packageDir, BgaClassifier.ClassifiedPackage scan,
            ChickPkgKeyStore.KeyRecord key, String requestedDelegatedIpns) throws IOException {
        if (key.keyScope() != KeyScope.publisher) return null;
        String wantedDelegated = requestedDelegatedIpns == null ? "" : requestedDelegatedIpns;
        Path path = PathSafety.resolveContained(packageDir, ChickPkgIndex.FILE_NAME);
        if (!Files.isRegularFile(path, LinkOption.NOFOLLOW_LINKS)) return null;
        try {
            var index = readIndex(path);
            var env = index.signature();
            if (env == null || !index.verify(key.ipnsId(), wantedDelegated).valid()) return null;
            if (!env.publicKeyB64().equals(key.publicKeyB64()) || !env.ipnsId().equals(key.ipnsId())
                    || !env.keyAlgo().equals(key.keyAlgo()) || !env.keyFormat().equals(PackageSigner.WIRE_KEY_FORMAT)
                    || env.keyScope() != KeyScope.publisher
                    || !env.delegatedIpns().equals(wantedDelegated)) return null;
            return matchesScan(index, scan, packageDir).valid() ? env : null;
        } catch (IOException | IllegalArgumentException invalid) {
            return null;
        }
    }

    /** Verify the signed index first, then compare the authenticated generation to the local files. */
    public static VerificationResult verifyLocalPackage(Path packageDir, String trustedKeyOrIpns) throws IOException {
        return verifyLocalPackage(packageDir, trustedKeyOrIpns, null);
    }

    public static VerificationResult verifyLocalPackage(Path packageDir, String trustedKeyOrIpns,
            String expectedDelegatedIpns) throws IOException {
        Path root = packageDir.toAbsolutePath().normalize();
        BgaClassifier.ClassifiedPackage scanned = BgaClassifier.scanLocalPackage(root);
        Path sigFile = root.resolve(ChickPkgIndex.FILE_NAME);
        KeyScope declared = Objects.requireNonNullElse(scanned.metadata().keyScope, KeyScope.publisher);
        if (!Files.isRegularFile(sigFile, LinkOption.NOFOLLOW_LINKS)) {
            return new VerificationResult(false, "Unsigned package (no index)",
                    "", "", declared, AuthoringState.INDEXED);
        }
        try {
            var index = readIndex(sigFile);
            if (index.signature() == null)
                return new VerificationResult(false, "Unsigned package (no embedded signature)", "", "", declared,
                        AuthoringState.INDEXED);
            var verified = index.verify(trustedKeyOrIpns, expectedDelegatedIpns);
            return verified.valid() ? matchesScan(index, scanned, root) : verified;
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

    private static VerificationResult matchesScan(ChickPkgIndex index, BgaClassifier.ClassifiedPackage scan,
            Path root) throws IOException {
        var env = index.signature();
        var current = ChickPkgIndex.fromScan(scan, root);
        String reason = "OK";
        AuthoringState state = AuthoringState.INVALID;
        if (!current.id().equals(index.id())) reason = "Package id mismatch";
        else if (!current.version().equals(index.version())) reason = "Signed version mismatch";
        else if (!current.packageKind().equals(index.packageKind())) reason = "Signed package_kind mismatch";
        else if (!PackageSigner.sameSubpackages(current.subpackages(), index.subpackages())) {
            reason = "Subpackage references modified after signing (DIRTY)";
            state = AuthoringState.DIRTY;
        } else if (!current.equals(index.withSignature(null))) {
            reason = "Package files modified after signing (DIRTY)";
            state = AuthoringState.DIRTY;
        } else state = AuthoringState.SIGNED;
        return new VerificationResult(state == AuthoringState.SIGNED, reason, env.ipnsId(), env.publicKeyB64(),
                env.keyScope(), state);
    }
}
