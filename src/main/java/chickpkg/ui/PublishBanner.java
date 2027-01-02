package chickpkg.ui;

import javafx.geometry.Insets;
import javafx.geometry.Pos;
import javafx.scene.Node;
import javafx.scene.control.Button;
import javafx.scene.control.Label;
import javafx.scene.control.ProgressBar;
import javafx.scene.control.ScrollPane;
import javafx.scene.control.Tooltip;
import javafx.scene.layout.HBox;
import javafx.scene.layout.Priority;
import javafx.scene.layout.Region;
import javafx.scene.layout.VBox;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.function.Consumer;

/**
 * Pure JavaFX operation banner shown above the subscriptions tree. It lists sync and publish operations
 * (publish attempts accumulate in-session; only the latest sync is kept) with live progress, cancellation,
 * and outcome-specific recovery actions. The container is hidden and unmanaged while it has no rows.
 */
final class PublishBanner {
    enum Kind { PUBLISH, SYNC }

    /** Localized stage/outcome shown next to the row title. */
    enum Stage { WAITING, SIGNING, UPLOADING, MFS, IPNS, DONE, DONE_UNVERIFIED, PARTIAL, FAILED, CANCELLED }

    private static final double MAX_LIST_HEIGHT = 180;

    private final Locale locale;
    private final Consumer<Row> onCancel, onRetryIpns, onCopyCid, onAddSub, onRetry;
    private final VBox container;
    private final VBox rowsBox;
    private final List<Row> rows = new ArrayList<>();
    private final Tooltip gatedTooltip;
    private boolean busy;
    private boolean kuboGated;

    PublishBanner(
            Locale locale,
            Consumer<Row> onCancel,
            Consumer<Row> onRetryIpns,
            Consumer<Row> onCopyCid,
            Consumer<Row> onAddSub,
            Consumer<Row> onRetry
    ) {
        this.locale = locale;
        this.onCancel = onCancel;
        this.onRetryIpns = onRetryIpns;
        this.onCopyCid = onCopyCid;
        this.onAddSub = onAddSub;
        this.onRetry = onRetry;
        this.gatedTooltip = new Tooltip(t("tip.unsavedConn"));

        rowsBox = new VBox(6);
        rowsBox.setPadding(new Insets(1));
        ScrollPane scroll = new ScrollPane(rowsBox);
        scroll.setFitToWidth(true);
        scroll.setHbarPolicy(ScrollPane.ScrollBarPolicy.NEVER);
        scroll.setVbarPolicy(ScrollPane.ScrollBarPolicy.AS_NEEDED);
        scroll.setMaxHeight(MAX_LIST_HEIGHT);
        scroll.setStyle("-fx-background-color: transparent; -fx-border-color: transparent;");
        container = new VBox(scroll);
        updateVisibility();
    }

    Node node() {
        return container;
    }

    /** Adds a new publish row at the top (newest first) in the waiting state. */
    Row addRow(String title, Object tag) {
        return add(new Row(Kind.PUBLISH, title, tag));
    }

    /** Adds a running sync row at the top, replacing any earlier (finished) sync row. */
    Row addSyncRow(String title, Object tag) {
        for (Row r : List.copyOf(rows)) {
            if (r.kind == Kind.SYNC) remove(r);
        }
        return add(new Row(Kind.SYNC, title, tag));
    }

    private Row add(Row row) {
        rows.add(row);
        rowsBox.getChildren().add(0, row.box);
        row.applyBusy();
        updateVisibility();
        return row;
    }

    /** Disables worker-bound recovery actions on every row while the serialized worker is busy. */
    void setBusy(boolean busy) {
        this.busy = busy;
        rows.forEach(Row::applyBusy);
    }

    /** Disables Kubo-contacting retries (with an explanatory tooltip) while connection edits are unsaved. */
    void setKuboGated(boolean gated) {
        this.kuboGated = gated;
        rows.forEach(Row::applyBusy);
    }

    int rowCount() {
        return rows.size();
    }

    private void remove(Row row) {
        rows.remove(row);
        rowsBox.getChildren().remove(row.box);
        updateVisibility();
    }

    private void updateVisibility() {
        boolean any = !rows.isEmpty();
        container.setVisible(any);
        container.setManaged(any);
    }

    private static Button button(String text, Runnable handler) {
        Button b = new Button(text);
        b.setMinWidth(Region.USE_PREF_SIZE);
        b.setOnAction(e -> handler.run());
        return b;
    }

    private static Region spacer() {
        Region r = new Region();
        HBox.setHgrow(r, Priority.ALWAYS);
        return r;
    }

    private String t(String key) {
        return PanelText.t(locale, key);
    }

    /** One publish attempt or one sync run. */
    final class Row {
        private final Kind kind;
        private final VBox box;
        private final Label title;
        private final Label stageLabel;
        private final Label detail;
        private final ProgressBar progress;
        private final HBox actionsRow;
        private final Button cancelBtn, retryIpnsBtn, copyCidBtn, addSubBtn, retryBtn, dismissBtn;
        private final Object tag;
        private boolean cancelling;

        private Row(Kind kind, String titleText, Object tag) {
            this.kind = kind;
            this.tag = tag;
            title = new Label(titleText);
            title.setStyle("-fx-font-weight: bold;");
            title.setMinWidth(0);
            stageLabel = new Label();
            stageLabel.setMinWidth(Region.USE_PREF_SIZE);
            detail = new Label();
            detail.setWrapText(true);
            detail.setMinHeight(Region.USE_PREF_SIZE);
            detail.setMaxWidth(Double.MAX_VALUE);
            progress = new ProgressBar(0);
            progress.setMaxWidth(Double.MAX_VALUE);

            cancelBtn = button(t("btn.cancel"), () -> onCancel.accept(this));
            retryIpnsBtn = button(t("btn.retryIpns"), () -> onRetryIpns.accept(this));
            copyCidBtn = button(t("btn.copyCid"), () -> onCopyCid.accept(this));
            addSubBtn = button(t("btn.addSub"), () -> onAddSub.accept(this));
            retryBtn = button(t("btn.retry"), () -> onRetry.accept(this));
            dismissBtn = button(t("btn.dismissRow"), () -> remove(this));
            dismissBtn.setTooltip(new Tooltip(t("btn.dismiss")));

            actionsRow = new HBox(6);
            actionsRow.setAlignment(Pos.CENTER_LEFT);
            HBox topRow = new HBox(8, title, spacer(), stageLabel, cancelBtn);
            topRow.setAlignment(Pos.CENTER_LEFT);
            HBox.setHgrow(title, Priority.ALWAYS);

            box = new VBox(4, topRow, detail, progress, actionsRow);
            box.setStyle("-fx-border-color: -fx-box-border; -fx-border-radius: 5; -fx-padding: 6 8 6 8;");
            if (kind == Kind.SYNC) showSyncProgress("", -1.0);
            else showProgress(Stage.WAITING, "", -1.0);
        }

        Kind kind() {
            return kind;
        }

        Object tag() {
            return tag;
        }

        /** Running or queued publish: progress bar and Cancel, no recovery actions. */
        void showProgress(Stage stage, String detailText, double value) {
            if (stage == Stage.WAITING) cancelling = false;
            showRunning(t("pub.stage." + stage.name().toLowerCase(Locale.ROOT)),
                    cancelling ? t("pub.cancelling") : detailText, value);
        }

        /** Running sync: progress bar and Cancel. */
        void showSyncProgress(String detailText, double value) {
            showRunning(t("sync.stage.running"), cancelling ? t("sync.cancelling") : detailText, value);
        }

        private void showRunning(String stageText, String detailText, double value) {
            stageLabel.setText(stageText);
            setDetail(detailText);
            progress.setProgress(value);
            show(progress, true);
            show(cancelBtn, true);
            cancelBtn.setDisable(cancelling);
            actionsRow.getChildren().clear();
            show(actionsRow, false);
        }

        void markCancelling(String text) {
            cancelling = true;
            cancelBtn.setDisable(true);
            setDetail(text);
        }

        /** Finished publish (done, partial, failed, or cancelled): recovery actions replace the progress bar. */
        void showOutcome(Stage stage, String detailText, boolean canRetryIpns, boolean hasCid, boolean hasIpns,
                boolean canRetry) {
            copyCidBtn.setText(t(hasIpns ? "btn.copyIpns" : "btn.copyCid"));
            finish(stage, detailText);
            if (canRetryIpns) actionsRow.getChildren().add(retryIpnsBtn);
            if (hasCid) actionsRow.getChildren().addAll(copyCidBtn, addSubBtn);
            if (canRetry) actionsRow.getChildren().add(retryBtn);
            actionsRow.getChildren().addAll(spacer(), dismissBtn);
            applyBusy();
        }

        /** Finished sync (done, failed, or cancelled): Retry when it did not complete, then Dismiss. */
        void showSyncOutcome(Stage stage, String detailText, boolean canRetry) {
            finish(stage, detailText);
            if (canRetry) actionsRow.getChildren().add(retryBtn);
            actionsRow.getChildren().addAll(spacer(), dismissBtn);
            applyBusy();
        }

        private void finish(Stage stage, String detailText) {
            cancelling = false;
            stageLabel.setText(t("pub.stage." + stage.name().toLowerCase(Locale.ROOT)));
            setDetail(detailText);
            show(progress, false);
            show(cancelBtn, false);
            actionsRow.getChildren().clear();
            show(actionsRow, true);
        }

        private void applyBusy() {
            boolean kuboDisabled = GuiHelpers.kuboActionDisabled(busy, kuboGated, true);
            Tooltip tip = kuboGated ? gatedTooltip : null;
            retryIpnsBtn.setDisable(kuboDisabled);
            retryIpnsBtn.setTooltip(tip);
            retryBtn.setDisable(kuboDisabled);
            retryBtn.setTooltip(tip);
            addSubBtn.setDisable(busy);
            dismissBtn.setDisable(!GuiHelpers.canDismissBannerRow(busy));
        }

        private void setDetail(String text) {
            boolean has = text != null && !text.isBlank();
            detail.setText(has ? text : "");
            show(detail, has);
        }

        private void show(Node node, boolean visible) {
            node.setVisible(visible);
            node.setManaged(visible);
        }
    }
}
