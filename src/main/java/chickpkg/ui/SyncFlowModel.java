package chickpkg.ui;

import chickpkg.ipfs.KuboClient;
import chickpkg.pkg.PackageService;

/**
 * Explicit state machine of one "Sync now" run (JavaFX-free):
 * <pre>
 * SYNCING -> RECONCILING -> DONE             post-sync Kubo check succeeded
 * SYNCING -> RECONCILING -> DONE_UNVERIFIED  check cancelled, failed or incomplete (KUBO_OFFLINE / DEGRADED)
 * SYNCING -> DONE_UNVERIFIED                 cancel requested after commit: the check is skipped
 * SYNCING -> CANCELLED | FAILED -> LOCAL_REFRESH  sync did not commit; only local files are re-read
 * </pre>
 * A committed sync is never reported as cancelled, and no path after a cancel or failure contacts Kubo again.
 */
final class SyncFlowModel {
    enum State { SYNCING, RECONCILING, DONE, DONE_UNVERIFIED, CANCELLED, FAILED, LOCAL_REFRESH }

    private State state = State.SYNCING;
    private State outcome;
    private Throwable error;
    private PackageService.ReconcileReport report;

    synchronized State state() {
        return state;
    }

    /** Terminal result shown to the user: DONE, DONE_UNVERIFIED, CANCELLED or FAILED (null while running). */
    synchronized State outcome() {
        return outcome;
    }

    /**
     * Why the run did not end in DONE: the sync error, or for DONE_UNVERIFIED the check error
     * (a {@link KuboClient.CancelledException} when the check was cancelled or skipped; null when the check
     * returned an incomplete {@link #report()}).
     */
    synchronized Throwable error() {
        return error;
    }

    /** The sync committed; returns true when the post-sync reconcile should run. */
    synchronized boolean syncCommitted(boolean cancelRequested) {
        require(State.SYNCING);
        if (cancelRequested) {
            finish(State.DONE_UNVERIFIED, new KuboClient.CancelledException());
            return false;
        }
        state = State.RECONCILING;
        return true;
    }

    /** Report of the post-sync reconcile (kept even when it is incomplete); null when the check did not return. */
    synchronized PackageService.ReconcileReport report() {
        return report;
    }

    /**
     * Post-sync reconcile finished. {@code error} (cancel or failure) or a report that is not a complete ONLINE
     * check ({@code KUBO_OFFLINE}, {@code DEGRADED} incl. incomplete audits) leaves the committed sync unverified;
     * the report itself is retained either way.
     */
    synchronized void reconciled(PackageService.ReconcileReport report, Throwable error) {
        require(State.RECONCILING);
        this.report = report;
        boolean verified = error == null && report != null
                && report.nodeState() == PackageService.NodeReconcileState.ONLINE;
        finish(verified ? State.DONE : State.DONE_UNVERIFIED, error);
    }

    /** The sync itself did not commit. A user cancel wins over the error type. */
    synchronized State syncAborted(boolean cancelRequested, Throwable error) {
        require(State.SYNCING);
        finish(cancelRequested || error instanceof KuboClient.CancelledException ? State.CANCELLED : State.FAILED, error);
        return outcome;
    }

    /** After an aborted sync, the view is refreshed from local files only (zero remote reconcile). */
    synchronized void localRefresh() {
        if (state != State.CANCELLED && state != State.FAILED)
            throw new IllegalStateException("Local refresh only follows a cancelled or failed sync: " + state);
        state = State.LOCAL_REFRESH;
    }

    private void finish(State terminal, Throwable cause) {
        state = terminal;
        outcome = terminal;
        error = cause;
    }

    private void require(State expected) {
        if (state != expected) throw new IllegalStateException("Expected " + expected + " but was " + state);
    }
}
