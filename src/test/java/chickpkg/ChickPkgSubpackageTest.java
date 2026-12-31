package chickpkg;

import chickpkg.crypto.ChickPkgKeyStore;
import chickpkg.crypto.KeyScope;
import chickpkg.crypto.PackageSigner;
import chickpkg.pkg.*;
import chickpkg.pkg.ChickPkgConfig.State;
import chickpkg.ui.PackageTreeRow;
import chickpkg.ui.PanelText;
import com.sun.net.httpserver.HttpExchange;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.*;
import java.util.concurrent.ConcurrentHashMap;

import static chickpkg.ChickPkgTestSuite.*;

/**
 * Group 40: Stage 2 shared ref-counted subpackages with sequential WAL v3 commits,
 * 2-tier TUF-lite delegation, graph safety limits, per-subpackage rollback floor,
 * recursive index_only / chart.resolve / lazy PARTIAL_APPLY / verifyOffline, and UI models.
 */
final class ChickPkgSubpackageTest {
    private static int cidSeq = 1;

    public static void main(String[] args) throws Exception {
        runAll();
        System.out.println("PASS: ChickPkgSubpackageTest");
    }

    static void runAll() throws Exception {
        Path root = Files.createTempDirectory("subpackage-stage2");
        try (var node = new OpKubo()) {
            Map<String, String> ipnsMap = new ConcurrentHashMap<>();
            node.hooks.put("name/resolve", (ex, q) -> {
                String arg = q.getOrDefault("arg", List.of()).isEmpty() ? "" : q.get("arg").get(0);
                String key = arg.startsWith("/ipns/") ? arg.substring("/ipns/".length()) : arg;
                String cid = ipnsMap.get(key);
                if (cid == null) {
                    writeResponse(ex, 500, "ipns not found: " + arg);
                } else {
                    writeResponse(ex, 200, "{\"Path\":\"/ipfs/" + cid + "\"}");
                }
                return true;
            });
            tufLiteSubpackageChain(root.resolve("tuf-chain"));
            sharedRefCountedLifecycleAndLegacyPin(root.resolve("shared"), node, ipnsMap);
            graphLimitsAndRollbackEquivocation(root.resolve("limits"), node, ipnsMap);
            midGraphFailureAndOrphanReconcile(root.resolve("midfail"), node, ipnsMap);
            indexOnlyChartResolveLazyInstallAndOfflineVerify(root.resolve("indexonly"), node, ipnsMap);
            uiModelAndLocalization();
        } finally {
            WalUpdater.deleteTree(root);
        }
    }

    private static void writeResponse(HttpExchange ex, int status, String body) throws IOException {
        byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
        ex.sendResponseHeaders(status, bytes.length);
        try (var out = ex.getResponseBody()) {
            out.write(bytes);
        }
    }

    private static String nextCid() {
        int n = cidSeq++;
        char[] chars = new char[58];
        Arrays.fill(chars, 'a');
        int idx = 57;
        while (n > 0 && idx >= 0) {
            chars[idx--] = (char) ('a' + (n % 26));
            n /= 26;
        }
        return "b" + new String(chars);
    }

    private static PackageService service(Path data, OpKubo node, ChickPkgConfig.Seeding seeding) throws Exception {
        var cfg = new ChickPkgConfig();
        cfg.kuboEndpoint = node.endpoint();
        cfg.seeding = seeding;
        cfg.save(data);
        return new PackageService(data, data);
    }

    private static ChickPkgConfig.Subscription cidSub(String id, String name, String cid,
            ChickPkgConfig.SubscriptionMode mode) {
        return new ChickPkgConfig.Subscription(id, name, cid, true, ChickPkgConfig.SourceKind.snapshot, mode);
    }

    private static ChickPkgConfig.Subscription ipnsSub(String id, String name, String ipns,
            ChickPkgConfig.SubscriptionMode mode) {
        return new ChickPkgConfig.Subscription(id, name, "/ipns/" + ipns, true,
                ChickPkgConfig.SourceKind.subscription, mode);
    }

    private static ConsumerPack buildPack(Path dir, String id, String cid, String extraToml,
            Map<String, String> files, ChickPkgKeyStore.KeyRecord signer, String delegatedIpns,
            long signedAtMs, Path keyHome, OpKubo node) throws Exception {
        Files.createDirectories(dir);
        Files.writeString(dir.resolve(ChickPkgToml.FILE_NAME),
                "schema=1\nid='" + id + "'\nname='" + id + "'\nversion='2026-1-1'\n" + extraToml);
        for (var e : files.entrySet()) {
            Path p = dir.resolve(e.getKey());
            Files.createDirectories(p.getParent());
            Files.writeString(p, e.getValue());
        }
        var index = ChickPkgIndex.fromScan(BgaClassifier.scanLocalPackage(dir, keyHome), dir);
        Files.writeString(dir.resolve(ChickPkgIndex.FILE_NAME), index.toJson());
        PackageSigner.SignedEnvelope envelope = null;
        if (signer != null) {
            var scanned = BgaClassifier.scanLocalPackage(dir, keyHome);
            String filesDigest = LocalPackageSigner.computeFilesDigest(scanned.files());
            String cleanDel = PackageSigner.checkSigningKey(signer, delegatedIpns == null ? "" : delegatedIpns);
            long ts = signedAtMs > 0 ? signedAtMs : System.currentTimeMillis();
            envelope = PackageSigner.sign(signer, scanned.metadata().id, scanned.metadata().version,
                    filesDigest, scanned.metadata().subpackages, cleanDel, ts);
            Files.writeString(dir.resolve(PackageSigner.SIG_FILE_NAME),
                    chickpkg.json.JsonCodec.stringifyPretty(envelope.toMap()));
        }
        var links = new ArrayList<Map<String, Object>>();
        try (var list = Files.list(dir)) {
            for (Path p : list.sorted().toList()) {
                links.add(Map.of("Name", p.getFileName().toString(),
                        "Type", Files.isDirectory(p) ? 1 : 2, "Hash", cid));
            }
        }
        node.ls.put(cid, links);
        try (var walk = Files.walk(dir)) {
            for (Path p : walk.filter(Files::isRegularFile).toList()) {
                node.bodies.put(cid + "/" + dir.relativize(p).toString().replace('\\', '/'), Files.readString(p));
            }
        }
        return new ConsumerPack(index, envelope);
    }

    private static void tufLiteSubpackageChain(Path root) throws Exception {
        Path keys = Files.createDirectories(root.resolve("keys"));
        var parentPub = ChickPkgKeyStore.generateKey(keys, "parent-pub", KeyScope.publisher);
        var childPub = ChickPkgKeyStore.generateKey(keys, "child-pub", KeyScope.publisher);
        var otherPub = ChickPkgKeyStore.generateKey(keys, "other-pub", KeyScope.publisher);
        var childDelegated = ChickPkgKeyStore.generateKey(keys, "child-del", KeyScope.package_scope);
        var wrongDelegated = ChickPkgKeyStore.generateKey(keys, "wrong-del", KeyScope.package_scope);

        Path childDir = Files.createDirectories(root.resolve("child"));
        Files.writeString(childDir.resolve("chick-pkg.toml"), "schema=1\nid='c1'\nname='c1'\nversion='2026-1-1'\n");
        Files.writeString(childDir.resolve("s.bms"), "#TITLE C1\n");
        var signedChild = LocalPackageSigner.signLocalPackage(childDir, keys, childPub, 1000L, childDelegated.ipnsId());

        Path parentDir = Files.createDirectories(root.resolve("parent"));
        Files.writeString(parentDir.resolve("chick-pkg.toml"), """
                schema=1
                id='p1'
                name='p1'
                version='2026-1-1'
                [[subpackages]]
                id='c1'
                ipns='%s'
                public_key='%s'
                [[subpackages]]
                id='c1-tofu'
                ipns='%s'
                """.formatted(childDelegated.ipnsId(), childPub.publicKeyB64(), childDelegated.ipnsId()));
        Files.writeString(parentDir.resolve("p.bms"), "#TITLE P1\n");
        var parentEnv = LocalPackageSigner.signLocalPackage(parentDir, keys, parentPub, 1000L);

        check(PackageSigner.verifySubpackageChain(parentEnv, "c1", null, signedChild, signedChild.filesDigest()).valid(),
                "2-tier delegated IPNS + pinned publisher public_key passes");
        var wrongDelChild = LocalPackageSigner.signLocalPackage(childDir, keys, childPub, 1000L, wrongDelegated.ipnsId());
        check(!PackageSigner.verifySubpackageChain(parentEnv, "c1", null, wrongDelChild, wrongDelChild.filesDigest()).valid(),
                "mismatched delegated_ipns rejected");
        var wrongPubChild = LocalPackageSigner.signLocalPackage(childDir, keys, otherPub, 1000L, childDelegated.ipnsId());
        check(!PackageSigner.verifySubpackageChain(parentEnv, "c1", null, wrongPubChild, wrongPubChild.filesDigest()).valid(),
                "wrong publisher key rejected");

        // TOFU subpackage (no public_key in parent manifest): first use passes, continuity passes, key switch rejected.
        Path tofuDir = Files.createDirectories(root.resolve("c1-tofu"));
        Files.writeString(tofuDir.resolve("chick-pkg.toml"), "schema=1\nid='c1-tofu'\nname='c1-tofu'\nversion='2026-1-1'\n");
        Files.writeString(tofuDir.resolve("t.bms"), "#TITLE T\n");
        var tofuEnv = LocalPackageSigner.signLocalPackage(tofuDir, keys, childPub, 1000L, childDelegated.ipnsId());
        check(PackageSigner.verifySubpackageChain(parentEnv, "c1-tofu", null, tofuEnv, tofuEnv.filesDigest(), null).valid(),
                "TOFU first use accepted");
        check(PackageSigner.verifySubpackageChain(parentEnv, "c1-tofu", null, tofuEnv, tofuEnv.filesDigest(), childPub.ipnsId()).valid(),
                "TOFU matching publisher accepted");
        check(!PackageSigner.verifySubpackageChain(parentEnv, "c1-tofu", null, tofuEnv, tofuEnv.filesDigest(), otherPub.ipnsId()).valid(),
                "TOFU publisher mismatch rejected");
    }

    private static void sharedRefCountedLifecycleAndLegacyPin(Path root, OpKubo node, Map<String, String> ipnsMap)
            throws Exception {
        Path data = Files.createDirectories(root.resolve("data"));
        Path keys = Files.createDirectories(root.resolve("keys"));
        var svc = service(data, node, ChickPkgConfig.Seeding.full_pack);

        var parentPub = ChickPkgKeyStore.generateKey(keys, "p-pub", KeyScope.publisher);
        var childPub = ChickPkgKeyStore.generateKey(keys, "c-pub", KeyScope.publisher);
        var childDel = ChickPkgKeyStore.generateKey(keys, "c-del", KeyScope.package_scope);

        String childCid = nextCid();
        buildPack(root.resolve("src-child"), "shared-child", childCid, "",
                Map.of("csong/a.bms", "#TITLE SharedChild\n", "csong/a.wav", "wav"),
                childPub, childDel.ipnsId(), 1000L, keys, node);
        ipnsMap.put(childDel.ipnsId(), childCid);

        String subToml = """
                [[subpackages]]
                id='shared-child'
                ipns='%s'
                public_key='%s'
                path='packs/shared'
                """.formatted(childDel.ipnsId(), childPub.publicKeyB64());

        String parentACid = nextCid();
        buildPack(root.resolve("src-pa"), "parent-a", parentACid, subToml,
                Map.of("pa/a.bms", "#TITLE ParentA\n"), parentPub, null, 1000L, keys, node);
        String parentBCid = nextCid();
        buildPack(root.resolve("src-pb"), "parent-b", parentBCid, subToml,
                Map.of("pb/b.bms", "#TITLE ParentB\n"), parentPub, null, 1000L, keys, node);

        // Seed v1 legacyUnattributed pin and verify it is never touched by subpackage GC.
        String legacyCid = nextCid();
        node.pins.put(legacyCid, "recursive");
        var cfg = ChickPkgConfig.load(data);
        cfg.subscriptions.add(cidSub("parent-a", "Parent A", parentACid, ChickPkgConfig.SubscriptionMode.full_install));
        cfg.subscriptions.add(cidSub("parent-b", "Parent B", parentBCid, ChickPkgConfig.SubscriptionMode.full_install));
        cfg.save(data);

        State initState = State.load(data);
        initState.lastActivePeerId = node.peerId;
        initState.legacyUnattributed.put(legacyCid, new State.LegacyPinRecord());
        initState.save(data);

        svc.syncSubscriptions("parent-a", null, null);
        State st1 = State.load(data);
        var childRec1 = st1.packages.get("shared-child");
        check(childRec1 != null && State.OwnerKind.SUBPACKAGE.name().equals(childRec1.origin),
                "shared-child recorded with OwnerKind.SUBPACKAGE");
        check(List.of("parent-a").equals(childRec1.parentIds), "parentIds=[parent-a]: " + childRec1.parentIds);
        check("packs/shared".equals(childRec1.logicalPath), "logicalPath preserved");
        check(childPub.ipnsId().equals(childRec1.trustedIpnsId) && childDel.ipnsId().equals(childRec1.delegatedIpns)
                && "shared-child".equals(childRec1.authenticatedPackageId) && childRec1.signedAtEpochMs == 1000L,
                "per-subpackage trust and rollback metadata persisted");
        Path sharedDir = State.resolvePackageDir(data.resolve("ipfs"), childRec1);
        check(sharedDir.equals(data.resolve("ipfs").resolve("_subpackages").resolve("shared-child")),
                "shared subpackage installed under _subpackages/<id>");
        check(Files.exists(sharedDir.resolve("csong/a.bms")), "shared subpackage files installed");
        check(node.pins.containsKey(childCid), "shared-child pinned in Kubo");
        check(childCid.equals(node.mfs.get("/chick-pkg/subpkg/shared-child")), "shared-child MFS path created");

        // Sync second parent referencing the same shared-child.
        svc.syncSubscriptions("parent-b", null, null);
        State st2 = State.load(data);
        var childRec2 = st2.packages.get("shared-child");
        check(childRec2 != null && childRec2.parentIds.equals(List.of("parent-a", "parent-b")),
                "shared-child refcount incremented to 2 parents: " + (childRec2 == null ? null : childRec2.parentIds));

        // Remove first parent: shared-child must stay alive (disk, pin, MFS) and legacy pin must stay alive.
        svc.removeSubscription("parent-a", true);
        State st3 = State.load(data);
        var childRec3 = st3.packages.get("shared-child");
        check(childRec3 != null && childRec3.parentIds.equals(List.of("parent-b")),
                "shared-child retained while parent-b still references it");
        check(Files.exists(sharedDir.resolve("csong/a.bms")), "shared-child disk files retained");
        check(node.pins.containsKey(childCid), "shared-child Kubo pin retained");
        check(childCid.equals(node.mfs.get("/chick-pkg/subpkg/shared-child")), "shared-child MFS retained");
        check(node.pins.containsKey(legacyCid), "legacyUnattributed pin preserved after parent-a removal");

        // Remove second parent: shared-child must now be cleaned up everywhere, legacy pin still preserved.
        svc.removeSubscription("parent-b", true);
        State st4 = State.load(data);
        check(!st4.packages.containsKey("shared-child"), "shared-child removed from state when unreferenced");
        check(Files.notExists(sharedDir), "shared-child folder removed when unreferenced");
        check(!node.pins.containsKey(childCid), "shared-child Kubo pin released when unreferenced");
        check(!node.mfs.containsKey("/chick-pkg/subpkg/shared-child"), "shared-child MFS removed when unreferenced");
        check(node.pins.containsKey(legacyCid), "legacyUnattributed pin still preserved after all parents removed");
    }

    private static void graphLimitsAndRollbackEquivocation(Path root, OpKubo node, Map<String, String> ipnsMap)
            throws Exception {
        Path data = Files.createDirectories(root.resolve("data"));
        Path keys = Files.createDirectories(root.resolve("keys"));
        var svc = service(data, node, ChickPkgConfig.Seeding.none);
        State s0 = State.load(data);
        s0.lastActivePeerId = node.peerId;
        s0.save(data);

        var pub = ChickPkgKeyStore.generateKey(keys, "lim-pub", KeyScope.publisher);
        var delA = ChickPkgKeyStore.generateKey(keys, "del-a", KeyScope.package_scope);
        var delB = ChickPkgKeyStore.generateKey(keys, "del-b", KeyScope.package_scope);

        // 1. Cycle detection: cyc-a -> cyc-b -> cyc-a
        String cycACid = nextCid();
        String cycBCid = nextCid();
        buildPack(root.resolve("cyc-a"), "cyc-a", cycACid,
                "[[subpackages]]\nid='cyc-b'\nipns='" + delB.ipnsId() + "'\npublic_key='" + pub.publicKeyB64() + "'\n",
                Map.of("a.bms", "#TITLE A\n"), pub, delA.ipnsId(), 1000L, keys, node);
        buildPack(root.resolve("cyc-b"), "cyc-b", cycBCid,
                "[[subpackages]]\nid='cyc-a'\nipns='" + delA.ipnsId() + "'\npublic_key='" + pub.publicKeyB64() + "'\n",
                Map.of("b.bms", "#TITLE B\n"), pub, delB.ipnsId(), 1000L, keys, node);
        ipnsMap.put(delA.ipnsId(), cycACid);
        ipnsMap.put(delB.ipnsId(), cycBCid);

        var cfg = ChickPkgConfig.load(data);
        cfg.subscriptions.add(ipnsSub("cyc-a", "Cycle A", delA.ipnsId(), ChickPkgConfig.SubscriptionMode.full_install));
        cfg.save(data);
        expectIOException("cycle", () -> svc.syncSubscriptions("cyc-a", null, null));

        // 2. Depth limit: depth 5 rejected (> MAX_SUBPACKAGE_DEPTH=4), depth 4 allowed.
        String prevCid = nextCid();
        buildPack(root.resolve("d5"), "d5", prevCid, "", Map.of("d5.bms", "#TITLE D5\n"), pub, null, 1000L, keys, node);
        for (int i = 4; i >= 0; i--) {
            String curCid = nextCid();
            String childId = "d" + (i + 1);
            buildPack(root.resolve("d" + i), "d" + i, curCid,
                    "[[subpackages]]\nid='" + childId + "'\ncid='" + prevCid + "'\n",
                    Map.of("d" + i + ".bms", "#TITLE D" + i + "\n"), pub, null, 1000L, keys, node);
            prevCid = curCid;
        }
        String d0Cid = prevCid;
        // Also build depth-4 chain ok0 -> ok1 -> ok2 -> ok3 -> ok4
        String okPrev = nextCid();
        buildPack(root.resolve("ok4"), "ok4", okPrev, "", Map.of("ok4.bms", "#TITLE OK4\n"), pub, null, 1000L, keys, node);
        for (int i = 3; i >= 0; i--) {
            String curCid = nextCid();
            buildPack(root.resolve("ok" + i), "ok" + i, curCid,
                    "[[subpackages]]\nid='ok" + (i + 1) + "'\ncid='" + okPrev + "'\n",
                    Map.of("ok" + i + ".bms", "#TITLE OK" + i + "\n"), pub, null, 1000L, keys, node);
            okPrev = curCid;
        }
        String ok0Cid = okPrev;

        cfg = ChickPkgConfig.load(data);
        cfg.subscriptions.add(cidSub("d0", "Too Deep", d0Cid, ChickPkgConfig.SubscriptionMode.full_install));
        cfg.subscriptions.add(cidSub("ok0", "Max Depth OK", ok0Cid, ChickPkgConfig.SubscriptionMode.full_install));
        cfg.save(data);
        expectIOException("depth", () -> svc.syncSubscriptions("d0", null, null));
        svc.syncSubscriptions("ok0", null, null);
        check(State.load(data).packages.containsKey("ok4"), "depth 4 subpackage chain succeeds");

        // 3. Count limit: 65 subpackages rejected (> MAX_SUBPACKAGES_PER_ROOT=64).
        StringBuilder manyToml = new StringBuilder();
        for (int i = 0; i < 65; i++) {
            manyToml.append("[[subpackages]]\nid='m").append(i).append("'\ncid='").append(nextCid()).append("'\n");
        }
        String manyCid = nextCid();
        buildPack(root.resolve("many"), "many-root", manyCid, manyToml.toString(),
                Map.of("m.bms", "#TITLE Many\n"), pub, null, 1000L, keys, node);
        cfg = ChickPkgConfig.load(data);
        cfg.subscriptions.add(cidSub("many-root", "Many", manyCid, ChickPkgConfig.SubscriptionMode.full_install));
        cfg.save(data);
        expectIOException("exceeds limit", () -> svc.syncSubscriptions("many-root", null, null));

        // 4. Per-subpackage rollback and equivocation defense on dynamic IPNS subpackage.
        var dynDel = ChickPkgKeyStore.generateKey(keys, "dyn-del", KeyScope.package_scope);
        String dynV2Cid = nextCid();
        buildPack(root.resolve("dyn-v2"), "dyn-child", dynV2Cid, "",
                Map.of("d.bms", "#TITLE V2\n"), pub, dynDel.ipnsId(), 2000L, keys, node);
        ipnsMap.put(dynDel.ipnsId(), dynV2Cid);

        String dynParentCid = nextCid();
        buildPack(root.resolve("dyn-parent"), "dyn-parent", dynParentCid,
                "[[subpackages]]\nid='dyn-child'\nipns='" + dynDel.ipnsId() + "'\npublic_key='" + pub.publicKeyB64() + "'\n",
                Map.of("p.bms", "#TITLE P\n"), pub, null, 2000L, keys, node);
        cfg = ChickPkgConfig.load(data);
        cfg.subscriptions.add(cidSub("dyn-parent", "Dyn Parent", dynParentCid, ChickPkgConfig.SubscriptionMode.full_install));
        cfg.save(data);
        svc.syncSubscriptions("dyn-parent", null, null);
        check(State.load(data).packages.get("dyn-child").signedAtEpochMs == 2000L, "initial signedAt=2000");

        // Rollback attempt: signedAt=1000 < 2000.
        String dynRollbackCid = nextCid();
        buildPack(root.resolve("dyn-rb"), "dyn-child", dynRollbackCid, "",
                Map.of("d.bms", "#TITLE V1-Rollback\n"), pub, dynDel.ipnsId(), 1000L, keys, node);
        ipnsMap.put(dynDel.ipnsId(), dynRollbackCid);
        expectIOException("rollback", () -> svc.syncSubscriptions("dyn-parent", null, null));
        check(State.load(data).packages.get("dyn-child").signedAtEpochMs == 2000L, "rollback blocked and floor kept");

        // Equivocation attempt: same signedAt=2000 with different filesDigest.
        String dynEquivCid = nextCid();
        buildPack(root.resolve("dyn-eq"), "dyn-child", dynEquivCid, "",
                Map.of("d.bms", "#TITLE V2-Equivocated\n"), pub, dynDel.ipnsId(), 2000L, keys, node);
        ipnsMap.put(dynDel.ipnsId(), dynEquivCid);
        expectIOException("equivocation", () -> svc.syncSubscriptions("dyn-parent", null, null));
    }

    private static void midGraphFailureAndOrphanReconcile(Path root, OpKubo node, Map<String, String> ipnsMap)
            throws Exception {
        Path data = Files.createDirectories(root.resolve("data"));
        Path keys = Files.createDirectories(root.resolve("keys"));
        var svc = service(data, node, ChickPkgConfig.Seeding.full_pack);
        State s0 = State.load(data);
        s0.lastActivePeerId = node.peerId;
        s0.save(data);

        var pub = ChickPkgKeyStore.generateKey(keys, "mf-pub", KeyScope.publisher);
        var parentDel = ChickPkgKeyStore.generateKey(keys, "mf-pdel", KeyScope.package_scope);

        // Parent v1: no subpackages.
        String pV1Cid = nextCid();
        buildPack(root.resolve("mf-pv1"), "mf-parent", pV1Cid, "",
                Map.of("p.bms", "#TITLE V1\n"), pub, parentDel.ipnsId(), 1000L, keys, node);
        ipnsMap.put(parentDel.ipnsId(), pV1Cid);

        var cfg = ChickPkgConfig.load(data);
        cfg.subscriptions.add(ipnsSub("mf-parent", "MidFail Parent", parentDel.ipnsId(),
                ChickPkgConfig.SubscriptionMode.full_install));
        cfg.save(data);
        svc.syncSubscriptions("mf-parent", null, null);
        check(pV1Cid.equals(State.load(data).packages.get("mf-parent").resolvedCid), "parent v1 committed");

        // Parent v2: declares sib-a-ok (valid, sorts first) and sib-z-fail (missing CID in Kubo, sorts second).
        String sibOkCid = nextCid();
        buildPack(root.resolve("mf-sibok"), "sib-a-ok", sibOkCid, "",
                Map.of("ok.bms", "#TITLE SibOk\n"), pub, null, 2000L, keys, node);
        String missingCid = nextCid();
        String pV2Cid = nextCid();
        buildPack(root.resolve("mf-pv2"), "mf-parent", pV2Cid,
                "[[subpackages]]\nid='sib-a-ok'\ncid='" + sibOkCid + "'\n"
                        + "[[subpackages]]\nid='sib-z-fail'\ncid='" + missingCid + "'\n",
                Map.of("p.bms", "#TITLE V2\n"), pub, parentDel.ipnsId(), 2000L, keys, node);
        ipnsMap.put(parentDel.ipnsId(), pV2Cid);

        boolean failed = false;
        try {
            svc.syncSubscriptions("mf-parent", null, null);
        } catch (IOException expected) {
            failed = true;
        }
        check(failed, "mid-graph child failure aborts parent sync");
        State afterFail = State.load(data);
        check(pV1Cid.equals(afterFail.packages.get("mf-parent").resolvedCid),
                "parent retains v1 generation on mid-graph child failure");
        check(afterFail.packages.containsKey("sib-a-ok") && afterFail.packages.get("sib-a-ok").parentIds.isEmpty(),
                "already-committed sibling remains unreferenced candidate");

        // Reconcile cleans up unreferenced OwnerKind.SUBPACKAGE orphan.
        svc.reconcile(null, false, null);
        State afterReconcile = State.load(data);
        check(!afterReconcile.packages.containsKey("sib-a-ok"), "reconcile removes unreferenced subpackage orphan");
        check(!node.pins.containsKey(sibOkCid), "reconcile unpins orphan subpackage");
        check(!node.mfs.containsKey("/chick-pkg/subpkg/sib-a-ok"), "reconcile removes orphan subpackage MFS");
        check(Files.notExists(data.resolve("ipfs").resolve("_subpackages").resolve("sib-a-ok")),
                "reconcile removes orphan subpackage local directory");
    }

    private static void indexOnlyChartResolveLazyInstallAndOfflineVerify(Path root, OpKubo node,
            Map<String, String> ipnsMap) throws Exception {
        Path data = Files.createDirectories(root.resolve("data"));
        Path keys = Files.createDirectories(root.resolve("keys"));
        var svc = service(data, node, ChickPkgConfig.Seeding.full_pack);
        State s0 = State.load(data);
        s0.lastActivePeerId = node.peerId;
        s0.save(data);

        var pub = ChickPkgKeyStore.generateKey(keys, "io-pub", KeyScope.publisher);
        String childCid = nextCid();
        var childPack = buildPack(root.resolve("io-child"), "idx-child", childCid, "",
                Map.of("childsong/c.bms", "#TITLE ChildChart\n", "childsong/c.wav", "child-wav"),
                pub, null, 1000L, keys, node);
        String parentCid = nextCid();
        buildPack(root.resolve("io-parent"), "idx-parent", parentCid,
                "[[subpackages]]\nid='idx-child'\ncid='" + childCid + "'\npath='nested/child'\n",
                Map.of("psong/p.bms", "#TITLE ParentChart\n"), pub, null, 1000L, keys, node);

        var cfg = ChickPkgConfig.load(data);
        cfg.subscriptions.add(cidSub("idx-parent", "Index Parent", parentCid, ChickPkgConfig.SubscriptionMode.index_only));
        cfg.save(data);

        node.pins.clear();
        node.mfs.clear();
        svc.syncSubscriptions("idx-parent", null, null);
        check(node.pins.isEmpty() && node.mfs.isEmpty(), "recursive index_only creates 0 pins and 0 MFS entries");
        check(PackageIndexStore.loadIndex(data, "idx-parent").isPresent()
                && PackageIndexStore.loadIndex(data, "idx-child").isPresent(),
                "recursive index_only saves both parent and child indexes");
        check(Files.notExists(data.resolve("ipfs").resolve("_subpackages").resolve("idx-child")),
                "index_only does not materialize child files yet");

        // Lock-free resolveReadOnly traverses parent -> subpackageLinks.
        String childSha = childPack.index().charts().get(0).sha256();
        node.calls.clear();
        var dl = ChartDownloadService.readOnly(data, data);
        var resolved = dl.resolveReadOnly(childSha, null, false);
        check("index_hit".equals(resolved.status()) && !resolved.candidates().isEmpty()
                && "idx-child".equals(resolved.candidates().get(0).packageId())
                && "childsong/c.bms".equals(resolved.candidates().get(0).relativePath()) && node.calls.isEmpty(),
                "lock-free chart.resolve finds chart inside subpackage with 0 Kubo RPC: " + resolved);

        // Lazy PARTIAL_APPLY installs song directly into <ipfsRoot>/_subpackages/idx-child.
        var installed = svc.downloadByRequest(childSha, null, null, null, null, null, null);
        Path expectedChart = data.resolve("ipfs").resolve("_subpackages").resolve("idx-child")
                .resolve("childsong").resolve("c.bms");
        check(Files.exists(expectedChart) && installed.matchedCharts().contains(expectedChart),
                "lazy PARTIAL_APPLY targets _subpackages/<id>: " + installed.matchedCharts());

        // Switch to full sync and test recursive verifyOffline (PASS, FAIL on child tamper, INCOMPLETE on missing child).
        cfg = ChickPkgConfig.load(data);
        cfg.subscriptions.set(0, cidSub("idx-parent", "Index Parent", parentCid, ChickPkgConfig.SubscriptionMode.full_install));
        cfg.save(data);
        svc.syncSubscriptions("idx-parent", null, null);

        node.calls.clear();
        var pass = svc.verifyOffline("idx-parent", PackageService.OfflineVerifyMode.FULL);
        check(pass.status() == PackageService.OfflineVerifyStatus.PASS && node.calls.isEmpty(),
                "recursive verifyOffline PASS with 0 Kubo calls: " + pass);

        // Tamper child file -> FAIL.
        Files.writeString(expectedChart, "#TITLE TAMPERED\n");
        var fail = svc.verifyOffline("idx-parent", PackageService.OfflineVerifyMode.FULL);
        check(fail.status() == PackageService.OfflineVerifyStatus.FAIL,
                "recursive verifyOffline detects tampered child file: " + fail);

        // Delete child folder -> INCOMPLETE.
        WalUpdater.deleteTree(data.resolve("ipfs").resolve("_subpackages").resolve("idx-child"));
        var incomplete = svc.verifyOffline("idx-parent", PackageService.OfflineVerifyMode.INSTALLED_ONLY);
        check(incomplete.status() == PackageService.OfflineVerifyStatus.INCOMPLETE,
                "recursive verifyOffline detects missing child folder: " + incomplete);
    }

    private static void uiModelAndLocalization() {
        String label = PanelText.subpackageSummary(Locale.ENGLISH, "shared-child", "packs/shared", "INSTALLED",
                true, List.of(PackageService.DriftKind.DRIFT_MFS.name()), 2);
        var row = PackageTreeRow.subpackage(label, "parent-a", "shared-child");
        check(row.isSubpackage() && "shared-child".equals(row.subpackageId())
                && "parent-a".equals(row.subscriptionId()) && row.toString().contains("packs/shared"),
                "PackageTreeRow.subpackage preserves subpackage metadata");
        for (Locale locale : List.of(Locale.ENGLISH, Locale.JAPANESE, Locale.KOREAN)) {
            String summary = PanelText.subpackageSummary(locale, "shared-child", "packs/shared", "INSTALLED",
                    true, List.of(PackageService.DriftKind.DRIFT_PIN.name()), 2);
            check(summary.contains("packs/shared") && summary.contains("2") && !summary.isBlank(),
                    "PanelText.subpackageSummary non-empty for " + locale + ": " + summary);
        }
    }
}
