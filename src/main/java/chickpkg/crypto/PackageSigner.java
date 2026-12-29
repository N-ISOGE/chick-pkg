package chickpkg.crypto;

import chickpkg.json.JsonCodec;
import chickpkg.pkg.BgaClassifier;
import chickpkg.pkg.ChickPkgIndex;
import chickpkg.pkg.ChickPkgManifest;
import chickpkg.pkg.ChickPkgToml;
import chickpkg.util.AtomicFiles;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.*;

/**
 * Self-describing package signature creation (2-tier TUF-lite delegation, {@code chick-pkg-sig-v3}),
 * length-prefixed canonical digest computation, crypto-agility metadata (key_algo / key_format),
 * chained subpackage verification, and Layer 3 authoring state evaluation (DRAFT / INDEXED / SIGNED / DIRTY / INVALID).
 */
public final class PackageSigner {
    public static final String SIG_FILE_NAME = "chick-pkg-sig.json";
    public static final int SIG_SCHEMA = 1;
    public static final int DEFAULT_MAX_SUBPACKAGE_DEPTH = 4;
    public static final String PAYLOAD_HEADER = "chick-pkg-sig-v3";

    public enum AuthoringState { DRAFT, INDEXED, SIGNED, DIRTY, INVALID }

    public record SignedEnvelope(
            int schema,
            String id,
            String version,
            String keyAlgo,
            String keyFormat,
            ChickPkgToml.KeyScope keyScope,
            String publicKeyB64,
            String ipnsId,
            String delegatedIpns,
            String filesDigest,
            List<ChickPkgToml.SubpackageRef> subpackages,
            long signedAtEpochMs,
            String signatureB64
    ) {
        public SignedEnvelope {
            delegatedIpns = delegatedIpns == null ? "" : delegatedIpns;
        }

        public SignedEnvelope(
                int schema,
                String id,
                String version,
                String keyAlgo,
                String keyFormat,
                ChickPkgToml.KeyScope keyScope,
                String publicKeyB64,
                String ipnsId,
                String filesDigest,
                List<ChickPkgToml.SubpackageRef> subpackages,
                long signedAtEpochMs,
                String signatureB64
        ) {
            this(schema, id, version, keyAlgo, keyFormat, keyScope, publicKeyB64, ipnsId, "",
                    filesDigest, subpackages, signedAtEpochMs, signatureB64);
        }

        public SignedEnvelope(
                int schema,
                String id,
                String version,
                ChickPkgToml.KeyScope keyScope,
                String publicKeyB64,
                String ipnsId,
                String filesDigest,
                List<ChickPkgToml.SubpackageRef> subpackages,
                long signedAtEpochMs,
                String signatureB64
        ) {
            this(schema, id, version, ChickPkgKeyStore.DEFAULT_KEY_ALGO, ChickPkgKeyStore.DEFAULT_KEY_FORMAT,
                    keyScope, publicKeyB64, ipnsId, "", filesDigest, subpackages, signedAtEpochMs, signatureB64);
        }

        public Map<String, Object> toMap() {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("schema", schema);
            m.put("id", id);
            m.put("version", version);
            m.put("key_algo", keyAlgo);
            m.put("key_format", keyFormat);
            m.put("key_scope", keyScope.wireValue());
            m.put("public_key", publicKeyB64);
            m.put("ipns_id", ipnsId);
            if (!delegatedIpns.isEmpty()) m.put("delegated_ipns", delegatedIpns);
            m.put("files_digest", filesDigest);
            List<Map<String, Object>> subs = new ArrayList<>();
            for (ChickPkgToml.SubpackageRef ref : subpackages) {
                Map<String, Object> sm = new LinkedHashMap<>();
                sm.put("id", ref.id());
                sm.put("path", ref.path());
                sm.put("mode", ref.isPinned() ? "pinned" : (ref.isDynamic() ? "dynamic" : "unresolved"));
                if (!ref.cid().isEmpty()) sm.put("cid", ref.cid());
                if (!ref.ipns().isEmpty()) sm.put("ipns", ref.ipns());
                if (!ref.publicKey().isEmpty()) sm.put("public_key", ref.publicKey());
                subs.add(sm);
            }
            m.put("subpackages", subs);
            m.put("signed_at_epoch_ms", signedAtEpochMs);
            m.put("signature", signatureB64);
            return m;
        }
    }

    public record VerificationResult(
            boolean valid,
            String reason,
            String ipnsId,
            String publicKeyB64,
            ChickPkgToml.KeyScope keyScope,
            AuthoringState authoringState
    ) {}

    private PackageSigner() {}

    /** Covers the TOML and payload, excluding derived index and signature metadata. */
    public static String computeFilesDigest(Map<String, ChickPkgManifest.FileEntry> files) {
        MessageDigest md = sha256();
        List<String> sortedPaths = new ArrayList<>(files.keySet());
        Collections.sort(sortedPaths);
        for (String path : sortedPaths) {
            if (SIG_FILE_NAME.equalsIgnoreCase(path) || ChickPkgIndex.FILE_NAME.equalsIgnoreCase(path)) continue;
            ChickPkgManifest.FileEntry f = files.get(path);
            String line = f.path() + "\0" + f.fileSize() + "\0" + f.sha256().toLowerCase(Locale.ROOT)
                    + "\0" + f.category().wireValue() + "\0" + f.preserve() + "\n";
            md.update(line.getBytes(StandardCharsets.UTF_8));
        }
        return HexFormat.of().formatHex(md.digest());
    }

    /** Length-prefixed unambiguous canonical payload bytes signed by Ed25519 ({@code chick-pkg-sig-v3}). */
    public static byte[] canonicalSigningPayload(
            String id,
            String version,
            String keyAlgo,
            String keyFormat,
            ChickPkgToml.KeyScope keyScope,
            String publicKeyB64,
            String ipnsId,
            String filesDigest,
            List<ChickPkgToml.SubpackageRef> subpackages,
            long signedAtEpochMs
    ) {
        return canonicalSigningPayload(id, version, keyAlgo, keyFormat, keyScope, publicKeyB64,
                ipnsId, "", filesDigest, subpackages, signedAtEpochMs);
    }

    public static byte[] canonicalSigningPayload(
            String id,
            String version,
            String keyAlgo,
            String keyFormat,
            ChickPkgToml.KeyScope keyScope,
            String publicKeyB64,
            String ipnsId,
            String delegatedIpns,
            String filesDigest,
            List<ChickPkgToml.SubpackageRef> subpackages,
            long signedAtEpochMs
    ) {
        StringBuilder sb = new StringBuilder();
        sb.append(PAYLOAD_HEADER).append('\n');
        appendField(sb, "id", id);
        appendField(sb, "version", version == null ? "" : version);
        appendField(sb, "key_algo", keyAlgo);
        appendField(sb, "key_format", keyFormat);
        appendField(sb, "key_scope", keyScope.wireValue());
        appendField(sb, "public_key", publicKeyB64);
        appendField(sb, "ipns_id", ipnsId);
        appendField(sb, "delegated_ipns", delegatedIpns == null ? "" : delegatedIpns);
        appendField(sb, "files_digest", filesDigest);
        appendField(sb, "signed_at", Long.toString(signedAtEpochMs));
        List<ChickPkgToml.SubpackageRef> sorted = new ArrayList<>(subpackages);
        sorted.sort(Comparator.comparing(ChickPkgToml.SubpackageRef::id));
        appendField(sb, "sub_count", Integer.toString(sorted.size()));
        for (ChickPkgToml.SubpackageRef ref : sorted) {
            appendField(sb, "sub.id", ref.id());
            appendField(sb, "sub.path", ref.path());
            appendField(sb, "sub.cid", ref.cid());
            appendField(sb, "sub.ipns", ref.ipns());
            appendField(sb, "sub.public_key", ref.publicKey());
        }
        return sb.toString().getBytes(StandardCharsets.UTF_8);
    }

    private static void appendField(StringBuilder sb, String name, String value) {
        String v = value == null ? "" : value;
        byte[] utf8 = v.getBytes(StandardCharsets.UTF_8);
        sb.append(name).append('=').append(utf8.length).append(':').append(v).append('\n');
    }

    /**
     * Scans a local package directory, enforces offline {@code publisher} key scope, optionally embeds
     * {@code delegated_ipns} (2nd-tier package IPNS key {@code k51...}), signs canonical v3 payload,
     * and writes {@code chick-pkg-sig.json}.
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
        if (key.keyScope() != ChickPkgToml.KeyScope.publisher) {
            throw new IOException(ChickPkgKeyStore.ERR_SIGNING_REQUIRES_PUBLISHER);
        }
        ChickPkgKeyStore.verifyKeyPair(key);
        String cleanDelegated = validateDelegatedIpns(delegatedIpns, key.ipnsId());
        var scanned = BgaClassifier.scanLocalPackage(packageDir, dataDir);
        ChickPkgToml meta = scanned.metadata();
        if (meta.keyScope != null && meta.keyScope != ChickPkgToml.KeyScope.publisher) {
            throw new IOException(ChickPkgKeyStore.ERR_SIGNING_REQUIRES_PUBLISHER);
        }
        String filesDigest = computeFilesDigest(scanned.files());
        Path sigPath = packageDir.toAbsolutePath().normalize().resolve(SIG_FILE_NAME);
        long previous = minPreviousSignedAt;
        if (Files.isRegularFile(sigPath, LinkOption.NOFOLLOW_LINKS)) {
            try {
                var json = JsonCodec.parseObject(Files.readString(sigPath));
                Long timestamp = JsonCodec.asLong(json, "signed_at_epoch_ms");
                if (timestamp != null) previous = Math.max(previous, timestamp);
            } catch (IOException | IllegalArgumentException ignored) {
                // A corrupt signature can be repaired by signing again.
            }
        }
        if (previous == Long.MAX_VALUE) throw new IOException("Signature timestamp overflow");
        long now = Math.max(System.currentTimeMillis(), previous + 1);
        byte[] payload = canonicalSigningPayload(
                meta.id, meta.version, key.keyAlgo(), key.keyFormat(), ChickPkgToml.KeyScope.publisher,
                key.publicKeyB64(), key.ipnsId(), cleanDelegated, filesDigest, meta.subpackages, now);
        byte[] sigBytes = ChickPkgKeyStore.sign(key, payload);
        SignedEnvelope env = new SignedEnvelope(
                SIG_SCHEMA, meta.id, meta.version, key.keyAlgo(), key.keyFormat(), ChickPkgToml.KeyScope.publisher,
                key.publicKeyB64(), key.ipnsId(), cleanDelegated, filesDigest, meta.subpackages,
                now, Base64.getEncoder().encodeToString(sigBytes));
        AtomicFiles.writeAtomicDurable(sigPath, JsonCodec.stringifyPretty(env.toMap()));
        var verification = verifyLocalPackage(packageDir, key.ipnsId(), cleanDelegated.isBlank() ? null : cleanDelegated);
        if (!verification.valid() || !env.equals(parseEnvelope(Files.readString(sigPath))))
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

    public static String validateDelegatedIpns(String delegatedIpns, String signerIpnsId) throws IOException {
        if (delegatedIpns == null || delegatedIpns.isEmpty()) return "";
        String clean = delegatedIpns.trim();
        if (!clean.equals(delegatedIpns) || clean.isEmpty()) {
            throw new IOException("Invalid delegated_ipns");
        }
        ChickPkgKeyStore.rawPublicKeyFromIpnsId(clean);
        if (signerIpnsId != null && clean.equals(signerIpnsId)) {
            throw new IOException("Delegated IPNS must not equal publisher signer key");
        }
        return clean;
    }

    public static SignedEnvelope canReuseExistingSignature(Path packageDir, BgaClassifier.ClassifiedPackage scan,
            ChickPkgKeyStore.KeyRecord key) throws IOException {
        return canReuseExistingSignature(packageDir, scan, key, "");
    }

    public static SignedEnvelope canReuseExistingSignature(Path packageDir, BgaClassifier.ClassifiedPackage scan,
            ChickPkgKeyStore.KeyRecord key, String requestedDelegatedIpns) throws IOException {
        if (key.keyScope() != ChickPkgToml.KeyScope.publisher) return null;
        String wantedDelegated = requestedDelegatedIpns == null ? "" : requestedDelegatedIpns;
        Path path = packageDir.resolve(SIG_FILE_NAME);
        if (!Files.isRegularFile(path, LinkOption.NOFOLLOW_LINKS)) return null;
        try {
            var env = parseEnvelope(Files.readString(path));
            if (!env.publicKeyB64().equals(key.publicKeyB64()) || !env.ipnsId().equals(key.ipnsId())
                    || !env.keyAlgo().equals(key.keyAlgo()) || !env.keyFormat().equals(key.keyFormat())
                    || env.keyScope() != ChickPkgToml.KeyScope.publisher
                    || !env.delegatedIpns().equals(wantedDelegated)) return null;
            return verifyScan(env, scan, key.ipnsId(), wantedDelegated.isBlank() ? null : wantedDelegated).valid()
                    ? env : null;
        } catch (IOException | IllegalArgumentException invalid) {
            return null;
        }
    }

    public static SignedEnvelope parseEnvelope(String jsonText) throws IOException {
        Map<String, Object> m;
        try {
            m = JsonCodec.parseObject(jsonText);
        } catch (IllegalArgumentException e) {
            throw new IOException("Malformed signature JSON", e);
        }
        Long schema = JsonCodec.asLong(m, "schema");
        if (schema == null || schema != (long) SIG_SCHEMA) {
            throw new IOException("Unsupported signature schema: " + schema);
        }
        String id = requireText(m, "id");
        if (!(m.get("version") instanceof String version)) throw new IOException("Invalid signed version");
        String keyAlgo = requireText(m, "key_algo");
        String keyFormat = requireText(m, "key_format");
        String rawScope = requireText(m, "key_scope");
        ChickPkgToml.KeyScope scope = ChickPkgToml.KeyScope.parse(rawScope);
        if (!scope.wireValue().equals(rawScope)) throw new IOException("Invalid signed key_scope");
        String pubB64 = requireText(m, "public_key");
        String ipnsId = requireText(m, "ipns_id");
        String delegatedIpns = "";
        if (m.containsKey("delegated_ipns")) {
            Object rawDelegated = m.get("delegated_ipns");
            if (!(rawDelegated instanceof String s) || s.isEmpty()) {
                throw new IOException("Invalid delegated_ipns");
            }
            delegatedIpns = validateDelegatedIpns(s, ipnsId);
        }
        String filesDigest = requireText(m, "files_digest");
        Long signedAt = JsonCodec.asLong(m, "signed_at_epoch_ms");
        if (signedAt == null || signedAt <= 0) throw new IOException("Invalid signature timestamp");
        String sigB64 = requireText(m, "signature");
        List<ChickPkgToml.SubpackageRef> subs = new ArrayList<>();
        List<Object> rawSubs = JsonCodec.asList(m, "subpackages");
        if (rawSubs == null) throw new IOException("Invalid signed subpackages");
        for (Object item : rawSubs) {
            if (!(item instanceof Map<?, ?> raw)) throw new IOException("Invalid signed subpackage");
            @SuppressWarnings("unchecked")
            Map<String, Object> sm = (Map<String, Object>) raw;
            for (String k : List.of("cid", "ipns", "public_key")) {
                if (!(sm.getOrDefault(k, "") instanceof String)) throw new IOException("Invalid signed " + k);
            }
            subs.add(new ChickPkgToml.SubpackageRef(requireText(sm, "id"), requireText(sm, "path"),
                    (String) sm.getOrDefault("cid", ""), (String) sm.getOrDefault("ipns", ""),
                    (String) sm.getOrDefault("public_key", "")));
        }
        return new SignedEnvelope(SIG_SCHEMA, id, version, keyAlgo, keyFormat, scope, pubB64, ipnsId,
                delegatedIpns, filesDigest, subs, signedAt, sigB64);
    }

    /** Verifies a local package directory against its chick-pkg-sig.json and optional trusted key/IPNS ID. */
    public static VerificationResult verifyLocalPackage(Path packageDir, String trustedKeyOrIpns) throws IOException {
        return verifyLocalPackage(packageDir, trustedKeyOrIpns, null);
    }

    public static VerificationResult verifyLocalPackage(Path packageDir, String trustedKeyOrIpns,
            String expectedDelegatedIpns) throws IOException {
        Path root = packageDir.toAbsolutePath().normalize();
        BgaClassifier.ClassifiedPackage scanned = BgaClassifier.scanLocalPackage(root);
        Path sigFile = root.resolve(SIG_FILE_NAME);
        if (!Files.isRegularFile(sigFile, LinkOption.NOFOLLOW_LINKS)) {
            ChickPkgToml.KeyScope sc = scanned.metadata().keyScope == null ? ChickPkgToml.KeyScope.publisher : scanned.metadata().keyScope;
            return new VerificationResult(false, "Unsigned package (no " + SIG_FILE_NAME + ")",
                    "", "", sc, AuthoringState.INDEXED);
        }
        try {
            return verifyScan(parseEnvelope(Files.readString(sigFile)), scanned, trustedKeyOrIpns, expectedDelegatedIpns);
        } catch (IOException | IllegalArgumentException e) {
            return new VerificationResult(false, Objects.toString(e.getMessage(), "Invalid signature"), "", "",
                    Objects.requireNonNullElse(scanned.metadata().keyScope, ChickPkgToml.KeyScope.publisher),
                    AuthoringState.INVALID);
        }
    }

    private static VerificationResult verifyScan(SignedEnvelope env, BgaClassifier.ClassifiedPackage scan,
            String trusted, String expectedDelegatedIpns) throws IOException {
        var meta = scan.metadata();
        return verifyEnvelope(env, meta.id, meta.version, meta.keyScope, computeFilesDigest(scan.files()),
                meta.subpackages, trusted, expectedDelegatedIpns);
    }

    /** Verifies a parsed signature envelope against expected id, files digest, subpackages, and optional trusted key. */
    public static VerificationResult verifyEnvelope(
            SignedEnvelope env,
            String expectedId,
            String currentFilesDigest,
            List<ChickPkgToml.SubpackageRef> currentSubpackages,
            String trustedKeyOrIpns
    ) throws IOException {
        return verifyEnvelope(env, expectedId, null, null, currentFilesDigest, currentSubpackages, trustedKeyOrIpns, null);
    }

    public static VerificationResult verifyEnvelope(SignedEnvelope env, String expectedId, String expectedVersion,
            ChickPkgToml.KeyScope expectedScope, String currentFilesDigest,
            List<ChickPkgToml.SubpackageRef> currentSubpackages, String trustedKeyOrIpns) throws IOException {
        return verifyEnvelope(env, expectedId, expectedVersion, expectedScope, currentFilesDigest,
                currentSubpackages, trustedKeyOrIpns, null);
    }

    public static VerificationResult verifyEnvelope(SignedEnvelope env, String expectedId, String expectedVersion,
            ChickPkgToml.KeyScope expectedScope, String currentFilesDigest,
            List<ChickPkgToml.SubpackageRef> currentSubpackages, String trustedKeyOrIpns,
            String expectedDelegatedIpns) throws IOException {
        if (!ChickPkgKeyStore.DEFAULT_KEY_FORMAT.equals(env.keyFormat()))
            return invalid(env, "Unsupported key_format: " + env.keyFormat());
        if (expectedVersion != null && !expectedVersion.equals(env.version()))
            return invalid(env, "Signed version mismatch");
        if (env.keyScope() != ChickPkgToml.KeyScope.publisher)
            return invalid(env, ChickPkgKeyStore.ERR_SIGNING_REQUIRES_PUBLISHER);
        if (expectedScope != null && expectedScope != env.keyScope())
            return invalid(env, "Signed key_scope mismatch");
        if (!ChickPkgKeyStore.DEFAULT_KEY_ALGO.equals(env.keyAlgo())) {
            return invalid(env, "Unsupported key_algo: " + env.keyAlgo());
        }
        byte[] rawPub;
        byte[] sigBytes;
        try {
            rawPub = Base64.getDecoder().decode(env.publicKeyB64());
            sigBytes = Base64.getDecoder().decode(env.signatureB64());
        } catch (IllegalArgumentException e) {
            return invalid(env, "Malformed base64 in signature envelope");
        }
        if (rawPub.length != 32) return invalid(env, "Invalid public key length");
        String derivedIpns = ChickPkgKeyStore.ipnsIdFromRawPublicKey(rawPub);
        if (!derivedIpns.equals(env.ipnsId())) {
            return invalid(env, "Envelope ipns_id does not match public_key");
        }
        if (!env.delegatedIpns().isEmpty()) {
            try {
                validateDelegatedIpns(env.delegatedIpns(), env.ipnsId());
            } catch (IOException e) {
                return invalid(env, e.getMessage());
            }
        }
        if (expectedDelegatedIpns != null && !expectedDelegatedIpns.isBlank()) {
            if (expectedDelegatedIpns.equals(env.ipnsId())) {
                return invalid(env, "Delegated IPNS must not equal publisher signer key");
            }
            if (!expectedDelegatedIpns.equals(env.delegatedIpns())) {
                return invalid(env, "Delegated IPNS mismatch");
            }
        }
        if (trustedKeyOrIpns != null && !trustedKeyOrIpns.isBlank()) {
            byte[] trusted = ChickPkgKeyStore.resolveTrustedPublicKey(trustedKeyOrIpns);
            if (!Arrays.equals(rawPub, trusted)) {
                return invalid(env, "Signer public key does not match trusted key/IPNS");
            }
        }
        byte[] payload = canonicalSigningPayload(
                env.id(), env.version(), env.keyAlgo(), env.keyFormat(), env.keyScope(),
                env.publicKeyB64(), env.ipnsId(), env.delegatedIpns(), env.filesDigest(),
                env.subpackages(), env.signedAtEpochMs());
        if (!ChickPkgKeyStore.verify(rawPub, payload, sigBytes)) {
            return invalid(env, "Invalid Ed25519 signature");
        }
        if (expectedId != null && !expectedId.equals(env.id())) {
            return invalid(env, "Package id mismatch: expected " + expectedId + ", signed " + env.id());
        }
        if (currentFilesDigest != null && !currentFilesDigest.equalsIgnoreCase(env.filesDigest())) {
            return new VerificationResult(false, "Package files modified after signing (DIRTY)",
                    env.ipnsId(), env.publicKeyB64(), env.keyScope(), AuthoringState.DIRTY);
        }
        if (currentSubpackages != null && !sameSubpackages(env.subpackages(), currentSubpackages)) {
            return new VerificationResult(false, "Subpackage references modified after signing (DIRTY)",
                    env.ipnsId(), env.publicKeyB64(), env.keyScope(), AuthoringState.DIRTY);
        }
        return new VerificationResult(true, "OK", env.ipnsId(), env.publicKeyB64(), env.keyScope(), AuthoringState.SIGNED);
    }

    /**
     * Chained subpackage verification (depth 1, default max depth, parent identity tracked).
     * 1. Fixed snapshot (pinned CID): verifies childActualCid matches parent's signed subpackage ref CID.
     * 2. Dynamic update tracking (ipns / public_key): requires non-blank childFilesDigest and verifies
     *    childEnvelope is validly signed by the child public_key/ipns trusted in the parent's signed manifest.
     */
    public static VerificationResult verifySubpackageChain(
            SignedEnvelope parentEnvelope,
            String subpackageId,
            String childActualCid,
            SignedEnvelope childEnvelopeOrNull,
            String childFilesDigest
    ) throws IOException {
        List<ChickPkgToml.SubpackageRef> childSubs = childEnvelopeOrNull == null
                ? List.of()
                : childEnvelopeOrNull.subpackages();
        Set<String> visited = parentEnvelope == null ? Set.of() : Set.of("id:" + parentEnvelope.id());
        return verifySubpackageChain(parentEnvelope, subpackageId, childActualCid, childEnvelopeOrNull,
                childFilesDigest, childSubs, visited, 1, DEFAULT_MAX_SUBPACKAGE_DEPTH);
    }

    /**
     * Bounded recursive chained subpackage verification:
     * - Enforces maximum recursion depth (default {@link #DEFAULT_MAX_SUBPACKAGE_DEPTH}).
     * - Detects self-references and ancestor cycles via {@code visitedIdentities}.
     * - Passes {@code childCurrentSubpackages} (never {@code null}) into {@link #verifyEnvelope}
     *   so unsigned or modified child subpackage lists are rejected.
     */
    public static VerificationResult verifySubpackageChain(
            SignedEnvelope parentEnvelope,
            String subpackageId,
            String childActualCid,
            SignedEnvelope childEnvelopeOrNull,
            String childFilesDigest,
            List<ChickPkgToml.SubpackageRef> childCurrentSubpackages,
            Set<String> visitedIdentities,
            int depth,
            int maxDepth
    ) throws IOException {
        if (parentEnvelope == null) {
            return new VerificationResult(false, "Parent signed envelope is required",
                    "", "", ChickPkgToml.KeyScope.publisher, AuthoringState.DIRTY);
        }
        if (maxDepth < 0 || depth < 1 || depth > maxDepth) {
            return new VerificationResult(false,
                    "Subpackage recursion depth exceeds limit (" + maxDepth + "): depth=" + depth,
                    parentEnvelope.ipnsId(), parentEnvelope.publicKeyB64(), parentEnvelope.keyScope(), AuthoringState.DIRTY);
        }
        if (subpackageId == null || subpackageId.isBlank()) {
            return new VerificationResult(false, "Subpackage id is required",
                    parentEnvelope.ipnsId(), parentEnvelope.publicKeyB64(), parentEnvelope.keyScope(), AuthoringState.DIRTY);
        }
        ChickPkgToml.SubpackageRef ref = parentEnvelope.subpackages().stream()
                .filter(s -> s.id().equals(subpackageId))
                .findFirst()
                .orElse(null);
        if (ref == null) {
            return new VerificationResult(false, "Subpackage not declared in signed parent manifest: " + subpackageId,
                    "", "", ChickPkgToml.KeyScope.publisher, AuthoringState.DIRTY);
        }
        Set<String> visited = visitedIdentities == null ? Set.of() : visitedIdentities;
        if (isCycle(parentEnvelope, ref, subpackageId, childActualCid, childEnvelopeOrNull, visited)) {
            return new VerificationResult(false, "Subpackage cycle detected: " + subpackageId,
                    parentEnvelope.ipnsId(), parentEnvelope.publicKeyB64(), parentEnvelope.keyScope(), AuthoringState.DIRTY);
        }
        if (ref.isPinned()) {
            if (childActualCid == null || !ref.cid().equals(childActualCid)) {
                return new VerificationResult(false,
                        "Pinned subpackage CID mismatch: expected " + ref.cid() + ", got " + childActualCid,
                        parentEnvelope.ipnsId(), parentEnvelope.publicKeyB64(), parentEnvelope.keyScope(), AuthoringState.DIRTY);
            }
            if (childEnvelopeOrNull != null) {
                if (childCurrentSubpackages == null) {
                    return new VerificationResult(false,
                            "Signed pinned subpackage verification requires declared child subpackages",
                            parentEnvelope.ipnsId(), parentEnvelope.publicKeyB64(), parentEnvelope.keyScope(), AuthoringState.DIRTY);
                }
                VerificationResult childRes = verifyEnvelope(
                        childEnvelopeOrNull, subpackageId, childFilesDigest, childCurrentSubpackages, null);
                if (!childRes.valid()) {
                    return childRes;
                }
            }
            return new VerificationResult(true, "Pinned subpackage CID verified by parent signature",
                    parentEnvelope.ipnsId(), parentEnvelope.publicKeyB64(), parentEnvelope.keyScope(), AuthoringState.SIGNED);
        }
        if (ref.isDynamic()) {
            if (childEnvelopeOrNull == null) {
                return new VerificationResult(false, "Dynamic subpackage requires signed child manifest",
                        "", "", ChickPkgToml.KeyScope.publisher, AuthoringState.DIRTY);
            }
            if (childFilesDigest == null || childFilesDigest.isBlank()) {
                return new VerificationResult(false, "Dynamic subpackage verification requires actual child files_digest",
                        "", "", ChickPkgToml.KeyScope.publisher, AuthoringState.DIRTY);
            }
            if (childCurrentSubpackages == null) {
                return new VerificationResult(false, "Dynamic subpackage verification requires declared child subpackages",
                        "", "", ChickPkgToml.KeyScope.publisher, AuthoringState.DIRTY);
            }
            if (!ref.publicKey().isEmpty() && !ref.ipns().isEmpty()) {
                byte[] pk1 = ChickPkgKeyStore.resolveTrustedPublicKey(ref.publicKey());
                byte[] pk2 = ChickPkgKeyStore.resolveTrustedPublicKey(ref.ipns());
                if (!Arrays.equals(pk1, pk2)) {
                    return new VerificationResult(false, "Dynamic subpackage public_key and ipns refer to different keys",
                            "", "", ChickPkgToml.KeyScope.publisher, AuthoringState.DIRTY);
                }
            }
            String trusted = !ref.publicKey().isEmpty() ? ref.publicKey() : ref.ipns();
            return verifyEnvelope(childEnvelopeOrNull, subpackageId, childFilesDigest, childCurrentSubpackages, trusted);
        }
        return new VerificationResult(false, "Subpackage has neither pinned cid nor dynamic ipns/public_key",
                "", "", ChickPkgToml.KeyScope.publisher, AuthoringState.DRAFT);
    }

    private static boolean isCycle(
            SignedEnvelope parentEnvelope,
            ChickPkgToml.SubpackageRef ref,
            String subpackageId,
            String childActualCid,
            SignedEnvelope childEnvelopeOrNull,
            Set<String> visited
    ) {
        if (parentEnvelope.id().equals(subpackageId)) return true;
        if (visited.contains(subpackageId) || visited.contains("id:" + subpackageId)) return true;
        if (childEnvelopeOrNull != null && childEnvelopeOrNull.id() != null && !childEnvelopeOrNull.id().isBlank()) {
            String cidId = childEnvelopeOrNull.id();
            if (parentEnvelope.id().equals(cidId) || visited.contains(cidId) || visited.contains("id:" + cidId)) {
                return true;
            }
        }
        if (childActualCid != null && !childActualCid.isBlank()
                && (visited.contains(childActualCid) || visited.contains("cid:" + childActualCid))) {
            return true;
        }
        if (ref.cid() != null && !ref.cid().isBlank()
                && (visited.contains(ref.cid()) || visited.contains("cid:" + ref.cid()))) {
            return true;
        }
        if (ref.ipns() != null && !ref.ipns().isBlank()
                && (visited.contains(ref.ipns()) || visited.contains("ipns:" + ref.ipns()))) {
            return true;
        }
        return false;
    }

    /** Evaluates Layer 3 authoring state for a local package directory. */
    public static AuthoringState evaluateAuthoringState(Path packageDir) throws IOException {
        Path root = packageDir.toAbsolutePath().normalize();
        if (!Files.isRegularFile(root.resolve(ChickPkgToml.FILE_NAME), LinkOption.NOFOLLOW_LINKS)) {
            return AuthoringState.DRAFT;
        }
        Path sigFile = root.resolve(SIG_FILE_NAME);
        if (!Files.isRegularFile(sigFile, LinkOption.NOFOLLOW_LINKS)) {
            return AuthoringState.INDEXED;
        }
        return verifyLocalPackage(root, null).authoringState();
    }

    private static VerificationResult invalid(SignedEnvelope env, String reason) {
        return new VerificationResult(false, reason, env.ipnsId(), env.publicKeyB64(), env.keyScope(), AuthoringState.INVALID);
    }

    private static boolean sameSubpackages(List<ChickPkgToml.SubpackageRef> a, List<ChickPkgToml.SubpackageRef> b) {
        if (a.size() != b.size()) return false;
        List<ChickPkgToml.SubpackageRef> sa = new ArrayList<>(a);
        List<ChickPkgToml.SubpackageRef> sb = new ArrayList<>(b);
        sa.sort(Comparator.comparing(ChickPkgToml.SubpackageRef::id));
        sb.sort(Comparator.comparing(ChickPkgToml.SubpackageRef::id));
        return sa.equals(sb);
    }

    private static String requireText(Map<String, Object> m, String key) throws IOException {
        String v = JsonCodec.asString(m, key);
        if (v == null || v.isBlank()) throw new IOException("Missing required signature field: " + key);
        return v;
    }

    private static MessageDigest sha256() {
        try {
            return MessageDigest.getInstance("SHA-256");
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("SHA-256 unavailable", e);
        }
    }
}
