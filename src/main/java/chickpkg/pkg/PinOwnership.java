package chickpkg.pkg;

import chickpkg.ipfs.KuboClient;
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

    static void mergeLegacyPins(ChickPkgConfig.State.PeerPinRecord target,
            ChickPkgConfig.State.LegacyPinRecord legacy) {
        if (target == null || legacy == null) return;
        if (!legacy.pinnedCid.isBlank()) {
            if (target.pinnedCid.isBlank()) {
                target.pinnedCid = legacy.pinnedCid;
            } else if (!target.pinnedCid.equals(legacy.pinnedCid) && !target.directPins.contains(legacy.pinnedCid)) {
                target.directPins.add(legacy.pinnedCid);
            }
        }
        for (String pin : legacy.directPins) {
            if (pin != null && !pin.isBlank() && !target.directPins.contains(pin)) {
                target.directPins.add(pin);
            }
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
            if (!added.isEmpty()) resolved.put(path, added.get(0));
        } catch (IOException e) {
            if (!Objects.toString(e.getMessage(), "").toLowerCase(Locale.ROOT).contains("is pinned recursively"))
                throw e;
            DebugLog.log("pin.add", "path=" + path + " warning=already_pinned_recursively");
        }
        if (KuboClient.isValidCid(path)) resolved.putIfAbsent(path, path);
    }

    /**
     * A lazy install adds only its own song files. It never replaces the root, other generations or MFS.
     * Without a peer ID the pins could not be attributed, so none are added and the verified install stands.
     */
    static void addPartialPins(KuboClient kubo, ChickPkgConfig.State state, ChickPkgConfig.State.PackageRecord record,
            Set<String> paths, KuboClient.CancellationToken cancel, List<String> warnings) throws IOException {
        if (cancel != null) cancel.throwIfCancelled();
        String peerId;
        try {
            peerId = kubo.tryPeerId().orElse("");
        } catch (KuboClient.CancelledException e) {
            throw e;
        } catch (IOException e) {
            peerId = "";
        }
        if (peerId.isBlank()) {
            String warning = "Kubo peer unavailable; partial install kept without seeding pins";
            warnings.add(warning);
            DebugLog.log("pin.partial", "pkg=" + record.id + " warning=peer_unavailable pinsSkipped=" + paths.size());
            return;
        }
        var pins = packagePins(state, peerId, record);
        var direct = new LinkedHashSet<>(pins.directPins);
        for (String path : paths) {
            addInstalledPin(kubo, path, true, pins.resolvedPins, cancel);
            direct.add(path);
        }
        pins.directPins = new ArrayList<>(direct);
        record.directPins = new ArrayList<>(direct);
        record.pinnedCid = pins.pinnedCid;
        if (state.lastActivePeerId.isBlank()) state.lastActivePeerId = peerId;
    }

    static void replacePins(KuboClient kubo, ChickPkgConfig.State state, String peerId,
            ChickPkgConfig.State.OwnerKey owner, ChickPkgConfig.State.PeerPinRecord pins,
            String root, Set<String> direct, KuboClient.CancellationToken cancel) throws IOException {
        replacePins(kubo, state, peerId, owner, pins, root, direct, false, cancel);
    }

    static void replacePins(KuboClient kubo, ChickPkgConfig.State state, String peerId,
            ChickPkgConfig.State.OwnerKey owner, ChickPkgConfig.State.PeerPinRecord pins,
            String root, Set<String> direct, boolean rootAlreadyPinned,
            KuboClient.CancellationToken cancel) throws IOException {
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
            addInstalledPin(kubo, path, true, nextResolved, cancel);
        }
        boolean downgrade = !root.isBlank() && !direct.isEmpty() && root.equals(old) && !pins.directPins.contains(old);
        boolean sharedRoot = downgrade && state.isCidPinnedByOther(peerId, owner, root);
        if (downgrade && !sharedRoot) {
            if (cancel != null) cancel.throwIfCancelled();
            KuboClient.PinKind actualOld = kubo.pinType(old);
            if (actualOld == KuboClient.PinKind.RECURSIVE || actualOld == KuboClient.PinKind.UNKNOWN)
                kubo.pinRemove(old, true);
        }
        if (!root.isBlank() && !rootAlreadyPinned && !sharedRoot) {
            if (direct.isEmpty()) {
                List<String> added = kubo.pinAddResolved(root, true, cancel);
                if (!added.isEmpty()) nextResolved.put(root, added.get(0));
            } else {
                addInstalledPin(kubo, root, false, nextResolved, cancel);
            }
        }
        if (!root.isBlank() && KuboClient.isValidCid(root)) {
            nextResolved.putIfAbsent(root, root);
        }
        Set<String> activeResolvedCids = new HashSet<>(nextResolved.values());
        obsolete.remove(root);
        obsolete.removeAll(direct);
        for (String path : obsolete) {
            if (cancel != null) cancel.throwIfCancelled();
            String resolved = prevResolved.get(path);
            boolean protectedByNewOrOther = state.isCidPinnedByOther(peerId, owner, path)
                    || (resolved != null && (activeResolvedCids.contains(resolved)
                            || state.isCidPinnedByOther(peerId, owner, resolved)));
            if (!protectedByNewOrOther) {
                KuboClient.PinKind actual = kubo.pinType(path);
                if (actual == KuboClient.PinKind.RECURSIVE) kubo.pinRemove(path, true);
                else if (actual == KuboClient.PinKind.DIRECT) kubo.pinRemove(path, false);
                else if (actual == KuboClient.PinKind.UNKNOWN) {
                    kubo.pinRemove(path, !path.equals(old) || !pins.directPins.contains(old));
                }
            }
        }
        pins.pinnedCid = root;
        pins.directPins = new ArrayList<>(direct);
        pins.resolvedPins = nextResolved;
    }

    static boolean removeLink(KuboClient kubo, ChickPkgConfig.State state, String peerId,
            ChickPkgConfig.State.OwnerKey owner, ChickPkgConfig.State.PeerPinRecord pins) throws IOException {
        if (pins.mfsPath.isBlank()) return true;
        if (!state.isMfsPathUsedByOther(peerId, owner, pins.mfsPath)
                && !safeMfsRemove(kubo, pins.mfsPath, pins.mfsCid)) return false;
        pins.mfsPath = "";
        pins.mfsCid = "";
        return true;
    }

    static void reconcilePins(KuboClient kubo, ChickPkgConfig.State state,
            ChickPkgConfig.State.PackageRecord record, String root, Set<String> direct,
            KuboClient.CancellationToken cancel, List<String> warnings) throws IOException {
        String peerId = kubo.tryPeerId().orElse("");
        var owner = new ChickPkgConfig.State.OwnerKey(
                "ON_DEMAND".equals(record.origin)
                        ? ChickPkgConfig.State.OwnerKind.ON_DEMAND
                        : ChickPkgConfig.State.OwnerKind.SUBSCRIPTION,
                record.id);
        var pins = packagePins(state, peerId, record);
        var legacy = !peerId.isBlank() ? state.legacyUnattributed.remove(record.id) : null;
        if (legacy != null) {
            mergeLegacyPins(pins, legacy);
        }
        try {
            replacePins(kubo, state, peerId, owner, pins, root, direct, cancel);
        } catch (IOException | RuntimeException e) {
            if (legacy != null) state.legacyUnattributed.put(record.id, legacy);
            throw e;
        }
        record.pinnedCid = root;
        record.directPins = new ArrayList<>(direct);
        if (!peerId.isBlank() && state.lastActivePeerId.isBlank()) state.lastActivePeerId = peerId;
        try {
            if (!root.isBlank() && direct.isEmpty()) {
                String path = ("ON_DEMAND".equals(record.origin) ? "/chick-pkg/ondemand/" : "/chick-pkg/sub/") + record.id;
                String previous = path.equals(pins.mfsPath) ? pins.mfsCid : "";
                if (!state.isMfsPathUsedByOther(peerId, owner, path)
                        && safeMfsLink(kubo, path, previous, root)) {
                    pins.mfsPath = path;
                    pins.mfsCid = root;
                } else {
                    pins.mfsPath = path;
                    pins.mfsCid = "";
                    warnings.add("DRIFT_MFS: refused to replace " + path);
                }
            } else if (!removeLink(kubo, state, peerId, owner, pins)) {
                warnings.add("DRIFT_MFS: refused to remove " + pins.mfsPath);
            }
        } catch (IOException e) {
            warnings.add("MFS skipped: " + e.getMessage());
        }
    }
}
