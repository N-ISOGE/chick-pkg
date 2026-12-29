package chickpkg.ui;

import javafx.geometry.Pos;
import javafx.scene.Node;
import javafx.scene.control.Button;
import javafx.scene.control.Control;
import javafx.scene.control.Label;
import javafx.scene.control.ProgressBar;
import javafx.scene.layout.HBox;
import javafx.scene.layout.Priority;
import javafx.scene.layout.Region;
import javafx.scene.layout.VBox;

import java.util.List;
import java.util.Locale;

/**
 * Pure JavaFX view component rendered above the subscriptions/published tree to display
 * live package publish progress, cancellation, and outcome-specific recovery actions.
 */
final class PublishBanner {
    private final VBox container;
    private final Label label;
    private final ProgressBar progress;
    private final HBox actionsRow;
    private final Button cancelBtn;
    private final Button retryIpnsBtn;
    private final Button copyCidBtn;
    private final Button addSubBtn;
    private final Button retryBtn;
    private final Button dismissBtn;

    PublishBanner(
            Locale locale,
            Runnable onCancel,
            Runnable onRetryIpns,
            Runnable onCopyCid,
            Runnable onAddSub,
            Runnable onRetry
    ) {
        label = new Label();
        label.setWrapText(true);
        progress = new ProgressBar(0);
        progress.setMaxWidth(Double.MAX_VALUE);

        cancelBtn = button(PanelText.t(locale, "btn.cancel"), onCancel);
        retryIpnsBtn = button(PanelText.t(locale, "btn.retryIpns"), onRetryIpns);
        copyCidBtn = button(PanelText.t(locale, "btn.copy"), onCopyCid);
        addSubBtn = button(PanelText.t(locale, "btn.addSub"), onAddSub);
        retryBtn = button(PanelText.t(locale, "btn.retry"), onRetry);
        dismissBtn = button(PanelText.t(locale, "btn.dismiss"), this::hide);

        actionsRow = new HBox(6);
        actionsRow.setAlignment(Pos.CENTER_LEFT);
        HBox topRow = new HBox(8, label, spacer(), cancelBtn);
        topRow.setAlignment(Pos.CENTER_LEFT);
        HBox.setHgrow(label, Priority.ALWAYS);

        container = new VBox(6, topRow, progress, actionsRow);
        container.setStyle("-fx-border-color: -fx-box-border; -fx-border-radius: 5; -fx-padding: 8;");
        hide();
    }

    Node node() {
        return container;
    }

    /** Buttons that trigger background worker actions and should be disabled while busy. */
    List<Control> busyManagedButtons() {
        return List.of(retryIpnsBtn, addSubBtn, retryBtn);
    }

    void showProgress(String text, double value) {
        label.setText(text);
        progress.setProgress(value);
        progress.setVisible(true);
        progress.setManaged(true);
        cancelBtn.setVisible(true);
        cancelBtn.setManaged(true);
        cancelBtn.setDisable(false);
        actionsRow.getChildren().clear();
        actionsRow.setVisible(false);
        actionsRow.setManaged(false);
        container.setVisible(true);
        container.setManaged(true);
    }

    void markCancelling(String text) {
        cancelBtn.setDisable(true);
        label.setText(text);
    }

    void showOutcome(String text, boolean canRetryIpns, boolean hasCid, boolean canRetry) {
        label.setText(text);
        progress.setVisible(false);
        progress.setManaged(false);
        cancelBtn.setVisible(false);
        cancelBtn.setManaged(false);
        actionsRow.getChildren().clear();
        if (canRetryIpns) actionsRow.getChildren().add(retryIpnsBtn);
        if (hasCid) actionsRow.getChildren().addAll(copyCidBtn, addSubBtn);
        if (canRetry) actionsRow.getChildren().add(retryBtn);
        actionsRow.getChildren().addAll(spacer(), dismissBtn);
        actionsRow.setVisible(true);
        actionsRow.setManaged(true);
        container.setVisible(true);
        container.setManaged(true);
    }

    void hide() {
        container.setVisible(false);
        container.setManaged(false);
    }

    private static Button button(String text, Runnable handler) {
        Button b = new Button(text);
        b.setOnAction(e -> handler.run());
        return b;
    }

    private static Region spacer() {
        Region r = new Region();
        HBox.setHgrow(r, Priority.ALWAYS);
        return r;
    }
}
