package chickpkg.ui;

import javafx.geometry.Pos;
import javafx.scene.Node;
import javafx.scene.control.Button;
import javafx.scene.control.Label;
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
 * Pure JavaFX inline warning banner shown inside the Connection & Storage card when the live Kubo
 * node reports a PeerID different from {@code state.lastActivePeerId}. The banner stays hidden and
 * unmanaged until {@link #show(String, String, String)} is called, and never accepts a peer change
 * without an explicit click on "Accept new peer".
 */
final class PeerChangeBanner {
    private final Locale locale;
    private final VBox container;
    private final Label titleLabel;
    private final Label previousValue;
    private final Label detectedValue;
    private final Button acceptBtn;
    private String detectedPeerId = "";
    private boolean busy;

    PeerChangeBanner(Locale locale, Consumer<String> onAccept) {
        this.locale = locale == null ? Locale.ENGLISH : locale;
        Objects.requireNonNull(onAccept, "onAccept");

        Label icon = new Label("\u26A0");
        icon.setStyle("-fx-text-fill: #7c5800; -fx-font-weight: bold; -fx-font-size: 1.15em;");
        icon.setMinWidth(Region.USE_PREF_SIZE);

        titleLabel = new Label(PanelText.peerChangeTitle(this.locale, ""));
        titleLabel.getStyleClass().add("cp-peer-banner-title");
        titleLabel.setWrapText(true);
        titleLabel.setMinHeight(Region.USE_PREF_SIZE);

        Label subtitle = new Label(t("peer.banner.body"));
        subtitle.getStyleClass().add("cp-peer-banner-sub");
        subtitle.setWrapText(true);
        subtitle.setMinHeight(Region.USE_PREF_SIZE);

        VBox headingText = new VBox(2, titleLabel, subtitle);
        HBox.setHgrow(headingText, Priority.ALWAYS);
        HBox headerRow = new HBox(8, icon, headingText);
        headerRow.setAlignment(Pos.TOP_LEFT);

        Label prevKey = new Label(t("peer.banner.previous"));
        prevKey.getStyleClass().add("cp-peer-key");
        prevKey.setMinWidth(Region.USE_PREF_SIZE);

        previousValue = new Label();
        previousValue.getStyleClass().add("cp-peer-val");
        previousValue.setWrapText(true);
        previousValue.setMinHeight(Region.USE_PREF_SIZE);

        Label detKey = new Label(t("peer.banner.detected"));
        detKey.getStyleClass().add("cp-peer-key");
        detKey.setMinWidth(Region.USE_PREF_SIZE);

        detectedValue = new Label();
        detectedValue.getStyleClass().add("cp-peer-val-new");
        detectedValue.setWrapText(true);
        detectedValue.setMinHeight(Region.USE_PREF_SIZE);

        GridPane peerGrid = new GridPane();
        peerGrid.setHgap(12);
        peerGrid.setVgap(3);
        ColumnConstraints keyCol = new ColumnConstraints();
        keyCol.setMinWidth(Region.USE_PREF_SIZE);
        ColumnConstraints valCol = new ColumnConstraints();
        valCol.setHgrow(Priority.ALWAYS);
        valCol.setFillWidth(true);
        peerGrid.getColumnConstraints().addAll(keyCol, valCol);
        peerGrid.add(prevKey, 0, 0);
        peerGrid.add(previousValue, 1, 0);
        peerGrid.add(detKey, 0, 1);
        peerGrid.add(detectedValue, 1, 1);
        peerGrid.getStyleClass().add("cp-peer-box");

        Label keyNote = new Label(t("peer.banner.keyExportNote"));
        keyNote.getStyleClass().add("cp-peer-banner-sub");
        keyNote.setWrapText(true);
        keyNote.setMinHeight(Region.USE_PREF_SIZE);

        acceptBtn = new Button(t("btn.acceptPeer"));
        acceptBtn.getStyleClass().add("cp-btn-primary");
        acceptBtn.setMinWidth(Region.USE_PREF_SIZE);
        acceptBtn.setOnAction(e -> {
            if (!busy && !detectedPeerId.isBlank()) {
                onAccept.accept(detectedPeerId);
            }
        });

        Region spacer = new Region();
        HBox.setHgrow(spacer, Priority.ALWAYS);
        HBox actionRow = new HBox(10, spacer, keyNote, acceptBtn);
        actionRow.setAlignment(Pos.CENTER_RIGHT);

        container = new VBox(8, headerRow, peerGrid, actionRow);
        container.getStyleClass().add("cp-peer-banner");
        hide();
    }

    Node node() {
        return container;
    }

    void show(String previousPeerId, String newPeerId, String kuboVersion) {
        this.detectedPeerId = newPeerId == null ? "" : newPeerId.trim();
        titleLabel.setText(PanelText.peerChangeTitle(locale, kuboVersion));
        previousValue.setText(previousPeerId == null || previousPeerId.isBlank()
                ? t("peer.unknown") : previousPeerId);
        detectedValue.setText(detectedPeerId.isBlank() ? t("peer.unknown") : detectedPeerId);
        container.setVisible(true);
        container.setManaged(true);
        applyBusy();
    }

    void hide() {
        this.detectedPeerId = "";
        container.setVisible(false);
        container.setManaged(false);
        applyBusy();
    }

    void setBusy(boolean busy) {
        this.busy = busy;
        applyBusy();
    }

    boolean isShown() {
        return container.isVisible();
    }

    private void applyBusy() {
        acceptBtn.setDisable(busy || detectedPeerId.isBlank());
    }

    private String t(String key) {
        return PanelText.t(locale, key);
    }
}
