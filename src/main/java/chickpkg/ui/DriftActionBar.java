package chickpkg.ui;

import chickpkg.pkg.PackageService;
import javafx.geometry.Pos;
import javafx.scene.Node;
import javafx.scene.control.Button;
import javafx.scene.control.Label;
import javafx.scene.control.Tooltip;
import javafx.scene.layout.HBox;
import javafx.scene.layout.Priority;
import javafx.scene.layout.Region;
import javafx.scene.layout.VBox;

import java.util.EnumSet;
import java.util.Locale;
import java.util.Objects;

/**
 * Collapsible contextual drift recovery bar shown above the subscriptions tree whenever the selected row
 * reports one or more {@link PackageService.DriftKind} flags. Displays every active flag without masking
 * concurrent flags, using only native JavaFX 17 Modena controls and CSS variables.
 */
final class DriftActionBar {
    private final Locale locale;
    private final boolean styleFallback;
    private final HBox container;
    private final Label titleLabel;
    private final Label hintLabel;
    private final Button repinBtn;
    private final Button detachMfsBtn;
    private final Button retryIpnsBtn;
    private final Button importPackKeyBtn;
    private final Button manageKeysBtn;
    private final Tooltip gatedTooltip;
    private final Tooltip repinTooltip;
    private final Tooltip detachMfsTooltip;
    private final Tooltip importPackKeyTooltip;

    private EnumSet<PackageService.DriftKind> activeDrifts = EnumSet.noneOf(PackageService.DriftKind.class);
    private boolean canRetryIpns;
    private boolean canImportPackKey;
    private boolean busy;
    private boolean gated;

    DriftActionBar(Locale locale, boolean styleFallback,
            Runnable onRepin, Runnable onDetachMfs, Runnable onRetryIpns,
            Runnable onImportPackKey, Runnable onManageKeys) {
        this.locale = locale == null ? Locale.ENGLISH : locale;
        this.styleFallback = styleFallback;
        Objects.requireNonNull(onRepin, "onRepin");
        Objects.requireNonNull(onDetachMfs, "onDetachMfs");
        Objects.requireNonNull(onRetryIpns, "onRetryIpns");
        Objects.requireNonNull(onImportPackKey, "onImportPackKey");
        Objects.requireNonNull(onManageKeys, "onManageKeys");

        gatedTooltip = new Tooltip(t("tip.unsavedConn"));
        repinTooltip = new Tooltip(t("tip.repin"));
        detachMfsTooltip = new Tooltip(t("tip.detachMfs"));
        importPackKeyTooltip = new Tooltip(t("tip.importPackKey"));

        titleLabel = wrapped("");
        style(titleLabel, "cp-section-title");
        hintLabel = wrapped(t("drift.bar.hint"));
        style(hintLabel, "cp-hint");
        VBox textBox = new VBox(2, titleLabel, hintLabel);
        HBox.setHgrow(textBox, Priority.ALWAYS);

        repinBtn = button(t("btn.repin"), onRepin);
        detachMfsBtn = button(t("btn.detachMfs"), onDetachMfs);
        retryIpnsBtn = button(t("btn.retryIpns"), onRetryIpns);
        importPackKeyBtn = button(t("btn.importPackKey"), onImportPackKey);
        manageKeysBtn = button(t("btn.manageKeys"), onManageKeys);

        HBox buttons = new HBox(6, repinBtn, detachMfsBtn, retryIpnsBtn, importPackKeyBtn, manageKeysBtn);
        buttons.setAlignment(Pos.CENTER_RIGHT);

        container = new HBox(10, textBox, buttons);
        container.setAlignment(Pos.CENTER_LEFT);
        style(container, "cp-notice");
        hide();
    }

    Node node() {
        return container;
    }

    void update(EnumSet<PackageService.DriftKind> drifts, boolean canRetryIpns, boolean canImportPackKey) {
        this.activeDrifts = drifts == null || drifts.isEmpty()
                ? EnumSet.noneOf(PackageService.DriftKind.class)
                : EnumSet.copyOf(drifts);
        this.canRetryIpns = canRetryIpns;
        this.canImportPackKey = canImportPackKey;
        if (activeDrifts.isEmpty()) {
            hide();
            return;
        }
        titleLabel.setText(PanelText.t(locale, "drift.bar.title", PanelText.driftLabels(locale, activeDrifts)));
        hintLabel.setText(t(activeDrifts.contains(PackageService.DriftKind.KEY_MISMATCH)
                ? "drift.bar.keyMismatch" : "drift.bar.hint"));
        setShown(repinBtn, activeDrifts.contains(PackageService.DriftKind.DRIFT_PIN));
        setShown(detachMfsBtn, activeDrifts.contains(PackageService.DriftKind.DRIFT_MFS));
        setShown(retryIpnsBtn, activeDrifts.contains(PackageService.DriftKind.IPNS_PENDING) && canRetryIpns);
        setShown(importPackKeyBtn, activeDrifts.contains(PackageService.DriftKind.DRIFT_KEY) && canImportPackKey);
        setShown(manageKeysBtn, activeDrifts.contains(PackageService.DriftKind.KEY_MISMATCH));
        container.setVisible(true);
        container.setManaged(true);
        refreshGating();
    }

    void hide() {
        activeDrifts = EnumSet.noneOf(PackageService.DriftKind.class);
        canRetryIpns = false;
        canImportPackKey = false;
        container.setVisible(false);
        container.setManaged(false);
    }

    void setBusy(boolean busy) {
        this.busy = busy;
        refreshGating();
    }

    void setGated(boolean gated) {
        this.gated = gated;
        refreshGating();
    }

    private void refreshGating() {
        boolean kuboDisabled = GuiHelpers.kuboActionDisabled(busy, gated, true);
        repinBtn.setDisable(kuboDisabled);
        detachMfsBtn.setDisable(kuboDisabled);
        retryIpnsBtn.setDisable(kuboDisabled);
        importPackKeyBtn.setDisable(kuboDisabled);
        manageKeysBtn.setDisable(busy);
        repinBtn.setTooltip(gated ? gatedTooltip : repinTooltip);
        detachMfsBtn.setTooltip(gated ? gatedTooltip : detachMfsTooltip);
        retryIpnsBtn.setTooltip(gated ? gatedTooltip : null);
        importPackKeyBtn.setTooltip(gated ? gatedTooltip : importPackKeyTooltip);
    }

    private Button button(String label, Runnable handler) {
        Button b = new Button(label);
        b.setMinWidth(Region.USE_PREF_SIZE);
        b.setOnAction(e -> handler.run());
        return b;
    }

    private static void setShown(Node node, boolean shown) {
        node.setVisible(shown);
        node.setManaged(shown);
    }

    private void style(Node node, String styleClass) {
        node.getStyleClass().add(styleClass);
        if (styleFallback) node.setStyle(PanelText.fallbackStyle(styleClass));
    }

    private static Label wrapped(String text) {
        Label label = new Label(text);
        label.setWrapText(true);
        label.setMinHeight(Region.USE_PREF_SIZE);
        label.setMaxWidth(Double.MAX_VALUE);
        return label;
    }

    private String t(String key) {
        return PanelText.t(locale, key);
    }
}
