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
 * Pure JavaFX view component shown at the top of the publish card. It lists one row per publish
 * attempt (accumulated in-session) with live progress, cancellation, and outcome-specific recovery actions.
 * The container is hidden and unmanaged while it has no rows.
 */
final class PublishBanner {
    /** Localized stage/outcome shown next to the package name. */
    enum Stage { WAITING, SIGNING, UPLOADING, MFS, IPNS, DONE, PARTIAL, FAILED, CANCELLED }

    private static final double MAX_LIST_HEIGHT = 180;

    private final Locale locale;
    private final Consumer<Row> onCancel, onRetryIpns, onCopyCid, onAddSub, onRetry;
    private final VBox container;
    private final VBox rowsBox;
    private final List<Row> rows = new ArrayList<>();
    private final Tooltip dirtyTooltip;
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
        this.dirtyTooltip = new Tooltip(t("tip.unsavedConn"));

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

    /** Adds a new row at the top (newest first) in the waiting state. */
    Row addRow(String title, Object tag) {
        Row row = new Row(title, tag);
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

    /** Disables Kubo-contacting retry actions and attaches an explanatory tooltip while connection edits are unsaved. */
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

    /** One publish attempt. */
    final class Row {
        private final VBox box;
        private final Label title;
        private final Label stageLabel;
        private final Label detail;
        private final ProgressBar progress;
        private final HBox actionsRow;
        private final Button cancelBtn, retryIpnsBtn, copyCidBtn, addSubBtn, retryBtn, dismissBtn;
        private final Object tag;
        private boolean cancelling;

        private Row(String titleText, Object tag) {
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
            showProgress(Stage.WAITING, "", -1.0);
        }

        Object tag() {
            return tag;
        }

        /** Running or queued: progress bar and Cancel, no recovery actions. */
        void showProgress(Stage stage, String detailText, double value) {
            if (stage == Stage.WAITING) cancelling = false;
            stageLabel.setText(t("pub.stage." + stage.name().toLowerCase(Locale.ROOT)));
            setDetail(cancelling ? t("pub.cancelling") : detailText);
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

        /** Finished (done, partial, failed, or cancelled): recovery actions replace the progress bar. */
        void showOutcome(Stage stage, String detailText, boolean canRetryIpns, boolean hasCid, boolean canRetry) {
            stageLabel.setText(t("pub.stage." + stage.name().toLowerCase(Locale.ROOT)));
            setDetail(detailText);
            show(progress, false);
            show(cancelBtn, false);
            actionsRow.getChildren().clear();
            if (canRetryIpns) actionsRow.getChildren().add(retryIpnsBtn);
            if (hasCid) actionsRow.getChildren().addAll(copyCidBtn, addSubBtn);
            if (canRetry) actionsRow.getChildren().add(retryBtn);
            actionsRow.getChildren().addAll(spacer(), dismissBtn);
            show(actionsRow, true);
            applyBusy();
        }

        private void applyBusy() {
            boolean kuboDisabled = PanelText.isKuboActionDisabled(busy, kuboGated, true);
            retryIpnsBtn.setDisable(kuboDisabled);
            retryBtn.setDisable(kuboDisabled);
            Tooltip tip = kuboGated ? dirtyTooltip : null;
            retryIpnsBtn.setTooltip(tip);
            retryBtn.setTooltip(tip);
            addSubBtn.setDisable(busy);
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
