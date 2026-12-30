package chickpkg.ui;

import chickpkg.ipfs.KuboClient;
import chickpkg.pkg.ChickPkgConfig;
import chickpkg.pkg.ChickPkgConfig.SubscriptionMode;
import chickpkg.pkg.PackageService;

import java.io.IOException;
import java.net.URI;
import java.nio.file.Path;
import java.util.concurrent.Callable;

/**
 * JavaFX-free decisions behind the standalone window: share address, Kubo action gating, sync outcome
 * and the explicit Kubo check / peer-accept flows. Public only so the test suite outside this package can
 * exercise it; not an API for other callers.
 */
public final class GuiHelpers {
    private GuiHelpers() {}

    /** {@code ipns://<id>} while the IPNS pointer is active, otherwise the raw CID. */
    public static String resolveShareAddress(String cid, String ipnsId, boolean ipnsPublished) {
        if (hasActiveIpns(ipnsId, ipnsPublished)) return "ipns://" + ipnsId.trim();
        return cid == null ? "" : cid;
    }

    public static boolean hasActiveIpns(String ipnsId, boolean ipnsPublished) {
        return ipnsPublished && ipnsId != null && !ipnsId.isBlank();
    }

    /** Kubo-contacting actions wait for the worker, for unsaved connection edits, and for a valid target. */
    public static boolean kuboActionDisabled(boolean busy, boolean connectionDirty, boolean targetAvailable) {
        return busy || connectionDirty || !targetAvailable;
    }

    public static boolean canAcceptPeer(boolean busy, boolean connectionDirty, String detectedPeerId) {
        return !kuboActionDisabled(busy, connectionDirty, detectedPeerId != null && !detectedPeerId.isBlank());
    }

    public static boolean connectionCurrent(boolean dirty, long expectedGeneration, long editGeneration) {
        return !dirty && expectedGeneration == editGeneration;
    }

    public static boolean isActiveSeeding(String state) {
        return "PINNED_INSTALLED".equals(state) || "PINNED_FULL".equals(state);
    }

    public enum SyncRowStatus { COMPLETED, COMPLETED_UNCHECKED, CANCELLED, FAILED }

    public record SyncRefresh<T>(T value, Exception error) {}

    /** A failed local read after commit is a warning, even if cancellation raced with the read. */
    public static <T> SyncRefresh<T> refreshAfterSync(Callable<T> readLocal) {
        try {
            return new SyncRefresh<>(readLocal.call(), null);
        } catch (Exception e) {
            return new SyncRefresh<>(null, e);
        }
    }

    /**
     * A finished sync stays completed even when the follow-up Kubo check was cancelled or failed; only a
     * sync that did not finish is shown as cancelled or failed.
     */
    public static SyncRowStatus syncRowStatus(boolean syncCompleted, boolean cancelRequested, Throwable error) {
        if (syncCompleted) return error == null ? SyncRowStatus.COMPLETED : SyncRowStatus.COMPLETED_UNCHECKED;
        return cancelRequested || error instanceof KuboClient.CancelledException
                ? SyncRowStatus.CANCELLED : SyncRowStatus.FAILED;
    }

    /** The post-sync Kubo check runs only after a completed sync the user has not asked to cancel. */
    public static boolean shouldCheckAfterSync(boolean syncCompleted, boolean cancelRequested) {
        return syncCompleted && !cancelRequested;
    }

    /**
     * Local column of a subscription: {@code index_only} and {@code partial} installs are reported as such
     * instead of {@code unsynced}.
     */
    public static String localStatus(SubscriptionMode mode, String lastCid, String resolvedCid,
            String installedScope, boolean localDrift, boolean folderPresent) {
        if ("PARTIAL".equals(installedScope)) return localDrift ? "local_missing" : "partial";
        if (lastCid == null || lastCid.isBlank()) {
            return mode == SubscriptionMode.index_only && resolvedCid != null && !resolvedCid.isBlank()
                    ? "index_only" : "unsynced";
        }
        return localDrift || !folderPresent ? "local_missing" : "installed";
    }

    public record CheckKuboOutcome(PackageService.ReconcileReport report, boolean applied) {}

    // Match KuboClient's effective RPC prefix, including automatic discovery and trailing slash handling.
    private static URI rpcEndpoint(String endpoint) {
        URI uri = URI.create(endpoint);
        int port = uri.getPort();
        if (port < 0) port = "https".equalsIgnoreCase(uri.getScheme()) ? 443 : 80;
        return URI.create(uri.getScheme() + "://" + uri.getHost() + ":" + port
                + uri.getRawPath().replaceFirst("/+$", "") + "/api/v0/");
    }

    /** Save reachable edits, but accept a changed peer only when switching RPC endpoints. */
    public static CheckKuboOutcome checkKubo(Path dataDir, Path gameRoot, ChickPkgConfig.Edit pendingEdit,
            Runnable onSaved, KuboClient.CancellationToken token) throws IOException {
        ChickPkgConfig transientCfg = null;
        boolean endpointChanged = false;
        if (pendingEdit != null) {
            var copy = ChickPkgConfig.load(dataDir);
            URI savedEndpoint = rpcEndpoint(copy.kuboEndpoint);
            pendingEdit.apply(copy);
            transientCfg = ChickPkgConfig.fromMap(copy.toMap(null));
            endpointChanged = !savedEndpoint.equals(rpcEndpoint(transientCfg.kuboEndpoint));
        }
        var svc = new PackageService(dataDir, gameRoot);
        var rep = svc.reconcile(transientCfg, null, false, token);
        boolean reachable = rep.nodeState() == PackageService.NodeReconcileState.ONLINE
                || (rep.nodeState() == PackageService.NodeReconcileState.DEGRADED
                        && rep.kuboVersion() != null && !rep.kuboVersion().isBlank());
        if (pendingEdit == null || !reachable) return new CheckKuboOutcome(rep, false);
        ChickPkgConfig.update(dataDir, pendingEdit);
        if (onSaved != null) onSaved.run();
        if (endpointChanged && rep.peerChanged() && !rep.peerId().isBlank()) {
            // Keeps keyExportPendingPeerId armed so a later key export still asks for confirmation.
            svc.acknowledgePeer(rep.peerId());
            rep = svc.reconcile(null, false, token);
        }
        return new CheckKuboOutcome(rep, true);
    }

    /** Accepts {@code expectedPeerId} only if the node still reports it, then re-checks the node. */
    public static PackageService.ReconcileReport acceptPeer(Path dataDir, Path gameRoot, String expectedPeerId,
            KuboClient.CancellationToken token) throws IOException {
        if (expectedPeerId == null || expectedPeerId.isBlank()) throw new IOException("No PeerID to accept");
        var svc = new PackageService(dataDir, gameRoot);
        svc.acknowledgePeer(expectedPeerId);
        return svc.reconcile(null, false, token);
    }
}
