package chickpkg.pkg;

import chickpkg.ipfs.KuboClient;
import com.sun.net.httpserver.HttpServer;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

/** Direct unit tests for package-private classes in chickpkg.pkg (GlobMatcher, PinOwnership). */
public final class PkgUnitTests {
    private static final String CID_A = "bafybeigdyrzt5sfp7udm7hu76uh7y26nf3efuylqabf3oclgtqy55fbzdi";
    private static final String CID_B = "bafybeihkoviema7g3gxyt6la7vd5ho32ictqbilu3wnlo3rs7ewhnp7lly";

    private PkgUnitTests() {}

    public static void runAll() throws Exception {
        testGlobMatcher();
        testPinOwnership();
    }

    private static void check(boolean cond, String msg) {
        if (!cond) throw new AssertionError(msg);
    }

    private static void testGlobMatcher() throws Exception {
        var matchers = GlobMatcher.compile("ignore.patterns", List.of(
                "private/**",
                "songs/*/temp?.txt",
                "assets/[a-c]_[!0-9].png",
                "dir/",
                "literal\\*star.txt"
        ));
        check(matchers.get(0).matches("private/a/b.txt"), "** matches nested paths");
        check(matchers.get(0).matches("PRIVATE/top.txt"), "glob matching is case-insensitive");
        check(!matchers.get(0).matches("public/a.txt"), "non-matching prefix rejected");

        check(matchers.get(1).matches("songs/s1/temp1.txt"), "* and ? match single segment/char");
        check(!matchers.get(1).matches("songs/a/b/temp1.txt"), "* does not cross slash");
        check(!matchers.get(1).matches("songs/s1/temp12.txt"), "? matches single char only");

        check(matchers.get(2).matches("assets/b_x.png"), "character class and negation match");
        check(!matchers.get(2).matches("assets/b_5.png"), "negated class rejects digit");
        check(!matchers.get(2).matches("assets/d_x.png"), "range rejects out-of-range char");

        check(matchers.get(3).matches("dir/sub/file.bms"), "trailing slash expands to /**");
        check(matchers.get(4).matches("literal*star.txt"), "escaped star matches literal asterisk");
        check(!matchers.get(4).matches("literalXstar.txt"), "escaped star is not wildcard");

        for (String bad : List.of("", "unclosed[abc", "dangling\\")) {
            boolean threw = false;
            try {
                GlobMatcher.compile("test", List.of(bad));
            } catch (IOException expected) {
                threw = true;
            }
            check(threw, "invalid glob rejected: " + bad);
        }
    }

    private static void testPinOwnership() throws Exception {
        // directoryPins extracts immediate parent paths
        Set<String> dirs = PinOwnership.directoryPins(List.of(CID_A + "/song/a.bms", CID_A + "/song", CID_A));
        check(dirs.contains(CID_A + "/song") && dirs.contains(CID_A), "directoryPins finds parent dirs");
        check(!dirs.contains(CID_A + "/song/a.bms"), "leaf file not treated as directory pin");

        // safeOwnerId validates subscription and on-demand IDs
        var subRec = new ChickPkgConfig.State.PackageRecord();
        subRec.id = "my-pack";
        subRec.origin = "SUBSCRIPTION";
        check(PinOwnership.safeOwnerId(subRec), "valid subscription ID is safe");
        subRec.id = "cid-0123456789abcdef";
        check(!PinOwnership.safeOwnerId(subRec), "cid- prefix rejected for subscription");
        subRec.origin = "ON_DEMAND";
        check(PinOwnership.safeOwnerId(subRec), "cid- prefix allowed for ON_DEMAND");

        // packagePins respects legacyUnattributed quarantine and peer attribution
        var state = new ChickPkgConfig.State();
        var legacyRec = new ChickPkgConfig.State.PackageRecord();
        legacyRec.id = "legacy-pack";
        legacyRec.pinnedCid = CID_A;
        legacyRec.directPins.add(CID_A + "/a.bms");
        state.legacyUnattributed.put("legacy-pack", new ChickPkgConfig.State.LegacyPinRecord(CID_A, List.of()));
        var quarantinedPins = PinOwnership.packagePins(state, "", legacyRec);
        check(quarantinedPins.isEmpty(), "quarantined legacyUnattributed record returns empty pins");

        state.legacyUnattributed.remove("legacy-pack");
        var unattributedPins = PinOwnership.packagePins(state, "", legacyRec);
        check(CID_A.equals(unattributedPins.pinnedCid) && unattributedPins.directPins.size() == 1,
                "non-quarantined legacy mirror returned when kuboPeers is empty");

        // protectedPins includes legacyUnattributed and other peer owners
        state.legacyUnattributed.put("v1-pack", new ChickPkgConfig.State.LegacyPinRecord(CID_B, List.of()));
        var peer = state.peerState("12D3KooWPeerA");
        var otherPin = new ChickPkgConfig.State.PeerPinRecord();
        otherPin.pinnedCid = CID_A;
        peer.packages.put("other-pack", otherPin);
        var protectedSet = PinOwnership.protectedPins(state, "12D3KooWPeerA",
                new ChickPkgConfig.State.OwnerKey(ChickPkgConfig.State.OwnerKind.SUBSCRIPTION, "my-pack"));
        check(protectedSet.contains(CID_A) && protectedSet.contains(CID_B),
                "protectedPins includes other peer owner and legacyUnattributed");

        // safeMfsLink & safeMfsRemove CID guard against loopback fake Kubo
        Map<String, String> mfs = new ConcurrentHashMap<>();
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/api/v0/", ex -> {
            String path = ex.getRequestURI().getPath();
            String q = ex.getRequestURI().getRawQuery();
            String arg = "";
            if (q != null) {
                for (String kv : q.split("&")) {
                    if (kv.startsWith("arg=")) {
                        arg = java.net.URLDecoder.decode(kv.substring(4), StandardCharsets.UTF_8);
                    }
                }
            }
            byte[] body;
            int code = 200;
            if (path.endsWith("/files/stat")) {
                String hash = mfs.get(arg);
                if (hash == null) {
                    code = 500;
                    body = "{\"Message\":\"file does not exist\"}".getBytes(StandardCharsets.UTF_8);
                } else {
                    body = ("{\"Hash\":\"" + hash + "\"}").getBytes(StandardCharsets.UTF_8);
                }
            } else if (path.endsWith("/files/mkdir")) {
                body = new byte[0];
            } else if (path.endsWith("/files/cp")) {
                String[] parts = q.split("&");
                String src = java.net.URLDecoder.decode(parts[0].substring(4), StandardCharsets.UTF_8);
                String dst = java.net.URLDecoder.decode(parts[1].substring(4), StandardCharsets.UTF_8);
                mfs.put(dst, src.replace("/ipfs/", ""));
                body = new byte[0];
            } else if (path.endsWith("/files/rm")) {
                mfs.remove(arg);
                body = new byte[0];
            } else {
                code = 404;
                body = new byte[0];
            }
            ex.sendResponseHeaders(code, body.length);
            ex.getResponseBody().write(body);
            ex.close();
        });
        server.start();
        try (KuboClient kubo = new KuboClient(URI.create("http://127.0.0.1:" + server.getAddress().getPort()), "")) {
            String mfsPath = "/chick-pkg/sub/test-pack";
            check(PinOwnership.safeMfsLink(kubo, mfsPath, "", CID_A), "fresh MFS link succeeds");
            check(CID_A.equals(mfs.get(mfsPath)), "MFS linked to CID_A");
            // Simulate foreign overwrite
            mfs.put(mfsPath, CID_B);
            check(!PinOwnership.safeMfsLink(kubo, mfsPath, CID_A, CID_A), "drift blocks safeMfsLink");
            check(!PinOwnership.safeMfsRemove(kubo, mfsPath, CID_A), "drift blocks safeMfsRemove");
            check(CID_B.equals(mfs.get(mfsPath)), "foreign MFS entry preserved");
            check(PinOwnership.safeMfsRemove(kubo, mfsPath, CID_B), "matching CID allows safeMfsRemove");
            check(!mfs.containsKey(mfsPath), "MFS removed when CID matches");
        } finally {
            server.stop(0);
        }
    }
}
