package chickpkg.crypto;

import chickpkg.json.JsonCodec;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.*;

/**
 * Offline cryptographic core of self-describing package signatures (2-tier TUF-lite delegation,
 * {@code chick-pkg-sig-v4}): length-prefixed canonical payload and file and chart digests, crypto-agility metadata
 * (key_algo / key_format), Ed25519 sign / verify, and chained subpackage verification.
 * Works only on the pure value records below; scanning package folders lives in {@code chickpkg.pkg}.
 */
public final class PackageSigner {
    public static final String PAYLOAD_HEADER = "chick-pkg-sig-v4";
    public static final String WIRE_KEY_FORMAT = "pem-pkcs8-cleartext";
    public static final String V3_UNSUPPORTED = v3Unsupported(Locale.getDefault());

    public static String v3Unsupported(Locale locale) {
        return "v3 unsupported; republish with v4. " + switch (locale.getLanguage()) {
            case "ja" -> "このパッケージは、サポートされていない署名形式 v3 を使用しています。"
                    + "発行者に署名形式 v4（chick-pkg v0.1.0 以降）での再公開を依頼してください。インストール済みのファイルは変更されていません。";
            case "ko" -> "이 패키지는 지원하지 않는 서명 형식 v3을 사용합니다. "
                    + "발행자에게 서명 형식 v4(chick-pkg v0.1.0 이상)로 다시 게시해 달라고 요청하세요. 이미 설치된 파일은 변경되지 않았습니다.";
            default -> "This package uses unsupported signature format v3. Ask the publisher to republish "
                    + "with v4 (chick-pkg v0.1.0 or later). Installed files are unchanged.";
        };
    }

    public enum AuthoringState { DRAFT, INDEXED, SIGNED, DIRTY, INVALID }

    public record SabunBinding(String baseId, String baseCid, String baseIpns, String basePublisherKey,
            String basePublisherKeyFormat, String overlayMode) {
        public static final SabunBinding EMPTY = new SabunBinding("", "", "", "", "", "");
        public boolean isEmpty() { return baseId.isEmpty(); }
        public Map<String, Object> toMap() {
            var m = new LinkedHashMap<String, Object>();
            m.put("base_id", baseId);
            if (!baseCid.isEmpty()) m.put("base_cid", baseCid);
            if (!baseIpns.isEmpty()) m.put("base_ipns", baseIpns);
            if (!basePublisherKey.isEmpty()) {
                m.put("base_publisher_key", basePublisherKey);
                m.put("base_publisher_key_format", basePublisherKeyFormat);
            }
            m.put("overlay_mode", overlayMode);
            return m;
        }
    }

    /** {@code publisherKeyFormat} is always resolved: explicit when a key is present, empty otherwise. */
    public record SubpackageEntry(String id, String path, String cid, String ipns, String publisherKey,
            String publisherKeyFormat, boolean required) {
        public boolean isPinned() { return !cid.isEmpty(); }
        public boolean isDynamic() { return !isPinned() && !ipns.isEmpty() && !publisherKey.isEmpty(); }
        public Map<String, Object> toMap() {
            var m = new LinkedHashMap<String, Object>();
            m.put("id", id);
            m.put("path", path);
            if (!cid.isEmpty()) m.put("cid", cid);
            if (!ipns.isEmpty()) m.put("ipns", ipns);
            if (!publisherKey.isEmpty()) {
                m.put("publisher_key", publisherKey);
                m.put("publisher_key_format", publisherKeyFormat);
            }
            m.put("required", required);
            return m;
        }
    }

    /** One payload file as covered by {@code files_digest}; {@code category} is its wire value. */
    public record DigestEntry(String path, long size, String sha256, String category, boolean preserve) {}

    /** The identity, base and child references come from the enclosing index, never from signature members. */
    public record SignedEnvelope(String id, String version, String packageKind, String keyAlgo, String keyFormat,
            KeyScope keyScope, String publicKeyB64, String ipnsId, String delegatedIpns, String filesDigest,
            String chartsDigest, SabunBinding sabun, List<SubpackageEntry> subpackages, long signedAtEpochMs,
            String signatureB64) {
        public SignedEnvelope {
            subpackages = List.copyOf(subpackages);
        }

        public Map<String, Object> toMap() {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("payload_version", PAYLOAD_HEADER);
            m.put("key_algo", keyAlgo);
            m.put("key_format", keyFormat);
            m.put("key_scope", keyScope.wireValue());
            m.put("public_key", publicKeyB64);
            m.put("ipns_id", ipnsId);
            if (!delegatedIpns.isEmpty()) m.put("delegated_ipns", delegatedIpns);
            m.put("files_digest", filesDigest);
            m.put("charts_digest", chartsDigest);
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
            md.update(utf8(line));
        }
        return HexFormat.of().formatHex(md.digest());
    }

    public interface ChartDigestEntry {
        String path();
        String sha256();
        String md5();
        List<String> orgMd5();
        List<String> orgSha256();
    }

    public static String computeChartsDigest(Collection<? extends ChartDigestEntry> charts) {
        MessageDigest md = sha256();
        for (var c : charts.stream().sorted(Comparator.comparing(ChartDigestEntry::path)).toList()) {
            md.update(utf8(c.path() + "\0" + c.sha256() + "\0" + c.md5() + "\0"
                    + String.join(",", new TreeSet<>(c.orgMd5())) + "\0"
                    + String.join(",", new TreeSet<>(c.orgSha256())) + "\n"));
        }
        return HexFormat.of().formatHex(md.digest());
    }

    private static byte[] utf8(String value) {
        if (value.codePoints().anyMatch(c -> c >= 0xd800 && c <= 0xdfff))
            throw new IllegalArgumentException("Lone surrogate in canonical string");
        return value.getBytes(StandardCharsets.UTF_8);
    }

    public static byte[] canonicalSigningPayload(SignedEnvelope env) {
        return canonicalSigningPayload(env.id(), env.version(), env.packageKind(), env.keyAlgo(), env.keyFormat(),
                env.keyScope(), env.publicKeyB64(), env.ipnsId(), env.delegatedIpns(), env.filesDigest(),
                env.chartsDigest(), env.sabun(), env.subpackages(), env.signedAtEpochMs());
    }

    public static byte[] canonicalSigningPayload(String id, String version, String packageKind,
            String keyAlgo, String keyFormat, KeyScope keyScope, String publicKeyB64, String ipnsId,
            String delegatedIpns, String filesDigest, String chartsDigest, SabunBinding sabun,
            List<SubpackageEntry> subpackages, long signedAtEpochMs) {
        StringBuilder sb = new StringBuilder();
        sb.append(PAYLOAD_HEADER).append('\n');
        appendField(sb, "id", id);
        appendField(sb, "version", version == null ? "" : version);
        appendField(sb, "package_kind", packageKind);
        appendField(sb, "key_algo", keyAlgo);
        appendField(sb, "key_format", keyFormat);
        appendField(sb, "key_scope", keyScope.wireValue());
        appendField(sb, "public_key", publicKeyB64);
        appendField(sb, "ipns_id", ipnsId);
        appendField(sb, "delegated_ipns", delegatedIpns == null ? "" : delegatedIpns);
        appendField(sb, "files_digest", filesDigest);
        appendField(sb, "charts_digest", chartsDigest);
        appendField(sb, "signed_at", Long.toString(signedAtEpochMs));
        appendField(sb, "sabun.base_id", sabun.baseId());
        appendField(sb, "sabun.base_cid", sabun.baseCid());
        appendField(sb, "sabun.base_ipns", sabun.baseIpns());
        appendField(sb, "sabun.base_publisher_key_format", sabun.basePublisherKeyFormat());
        appendField(sb, "sabun.base_publisher_key", sabun.basePublisherKey());
        appendField(sb, "sabun.overlay_mode", sabun.overlayMode());
        List<SubpackageEntry> sorted = new ArrayList<>(subpackages);
        sorted.sort(Comparator.comparing(SubpackageEntry::id));
        appendField(sb, "sub_count", Integer.toString(sorted.size()));
        for (SubpackageEntry ref : sorted) {
            appendField(sb, "sub.id", ref.id());
            appendField(sb, "sub.path", ref.path());
            appendField(sb, "sub.cid", ref.cid());
            appendField(sb, "sub.ipns", ref.ipns());
            appendField(sb, "sub.publisher_key_format", ref.publisherKeyFormat());
            appendField(sb, "sub.publisher_key", ref.publisherKey());
            appendField(sb, "sub.required", Boolean.toString(ref.required()));
        }
        return sb.toString().getBytes(StandardCharsets.UTF_8);
    }

    private static void appendField(StringBuilder sb, String name, String value) {
        String v = value == null ? "" : value;
        byte[] utf8 = utf8(v);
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

    public static SignedEnvelope sign(ChickPkgKeyStore.KeyRecord key, String id, String version, String kind,
            String filesDigest, String chartsDigest, SabunBinding sabun, List<SubpackageEntry> subpackages,
            String delegatedIpns, long signedAtEpochMs) throws IOException {
        String delegated = checkSigningKey(key, delegatedIpns);
        byte[] payload = canonicalSigningPayload(id, version, kind, key.keyAlgo(), WIRE_KEY_FORMAT,
                KeyScope.publisher, key.publicKeyB64(), key.ipnsId(), delegated, filesDigest, chartsDigest,
                sabun, subpackages, signedAtEpochMs);
        return new SignedEnvelope(id, version, kind, key.keyAlgo(), WIRE_KEY_FORMAT, KeyScope.publisher,
                key.publicKeyB64(), key.ipnsId(), delegated, filesDigest, chartsDigest, sabun, subpackages,
                signedAtEpochMs, Base64.getEncoder().encodeToString(ChickPkgKeyStore.sign(key, payload)));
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

    public static SignedEnvelope parseEnvelopeMap(Map<String, Object> m, String id, String version, String kind,
            SabunBinding sabun, List<SubpackageEntry> subs) throws IOException {
        if ("chick-pkg-sig-v3".equals(m.get("payload_version"))) throw new IOException(V3_UNSUPPORTED);
        if (!PAYLOAD_HEADER.equals(m.get("payload_version"))) throw new IOException("Unsupported signature payload version");
        var allowed = Set.of("payload_version", "key_algo", "key_format", "key_scope", "public_key", "ipns_id",
                "delegated_ipns", "files_digest", "charts_digest", "signed_at_epoch_ms", "signature");
        for (String k : m.keySet()) if (!allowed.contains(k)) throw new IOException("Unknown key: signature." + k);
        String keyAlgo = requireText(m, "key_algo");
        String keyFormat = requireText(m, "key_format");
        String rawScope = requireText(m, "key_scope");
        if (!"publisher".equals(rawScope)) throw new IOException(ChickPkgKeyStore.ERR_SIGNING_REQUIRES_PUBLISHER);
        if (!WIRE_KEY_FORMAT.equals(keyFormat)) throw new IOException("Unsupported key_format: " + keyFormat);
        if (!"ed25519".equals(keyAlgo)) throw new IOException("Unsupported key_algo: " + keyAlgo);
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
        String chartsDigest = requireText(m, "charts_digest");
        if (!filesDigest.matches("[a-f0-9]{64}") || !chartsDigest.matches("[a-f0-9]{64}"))
            throw new IOException("Invalid index hash");
        if (!(m.get("signed_at_epoch_ms") instanceof Long signedAt) || signedAt <= 0)
            throw new IOException("Invalid signature timestamp");
        String sigB64 = requireText(m, "signature");
        byte[] raw = ChickPkgKeyStore.decodeCanonicalBase64(pubB64, 32);
        if (!ChickPkgKeyStore.ipnsIdFromRawPublicKey(raw).equals(ipnsId))
            throw new IOException("Envelope ipns_id does not match public_key");
        if (!ChickPkgKeyStore.canonicalSignature(ChickPkgKeyStore.decodeCanonicalBase64(sigB64, 64)))
            throw new IOException("Non-canonical Ed25519 signature");
        return new SignedEnvelope(id, version, kind, keyAlgo, keyFormat, KeyScope.publisher, pubB64, ipnsId,
                delegatedIpns, filesDigest, chartsDigest, sabun, subs, signedAt, sigB64);
    }

    public static VerificationResult verifyEnvelope(SignedEnvelope env, String expectedId, String expectedVersion,
            String expectedKind, KeyScope expectedScope, String currentFilesDigest, String currentChartsDigest,
            SabunBinding expectedSabun, List<SubpackageEntry> currentSubpackages, String trustedKeyOrIpns,
            String expectedDelegatedIpns) throws IOException {
        if (env.signedAtEpochMs() <= 0) return invalid(env, "Invalid signature timestamp");
        if (expectedKind != null && !expectedKind.equals(env.packageKind()))
            return invalid(env, "Signed package_kind mismatch");
        if (!WIRE_KEY_FORMAT.equals(env.keyFormat()))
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
        byte[] rawPub = ChickPkgKeyStore.decodeCanonicalBase64(env.publicKeyB64(), 32);
        byte[] sigBytes = ChickPkgKeyStore.decodeCanonicalBase64(env.signatureB64(), 64);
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
        byte[] payload = canonicalSigningPayload(env);
        if (!ChickPkgKeyStore.verify(rawPub, payload, sigBytes)) {
            return invalid(env, "Invalid Ed25519 signature");
        }
        if (expectedId != null && !expectedId.equals(env.id())) {
            return invalid(env, "Package id mismatch: expected " + expectedId + ", signed " + env.id());
        }
        if (expectedSabun != null && !expectedSabun.equals(env.sabun())) return invalid(env, "Sabun binding mismatch");
        if (!env.chartsDigest().equals(currentChartsDigest)) {
            return new VerificationResult(false, "Signed charts digest mismatch (DIRTY)",
                    env.ipnsId(), env.publicKeyB64(), env.keyScope(), AuthoringState.DIRTY);
        }
        if (!env.filesDigest().equals(currentFilesDigest)) {
            return new VerificationResult(false, "Package files modified after signing (DIRTY)",
                    env.ipnsId(), env.publicKeyB64(), env.keyScope(), AuthoringState.DIRTY);
        }
        if (currentSubpackages != null && !sameSubpackages(env.subpackages(), currentSubpackages)) {
            return new VerificationResult(false, "Subpackage references modified after signing (DIRTY)",
                    env.ipnsId(), env.publicKeyB64(), env.keyScope(), AuthoringState.DIRTY);
        }
        return new VerificationResult(true, "OK", env.ipnsId(), env.publicKeyB64(), env.keyScope(), AuthoringState.SIGNED);
    }

    /** The parent must already be authenticated. Dynamic children require both recomputed digests. */
    public static VerificationResult verifySubpackageChain(
            SignedEnvelope parentEnvelope,
            String subpackageId,
            String childActualCid,
            SignedEnvelope childEnvelopeOrNull,
            String childFilesDigest, String childChartsDigest
    ) throws IOException {
        SubpackageEntry ref = parentEnvelope.subpackages().stream()
                .filter(s -> s.id().equals(subpackageId))
                .findFirst()
                .orElse(null);
        if (ref == null) {
            return new VerificationResult(false, "Subpackage not declared in signed parent manifest: " + subpackageId,
                    "", "", KeyScope.publisher, AuthoringState.DIRTY);
        }
        if (ref.isPinned()) {
            if (childActualCid == null || !ref.cid().equals(childActualCid)) {
                return new VerificationResult(false,
                        "Pinned subpackage CID mismatch: expected " + ref.cid() + ", got " + childActualCid,
                        parentEnvelope.ipnsId(), parentEnvelope.publicKeyB64(), parentEnvelope.keyScope(), AuthoringState.DIRTY);
            }
            return new VerificationResult(true, "Pinned subpackage CID verified by parent signature",
                    parentEnvelope.ipnsId(), parentEnvelope.publicKeyB64(), parentEnvelope.keyScope(), AuthoringState.SIGNED);
        }
        if (ref.isDynamic()) {
            if (childEnvelopeOrNull == null) {
                return new VerificationResult(false, "Dynamic subpackage requires signed child manifest",
                        "", "", KeyScope.publisher, AuthoringState.DIRTY);
            }
            if (childFilesDigest == null || childFilesDigest.isBlank()) {
                return new VerificationResult(false, "Dynamic subpackage verification requires actual child files_digest",
                        "", "", KeyScope.publisher, AuthoringState.DIRTY);
            }
            if (childChartsDigest == null || childChartsDigest.isBlank())
                return invalid(childEnvelopeOrNull, "Missing child charts_digest");
            byte[] publisher = validateKeyPair(ref.publisherKey(), ref.publisherKeyFormat(), ref.ipns());
            return verifyEnvelope(childEnvelopeOrNull, subpackageId, null, null, KeyScope.publisher,
                    childFilesDigest, childChartsDigest, null, null,
                    Base64.getEncoder().encodeToString(publisher), ref.ipns());
        }
        return new VerificationResult(false, "Subpackage has neither pinned cid nor dynamic ipns/publisher_key",
                "", "", KeyScope.publisher, AuthoringState.DRAFT);
    }

    private static VerificationResult invalid(SignedEnvelope env, String reason) {
        return new VerificationResult(false, reason, env.ipnsId(), env.publicKeyB64(), env.keyScope(), AuthoringState.INVALID);
    }

    /** Returns the raw publisher key. The comparison uses raw bytes, so two spellings of one key never pass. */
    public static byte[] validateKeyPair(String publisherKey, String format, String ipns) throws IOException {
        byte[] publisher = PublisherKeyCodec.decodePublisherKey(publisherKey, format);
        if (Arrays.equals(publisher, ChickPkgKeyStore.rawPublicKeyFromIpnsId(ipns)))
            throw new IOException("Publisher and delegated IPNS keys must differ");
        return publisher;
    }

    public static boolean sameSubpackages(List<SubpackageEntry> a, List<SubpackageEntry> b) {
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
