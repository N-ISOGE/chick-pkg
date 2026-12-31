package chickpkg.crypto;

import chickpkg.json.JsonCodec;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.*;

/**
 * Offline cryptographic core of self-describing package signatures (2-tier TUF-lite delegation,
 * {@code chick-pkg-sig-v3}): length-prefixed canonical payload and files digest, crypto-agility metadata
 * (key_algo / key_format), Ed25519 sign / verify, and chained subpackage verification.
 * Works only on the pure value records below; scanning package folders lives in {@code chickpkg.pkg}.
 */
public final class PackageSigner {
    public static final String SIG_FILE_NAME = "chick-pkg-sig.json";
    public static final int SIG_SCHEMA = 1;
    public static final String PAYLOAD_HEADER = "chick-pkg-sig-v3";

    public enum AuthoringState { DRAFT, INDEXED, SIGNED, DIRTY, INVALID }

    /**
     * Compositional subpackage reference covered by the parent signature:
     * - Fixed snapshot: cid is set (parent signature covers exact child CID)
     * - Dynamic tracking: ipns or publicKey is set (child updates verified by chained signature)
     */
    public record SubpackageEntry(String id, String path, String cid, String ipns, String publicKey) {
        public boolean isPinned() { return cid != null && !cid.isBlank(); }
        public boolean isDynamic() { return !isPinned() && ((ipns != null && !ipns.isBlank()) || (publicKey != null && !publicKey.isBlank())); }
    }

    /** One payload file as covered by {@code files_digest}; {@code category} is its wire value. */
    public record DigestEntry(String path, long size, String sha256, String category, boolean preserve) {}

    public record SignedEnvelope(
            int schema,
            String id,
            String version,
            String keyAlgo,
            String keyFormat,
            KeyScope keyScope,
            String publicKeyB64,
            String ipnsId,
            String delegatedIpns,
            String filesDigest,
            List<SubpackageEntry> subpackages,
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
                KeyScope keyScope,
                String publicKeyB64,
                String ipnsId,
                String filesDigest,
                List<SubpackageEntry> subpackages,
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
                KeyScope keyScope,
                String publicKeyB64,
                String ipnsId,
                String filesDigest,
                List<SubpackageEntry> subpackages,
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
            for (SubpackageEntry ref : subpackages) {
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
            KeyScope keyScope,
            AuthoringState authoringState
    ) {}

    private PackageSigner() {}

    /** Digest over exactly the given payload entries (callers exclude derived index and signature files). */
    public static String computeFilesDigest(Collection<DigestEntry> entries) {
        MessageDigest md = sha256();
        List<DigestEntry> sorted = new ArrayList<>(entries);
        sorted.sort(Comparator.comparing(DigestEntry::path));
        for (DigestEntry f : sorted) {
            String line = f.path() + "\0" + f.size() + "\0" + f.sha256().toLowerCase(Locale.ROOT)
                    + "\0" + f.category() + "\0" + f.preserve() + "\n";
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
            KeyScope keyScope,
            String publicKeyB64,
            String ipnsId,
            String filesDigest,
            List<SubpackageEntry> subpackages,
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
            KeyScope keyScope,
            String publicKeyB64,
            String ipnsId,
            String delegatedIpns,
            String filesDigest,
            List<SubpackageEntry> subpackages,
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
        List<SubpackageEntry> sorted = new ArrayList<>(subpackages);
        sorted.sort(Comparator.comparing(SubpackageEntry::id));
        appendField(sb, "sub_count", Integer.toString(sorted.size()));
        for (SubpackageEntry ref : sorted) {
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
     * Enforces the offline {@code publisher} key scope and a consistent key pair, and validates the optional
     * {@code delegated_ipns} (2nd-tier package IPNS key {@code k51...}). Returns the delegated IPNS to sign.
     */
    public static String checkSigningKey(ChickPkgKeyStore.KeyRecord key, String delegatedIpns) throws IOException {
        if (key.keyScope() != KeyScope.publisher) {
            throw new IOException(ChickPkgKeyStore.ERR_SIGNING_REQUIRES_PUBLISHER);
        }
        ChickPkgKeyStore.verifyKeyPair(key);
        return validateDelegatedIpns(delegatedIpns, key.ipnsId());
    }

    /** Signs the canonical v3 payload for already-digested package contents; no file system access. */
    public static SignedEnvelope sign(ChickPkgKeyStore.KeyRecord key, String id, String version, String filesDigest,
            List<SubpackageEntry> subpackages, String delegatedIpns, long signedAtEpochMs) throws IOException {
        String cleanDelegated = checkSigningKey(key, delegatedIpns);
        byte[] payload = canonicalSigningPayload(
                id, version, key.keyAlgo(), key.keyFormat(), KeyScope.publisher,
                key.publicKeyB64(), key.ipnsId(), cleanDelegated, filesDigest, subpackages, signedAtEpochMs);
        byte[] sigBytes = ChickPkgKeyStore.sign(key, payload);
        return new SignedEnvelope(
                SIG_SCHEMA, id, version, key.keyAlgo(), key.keyFormat(), KeyScope.publisher,
                key.publicKeyB64(), key.ipnsId(), cleanDelegated, filesDigest, subpackages,
                signedAtEpochMs, Base64.getEncoder().encodeToString(sigBytes));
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
        KeyScope scope = KeyScope.parse(rawScope);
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
        List<SubpackageEntry> subs = new ArrayList<>();
        List<Object> rawSubs = JsonCodec.asList(m, "subpackages");
        if (rawSubs == null) throw new IOException("Invalid signed subpackages");
        for (Object item : rawSubs) {
            if (!(item instanceof Map<?, ?> raw)) throw new IOException("Invalid signed subpackage");
            @SuppressWarnings("unchecked")
            Map<String, Object> sm = (Map<String, Object>) raw;
            for (String k : List.of("cid", "ipns", "public_key")) {
                if (!(sm.getOrDefault(k, "") instanceof String)) throw new IOException("Invalid signed " + k);
            }
            subs.add(new SubpackageEntry(requireText(sm, "id"), requireText(sm, "path"),
                    (String) sm.getOrDefault("cid", ""), (String) sm.getOrDefault("ipns", ""),
                    (String) sm.getOrDefault("public_key", "")));
        }
        return new SignedEnvelope(SIG_SCHEMA, id, version, keyAlgo, keyFormat, scope, pubB64, ipnsId,
                delegatedIpns, filesDigest, subs, signedAt, sigB64);
    }

    /** Verifies a parsed signature envelope against expected id, files digest, subpackages, and optional trusted key. */
    public static VerificationResult verifyEnvelope(
            SignedEnvelope env,
            String expectedId,
            String currentFilesDigest,
            List<SubpackageEntry> currentSubpackages,
            String trustedKeyOrIpns
    ) throws IOException {
        return verifyEnvelope(env, expectedId, null, null, currentFilesDigest, currentSubpackages, trustedKeyOrIpns, null);
    }

    public static VerificationResult verifyEnvelope(SignedEnvelope env, String expectedId, String expectedVersion,
            KeyScope expectedScope, String currentFilesDigest,
            List<SubpackageEntry> currentSubpackages, String trustedKeyOrIpns) throws IOException {
        return verifyEnvelope(env, expectedId, expectedVersion, expectedScope, currentFilesDigest,
                currentSubpackages, trustedKeyOrIpns, null);
    }

    public static VerificationResult verifyEnvelope(SignedEnvelope env, String expectedId, String expectedVersion,
            KeyScope expectedScope, String currentFilesDigest,
            List<SubpackageEntry> currentSubpackages, String trustedKeyOrIpns,
            String expectedDelegatedIpns) throws IOException {
        if (!ChickPkgKeyStore.DEFAULT_KEY_FORMAT.equals(env.keyFormat()))
            return invalid(env, "Unsupported key_format: " + env.keyFormat());
        if (expectedVersion != null && !expectedVersion.equals(env.version()))
            return invalid(env, "Signed version mismatch");
        if (env.keyScope() != KeyScope.publisher)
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
     * Chained subpackage verification:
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
        return verifySubpackageChain(parentEnvelope, subpackageId, childActualCid, childEnvelopeOrNull,
                childFilesDigest, null, null, null);
    }

    /**
     * Chained subpackage verification with optional {@code chick-pkg-index.json} lock overlay
     * ({@code overlayPinCid}, {@code overlayFilesDigest}) and ancestor cycle detection.
     */
    public static VerificationResult verifySubpackageChain(
            SignedEnvelope parentEnvelope,
            String subpackageId,
            String childActualCid,
            SignedEnvelope childEnvelopeOrNull,
            String childFilesDigest,
            String overlayPinCid,
            String overlayFilesDigest,
            Set<String> ancestorIds
    ) throws IOException {
        if (parentEnvelope.id().equals(subpackageId)
                || (ancestorIds != null && ancestorIds.contains(subpackageId))) {
            return new VerificationResult(false, "Circular subpackage reference detected: " + subpackageId,
                    parentEnvelope.ipnsId(), parentEnvelope.publicKeyB64(), parentEnvelope.keyScope(),
                    AuthoringState.INVALID);
        }
        SubpackageEntry ref = parentEnvelope.subpackages().stream()
                .filter(s -> s.id().equals(subpackageId))
                .findFirst()
                .orElse(null);
        if (ref == null) {
            return new VerificationResult(false, "Subpackage not declared in signed parent manifest: " + subpackageId,
                    "", "", KeyScope.publisher, AuthoringState.DIRTY);
        }
        String pinOverlay = overlayPinCid == null ? "" : overlayPinCid.trim();
        String digestOverlay = overlayFilesDigest == null ? "" : overlayFilesDigest.trim();
        if (ref.isPinned()) {
            if (!pinOverlay.isEmpty() && !ref.cid().equals(pinOverlay)) {
                return new VerificationResult(false,
                        "Subpackage overlay pin_cid conflicts with fixed cid: " + subpackageId,
                        parentEnvelope.ipnsId(), parentEnvelope.publicKeyB64(), parentEnvelope.keyScope(),
                        AuthoringState.INVALID);
            }
            if (childActualCid == null || !ref.cid().equals(childActualCid)) {
                return new VerificationResult(false,
                        "Pinned subpackage CID mismatch: expected " + ref.cid() + ", got " + childActualCid,
                        parentEnvelope.ipnsId(), parentEnvelope.publicKeyB64(), parentEnvelope.keyScope(), AuthoringState.DIRTY);
            }
            if (!digestOverlay.isEmpty()
                    && (childFilesDigest == null || !digestOverlay.equalsIgnoreCase(childFilesDigest))) {
                return new VerificationResult(false,
                        "Subpackage overlay files_digest mismatch: " + subpackageId,
                        parentEnvelope.ipnsId(), parentEnvelope.publicKeyB64(), parentEnvelope.keyScope(),
                        AuthoringState.INVALID);
            }
            return new VerificationResult(true, "Pinned subpackage CID verified by parent signature",
                    parentEnvelope.ipnsId(), parentEnvelope.publicKeyB64(), parentEnvelope.keyScope(), AuthoringState.SIGNED);
        }
        if (ref.isDynamic()) {
            if (!pinOverlay.isEmpty() && (childActualCid == null || !pinOverlay.equals(childActualCid))) {
                return new VerificationResult(false,
                        "Overlay pin_cid mismatch: expected " + pinOverlay + ", got " + childActualCid,
                        parentEnvelope.ipnsId(), parentEnvelope.publicKeyB64(), parentEnvelope.keyScope(),
                        AuthoringState.INVALID);
            }
            if (childEnvelopeOrNull == null) {
                return new VerificationResult(false, "Dynamic subpackage requires signed child manifest",
                        "", "", KeyScope.publisher, AuthoringState.DIRTY);
            }
            if (childFilesDigest == null || childFilesDigest.isBlank()) {
                return new VerificationResult(false, "Dynamic subpackage verification requires actual child files_digest",
                        "", "", KeyScope.publisher, AuthoringState.DIRTY);
            }
            if (!digestOverlay.isEmpty() && !digestOverlay.equalsIgnoreCase(childFilesDigest)) {
                return new VerificationResult(false,
                        "Subpackage overlay files_digest mismatch: " + subpackageId,
                        parentEnvelope.ipnsId(), parentEnvelope.publicKeyB64(), parentEnvelope.keyScope(),
                        AuthoringState.INVALID);
            }
            if (!ref.publicKey().isEmpty() && !ref.ipns().isEmpty()) {
                byte[] pk1 = ChickPkgKeyStore.resolveTrustedPublicKey(ref.publicKey());
                byte[] pk2 = ChickPkgKeyStore.resolveTrustedPublicKey(ref.ipns());
                if (!Arrays.equals(pk1, pk2)) {
                    return new VerificationResult(false, "Dynamic subpackage public_key and ipns refer to different keys",
                            "", "", KeyScope.publisher, AuthoringState.DIRTY);
                }
            }
            String trusted = !ref.publicKey().isEmpty() ? ref.publicKey() : ref.ipns();
            return verifyEnvelope(childEnvelopeOrNull, subpackageId, childFilesDigest, null, trusted);
        }
        return new VerificationResult(false, "Subpackage has neither pinned cid nor dynamic ipns/public_key",
                "", "", KeyScope.publisher, AuthoringState.DRAFT);
    }

    private static VerificationResult invalid(SignedEnvelope env, String reason) {
        return new VerificationResult(false, reason, env.ipnsId(), env.publicKeyB64(), env.keyScope(), AuthoringState.INVALID);
    }

    private static boolean sameSubpackages(List<SubpackageEntry> a, List<SubpackageEntry> b) {
        if (a.size() != b.size()) return false;
        List<SubpackageEntry> sa = new ArrayList<>(a);
        List<SubpackageEntry> sb = new ArrayList<>(b);
        sa.sort(Comparator.comparing(SubpackageEntry::id));
        sb.sort(Comparator.comparing(SubpackageEntry::id));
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
