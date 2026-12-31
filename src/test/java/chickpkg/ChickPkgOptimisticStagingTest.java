package chickpkg;

import chickpkg.crypto.ChickPkgKeyStore;
import chickpkg.crypto.KeyScope;
import chickpkg.ipfs.KuboClient;
import chickpkg.json.JsonCodec;
import chickpkg.pkg.*;
import chickpkg.util.AtomicFiles;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;

import java.io.IOException;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.security.MessageDigest;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import static chickpkg.ChickPkgTestSuite.*;

/**
 * Regression tests for 3-phase optimistic lock-free staging (WalUpdater, PackageService, ChartDownloadService).
 */
final class ChickPkgOptimisticStagingTest {
    private static final String CID_BASE = "bafybeigdyrzt5sfp7udm7hu76uh7y26nf3efuylqabf3oclgtqy55fbzdi";
    private static final String CID_SLOW = "bafybeihkoviema7g3gxyt6la7vd5ho32ictqbilu3wnlo3rs7ewhnp7lly";
    private static final String CID_INDEXED = "bafybeibml5uieyxa5tufngvg7fgwbkwvlsuntwbxgtskoqynbt7wlchmfm";
    private static final String CID_ONDEMAND = "bafybeifx7yeb55armcsxwwitkymga5xf53dxiarykms3ygqic223w5sk3m";
    private static final String CID_DIFF = "bafybeiemxf5abjwjbikoz4mc3a3dla6ual3jsgpdr4cjr3oz3evfyavhwq";
    private static final String CID_PUB = "bafybeigvgzoolc3drupxhlevdp2ugqcrbcsqfmcek2zxiw5wctk3xjpjwy";
    private static final String PEER_ID = "12D3KooWOptimisticStagingTestPeer00000000000000000000001";

    public static void main(String[] args) throws Exception {
        runAll();
        System.out.println("ChickPkgOptimisticStagingTest PASSED");
    }

    static void runAll() throws Exception {
        testConcurrentOpsDuringSlowSync();
        testConcurrentOpsDuringSlowDownloads();
        testConcurrentSamePackageSyncConflict();
        testMidTransferIpfsRootChangeAborts();
        testOrphanStagingGcRespectsActiveLease();
        testCrashRecoveryWithStagingDirNameAndRejectsMalicious();
    }

    private static void testConcurrentOpsDuringSlowSync() throws Exception {
        Path root = Files.createTempDirectory("opt-stage-sync");
        try {
            Path dataDir = root.resolve("data");
            Path gameDir = root.resolve("game");
            Files.createDirectories(dataDir);
            Files.createDirectories(gameDir);

            String baseChart = "#TITLE Base Song\n#BPM 120\n#00111:01\n";
            String slowChart = "#TITLE Slow Song\n#BPM 140\n#00111:02\n";
            String baseManifest = legacyManifest("base-pack", "BasePack", "2026-04-01",
                    List.of(fileEntry("base.bms", baseChart, "CHART")),
                    List.of(chartEntry("base.bms", baseChart, null)));
            String slowManifest = legacyManifest("slow-pack", "SlowPack", "2026-04-01",
                    List.of(fileEntry("slow.bms", slowChart, "CHART")),
                    List.of(chartEntry("slow.bms", slowChart, null)));

            CountDownLatch inSlowCat = new CountDownLatch(1);
            CountDownLatch releaseSlowCat = new CountDownLatch(1);
            Set<String> pinned = ConcurrentHashMap.newKeySet();
            pinned.add(CID_BASE);

            HttpServer http = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
            ExecutorService httpPool = Executors.newFixedThreadPool(8);
            http.setExecutor(httpPool);
            http.createContext("/api/v0/", ex -> {
                String path = ex.getRequestURI().getPath();
                String arg = queryArg(ex.getRequestURI().getRawQuery());
                switch (path) {
                    case "/api/v0/id" -> sendText(ex, 200, JsonCodec.stringify(Map.of("ID", PEER_ID)));
                    case "/api/v0/version" -> sendText(ex, 200, "{\"Version\":\"0.43.0\"}");
                    case "/api/v0/ls" -> {
                        if (CID_BASE.equals(arg)) {
                            sendText(ex, 200, lsJson("chick-pkg.json", "base.bms"));
                        } else if (CID_SLOW.equals(arg)) {
                            sendText(ex, 200, lsJson("chick-pkg.json", "slow.bms"));
                        } else {
                            sendText(ex, 200, "{\"Objects\":[{\"Links\":[]}]}");
                        }
                    }
                    case "/api/v0/cat" -> {
                        if ((CID_BASE + "/chick-pkg.json").equals(arg)) {
                            sendText(ex, 200, baseManifest);
                        } else if ((CID_BASE + "/base.bms").equals(arg)) {
                            sendText(ex, 200, baseChart);
                        } else if ((CID_SLOW + "/chick-pkg.json").equals(arg)) {
                            sendText(ex, 200, slowManifest);
                        } else if ((CID_SLOW + "/slow.bms").equals(arg)) {
                            inSlowCat.countDown();
                            awaitLatch(releaseSlowCat, 10, "releaseSlowCat");
                            sendText(ex, 200, slowChart);
                        } else {
                            sendText(ex, 404, "not found");
                        }
                    }
                    case "/api/v0/pin/add" -> {
                        if (arg != null && !arg.isBlank()) pinned.add(arg);
                        sendText(ex, 200, JsonCodec.stringify(Map.of("Pins", List.of(arg))));
                    }
                    case "/api/v0/pin/rm" -> {
                        if (arg != null) pinned.remove(arg);
                        sendText(ex, 200, JsonCodec.stringify(Map.of("Pins", List.of(arg))));
                    }
                    case "/api/v0/pin/ls" -> {
                        var keys = new LinkedHashMap<String, Object>();
                        for (String c : pinned) keys.put(c, Map.of("Type", "recursive"));
                        sendText(ex, 200, JsonCodec.stringify(Map.of("Keys", keys)));
                    }
                    case "/api/v0/files/stat" -> sendText(ex, 500, "{\"Message\":\"file does not exist\"}");
                    case "/api/v0/files/mkdir", "/api/v0/files/cp", "/api/v0/files/rm" -> sendText(ex, 200, "");
                    case "/api/v0/add" -> {
                        ex.getRequestBody().readAllBytes();
                        sendText(ex, 200, "{\"Name\":\"\",\"Hash\":\"" + CID_PUB + "\",\"Size\":\"128\"}\n");
                    }
                    default -> sendText(ex, 404, "");
                }
            });
            http.start();
            ExecutorService pool = Executors.newSingleThreadExecutor();
            try {
                var cfg = new ChickPkgConfig();
                cfg.kuboEndpoint = "http://127.0.0.1:" + http.getAddress().getPort();
                cfg.seeding = ChickPkgConfig.Seeding.full_pack;
                cfg.subscriptions.add(new ChickPkgConfig.Subscription("base-pack", "BasePack", CID_BASE, true));
                cfg.save(dataDir);

                var svc = new PackageService(dataDir, gameDir);
                var init = svc.syncSubscriptions("base-pack", null, null);
                check(init.size() == 1 && init.get(0).warnings().isEmpty(),
                        "sync concurrency: initial base-pack sync succeeds");

                // Add slow-pack subscription and start slow sync in background
                ChickPkgConfig.update(dataDir, c -> c.subscriptions.add(
                        new ChickPkgConfig.Subscription("slow-pack", "SlowPack", CID_SLOW, true)));
                Future<List<PackageService.SyncSummary>> slowFuture = pool.submit(
                        () -> svc.syncSubscriptions("slow-pack", null, null));

                check(inSlowCat.await(10, TimeUnit.SECONDS), "sync concurrency: slow sync reached kubo.cat");

                // Verify no tx.journal during network staging, and unique leased .staging-SlowPack-<uuid> exists
                check(Files.notExists(dataDir.resolve("tx.journal")),
                        "sync concurrency: tx.journal not written during network staging");
                List<Path> stagingDirs = listStagingDirs(gameDir.resolve("ipfs"), "SlowPack");
                check(stagingDirs.size() == 1 && Files.isRegularFile(stagingDirs.get(0).resolve(".lease")),
                        "sync concurrency: leased .staging-SlowPack-<uuid> exists during cat");

                // 1. Concurrent config save (GUI/CLI) under L0 succeeds immediately
                ChickPkgConfig.update(dataDir, c -> c.includeBga = !c.includeBga);
                ChickPkgConfig.update(dataDir, c -> c.includeBga = !c.includeBga);

                // 2. Concurrent resolveReadOnly never returns stale_local
                var lookup = ChartDownloadService.readOnly(dataDir, gameDir);
                var resolved = lookup.resolveReadOnly(sha256(baseChart), null, false);
                check("local_hit".equals(resolved.status()),
                        "sync concurrency: resolveReadOnly returned local_hit (got " + resolved.status() + ")");

                // 3. Concurrent reconcile succeeds under L0
                var rep = svc.reconcile("base-pack", false, null);
                check(rep.packages().size() == 1, "sync concurrency: reconcile succeeded during slow sync");

                // 4. Concurrent unpin on another package succeeds under L0
                var unpin = svc.unpinSubscription("base-pack");
                check(unpin.pinsRemoved(),
                        "sync concurrency: unpinSubscription succeeded during slow sync");

                // 5. Concurrent PackagePublisher commit succeeds under L0
                ChickPkgKeyStore.generateKey(dataDir, "pub-key", KeyScope.publisher);
                Path pubDir = root.resolve("pub-src");
                Files.createDirectories(pubDir);
                Files.writeString(pubDir.resolve("chick-pkg.toml"),
                        "schema = 1\nid = \"pub-pack\"\nname = \"PubPack\"\nversion = \"2026-04-01\"\n");
                Files.writeString(pubDir.resolve("song.bms"), "#TITLE Pub\n#BPM 130\n#00111:03\n");
                var pubRes = PackagePublisher.publish(dataDir, gameDir, pubDir, "pub-key", false, null, null, null);
                check(CID_PUB.equals(pubRes.cid()),
                        "sync concurrency: PackagePublisher commit succeeded during slow sync");

                // Release slow sync and verify clean commit
                releaseSlowCat.countDown();
                var slowRes = slowFuture.get(10, TimeUnit.SECONDS);
                check(slowRes.size() == 1 && slowRes.get(0).downloadedFiles() == 1
                                && slowRes.get(0).warnings().isEmpty(),
                        "sync concurrency: slow sync committed cleanly after concurrent ops: " + slowRes);
                check(Files.isRegularFile(gameDir.resolve("ipfs/SlowPack/slow.bms")),
                        "sync concurrency: slow.bms installed");
                check(Files.notExists(dataDir.resolve("tx.journal")),
                        "sync concurrency: tx.journal absent after commit");
                check(listStagingDirs(gameDir.resolve("ipfs"), "SlowPack").isEmpty(),
                        "sync concurrency: .staging-SlowPack-* cleaned up after commit");
            } finally {
                releaseSlowCat.countDown();
                pool.shutdownNow();
                http.stop(0);
                httpPool.shutdownNow();
            }
        } finally {
            WalUpdater.deleteTree(root);
        }
    }

    private static void testConcurrentOpsDuringSlowDownloads() throws Exception {
        Path root = Files.createTempDirectory("opt-stage-dl");
        try {
            Path dataDir = root.resolve("data");
            Path gameDir = root.resolve("game");
            Files.createDirectories(dataDir);
            Files.createDirectories(gameDir);

            String baseChart = "#TITLE Base\n#BPM 120\n#00111:01\n";
            String idxChart = "#TITLE Indexed Song\n#BPM 150\n#00111:04\n";
            String odChart = "#TITLE OnDemand Song\n#BPM 160\n#00111:05\n";
            String diffChart = "#TITLE Diff Chart\n#BPM 120\n#00111:06\n";

            String baseManifest = legacyManifest("base-pack", "BasePack", "2026-04-01",
                    List.of(fileEntry("base.bms", baseChart, "CHART")),
                    List.of(chartEntry("base.bms", baseChart, null)));
            String idxToml = "schema = 1\nid = \"idx-pack\"\nname = \"IdxPack\"\nversion = \"2026-04-01\"\n";
            String idxJson = JsonCodec.stringify(Map.of(
                    "schemaVersion", 1,
                    "id", "idx-pack",
                    "name", "IdxPack",
                    "version", "2026-04-01",
                    "files", List.of(Map.of("path", "song1/idx.bms", "sha256", sha256(idxChart),
                            "fileSize", idxChart.getBytes(StandardCharsets.UTF_8).length, "preserve", false, "category", "CHART")),
                    "charts", List.of(Map.of("path", "song1/idx.bms", "sha256", sha256(idxChart),
                            "md5", md5(idxChart)))));
            String odManifest = legacyManifest("od-pack", "OdPack", "2026-04-01",
                    List.of(fileEntry("od.bms", odChart, "CHART")),
                    List.of(chartEntry("od.bms", odChart, null)));
            String diffManifest = legacyManifest("diff-pack", "DiffPack", "2026-04-01",
                    List.of(fileEntry("diff.bms", diffChart, "CHART")),
                    List.of(chartEntry("diff.bms", diffChart, md5(baseChart))));

            AtomicReference<CountDownLatch> inCat = new AtomicReference<>();
            AtomicReference<CountDownLatch> releaseCat = new AtomicReference<>();
            AtomicReference<String> pauseTarget = new AtomicReference<>("");

            HttpServer http = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
            ExecutorService httpPool = Executors.newFixedThreadPool(8);
            http.setExecutor(httpPool);
            http.createContext("/api/v0/", ex -> {
                String path = ex.getRequestURI().getPath();
                String arg = queryArg(ex.getRequestURI().getRawQuery());
                switch (path) {
                    case "/api/v0/id" -> sendText(ex, 200, JsonCodec.stringify(Map.of("ID", PEER_ID)));
                    case "/api/v0/version" -> sendText(ex, 200, "{\"Version\":\"0.43.0\"}");
                    case "/api/v0/ls" -> {
                        if (CID_BASE.equals(arg)) sendText(ex, 200, lsJson("chick-pkg.json", "base.bms"));
                        else if (CID_INDEXED.equals(arg)) sendText(ex, 200, lsJson("chick-pkg.toml", "chick-pkg-index.json"));
                        else if (CID_ONDEMAND.equals(arg)) sendText(ex, 200, lsJson("chick-pkg.json", "od.bms"));
                        else if (CID_DIFF.equals(arg)) sendText(ex, 200, lsJson("diff.bms"));
                        else sendText(ex, 200, "{\"Objects\":[{\"Links\":[]}]}");
                    }
                    case "/api/v0/cat" -> {
                        if (arg != null && arg.equals(pauseTarget.get())) {
                            CountDownLatch in = inCat.get();
                            CountDownLatch rel = releaseCat.get();
                            if (in != null) in.countDown();
                            if (rel != null) awaitLatch(rel, 10, "releaseDownloadCat");
                        }
                        if ((CID_BASE + "/chick-pkg.json").equals(arg)) sendText(ex, 200, baseManifest);
                        else if ((CID_BASE + "/base.bms").equals(arg)) sendText(ex, 200, baseChart);
                        else if ((CID_INDEXED + "/chick-pkg.toml").equals(arg)) sendText(ex, 200, idxToml);
                        else if ((CID_INDEXED + "/chick-pkg-index.json").equals(arg)) sendText(ex, 200, idxJson);
                        else if ((CID_INDEXED + "/song1/idx.bms").equals(arg)) sendText(ex, 200, idxChart);
                        else if ((CID_ONDEMAND + "/chick-pkg.json").equals(arg)) sendText(ex, 200, odManifest);
                        else if ((CID_ONDEMAND + "/od.bms").equals(arg)) sendText(ex, 200, odChart);
                        else if ((CID_DIFF + "/chick-pkg.json").equals(arg)) sendText(ex, 200, diffManifest);
                        else if ((CID_DIFF + "/diff.bms").equals(arg)) sendText(ex, 200, diffChart);
                        else sendText(ex, 404, "not found");
                    }
                    case "/api/v0/pin/ls" -> sendText(ex, 200, "{\"Keys\":{}}");
                    default -> sendText(ex, 404, "");
                }
            });
            http.start();
            ExecutorService pool = Executors.newSingleThreadExecutor();
            try {
                var cfg = new ChickPkgConfig();
                cfg.kuboEndpoint = "http://127.0.0.1:" + http.getAddress().getPort();
                cfg.seeding = ChickPkgConfig.Seeding.none;
                cfg.subscriptions.add(new ChickPkgConfig.Subscription("base-pack", "BasePack", CID_BASE, true));
                cfg.subscriptions.add(new ChickPkgConfig.Subscription("idx-pack", "IdxPack", CID_INDEXED, true,
                        ChickPkgConfig.SourceKind.snapshot, ChickPkgConfig.SubscriptionMode.index_only));
                cfg.save(dataDir);

                var svc = new PackageService(dataDir, gameDir);
                var synced = svc.syncSubscriptions(null, null, null);
                check(synced.size() == 2 && synced.stream().allMatch(s -> s.warnings().isEmpty()),
                        "dl concurrency: initial sync succeeded");
                var lookup = ChartDownloadService.readOnly(dataDir, gameDir);

                // 1) installSong (indexed lazy install)
                CountDownLatch in1 = new CountDownLatch(1), rel1 = new CountDownLatch(1);
                inCat.set(in1);
                releaseCat.set(rel1);
                pauseTarget.set(CID_INDEXED + "/song1/idx.bms");
                Future<PackageService.DownloadOutcome> f1 = pool.submit(
                        () -> svc.downloadByRequest(sha256(idxChart), null, null, null, List.of(), null, null));
                check(in1.await(10, TimeUnit.SECONDS), "installSong reached kubo.cat");
                check(Files.notExists(dataDir.resolve("tx.journal")), "installSong: no tx.journal during cat");
                ChickPkgConfig.update(dataDir, c -> c.kuboEndpoint = c.kuboEndpoint);
                check("local_hit".equals(lookup.resolveReadOnly(sha256(baseChart), null, false).status()),
                        "installSong: resolveReadOnly returns local_hit during cat");
                check(svc.reconcile("base-pack", false, null).packages().size() == 1,
                        "installSong: reconcile succeeded during cat");
                rel1.countDown();
                var out1 = f1.get(10, TimeUnit.SECONDS);
                check(!out1.matchedCharts().isEmpty() && Files.isRegularFile(gameDir.resolve("ipfs/IdxPack/song1/idx.bms")),
                        "installSong: committed cleanly");

                // 2) hints.ipfs (on-demand full install)
                CountDownLatch in2 = new CountDownLatch(1), rel2 = new CountDownLatch(1);
                inCat.set(in2);
                releaseCat.set(rel2);
                pauseTarget.set(CID_ONDEMAND + "/od.bms");
                Future<PackageService.DownloadOutcome> f2 = pool.submit(
                        () -> svc.downloadByRequest(sha256(odChart), null, CID_ONDEMAND, null, List.of(), null, null));
                check(in2.await(10, TimeUnit.SECONDS), "hints.ipfs reached kubo.cat");
                check(Files.notExists(dataDir.resolve("tx.journal")), "hints.ipfs: no tx.journal during cat");
                ChickPkgConfig.update(dataDir, c -> c.kuboEndpoint = c.kuboEndpoint);
                check("local_hit".equals(lookup.resolveReadOnly(sha256(baseChart), null, false).status()),
                        "hints.ipfs: resolveReadOnly returns local_hit during cat");
                check(svc.reconcile("base-pack", false, null).packages().size() == 1,
                        "hints.ipfs: reconcile succeeded during cat");
                rel2.countDown();
                var out2 = f2.get(10, TimeUnit.SECONDS);
                check(!out2.matchedCharts().isEmpty(), "hints.ipfs: committed cleanly");

                // 3) appendIpfs (diff append into base-pack)
                CountDownLatch in3 = new CountDownLatch(1), rel3 = new CountDownLatch(1);
                inCat.set(in3);
                releaseCat.set(rel3);
                pauseTarget.set(CID_DIFF + "/diff.bms");
                Future<PackageService.DownloadOutcome> f3 = pool.submit(
                        () -> svc.downloadByRequest(sha256(diffChart), null, null, CID_DIFF, List.of(md5(baseChart)), null, null));
                check(in3.await(10, TimeUnit.SECONDS), "appendIpfs reached kubo.cat");
                check(Files.notExists(dataDir.resolve("tx.journal")), "appendIpfs: no tx.journal during cat");
                ChickPkgConfig.update(dataDir, c -> c.kuboEndpoint = c.kuboEndpoint);
                check("local_hit".equals(lookup.resolveReadOnly(sha256(baseChart), null, false).status()),
                        "appendIpfs: resolveReadOnly returns local_hit during cat");
                check(svc.reconcile("base-pack", false, null).packages().size() == 1,
                        "appendIpfs: reconcile succeeded during cat");
                rel3.countDown();
                var out3 = f3.get(10, TimeUnit.SECONDS);
                check(!out3.matchedCharts().isEmpty() && Files.isRegularFile(gameDir.resolve("ipfs/BasePack/diff.bms")),
                        "appendIpfs: committed cleanly");
            } finally {
                if (releaseCat.get() != null) releaseCat.get().countDown();
                pool.shutdownNow();
                http.stop(0);
                httpPool.shutdownNow();
            }
        } finally {
            WalUpdater.deleteTree(root);
        }
    }

    private static void testConcurrentSamePackageSyncConflict() throws Exception {
        Path root = Files.createTempDirectory("opt-stage-race");
        try {
            Path dataDir = root.resolve("data");
            Path gameDir = root.resolve("game");
            Files.createDirectories(dataDir);
            Files.createDirectories(gameDir);

            String chart = "#TITLE Race Song\n#BPM 128\n#00111:07\n";
            String manifest = legacyManifest("race-pack", "RacePack", "2026-04-01",
                    List.of(fileEntry("race.bms", chart, "CHART")),
                    List.of(chartEntry("race.bms", chart, null)));

            CountDownLatch bothInCat = new CountDownLatch(2);
            CountDownLatch releaseFirst = new CountDownLatch(1);
            CountDownLatch releaseSecond = new CountDownLatch(1);
            AtomicInteger catCalls = new AtomicInteger(0);
            Set<String> pinned = ConcurrentHashMap.newKeySet();

            HttpServer http = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
            ExecutorService httpPool = Executors.newFixedThreadPool(4);
            http.setExecutor(httpPool);
            http.createContext("/api/v0/", ex -> {
                String path = ex.getRequestURI().getPath();
                String arg = queryArg(ex.getRequestURI().getRawQuery());
                switch (path) {
                    case "/api/v0/id" -> sendText(ex, 200, JsonCodec.stringify(Map.of("ID", PEER_ID)));
                    case "/api/v0/version" -> sendText(ex, 200, "{\"Version\":\"0.43.0\"}");
                    case "/api/v0/ls" -> sendText(ex, 200, lsJson("chick-pkg.json", "race.bms"));
                    case "/api/v0/cat" -> {
                        if ((CID_BASE + "/chick-pkg.json").equals(arg)) {
                            sendText(ex, 200, manifest);
                        } else if ((CID_BASE + "/race.bms").equals(arg)) {
                            int n = catCalls.incrementAndGet();
                            bothInCat.countDown();
                            awaitLatch(n == 1 ? releaseFirst : releaseSecond, 10, "releaseRace" + n);
                            sendText(ex, 200, chart);
                        } else {
                            sendText(ex, 404, "not found");
                        }
                    }
                    case "/api/v0/pin/add" -> {
                        if (arg != null && !arg.isBlank()) pinned.add(arg);
                        sendText(ex, 200, JsonCodec.stringify(Map.of("Pins", List.of(arg))));
                    }
                    case "/api/v0/pin/rm" -> {
                        if (arg != null) pinned.remove(arg);
                        sendText(ex, 200, JsonCodec.stringify(Map.of("Pins", List.of(arg))));
                    }
                    case "/api/v0/pin/ls" -> {
                        var keys = new LinkedHashMap<String, Object>();
                        for (String c : pinned) keys.put(c, Map.of("Type", "recursive"));
                        sendText(ex, 200, JsonCodec.stringify(Map.of("Keys", keys)));
                    }
                    case "/api/v0/files/stat" -> sendText(ex, 500, "{\"Message\":\"file does not exist\"}");
                    case "/api/v0/files/mkdir", "/api/v0/files/cp", "/api/v0/files/rm" -> sendText(ex, 200, "");
                    default -> sendText(ex, 404, "");
                }
            });
            http.start();
            ExecutorService pool = Executors.newFixedThreadPool(2);
            try {
                var cfg = new ChickPkgConfig();
                cfg.kuboEndpoint = "http://127.0.0.1:" + http.getAddress().getPort();
                cfg.seeding = ChickPkgConfig.Seeding.full_pack;
                cfg.subscriptions.add(new ChickPkgConfig.Subscription("race-pack", "RacePack", CID_BASE, true));
                cfg.save(dataDir);

                var svc1 = new PackageService(dataDir, gameDir);
                var svc2 = new PackageService(dataDir, gameDir);
                Future<List<PackageService.SyncSummary>> f1 = pool.submit(
                        () -> svc1.syncSubscriptions("race-pack", null, null));
                Future<List<PackageService.SyncSummary>> f2 = pool.submit(
                        () -> svc2.syncSubscriptions("race-pack", null, null));

                check(bothInCat.await(10, TimeUnit.SECONDS), "race: both syncs entered kubo.cat concurrently");
                List<Path> activeStaging = listStagingDirs(gameDir.resolve("ipfs"), "RacePack");
                check(activeStaging.size() == 2,
                        "race: two distinct .staging-RacePack-<uuid> directories existed simultaneously (found "
                                + activeStaging.size() + ")");

                // Release first so it commits cleanly, then release second
                releaseFirst.countDown();
                long deadline = System.currentTimeMillis() + 10_000L;
                while (System.currentTimeMillis() < deadline) {
                    if (Files.isRegularFile(dataDir.resolve("state.json"))
                            && Files.notExists(dataDir.resolve("tx.journal"))) {
                        try {
                            var st = ChickPkgConfig.State.load(dataDir);
                            if (st.packages.containsKey("race-pack")
                                    && CID_BASE.equals(st.packages.get("race-pack").lastCid)) {
                                break;
                            }
                        } catch (IOException ignored) {
                        }
                    }
                    Thread.sleep(20);
                }
                releaseSecond.countDown();

                List<PackageService.SyncSummary> r1 = null, r2 = null;
                Throwable e1 = null, e2 = null;
                try {
                    r1 = f1.get(10, TimeUnit.SECONDS);
                } catch (ExecutionException ee) {
                    e1 = ee.getCause();
                }
                try {
                    r2 = f2.get(10, TimeUnit.SECONDS);
                } catch (ExecutionException ee) {
                    e2 = ee.getCause();
                }
                boolean ok1 = r1 != null && r1.size() == 1 && r1.get(0).downloadedFiles() == 1 && r1.get(0).warnings().isEmpty();
                boolean ok2 = r2 != null && r2.size() == 1 && r2.get(0).downloadedFiles() == 1 && r2.get(0).warnings().isEmpty();
                boolean fail1 = e1 instanceof IOException && e1.getMessage().contains("changed during staging");
                boolean fail2 = e2 instanceof IOException && e2.getMessage().contains("changed during staging");
                check((ok1 && fail2) || (ok2 && fail1),
                        "race: exactly one sync succeeded and one failed optimistic validation (r1=" + r1 + ", e1=" + e1
                                + ", r2=" + r2 + ", e2=" + e2 + ")");

                // Verify winner's files, state.json, and Kubo pin remain intact and all .staging-* are cleaned up
                check(Files.readString(gameDir.resolve("ipfs/RacePack/race.bms")).equals(chart),
                        "race: winner's installed file intact");
                var finalState = ChickPkgConfig.State.load(dataDir);
                check(CID_BASE.equals(finalState.packages.get("race-pack").lastCid)
                                && CID_BASE.equals(finalState.packages.get("race-pack").pinnedCid),
                        "race: state.json intact");
                check(pinned.contains(CID_BASE), "race: Kubo pin intact");
                check(listStagingDirs(gameDir.resolve("ipfs"), "RacePack").isEmpty(),
                        "race: both staging directories cleaned up");
                check(Files.notExists(dataDir.resolve("tx.journal")), "race: tx.journal absent");
            } finally {
                releaseFirst.countDown();
                releaseSecond.countDown();
                pool.shutdownNow();
                http.stop(0);
                httpPool.shutdownNow();
            }
        } finally {
            WalUpdater.deleteTree(root);
        }
    }

    private static void testMidTransferIpfsRootChangeAborts() throws Exception {
        Path root = Files.createTempDirectory("opt-stage-root-change");
        try {
            Path dataDir = root.resolve("data");
            Path gameDir = root.resolve("game");
            Path oldIpfsRoot = root.resolve("ipfs-old");
            Path newIpfsRoot = root.resolve("ipfs-new");
            Files.createDirectories(dataDir);
            Files.createDirectories(gameDir);
            Files.createDirectories(oldIpfsRoot);
            Files.createDirectories(newIpfsRoot);

            String chart = "#TITLE RootChange\n#BPM 120\n#00111:08\n";
            String manifest = legacyManifest("rc-pack", "RcPack", "2026-04-01",
                    List.of(fileEntry("rc.bms", chart, "CHART")),
                    List.of(chartEntry("rc.bms", chart, null)));

            AtomicReference<CountDownLatch> inCat = new AtomicReference<>(new CountDownLatch(1));
            AtomicReference<CountDownLatch> releaseCat = new AtomicReference<>(new CountDownLatch(1));

            HttpServer http = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
            ExecutorService httpPool = Executors.newFixedThreadPool(4);
            http.setExecutor(httpPool);
            http.createContext("/api/v0/", ex -> {
                String path = ex.getRequestURI().getPath();
                String arg = queryArg(ex.getRequestURI().getRawQuery());
                switch (path) {
                    case "/api/v0/id" -> sendText(ex, 200, JsonCodec.stringify(Map.of("ID", PEER_ID)));
                    case "/api/v0/version" -> sendText(ex, 200, "{\"Version\":\"0.43.0\"}");
                    case "/api/v0/ls" -> sendText(ex, 200, lsJson("chick-pkg.json", "rc.bms"));
                    case "/api/v0/cat" -> {
                        if (arg != null && arg.endsWith("/chick-pkg.json")) {
                            sendText(ex, 200, manifest);
                        } else if (arg != null && arg.endsWith("/rc.bms")) {
                            inCat.get().countDown();
                            awaitLatch(releaseCat.get(), 10, "releaseRootChange");
                            sendText(ex, 200, chart);
                        } else {
                            sendText(ex, 404, "not found");
                        }
                    }
                    default -> sendText(ex, 404, "");
                }
            });
            http.start();
            ExecutorService pool = Executors.newSingleThreadExecutor();
            try {
                // Case 1: syncSubscriptions aborts fail-closed when ipfs_root changes mid-transfer
                var cfg = new ChickPkgConfig();
                cfg.kuboEndpoint = "http://127.0.0.1:" + http.getAddress().getPort();
                cfg.seeding = ChickPkgConfig.Seeding.none;
                cfg.ipfsRoot = oldIpfsRoot.toString();
                cfg.subscriptions.add(new ChickPkgConfig.Subscription("rc-pack", "RcPack", CID_BASE, true));
                cfg.save(dataDir);

                var svc = new PackageService(dataDir, gameDir);
                Future<List<PackageService.SyncSummary>> fSync = pool.submit(
                        () -> svc.syncSubscriptions("rc-pack", null, null));
                check(inCat.get().await(10, TimeUnit.SECONDS), "root change sync: reached kubo.cat");
                ChickPkgConfig.update(dataDir, c -> c.ipfsRoot = newIpfsRoot.toString());
                releaseCat.get().countDown();

                Throwable syncErr = null;
                try {
                    fSync.get(10, TimeUnit.SECONDS);
                } catch (ExecutionException ee) {
                    syncErr = ee.getCause();
                }
                check(syncErr instanceof IOException && syncErr.getMessage().contains("ipfs_root"),
                        "root change sync: aborted fail-closed (got " + syncErr + ")");
                check(listStagingDirs(oldIpfsRoot, "RcPack").isEmpty(),
                        "root change sync: staging dir deleted from old ipfsRoot");
                check(Files.notExists(oldIpfsRoot.resolve("RcPack")) && Files.notExists(newIpfsRoot.resolve("RcPack")),
                        "root change sync: package not installed in either root");

                // Case 2: downloadByRequest (hints.ipfs) aborts fail-closed when ipfs_root changes mid-transfer
                inCat.set(new CountDownLatch(1));
                releaseCat.set(new CountDownLatch(1));
                Path thirdIpfsRoot = root.resolve("ipfs-third");
                Files.createDirectories(thirdIpfsRoot);
                Future<Throwable> fDl = pool.submit(() -> {
                    try {
                        svc.downloadByRequest(sha256(chart), null, CID_ONDEMAND, null, List.of(), null, null);
                        return null;
                    } catch (Throwable t) {
                        return t;
                    }
                });
                check(inCat.get().await(10, TimeUnit.SECONDS), "root change download: reached kubo.cat");
                ChickPkgConfig.update(dataDir, c -> c.ipfsRoot = thirdIpfsRoot.toString());
                releaseCat.get().countDown();

                Throwable thrown = fDl.get(10, TimeUnit.SECONDS);
                check(thrown instanceof IOException && thrown.getMessage().contains("ipfs_root"),
                        "root change download: threw IOException on ipfs_root change (got " + thrown + ")");
                String odPkgId = "cid-" + CID_ONDEMAND.substring(0, 16);
                check(listStagingDirs(newIpfsRoot, odPkgId).isEmpty(),
                        "root change download: staging dir deleted");
                check(Files.notExists(newIpfsRoot.resolve(odPkgId)) && Files.notExists(thirdIpfsRoot.resolve(odPkgId)),
                        "root change download: package not installed in either root");
            } finally {
                releaseCat.get().countDown();
                pool.shutdownNow();
                http.stop(0);
                httpPool.shutdownNow();
            }
        } finally {
            WalUpdater.deleteTree(root);
        }
    }

    private static void testOrphanStagingGcRespectsActiveLease() throws Exception {
        Path root = Files.createTempDirectory("opt-stage-gc");
        try {
            Path dataDir = root.resolve("data");
            Path ipfsRoot = root.resolve("ipfs");
            Files.createDirectories(dataDir);
            Files.createDirectories(ipfsRoot);

            Path orphanDir = ipfsRoot.resolve(".staging-orphan-11111111-1111-1111-1111-111111111111");
            Files.createDirectories(orphanDir.resolve("payload"));
            Files.writeString(orphanDir.resolve("payload/junk.txt"), "orphan");

            Path activeDir = ipfsRoot.resolve(".staging-active-22222222-2222-2222-2222-222222222222");
            Files.createDirectories(activeDir.resolve("payload"));
            Files.writeString(activeDir.resolve("payload/live.txt"), "active");

            // Hold OS FileLock on activeDir/.lease
            try (AutoCloseable activeLease = AtomicFiles.acquireLock(activeDir.resolve(".lease"), 0L, 1L, null)) {
                WalUpdater.gcOrphanStagingDirs(dataDir, ipfsRoot);
                check(Files.notExists(orphanDir), "orphan GC: unleased orphan .staging-* directory removed");
                check(Files.isDirectory(activeDir) && Files.isRegularFile(activeDir.resolve("payload/live.txt")),
                        "orphan GC: actively .lease-locked .staging-* directory preserved");
            }

            // Once .lease is released, next GC removes the previously active directory
            WalUpdater.gcOrphanStagingDirs(dataDir, ipfsRoot);
            check(Files.notExists(activeDir), "orphan GC: released .staging-* directory removed on next GC");

            // Verify GC is skipped if tx.journal exists
            Path protectedOrphan = ipfsRoot.resolve(".staging-journaled-33333333-3333-3333-3333-333333333333");
            Files.createDirectories(protectedOrphan);
            Files.writeString(dataDir.resolve("tx.journal"), "{}");
            WalUpdater.gcOrphanStagingDirs(dataDir, ipfsRoot);
            check(Files.isDirectory(protectedOrphan), "orphan GC: skipped while tx.journal is present");
            Files.delete(dataDir.resolve("tx.journal"));
        } finally {
            WalUpdater.deleteTree(root);
        }
    }

    private static void testCrashRecoveryWithStagingDirNameAndRejectsMalicious() throws Exception {
        Path root = Files.createTempDirectory("opt-stage-recover");
        try {
            Path dataDir = root.resolve("data");
            Path ipfsRoot = root.resolve("ipfs");
            Files.createDirectories(dataDir);
            Files.createDirectories(ipfsRoot);

            Path pkgDir = ipfsRoot.resolve("CrashPack");
            Files.createDirectories(pkgDir);
            Files.writeString(pkgDir.resolve("song.bms"), "#TITLE Original\n");
            var state = new ChickPkgConfig.State();
            var rec = new ChickPkgConfig.State.PackageRecord();
            rec.id = "crash-pack";
            rec.name = "CrashPack";
            rec.lastCid = CID_BASE;
            state.packages.put("crash-pack", rec);
            state.save(dataDir);

            String stagingName = ".staging-CrashPack-deadbeef-1234-5678-9abc-def012345678";
            Path stagingDir = ipfsRoot.resolve(stagingName);
            Files.createDirectories(stagingDir.resolve("rollback"));
            Files.writeString(stagingDir.resolve("rollback/song.bms"), "#TITLE Original\n");
            Files.writeString(pkgDir.resolve("song.bms"), "#TITLE PartialNew\n");
            Files.writeString(pkgDir.resolve("extra.bms"), "#TITLE Uncommitted\n");

            var tx = new LinkedHashMap<String, Object>();
            tx.put("schemaVersion", 3);
            tx.put("txId", "tx-crash-1");
            tx.put("packageId", "crash-pack");
            tx.put("packageName", "CrashPack");
            tx.put("stagingDirName", stagingName);
            tx.put("ipfsRoot", ipfsRoot.toAbsolutePath().normalize().toString());
            tx.put("targetCid", CID_SLOW);
            tx.put("stage", "MOVED_NEW");
            tx.put("createdTargets", List.of("extra.bms"));
            tx.put("backups", List.of("song.bms"));
            tx.put("previousRecord", rec.toMap());
            Files.writeString(dataDir.resolve("tx.journal"), JsonCodec.stringify(tx));

            var updater = new WalUpdater(dataDir, ipfsRoot, null);
            updater.recoverIfNeeded();

            check(Files.notExists(dataDir.resolve("tx.journal")), "crash recovery: tx.journal removed");
            check(Files.notExists(stagingDir), "crash recovery: exact stagingDirName removed");
            check("#TITLE Original\n".equals(Files.readString(pkgDir.resolve("song.bms"))),
                    "crash recovery: original file restored from rollback/");
            check(Files.notExists(pkgDir.resolve("extra.bms")),
                    "crash recovery: newly moved uncommitted file removed");

            for (String bad : List.of("../evil", "not-staging", ".staging-", ".staging-a/b", "CrashPack")) {
                var badTx = new LinkedHashMap<>(tx);
                badTx.put("stagingDirName", bad);
                Files.writeString(dataDir.resolve("tx.journal"), JsonCodec.stringify(badTx));
                expectIOException("Corrupt tx.journal", updater::recoverIfNeeded);
            }
            Files.deleteIfExists(dataDir.resolve("tx.journal"));
        } finally {
            WalUpdater.deleteTree(root);
        }
    }

    private static List<Path> listStagingDirs(Path ipfsRoot, String pkgName) throws IOException {
        if (!Files.isDirectory(ipfsRoot)) return List.of();
        List<Path> out = new ArrayList<>();
        try (var ds = Files.newDirectoryStream(ipfsRoot, ".staging-" + pkgName + "-*")) {
            for (Path p : ds) {
                if (Files.isDirectory(p, LinkOption.NOFOLLOW_LINKS)) out.add(p);
            }
        }
        return out;
    }

    private static void awaitLatch(CountDownLatch latch, long seconds, String label) {
        try {
            if (!latch.await(seconds, TimeUnit.SECONDS)) {
                throw new RuntimeException("Timed out waiting for " + label);
            }
        } catch (InterruptedException ie) {
            Thread.currentThread().interrupt();
            throw new RuntimeException("Interrupted waiting for " + label, ie);
        }
    }

    private static String queryArg(String rawQuery) {
        if (rawQuery == null || rawQuery.isBlank()) return null;
        for (String pair : rawQuery.split("&")) {
            int eq = pair.indexOf('=');
            if (eq > 0 && "arg".equals(pair.substring(0, eq))) {
                return URLDecoder.decode(pair.substring(eq + 1), StandardCharsets.UTF_8);
            }
        }
        return null;
    }

    private static void sendText(HttpExchange ex, int status, String body) throws IOException {
        byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
        ex.getResponseHeaders().set("Content-Type", "application/json; charset=utf-8");
        ex.sendResponseHeaders(status, bytes.length);
        try (OutputStream out = ex.getResponseBody()) {
            out.write(bytes);
        }
    }

    private static String sha256(String s) throws Exception {
        return hex(MessageDigest.getInstance("SHA-256").digest(s.getBytes(StandardCharsets.UTF_8)));
    }

    private static String md5(String s) throws Exception {
        return hex(MessageDigest.getInstance("MD5").digest(s.getBytes(StandardCharsets.UTF_8)));
    }

    private static String hex(byte[] b) {
        StringBuilder sb = new StringBuilder(b.length * 2);
        for (byte x : b) sb.append(String.format("%02x", x & 0xff));
        return sb.toString();
    }

    private static String lsJson(String... names) {
        var links = new ArrayList<Map<String, Object>>();
        for (String name : names) {
            links.add(Map.of("Name", name, "Hash", CID_BASE, "Type", 2));
        }
        return JsonCodec.stringify(Map.of("Objects", List.of(Map.of("Links", links))));
    }

    private static Map<String, Object> fileEntry(String path, String content, String category) throws Exception {
        return Map.of("path", path, "sha256", sha256(content),
                "fileSize", content.getBytes(StandardCharsets.UTF_8).length, "category", category);
    }

    private static Map<String, Object> chartEntry(String path, String content, String orgMd5) throws Exception {
        var m = new LinkedHashMap<String, Object>();
        m.put("path", path);
        m.put("md5", md5(content));
        m.put("sha256", sha256(content));
        if (orgMd5 != null) m.put("org_md5", orgMd5);
        return m;
    }

    private static String legacyManifest(String id, String name, String version,
            List<Map<String, Object>> files, List<Map<String, Object>> charts) {
        return JsonCodec.stringify(Map.of(
                "schemaVersion", 1,
                "id", id,
                "name", name,
                "version", version,
                "files", files,
                "charts", charts));
    }
}
