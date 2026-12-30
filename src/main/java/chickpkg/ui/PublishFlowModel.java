package chickpkg.ui;

import chickpkg.pkg.PackagePublisher;

import java.nio.file.InvalidPathException;
import java.nio.file.Path;
import java.util.Objects;

/**
 * Presentation model of the "Publish package" result (JavaFX-free). Publishing (게시) is a nested envelope:
 * stage 1 issues the CID (sign, upload, pin / MFS — CID 발행) and the optional stage 2 reflects it into the
 * IPNS / DNSLink pointer (IPNS 반영·게시). The Step 3 result ({@link #lastPublish()}, CID field, Copy /
 * Add to subscriptions) only ever describes a CID committed for the folder currently selected:
 * <ul>
 * <li>DONE / PARTIAL (stage 1 committed, stage 2 done, failed or pending): the result is shown;</li>
 * <li>CANCELLED before the CID commit: the result is cleared;</li>
 * <li>FAILED before the CID commit: the previous result for the same folder is kept;</li>
 * <li>selecting or scanning a different folder clears it, so a stale CID is never copied.</li>
 * </ul>
 * Call only from the JavaFX thread.
 */
final class PublishFlowModel {
    enum Stage { IDLE, CID_ISSUING, IPNS_PUBLISHING, DONE, PARTIAL, CANCELLED, FAILED }

    /** A committed publication as offered by Step 3 and the banner's Copy / Add to subscriptions. */
    record PublishedInfo(String id, String name, String cid, String ipnsId, boolean ipnsPublished,
            String publisherKeyId, String ipnsKeyId, String ipnsKeyName) {
        static PublishedInfo from(PackagePublisher.PublishResult res, String fallbackPublisherKeyId,
                String fallbackIpnsKeyId, String fallbackIpnsKeyName) {
            return new PublishedInfo(res.id(), res.name(), res.cid(), Objects.toString(res.ipnsId(), ""),
                    res.ipnsPublished(), orElse(res.keyId(), fallbackPublisherKeyId),
                    orElse(res.ipnsKeyId(), fallbackIpnsKeyId), orElse(res.ipnsKeyName(), fallbackIpnsKeyName));
        }

        PublishedInfo withIpnsPublished(String newIpnsId) {
            return new PublishedInfo(id, name, cid, Objects.toString(newIpnsId, ""), true,
                    publisherKeyId, ipnsKeyId, ipnsKeyName);
        }

        /** {@code ipns://<id>} while the IPNS pointer is active, otherwise the raw CID. */
        String shareAddress() {
            return GuiHelpers.resolveShareAddress(cid, ipnsId, ipnsPublished);
        }

        boolean hasActiveIpns() {
            return GuiHelpers.hasActiveIpns(ipnsId, ipnsPublished);
        }

        private static String orElse(String value, String fallback) {
            return value != null && !value.isBlank() ? value : Objects.toString(fallback, "");
        }
    }

    private Stage stage = Stage.IDLE;
    /** Folder currently shown in the form (typed, browsed or scanned); only {@link #folderSelected} changes it. */
    private String selectedFolder = "";
    /** Folder of the running or last attempt; a banner retry of another folder never changes the selection. */
    private String attemptFolder = "";
    private PublishedInfo lastPublish;

    Stage stage() {
        return stage;
    }

    PublishedInfo lastPublish() {
        return lastPublish;
    }

    /** Text of the Step 3 CID field. */
    String cidText() {
        return lastPublish == null ? "" : lastPublish.cid();
    }

    String shareAddress() {
        return lastPublish == null ? "" : lastPublish.shareAddress();
    }

    boolean hasActiveIpns() {
        return lastPublish != null && lastPublish.hasActiveIpns();
    }

    /** True once stage 1 (CID issuance) has committed for the shown result. */
    boolean cidIssued() {
        return lastPublish != null && !lastPublish.cid().isBlank();
    }

    /** Folder typed, browsed or scanned; returns true when a result of another folder was cleared. */
    boolean folderSelected(String rawFolder) {
        String key = normalize(rawFolder);
        if (key.equals(selectedFolder)) return false;
        selectedFolder = key;
        if (lastPublish == null) return false;
        lastPublish = null;
        if (!running()) stage = Stage.IDLE;
        return true;
    }

    /**
     * A publish attempt for {@code rawFolder} starts with stage 1. The selected folder is left alone: retrying
     * folder A from its banner row while folder B is selected keeps B's Step 3 result.
     */
    void started(String rawFolder) {
        attemptFolder = normalize(rawFolder);
        stage = Stage.CID_ISSUING;
    }

    /** Folder of the running or last attempt (normalized). */
    String attemptFolder() {
        return attemptFolder;
    }

    /** Folder currently selected in the form (normalized). */
    String selectedFolder() {
        return selectedFolder;
    }

    private boolean attemptIsSelected() {
        return attemptFolder.equals(selectedFolder);
    }

    /** Progress callback: stage 2 begins once the CID is committed and the IPNS pointer is being published. */
    void progressed(PackagePublisher.PublishStage publishStage) {
        if (!running()) return;
        stage = publishStage == PackagePublisher.PublishStage.IPNS_PUBLISHING ? Stage.IPNS_PUBLISHING : Stage.CID_ISSUING;
    }

    /**
     * Stage 1 committed for {@code rawFolder}. PARTIAL when stage 2 was requested but the pointer is not active
     * (failed, cancelled, unknown or deliberately not updated); DONE otherwise.
     */
    Stage committed(String rawFolder, PublishedInfo info, boolean ipnsRequested, boolean ipnsFailed) {
        // The selection may differ (switched while running, or a banner retry of another folder): Step 3 then
        // keeps the selected folder's own result.
        if (normalize(rawFolder).equals(selectedFolder)) lastPublish = info;
        stage = ipnsFailed || (ipnsRequested && !info.ipnsPublished()) ? Stage.PARTIAL : Stage.DONE;
        return stage;
    }

    /** Stage 2 retried on its own and succeeded; Step 3 follows only if it still shows that CID. */
    void ipnsRetried(PublishedInfo updated) {
        if (lastPublish != null && lastPublish.id().equals(updated.id()) && lastPublish.cid().equals(updated.cid()))
            lastPublish = updated;
        stage = Stage.DONE;
    }

    /** Stage 2 retry failed: the committed CID stays offered. */
    void ipnsRetryFailed() {
        stage = Stage.PARTIAL;
    }

    /**
     * The attempt ended before the CID commit: a cancel clears the result of the attempted folder, a failure
     * keeps it; another selected folder's result is never touched.
     */
    Stage aborted(boolean cancelled) {
        if (cancelled && attemptIsSelected()) lastPublish = null;
        stage = cancelled ? Stage.CANCELLED : Stage.FAILED;
        return stage;
    }

    private boolean running() {
        return stage == Stage.CID_ISSUING || stage == Stage.IPNS_PUBLISHING;
    }

    static String normalize(String rawFolder) {
        String trimmed = rawFolder == null ? "" : rawFolder.trim();
        if (trimmed.isEmpty()) return "";
        try {
            return Path.of(trimmed).toAbsolutePath().normalize().toString();
        } catch (InvalidPathException e) {
            return trimmed;
        }
    }
}
