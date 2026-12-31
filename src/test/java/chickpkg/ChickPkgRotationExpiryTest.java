package chickpkg;

import chickpkg.crypto.ChickPkgKeyStore;
import chickpkg.crypto.KeyScope;
import chickpkg.crypto.PackageSigner;
import chickpkg.json.JsonCodec;
import chickpkg.pkg.*;
import chickpkg.pkg.ChickPkgConfig.State;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.util.*;
import java.util.concurrent.atomic.AtomicReference;

import static chickpkg.ChickPkgTestSuite.*;

/**
 * Group 40: chick-pkg-sig-v4 canonical framing, offline publisher key rotation,
 * live IPNS expires_at_epoch_ms freeze-attack defense, and Archive CID dual-use
 * (zero-downtime expired fallback + explicit freeze-to-cid snapshot conversion).
 */
final class ChickPkgRotationExpiryTest {
    private static final String CID1 = "b" + "c".repeat(58);
    private static final String CID2 = "b" + "d".repeat(58);
    private static final String CID3 = "b" + "e".repeat(58);
    private static final String CID_SNAP = "b" + "f".repeat(58);

    private ChickPkgRotationExpiryTest() {}

    public static void main(String[] args) throws Exception {
        runAll();
        System.out.println("[PASS] Group 40 standalone");
    }

    static void runAll() throws Exception {
        Path root = Files.createTempDirectory("rotation-expiry-test");
        try (var node = new OpKubo()) {
            testV4CanonicalAndInteroperabilityVectors(root.resolve("vectors"));
            testPublisherKeyRotationLifecycle(root.resolve("rotation"), node);
            testLiveIpnsExpiryAndArchiveCidDualUse(root.resolve("expiry"), node);
            testCliRotationExpiryAndFreeze(root.resolve("cli"), node);
        } finally {
            WalUpdater.deleteTree(root);
        }
    }

    private static void testV4CanonicalAndInteroperabilityVectors(Path root) throws Exception {
        // Spec 02 Section 7: RFC 8032 TV1 publisher (CID-only v4, expires_at = 0)
        String tv1Pub = "11qYAYKxCrfVS/7TyWQHOg7hcvPapiMlrwIaaPcHURo=";
        String tv1Ipns = "k51qzi5uqu5dljtg5upm7x7ugan9lql3ewyknv4r4mhhkwzn8n7cnbd1unfwgq";
        String tv2Ipns = "k51qzi5uqu5dhpjot0f7ncinr7yh3njwtxy129qjgpbdu9rydw02vtek4g2ubw";
        String filesDigest = "a58c51c0e9e21db99a12c4ea76456328ae34ee886aaef28070561bdf91fba0d3";
        var subs = List.of(new PackageSigner.SubpackageEntry("art", "\u7d75", "", "", tv1Pub));

        byte[] cidPayload = PackageSigner.canonicalSigningPayload("demo", "", "ed25519", "pem-pkcs8-cleartext",
                KeyScope.publisher, tv1Pub, tv1Ipns, "", filesDigest, subs, 1700000000000L, 0L, null);
        check(cidPayload.length == 586, "v4 CID-only payload length: " + cidPayload.length);
        check(sha256Hex(cidPayload).equals("20a11265580af88cfaa02be44b2fc719b6a3291be561431001bc9ab52c0147e9"),
                "v4 CID-only payload SHA-256");

        String cidJson = """
                {
                  "schema": 1,
                  "id": "demo",
                  "version": "",
                  "key_algo": "ed25519",
                  "key_format": "pem-pkcs8-cleartext",
                  "key_scope": "publisher",
                  "public_key": "11qYAYKxCrfVS/7TyWQHOg7hcvPapiMlrwIaaPcHURo=",
                  "ipns_id": "k51qzi5uqu5dljtg5upm7x7ugan9lql3ewyknv4r4mhhkwzn8n7cnbd1unfwgq",
                  "files_digest": "a58c51c0e9e21db99a12c4ea76456328ae34ee886aaef28070561bdf91fba0d3",
                  "subpackages": [
                    {"id":"art","path":"\u7d75","mode":"dynamic","public_key":"11qYAYKxCrfVS/7TyWQHOg7hcvPapiMlrwIaaPcHURo="}
                  ],
                  "signed_at_epoch_ms": 1700000000000,
                  "expires_at_epoch_ms": 0,
                  "signature": "wYenD9sTt/zwYu97ZhwYONpMuXzQlMTcSCMHWI5frDgBAjQ306lP5KQaa5R30/Q/iL7VAgRhkjm136nC2BJjAg=="
                }
                """;
        var cidEnv = PackageSigner.parseEnvelope(cidJson);
        check(cidEnv.expiresAtEpochMs() == 0L && cidEnv.keyRotation() == null, "CID-only envelope parsed");
        var cidVer = PackageSigner.verifyEnvelope(cidEnv, "demo", "", KeyScope.publisher, filesDigest, subs, tv1Ipns, null);
        check(cidVer.valid(), "v4 CID-only vector verifies: " + cidVer.reason());

        // Spec 02 Section 7: Delegated IPNS v4 variant (expires_at = signed_at + 30d)
        long exp = 1702592000000L;
        byte[] ipnsPayload = PackageSigner.canonicalSigningPayload("demo", "", "ed25519", "pem-pkcs8-cleartext",
                KeyScope.publisher, tv1Pub, tv1Ipns, tv2Ipns, filesDigest, subs, 1700000000000L, exp, null);
        check(ipnsPayload.length == 662, "v4 delegated IPNS payload length: " + ipnsPayload.length);
        check(sha256Hex(ipnsPayload).equals("45791381fb4c76e503e784ecbd2e2c5c38b444b5c940706c7ed86ad2fdfae2b4"),
                "v4 delegated IPNS payload SHA-256");

        String ipnsJson = """
                {
                  "schema": 1,
                  "id": "demo",
                  "version": "",
                  "key_algo": "ed25519",
                  "key_format": "pem-pkcs8-cleartext",
                  "key_scope": "publisher",
                  "public_key": "11qYAYKxCrfVS/7TyWQHOg7hcvPapiMlrwIaaPcHURo=",
                  "ipns_id": "k51qzi5uqu5dljtg5upm7x7ugan9lql3ewyknv4r4mhhkwzn8n7cnbd1unfwgq",
                  "delegated_ipns": "k51qzi5uqu5dhpjot0f7ncinr7yh3njwtxy129qjgpbdu9rydw02vtek4g2ubw",
                  "files_digest": "a58c51c0e9e21db99a12c4ea76456328ae34ee886aaef28070561bdf91fba0d3",
                  "subpackages": [
                    {"id":"art","path":"\u7d75","mode":"dynamic","public_key":"11qYAYKxCrfVS/7TyWQHOg7hcvPapiMlrwIaaPcHURo="}
                  ],
                  "signed_at_epoch_ms": 1700000000000,
                  "expires_at_epoch_ms": 1702592000000,
                  "signature": "yMZIj62oTA1Z7COu+A9zlEbU/owyshNBDYeSW5IrBEcIW8fsp2yOWlqyG9kNr0K9E4dyOOlR5dlqJ4ZsZuk6AQ=="
                }
                """;
        var ipnsEnv = PackageSigner.parseEnvelope(ipnsJson);
        check(ipnsEnv.expiresAtEpochMs() == exp, "delegated IPNS expires_at parsed");
        var ipnsVer = PackageSigner.verifyEnvelope(ipnsEnv, "demo", "", KeyScope.publisher, filesDigest, subs, tv1Ipns, tv2Ipns);
        check(ipnsVer.valid(), "v4 delegated IPNS vector verifies: " + ipnsVer.reason());

        // Invalid expires_at_epoch_ms cases
        expectIOException("Invalid signature expiry", () ->
                PackageSigner.parseEnvelope(cidJson.replace("\"expires_at_epoch_ms\": 0", "\"expires_at_epoch_ms\": -1")));
        expectIOException("Invalid signature expiry", () ->
                PackageSigner.parseEnvelope(cidJson.replace("\"expires_at_epoch_ms\": 0", "\"expires_at_epoch_ms\": \"never\"")));
        expectIOException("Invalid signature expiry", () ->
                PackageSigner.parseEnvelope(cidJson.replace("\"expires_at_epoch_ms\": 0", "\"expires_at_epoch_ms\": 1700000000000")));

        // KeyRotation cryptographic unit checks
        Path keysDir = Files.createDirectories(root.resolve("keys"));
        var k1 = ChickPkgKeyStore.generateKey(keysDir, "pub-a", KeyScope.publisher);
        var k2 = ChickPkgKeyStore.generateKey(keysDir, "pub-b", KeyScope.publisher);
        var k3 = ChickPkgKeyStore.generateKey(keysDir, "pub-c", KeyScope.publisher);
        var validRot = ChickPkgKeyStore.createPublisherRotation(keysDir, "pub-a", "pub-b");
        check(PackageSigner.validateKeyRotation(validRot, k2.publicKeyB64(), k2.ipnsId(), null) == null,
                "valid key rotation passes validation");

        // Self-rotation rejected
        expectIOException("Rotation must target a different publisher key", () -> ChickPkgKeyStore.createPublisherRotation(keysDir, "pub-a", "pub-a"));

        // Mismatched new key rejected
        String mismatchErr = PackageSigner.validateKeyRotation(validRot, k3.publicKeyB64(), k3.ipnsId(), null);
        check(mismatchErr != null && mismatchErr.contains("does not match envelope signer"),
                "mismatched new key rejected: " + mismatchErr);

        // Forged rotation signature rejected
        var forgedRot = new PackageSigner.KeyRotation(
                validRot.previousPublicKeyB64(), validRot.previousIpnsId(),
                validRot.newPublicKeyB64(), validRot.newIpnsId(),
                validRot.rotatedAtEpochMs() + 1, validRot.signatureB64());
        String forgedErr = PackageSigner.validateKeyRotation(forgedRot, k2.publicKeyB64(), k2.ipnsId(), null);
        check(forgedErr != null && forgedErr.contains("Invalid key rotation signature"),
                "tampered rotation timestamp/sig rejected: " + forgedErr);
    }

    private static void testPublisherKeyRotationLifecycle(Path root, OpKubo node) throws Exception {
        Path pubKeys = Files.createDirectories(root.resolve("pub-keys"));
        Path subData = Files.createDirectories(root.resolve("sub-data"));

        var pub1 = ChickPkgKeyStore.generateKey(pubKeys, "pub1", KeyScope.publisher);
        var pub2 = ChickPkgKeyStore.generateKey(pubKeys, "pub2", KeyScope.publisher);
        var evilPub = ChickPkgKeyStore.generateKey(pubKeys, "evil", KeyScope.publisher);
        var pkgKey = ChickPkgKeyStore.generateKey(pubKeys, "pkg-rot", KeyScope.package_scope, "rot-pack");

        AtomicReference<String> ipnsTarget = new AtomicReference<>(CID1);
        node.hooks.put("name/resolve", (ex, q) -> {
            String arg = firstQuery(q, "arg");
            if (arg != null && arg.contains(pkgKey.ipnsId())) {
                sendJson(ex, 200, Map.of("Path", "/ipfs/" + ipnsTarget.get()));
                return true;
            }
            return false;
        });

        long now = System.currentTimeMillis();
        // Release 1: signed by pub1, delegated to pkgKey, expires in 30d
        publishMockPack(root.resolve("v1"), "rot-pack", "2026-1-1", CID1,
                Map.of("song/a.bms", "#TITLE V1\n"), pub1, pkgKey.ipnsId(),
                now + 30L * 86_400_000L, null, node);

        var cfg = new ChickPkgConfig();
        cfg.kuboEndpoint = node.endpoint();
        cfg.seeding = ChickPkgConfig.Seeding.none;
        cfg.subscriptions.add(new ChickPkgConfig.Subscription(
                "rot-pack", "Rot Pack", "ipns://" + pkgKey.ipnsId(), true,
                ChickPkgConfig.SourceKind.subscription, ChickPkgConfig.SubscriptionMode.full_install));
        cfg.save(subData);

        var svc = new PackageService(subData, subData);
        var r1 = svc.syncSubscriptions(null, null, null);
        check(r1.size() == 1 && CID1.equals(r1.get(0).resolvedCid()), "v1 sync succeeds");
        var st1 = State.load(subData).packages.get("rot-pack");
        check(pub1.ipnsId().equals(st1.trustedIpnsId), "TOFU pinned pub1");
        check(st1.signedExpiresAtEpochMs > now, "recorded positive signedExpiresAtEpochMs");
        check(svc.verifyOffline("rot-pack", PackageService.OfflineVerifyMode.FULL).status() == PackageService.OfflineVerifyStatus.PASS,
                "v1 offline verify PASS");

        // Forged rotation: evilPub signs v2 with a forged rotation certificate claiming pub1 -> evilPub
        var fakeRotFromEvil = new PackageSigner.KeyRotation(
                pub1.publicKeyB64(), pub1.ipnsId(),
                evilPub.publicKeyB64(), evilPub.ipnsId(),
                now + 5_000L, Base64.getEncoder().encodeToString(new byte[64]));
        publishRawMockPack(root.resolve("v2-forged"), "rot-pack", "2026-1-2", CID2,
                Map.of("song/a.bms", "#TITLE EVIL\n"), evilPub, pkgKey.ipnsId(),
                now + 5_000L, now + 30L * 86_400_000L, fakeRotFromEvil, node);
        ipnsTarget.set(CID2);
        expectIOException("Invalid key rotation signature", () -> svc.syncSubscriptions(null, null, null));
        var stAfterEvil = State.load(subData).packages.get("rot-pack");
        check(pub1.ipnsId().equals(stAfterEvil.trustedIpnsId) && CID1.equals(stAfterEvil.lastCid),
                "forged rotation leaves pub1 anchor and CID1 untouched");

        // Authorized rotation: pub1 signs rotation certificate authorizing pub2
        var validRot = ChickPkgKeyStore.createPublisherRotation(pubKeys, "pub1", "pub2");
        publishMockPackWithExplicitTimes(root.resolve("v2-valid"), "rot-pack", "2026-1-2", CID2,
                Map.of("song/a.bms", "#TITLE V2 ROTATED\n"), pub2, pkgKey.ipnsId(),
                now + 10_000L, now + 30L * 86_400_000L, validRot, node);
        ipnsTarget.set(CID2);
        var r2 = svc.syncSubscriptions(null, null, null);
        check(r2.size() == 1 && CID2.equals(r2.get(0).resolvedCid()), "authorized rotation sync succeeds");
        var st2 = State.load(subData).packages.get("rot-pack");
        check(pub2.ipnsId().equals(st2.trustedIpnsId), "TOFU anchor succeeded to pub2");
        check(CID2.equals(st2.lastCid), "lastCid updated to CID2");
        check(svc.verifyOffline("rot-pack", PackageService.OfflineVerifyMode.FULL).status() == PackageService.OfflineVerifyStatus.PASS,
                "post-rotation offline verify PASS");

        // Post-rotation replay by retired pub1 must be rejected!
        publishMockPackWithExplicitTimes(root.resolve("v3-replay"), "rot-pack", "2026-1-3", CID3,
                Map.of("song/a.bms", "#TITLE OLD KEY REPLAY\n"), pub1, pkgKey.ipnsId(),
                now + 20_000L, now + 30L * 86_400_000L, null, node);
        ipnsTarget.set(CID3);
        expectIOException("Signer key changed from previously trusted IPNS ID", () -> svc.syncSubscriptions(null, null, null));
        check(pub2.ipnsId().equals(State.load(subData).packages.get("rot-pack").trustedIpnsId),
                "post-rotation anchor remains pub2");

        // PackagePublisher integration: live IPNS forbids expiresInMs = 0, allows authorized rotation without --allow-republish-change
        Path pubData = Files.createDirectories(root.resolve("pub-data"));
        var pubCfg = new ChickPkgConfig();
        pubCfg.kuboEndpoint = node.endpoint();
        pubCfg.save(pubData);
        var p1 = ChickPkgKeyStore.generateKey(pubData, "author1", KeyScope.publisher);
        var p2 = ChickPkgKeyStore.generateKey(pubData, "author2", KeyScope.publisher);
        var pk = ChickPkgKeyStore.generateKey(pubData, "pkg-live", KeyScope.package_scope, "live-pack");
        node.keys.put(pk.kuboKeyName(), pk.ipnsId());
        Path srcDir = Files.createDirectories(root.resolve("live-src"));
        Files.writeString(srcDir.resolve("chick-pkg.toml"), "schema = 1\nid = \"live-pack\"\nname = \"Live Pack\"\nversion = \"2026-1-1\"\n");
        Files.createDirectories(srcDir.resolve("song"));
        Files.writeString(srcDir.resolve("song/a.bms"), "#TITLE Live 1\n");

        expectIOException("Live IPNS publishing requires a positive signature expiry", () ->
                PackagePublisher.publish(pubData, pubData, srcDir, "author1", null, "pkg-live",
                        false, true, null, 0L, null, null, null, null, false));

        node.nextAddCid.set(CID1);
        var pubRes1 = PackagePublisher.publish(pubData, pubData, srcDir, "author1", null, "pkg-live",
                false, true, null, 7L * 86_400_000L, null, null, null, null, false);
        check(pubRes1.ipnsPublished() && p1.ipnsId().equals(pubRes1.signerIpnsId()), "initial live publish succeeded");

        // Rotating from author1 -> author2 succeeds without allowRepublishOverwrite
        Files.writeString(srcDir.resolve("song/a.bms"), "#TITLE Live 2\n");
        node.nextAddCid.set(CID2);
        var pubRes2 = PackagePublisher.publish(pubData, pubData, srcDir, "author2", "author1", "pkg-live",
                false, true, null, 7L * 86_400_000L, null, null, null, null, false);
        check(pubRes2.ipnsPublished() && p2.ipnsId().equals(pubRes2.signerIpnsId()), "rotated live publish succeeded");
        var rotEnv = PackageSigner.parseEnvelope(Files.readString(srcDir.resolve("chick-pkg-sig.json")));
        check(rotEnv.keyRotation() != null && p1.ipnsId().equals(rotEnv.keyRotation().previousIpnsId()),
                "published envelope carries rotation certificate");
        node.hooks.remove("name/resolve");
    }

    private static void testLiveIpnsExpiryAndArchiveCidDualUse(Path root, OpKubo node) throws Exception {
        Path pubKeys = Files.createDirectories(root.resolve("pub-keys"));
        Path subData = Files.createDirectories(root.resolve("sub-data"));

        var pub1 = ChickPkgKeyStore.generateKey(pubKeys, "pub-exp", KeyScope.publisher);
        var pkgKey = ChickPkgKeyStore.generateKey(pubKeys, "pkg-exp", KeyScope.package_scope, "exp-pack");

        AtomicReference<String> ipnsTarget = new AtomicReference<>(CID1);
        node.hooks.put("name/resolve", (ex, q) -> {
            String arg = firstQuery(q, "arg");
            if (arg != null && arg.contains(pkgKey.ipnsId())) {
                sendJson(ex, 200, Map.of("Path", "/ipfs/" + ipnsTarget.get()));
                return true;
            }
            return false;
        });

        var cfg = new ChickPkgConfig();
        cfg.kuboEndpoint = node.endpoint();
        cfg.seeding = ChickPkgConfig.Seeding.full_pack;
        cfg.subscriptions.add(new ChickPkgConfig.Subscription(
                "exp-pack", "Exp Pack", "ipns://" + pkgKey.ipnsId(), true,
                ChickPkgConfig.SourceKind.subscription, ChickPkgConfig.SubscriptionMode.full_install));
        cfg.save(subData);
        var svc = new PackageService(subData, subData);

        long now = System.currentTimeMillis();

        // 1. Live IPNS subscription rejects expires_at_epoch_ms == 0
        publishMockPack(root.resolve("zero-exp"), "exp-pack", "2026-1-1", CID1,
                Map.of("song/a.bms", "#TITLE ZeroExp\n"), pub1, pkgKey.ipnsId(),
                0L, null, node);
        expectIOException("Signed subscription requires expires_at_epoch_ms", () -> svc.syncSubscriptions(null, null, null));

        // 2. Live IPNS subscription rejects already-expired initial install
        publishMockPackWithExplicitTimes(root.resolve("init-exp"), "exp-pack", "2026-1-1", CID1,
                Map.of("song/a.bms", "#TITLE InitExp\n"), pub1, pkgKey.ipnsId(),
                now - 60_000L, now - 1_000L, null, node);
        expectIOException("Signed subscription expired at", () -> svc.syncSubscriptions(null, null, null));

        // 3. Valid initial install (CID1) with full_pack pin
        String chartContent = "#TITLE ArchiveV1\n";
        publishMockPackWithExplicitTimes(root.resolve("valid-v1"), "exp-pack", "2026-1-1", CID1,
                Map.of("song/a.bms", chartContent), pub1, pkgKey.ipnsId(),
                now - 10_000L, now + 3_600_000L, null, node);
        var r1 = svc.syncSubscriptions(null, null, null);
        check(r1.size() == 1 && CID1.equals(r1.get(0).resolvedCid()), "valid initial install succeeds");
        check(node.pins.containsKey(CID1), "CID1 pinned on Kubo");
        String chartSha = sha256Hex(chartContent.getBytes(StandardCharsets.UTF_8));
        var lookup1 = ChartDownloadService.readOnly(subData, subData).resolveReadOnly(chartSha, null, false);
        check(!"NOT_FOUND".equals(lookup1.status()) && !lookup1.candidates().isEmpty(),
                "lookupByHash finds installed chart: " + lookup1);

        // 4. Upstream IPNS update points to CID2 with an EXPIRED signature -> zero-downtime fallback to CID1
        publishMockPackWithExplicitTimes(root.resolve("expired-v2"), "exp-pack", "2026-1-2", CID2,
                Map.of("song/a.bms", "#TITLE ExpiredV2\n"), pub1, pkgKey.ipnsId(),
                now - 5_000L, now - 1_000L, null, node);
        ipnsTarget.set(CID2);
        var r2 = svc.syncSubscriptions(null, null, null);
        check(r2.size() == 1 && r2.get(0).upToDate() && CID1.equals(r2.get(0).resolvedCid()),
                "expired IPNS update falls back to verified local archive CID1: " + r2.get(0));
        check(r2.get(0).warnings().stream().anyMatch(w -> w.contains("expired") && w.contains(CID1)),
                "expired fallback emits warning with CID1: " + r2.get(0).warnings());
        var stStale = State.load(subData).packages.get("exp-pack");
        check(stStale.stale && CID1.equals(stStale.resolvedCid) && CID1.equals(stStale.lastCid),
                "stale=true and local archive CID1 preserved");
        check(node.pins.containsKey(CID1), "CID1 pin preserved during expired fallback");
        check(svc.verifyOffline("exp-pack", PackageService.OfflineVerifyMode.FULL).status() == PackageService.OfflineVerifyStatus.PASS,
                "verifyOffline FULL still PASS during expired fallback");
        check(svc.verifyOffline("exp-pack", PackageService.OfflineVerifyMode.INSTALLED_ONLY).status() == PackageService.OfflineVerifyStatus.PASS,
                "verifyOffline INSTALLED_ONLY still PASS during expired fallback");
        var lookup2 = ChartDownloadService.readOnly(subData, subData).resolveReadOnly(chartSha, null, false);
        check(!"NOT_FOUND".equals(lookup2.status()) && !lookup2.candidates().isEmpty(),
                "lock-free lookup still works with zero downtime: " + lookup2);

        // 5. Explicit freeze-to-cid converts subscription to snapshot at CID1, clears stale, preserves files/pins
        String frozenCid = svc.freezeSubscriptionToArchiveCid("exp-pack");
        check(CID1.equals(frozenCid), "freeze-to-cid returns CID1: " + frozenCid);
        var cfgAfterFreeze = ChickPkgConfig.load(subData);
        var subAfterFreeze = cfgAfterFreeze.subscriptions.stream().filter(s -> "exp-pack".equals(s.id())).findFirst().orElseThrow();
        check(subAfterFreeze.sourceKind() == ChickPkgConfig.SourceKind.snapshot && CID1.equals(subAfterFreeze.source()),
                "config.toml updated to snapshot at CID1");
        var stFrozen = State.load(subData).packages.get("exp-pack");
        check(!stFrozen.stale && "CID".equals(stFrozen.sourceKind) && stFrozen.delegatedIpns.isEmpty()
                && pub1.ipnsId().equals(stFrozen.trustedIpnsId) && CID1.equals(stFrozen.lastCid),
                "frozen state clears stale & delegation while preserving publisher trust and CID1");
        check(node.pins.containsKey(CID1), "CID1 pin preserved across freeze-to-cid");
        check(svc.verifyOffline("exp-pack", PackageService.OfflineVerifyMode.FULL).status() == PackageService.OfflineVerifyStatus.PASS,
                "verifyOffline FULL PASS after freeze-to-cid");

        // Even if the archived CID1's signature is expired, syncing a snapshot succeeds permanently
        publishMockPackWithExplicitTimes(root.resolve("valid-v1-expired-now"), "exp-pack", "2026-1-1", CID1,
                Map.of("song/a.bms", chartContent), pub1, pkgKey.ipnsId(),
                now - 10_000L, now - 1_000L, null, node);
        var rFrozenSync = svc.syncSubscriptions(null, null, null);
        check(rFrozenSync.size() == 1 && CID1.equals(rFrozenSync.get(0).resolvedCid()) && !State.load(subData).packages.get("exp-pack").stale,
                "frozen snapshot sync succeeds even after original signature expiry");

        // 6. Static CID snapshot with expires_at_epoch_ms == 0 is permanently valid
        publishMockPack(root.resolve("static-snap"), "snap-pack", "2026-1-1", CID_SNAP,
                Map.of("song/s.bms", "#TITLE StaticSnap\n"), pub1, "", 0L, null, node);
        cfgAfterFreeze.subscriptions.add(new ChickPkgConfig.Subscription(
                "snap-pack", "Snap Pack", CID_SNAP, true,
                ChickPkgConfig.SourceKind.snapshot, ChickPkgConfig.SubscriptionMode.full_install));
        cfgAfterFreeze.save(subData);
        var rSnap = svc.syncSubscriptions("snap-pack", null, null);
        check(rSnap.size() == 1 && CID_SNAP.equals(rSnap.get(0).resolvedCid()), "static snapshot with expires_at=0 syncs");
        check(State.load(subData).packages.get("snap-pack").signedExpiresAtEpochMs == 0L,
                "static snapshot records signedExpiresAtEpochMs = 0");
        check(svc.verifyOffline("snap-pack", PackageService.OfflineVerifyMode.FULL).status() == PackageService.OfflineVerifyStatus.PASS,
                "static snapshot verifyOffline PASS");
        node.hooks.remove("name/resolve");
    }

    private static void testCliRotationExpiryAndFreeze(Path root, OpKubo node) throws Exception {
        Path cliData = Files.createDirectories(root.resolve("cli-data"));
        var cfg = new ChickPkgConfig();
        cfg.kuboEndpoint = node.endpoint();
        cfg.seeding = ChickPkgConfig.Seeding.none;
        cfg.save(cliData);

        var pub1 = ChickPkgKeyStore.generateKey(cliData, "cli-pub1", KeyScope.publisher);
        var pub2 = ChickPkgKeyStore.generateKey(cliData, "cli-pub2", KeyScope.publisher);
        var pkg = ChickPkgKeyStore.generateKey(cliData, "cli-pkg", KeyScope.package_scope, "cli-rot");

        Path pkgDir = Files.createDirectories(root.resolve("cli-pkg-dir"));
        Files.writeString(pkgDir.resolve("chick-pkg.toml"), "schema = 1\nid = \"cli-rot\"\nname = \"CLI Rot\"\nversion = \"2026-1-1\"\n");
        Files.createDirectories(pkgDir.resolve("song"));
        Files.writeString(pkgDir.resolve("song/a.bms"), "#TITLE CLI\n");

        // --cli sign --rotate-from cli-pub1 --expires-in 7d --ipns-key cli-pkg
        String signOut = runCliCapture("--cli", "sign",
                "--data-dir", cliData.toString(),
                "--dir", pkgDir.toString(),
                "--key", "cli-pub2",
                "--rotate-from", "cli-pub1",
                "--ipns-key", "cli-pkg",
                "--expires-in", "7d");
        var signJson = JsonCodec.parseObject(signOut);
        check(pub2.ipnsId().equals(signJson.get("ipns_id")), "CLI sign reports new publisher ipns_id");
        var env = PackageSigner.parseEnvelope(Files.readString(pkgDir.resolve("chick-pkg-sig.json")));
        check(env.keyRotation() != null && pub1.ipnsId().equals(env.keyRotation().previousIpnsId()),
                "CLI sign writes key_rotation");
        long delta = env.expiresAtEpochMs() - env.signedAtEpochMs();
        check(delta >= 7L * 86_400_000L - 5_000L && delta <= 7L * 86_400_000L + 5_000L,
                "CLI sign --expires-in 7d sets expected expiry");

        // Seed remote CID1 and verify --cli inspect, --cli status, and --cli freeze-to-cid
        long now = System.currentTimeMillis();
        var rotCert = ChickPkgKeyStore.createPublisherRotation(cliData, "cli-pub1", "cli-pub2");
        publishMockPackWithExplicitTimes(root.resolve("cli-remote"), "cli-rot", "2026-1-1", CID1,
                Map.of("song/a.bms", "#TITLE CLI Remote\n"), pub2, pkg.ipnsId(),
                now - 5_000L, now + 3_600_000L, rotCert, node);
        node.hooks.put("name/resolve", (ex, q) -> {
            String arg = firstQuery(q, "arg");
            if (arg != null && arg.contains(pkg.ipnsId())) {
                sendJson(ex, 200, Map.of("Path", "/ipfs/" + CID1));
                return true;
            }
            return false;
        });

        String inspectOut = runCliCapture("--cli", "inspect",
                "--data-dir", cliData.toString(),
                "--address", "ipns://" + pkg.ipnsId());
        var inspectJson = JsonCodec.parseObject(inspectOut);
        check(pub1.ipnsId().equals(inspectJson.get("rotatedFromIpnsId")), "CLI inspect exposes rotatedFromIpnsId");
        check(Boolean.FALSE.equals(inspectJson.get("expired")), "CLI inspect exposes expired=false");
        check(((Number) inspectJson.get("expiresAtEpochMs")).longValue() > now, "CLI inspect exposes expiresAtEpochMs");

        cfg.subscriptions.add(new ChickPkgConfig.Subscription(
                "cli-rot", "CLI Rot", "ipns://" + pkg.ipnsId(), true,
                ChickPkgConfig.SourceKind.subscription, ChickPkgConfig.SubscriptionMode.full_install));
        cfg.save(cliData);
        new PackageService(cliData, cliData).syncSubscriptions("cli-rot", null, null);

        String statusOut = runCliCapture("--cli", "status", "--data-dir", cliData.toString(), "--game-dir", cliData.toString());
        var statusJson = JsonCodec.parseObject(statusOut);
        @SuppressWarnings("unchecked")
        var pkgs = (List<Map<String, Object>>) statusJson.get("subscriptions");
        var pkgStatus = pkgs.stream().filter(m -> "cli-rot".equals(m.get("id"))).findFirst().orElseThrow();
        check(CID1.equals(pkgStatus.get("resolvedCid")) && "subscription".equals(pkgStatus.get("sourceKind")),
                "CLI status exposes resolvedCid and sourceKind: " + pkgStatus);

        String freezeOut = runCliCapture("--cli", "freeze-to-cid",
                "--data-dir", cliData.toString(),
                "--game-dir", cliData.toString(),
                "--id", "cli-rot");
        var freezeJson = JsonCodec.parseObject(freezeOut);
        check(Boolean.TRUE.equals(freezeJson.get("ok")) && CID1.equals(freezeJson.get("archiveCid"))
                && "snapshot".equals(freezeJson.get("sourceKind")),
                "CLI freeze-to-cid returns expected JSON: " + freezeJson);
        node.hooks.remove("name/resolve");
    }

    private static void publishMockPack(Path dir, String id, String version, String cid,
            Map<String, String> files, ChickPkgKeyStore.KeyRecord signer, String delegatedIpns,
            long expiresAtEpochMs, PackageSigner.KeyRotation keyRotation, OpKubo node) throws Exception {
        long signedAt = System.currentTimeMillis();
        publishMockPackWithExplicitTimes(dir, id, version, cid, files, signer, delegatedIpns,
                signedAt, expiresAtEpochMs, keyRotation, node);
    }

    private static void publishMockPackWithExplicitTimes(Path dir, String id, String version, String cid,
            Map<String, String> files, ChickPkgKeyStore.KeyRecord signer, String delegatedIpns,
            long signedAtEpochMs, long expiresAtEpochMs, PackageSigner.KeyRotation keyRotation, OpKubo node) throws Exception {
        var prep = prepareMockPack(dir, id, version, files);
        var env = PackageSigner.sign(signer, prep.scan.metadata().id, prep.scan.metadata().version,
                prep.digest, List.of(),
                delegatedIpns == null ? "" : delegatedIpns,
                signedAtEpochMs, expiresAtEpochMs, keyRotation);
        registerMockPack(cid, prep, JsonCodec.stringify(env.toMap()), files, node);
    }

    private static void publishRawMockPack(Path dir, String id, String version, String cid,
            Map<String, String> files, ChickPkgKeyStore.KeyRecord signer, String delegatedIpns,
            long signedAtEpochMs, long expiresAtEpochMs, PackageSigner.KeyRotation keyRotation, OpKubo node) throws Exception {
        var prep = prepareMockPack(dir, id, version, files);
        String cleanDelegated = delegatedIpns == null ? "" : delegatedIpns;
        byte[] payload = PackageSigner.canonicalSigningPayload(
                prep.scan.metadata().id, prep.scan.metadata().version, signer.keyAlgo(), signer.keyFormat(),
                KeyScope.publisher, signer.publicKeyB64(), signer.ipnsId(), cleanDelegated,
                prep.digest, List.of(), signedAtEpochMs, expiresAtEpochMs, keyRotation);
        byte[] sigBytes = ChickPkgKeyStore.sign(signer, payload);
        var env = new PackageSigner.SignedEnvelope(
                PackageSigner.SIG_SCHEMA, prep.scan.metadata().id, prep.scan.metadata().version,
                signer.keyAlgo(), signer.keyFormat(), KeyScope.publisher,
                signer.publicKeyB64(), signer.ipnsId(), cleanDelegated, prep.digest,
                List.of(), signedAtEpochMs, expiresAtEpochMs, keyRotation,
                Base64.getEncoder().encodeToString(sigBytes));
        registerMockPack(cid, prep, JsonCodec.stringify(env.toMap()), files, node);
    }

    private record PreparedPack(String toml, BgaClassifier.ClassifiedPackage scan, String indexJson, String digest) {}

    private static PreparedPack prepareMockPack(Path dir, String id, String version, Map<String, String> files) throws Exception {
        if (Files.exists(dir)) WalUpdater.deleteTree(dir);
        Files.createDirectories(dir);
        String toml = "schema = 1\nid = \"" + id + "\"\nname = \"" + id + "\"\nversion = \"" + version + "\"\n";
        Files.writeString(dir.resolve("chick-pkg.toml"), toml);
        for (var e : files.entrySet()) {
            Path p = dir.resolve(e.getKey());
            Files.createDirectories(p.getParent());
            Files.writeString(p, e.getValue());
        }
        var scan = BgaClassifier.scanLocalPackage(dir);
        var index = ChickPkgIndex.fromScan(scan, dir);
        String digest = LocalPackageSigner.computeFilesDigest(scan.files());
        return new PreparedPack(toml, scan, index.toJson(), digest);
    }

    private static void registerMockPack(String cid, PreparedPack prep, String sigJson,
            Map<String, String> files, OpKubo node) {
        var rootLinks = new ArrayList<Map<String, Object>>();
        rootLinks.add(Map.of("Name", "chick-pkg.toml", "Type", 2, "Hash", cid, "Size", prep.toml.getBytes(StandardCharsets.UTF_8).length));
        rootLinks.add(Map.of("Name", "chick-pkg-index.json", "Type", 2, "Hash", cid, "Size", prep.indexJson.getBytes(StandardCharsets.UTF_8).length));
        rootLinks.add(Map.of("Name", "chick-pkg-sig.json", "Type", 2, "Hash", cid, "Size", sigJson.getBytes(StandardCharsets.UTF_8).length));
        node.bodies.put(cid + "/chick-pkg.toml", prep.toml);
        node.bodies.put(cid + "/chick-pkg-index.json", prep.indexJson);
        node.bodies.put(cid + "/chick-pkg-sig.json", sigJson);

        Set<String> topDirs = new LinkedHashSet<>();
        for (var e : files.entrySet()) {
            node.bodies.put(cid + "/" + e.getKey(), e.getValue());
            int slash = e.getKey().indexOf('/');
            if (slash > 0) {
                topDirs.add(e.getKey().substring(0, slash));
            } else {
                rootLinks.add(Map.of("Name", e.getKey(), "Type", 2, "Hash", cid, "Size", e.getValue().getBytes(StandardCharsets.UTF_8).length));
            }
        }
        for (String d : topDirs) {
            rootLinks.add(Map.of("Name", d, "Type", 1, "Hash", cid, "Size", 0));
        }
        node.ls.put(cid, rootLinks);
    }

    private static String runCliCapture(String... args) throws Exception {
        PrintStream prev = System.out;
        ByteArrayOutputStream buf = new ByteArrayOutputStream();
        System.setOut(new PrintStream(buf, true, StandardCharsets.UTF_8));
        try {
            Main.main(args);
        } finally {
            System.setOut(prev);
        }
        return buf.toString(StandardCharsets.UTF_8).trim();
    }

    private static String firstQuery(Map<String, List<String>> q, String key) {
        List<String> list = q.get(key);
        return list == null || list.isEmpty() ? null : list.get(0);
    }

    private static void sendJson(com.sun.net.httpserver.HttpExchange ex, int status, Object obj) throws IOException {
        byte[] bytes = JsonCodec.stringify(obj).getBytes(StandardCharsets.UTF_8);
        ex.getResponseHeaders().set("Content-Type", "application/json");
        ex.sendResponseHeaders(status, bytes.length);
        ex.getResponseBody().write(bytes);
        ex.close();
    }

    private static String sha256Hex(byte[] data) throws Exception {
        return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(data));
    }
}
