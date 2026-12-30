package chickpkg.crypto;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.KeyFactory;
import java.security.Signature;
import java.security.spec.X509EncodedKeySpec;
import java.util.Arrays;
import java.util.Base64;
import java.util.Optional;

/**
 * Direct unit tests for PublisherIdentityStore, PublisherProfileMeta, PublisherSigner, and KeySyncBackend.
 */
public final class CryptoUnitTests {
    private CryptoUnitTests() {}

    public static void runAll() throws Exception {
        testProfileMeta();
        testIdentityStoreAndSigner();
        testKeySyncBackendContract();
    }

    private static void check(boolean cond, String msg) {
        if (!cond) throw new AssertionError(msg);
    }

    private static void testProfileMeta() {
        var pub = new PublisherProfileMeta(
                "pub-id", "  My Publisher  ", "", "", "", null,
                "PUBKEY_B64", "k51qzi5uqu5test", "", 100L, 200L, null);
        check(pub.isPublisher() && !pub.isPackageKey(), "default scope is publisher");
        check("My Publisher".equals(pub.displayName()), "displayName trimmed");
        check("pub-id".equals(pub.kuboKeyName()), "blank kuboKeyName defaults to keyId");
        check(pub.syncState() == PublisherProfileMeta.SyncState.LOCAL_ONLY, "publisher defaults to LOCAL_ONLY");
        var map = pub.toPublicMap();
        check(!map.containsKey("private_key") && !map.containsKey("private_key_pkcs8"),
                "toPublicMap never contains private key fields");
        check(!map.containsKey("bound_package_id"), "blank bound_package_id omitted");

        var pkg = new PublisherProfileMeta(
                "pkg-id", "Pack Key", "chickpkg-pkg", "Ed25519", "libp2p-protobuf-ed25519",
                KeyScope.package_scope, "PKGB64", "k51qzi5uqu5pkg", "my-pack", 10L, 20L, null);
        check(pkg.isPackageKey() && !pkg.isPublisher(), "package_scope predicate");
        check(pkg.syncState() == PublisherProfileMeta.SyncState.PENDING_SYNC, "package key defaults to PENDING_SYNC");
        check("my-pack".equals(pkg.toPublicMap().get("bound_package_id")), "bound_package_id included when non-blank");
    }

    private static void testIdentityStoreAndSigner() throws Exception {
        Path dataDir = Files.createTempDirectory("chickpkg-crypto-unit-");
        try {
            PublisherIdentityStore store = ChickPkgKeyStore.open(dataDir);
            PublisherProfileMeta pub = store.createProfile("Main Author", KeyScope.publisher, "");
            PublisherProfileMeta pkg = store.createProfile("Pack IPNS", KeyScope.package_scope, "");

            check(store.listProfiles().size() == 2, "listProfiles returns both profiles");
            PublisherProfileMeta renamed = store.renameProfile(pub.keyId(), "Renamed Author");
            check("Renamed Author".equals(renamed.displayName()), "renameProfile updates displayName");
            check(pub.keyId().equals(renamed.keyId()), "renameProfile preserves keyId");

            PublisherProfileMeta bound = store.bindPackageId(pkg.keyId(), "pack-a");
            check("pack-a".equals(bound.boundPackageId()), "bindPackageId binds unbound package key");
            boolean rebindRejected = false;
            try {
                store.bindPackageId(pkg.keyId(), "pack-b");
            } catch (IOException expected) {
                rebindRejected = expected.getMessage().contains("already bound");
            }
            check(rebindRejected, "bindPackageId rejects rebinding an already-bound package key");

            // PublisherSigner signs payload verifiable with Ed25519 public key
            PublisherSigner signer = store.openSigner(pub.keyId());
            check(pub.keyId().equals(signer.meta().keyId()), "signer exposes profile meta");
            byte[] payload = "canonical-payload-bytes".getBytes(StandardCharsets.UTF_8);
            byte[] sig = signer.sign(payload);
            byte[] rawPub = Base64.getDecoder().decode(signer.meta().publicKeyB64());
            byte[] x509Prefix = new byte[]{0x30, 0x2a, 0x30, 0x05, 0x06, 0x03, 0x2b, 0x65, 0x70, 0x03, 0x21, 0x00};
            byte[] x509 = new byte[x509Prefix.length + rawPub.length];
            System.arraycopy(x509Prefix, 0, x509, 0, x509Prefix.length);
            System.arraycopy(rawPub, 0, x509, x509Prefix.length, rawPub.length);
            Signature verifier = Signature.getInstance("Ed25519");
            verifier.initVerify(KeyFactory.getInstance("Ed25519").generatePublic(new X509EncodedKeySpec(x509)));
            verifier.update(payload);
            check(verifier.verify(sig), "PublisherSigner Ed25519 signature verifies");

            // Tier-1 publisher key cannot be exported to Kubo PEM; Tier-2 package key can
            boolean threwPubExport = false;
            try {
                store.exportPackageKeyPkcs8Pem(pub.keyId());
            } catch (IOException expected) {
                threwPubExport = true;
            }
            check(threwPubExport, "offline publisher key refuses PKCS8 PEM export");
            String pem = store.exportPackageKeyPkcs8Pem(pkg.keyId());
            check(pem.contains("BEGIN PRIVATE KEY") && pem.contains("END PRIVATE KEY"),
                    "package key exports valid PKCS8 PEM");

            store.deleteProfile(pkg.keyId());
            check(store.listProfiles().size() == 1, "deleteProfile removes profile");
        } finally {
            try (var walk = Files.walk(dataDir)) {
                walk.sorted(java.util.Comparator.reverseOrder()).forEach(p -> {
                    try { Files.deleteIfExists(p); } catch (IOException ignored) {}
                });
            }
        }
    }

    private static void testKeySyncBackendContract() throws Exception {
        KeySyncBackend backend = new KeySyncBackend() {
            private VaultBlob current;

            @Override
            public Optional<VaultBlob> pullVaultBlob() {
                return Optional.ofNullable(current);
            }

            @Override
            public String pushVaultBlob(byte[] blob, String expectedEtag) throws IOException {
                String actualEtag = current == null ? "" : current.etag();
                if (expectedEtag != null && !expectedEtag.equals(actualEtag)) {
                    throw new IOException("ETag mismatch");
                }
                String nextEtag = "v" + (current == null ? 1 : Integer.parseInt(actualEtag.substring(1)) + 1);
                current = new VaultBlob(blob.clone(), nextEtag);
                return nextEtag;
            }
        };
        check(backend.pullVaultBlob().isEmpty(), "empty backend returns empty Optional");
        byte[] v1 = "encrypted-vault-v1".getBytes(StandardCharsets.UTF_8);
        String etag1 = backend.pushVaultBlob(v1, "");
        check("v1".equals(etag1), "initial push returns v1 etag");
        var pulled = backend.pullVaultBlob().orElseThrow();
        check(Arrays.equals(v1, pulled.bytes()) && "v1".equals(pulled.etag()), "pulled blob matches pushed data");
        boolean conflict = false;
        try {
            backend.pushVaultBlob("stale".getBytes(StandardCharsets.UTF_8), "v0");
        } catch (IOException expected) {
            conflict = true;
        }
        check(conflict, "stale expectedEtag fails push");
    }
}
