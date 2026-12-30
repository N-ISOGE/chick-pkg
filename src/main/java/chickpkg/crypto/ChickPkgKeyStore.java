package chickpkg.crypto;

import chickpkg.ipfs.PathSafety;
import chickpkg.json.JsonCodec;
import chickpkg.util.AtomicFiles;

import javax.crypto.Cipher;
import javax.crypto.SecretKeyFactory;
import javax.crypto.spec.GCMParameterSpec;
import javax.crypto.spec.PBEKeySpec;
import javax.crypto.spec.SecretKeySpec;
import java.io.IOException;
import java.math.BigInteger;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.nio.file.attribute.*;
import java.security.*;
import java.security.spec.PKCS8EncodedKeySpec;
import java.security.spec.X509EncodedKeySpec;
import java.util.*;
import java.util.regex.Pattern;

/**
 * Plugin-owned portable cryptographic keystore under {@code <dataDir>/keys/}:
 * - Enforces 2-tier TUF-lite key isolation: offline {@code publisher} keys (package signing only, never
 *   exported to Kubo) and optional online {@code package} keys (IPNS pointer only, bound 1:1 to a package ID).
 * - Separates immutable {@code keyId} / Kubo-safe {@code kuboKeyName} from free-form {@code displayName}
 *   (spaces and Unicode allowed), and keeps public metadata ({@code <keyId>.meta.json}) readable without
 *   touching private keys or probe-signing.
 * - Uses separate no-overwrite moves under L0 data lock, POSIX 0600 or Windows ACL owner-only permissions
 *   best-effort, and optional PBKDF2-HMAC-SHA256 + AES-256-GCM 1-line recovery code export/import.
 */
public final class ChickPkgKeyStore implements PublisherIdentityStore {
    public static final String DEFAULT_KEY_ALGO = "ed25519";
    public static final String DEFAULT_KEY_FORMAT = "pem-pkcs8-cleartext";
    public static final String RECOVERY_PREFIX = "chickpkg-key-v1:";
    public static final String ERR_PUBLISHER_OFFLINE_ONLY =
            "Publisher keys are offline-only and cannot be imported to Kubo";
    public static final String ERR_SIGNING_REQUIRES_PUBLISHER =
            "Package signing requires an offline publisher key";

    private static final int KEY_SCHEMA = 2;
    private static final int MAX_RECOVERY_CODE_LENGTH = 16 * 1024;
    private static final Pattern IPNS_ID_PATTERN = Pattern.compile("k51[0-9a-z]{59}");
    private static final int MAX_DISPLAY_NAME_LEN = 80;
    private static final int PBKDF2_ITERATIONS = 210_000;
    private static final int SALT_BYTES = 16;
    private static final int GCM_IV_BYTES = 12;
    private static final int GCM_TAG_BITS = 128;
    private static final SecureRandom SECURE_RANDOM = new SecureRandom();
    private static final Pattern KEY_ID_PATTERN = Pattern.compile("[a-zA-Z0-9][a-zA-Z0-9._-]{0,63}");
    private static final Pattern PACKAGE_ID_PATTERN = Pattern.compile("[a-z0-9][a-z0-9-]{0,63}");
    private static final String META_SUFFIX = ".meta.json";

    /** ASN.1 X.509 SubjectPublicKeyInfo prefix for 32-byte raw Ed25519 public key */
    private static final byte[] ED25519_X509_PREFIX = new byte[]{
            0x30, 0x2a, 0x30, 0x05, 0x06, 0x03, 0x2b, 0x65, 0x70, 0x03, 0x21, 0x00
    };

    private final Path dataDir;

    private ChickPkgKeyStore(Path dataDir) {
        this.dataDir = Objects.requireNonNull(dataDir, "dataDir").toAbsolutePath().normalize();
    }

    public static ChickPkgKeyStore open(Path dataDir) {
        return new ChickPkgKeyStore(dataDir);
    }

    public record KeyRecord(
            String name,
            String keyAlgo,
            String keyFormat,
            KeyScope keyScope,
            String publicKeyB64,
            String ipnsId,
            String privateKeyPkcs8B64,
            long createdAtEpochMs,
            String boundPackageId,
            String displayName,
            String kuboKeyName,
            long lastUsedAtEpochMs,
            PublisherProfileMeta.SyncState syncState,
            Path keysDirectory
    ) {
        public KeyRecord {
            name = Objects.requireNonNull(name, "name");
            boundPackageId = boundPackageId == null ? "" : boundPackageId;
            displayName = (displayName == null || displayName.isBlank()) ? name : displayName.trim();
            kuboKeyName = (kuboKeyName == null || kuboKeyName.isBlank()) ? name : kuboKeyName.trim();
            syncState = syncState == null
                    ? (keyScope == KeyScope.publisher
                    ? PublisherProfileMeta.SyncState.LOCAL_ONLY
                    : PublisherProfileMeta.SyncState.PENDING_SYNC)
                    : syncState;
        }

        // Detached records have no on-disk authority for a Kubo export.
        public KeyRecord(String name, String keyAlgo, String keyFormat, KeyScope keyScope,
                String publicKeyB64, String ipnsId, String privateKeyPkcs8B64, long createdAtEpochMs,
                String boundPackageId, String displayName, String kuboKeyName, long lastUsedAtEpochMs,
                PublisherProfileMeta.SyncState syncState) {
            this(name, keyAlgo, keyFormat, keyScope, publicKeyB64, ipnsId, privateKeyPkcs8B64,
                    createdAtEpochMs, boundPackageId, displayName, kuboKeyName, lastUsedAtEpochMs, syncState, null);
        }

        public KeyRecord(String name, String keyAlgo, String keyFormat, KeyScope keyScope,
                String publicKeyB64, String ipnsId, String privateKeyPkcs8B64, long createdAtEpochMs,
                String boundPackageId) {
            this(name, keyAlgo, keyFormat, keyScope, publicKeyB64, ipnsId, privateKeyPkcs8B64,
                    createdAtEpochMs, boundPackageId, name, name, 0L, null);
        }

        public KeyRecord(String name, String keyAlgo, String keyFormat, KeyScope keyScope,
                String publicKeyB64, String ipnsId, String privateKeyPkcs8B64, long createdAtEpochMs) {
            this(name, keyAlgo, keyFormat, keyScope, publicKeyB64, ipnsId, privateKeyPkcs8B64,
                    createdAtEpochMs, "", name, name, 0L, null);
        }

        public KeyRecord(String name, KeyScope keyScope, String publicKeyB64, String ipnsId,
                String privateKeyPkcs8B64, long createdAtEpochMs) {
            this(name, DEFAULT_KEY_ALGO, DEFAULT_KEY_FORMAT, keyScope, publicKeyB64, ipnsId,
                    privateKeyPkcs8B64, createdAtEpochMs, "", name, name, 0L, null);
        }

        public String keyId() {
            return name;
        }

        public PublisherProfileMeta meta() {
            return new PublisherProfileMeta(name, displayName, kuboKeyName, keyAlgo, keyFormat, keyScope,
                    publicKeyB64, ipnsId, boundPackageId, createdAtEpochMs, lastUsedAtEpochMs, syncState);
        }

        /** Public metadata only (safe for CLI/RPC output — never includes private key). */
        public Map<String, Object> toPublicMap() {
            return meta().toPublicMap();
        }

        @Override
        public String toString() {
            return "KeyRecord[keyId=" + name + ", displayName=" + displayName + ", keyAlgo=" + keyAlgo
                    + ", keyFormat=" + keyFormat + ", keyScope=" + keyScope.wireValue()
                    + ", ipnsId=" + ipnsId + ", privateKey=<redacted>]";
        }
    }

    public static Path keysDir(Path dataDir) {
        return dataDir.toAbsolutePath().normalize().resolve("keys");
    }

    private static boolean isKeyId(String id) {
        return id != null && KEY_ID_PATTERN.matcher(id).matches() && !"self".equalsIgnoreCase(id)
                && !id.toLowerCase(Locale.ROOT).endsWith(".meta");
    }

    /** The .meta suffix belongs to public metadata, including on case-insensitive filesystems. */
    public static String validateKeyName(String name) throws IOException {
        if (name == null || !isKeyId(name.trim())) {
            throw new IOException("Invalid key name (reserved self or .meta suffix, or invalid slug): " + name);
        }
        return name.trim();
    }

    /** Validates a human-readable profile display name (spaces and Unicode allowed; no control/line chars). */
    public static String validateDisplayName(String displayName) throws IOException {
        if (displayName == null) throw new IOException("Display name is required");
        String clean = displayName.trim();
        if (clean.isEmpty() || clean.length() > MAX_DISPLAY_NAME_LEN) {
            throw new IOException("Display name must be 1 to " + MAX_DISPLAY_NAME_LEN + " characters");
        }
        if ("self".equalsIgnoreCase(clean)) {
            throw new IOException("Key name 'self' is reserved");
        }
        for (int i = 0; i < clean.length(); i++) {
            char c = clean.charAt(i);
            if (Character.isISOControl(c) || c == '\u2028' || c == '\u2029') {
                throw new IOException("Display name must not contain control characters");
            }
        }
        return clean;
    }

    // ── PublisherIdentityStore instance methods ─────────────────────────────

    @Override
    public List<PublisherProfileMeta> listProfiles() throws IOException {
        return listProfiles(dataDir);
    }

    @Override
    public PublisherProfileMeta createProfile(String displayName, KeyScope scope,
            String boundPackageId) throws IOException {
        return generateKey(dataDir, displayName, scope, boundPackageId).meta();
    }

    @Override
    public PublisherProfileMeta renameProfile(String keyId, String newDisplayName) throws IOException {
        return renameProfile(dataDir, keyId, newDisplayName);
    }

    @Override
    public void deleteProfile(String keyId) throws IOException {
        deleteProfile(dataDir, keyId);
    }

    @Override
    public PublisherSigner openSigner(String keyId) throws IOException {
        KeyRecord rec = loadKey(dataDir, keyId);
        if (rec.keyScope() != KeyScope.publisher) {
            throw new IOException(ERR_SIGNING_REQUIRES_PUBLISHER);
        }
        PublisherProfileMeta meta = rec.meta();
        return new PublisherSigner() {
            @Override
            public PublisherProfileMeta meta() {
                return meta;
            }

            @Override
            public byte[] sign(byte[] canonicalPayload) throws IOException {
                return ChickPkgKeyStore.sign(rec, canonicalPayload);
            }
        };
    }

    @Override
    public PublisherProfileMeta bindPackageId(String keyId, String packageId) throws IOException {
        return bindPackageId(dataDir, keyId, packageId).meta();
    }

    @Override
    public String exportPackageKeyPkcs8Pem(String keyId) throws IOException {
        KeyRecord rec = loadKey(dataDir, keyId);
        return toPkcs8Pem(rec);
    }

    // ── Static keystore operations ──────────────────────────────────────────

    /** Generates a new Ed25519 keypair under L0 data lock without overwriting an existing key. */
    public static KeyRecord generateKey(Path dataDir, String displayName, KeyScope scope) throws IOException {
        return generateKey(dataDir, displayName, scope, "");
    }

    public static KeyRecord generateKey(Path dataDir, String displayName, KeyScope scope,
            String boundPackageId) throws IOException {
        String cleanDisplay = validateDisplayName(displayName);
        KeyScope effectiveScope = scope == null ? KeyScope.publisher : scope;
        String cleanBound = boundPackageId == null ? "" : boundPackageId.trim();
        if (!cleanBound.isEmpty()) {
            if (effectiveScope != KeyScope.package_scope) {
                throw new IOException("Only package keys can be bound to a package id");
            }
            if (!PACKAGE_ID_PATTERN.matcher(cleanBound).matches()) {
                throw new IOException("Invalid package id");
            }
        }
        try (AutoCloseable ignored = AtomicFiles.acquireDataLock(dataDir, AtomicFiles.DEFAULT_LOCK_WAIT_MS, null)) {
            Path dir = keysDir(dataDir);
            PathSafety.rejectSymlinkOrReparsePoint(dir);
            Files.createDirectories(dir);
            restrictDirPermissionsBestEffort(dir);

            List<PublisherProfileMeta> existing = listProfilesUnlocked(dir);
            checkDisplayName(existing, cleanDisplay, null);
            checkBinding(dir, existing, cleanBound, null);
            String keyId = allocateKeyId(dir, cleanDisplay, existing);
            Path secretFile = PathSafety.resolveContained(dir, keyId + ".json");
            Path metaFile = PathSafety.resolveContained(dir, keyId + META_SUFFIX);
            if (Files.exists(secretFile, LinkOption.NOFOLLOW_LINKS) || Files.exists(metaFile, LinkOption.NOFOLLOW_LINKS)) {
                throw new IOException("Key already exists: " + keyId);
            }

            KeyPairGenerator kpg = KeyPairGenerator.getInstance("Ed25519");
            KeyPair kp = kpg.generateKeyPair();
            byte[] x509 = kp.getPublic().getEncoded();
            byte[] rawPub = extractRawEd25519PublicKey(x509);
            String pubB64 = Base64.getEncoder().encodeToString(rawPub);
            byte[] pkcs8 = kp.getPrivate().getEncoded();
            String privB64;
            try {
                privB64 = Base64.getEncoder().encodeToString(pkcs8);
            } finally {
                Arrays.fill(pkcs8, (byte) 0);
            }
            String ipnsId = ipnsIdFromRawPublicKey(rawPub);
            long now = System.currentTimeMillis();
            PublisherProfileMeta.SyncState syncState = effectiveScope == KeyScope.publisher
                    ? PublisherProfileMeta.SyncState.LOCAL_ONLY
                    : PublisherProfileMeta.SyncState.PENDING_SYNC;

            KeyRecord rec = new KeyRecord(keyId, DEFAULT_KEY_ALGO, DEFAULT_KEY_FORMAT, effectiveScope,
                    pubB64, ipnsId, privB64, now, cleanBound, cleanDisplay, keyId, 0L, syncState, dir);
            writeProfilePair(secretFile, metaFile, rec, false);
            return rec;
        } catch (IOException e) {
            throw e;
        } catch (Exception e) {
            throw new IOException("Failed to generate Ed25519 key: " + e.getMessage(), e);
        }
    }

    /**
     * Reads public sidecars for paired keys. Legacy detection parses unpaired JSON files,
     * but does not construct private keys or run probe signatures.
     */
    public static List<PublisherProfileMeta> listProfiles(Path dataDir) throws IOException {
        Path dir = keysDir(dataDir);
        if (!Files.isDirectory(dir, LinkOption.NOFOLLOW_LINKS)) return List.of();
        PathSafety.rejectSymlinkOrReparsePoint(dir);
        return listProfilesUnlocked(dir);
    }

    private static List<PublisherProfileMeta> listProfilesUnlocked(Path dir) throws IOException {
        if (!Files.isDirectory(dir, LinkOption.NOFOLLOW_LINKS)) return List.of();
        Map<String, PublisherProfileMeta> byId = new TreeMap<>();
        List<Path> entries;
        try (var stream = Files.list(dir)) {
            entries = stream.sorted(Comparator.comparing(p -> p.getFileName().toString())).toList();
        }
        // Pass 1: read public-only .meta.json files first (zero private key access).
        for (Path p : entries) {
            if (!Files.isRegularFile(p, LinkOption.NOFOLLOW_LINKS)) continue;
            String fn = p.getFileName().toString();
            if (!fn.endsWith(META_SUFFIX)) continue;
            String id = fn.substring(0, fn.length() - META_SUFFIX.length());
            if (id.toLowerCase(Locale.ROOT).endsWith(".meta")) continue;
            var fields = readFields(p, id);
            // An old key named x.meta could leave its secret at x.meta.json.
            if (fields.containsKey("private_key_pkcs8") && (id + ".meta").equalsIgnoreCase(
                    JsonCodec.asString(fields, fields.containsKey("key_id") ? "key_id" : "name"))) continue;
            var meta = parseSidecar(fields, id);
            if (Files.isRegularFile(dir.resolve(id + ".json"), LinkOption.NOFOLLOW_LINKS)) {
                byId.put(id, meta);
            }
        }
        // Pass 2: backward-compatible fallback for legacy <name>.json files without a .meta.json sibling.
        for (Path p : entries) {
            if (!Files.isRegularFile(p, LinkOption.NOFOLLOW_LINKS)) continue;
            String fn = p.getFileName().toString();
            if (!fn.endsWith(".json") || fn.toLowerCase(Locale.ROOT).endsWith(META_SUFFIX)) continue;
            String id = fn.substring(0, fn.length() - 5);
            if (byId.containsKey(id)) continue;
            var fields = readFields(p, id);
            if (isLegacy(fields)) byId.put(id, parseProfile(fields, id));
        }
        return new ArrayList<>(byId.values());
    }

    private static Map<String, Object> readFields(Path file, String expectedKeyId) throws IOException {
        PathSafety.rejectSymlinkOrReparsePoint(file);
        try {
            return JsonCodec.parseObject(Files.readString(file, StandardCharsets.UTF_8));
        } catch (IllegalArgumentException e) {
            throw new IOException("Malformed keystore metadata: " + expectedKeyId, e);
        }
    }

    private static boolean isLegacy(Map<String, Object> fields) {
        return !fields.containsKey("schema") || Long.valueOf(1).equals(JsonCodec.asLong(fields, "schema"));
    }

    private static PublisherProfileMeta parseSidecar(Map<String, Object> fields, String id) throws IOException {
        if (fields.containsKey("private_key_pkcs8") || isLegacy(fields)) {
            throw new IOException("Invalid keystore metadata: " + id);
        }
        return parseProfile(fields, id);
    }

    private static PublisherProfileMeta parseProfile(Map<String, Object> m, String expectedKeyId) throws IOException {
        if (!isLegacy(m) && (!Long.valueOf(KEY_SCHEMA).equals(JsonCodec.asLong(m, "schema"))
                || !expectedKeyId.equals(m.get("key_id"))
                || !DEFAULT_KEY_ALGO.equals(m.get("key_algo"))
                || !DEFAULT_KEY_FORMAT.equals(m.get("key_format"))
                || !("publisher".equals(m.get("key_scope")) || "package".equals(m.get("key_scope"))))) {
            throw new IOException("Invalid keystore schema or key descriptors: " + expectedKeyId);
        }
        String keyId = Optional.ofNullable(JsonCodec.asString(m, "key_id"))
                .filter(s -> !s.isBlank())
                .orElse(Optional.ofNullable(JsonCodec.asString(m, "name")).filter(s -> !s.isBlank()).orElse(expectedKeyId));
        validateKeyName(keyId);
        if (!keyId.equals(expectedKeyId)) {
            throw new IOException("Keystore key_id mismatch: " + expectedKeyId);
        }
        String displayName = Optional.ofNullable(JsonCodec.asString(m, "display_name"))
                .filter(s -> !s.isBlank()).orElse(keyId);
        String kuboKeyName = Optional.ofNullable(JsonCodec.asString(m, "kubo_key_name"))
                .filter(s -> !s.isBlank()).orElse(keyId);
        validateKeyName(kuboKeyName);
        String algo = Optional.ofNullable(JsonCodec.asString(m, "key_algo"))
                .orElse(Optional.ofNullable(JsonCodec.asString(m, "algorithm")).orElse(DEFAULT_KEY_ALGO))
                .trim().toLowerCase(Locale.ROOT);
        if (!DEFAULT_KEY_ALGO.equals(algo)) {
            throw new IOException("Unsupported key_algo '" + algo + "' in keystore entry: " + keyId);
        }
        String format = Optional.ofNullable(JsonCodec.asString(m, "key_format")).orElse(DEFAULT_KEY_FORMAT).trim();
        String pubB64 = JsonCodec.asString(m, "public_key");
        String ipnsId = JsonCodec.asString(m, "ipns_id");
        KeyScope scope = KeyScope.parseOptional(JsonCodec.asString(m, "key_scope"));
        if (scope == null) throw new IOException("Invalid keystore key_scope");
        if (pubB64 == null || pubB64.isBlank() || ipnsId == null || ipnsId.isBlank()) {
            throw new IOException("Corrupt keystore entry: " + keyId);
        }
        try {
            if (!ipnsIdFromRawPublicKey(Base64.getDecoder().decode(pubB64)).equals(ipnsId)) {
                throw new IOException("Keystore public key/IPNS mismatch: " + keyId);
            }
        } catch (IllegalArgumentException e) {
            throw new IOException("Invalid public key encoding: " + keyId, e);
        }
        if (!(m.getOrDefault("bound_package_id", "") instanceof String bound)) {
            throw new IOException("Invalid bound_package_id");
        }
        if (bound.isEmpty() && m.containsKey("bound_package_id") && !isLegacy(m)) {
            throw new IOException("Empty bound_package_id must be omitted");
        }
        if (!bound.isEmpty() && (scope != KeyScope.package_scope
                || !PACKAGE_ID_PATTERN.matcher(bound).matches())) {
            throw new IOException("Invalid bound_package_id");
        }
        Long created = JsonCodec.asLong(m, "created_at_epoch_ms");
        Long lastUsed = JsonCodec.asLong(m, "last_used_at_epoch_ms");
        String rawSync = JsonCodec.asString(m, "sync_state");
        PublisherProfileMeta.SyncState syncState;
        if (scope == KeyScope.publisher) {
            syncState = PublisherProfileMeta.SyncState.LOCAL_ONLY;
        } else if (rawSync == null || rawSync.isBlank()) {
            syncState = PublisherProfileMeta.SyncState.PENDING_SYNC;
        } else {
            try {
                syncState = PublisherProfileMeta.SyncState.valueOf(rawSync.trim());
            } catch (IllegalArgumentException e) {
                syncState = PublisherProfileMeta.SyncState.PENDING_SYNC;
            }
        }
        return new PublisherProfileMeta(keyId, displayName, kuboKeyName, algo, format, scope,
                pubB64, ipnsId, bound, created == null ? 0L : created, lastUsed == null ? 0L : lastUsed, syncState);
    }

    /** Resolves public metadata, falling back to single-file legacy entries only. */
    public static PublisherProfileMeta loadProfileMeta(Path dataDir, String keyRef) throws IOException {
        if (keyRef == null || keyRef.isBlank()) throw new IOException("Key name or id is required");
        String ref = keyRef.trim();
        Path dir = keysDir(dataDir);
        PathSafety.rejectSymlinkOrReparsePoint(dir);
        if (isKeyId(ref)) {
            Path file = PathSafety.resolveContained(dir, ref + ".json");
            Path metaFile = PathSafety.resolveContained(dir, ref + META_SUFFIX);
            if (Files.isRegularFile(file, LinkOption.NOFOLLOW_LINKS)) {
                if (Files.isRegularFile(metaFile, LinkOption.NOFOLLOW_LINKS)) {
                    return parseSidecar(readFields(metaFile, ref), ref);
                }
                var fields = readFields(file, ref);
                if (!isLegacy(fields)) throw new IOException("Missing keystore metadata: " + ref);
                return parseProfile(fields, ref);
            }
        }
        List<PublisherProfileMeta> matches = new ArrayList<>();
        for (var meta : listProfiles(dataDir)) {
            if (meta.keyId().equals(ref) || meta.kuboKeyName().equals(ref) || meta.displayName().equals(ref)) {
                matches.add(meta);
            }
        }
        if (matches.size() == 1) return matches.get(0);
        if (matches.size() > 1) throw new IOException("Ambiguous key reference (use key_id): " + ref);
        throw new IOException("Key not found in keystore: " + ref);
    }

    /** Loads a key record (including verified private key) by keyId, kuboKeyName, or displayName. */
    public static KeyRecord loadKey(Path dataDir, String keyRef) throws IOException {
        if (keyRef == null || keyRef.isBlank()) throw new IOException("Key name or id is required");
        String ref = keyRef.trim();
        Path dir = keysDir(dataDir);
        PathSafety.rejectSymlinkOrReparsePoint(dir);
        String resolvedId;
        if (isKeyId(ref)
                && Files.isRegularFile(PathSafety.resolveContained(dir, ref + ".json"), LinkOption.NOFOLLOW_LINKS)) {
            resolvedId = ref;
        } else {
            resolvedId = loadProfileMeta(dataDir, ref).keyId();
        }
        return loadKeyById(dir, resolvedId);
    }

    private static KeyRecord loadKeyById(Path dir, String keyId) throws IOException {
        String cleanId = validateKeyName(keyId);
        Path file = PathSafety.resolveContained(dir, cleanId + ".json");
        PathSafety.rejectSymlinkOrReparsePoint(file);
        if (!Files.isRegularFile(file, LinkOption.NOFOLLOW_LINKS)) {
            throw new IOException("Key not found in keystore: " + cleanId);
        }
        var m = readFields(file, cleanId);
        String privB64 = JsonCodec.asString(m, "private_key_pkcs8");
        if (privB64 == null || privB64.isBlank()) {
            throw new IOException("Corrupt keystore entry: " + cleanId);
        }
        var secret = parseProfile(m, cleanId);
        Path metaFile = PathSafety.resolveContained(dir, cleanId + META_SUFFIX);
        PublisherProfileMeta meta = secret;
        if (Files.isRegularFile(metaFile, LinkOption.NOFOLLOW_LINKS)) {
            meta = parseSidecar(readFields(metaFile, cleanId), cleanId);
            checkIdentity(secret, meta);
        } else if (!isLegacy(m) || !Files.notExists(metaFile, LinkOption.NOFOLLOW_LINKS)) {
            throw new IOException("Missing or invalid keystore metadata: " + cleanId);
        }
        var key = new KeyRecord(secret.keyId(), secret.keyAlgo(), secret.keyFormat(), secret.keyScope(),
                secret.publicKeyB64(), secret.ipnsId(), privB64, secret.createdAtEpochMs(),
                secret.boundPackageId(), meta.displayName(), secret.kuboKeyName(),
                meta.lastUsedAtEpochMs(), meta.syncState(), dir);
        verifyKeyPair(key);
        return key;
    }

    private static void checkIdentity(PublisherProfileMeta secret, PublisherProfileMeta other) throws IOException {
        if (!secret.keyId().equals(other.keyId()) || secret.keyScope() != other.keyScope()
                || !secret.boundPackageId().equals(other.boundPackageId())
                || !secret.keyAlgo().equals(other.keyAlgo()) || !secret.keyFormat().equals(other.keyFormat())
                || !secret.publicKeyB64().equals(other.publicKeyB64()) || !secret.ipnsId().equals(other.ipnsId())) {
            throw new IOException("Keystore metadata/secret mismatch: " + secret.keyId());
        }
    }

    private static boolean nameTaken(List<PublisherProfileMeta> profiles, String name, String exceptId) {
        return profiles.stream().anyMatch(p -> !p.keyId().equals(exceptId)
                && (p.displayName().equalsIgnoreCase(name) || p.keyId().equalsIgnoreCase(name)));
    }

    private static void checkDisplayName(List<PublisherProfileMeta> profiles, String name, String exceptId)
            throws IOException {
        if (nameTaken(profiles, name, exceptId)) throw new IOException("Key already exists: " + name);
    }

    private static void checkBinding(Path dir, List<PublisherProfileMeta> profiles, String packageId, String exceptId)
            throws IOException {
        if (packageId.isEmpty()) return;
        for (var profile : profiles) {
            if (profile.keyId().equals(exceptId)) continue;
            // A modified sidecar must not hide another key's existing binding.
            var file = PathSafety.resolveContained(dir, profile.keyId() + ".json");
            var secret = parseProfile(readFields(file, profile.keyId()), profile.keyId());
            checkIdentity(secret, profile);
            if (packageId.equals(secret.boundPackageId())) {
                throw new IOException("Package already bound to another key: " + packageId);
            }
        }
    }

    public static void verifyKeyPair(KeyRecord key) throws IOException {
        validateKeyName(key.name());
        if (!DEFAULT_KEY_FORMAT.equals(key.keyFormat())) throw new IOException("Unsupported key format");
        byte[] probe = "chick-pkg Ed25519 key pair check".getBytes(StandardCharsets.UTF_8);
        try {
            byte[] pub = Base64.getDecoder().decode(key.publicKeyB64());
            if (!ipnsIdFromRawPublicKey(pub).equals(key.ipnsId()) || !verify(pub, probe, sign(key, probe)))
                throw new IOException("Ed25519 key pair mismatch: " + key.name());
        } catch (IllegalArgumentException e) {
            throw new IOException("Invalid public key encoding", e);
        }
    }

    public static PublisherProfileMeta renameProfile(Path dataDir, String keyRef, String newDisplayName) throws IOException {
        String cleanDisplay = validateDisplayName(newDisplayName);
        try (var ignored = AtomicFiles.acquireDataLock(dataDir, AtomicFiles.DEFAULT_LOCK_WAIT_MS, null)) {
            Path dir = keysDir(dataDir);
            var key = loadKey(dataDir, keyRef);
            if (cleanDisplay.equals(key.displayName())) return key.meta();
            checkDisplayName(listProfilesUnlocked(dir), cleanDisplay, key.keyId());
            var updated = new KeyRecord(key.keyId(), key.keyAlgo(), key.keyFormat(), key.keyScope(),
                    key.publicKeyB64(), key.ipnsId(), key.privateKeyPkcs8B64(), key.createdAtEpochMs(),
                    key.boundPackageId(), cleanDisplay, key.kuboKeyName(), key.lastUsedAtEpochMs(), key.syncState());
            Path secretFile = PathSafety.resolveContained(dir, key.keyId() + ".json");
            Path metaFile = PathSafety.resolveContained(dir, key.keyId() + META_SUFFIX);
            writeProfilePair(secretFile, metaFile, updated, true);
            return updated.meta();
        }
    }

    public static void deleteProfile(Path dataDir, String keyRef) throws IOException {
        try (var ignored = AtomicFiles.acquireDataLock(dataDir, AtomicFiles.DEFAULT_LOCK_WAIT_MS, null)) {
            Path dir = keysDir(dataDir);
            var meta = loadProfileMeta(dataDir, keyRef);
            Path secretFile = PathSafety.resolveContained(dir, meta.keyId() + ".json");
            Path metaFile = PathSafety.resolveContained(dir, meta.keyId() + META_SUFFIX);
            AtomicFiles.deleteWithBackoff(secretFile);
            AtomicFiles.deleteWithBackoff(metaFile);
        }
    }

    public static KeyRecord bindPackageId(Path dataDir, String keyRef, String packageId) throws IOException {
        if (packageId == null || !PACKAGE_ID_PATTERN.matcher(packageId).matches())
            throw new IOException("Invalid package id");
        try (var ignored = AtomicFiles.acquireDataLock(dataDir, AtomicFiles.DEFAULT_LOCK_WAIT_MS, null)) {
            Path dir = keysDir(dataDir);
            var key = loadKey(dataDir, keyRef);
            if (key.keyScope() != KeyScope.package_scope) throw new IOException("Expected package key");
            checkBinding(dir, listProfilesUnlocked(dir), packageId, key.keyId());
            if (packageId.equals(key.boundPackageId())) return key;
            if (!key.boundPackageId().isBlank()) throw new IOException("Key already bound to " + key.boundPackageId());
            var updated = new KeyRecord(key.keyId(), key.keyAlgo(), key.keyFormat(), key.keyScope(),
                    key.publicKeyB64(), key.ipnsId(), key.privateKeyPkcs8B64(), key.createdAtEpochMs(),
                    packageId, key.displayName(), key.kuboKeyName(), key.lastUsedAtEpochMs(), key.syncState());
            Path secretFile = PathSafety.resolveContained(dir, key.keyId() + ".json");
            Path metaFile = PathSafety.resolveContained(dir, key.keyId() + META_SUFFIX);
            writeProfilePair(secretFile, metaFile, updated, true);
            return loadKeyById(dir, key.keyId());
        }
    }

    /** Records recent usage timestamp and optional sync state in public metadata without touching private keys. */
    public static void touchProfileUsage(Path dataDir, String keyRef,
            PublisherProfileMeta.SyncState newSyncState) throws IOException {
        try (var ignored = AtomicFiles.acquireDataLock(dataDir, AtomicFiles.DEFAULT_LOCK_WAIT_MS, null)) {
            Path dir = keysDir(dataDir);
            var meta = loadProfileMeta(dataDir, keyRef);
            PublisherProfileMeta.SyncState effectiveSync = meta.isPublisher()
                    ? PublisherProfileMeta.SyncState.LOCAL_ONLY
                    : (newSyncState == null ? meta.syncState() : newSyncState);
            var updated = new PublisherProfileMeta(meta.keyId(), meta.displayName(), meta.kuboKeyName(),
                    meta.keyAlgo(), meta.keyFormat(), meta.keyScope(), meta.publicKeyB64(), meta.ipnsId(),
                    meta.boundPackageId(), meta.createdAtEpochMs(), System.currentTimeMillis(), effectiveSync);
            Path metaFile = PathSafety.resolveContained(dir, meta.keyId() + META_SUFFIX);
            Map<String, Object> stored = updated.toPublicMap();
            stored.put("schema", KEY_SCHEMA);
            AtomicFiles.writeAtomicDurable(metaFile, JsonCodec.stringifyPretty(stored));
        }
    }

    /**
     * Batch-updates only {@code sync_state} in public {@code <keyId>.meta.json} sidecars under a single L0 lock
     * without touching private keys or overwriting {@code lastUsedAtEpochMs}. Skips offline publisher keys,
     * unchanged states, {@code PENDING_SYNC} -> {@code DRIFT} transitions, and concurrently deleted profiles.
     */
    public static void updateProfileSyncStates(Path dataDir,
            Map<String, PublisherProfileMeta.SyncState> updates) throws IOException {
        if (updates == null || updates.isEmpty()) return;
        try (var ignored = AtomicFiles.acquireDataLock(dataDir, AtomicFiles.DEFAULT_LOCK_WAIT_MS, null)) {
            Path dir = keysDir(dataDir);
            if (!Files.isDirectory(dir, LinkOption.NOFOLLOW_LINKS)) return;
            PathSafety.rejectSymlinkOrReparsePoint(dir);
            for (var entry : updates.entrySet()) {
                String keyId = entry.getKey();
                PublisherProfileMeta.SyncState newSyncState = entry.getValue();
                if (keyId == null || keyId.isBlank() || newSyncState == null) continue;
                Path metaFile = PathSafety.resolveContained(dir, keyId + META_SUFFIX);
                if (!Files.isRegularFile(metaFile, LinkOption.NOFOLLOW_LINKS)) continue;
                var fields = readFields(metaFile, keyId);
                if (fields.containsKey("private_key_pkcs8")) continue;
                var meta = parseSidecar(fields, keyId);
                if (meta.isPublisher()) continue;
                if (meta.syncState() == PublisherProfileMeta.SyncState.PENDING_SYNC
                        && newSyncState == PublisherProfileMeta.SyncState.DRIFT) continue;
                if (meta.syncState() == newSyncState) continue;
                var updated = new PublisherProfileMeta(meta.keyId(), meta.displayName(), meta.kuboKeyName(),
                        meta.keyAlgo(), meta.keyFormat(), meta.keyScope(), meta.publicKeyB64(), meta.ipnsId(),
                        meta.boundPackageId(), meta.createdAtEpochMs(), meta.lastUsedAtEpochMs(), newSyncState);
                Map<String, Object> stored = updated.toPublicMap();
                stored.put("schema", KEY_SCHEMA);
                AtomicFiles.writeAtomicDurable(metaFile, JsonCodec.stringifyPretty(stored));
            }
        }
    }

    public static List<KeyRecord> listKeys(Path dataDir) throws IOException {
        Path dir = keysDir(dataDir);
        if (!Files.isDirectory(dir, LinkOption.NOFOLLOW_LINKS)) return List.of();
        PathSafety.rejectSymlinkOrReparsePoint(dir);
        List<KeyRecord> out = new ArrayList<>();
        for (var meta : listProfilesUnlocked(dir)) {
            out.add(loadKeyById(dir, meta.keyId()));
        }
        return out;
    }

    /**
     * Formats a stored PKCS#8 Ed25519 private key as PEM for Kubo /api/v0/key/import?format=pem-pkcs8-cleartext.
     * Strictly refuses offline publisher keys.
     */
    public static String toPkcs8Pem(KeyRecord rec) throws IOException {
        if (rec.keyScope() != KeyScope.package_scope) {
            throw new IOException(ERR_PUBLISHER_OFFLINE_ONLY);
        }
        Path dir = rec.keysDirectory();
        if (dir == null) throw new IOException("Kubo export requires a stored package key");
        PathSafety.rejectSymlinkOrReparsePoint(dir);
        var current = loadKeyById(dir, rec.keyId());
        checkIdentity(current.meta(), rec.meta());
        if (!current.privateKeyPkcs8B64().equals(rec.privateKeyPkcs8B64())) {
            throw new IOException("Keystore key changed: " + rec.keyId());
        }
        byte[] der = Base64.getDecoder().decode(current.privateKeyPkcs8B64());
        try {
            String body = Base64.getMimeEncoder(64, new byte[]{'\n'}).encodeToString(der);
            return "-----BEGIN PRIVATE KEY-----\n" + body + "\n-----END PRIVATE KEY-----\n";
        } finally {
            Arrays.fill(der, (byte) 0);
        }
    }

    /** Exports an encrypted 1-line recovery code (PBKDF2-HMAC-SHA256 + AES-256-GCM) for backup/transfer. */
    public static String exportRecoveryCode(Path dataDir, String keyRef, char[] passphrase) throws IOException {
        if (passphrase == null || passphrase.length < 8) {
            throw new IOException("Recovery passphrase must be at least 8 characters");
        }
        KeyRecord rec = loadKey(dataDir, keyRef);
        Map<String, Object> payload = rec.toPublicMap();
        payload.put("schema", KEY_SCHEMA);
        payload.put("private_key_pkcs8", rec.privateKeyPkcs8B64());
        byte[] plain = JsonCodec.stringify(payload).getBytes(StandardCharsets.UTF_8);
        byte[] salt = new byte[SALT_BYTES];
        byte[] iv = new byte[GCM_IV_BYTES];
        try {
            SECURE_RANDOM.nextBytes(salt);
            SECURE_RANDOM.nextBytes(iv);
            SecretKeySpec aesKey = deriveRecoveryKey(passphrase, salt);
            Cipher cipher = Cipher.getInstance("AES/GCM/NoPadding");
            cipher.init(Cipher.ENCRYPT_MODE, aesKey, new GCMParameterSpec(GCM_TAG_BITS, iv));
            byte[] ct = cipher.doFinal(plain);
            byte[] blob = new byte[SALT_BYTES + GCM_IV_BYTES + ct.length];
            System.arraycopy(salt, 0, blob, 0, SALT_BYTES);
            System.arraycopy(iv, 0, blob, SALT_BYTES, GCM_IV_BYTES);
            System.arraycopy(ct, 0, blob, SALT_BYTES + GCM_IV_BYTES, ct.length);
            return RECOVERY_PREFIX + Base64.getUrlEncoder().withoutPadding().encodeToString(blob);
        } catch (GeneralSecurityException e) {
            throw new IOException("Failed to encrypt recovery code: " + e.getMessage(), e);
        } finally {
            Arrays.fill(plain, (byte) 0);
        }
    }

    /** Imports an encrypted 1-line recovery code into the local keystore without overwriting existing keys. */
    public static PublisherProfileMeta importRecoveryCode(Path dataDir, String code, char[] passphrase) throws IOException {
        if (code == null || code.length() > MAX_RECOVERY_CODE_LENGTH || !code.trim().startsWith(RECOVERY_PREFIX)) {
            throw new IOException("Invalid recovery code format");
        }
        if (passphrase == null || passphrase.length < 8) {
            throw new IOException("Recovery passphrase must be at least 8 characters");
        }
        byte[] blob;
        try {
            blob = Base64.getUrlDecoder().decode(code.trim().substring(RECOVERY_PREFIX.length()));
        } catch (IllegalArgumentException e) {
            throw new IOException("Malformed recovery code", e);
        }
        if (blob.length <= SALT_BYTES + GCM_IV_BYTES + 16) {
            throw new IOException("Truncated recovery code");
        }
        byte[] salt = Arrays.copyOfRange(blob, 0, SALT_BYTES);
        byte[] iv = Arrays.copyOfRange(blob, SALT_BYTES, SALT_BYTES + GCM_IV_BYTES);
        byte[] ct = Arrays.copyOfRange(blob, SALT_BYTES + GCM_IV_BYTES, blob.length);
        byte[] plain;
        try {
            SecretKeySpec aesKey = deriveRecoveryKey(passphrase, salt);
            Cipher cipher = Cipher.getInstance("AES/GCM/NoPadding");
            cipher.init(Cipher.DECRYPT_MODE, aesKey, new GCMParameterSpec(GCM_TAG_BITS, iv));
            plain = cipher.doFinal(ct);
        } catch (GeneralSecurityException e) {
            throw new IOException("Failed to decrypt recovery code (wrong passphrase or corrupted code)");
        }
        try {
            Map<String, Object> m = JsonCodec.parseObject(new String(plain, StandardCharsets.UTF_8));
            // The v1 transport carries a schema-2 profile. Do not apply legacy defaults here.
            if (isLegacy(m) || m.containsKey("version") || m.containsKey("algorithm")) {
                throw new IOException("Unsupported recovery payload version or algorithm");
            }
            String rawId = validateKeyName(JsonCodec.asString(m, "key_id"));
            var profile = parseProfile(m, rawId);
            String displayName = validateDisplayName(JsonCodec.asString(m, "display_name"));
            String privB64 = JsonCodec.asString(m, "private_key_pkcs8");
            if (privB64 == null || privB64.isBlank()) throw new IOException("Incomplete recovery payload");
            try (var ignored = AtomicFiles.acquireDataLock(dataDir, AtomicFiles.DEFAULT_LOCK_WAIT_MS, null)) {
                Path dir = keysDir(dataDir);
                PathSafety.rejectSymlinkOrReparsePoint(dir);
                Files.createDirectories(dir);
                restrictDirPermissionsBestEffort(dir);
                var existing = listProfilesUnlocked(dir);
                checkDisplayName(existing, displayName, null);
                checkBinding(dir, existing, profile.boundPackageId(), null);
                for (var other : existing) {
                    if (other.ipnsId().equals(profile.ipnsId())) {
                        throw new IOException("Key already exists in keystore: " + other.displayName());
                    }
                }
                String keyId = !nameTaken(existing, rawId, null)
                        && Files.notExists(PathSafety.resolveContained(dir, rawId + ".json"), LinkOption.NOFOLLOW_LINKS)
                        && Files.notExists(PathSafety.resolveContained(dir, rawId + META_SUFFIX), LinkOption.NOFOLLOW_LINKS)
                        ? rawId : allocateKeyId(dir, displayName, existing);
                KeyRecord rec = new KeyRecord(keyId, profile.keyAlgo(), profile.keyFormat(), profile.keyScope(),
                        profile.publicKeyB64(), profile.ipnsId(), privB64, profile.createdAtEpochMs(),
                        profile.boundPackageId(), displayName, keyId, 0L, null, dir);
                verifyKeyPair(rec);
                writeProfilePair(PathSafety.resolveContained(dir, keyId + ".json"),
                        PathSafety.resolveContained(dir, keyId + META_SUFFIX), rec, false);
                return rec.meta();
            }
        } catch (IllegalArgumentException e) {
            throw new IOException("Malformed decrypted recovery payload", e);
        } finally {
            Arrays.fill(plain, (byte) 0);
        }
    }

    private static SecretKeySpec deriveRecoveryKey(char[] passphrase, byte[] salt) throws GeneralSecurityException {
        PBEKeySpec spec = new PBEKeySpec(passphrase, salt, PBKDF2_ITERATIONS, 256);
        byte[] key = null;
        try {
            key = SecretKeyFactory.getInstance("PBKDF2WithHmacSHA256").generateSecret(spec).getEncoded();
            return new SecretKeySpec(key, "AES");
        } finally {
            if (key != null) Arrays.fill(key, (byte) 0);
            spec.clearPassword();
        }
    }

    public static byte[] sign(KeyRecord rec, byte[] message) throws IOException {
        if (!DEFAULT_KEY_ALGO.equalsIgnoreCase(rec.keyAlgo())) {
            throw new IOException("Unsupported signing key_algo: " + rec.keyAlgo());
        }
        byte[] der = null;
        try {
            der = Base64.getDecoder().decode(rec.privateKeyPkcs8B64());
            PrivateKey priv = KeyFactory.getInstance("Ed25519").generatePrivate(new PKCS8EncodedKeySpec(der));
            Signature sig = Signature.getInstance("Ed25519");
            sig.initSign(priv);
            sig.update(message);
            return sig.sign();
        } catch (GeneralSecurityException | IllegalArgumentException e) {
            throw new IOException("Ed25519 signing failed: " + e.getMessage(), e);
        } finally {
            if (der != null) Arrays.fill(der, (byte) 0);
        }
    }

    public static boolean verify(byte[] rawPublicKey, byte[] message, byte[] signatureBytes) throws IOException {
        if (rawPublicKey == null || rawPublicKey.length != 32 || signatureBytes == null || signatureBytes.length != 64) {
            return false;
        }
        try {
            byte[] x509 = new byte[ED25519_X509_PREFIX.length + 32];
            System.arraycopy(ED25519_X509_PREFIX, 0, x509, 0, ED25519_X509_PREFIX.length);
            System.arraycopy(rawPublicKey, 0, x509, ED25519_X509_PREFIX.length, 32);
            PublicKey pub = KeyFactory.getInstance("Ed25519").generatePublic(new X509EncodedKeySpec(x509));
            Signature sig = Signature.getInstance("Ed25519");
            sig.initVerify(pub);
            sig.update(message);
            return sig.verify(signatureBytes);
        } catch (GeneralSecurityException e) {
            return false;
        }
    }

    /**
     * Derives the exact Kubo libp2p-key CIDv1 (base36 'k' prefix) from a 32-byte raw Ed25519 public key:
     * CIDv1(0x01) + libp2p-key(0x72) + identity-multihash(0x00, 0x24) + protobuf PublicKey(0x08,0x01,0x12,0x20,pub32).
     */
    public static String ipnsIdFromRawPublicKey(byte[] rawPub) throws IOException {
        if (rawPub == null || rawPub.length != 32) {
            throw new IOException("Ed25519 raw public key must be 32 bytes");
        }
        byte[] cid = new byte[40];
        cid[0] = 0x01; // CIDv1
        cid[1] = 0x72; // libp2p-key multicodec
        cid[2] = 0x00; // identity multihash
        cid[3] = 0x24; // length 36
        cid[4] = 0x08; // field 1 (Type), varint
        cid[5] = 0x01; // Ed25519 = 1
        cid[6] = 0x12; // field 2 (Data), length-delimited
        cid[7] = 0x20; // length 32
        System.arraycopy(rawPub, 0, cid, 8, 32);
        return "k" + new BigInteger(1, cid).toString(36);
    }

    /** Extracts the 32-byte raw Ed25519 public key directly from a k51... libp2p-key CIDv1 IPNS ID. */
    public static byte[] rawPublicKeyFromIpnsId(String ipnsId) throws IOException {
        if (ipnsId == null || !IPNS_ID_PATTERN.matcher(ipnsId).matches()) {
            throw new IOException("Unsupported IPNS CIDv1 key format: " + ipnsId);
        }
        byte[] raw;
        try {
            raw = new BigInteger(ipnsId.substring(1), 36).toByteArray();
        } catch (NumberFormatException e) {
            throw new IOException("Invalid base36 IPNS ID: " + ipnsId, e);
        }
        int off = (raw.length == 41 && raw[0] == 0) ? 1 : 0;
        if (raw.length - off != 40) {
            throw new IOException("Unexpected IPNS CIDv1 byte length: " + (raw.length - off));
        }
        if (raw[off] != 0x01 || raw[off + 1] != 0x72 || raw[off + 2] != 0x00 || raw[off + 3] != 0x24
                || raw[off + 4] != 0x08 || raw[off + 5] != 0x01 || raw[off + 6] != 0x12 || raw[off + 7] != 0x20) {
            throw new IOException("IPNS ID is not an Ed25519 libp2p-key CIDv1: " + ipnsId);
        }
        return Arrays.copyOfRange(raw, off + 8, off + 40);
    }

    /** Resolves either a base64 raw Ed25519 public key or a k51... IPNS ID into 32 raw bytes. */
    public static byte[] resolveTrustedPublicKey(String keyOrIpns) throws IOException {
        if (keyOrIpns == null || keyOrIpns.isBlank()) {
            throw new IOException("Empty trusted public key / IPNS ID");
        }
        String s = keyOrIpns.trim();
        if (s.startsWith("ipns://")) s = s.substring(7);
        if (s.startsWith("/ipns/")) s = s.substring(6);
        if (s.startsWith("k51")) {
            return rawPublicKeyFromIpnsId(s);
        }
        byte[] decoded;
        try {
            decoded = Base64.getDecoder().decode(s);
        } catch (IllegalArgumentException e) {
            throw new IOException("Invalid base64 public key: " + s, e);
        }
        if (decoded.length != 32) {
            throw new IOException("Expected 32-byte Ed25519 public key, got " + decoded.length);
        }
        return decoded;
    }

    private static String allocateKeyId(Path dir, String cleanDisplay, List<PublisherProfileMeta> existing)
            throws IOException {
        if (isKeyId(cleanDisplay)) {
            Path existingSecret = PathSafety.resolveContained(dir, cleanDisplay + ".json");
            Path existingMeta = PathSafety.resolveContained(dir, cleanDisplay + META_SUFFIX);
            if (Files.notExists(existingSecret, LinkOption.NOFOLLOW_LINKS)
                    && Files.notExists(existingMeta, LinkOption.NOFOLLOW_LINKS)) {
                return cleanDisplay;
            }
        }
        String slug = cleanDisplay.toLowerCase(Locale.ROOT)
                .replaceAll("[^a-z0-9]+", "-")
                .replaceAll("^-+|-+$", "");
        if (slug.isEmpty() || "self".equalsIgnoreCase(slug)) slug = "key";
        if (slug.length() > 48) slug = slug.substring(0, 48).replaceAll("-+$", "");
        if (slug.isEmpty()) slug = "key";
        for (int i = 0; i < 16; i++) {
            byte[] rand = new byte[4];
            SECURE_RANDOM.nextBytes(rand);
            String candidate = slug + "-" + HexFormat.of().formatHex(rand);
            Path s = PathSafety.resolveContained(dir, candidate + ".json");
            Path m = PathSafety.resolveContained(dir, candidate + META_SUFFIX);
            if (!nameTaken(existing, candidate, null) && Files.notExists(s, LinkOption.NOFOLLOW_LINKS)
                    && Files.notExists(m, LinkOption.NOFOLLOW_LINKS)) {
                return candidate;
            }
        }
        throw new IOException("Unable to allocate unique key id");
    }

    private static void writeProfilePair(Path secretFile, Path metaFile, KeyRecord rec, boolean replace) throws IOException {
        Map<String, Object> publicMap = rec.toPublicMap();
        publicMap.put("schema", KEY_SCHEMA);
        Map<String, Object> secretMap = new LinkedHashMap<>(publicMap);
        secretMap.put("private_key_pkcs8", rec.privateKeyPkcs8B64());
        // Each move is separate. Roll back a failed second move. After a crash, readers
        // reject incomplete schema-2 pairs and mismatched bindings.
        String previous = replace ? Files.readString(secretFile, StandardCharsets.UTF_8) : null;
        writeKeyAtomically(secretFile, JsonCodec.stringifyPretty(secretMap), replace);
        try {
            writeKeyAtomically(metaFile, JsonCodec.stringifyPretty(publicMap), replace);
        } catch (IOException failure) {
            try {
                if (replace) writeKeyAtomically(secretFile, previous, true);
                else AtomicFiles.deleteWithBackoff(secretFile);
            } catch (IOException rollback) {
                failure.addSuppressed(rollback);
            }
            throw failure;
        }
    }

    /** Restrict the temporary file before writing secrets. Only a locked update may replace a key. */
    private static void writeKeyAtomically(Path target, String content, boolean replace) throws IOException {
        Path tmp = target.resolveSibling(target.getFileName() + ".tmp." + UUID.randomUUID());
        byte[] bytes = content.getBytes(StandardCharsets.UTF_8);
        boolean moved = false;
        try {
            try (FileChannel ch = FileChannel.open(tmp, StandardOpenOption.CREATE_NEW, StandardOpenOption.WRITE)) {
                restrictPermissionsBestEffort(tmp);
                ByteBuffer bb = ByteBuffer.wrap(bytes);
                while (bb.hasRemaining()) ch.write(bb);
                ch.force(true);
            }
            if (replace) {
                AtomicFiles.moveWithBackoff(tmp, target);
            } else if (Files.exists(target, LinkOption.NOFOLLOW_LINKS)) {
                throw new FileAlreadyExistsException(target.toString());
            } else {
                Files.move(tmp, target);
            }
            moved = true;
            restrictPermissionsBestEffort(target);
        } finally {
            Arrays.fill(bytes, (byte) 0);
            if (!moved) {
                try { Files.deleteIfExists(tmp); } catch (IOException ignored) {}
            }
        }
    }

    private static byte[] extractRawEd25519PublicKey(byte[] x509) throws IOException {
        if (x509 == null || x509.length < 32) throw new IOException("Unexpected Ed25519 X.509 encoding");
        return Arrays.copyOfRange(x509, x509.length - 32, x509.length);
    }

    static void restrictPermissionsBestEffort(Path file) {
        try {
            Files.setPosixFilePermissions(file, EnumSet.of(
                    PosixFilePermission.OWNER_READ, PosixFilePermission.OWNER_WRITE));
            return;
        } catch (UnsupportedOperationException | IOException ignored) {
            // Fall through to Windows ACL view on non-POSIX filesystems.
        }
        applyOwnerOnlyWindowsAcl(file, false);
    }

    private static void restrictDirPermissionsBestEffort(Path dir) {
        try {
            Files.setPosixFilePermissions(dir, EnumSet.of(
                    PosixFilePermission.OWNER_READ, PosixFilePermission.OWNER_WRITE, PosixFilePermission.OWNER_EXECUTE));
            return;
        } catch (UnsupportedOperationException | IOException ignored) {
            // Fall through to Windows ACL view on non-POSIX filesystems.
        }
        applyOwnerOnlyWindowsAcl(dir, true);
    }

    private static void applyOwnerOnlyWindowsAcl(Path target, boolean directory) {
        try {
            AclFileAttributeView aclView = Files.getFileAttributeView(target, AclFileAttributeView.class, LinkOption.NOFOLLOW_LINKS);
            if (aclView == null) return;
            UserPrincipal owner = aclView.getOwner();
            if (owner == null) return;
            AclEntry.Builder builder = AclEntry.newBuilder()
                    .setType(AclEntryType.ALLOW)
                    .setPrincipal(owner)
                    .setPermissions(EnumSet.allOf(AclEntryPermission.class));
            if (directory) {
                builder.setFlags(AclEntryFlag.FILE_INHERIT, AclEntryFlag.DIRECTORY_INHERIT);
            }
            aclView.setAcl(List.of(builder.build()));
        } catch (UnsupportedOperationException | IOException | SecurityException ignored) {
            // Best-effort hardening on portable filesystems (e.g., FAT32/exFAT without ACL support).
        }
    }
}
