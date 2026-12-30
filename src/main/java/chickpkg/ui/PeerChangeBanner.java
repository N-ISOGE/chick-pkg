package chickpkg.ui;

import javafx.geometry.Pos;
import javafx.scene.Node;
import javafx.scene.control.Button;
import javafx.scene.control.Label;
import javafx.scene.control.Tooltip;
import javafx.scene.layout.ColumnConstraints;
import javafx.scene.layout.GridPane;
import javafx.scene.layout.HBox;
import javafx.scene.layout.Priority;
import javafx.scene.layout.Region;
import javafx.scene.layout.VBox;

import java.util.Locale;
import java.util.Objects;
import java.util.function.Consumer;

/**
 * Pure JavaFX inline notice in the Connection &amp; Storage card, shown while the last check reported a
 * PeerID different from the active peer. A changed peer is only accepted through the explicit
 * "Accept new peer" action, which is disabled while the worker is busy or connection edits are unsaved.
 */
final class PeerChangeBanner {
    private final Locale locale;
    private final boolean styleFallback;
    private final VBox container;
    private final Label titleLabel;
    private final Label previousValue;
    private final Label detectedValue;
    private final Button acceptBtn;
    private final Tooltip gatedTooltip;
    private String detectedPeerId = "";
    private boolean busy;
    private boolean gated;

    PeerChangeBanner(Locale locale, boolean styleFallback, Consumer<String> onAccept) {
        this.locale = locale == null ? Locale.ENGLISH : locale;
        this.styleFallback = styleFallback;
        Objects.requireNonNull(onAccept, "onAccept");
        gatedTooltip = new Tooltip(t("tip.unsavedConn"));

        Label icon = new Label("⚠");
        style(icon, "cp-section-title");
        icon.setMinWidth(Region.USE_PREF_SIZE);
        titleLabel = wrapped(PanelText.peerChangeTitle(this.locale, ""));
        style(titleLabel, "cp-section-title");
        Label body = wrapped(t("peer.banner.body"));
        VBox heading = new VBox(2, titleLabel, body);
        HBox.setHgrow(heading, Priority.ALWAYS);
        HBox headerRow = new HBox(8, icon, heading);
        headerRow.setAlignment(Pos.TOP_LEFT);

        previousValue = wrapped("");
        detectedValue = wrapped("");
        style(previousValue, "cp-mono");
        style(detectedValue, "cp-mono");
        GridPane peers = new GridPane();
        peers.setHgap(12);
        peers.setVgap(3);
        ColumnConstraints keyCol = new ColumnConstraints();
        keyCol.setMinWidth(Region.USE_PREF_SIZE);
        ColumnConstraints valCol = new ColumnConstraints();
        valCol.setHgrow(Priority.ALWAYS);
        valCol.setFillWidth(true);
        peers.getColumnConstraints().addAll(keyCol, valCol);
        peers.addRow(0, new Label(t("peer.banner.previous")), previousValue);
        peers.addRow(1, new Label(t("peer.banner.detected")), detectedValue);

        Label keyNote = wrapped(t("peer.banner.keyExportNote"));
        style(keyNote, "cp-hint");
        HBox.setHgrow(keyNote, Priority.ALWAYS);
        acceptBtn = new Button(t("btn.acceptPeer"));
        style(acceptBtn, "cp-btn-primary");
        acceptBtn.setMinWidth(Region.USE_PREF_SIZE);
        acceptBtn.setOnAction(e -> {
            if (GuiHelpers.canAcceptPeer(busy, gated, detectedPeerId)) onAccept.accept(detectedPeerId);
        });
        HBox actionRow = new HBox(10, keyNote, acceptBtn);
        actionRow.setAlignment(Pos.CENTER_RIGHT);

        container = new VBox(8, headerRow, peers, actionRow);
        style(container, "cp-notice");
        hide();
    }

    Node node() {
        return container;
    }

    void show(String previousPeerId, String newPeerId, String kuboVersion) {
        detectedPeerId = newPeerId == null ? "" : newPeerId.trim();
        titleLabel.setText(PanelText.peerChangeTitle(locale, kuboVersion));
        previousValue.setText(previousPeerId == null || previousPeerId.isBlank() ? t("peer.unknown") : previousPeerId);
        detectedValue.setText(detectedPeerId.isBlank() ? t("peer.unknown") : detectedPeerId);
        container.setVisible(true);
        container.setManaged(true);
        update();
    }

    void hide() {
        detectedPeerId = "";
        container.setVisible(false);
        container.setManaged(false);
        update();
    }

    void setBusy(boolean busy) {
        this.busy = busy;
        update();
    }

    /** Unsaved connection edits would make "accept" apply to a node other than the one shown. */
    void setGated(boolean gated) {
        this.gated = gated;
        update();
    }

    private void update() {
        acceptBtn.setDisable(!GuiHelpers.canAcceptPeer(busy, gated, detectedPeerId));
        acceptBtn.setTooltip(gated ? gatedTooltip : null);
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
