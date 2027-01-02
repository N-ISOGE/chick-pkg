package chickpkg.pkg;

import chickpkg.ipfs.KuboClient;
import chickpkg.ipfs.PathSafety;
import chickpkg.util.DebugLog;

import java.io.IOException;
import java.util.*;

/**
 * Kubo pin ownership and CID-guarded MFS link/removal coordinator shared by subscriptions,
 * on-demand downloads, and package publishing. Keeps remote Kubo side-effects cleanly separated
 * from {@link WalUpdater}'s local filesystem WAL.
 */
final class PinOwnership {
    private PinOwnership() {}

    static boolean safeMfsLink(KuboClient kubo, String targetPath, String expectedPrevCid, String newCid)
            throws IOException {
        var current = kubo.filesStat(targetPath);
        String actual = current.orElse("");
        if (current.isPresent() && !actual.equals(newCid) && !actual.equals(expectedPrevCid)) {
            DebugLog.log("mfs.link", "path=" + targetPath + " expectedCid=" + expectedPrevCid
                    + " targetCid=" + newCid + " actualCid=" + actual + " outcome=drift_blocked");
            return false;
        }
        try {
            kubo.mfsLinkPathChecked(targetPath, newCid, current);
            DebugLog.log("mfs.link", "path=" + targetPath + " expectedCid=" + expectedPrevCid
                    + " targetCid=" + newCid + " actualCid=" + actual + " outcome=linked");
            return true;
        } catch (IOException e) {
            DebugLog.log("mfs.link", "path=" + targetPath + " expectedCid=" + expectedPrevCid
                    + " targetCid=" + newCid + " actualCid=" + actual + " outcome=err err="
                    + e.getClass().getSimpleName() + ":" + e.getMessage());
            throw e;
        }
    }

    static boolean safeMfsRemove(KuboClient kubo, String mfsPath, String expectedCid) throws IOException {
        var current = kubo.filesStat(mfsPath);
        String actual = current.orElse("");
        if (current.isEmpty()) {
            DebugLog.log("mfs.rm", "path=" + mfsPath + " expectedCid=" + expectedCid
                    + " actualCid= outcome=removed");
            return true;
        }
        if (!actual.equals(expectedCid)) {
            DebugLog.log("mfs.rm", "path=" + mfsPath + " expectedCid=" + expectedCid
                    + " actualCid=" + actual + " outcome=drift_blocked");
            return false;
        }
        try {
            boolean removed = kubo.filesRmIfMatches(mfsPath, expectedCid);
            DebugLog.log("mfs.rm", "path=" + mfsPath + " expectedCid=" + expectedCid
                    + " actualCid=" + actual + " outcome=" + (removed ? "removed" : "drift_blocked"));
            return removed;
        } catch (IOException e) {
            DebugLog.log("mfs.rm", "path=" + mfsPath + " expectedCid=" + expectedCid
                    + " actualCid=" + actual + " outcome=err err="
                    + e.getClass().getSimpleName() + ":" + e.getMessage());
            throw e;
        }
    }

    static ChickPkgConfig.State.PeerPinRecord packagePins(ChickPkgConfig.State state, String peerId,
            ChickPkgConfig.State.PackageRecord record) {
        var peer = state.peerState(peerId);
        if (peer != null)
            return peer.packages.computeIfAbsent(record.id, id -> new ChickPkgConfig.State.PeerPinRecord());
        var pins = new ChickPkgConfig.State.PeerPinRecord();
        if (state.kuboPeers.isEmpty() && !state.legacyUnattributed.containsKey(record.id)) {
            pins.pinnedCid = Objects.toString(record.pinnedCid, "");
            pins.directPins.addAll(record.directPins);
        }
        return pins;
    }

    private static void addInstalledPin(KuboClient kubo, String path, boolean recursive,
            Map<String, String> resolved, KuboClient.CancellationToken cancel) throws IOException {
        if (cancel != null) cancel.throwIfCancelled();
        try {
            var added = kubo.pinAddResolved(path, recursive, cancel);
            if (added.size() == 1) resolved.put(path, added.get(0));
        } catch (IOException e) {
            if (!Objects.toString(e.getMessage(), "").toLowerCase(Locale.ROOT).contains("is pinned recursively"))
                throw e;
            DebugLog.log("pin.add", "path=" + path + " warning=already_pinned_recursively");
        }
        if (KuboClient.isValidCid(path)) resolved.put(path, path);
        else if (!KuboClient.isValidCid(resolved.get(path))) {
            resolved.remove(path);
            String cid = resolvePin(kubo, path, resolved);
            if (cid != null) resolved.put(path, cid);
        }
    }

    private static String resolvePin(KuboClient kubo, String path, Map<String, String> resolved) {
        if (KuboClient.isValidCid(path)) return path;
        String cid = resolved.get(path);
        if (KuboClient.isValidCid(cid)) return cid;
        try {
            return kubo.resolvedPinCid(path).orElse(null);
        } catch (IOException e) {
            DebugLog.log("pin.resolve", "path=" + path + " error=" + e.getMessage());
            return null;
        }
    }

    // Every directory in the desired set is the immediate parent of at least one entry.
    static Set<String> directoryPins(Collection<String> paths) {
        Set<String> parents = new HashSet<>();
        for (String path : paths) {
            int slash = path.lastIndexOf('/');
            if (slash > 0) parents.add(path.substring(0, slash));
            else parents.add(path);
        }
        return parents;
    }

    private static int depth(String path) {
        return (int) path.chars().filter(c -> c == '/').count();
    }

    static boolean safeOwnerId(ChickPkgConfig.State.PackageRecord record) {
        try {
            if ("ON_DEMAND".equals(record.origin)) return PathSafety.validatePackageName(record.id).equals(record.id);
            return ChickPkgConfig.isSafeSubscriptionId(record.id);
        } catch (IOException invalid) {
            return false;
        }
    }

    /**
     * A lazy install adds only its own song files. It never replaces the root, other generations or MFS.
     * Without a peer ID the pins could not be attributed, so none are added and the verified install stands.
     */
    static void addPartialPins(KuboClient kubo, ChickPkgConfig.State state, ChickPkgConfig.State.PackageRecord record,
            Set<String> paths, KuboClient.CancellationToken cancel, List<LocalizedMessage> warnings) throws IOException {
        if (cancel != null) cancel.throwIfCancelled();
        if (!safeOwnerId(record)) {
            warnings.add(LocalizedMessage.of("msg.pin.seedingSkippedLegacyOwner", "Seeding skipped: invalid legacy owner ID"));
            return;
        }
        String peerId;
        try {
            peerId = kubo.tryPeerId().orElse("");
        } catch (KuboClient.CancelledException e) {
            throw e;
        } catch (IOException e) {
            peerId = "";
        }
        if (peerId.isBlank()) {
            warnings.add(LocalizedMessage.of("msg.pin.partialPeerUnavailable",
                    "Kubo peer unavailable; partial install kept without seeding pins"));
            DebugLog.log("pin.partial", "pkg=" + record.id + " warning=peer_unavailable pinsSkipped=" + paths.size());
            return;
        }
        var pins = packagePins(state, peerId, record);
        var direct = new LinkedHashSet<>(pins.directPins);
        direct.addAll(paths);
        var directories = directoryPins(direct);
        for (String path : paths) {
            addInstalledPin(kubo, path, !directories.contains(path), pins.resolvedPins, cancel);
            if (!pins.resolvedPins.containsKey(path)) warnings.add(unresolved(path));
        }
        pins.directPins = new ArrayList<>(direct);
        record.directPins = new ArrayList<>(direct);
        record.pinnedCid = pins.pinnedCid;
        if (state.lastActivePeerId.isBlank()) state.lastActivePeerId = peerId;
    }

    static boolean resolveLegacyPins(KuboClient kubo, ChickPkgConfig.State state, KuboClient.CancellationToken cancel)
            throws IOException {
        boolean allResolved = true;
        for (var legacy : state.legacyUnattributed.values()) {
            for (String entry : legacy.directPins) {
                if (cancel != null) cancel.throwIfCancelled();
                if (entry == null || entry.isBlank() || KuboClient.isValidCid(entry) || entry.indexOf('/') < 0) continue;
                String cached = legacy.resolvedPins.get(entry);
                if (KuboClient.isValidCid(cached)) continue;
                String resolved = resolvePin(kubo, entry, legacy.resolvedPins);
                if (KuboClient.isValidCid(resolved)) {
                    legacy.resolvedPins.put(entry, resolved);
                } else {
                    allResolved = false;
                }
            }
        }
        return allResolved;
    }

    static Set<String> protectedPins(ChickPkgConfig.State state, String peerId, ChickPkgConfig.State.OwnerKey exclude) {
        var protectedPins = new HashSet<String>();
        var peer = state.kuboPeers.get(peerId);
        if (peer != null) {
            collectPins(protectedPins, peer.packages, exclude != null && !exclude.isPublished() ? exclude.id() : null);
            collectPins(protectedPins, peer.published, exclude != null && exclude.isPublished() ? exclude.id() : null);
        }
        for (var legacy : state.legacyUnattributed.values()) {
            protectedPins.add(legacy.pinnedCid);
            protectedPins.addAll(legacy.directPins);
            protectedPins.addAll(legacy.resolvedPins.values());
        }
        return protectedPins;
    }

    private static void collectPins(Set<String> result, Map<String, ChickPkgConfig.State.PeerPinRecord> owners,
            String excludeId) {
        for (var entry : owners.entrySet()) {
            if (entry.getKey().equals(excludeId)) continue;
            var pins = entry.getValue();
            result.add(pins.pinnedCid);
            result.addAll(pins.directPins);
            result.addAll(pins.resolvedPins.values());
        }
    }

    static void replacePins(KuboClient kubo, ChickPkgConfig.State state, String peerId,
            ChickPkgConfig.State.OwnerKey owner, ChickPkgConfig.State.PeerPinRecord pins,
            String root, Set<String> direct, KuboClient.CancellationToken cancel, List<LocalizedMessage> warnings)
            throws IOException {
        if (peerId == null || peerId.isBlank()) throw new IOException("Unverified peer; ownership retained");
        if (!root.isBlank() && !KuboClient.isValidCid(root)) throw new IOException("Invalid root CID");
        Set<String> directories = directoryPins(direct);
        String old = pins.pinnedCid;
        Set<String> obsolete = new LinkedHashSet<>(pins.directPins);
        if (!old.isBlank()) obsolete.add(old);
        Map<String, String> prevResolved = new LinkedHashMap<>(pins.resolvedPins);
        Map<String, String> nextResolved = new LinkedHashMap<>();
        // Keep recursive coverage until every child has its own pin. A direct root pin
        // cannot replace a recursive pin on the same CID until the latter is removed.
        for (String path : direct) {
            if (path.equals(root)) continue;
            if (prevResolved.containsKey(path)) nextResolved.put(path, prevResolved.get(path));
            addInstalledPin(kubo, path, !directories.contains(path), nextResolved, cancel);
            if (!nextResolved.containsKey(path)) warnings.add(unresolved(path));
        }
        boolean downgrade = !root.isBlank() && !direct.isEmpty() && root.equals(old) && !pins.directPins.contains(old);
        obsolete.remove(root);
        obsolete.removeAll(direct);
        boolean legacyResolved = true;
        Set<String> protectedPins = Set.of();
        if (downgrade || !obsolete.isEmpty()) {
            legacyResolved = resolveLegacyPins(kubo, state, cancel);
            protectedPins = protectedPins(state, peerId, owner);
        }
        boolean sharedRoot = downgrade && (!legacyResolved || protectedPins.contains(root));
        if (downgrade && !sharedRoot) {
            if (cancel != null) cancel.throwIfCancelled();
            KuboClient.PinKind actualOld = kubo.pinType(old);
            if (actualOld == KuboClient.PinKind.RECURSIVE || actualOld == KuboClient.PinKind.UNKNOWN)
                kubo.pinRemove(old, true);
        }
        if (!root.isBlank() && !sharedRoot) {
            if (direct.isEmpty()) {
                kubo.pinAdd(root, true, cancel);
            } else {
                addInstalledPin(kubo, root, false, nextResolved, cancel);
            }
        }
        if (!root.isBlank()) nextResolved.put(root, root);
        Set<String> activeResolvedCids = new HashSet<>(nextResolved.values());
        Map<String, KuboClient.PinKind> probed = new HashMap<>();
        List<String> ordered = new ArrayList<>(obsolete);
        ordered.sort(Comparator.comparingInt(PinOwnership::depth).reversed());
        Set<String> retained = new LinkedHashSet<>(direct);
        if (!legacyResolved) {
            // A root absent from directPins still has recursive coverage. Retry its downgrade later.
            if (downgrade) retained.remove(root);
            for (String path : ordered) {
                retained.add(path);
                if (prevResolved.containsKey(path)) nextResolved.put(path, prevResolved.get(path));
            }
            warnings.add(LocalizedMessage.of("msg.pin.unpinWithheldLegacyUnresolved",
                    "Unpin withheld: unresolved legacy v1 pin path"));
        } else {
            for (String path : ordered) {
                if (cancel != null) cancel.throwIfCancelled();
                String cid = resolvePin(kubo, path, prevResolved);
                if (cid == null) {
                    retained.add(path);
                    warnings.add(LocalizedMessage.of("msg.pin.unpinWithheldUnresolved",
                            "Unpin withheld: unresolved CID for " + path, path));
                    continue;
                }
                if (activeResolvedCids.contains(cid) || protectedPins.contains(path) || protectedPins.contains(cid)) continue;
                KuboClient.PinKind actual = probed.get(cid);
                if (actual == null) {
                    actual = kubo.pinType(cid);
                    probed.put(cid, actual);
                    if (actual == KuboClient.PinKind.RECURSIVE) kubo.pinRemove(cid, true);
                    else if (actual == KuboClient.PinKind.DIRECT) kubo.pinRemove(cid, false);
                }
                if (actual == KuboClient.PinKind.UNKNOWN) {
                    retained.add(path);
                    nextResolved.put(path, cid);
                    warnings.add(LocalizedMessage.of("msg.pin.unpinWithheldUnknownType",
                            "Unpin withheld: unknown pin type for " + path, path));
                }
            }
        }
        pins.pinnedCid = root;
        pins.directPins = new ArrayList<>(retained);
        pins.resolvedPins = nextResolved;
    }

    static boolean removeLink(KuboClient kubo, ChickPkgConfig.State state, String peerId,
            ChickPkgConfig.State.OwnerKey owner, ChickPkgConfig.State.PeerPinRecord pins) throws IOException {
        if (pins.mfsPath.isBlank()) return true;
        if (peerId == null || peerId.isBlank()) return false;
        if (state.hasMfsAncestorOrDescendant(peerId, owner, pins.mfsPath)) {
            DebugLog.log("mfs.rm", "path=" + pins.mfsPath + " outcome=overlap_blocked");
            return false;
        }
        if (!state.isMfsPathUsedByOther(peerId, owner, pins.mfsPath)
                && !safeMfsRemove(kubo, pins.mfsPath, pins.mfsCid)) return false;
        pins.mfsPath = "";
        pins.mfsCid = "";
        return true;
    }

    static void reconcilePins(KuboClient kubo, ChickPkgConfig.State state,
            ChickPkgConfig.State.PackageRecord record, String root, Set<String> direct,
            KuboClient.CancellationToken cancel, List<LocalizedMessage> warnings) throws IOException {
        if (!safeOwnerId(record)) {
            warnings.add(LocalizedMessage.of("msg.pin.mfsSkippedLegacyOwner",
                    "MFS skipped: invalid legacy owner ID; pins unchanged"));
            return;
        }
        String peerId = kubo.tryPeerId().orElse("");
        if (peerId.isBlank()) {
            warnings.add(LocalizedMessage.of("msg.pin.peerUnverified", "Peer unverified; MFS and pin removal skipped"));
            // Older endpoints without /id support additive seeding only on an unscoped installation.
            if (!state.kuboPeers.isEmpty() || !state.lastActivePeerId.isBlank() || root.isBlank()) return;
            var added = new HashMap<String, String>();
            var directories = directoryPins(direct);
            for (String path : direct) addInstalledPin(kubo, path, !directories.contains(path), added, cancel);
            if (direct.isEmpty()) addInstalledPin(kubo, root, true, added, cancel);
            var legacy = state.legacyUnattributed.computeIfAbsent(record.id,
                    id -> new ChickPkgConfig.State.LegacyPinRecord());
            if (direct.isEmpty() && legacy.pinnedCid.isBlank()) {
                legacy.pinnedCid = root;
            }
            var protectedPins = new LinkedHashSet<>(legacy.directPins);
            protectedPins.addAll(direct);
            protectedPins.addAll(added.values());
            legacy.directPins = new ArrayList<>(protectedPins);
            for (var entry : added.entrySet()) {
                if (KuboClient.isValidCid(entry.getValue())) {
                    legacy.resolvedPins.put(entry.getKey(), entry.getValue());
                }
            }
            record.pinnedCid = root;
            record.directPins = new ArrayList<>(direct);
            return;
        }
        var owner = new ChickPkgConfig.State.OwnerKey(
                "ON_DEMAND".equals(record.origin)
                        ? ChickPkgConfig.State.OwnerKind.ON_DEMAND
                        : ChickPkgConfig.State.OwnerKind.SUBSCRIPTION,
                record.id);
        var pins = packagePins(state, peerId, record);
        replacePins(kubo, state, peerId, owner, pins, root, direct, cancel, warnings);
        record.pinnedCid = root;
        record.directPins = new ArrayList<>(pins.directPins);
        if (state.lastActivePeerId.isBlank()) state.lastActivePeerId = peerId;
        try {
            if (!root.isBlank() && direct.isEmpty()) {
                String path = ("ON_DEMAND".equals(record.origin) ? "/chick-pkg/ondemand/" : "/chick-pkg/sub/") + record.id;
                String previous = path.equals(pins.mfsPath) ? pins.mfsCid : "";
                if (state.isMfsPathUsedByOther(peerId, owner, path)) {
                    warnings.add(LocalizedMessage.of("msg.pin.mfsRefusedReplace", "DRIFT_MFS: refused to replace " + path, path));
                } else if (safeMfsLink(kubo, path, previous, root)) {
                    pins.mfsPath = path;
                    pins.mfsCid = root;
                } else {
                    if (pins.mfsPath.isBlank()) pins.mfsPath = path;
                    warnings.add(LocalizedMessage.of("msg.pin.mfsRefusedReplace", "DRIFT_MFS: refused to replace " + path, path));
                }
            } else if (!removeLink(kubo, state, peerId, owner, pins)) {
                warnings.add(LocalizedMessage.of("msg.pin.mfsRefusedRemove",
                        "DRIFT_MFS: overlap or foreign entry, refused to remove " + pins.mfsPath, pins.mfsPath));
            }
        } catch (IOException e) {
            warnings.add(LocalizedMessage.of("msg.pin.mfsSkipped", "MFS skipped: " + e.getMessage(), e.getMessage()));
        }
    }

    static int repinRecord(KuboClient kubo, ChickPkgConfig.State state, String peerId,
            ChickPkgConfig.State.PackageRecord record, ChickPkgConfig.Seeding seeding,
            KuboClient.CancellationToken cancel, List<LocalizedMessage> warnings) throws IOException {
        if (peerId == null || peerId.isBlank()) throw new IOException("Kubo PeerID unavailable");
        if (!safeOwnerId(record)) {
            warnings.add(LocalizedMessage.of("msg.pin.seedingSkippedLegacyOwner",
                    "Seeding skipped: invalid legacy owner ID"));
            return 0;
        }
        var pins = packagePins(state, peerId, record);
        int added = 0;
        if (!pins.directPins.isEmpty()) {
            Set<String> directories = directoryPins(pins.directPins);
            for (String path : pins.directPins) {
                if (path.equals(pins.pinnedCid)) continue;
                addInstalledPin(kubo, path, !directories.contains(path), pins.resolvedPins, cancel);
                if (!pins.resolvedPins.containsKey(path)) warnings.add(unresolved(path));
                added++;
            }
            if (!pins.pinnedCid.isBlank()) {
                addInstalledPin(kubo, pins.pinnedCid, false, pins.resolvedPins, cancel);
                pins.resolvedPins.put(pins.pinnedCid, pins.pinnedCid);
                added++;
            }
        } else if (!pins.pinnedCid.isBlank()) {
            kubo.pinAdd(pins.pinnedCid, true, cancel);
            pins.resolvedPins.put(pins.pinnedCid, pins.pinnedCid);
            added++;
        } else if (seeding == ChickPkgConfig.Seeding.full_pack
                && !"PARTIAL".equals(record.installedScope) && !record.lastCid.isBlank()) {
            kubo.pinAdd(record.lastCid, true, cancel);
            pins.pinnedCid = record.lastCid;
            pins.resolvedPins.put(record.lastCid, record.lastCid);
            record.pinnedCid = record.lastCid;
            added++;
        } else if (seeding == ChickPkgConfig.Seeding.installed_only && !record.lastCid.isBlank()) {
            Set<String> desired = new LinkedHashSet<>();
            boolean partial = "PARTIAL".equals(record.installedScope);
            if (!partial) desired.add(record.lastCid);
            for (var entry : record.files.entrySet()) {
                if (entry.getValue().state() != ChickPkgConfig.FileState.MANAGED) continue;
                String path = entry.getKey();
                int slash = path.indexOf('/');
                while (slash > 0) {
                    desired.add(record.lastCid + "/" + path.substring(0, slash));
                    slash = path.indexOf('/', slash + 1);
                }
                desired.add(record.lastCid + "/" + path);
            }
            Set<String> directories = directoryPins(desired);
            for (String path : desired) {
                if (path.equals(record.lastCid)) continue;
                addInstalledPin(kubo, path, !directories.contains(path), pins.resolvedPins, cancel);
                if (!pins.resolvedPins.containsKey(path)) warnings.add(unresolved(path));
                added++;
            }
            if (!partial) {
                addInstalledPin(kubo, record.lastCid, false, pins.resolvedPins, cancel);
                pins.pinnedCid = record.lastCid;
                pins.resolvedPins.put(record.lastCid, record.lastCid);
                record.pinnedCid = record.lastCid;
                added++;
            }
            pins.directPins = new ArrayList<>(desired);
            record.directPins = new ArrayList<>(desired);
        }
        if (added > 0 && state.lastActivePeerId.isBlank()) state.lastActivePeerId = peerId;
        return added;
    }

    private static LocalizedMessage unresolved(String path) {
        return LocalizedMessage.of("msg.pin.unresolvedCid", "Unresolved pin CID: " + path, path);
    }
}
