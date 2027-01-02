package chickpkg.ui;

import chickpkg.crypto.ChickPkgKeyStore;
import chickpkg.crypto.KeyScope;
import chickpkg.crypto.PackageSigner;
import chickpkg.crypto.PublisherProfileMeta;
import chickpkg.ipfs.KuboClient;
import chickpkg.ipfs.PathSafety;
import chickpkg.pkg.BgaClassifier;
import chickpkg.pkg.ChickPkgConfig;
import chickpkg.pkg.ChickPkgConfig.Seeding;
import chickpkg.pkg.PackagePublisher;
import chickpkg.pkg.PackageService;
import chickpkg.pkg.WalUpdater;
import chickpkg.ui.PublishFlowModel.PublishedInfo;
import chickpkg.util.DebugLog;
import javafx.application.Platform;
import javafx.beans.property.SimpleStringProperty;
import javafx.geometry.HPos;
import javafx.geometry.Insets;
import javafx.geometry.Orientation;
import javafx.geometry.Pos;
import javafx.geometry.VPos;
import javafx.scene.Node;
import javafx.scene.Parent;
import javafx.scene.Scene;
import javafx.scene.control.*;
import javafx.scene.input.Clipboard;
import javafx.scene.input.ClipboardContent;
import javafx.scene.input.KeyCode;
import javafx.scene.input.KeyCodeCombination;
import javafx.scene.input.KeyCombination;
import javafx.scene.layout.*;
import javafx.stage.DirectoryChooser;
import javafx.stage.Stage;
import javafx.stage.Window;
import javafx.util.StringConverter;

import java.io.File;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.util.*;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.function.BiConsumer;
import java.util.function.Consumer;
import java.util.regex.Pattern;

/**
 * Standalone JavaFX 17 settings and publishing window launched via {@code --gui}.
 * Opening the window reads only local config, state and keystore files;
 * Kubo is contacted only from explicit user actions on one serialized background worker.
 */
public final class ChickPkgGui {
    private static final double LABEL_WIDTH = 102;
    private static final Pattern PACKAGE_ID_PATTERN = Pattern.compile("[a-z0-9][a-z0-9-]{0,63}");

    private Locale locale = Locale.ENGLISH;
    private Path dataDir;
    private Path gameRoot;
    private ExecutorService worker;
    private volatile boolean disposed;
    private volatile KuboClient.CancellationToken running;
    private boolean styleFallback;
    private boolean populating;
    private boolean initialLoaded;
    private boolean connectionDirty;
    private String lastSubmittedSaveFolder;
    private long editGeneration;
    private long checkGeneration;
    private boolean peerChangedUnconfirmed;
    private int busy;
    private final List<Control> actions = new ArrayList<>();
    private final List<Control> configInputs = new ArrayList<>();
    private Button syncBtn, unpinBtn, removeBtn, detachMfsBtn, copyRowBtn, importKeyBtn, publishBtn;
    private Button publishCopyBtn, publishAddSubBtn;
    private Tooltip unsavedTooltip, unpinTooltip, removeTooltip, detachMfsTooltip;
    private Label statusLabel;

    private Local local;
    private PackageService.ReconcileReport report;
    private final PublishFlowModel publishFlow = new PublishFlowModel();
    private final Set<String> expanded = new HashSet<>();
    /** Optimistic-concurrency token and form snapshot captured when chick-pkg.toml was last scanned or saved. */
    private String loadedSourceSha256 = "";
    private FormSnapshot loadedFormSnapshot;
    private boolean loadedExists;

    private VBox root;
    private Label badge;
    private TextField rpcField, tokenField, saveField;
    private Button saveBrowse;
    private HBox recoveryBar, dirtyBar;
    private Label summaryLabel, legacyHint, policyHint;
    private PeerChangeBanner peerChangeBanner;
    private DriftActionBar driftActionBar;
    private PublishBanner publishBanner;
    private TreeView<PackageTreeRow> tree;
    private TextField addName, addSource;
    private ComboBox<ChickPkgConfig.SubscriptionMode> addMode;
    private ComboBox<Seeding> seedingBox;
    private CheckBox bgaBox, preserveBox, debugBox;
    private TextField folderField, idField, nameField, versionField, eventField, cidField;
    private TextArea authorsArea;
    private CheckBox stagefileBox, absorbNestedBox, keepBox, ipnsBox;
    private ComboBox<PublisherProfileMeta> publisherKeyBox, ipnsKeyBox;

    /** Snapshot of local files; collected off the JavaFX thread (public key metadata only). */
    private record Local(ChickPkgConfig cfg, String rpcUrl, ChickPkgConfig.State state,
            List<PublisherProfileMeta> keys, Path ipfsRoot, Set<String> installedDirs, boolean recoveryPending) {}

    private record PublishRequest(String folder, String publisherKeyId, String ipnsKeyId,
            String ipnsKeyName, boolean keep, boolean ipns) {}

    /** A committed publication; a failed post-commit local refresh is only a warning (see {@code refresh}). */
    private record PublishOutcome(PackagePublisher.PublishResult result, GuiHelpers.SyncRefresh<Local> refresh,
            Throwable ipnsError, PackagePublisher.PublishOutcomeReason reason) {}

    /** A committed sync plus its follow-up check (state and check error are in {@link SyncJob#flow}). */
    private record SyncOutcome(List<PackageService.SyncSummary> results, PackageService.ReconcileReport report,
            GuiHelpers.SyncRefresh<Local> refresh) {}

    /** One sync run shown as a banner row; Retry starts a new run for the same target. */
    private static final class SyncJob {
        final String target;
        final String displayName;
        final SyncFlowModel flow = new SyncFlowModel();
        volatile KuboClient.CancellationToken token;
        volatile boolean cancelRequested;

        SyncJob(String target, String displayName) {
            this.target = target;
            this.displayName = displayName;
        }
    }

    private record RecoveryImportRequest(String code, char[] passphrase) {}

    /** Metadata form values compared against what was last loaded from or saved to chick-pkg.toml. */
    private record FormSnapshot(String folder, String id, String name, String version, List<String> authors,
            String event, boolean stagefile, boolean absorbNested) {}

    /** One publish attempt shown as a banner row; retries reuse the same job and row. */
    private static final class PublishJob {
        final PublishRequest req;
        final String displayName;
        PublishBanner.Row row;
        PublishedInfo result;
        volatile KuboClient.CancellationToken token;
        volatile boolean cancelRequested;

        PublishJob(PublishRequest req, String displayName) {
            this.req = req;
            this.displayName = displayName;
        }
    }

    private interface Job<T> { T run(KuboClient.CancellationToken token) throws Exception; }

    public ChickPkgGui() {}

    /** Starts the JavaFX runtime and shows the standalone settings window; {@code localeTag} is {@code --locale}. */
    public static void launch(Path dataDir, Path gameRoot, String localeTag) {
        Path resolvedData = dataDir == null ? ChickPkgConfig.defaultDataDir() : dataDir.toAbsolutePath().normalize();
        Path resolvedGame = gameRoot == null ? Path.of("").toAbsolutePath().normalize()
                : gameRoot.toAbsolutePath().normalize();
        Locale loc = LocaleResolver.forProcess(localeTag, resolvedData, resolvedGame).resolve();
        Platform.startup(() -> {
            Platform.setImplicitExit(true);
            ChickPkgGui gui = new ChickPkgGui();
            Parent view = gui.createWindowRoot(resolvedData, resolvedGame, loc);
            Stage stage = new Stage();
            stage.setTitle(PanelText.t(loc, "win.title"));
            stage.setMinWidth(660);
            stage.setMinHeight(520);
            stage.setScene(new Scene(view, 780, 720));
            stage.setOnCloseRequest(event -> {
                if (!gui.confirmClose(stage)) {
                    event.consume();
                }
            });
            stage.setOnHidden(event -> gui.dispose());
            stage.show();
        });
    }

    /** Builds the 4-card scrollable pane plus bottom status/Save/Close bar. */
    public Parent createWindowRoot(Path dataDir, Path gameRoot, Locale locale) {
        this.locale = locale == null ? Locale.ENGLISH : locale;
        this.dataDir = dataDir == null ? ChickPkgConfig.defaultDataDir() : dataDir.toAbsolutePath().normalize();
        this.gameRoot = gameRoot == null ? Path.of("").toAbsolutePath().normalize()
                : gameRoot.toAbsolutePath().normalize();
        worker = Executors.newSingleThreadExecutor(r -> {
            Thread t = new Thread(r, "chick-pkg-gui");
            t.setDaemon(true);
            return t;
        });
        // Decide the fallback before building cards, so style() and the banners apply inline styles when needed.
        BorderPane frame = new BorderPane();
        try {
            frame.getStylesheets().add(PanelText.stylesheetDataUrl());
        } catch (RuntimeException e) {
            styleFallback = true;
        }
        unsavedTooltip = new Tooltip(t("tip.unsavedConn"));
        root = new VBox(12);
        root.setPadding(new Insets(10));
        root.getChildren().addAll(connectionCard(), subscriptionsCard(), policyCard(), publishCard());
        VBox.setVgrow(root.getChildren().get(1), Priority.ALWAYS);

        ScrollPane scroll = new ScrollPane(root);
        scroll.setFitToWidth(true);
        scroll.setHbarPolicy(ScrollPane.ScrollBarPolicy.NEVER);
        scroll.setStyle("-fx-background-color: transparent; -fx-border-color: transparent;");

        debugBox = new CheckBox(t("chk.debug"));
        debugBox.setTooltip(new Tooltip(t("tip.debug", this.dataDir.resolve("debug.log"))));
        debugBox.selectedProperty().addListener((o, a, b) -> autoSaveDebugLog());
        configInputs.add(debugBox);
        debugBox.setMinWidth(Region.USE_PREF_SIZE);
        statusLabel = new Label();
        style(statusLabel, "cp-hint");
        statusLabel.setWrapText(true);
        statusLabel.setMinHeight(Region.USE_PREF_SIZE);
        statusLabel.setMaxWidth(Double.MAX_VALUE);
        statusLabel.setVisible(false);
        statusLabel.setManaged(false);
        statusLabel.textProperty().addListener((o, a, text) -> {
            boolean has = text != null && !text.isBlank();
            statusLabel.setVisible(has);
            statusLabel.setManaged(has);
        });
        Button closeBtn = new Button(t("btn.close"));
        closeBtn.setMinWidth(Region.USE_PREF_SIZE);
        closeBtn.setOnAction(e -> {
            Window w = window();
            if (w instanceof Stage s && confirmClose(s)) {
                s.close();
            }
        });
        // Row 1: status text (variable height, zero when blank). Row 2: controls that are never crushed.
        HBox controls = new HBox(8, debugBox, spacer(), closeBtn);
        controls.setAlignment(Pos.CENTER_LEFT);
        VBox footer = new VBox(6, statusLabel, controls);
        footer.setPadding(new Insets(8, 12, 10, 12));
        VBox bottom = new VBox(new Separator(), footer);

        frame.setCenter(scroll);
        frame.setTop(recoveryBar());
        frame.setBottom(bottom);

        configInputs.forEach(c -> c.setDisable(true));
        updateConnectionDirtyUi();
        updatePublishResultButtons();
        reloadLocal(true);
        return frame;
    }

    private boolean confirmClose(Window owner) {
        if (!initialLoaded) return true;
        if (busy > 0) {
            ButtonType close = new ButtonType(t("btn.close"), ButtonBar.ButtonData.YES);
            ButtonType cancel = ButtonType.CANCEL;
            var alert = new Alert(Alert.AlertType.CONFIRMATION, t("dlg.busyClose"), close, cancel);
            alert.initOwner(owner);
            alert.setHeaderText(null);
            return alert.showAndWait().orElse(cancel) == close;
        }
        if (!connectionDirty) return true;
        ButtonType save = new ButtonType(t("btn.save"), ButtonBar.ButtonData.YES);
        ButtonType dontSave = new ButtonType(t("btn.dontSave"), ButtonBar.ButtonData.NO);
        ButtonType cancel = new ButtonType(t("btn.cancel"), ButtonBar.ButtonData.CANCEL_CLOSE);
        var alert = new Alert(Alert.AlertType.CONFIRMATION, t("dlg.unsavedConn"), save, dontSave, cancel);
        alert.initOwner(owner);
        alert.setHeaderText(null);
        ButtonType choice = alert.showAndWait().orElse(cancel);
        if (choice == dontSave) return true;
        if (choice != save) return false;
        // config.toml is saved under the data lock (which may back off and sleep): never on the FX thread.
        // The window stays open now and closes from the completion callback once the save succeeded.
        saveConnection(() -> {
            if (owner instanceof Stage stage) stage.close();
            else if (owner != null) owner.hide();
        });
        return false;
    }

    public void dispose() {
        DebugLog.log("gui.dispose", "connectionDirty=" + connectionDirty);
        disposed = true;
        var token = running;
        if (token != null) token.cancel();
        if (worker != null) {
            worker.shutdownNow();
            try {
                worker.awaitTermination(1500, TimeUnit.MILLISECONDS);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        }
    }

    // ---- Card 1: connection & storage ----

    private Node connectionCard() {
        badge = new Label(t("badge.unchecked"));
        style(badge, "cp-badge");
        Button check = action(t("btn.check"), this::checkKubo);
        rpcField = new TextField();
        tokenField = new TextField();
        saveField = new TextField();
        rpcField.textProperty().addListener((o, a, b) -> connectionEdited());
        tokenField.textProperty().addListener((o, a, b) -> connectionEdited());
        saveField.setOnAction(e -> autoSaveSaveFolder());
        saveField.focusedProperty().addListener((o, was, isNow) -> {
            if (was && !isNow) autoSaveSaveFolder();
        });
        Button browse = new Button(t("btn.browse"));
        browse.setOnAction(e -> {
            String before = saveField.getText();
            chooseDirectory(saveField, local == null ? gameRoot : local.ipfsRoot());
            if (!Objects.equals(before, saveField.getText())) autoSaveSaveFolder();
        });
        saveBrowse = browse;
        configInputs.addAll(List.of(rpcField, tokenField, saveField, browse));
        HBox saveRow = new HBox(6, saveField, browse);
        HBox.setHgrow(saveField, Priority.ALWAYS);
        GridPane grid = grid();
        addRow(grid, 0, t("lbl.rpc"), rpcField);
        addRow(grid, 1, t("lbl.token"), tokenField);
        addRow(grid, 2, t("lbl.save"), saveRow);

        Label dirtyText = new Label(t("conn.dirtyBar"));
        dirtyText.setWrapText(true);
        dirtyText.setMinHeight(Region.USE_PREF_SIZE);
        dirtyText.setMaxWidth(Double.MAX_VALUE);
        HBox.setHgrow(dirtyText, Priority.ALWAYS);
        Button revert = action(t("btn.revert"), this::revertConnection);
        revert.setMinWidth(Region.USE_PREF_SIZE);
        Button save = action(t("btn.save"), () -> saveConnection(null));
        save.setMinWidth(Region.USE_PREF_SIZE);
        style(save, "cp-btn-primary");
        dirtyBar = new HBox(8, dirtyText, revert, save);
        dirtyBar.setAlignment(Pos.CENTER_LEFT);
        style(dirtyBar, "cp-notice");
        dirtyBar.setVisible(false);
        dirtyBar.setManaged(false);

        peerChangeBanner = new PeerChangeBanner(locale, styleFallback, this::acceptNewPeer);
        return card(header(t("title.conn"), badge, check), grid, dirtyBar, peerChangeBanner.node());
    }

    // ---- Card 2: subscriptions & packages ----

    private Node subscriptionsCard() {
        summaryLabel = new Label();
        style(summaryLabel, "cp-hint");
        syncBtn = action(t("btn.sync"), this::syncNow);
        unpinBtn = action(t("btn.unpin"), this::unpinSelected);
        unpinTooltip = new Tooltip(t("tip.unpin"));
        removeBtn = action(t("btn.remove"), this::removeSelected);
        removeTooltip = new Tooltip(t("tip.remove"));
        detachMfsBtn = action(t("btn.detachMfs"), this::detachMfsSelected);
        detachMfsTooltip = new Tooltip(t("tip.detachMfs"));
        copyRowBtn = new Button(t("btn.copy"));
        copyRowBtn.setTooltip(new Tooltip(t("tip.copyRow")));
        copyRowBtn.setDisable(true);
        copyRowBtn.setOnAction(e -> copySelectedRow());
        HBox toolbar = new HBox(6, syncBtn, unpinBtn, detachMfsBtn, copyRowBtn, new Separator(Orientation.VERTICAL), removeBtn);
        toolbar.setAlignment(Pos.CENTER_LEFT);

        // Shared operation banner: sync and publish runs with progress, Cancel and recovery actions.
        publishBanner = new PublishBanner(
                locale,
                this::cancelOperation,
                this::retryIpnsOnly,
                row -> {
                    if (row.tag() instanceof PublishJob job && job.result != null) copyShareAddress(job.result);
                },
                row -> {
                    if (row.tag() instanceof PublishJob job) addPublishedSubscription(job.result);
                },
                this::retryOperation);

        legacyHint = new Label(t("hint.legacy"));
        legacyHint.setWrapText(true);
        style(legacyHint, "cp-hint");
        legacyHint.setVisible(false);
        legacyHint.setManaged(false);

        driftActionBar = new DriftActionBar(locale, styleFallback,
                this::repinSelected, this::detachMfsSelected, this::retryPublishedIpnsSelected,
                this::importPackKeySelected, this::openKeyManagerDialog);

        tree = new TreeView<>();
        tree.setShowRoot(false);
        tree.setPrefHeight(220);
        tree.getSelectionModel().selectedItemProperty().addListener((o, a, b) -> updateSelectionButtons());
        KeyCombination shortcutCopy = new KeyCodeCombination(KeyCode.C, KeyCombination.SHORTCUT_DOWN);
        tree.setOnKeyPressed(e -> {
            if (shortcutCopy.match(e) || (e.isControlDown() && e.getCode() == KeyCode.C)) {
                copySelectedRow();
                e.consume();
            }
        });
        tree.setCellFactory(tv -> createTreeCell());
        VBox.setVgrow(tree, Priority.ALWAYS);

        addName = new TextField();
        addName.setPromptText(t("lbl.name"));
        addName.setPrefWidth(140);
        addSource = new TextField();
        addSource.setPromptText(t("lbl.source"));
        HBox.setHgrow(addSource, Priority.ALWAYS);
        addMode = new ComboBox<>();
        addMode.getItems().setAll(ChickPkgConfig.SubscriptionMode.values());
        addMode.setValue(GuiHelpers.defaultAddSubscriptionMode());
        addMode.setConverter(new StringConverter<>() {
            @Override public String toString(ChickPkgConfig.SubscriptionMode m) { return PanelText.modeLabel(locale, m); }
            @Override public ChickPkgConfig.SubscriptionMode fromString(String s) { return null; }
        });
        addMode.setTooltip(new Tooltip(t("tip.mode")));
        addMode.setMinWidth(Region.USE_PREF_SIZE);
        Button add = action(t("btn.add"), this::addSubscription);
        HBox addBar = new HBox(6, addName, addSource, addMode, add);
        addBar.setAlignment(Pos.CENTER_LEFT);

        return card(header(t("title.subs"), summaryLabel), toolbar, publishBanner.node(), legacyHint,
                driftActionBar.node(), tree, addBar);
    }

    // ---- Card 3: policy ----

    private Node policyCard() {
        policyHint = new Label();
        style(policyHint, "cp-hint");
        seedingBox = new ComboBox<>();
        seedingBox.getItems().setAll(Seeding.values());
        seedingBox.setValue(Seeding.none);
        seedingBox.setConverter(new StringConverter<>() {
            @Override public String toString(Seeding s) { return s == null ? "" : PanelText.seedingLabel(locale, s); }
            @Override public Seeding fromString(String s) { return null; }
        });
        seedingBox.valueProperty().addListener((o, oldVal, newVal) -> autoSavePolicy(oldVal, newVal, true));
        bgaBox = new CheckBox(t("chk.bga"));
        preserveBox = new CheckBox(t("chk.preserve"));
        bgaBox.selectedProperty().addListener((o, a, b) -> autoSavePolicy(null, null, true));
        preserveBox.selectedProperty().addListener((o, a, b) -> autoSavePolicy(null, null, false));
        configInputs.addAll(List.of(seedingBox, bgaBox, preserveBox));
        updatePolicyHint();
        GridPane grid = grid();
        addRow(grid, 0, t("lbl.seeding"), seedingBox);
        HBox checks = new HBox(16, bgaBox, preserveBox);
        checks.setAlignment(Pos.CENTER_LEFT);
        grid.add(checks, 1, 1);
        return card(header(t("title.policy"), policyHint), grid);
    }

    private void updatePolicyHint() {
        Seeding s = seedingBox.getValue() == null ? Seeding.none : seedingBox.getValue();
        policyHint.setText(PanelText.seedingHint(locale, s, bgaBox.isSelected()));
    }

    // ---- Card 4: publish ----

    private Node publishCard() {
        folderField = new TextField();
        // Switching packages must never leave another folder's CID offered for Copy / Add to subscriptions.
        folderField.textProperty().addListener((o, a, b) -> {
            if (publishFlow.folderSelected(b)) showPublishResult();
        });
        Button browse = new Button(t("btn.browse"));
        browse.setOnAction(e -> chooseDirectory(folderField, gameRoot));
        Button scan = action(t("btn.scan"), this::scanFolder);
        HBox folderRow = new HBox(6, folderField, browse, scan);
        HBox.setHgrow(folderField, Priority.ALWAYS);
        idField = new TextField();
        idField.textProperty().addListener((o, a, b) -> refreshIpnsKeyChoices(null));
        nameField = new TextField();
        versionField = new TextField();
        versionField.setPrefWidth(155);
        versionField.setMaxWidth(155);
        authorsArea = new TextArea();
        authorsArea.setPrefRowCount(2);
        authorsArea.setWrapText(false);
        authorsArea.setPromptText(t("prompt.authors"));
        eventField = new TextField();
        stagefileBox = new CheckBox(t("chk.stagefile"));
        stagefileBox.setSelected(true);
        absorbNestedBox = new CheckBox(t("chk.absorb"));
        absorbNestedBox.setTooltip(new Tooltip(t("tip.absorb")));
        Button saveToml = action(t("btn.saveToml"), this::saveToml);
        HBox metaActions = new HBox(12, stagefileBox, absorbNestedBox, spacer(), saveToml);
        metaActions.setAlignment(Pos.CENTER_LEFT);
        GridPane step1 = grid();
        addRow(step1, 0, t("lbl.folder"), folderRow);
        addRow(step1, 1, t("lbl.id"), idField);
        addRow(step1, 2, t("lbl.name"), nameField);
        addRow(step1, 3, t("lbl.version"), versionField);
        addRow(step1, 4, t("lbl.authors"), authorsArea);
        GridPane.setValignment(step1.getChildren().get(step1.getChildren().size() - 2), VPos.TOP);
        addRow(step1, 5, t("lbl.event"), eventField);
        step1.add(metaActions, 1, 6);

        publisherKeyBox = profileComboBox();
        Button newPublisherKeyBtn = action(t("btn.newPublisherKey"), this::newPublisherKey);
        newPublisherKeyBtn.setMinWidth(Region.USE_PREF_SIZE);
        Button manageKeysBtn = action(t("btn.manageKeys"), this::openKeyManagerDialog);
        manageKeysBtn.setMinWidth(Region.USE_PREF_SIZE);
        HBox publisherKeyRow = new HBox(6, publisherKeyBox, newPublisherKeyBtn, manageKeysBtn);
        publisherKeyRow.setAlignment(Pos.CENTER_LEFT);
        HBox.setHgrow(publisherKeyBox, Priority.ALWAYS);
        Label publisherKeyHint = new Label(t("hint.publisherKey"));
        style(publisherKeyHint, "cp-hint");
        publisherKeyHint.setWrapText(true);
        VBox publisherSection = new VBox(4, new Label(t("lbl.publisherKey")), publisherKeyRow, publisherKeyHint);

        keepBox = new CheckBox(t("chk.keep"));
        keepBox.setSelected(true);
        ipnsBox = new CheckBox(t("chk.ipns"));
        publishBtn = action(t("btn.publish"), this::publish);
        publishBtn.setMinWidth(Region.USE_PREF_SIZE);
        HBox publishRow = new HBox(12, keepBox, ipnsBox, spacer(), publishBtn);
        publishRow.setAlignment(Pos.CENTER_LEFT);

        ipnsKeyBox = profileComboBox();
        Button newPackIpnsKeyBtn = action(t("btn.newPackIpnsKey"), this::newPackIpnsKey);
        newPackIpnsKeyBtn.setMinWidth(Region.USE_PREF_SIZE);
        importKeyBtn = action(t("btn.importKey"), this::importKey);
        importKeyBtn.setMinWidth(Region.USE_PREF_SIZE);
        HBox ipnsKeyRow = new HBox(6, ipnsKeyBox, newPackIpnsKeyBtn, importKeyBtn);
        ipnsKeyRow.setAlignment(Pos.CENTER_LEFT);
        HBox.setHgrow(ipnsKeyBox, Priority.ALWAYS);
        Label ipnsKeyHint = new Label(t("hint.packIpnsKey"));
        style(ipnsKeyHint, "cp-hint");
        ipnsKeyHint.setWrapText(true);
        VBox ipnsSection = new VBox(4, new Label(t("lbl.packIpnsKey")), ipnsKeyRow, ipnsKeyHint);
        ipnsSection.visibleProperty().bind(ipnsBox.selectedProperty());
        ipnsSection.managedProperty().bind(ipnsBox.selectedProperty());

        VBox step2 = new VBox(8, publisherSection, publishRow, ipnsSection);

        cidField = new TextField();
        cidField.setEditable(false);
        publishCopyBtn = new Button(t("btn.copy"));
        publishCopyBtn.setMinWidth(Region.USE_PREF_SIZE);
        publishCopyBtn.setOnAction(e -> copyShareAddress(publishFlow.lastPublish()));
        publishAddSubBtn = action(t("btn.addSub"), () -> addPublishedSubscription(publishFlow.lastPublish()));
        HBox cidRow = new HBox(6, cidField, publishCopyBtn, publishAddSubBtn);
        HBox.setHgrow(cidField, Priority.ALWAYS);
        GridPane step3 = grid();
        addRow(step3, 0, t("lbl.cid"), cidRow);

        VBox content = new VBox(8, stepTitle("step.source"), step1, new Separator(),
                stepTitle("step.sign"), step2, new Separator(), stepTitle("step.result"), step3);
        TitledPane pane = new TitledPane(t("title.publish"), content);
        pane.setExpanded(false);
        pane.setAnimated(false);
        return pane;
    }

    // ---- interrupted transaction recovery ----

    /** Hidden until a pending tx.journal is seen; recovery runs only when the user asks for it. */
    private Node recoveryBar() {
        Label text = new Label(t("rec.banner"));
        text.setWrapText(true);
        text.setMaxWidth(Double.MAX_VALUE);
        HBox.setHgrow(text, Priority.ALWAYS);
        Button recover = action(t("btn.recoverNow"), this::recoverNow);
        recover.setMinWidth(Region.USE_PREF_SIZE);
        recoveryBar = new HBox(8, text, recover);
        recoveryBar.setAlignment(Pos.CENTER_LEFT);
        recoveryBar.setPadding(new Insets(8, 12, 8, 12));
        style(recoveryBar, "cp-recovery");
        recoveryBar.setVisible(false);
        recoveryBar.setManaged(false);
        return recoveryBar;
    }

    /** Changing ipfs_root while a journal is pending would strand the recovery, so the save folder is locked. */
    private void updateRecoveryUi() {
        boolean pending = local != null && local.recoveryPending();
        recoveryBar.setVisible(pending);
        recoveryBar.setManaged(pending);
        if (initialLoaded) {
            saveField.setDisable(pending);
            saveBrowse.setDisable(pending);
        }
    }

    /** Offline journal recovery under the data lock on the background worker; Kubo is not contacted. */
    private void recoverNow() {
        long t0 = DebugLog.isEnabled() ? System.nanoTime() : 0L;
        submit(t("st.recovering"), token -> {
            try (var lock = ChickPkgConfig.acquireDataLock(dataDir)) {
                var cfg = ChickPkgConfig.load(dataDir);
                boolean recovered = new WalUpdater(dataDir, cfg.resolveIpfsRoot(gameRoot), null).recoverIfNeeded();
                DebugLog.logElapsed("gui.recover", t0, "recovered=" + recovered);
            }
            return readLocal();
        }, loaded -> {
            applyLocal(loaded, false);
            status(t("st.recovered"));
        }, err -> {
            status(t("st.error", PanelText.message(err)));
            reloadLocal(false);
        });
    }

    // ---- local state ----

    /** Strictly read-only: no RPC, no data lock, no recovery. */
    private Local readLocal() throws IOException {
        var cfg = ChickPkgConfig.load(dataDir);
        var state = ChickPkgConfig.State.load(dataDir);
        List<PublisherProfileMeta> keys = ChickPkgKeyStore.listProfiles(dataDir);
        @SuppressWarnings("unchecked")
        var kubo = (Map<String, Object>) cfg.toMap(null).get("kubo");
        Path ipfsRoot = cfg.resolveIpfsRoot(gameRoot);
        Set<String> installed = new HashSet<>();
        for (var sub : cfg.subscriptions) {
            var rec = state.packages.get(sub.id());
            String name = rec == null || rec.name == null ? sub.name() : rec.name;
            try {
                if (Files.isDirectory(PathSafety.resolveContained(ipfsRoot, name), LinkOption.NOFOLLOW_LINKS))
                    installed.add(sub.id());
            } catch (IOException ignored) {
                // An unsafe name is reported as missing.
            }
        }
        return new Local(cfg, Objects.toString(kubo.get("rpc_url"), ""), state, keys, ipfsRoot, installed,
                ChickPkgConfig.hasPendingJournal(dataDir));
    }

    private void reloadLocal(boolean fields) {
        submit(null, token -> readLocal(), loaded -> applyLocal(loaded, fields));
    }

    private void applyLocal(Local loaded, boolean fields) {
        local = loaded;
        if (fields && (!initialLoaded || !connectionDirty)) {
            populating = true;
            try {
                var cfg = loaded.cfg();
                rpcField.setText(loaded.rpcUrl());
                rpcField.setPromptText(cfg.kuboEndpoint);
                tokenField.setText(cfg.authTokenEnv);
                saveField.setText(cfg.ipfsRoot);
                lastSubmittedSaveFolder = cfg.ipfsRoot;
                seedingBox.setValue(cfg.seeding);
                bgaBox.setSelected(cfg.includeBga);
                preserveBox.setSelected(cfg.preserveOrig);
                debugBox.setSelected(cfg.debugLog);
                DebugLog.configure(dataDir, "gui", cfg.debugLog);
                updatePolicyHint();
            } finally {
                populating = false;
            }
            if (!initialLoaded) {
                initialLoaded = true;
                configInputs.forEach(c -> c.setDisable(false));
            }
        }
        updateRecoveryUi();
        refreshKeyCombos(null, null);
        rebuildTree();
    }

    private ComboBox<PublisherProfileMeta> profileComboBox() {
        var box = new ComboBox<PublisherProfileMeta>();
        box.setMaxWidth(Double.MAX_VALUE);
        box.setMinWidth(140);
        box.setConverter(new StringConverter<>() {
            @Override public String toString(PublisherProfileMeta meta) {
                return meta == null ? "" : meta.displayName();
            }
            @Override public PublisherProfileMeta fromString(String s) { return null; }
        });
        box.setCellFactory(lv -> profileCell());
        box.setButtonCell(profileCell());
        return box;
    }

    private static ListCell<PublisherProfileMeta> profileCell() {
        return new ListCell<>() {
            @Override
            protected void updateItem(PublisherProfileMeta item, boolean empty) {
                super.updateItem(item, empty);
                setText(empty || item == null ? "" : item.displayName());
            }
        };
    }

    private void refreshKeyCombos(String preferPublisherKeyId, String preferIpnsKeyId) {
        if (publisherKeyBox == null || ipnsKeyBox == null) return;
        List<PublisherProfileMeta> all = local == null ? List.of() : local.keys();
        List<PublisherProfileMeta> publishers = all.stream().filter(PublisherProfileMeta::isPublisher).toList();
        String prevPubId = publisherKeyBox.getValue() == null ? null : publisherKeyBox.getValue().keyId();
        String targetPubId = preferPublisherKeyId != null ? preferPublisherKeyId : prevPubId;
        publisherKeyBox.getItems().setAll(publishers);
        PublisherProfileMeta selectedPub = targetPubId == null ? null
                : publishers.stream().filter(p -> p.keyId().equals(targetPubId)).findFirst().orElse(null);
        if (selectedPub == null && !publishers.isEmpty()) selectedPub = publishers.get(0);
        publisherKeyBox.setValue(selectedPub);

        refreshIpnsKeyChoices(preferIpnsKeyId);
    }

    private void refreshIpnsKeyChoices(String preferIpnsKeyId) {
        if (ipnsKeyBox == null) return;
        List<PublisherProfileMeta> all = local == null ? List.of() : local.keys();
        String currentId = idField == null ? "" : idField.getText().trim();
        List<PublisherProfileMeta> matching = all.stream()
                .filter(PublisherProfileMeta::isPackageKey)
                .filter(p -> p.boundPackageId().isBlank()
                        || (!currentId.isEmpty() && p.boundPackageId().equals(currentId)))
                .toList();
        String prevId = ipnsKeyBox.getValue() == null ? null : ipnsKeyBox.getValue().keyId();
        ipnsKeyBox.getItems().setAll(matching);
        PublisherProfileMeta selected = null;
        if (preferIpnsKeyId != null) {
            selected = matching.stream().filter(p -> p.keyId().equals(preferIpnsKeyId)).findFirst().orElse(null);
        }
        if (selected == null && !currentId.isEmpty()) {
            selected = matching.stream().filter(p -> currentId.equals(p.boundPackageId())).findFirst().orElse(null);
        }
        if (selected == null && prevId != null) {
            selected = matching.stream().filter(p -> p.keyId().equals(prevId)).findFirst().orElse(null);
        }
        if (selected == null && !matching.isEmpty()) {
            selected = matching.get(0);
        }
        ipnsKeyBox.setValue(selected);
    }

    private void connectionEdited() {
        if (populating || !initialLoaded) return;
        connectionDirty = true;
        editGeneration++;
        checkGeneration++;
        // The last report still describes the saved endpoint; Kubo actions are gated until the edit is resolved.
        updateConnectionDirtyUi();
    }

    private void autoSaveDebugLog() {
        if (populating || !initialLoaded) return;
        boolean on = debugBox.isSelected();
        Path logPath = dataDir.resolve("debug.log");
        submit(null, token -> {
            if (!on) DebugLog.log("gui.debug_toggle", "enabled=false");
            DebugLog.configure(dataDir, "gui", on);
            if (on) DebugLog.log("gui.debug_toggle", "enabled=true file=" + logPath);
            ChickPkgConfig.update(dataDir, cfg -> cfg.debugLog = on);
            return readLocal();
        }, loaded -> {
            local = loaded;
            status(on ? t("st.debugOn", logPath) : t("st.debugOff"));
        });
    }

    private void autoSavePolicy(Seeding previousSeeding, Seeding nextSeeding, boolean invalidatesCheck) {
        if (populating || !initialLoaded) return;
        updatePolicyHint();
        if (invalidatesCheck) invalidateCheck();
        Seeding seeding = seedingBox.getValue() == null ? Seeding.none : seedingBox.getValue();
        boolean bga = bgaBox.isSelected();
        boolean preserve = preserveBox.isSelected();
        boolean showSyncHint = nextSeeding != null && nextSeeding != Seeding.none && previousSeeding != nextSeeding;
        long t0 = DebugLog.isEnabled() ? System.nanoTime() : 0L;
        submit(null, token -> {
            ChickPkgConfig.update(dataDir, cfg -> {
                cfg.seeding = seeding;
                cfg.includeBga = bga;
                cfg.preserveOrig = preserve;
            });
            DebugLog.logElapsed("gui.policy_saved", t0, "seeding=" + seeding + " bga=" + bga + " preserve=" + preserve);
            return readLocal();
        }, loaded -> {
            local = loaded;
            rebuildTree();
            status(showSyncHint && !loaded.cfg().subscriptions.isEmpty() ? t("st.seedingSyncHint") : t("st.saved"));
        });
    }

    private void invalidateCheck() {
        checkGeneration++;
        report = null;
        updateBadge();
    }

    private void autoSaveSaveFolder() {
        if (populating || !initialLoaded || (local != null && local.recoveryPending())) return;
        String raw = saveField.getText().trim();
        String target = raw.isEmpty() ? ChickPkgConfig.DEFAULT_IPFS_ROOT : raw;
        if (target.equals(lastSubmittedSaveFolder)) return;
        String previous = lastSubmittedSaveFolder;
        long t0 = DebugLog.isEnabled() ? System.nanoTime() : 0L;
        submit(null, token -> {
            ChickPkgConfig.update(dataDir, cfg -> cfg.ipfsRoot = target);
            DebugLog.logElapsed("gui.save_folder", t0, "ipfsRoot=" + target);
            return readLocal();
        }, loaded -> {
            lastSubmittedSaveFolder = target;
            local = loaded;
            invalidateCheck();
            rebuildTree();
            status(t("st.saved"));
        }, err -> {
            populating = true;
            try {
                if (previous != null) saveField.setText(previous);
            } finally {
                populating = false;
            }
            status(t("st.error", PanelText.message(err)));
        });
    }

    private record PendingSave(ChickPkgConfig.Edit edit, long generation) {}

    private ChickPkgConfig.Edit connectionEdit() {
        String rpc = rpcField.getText().trim();
        String token = tokenField.getText().trim();
        return cfg -> {
            cfg.kuboEndpoint = rpc;
            cfg.authTokenEnv = token;
        };
    }

    /** Captures unsaved connection edits (Kubo RPC / Token env) without clearing connectionDirty until verified. */
    private PendingSave pendingEdit() {
        return initialLoaded && connectionDirty ? new PendingSave(connectionEdit(), editGeneration) : null;
    }

    /** Run the close callback only if the saved connection is still current. */
    private void saveConnection(Runnable afterSave) {
        var save = pendingEdit();
        if (save == null) {
            if (afterSave != null) afterSave.run();
            return;
        }
        submit(null, token -> {
            ChickPkgConfig.update(dataDir, save.edit());
            return readLocal();
        }, loaded -> {
            boolean current = editGeneration == save.generation();
            if (current) connectionDirty = false;
            // The saved endpoint may differ from the one the last report describes.
            checkGeneration++;
            report = null;
            applyLocal(loaded, current);
            updateConnectionDirtyUi();
            if (GuiHelpers.connectionCurrent(connectionDirty, save.generation(), editGeneration)) {
                status(t("st.connSaved"));
                if (afterSave != null) afterSave.run();
            } else if (connectionDirty) {
                status(t("tip.unsavedConn"));
            }
        }, err -> status(t("st.error", PanelText.message(err))));
    }

    /** Restores Kubo RPC / Token env from the last loaded config; the last report stays valid for it. */
    private void revertConnection() {
        if (!initialLoaded || local == null) return;
        populating = true;
        try {
            rpcField.setText(local.rpcUrl());
            rpcField.setPromptText(local.cfg().kuboEndpoint);
            tokenField.setText(local.cfg().authTokenEnv);
        } finally {
            populating = false;
        }
        connectionDirty = false;
        editGeneration++;
        updateConnectionDirtyUi();
        status(t("st.connReverted"));
    }

    /** Guard for Kubo-contacting handlers while connection edits are unsaved. */
    private boolean blockIfConnectionDirty() {
        if (!connectionDirty) return false;
        status(t("tip.unsavedConn"));
        return true;
    }

    private void updateConnectionDirtyUi() {
        if (dirtyBar != null) {
            dirtyBar.setVisible(connectionDirty);
            dirtyBar.setManaged(connectionDirty);
        }
        updateBadge();
        updateKuboGating();
    }

    // ---- tree ----

    private void rebuildTree() {
        updateBadge();
        if (local == null) return;
        if (tree.getRoot() != null) rememberExpanded(tree.getRoot());
        var state = local.state();
        var cfg = local.cfg();
        Map<String, PackageService.PackageReconcileEntry> checked = new HashMap<>();
        Map<String, PackageService.PublishedReconcileEntry> checkedPub = new HashMap<>();
        if (report != null) {
            report.packages().forEach(e -> checked.put(e.id(), e));
            report.published().forEach(e -> checkedPub.put(e.id(), e));
        }
        String peerId = report != null && !report.peerId().isBlank() ? report.peerId() : state.lastActivePeerId;
        long checkedAt = report != null ? report.checkedAtEpochMs() : state.lastReconciledEpochMs;
        var peer = state.kuboPeers.get(peerId);
        String unchecked = t("badge.unchecked");

        TreeItem<PackageTreeRow> rootItem = new TreeItem<>(PackageTreeRow.group(""));
        int seedingCount = 0;
        for (var sub : cfg.subscriptions) {
            var rec = state.packages.get(sub.id());
            var entry = checked.get(sub.id());
            var pins = peer == null ? null : peer.packages.get(sub.id());
            boolean seeding = entry != null ? GuiHelpers.isActiveSeeding(entry.seedingState())
                    : pins != null ? !pins.pinnedCid.isBlank() || !pins.directPins.isEmpty()
                    : rec != null && GuiHelpers.isActiveSeeding(rec.seedingState().name());
            if (seeding) seedingCount++;
            List<String> drifts = entry == null ? List.of() : entry.drifts().stream().map(Enum::name).toList();
            String lifecycle = ChickPkgConfig.lifecycleOf(sub, rec).name();
            var item = new TreeItem<>(new PackageTreeRow(PanelText.subscriptionSummary(locale, sub.name(), lifecycle,
                    entry != null, drifts, PanelText.seedingLabel(locale, cfg.seeding)), sub.id(), null));
            BiConsumer<String, String> row = (text, copyValue) -> item.getChildren().add(
                    new TreeItem<>(new PackageTreeRow(text, sub.id(), null, blankToNull(copyValue))));
            row.accept(t("row.source") + ": " + sub.source(), sub.source());
            if (sub.mode() != ChickPkgConfig.SubscriptionMode.full_install)
                row.accept(t("row.mode") + ": " + PanelText.modeLabel(locale, sub.mode()), null);
            String rootCid = rec == null ? ""
                    : (rec.lastCid != null && !rec.lastCid.isBlank() ? rec.lastCid : rec.resolvedCid);
            row.accept(t("row.root") + ": " + (rec == null ? t("none")
                    : PanelText.rootCidLabel(locale, rec.lastCid, rec.resolvedCid, rec.stale,
                            rec.lastSyncEpochMs, rec.resolvedAtEpochMs)), rootCid);
            row.accept(t("row.pin") + ": " + (entry == null ? unchecked
                    : orNone(entry.pinnedCid()) + " (" + PanelText.seedingStateLabel(locale, entry.seedingState()) + ")"),
                    entry == null ? null : entry.pinnedCid());
            String mfsPath = entry != null ? entry.mfsPath() : pins == null ? "" : pins.mfsPath;
            if (cfg.seeding != Seeding.full_pack && mfsPath.isBlank()) {
                row.accept(t("row.mfs") + ": " + t("none"), null);
            } else {
                String recorded = entry != null ? entry.mfsCid() : pins == null ? "" : pins.mfsCid;
                row.accept(t("row.mfs") + ": " + orNone(mfsPath) + " · " + orNone(recorded) + " → "
                        + (entry == null ? unchecked : orNone(entry.actualMfsCid())), mfsPath);
            }
            String name = rec == null || rec.name == null ? sub.name() : rec.name;
            String localStatus = rec == null ? "unsynced"
                    : GuiHelpers.localStatus(sub.mode(), rec.lastCid, rec.resolvedCid, rec.installedScope,
                            entry != null && entry.localDrift(), local.installedDirs().contains(sub.id()));
            Path localPath = local.ipfsRoot().resolve(name);
            row.accept(t("row.local") + ": " + localPath + " · "
                    + PanelText.localStatusLabel(locale, localStatus), localPath.toString());
            row.accept(t("row.peer") + ": " + orNone(peerId) + " · " + t("row.checked") + ": "
                    + PanelText.time(locale, checkedAt), peerId);
            row.accept(t("row.drift") + ": " + (entry == null ? unchecked : PanelText.driftLabels(locale, entry.drifts())), null);
            if (entry != null) details(entry.details(), entry.detailMessages()).forEach(d -> row.accept("· " + d, null));
            item.setExpanded(expanded.contains(key(item.getValue())));
            rootItem.getChildren().add(item);
        }

        if (!state.published.isEmpty()) {
            var group = new TreeItem<>(PackageTreeRow.group(t("grp.published") + " (" + state.published.size() + ")"));
            group.setExpanded(true);
            for (var pub : state.published.values()) {
                var entry = checkedPub.get(pub.id);
                var pins = peer == null ? null : peer.published.get(pub.id);
                List<String> drifts = entry == null ? List.of() : entry.drifts().stream().map(Enum::name).toList();
                var item = new TreeItem<>(new PackageTreeRow(PanelText.subscriptionSummary(locale,
                        pub.name.isBlank() ? pub.id : pub.name, "PUBLISHED", entry != null, drifts, "v" + pub.version),
                        null, pub.id));
                BiConsumer<String, String> row = (text, copyValue) -> item.getChildren().add(
                        new TreeItem<>(new PackageTreeRow(text, null, pub.id, blankToNull(copyValue))));
                row.accept(t("lbl.cid") + ": " + orNone(pub.cid), pub.cid);
                String mfsPath = entry != null ? entry.mfsPath() : pins == null ? "" : pins.mfsPath;
                row.accept(t("row.mfs") + ": " + orNone(mfsPath)
                        + (mfsPath.isBlank() ? "" : " → " + (entry == null ? unchecked : orNone(entry.actualMfsCid()))),
                        mfsPath);
                row.accept(t("row.pin") + ": " + (entry == null ? unchecked : orNone(entry.pinnedCid())),
                        entry == null ? null : entry.pinnedCid());
                if (pub.ipnsPublished || !pub.ipnsId.isBlank()) row.accept("IPNS: " + pub.ipnsId, pub.ipnsId);
                if (entry != null) details(entry.details(), entry.detailMessages()).forEach(d -> row.accept("· " + d, null));
                item.setExpanded(expanded.contains(key(item.getValue())));
                group.getChildren().add(item);
            }
            rootItem.getChildren().add(group);
        }
        tree.setRoot(rootItem);
        summaryLabel.setText(PanelText.summaryLine(locale, cfg.subscriptions.size(), seedingCount, state.published.size()));
        boolean legacy = !state.legacyUnattributed.isEmpty();
        legacyHint.setVisible(legacy);
        legacyHint.setManaged(legacy);
        updateSelectionButtons();
    }

    private void updateSelectionButtons() {
        if (syncBtn == null) return;
        boolean isBusy = busy > 0;
        var row = selected();
        boolean isPublished = row != null && row.publishedId() != null && row.subscriptionId() == null;
        boolean hasTarget = row != null && (row.subscriptionId() != null || row.publishedId() != null);
        boolean isSub = row != null && row.subscriptionId() != null;
        syncBtn.setDisable(GuiHelpers.kuboActionDisabled(isBusy, connectionDirty, !isPublished));
        unpinBtn.setDisable(GuiHelpers.kuboActionDisabled(isBusy, connectionDirty, hasTarget));
        removeBtn.setDisable(GuiHelpers.kuboActionDisabled(isBusy, connectionDirty, isSub));
        detachMfsBtn.setDisable(GuiHelpers.kuboActionDisabled(isBusy, connectionDirty, hasMfsDrift(row)));
        if (copyRowBtn != null) copyRowBtn.setDisable(row == null || !row.hasCopyValue());
        syncBtn.setTooltip(connectionDirty ? unsavedTooltip : null);
        unpinBtn.setTooltip(connectionDirty ? unsavedTooltip : unpinTooltip);
        removeBtn.setTooltip(connectionDirty ? unsavedTooltip : removeTooltip);
        detachMfsBtn.setTooltip(connectionDirty ? unsavedTooltip : detachMfsTooltip);
        if (driftActionBar != null) {
            driftActionBar.update(driftsFor(row), canRetryIpns(row), canImportPackKey(row));
        }
    }

    /** Applies busy + unsaved-connection gating to every Kubo-contacting control. */
    private void updateKuboGating() {
        boolean isBusy = busy > 0;
        updateSelectionButtons();
        for (Button b : new Button[] { importKeyBtn, publishBtn }) {
            if (b == null) continue;
            b.setDisable(GuiHelpers.kuboActionDisabled(isBusy, connectionDirty, true));
            b.setTooltip(connectionDirty ? unsavedTooltip : null);
        }
        if (publishBanner != null) publishBanner.setKuboGated(connectionDirty);
        if (peerChangeBanner != null) peerChangeBanner.setGated(connectionDirty);
        if (driftActionBar != null) driftActionBar.setGated(connectionDirty);
    }

    /** Localized detail lines; the structured list is used only while it still parallels the text list. */
    private List<String> details(List<String> details, List<chickpkg.pkg.LocalizedMessage> messages) {
        if (messages == null || messages.size() != details.size()) return details;
        return messages.stream().map(m -> PanelText.formatMessage(locale, m)).toList();
    }

    private static String blankToNull(String value) {
        return value == null || value.isBlank() ? null : value.trim();
    }

    /** All active drift flags for the selected subscription or published row, never masking concurrent flags. */
    private EnumSet<PackageService.DriftKind> driftsFor(PackageTreeRow row) {
        var out = EnumSet.noneOf(PackageService.DriftKind.class);
        if (report == null || row == null) return out;
        if (row.subscriptionId() != null) {
            report.packages().stream()
                    .filter(e -> e.id().equals(row.subscriptionId()))
                    .findFirst()
                    .ifPresent(e -> out.addAll(e.drifts()));
        } else if (row.publishedId() != null) {
            report.published().stream()
                    .filter(e -> e.id().equals(row.publishedId()))
                    .findFirst()
                    .ifPresent(e -> out.addAll(e.drifts()));
        }
        return out;
    }

    /** Finds the matching package-scope IPNS key for a published package; never returns an offline publisher key. */
    private PublisherProfileMeta findPackKeyForPublished(String publishedId) {
        if (local == null || publishedId == null || publishedId.isBlank()) return null;
        var pub = local.state().published.get(publishedId);
        if (pub == null) return null;
        for (var profile : local.keys()) {
            if (!profile.isPackageKey()) continue;
            if (!pub.ipnsId.isBlank() && pub.ipnsId.equals(profile.ipnsId())) return profile;
            if (!pub.ipnsKeyName.isBlank() && (pub.ipnsKeyName.equals(profile.kuboKeyName())
                    || pub.ipnsKeyName.equals(profile.keyId()))) return profile;
            if (!pub.keyName.isBlank() && (pub.keyName.equals(profile.kuboKeyName())
                    || pub.keyName.equals(profile.keyId()))) return profile;
        }
        return null;
    }

    private boolean canRetryIpns(PackageTreeRow row) {
        if (row == null || row.publishedId() == null || local == null) return false;
        var pub = local.state().published.get(row.publishedId());
        return pub != null && !pub.cid.isBlank() && findPackKeyForPublished(row.publishedId()) != null;
    }

    private boolean canImportPackKey(PackageTreeRow row) {
        return row != null && row.publishedId() != null && findPackKeyForPublished(row.publishedId()) != null;
    }

    private TreeCell<PackageTreeRow> createTreeCell() {
        return new TreeCell<>() {
            private final ContextMenu menu = new ContextMenu();

            @Override
            protected void updateItem(PackageTreeRow item, boolean empty) {
                super.updateItem(item, empty);
                if (empty || item == null) {
                    setText(null);
                    setContextMenu(null);
                    return;
                }
                setText(item.toString());
                menu.setOnShowing(e -> populateCellContextMenu(menu, item));
                setContextMenu(menu);
            }
        };
    }

    private void populateCellContextMenu(ContextMenu menu, PackageTreeRow row) {
        menu.getItems().clear();
        if (row == null) return;
        MenuItem copyItem = new MenuItem(t("btn.copy"));
        copyItem.setDisable(!row.hasCopyValue());
        copyItem.setOnAction(e -> copyRow(row));
        menu.getItems().add(copyItem);

        var drifts = driftsFor(row);
        if (drifts.isEmpty()) return;
        boolean kuboDisabled = GuiHelpers.kuboActionDisabled(busy > 0, connectionDirty, true);
        boolean addedSep = false;
        if (drifts.contains(PackageService.DriftKind.DRIFT_PIN)) {
            if (!addedSep) { menu.getItems().add(new SeparatorMenuItem()); addedSep = true; }
            MenuItem mi = new MenuItem(t("btn.repin"));
            mi.setDisable(kuboDisabled);
            mi.setOnAction(e -> repinSelected());
            menu.getItems().add(mi);
        }
        if (drifts.contains(PackageService.DriftKind.DRIFT_MFS)) {
            if (!addedSep) { menu.getItems().add(new SeparatorMenuItem()); addedSep = true; }
            MenuItem mi = new MenuItem(t("btn.detachMfs"));
            mi.setDisable(kuboDisabled);
            mi.setOnAction(e -> detachMfsSelected());
            menu.getItems().add(mi);
        }
        if (drifts.contains(PackageService.DriftKind.IPNS_PENDING) && canRetryIpns(row)) {
            if (!addedSep) { menu.getItems().add(new SeparatorMenuItem()); addedSep = true; }
            MenuItem mi = new MenuItem(t("btn.retryIpns"));
            mi.setDisable(kuboDisabled);
            mi.setOnAction(e -> retryPublishedIpnsSelected());
            menu.getItems().add(mi);
        }
        if (drifts.contains(PackageService.DriftKind.DRIFT_KEY) && canImportPackKey(row)) {
            if (!addedSep) { menu.getItems().add(new SeparatorMenuItem()); addedSep = true; }
            MenuItem mi = new MenuItem(t("btn.importPackKey"));
            mi.setDisable(kuboDisabled);
            mi.setOnAction(e -> importPackKeySelected());
            menu.getItems().add(mi);
        }
        if (drifts.contains(PackageService.DriftKind.KEY_MISMATCH)) {
            if (!addedSep) { menu.getItems().add(new SeparatorMenuItem()); addedSep = true; }
            MenuItem mi = new MenuItem(t("btn.manageKeys"));
            mi.setDisable(busy > 0);
            mi.setOnAction(e -> openKeyManagerDialog());
            menu.getItems().add(mi);
        }
    }

    private void copySelectedRow() {
        copyRow(selected());
    }

    private void copyRow(PackageTreeRow row) {
        if (row == null || !row.hasCopyValue()) return;
        copyTextToClipboard(row.copyValue());
        status(t("st.copied", row.copyValue()));
    }

    /** True only when the last reconcile reported DRIFT_MFS for the selected package or publication. */
    private boolean hasMfsDrift(PackageTreeRow row) {
        if (report == null || row == null) return false;
        if (row.subscriptionId() != null) {
            return report.packages().stream().anyMatch(e -> e.id().equals(row.subscriptionId())
                    && e.drifts().contains(PackageService.DriftKind.DRIFT_MFS));
        }
        return row.publishedId() != null && report.published().stream().anyMatch(e -> e.id().equals(row.publishedId())
                && e.drifts().contains(PackageService.DriftKind.DRIFT_MFS));
    }

    private void rememberExpanded(TreeItem<PackageTreeRow> parent) {
        for (var item : parent.getChildren()) {
            if (item.isLeaf()) continue;
            String id = key(item.getValue());
            if (item.isExpanded()) expanded.add(id); else expanded.remove(id);
            rememberExpanded(item);
        }
    }

    private static String key(PackageTreeRow row) {
        return row.subscriptionId() != null ? "s:" + row.subscriptionId()
                : row.publishedId() != null ? "p:" + row.publishedId() : "g:" + row.text();
    }

    private void updateBadge() {
        if (badge == null) return;
        String nodeState = report == null ? null : report.nodeState().name();
        boolean peerChanged = report != null && report.peerChanged();
        badge.setText(PanelText.badge(locale, connectionDirty, nodeState, report == null ? "" : report.kuboVersion(),
                report == null ? "" : report.peerId(), peerChanged));
        boolean warn = connectionDirty || peerChanged || "KUBO_OFFLINE".equals(nodeState);
        if (warn != badge.getStyleClass().contains("cp-badge-warn")) {
            if (warn) badge.getStyleClass().add("cp-badge-warn");
            else badge.getStyleClass().remove("cp-badge-warn");
            if (styleFallback) badge.setStyle(PanelText.fallbackStyle(warn ? "cp-badge-warn" : "cp-badge"));
        }
        if (peerChangeBanner != null) {
            if (peerChanged) peerChangeBanner.show(report.previousPeerId(), report.peerId(), report.kuboVersion());
            else peerChangeBanner.hide();
        }
    }

    private PackageTreeRow selected() {
        var item = tree.getSelectionModel().getSelectedItem();
        return item == null ? null : item.getValue();
    }

    // ---- actions ----

    private record Checked(PackageService.ReconcileReport report, Local local) {}

    private Checked reconcileAndRead(KuboClient.CancellationToken token) throws IOException {
        PackageService.ReconcileReport rep = null;
        try {
            rep = new PackageService(dataDir, gameRoot).reconcile(null, false, token);
        } catch (IOException e) {
            status(t("st.error", PanelText.message(e)));
        }
        return new Checked(rep, readLocal());
    }

    private void applyChecked(Checked result, long expectedCheckGen, boolean trackPeerChange) {
        if (expectedCheckGen == checkGeneration) {
            report = result.report();
            if (trackPeerChange && report != null && report.peerChanged()) peerChangedUnconfirmed = true;
        }
        applyLocal(result.local(), false);
    }

    private void applyChecked(Checked result, long expectedCheckGen) {
        applyChecked(result, expectedCheckGen, true);
    }

    private void checkKubo() {
        var edit = pendingEdit();
        long gen = checkGeneration;
        long t0 = DebugLog.isEnabled() ? System.nanoTime() : 0L;
        submit(t("st.checking"), token -> {
            // Token-only and reverted edits still require banner approval for a changed peer.
            Runnable onSaved = edit == null ? null : () -> {
                // Refresh Revert's baseline before peer acknowledgement can fail. Keep this check's generation.
                var fresh = GuiHelpers.refreshAfterSync(this::readLocal);
                if (fresh.error() != null) DebugLog.logError("gui.connection_reload", fresh.error());
                fx(() -> {
                    if (fresh.error() == null) local = fresh.value();
                    report = null;
                    if (editGeneration == edit.generation()) connectionDirty = false;
                    updateConnectionDirtyUi();
                    rebuildTree();
                });
            };
            var outcome = GuiHelpers.checkKubo(dataDir, gameRoot, edit == null ? null : edit.edit(), onSaved, token);
            var rep = outcome.report();
            boolean applied = outcome.applied();
            if (DebugLog.isEnabled()) {
                var drifts = EnumSet.noneOf(PackageService.DriftKind.class);
                drifts.addAll(rep.keyDrifts());
                rep.packages().forEach(p -> drifts.addAll(p.drifts()));
                rep.published().forEach(p -> drifts.addAll(p.drifts()));
                String driftText = drifts.isEmpty() ? "none"
                        : drifts.stream().map(Enum::name).collect(java.util.stream.Collectors.joining(","));
                DebugLog.logElapsed("gui.check_kubo", t0, "endpoint=" + rep.endpoint()
                        + " node=" + rep.nodeState() + " peerId=" + rep.peerId()
                        + " previousPeerId=" + rep.previousPeerId() + " peerChanged=" + rep.peerChanged()
                        + " applied=" + applied + " drifts=" + driftText);
            }
            return Map.entry(new Checked(rep, readLocal()), applied);
        }, done -> {
            boolean applied = done.getValue();
            applyChecked(done.getKey(), gen, edit == null || applied);
            updateConnectionDirtyUi();
            status((applied ? t("st.connApplied") : t("st.checked")) + " · " + badge.getText());
        });
    }

    /** Explicit "Accept new peer": acknowledges only the PeerID shown in the banner (re-verified on the worker). */
    private void acceptNewPeer(String expectedPeerId) {
        if (blockIfConnectionDirty() || expectedPeerId == null || expectedPeerId.isBlank()) return;
        long gen = checkGeneration;
        long t0 = DebugLog.isEnabled() ? System.nanoTime() : 0L;
        submit(t("st.acceptingPeer"), token -> {
            var rep = GuiHelpers.acceptPeer(dataDir, gameRoot, expectedPeerId, token);
            DebugLog.logElapsed("gui.accept_peer", t0, "peerId=" + rep.peerId() + " peerChanged=" + rep.peerChanged());
            return new Checked(rep, readLocal());
        }, result -> {
            applyChecked(result, gen);
            status(t("st.peerAccepted") + " · " + badge.getText());
        });
    }

    private void syncNow() {
        if (blockIfConnectionDirty()) return;
        var row = selected();
        if (row != null && row.publishedId() != null && row.subscriptionId() == null) return;
        String target = row == null ? null : row.subscriptionId();
        String name = target == null || local == null ? target : local.cfg().subscriptions.stream()
                .filter(s -> s.id().equals(target)).map(ChickPkgConfig.Subscription::name).findFirst().orElse(target);
        runSync(new SyncJob(target, name == null ? t("sync.all") : t("sync.one", name)));
    }

    private void runSync(SyncJob job) {
        if (blockIfConnectionDirty()) return;
        String target = job.target;
        long gen = checkGeneration;
        long t0 = DebugLog.isEnabled() ? System.nanoTime() : 0L;
        var bannerRow = publishBanner.addSyncRow(job.displayName, job);
        var lastUiMs = new java.util.concurrent.atomic.AtomicLong(0L);
        var doneFiles = new java.util.concurrent.atomic.AtomicInteger(0);
        var totalFiles = new java.util.concurrent.atomic.AtomicInteger(0);
        KuboClient.ProgressCallback progress = new KuboClient.ProgressCallback() {
            @Override
            public void onBytes(long bytesWritten) {
                long now = System.currentTimeMillis();
                long prev = lastUiMs.get();
                if (now - prev >= 180L && lastUiMs.compareAndSet(prev, now)) {
                    int total = totalFiles.get();
                    if (total > 0) showSyncProgress(job, bannerRow, t("st.syncingFiles", doneFiles.get(), total,
                            formatBytes(bytesWritten)), (double) doneFiles.get() / total);
                    else showSyncProgress(job, bannerRow, t("st.syncingBytes", formatBytes(bytesWritten)), -1.0);
                }
            }

            @Override
            public void onFile(int completed, int total, long totalBytes) {
                doneFiles.set(completed);
                totalFiles.set(total);
                long now = System.currentTimeMillis();
                long prev = lastUiMs.get();
                if (completed == total || (now - prev >= 180L && lastUiMs.compareAndSet(prev, now))) {
                    lastUiMs.set(now);
                    showSyncProgress(job, bannerRow, t("st.syncingFiles", completed, total, formatBytes(totalBytes)),
                            total > 0 ? (double) completed / total : -1.0);
                }
            }
        };
        submit(t("st.syncing"), token -> {
            job.token = token;
            if (job.cancelRequested) token.cancel();
            token.throwIfCancelled();
            var results = new PackageService(dataDir, gameRoot).syncSubscriptions(target, token, progress);
            DebugLog.logElapsed("gui.sync", t0, "target=" + Objects.toString(target, "*") + " count=" + results.size());
            // The sync is committed from here on: a later cancel or check failure only leaves it unverified.
            PackageService.ReconcileReport rep = null;
            if (job.flow.syncCommitted(job.cancelRequested)) {
                Throwable checkError = null;
                try {
                    rep = new PackageService(dataDir, gameRoot).reconcile(null, false, token);
                } catch (IOException | RuntimeException e) {
                    checkError = e;
                }
                job.flow.reconciled(rep, checkError);
            }
            return new SyncOutcome(results, rep, GuiHelpers.refreshAfterSync(this::readLocal));
        }, outcome -> {
            if (outcome.refresh().error() == null) {
                applyChecked(new Checked(outcome.report(), outcome.refresh().value()), gen);
            } else if (gen == checkGeneration) {
                report = null;
                rebuildTree();
            }
            List<String> notes = new ArrayList<>();
            for (var s : outcome.results()) {
                String warnings = PanelText.formatMessages(locale, s.warningMessages(), "; ");
                if (!warnings.isBlank()) notes.add(s.name() + ": " + warnings);
            }
            boolean unverified = job.flow.outcome() == SyncFlowModel.State.DONE_UNVERIFIED;
            if (unverified) {
                Throwable checkError = job.flow.error();
                var checked = job.flow.report();
                notes.add(checkError instanceof KuboClient.CancelledException ? t("sync.checkSkipped")
                        : checkError == null && checked != null
                                ? t("sync.checkIncomplete", PanelText.badge(locale, checked.nodeState().name(),
                                        checked.kuboVersion(), checked.peerId(), checked.peerChanged()))
                                : t("sync.checkFailed", PanelText.message(checkError)));
            }
            if (outcome.refresh().error() != null) {
                notes.add(t("sync.refreshFailed", PanelText.message(outcome.refresh().error())));
            }
            String summary = t(unverified ? "sync.doneUnverified" : "st.synced", outcome.results().size());
            bannerRow.showSyncOutcome(unverified ? PublishBanner.Stage.DONE_UNVERIFIED : PublishBanner.Stage.DONE,
                    String.join("\n", notes), false);
            status(notes.isEmpty() ? summary : summary + " · " + String.join(" · ", notes));
        }, err -> {
            // Neither cancellation nor failure triggers another Kubo request; only local files are re-read.
            boolean cancelled = job.flow.syncAborted(job.cancelRequested, err) == SyncFlowModel.State.CANCELLED;
            String detail = PanelText.message(err).replace(PackageSigner.V3_UNSUPPORTED, PackageSigner.v3Unsupported(locale));
            String msg = cancelled ? t("sync.cancelled") : t("sync.failed", detail);
            bannerRow.showSyncOutcome(cancelled ? PublishBanner.Stage.CANCELLED : PublishBanner.Stage.FAILED,
                    cancelled ? "" : detail, true);
            status(msg);
            job.flow.localRefresh();
            reloadLocal(false);
        });
    }

    /** Progress callbacks run on the worker; the status line is left to the cancel notice once one is requested. */
    private void showSyncProgress(SyncJob job, PublishBanner.Row row, String message, double value) {
        fx(() -> row.showSyncProgress(message, value));
        if (!job.cancelRequested) status(message);
    }

    private void cancelSync(PublishBanner.Row row) {
        if (!(row.tag() instanceof SyncJob job)) return;
        job.cancelRequested = true;
        var token = job.token;
        if (token != null) token.cancel();
        row.markCancelling(t("sync.cancelling"));
        status(t("sync.cancelling"));
    }

    private void cancelOperation(PublishBanner.Row row) {
        if (row.kind() == PublishBanner.Kind.SYNC) cancelSync(row);
        else cancelPublish(row);
    }

    private void retryOperation(PublishBanner.Row row) {
        if (row.tag() instanceof SyncJob job) runSync(new SyncJob(job.target, job.displayName));
        else retryPublish(row);
    }

    private static String formatBytes(long bytes) {
        if (bytes < 1024L) return bytes + " B";
        if (bytes < 1024L * 1024L) return String.format(Locale.ROOT, "%.1f KB", bytes / 1024.0);
        return String.format(Locale.ROOT, "%.1f MB", bytes / (1024.0 * 1024.0));
    }

    private void unpinSelected() {
        if (blockIfConnectionDirty()) return;
        var row = selected();
        if (row == null || (row.subscriptionId() == null && row.publishedId() == null)) return;
        boolean isSub = row.subscriptionId() != null;
        String id = isSub ? row.subscriptionId() : row.publishedId();
        String name = isSub && local != null
                ? local.cfg().subscriptions.stream().filter(s -> s.id().equals(id))
                        .map(ChickPkgConfig.Subscription::name).findFirst().orElse(id)
                : id;
        if (!confirm(t(isSub ? "dlg.unpinSub" : "dlg.unpinPub", name))) return;
        var scope = isSub
                ? PackageService.UnpinScope.SUBSCRIPTION_ONLY
                : PackageService.UnpinScope.PUBLISHED_ONLY;
        long gen = checkGeneration;
        long t0 = DebugLog.isEnabled() ? System.nanoTime() : 0L;
        submit(t("st.checking"), token -> {
            var result = new PackageService(dataDir, gameRoot).unpinTarget(id, scope);
            DebugLog.logElapsed("gui.unpin", t0, "id=" + id + " scope=" + scope
                    + " pinsRemoved=" + result.pinsRemoved() + " mfsRemoved=" + result.mfsRemoved()
                    + " driftBlocked=" + result.mfsDriftBlocked());
            boolean confirmed = !"UNKNOWN".equalsIgnoreCase(result.seedingState()) && result.verified();
            String warning = PanelText.formatMessages(locale, result.warningMessages(), "; ");
            status(t(confirmed ? "st.unpinned" : "st.unpinUnverified", id)
                    + (warning.isBlank() ? "" : " · " + warning));
            return reconcileAndRead(token);
        }, result -> applyChecked(result, gen));
    }

    private record RemoveOutcome(PackageService.RemoveResult result, Local local) {}

    private void removeSelected() {
        if (blockIfConnectionDirty()) return;
        var row = selected();
        if (row == null || row.subscriptionId() == null || local == null) return;
        String id = row.subscriptionId();
        String name = local.cfg().subscriptions.stream().filter(s -> s.id().equals(id))
                .map(ChickPkgConfig.Subscription::name).findFirst().orElse(id);
        var rec = local.state().packages.get(id);
        boolean installed = rec != null && (!rec.lastCid.isBlank() || !rec.files.isEmpty());
        String previewPath = t("none");
        Path expectedDir = null;
        if (installed && rec.name != null && !rec.name.isBlank()) {
            try {
                expectedDir = PathSafety.validateContainedChildDir(local.ipfsRoot(),
                        PathSafety.validatePackageName(rec.name));
                previewPath = expectedDir.toString();
            } catch (IOException | RuntimeException ignored) {
                previewPath = t("none");
            }
        }
        var releasePins = new CheckBox(t("chk.removeReleasePins"));
        releasePins.setSelected(true);
        var message = new Label(t("dlg.remove", name, previewPath));
        message.setWrapText(true);
        var alert = new Alert(Alert.AlertType.CONFIRMATION, null, ButtonType.OK, ButtonType.CANCEL);
        alert.initOwner(window());
        alert.setHeaderText(null);
        alert.getDialogPane().setContent(new VBox(10, message, releasePins));
        if (alert.showAndWait().filter(b -> b == ButtonType.OK).isEmpty()) return;
        runRemove(id, name, previewPath, expectedDir, false, releasePins.isSelected());
    }

    private void runRemove(String id, String name, String previewPath, Path expectedDir, boolean allowOffline,
            boolean releasePins) {
        if (blockIfConnectionDirty()) return;
        long t0 = DebugLog.isEnabled() ? System.nanoTime() : 0L;
        submit(t("st.checking"), token -> {
            try {
                var res = new PackageService(dataDir, gameRoot).removeSubscription(id, allowOffline, expectedDir,
                        releasePins);
                DebugLog.logElapsed("gui.remove", t0, "id=" + id + " releasePins=" + releasePins
                        + " filesDeleted=" + res.filesDeleted()
                        + " pinsRemoved=" + res.pinsRemoved() + " offlineSkipped=" + res.kuboOfflineSkipped());
                return new RemoveOutcome(res, readLocal());
            } catch (PackageService.KuboOfflineOnRemoveException offline) {
                DebugLog.logElapsed("gui.remove.offline", t0, "id=" + id);
                return new RemoveOutcome(null, readLocal());
            }
        }, done -> {
            var res = done.result();
            if (res == null) {
                if (confirm(t("dlg.removeOffline", previewPath, name))) {
                    runRemove(id, name, previewPath, expectedDir, true, releasePins);
                }
                return;
            }
            applyLocal(done.local(), false);
            String warning = PanelText.formatMessages(locale, res.warningMessages(), "; ");
            status(t("st.removed", name) + (warning.isBlank() ? "" : " · " + warning));
        });
    }

    private void detachMfsSelected() {
        if (blockIfConnectionDirty()) return;
        var row = selected();
        if (!hasMfsDrift(row)) return;
        boolean isPublished = row.subscriptionId() == null;
        String id = isPublished ? row.publishedId() : row.subscriptionId();
        if (!confirm(t("dlg.detachMfs", id))) return;
        long gen = checkGeneration;
        long t0 = DebugLog.isEnabled() ? System.nanoTime() : 0L;
        submit(t("st.checking"), token -> {
            new PackageService(dataDir, gameRoot).detachMfsDrift(id, isPublished);
            DebugLog.logElapsed("gui.mfs.detach", t0, "id=" + id + " published=" + isPublished);
            status(t("st.mfsDetached", id));
            return reconcileAndRead(token);
        }, result -> applyChecked(result, gen));
    }

    private void repinSelected() {
        if (blockIfConnectionDirty()) return;
        var row = selected();
        if (row == null || (row.subscriptionId() == null && row.publishedId() == null)) return;
        boolean isPublished = row.subscriptionId() == null;
        String id = isPublished ? row.publishedId() : row.subscriptionId();
        long gen = checkGeneration;
        long t0 = DebugLog.isEnabled() ? System.nanoTime() : 0L;
        submit(t("st.repinning", id), token -> {
            var res = new PackageService(dataDir, gameRoot).repinTarget(id, isPublished, token);
            DebugLog.logElapsed("gui.repin", t0, "id=" + id + " published=" + isPublished
                    + " delegatedToSync=" + res.delegatedToSync() + " pinsAdded=" + res.pinsAdded());
            String msg = t(res.delegatedToSync() ? "st.repinnedSynced" : "st.repinned", id)
                    + (res.warning().isBlank() ? "" : " · " + res.warning());
            status(msg);
            return reconcileAndRead(token);
        }, result -> applyChecked(result, gen));
    }

    private void retryPublishedIpnsSelected() {
        if (blockIfConnectionDirty()) return;
        var row = selected();
        if (row == null || row.publishedId() == null || local == null) return;
        var pub = local.state().published.get(row.publishedId());
        var packKey = findPackKeyForPublished(row.publishedId());
        if (pub == null || pub.cid.isBlank() || packKey == null) {
            status(t("err.noPackKeyForPub"));
            return;
        }
        long gen = checkGeneration;
        withConfirmedKeyExport(probe -> {
            var approval = new PackageService.KeyExportApproval(probe.endpoint(), probe.peerId(), probe.peerUnknown());
            long t0 = DebugLog.isEnabled() ? System.nanoTime() : 0L;
            submit(t("pub.ipns", pub.name.isBlank() ? pub.id : pub.name), token -> {
                String ipnsId = PackagePublisher.publishIpnsOnly(dataDir, gameRoot, pub.id, pub.cid,
                        packKey.keyId(), null, approval, token, null);
                DebugLog.logElapsed("gui.drift.ipns_retry", t0, "id=" + pub.id + " ipns=" + ipnsId);
                status(t("pub.ipnsRetried", ipnsId));
                return reconcileAndRead(token);
            }, result -> {
                peerChangedUnconfirmed = false;
                applyChecked(result, gen);
            });
        });
    }

    private void importPackKeySelected() {
        if (blockIfConnectionDirty()) return;
        var row = selected();
        if (row == null || row.publishedId() == null) return;
        var packKey = findPackKeyForPublished(row.publishedId());
        if (packKey == null || !packKey.isPackageKey()) {
            status(t("err.noPackKeyForPub"));
            return;
        }
        long gen = checkGeneration;
        withConfirmedKeyExport(probe -> {
            var approval = new PackageService.KeyExportApproval(probe.endpoint(), probe.peerId(), probe.peerUnknown());
            long t0 = DebugLog.isEnabled() ? System.nanoTime() : 0L;
            submit(t("st.checking"), token -> {
                new PackageService(dataDir, gameRoot).importKeyToKubo(packKey.keyId(), approval);
                DebugLog.logElapsed("gui.drift.import_pack_key", t0, "keyId=" + packKey.keyId());
                status(t("st.keyImported", packKey.displayName() + " " + packKey.ipnsId()));
                return reconcileAndRead(token);
            }, result -> {
                peerChangedUnconfirmed = false;
                applyChecked(result, gen);
            });
        });
    }

    private void addSubscription() {
        String source = addSource.getText().trim();
        String name = addName.getText().trim();
        if (source.isEmpty()) {
            status(t("st.error", t("err.source")));
            return;
        }
        var mode = addMode.getValue() == null ? GuiHelpers.defaultAddSubscriptionMode() : addMode.getValue();
        submit(null, token -> {
            KuboClient.parseAddress(source);
            ChickPkgConfig.update(dataDir, cfg -> {
                var ids = cfg.subscriptions.stream().map(ChickPkgConfig.Subscription::id).toList();
                String id = PanelText.subscriptionId(name, source, ids);
                var sub = new ChickPkgConfig.Subscription(id,
                        PathSafety.validatePackageName(name.isEmpty() ? id : name), source, true);
                cfg.subscriptions.add(new ChickPkgConfig.Subscription(sub.id(), sub.name(), sub.source(),
                        sub.enabled(), sub.sourceKind(), mode));
            });
            return readLocal();
        }, loaded -> {
            addName.clear();
            addSource.clear();
            addMode.setValue(GuiHelpers.defaultAddSubscriptionMode());
            applyLocal(loaded, false);
            status(t("st.saved"));
        });
    }

    private void scanFolder() {
        String folder = folderField.getText().trim();
        if (folder.isEmpty()) return;
        if (publishFlow.folderSelected(folder)) showPublishResult();
        submit(null, token -> {
            Path dir = Path.of(folder);
            var meta = PackagePublisher.readMetadata(dir);
            String files = "";
            if (Boolean.TRUE.equals(meta.get("exists"))) {
                var scan = BgaClassifier.scanLocalPackage(dir);
                files = " · " + t("st.scanFiles", scan.files().size());
                scan.cp932Warnings().forEach(w -> status(t("warn.cp932", w)));
            }
            status(t("st.scanned", dir.getFileName()) + files);
            return meta;
        }, meta -> {
            idField.setText(Objects.toString(meta.get("id"), ""));
            nameField.setText(Objects.toString(meta.get("name"), ""));
            versionField.setText(Objects.toString(meta.get("version"), ""));
            authorsArea.setText(meta.get("authors") instanceof List<?> l
                    ? String.join("\n", l.stream().map(String::valueOf).toList()) : "");
            eventField.setText(Objects.toString(meta.get("event"), ""));
            stagefileBox.setSelected(!Boolean.FALSE.equals(meta.get("preserve_stagefile")));
            absorbNestedBox.setSelected(Boolean.TRUE.equals(meta.get("absorb_nested")));
            markLoaded(folder, meta);
        });
    }

    private void markLoaded(String folder, Map<String, Object> meta) {
        loadedSourceSha256 = Objects.toString(meta.get("source_sha256"), "");
        loadedExists = Boolean.TRUE.equals(meta.get("exists"));
        loadedFormSnapshot = new FormSnapshot(folder,
                Objects.toString(meta.get("id"), "").trim(),
                Objects.toString(meta.get("name"), "").trim(),
                Objects.toString(meta.get("version"), "").trim(),
                meta.get("authors") instanceof List<?> l ? l.stream().map(a -> String.valueOf(a).trim()).toList() : List.of(),
                Objects.toString(meta.get("event"), "").trim(),
                !Boolean.FALSE.equals(meta.get("preserve_stagefile")),
                Boolean.TRUE.equals(meta.get("absorb_nested")));
    }

    /** One author per line; names may contain commas. */
    private static List<String> parseAuthors(String text) {
        return Arrays.stream(text.split("\\R")).map(String::trim).filter(s -> !s.isEmpty()).toList();
    }

    private FormSnapshot currentForm() {
        return new FormSnapshot(folderField.getText().trim(), idField.getText().trim(), nameField.getText().trim(),
                versionField.getText().trim(), parseAuthors(authorsArea.getText()), eventField.getText().trim(),
                stagefileBox.isSelected(), absorbNestedBox.isSelected());
    }

    /** True when the form differs from the loaded chick-pkg.toml, was never scanned, or the file does not exist yet. */
    private boolean isMetadataFormDirty() {
        return loadedFormSnapshot == null || !loadedExists || !loadedFormSnapshot.equals(currentForm());
    }

    private void saveToml() {
        var form = currentForm();
        String folder = form.folder();
        if (folder.isEmpty()) return;
        if (loadedFormSnapshot == null || !loadedFormSnapshot.folder().equals(folder)) {
            status(t("st.scanFirst"));
            return;
        }
        String expectedSha = loadedSourceSha256;
        submit(null, token -> {
            Path dir = Path.of(folder);
            Path path = PackagePublisher.writeMetadataToml(dir, form.id(), form.name(), form.version(), form.authors(),
                    form.event(), form.stagefile(), form.absorbNested(), expectedSha);
            return Map.entry(path, PackagePublisher.readMetadata(dir));
        }, saved -> {
            markLoaded(folder, saved.getValue());
            status(t("st.saved") + ": " + saved.getKey());
        });
    }

    private void newPublisherKey() {
        String name = promptDisplayName(window(), t("btn.newPublisherKey"), t("dlg.newPublisherKey"),
                "", t("prompt.publisherKeyName"));
        if (name == null) return;
        submit(null, token -> {
            var created = ChickPkgKeyStore.generateKey(dataDir, name, KeyScope.publisher, "");
            return Map.entry(created.meta(), readLocal());
        }, done -> {
            local = done.getValue();
            refreshKeyCombos(done.getKey().keyId(), null);
            rebuildTree();
            status(t("st.keyCreated", done.getKey().displayName()));
        });
    }

    private void newPackIpnsKey() {
        String currentId = idField.getText().trim();
        String suggested = currentId.isEmpty() ? "pack-ipns" : currentId + "-ipns";
        String boundId = PACKAGE_ID_PATTERN.matcher(currentId).matches() ? currentId : "";
        String name = promptDisplayName(window(), t("btn.newPackIpnsKey"), t("dlg.newPackIpnsKey"),
                suggested, t("prompt.packIpnsKeyName"));
        if (name == null) return;
        submit(null, token -> {
            var created = ChickPkgKeyStore.generateKey(dataDir, name, KeyScope.package_scope, boundId);
            return Map.entry(created.meta(), readLocal());
        }, done -> {
            local = done.getValue();
            refreshKeyCombos(null, done.getKey().keyId());
            rebuildTree();
            status(t("st.keyCreated", done.getKey().displayName()));
        });
    }

    private String promptDisplayName(Window owner, String title, String labelText, String initialValue,
            String promptText) {
        var nameInput = new TextField(Objects.toString(initialValue, ""));
        nameInput.setPrefColumnCount(26);
        if (promptText != null && !promptText.isBlank()) nameInput.setPromptText(promptText);
        GridPane form = dialogGrid();
        addRow(form, 0, labelText, nameInput);

        var dialog = new Dialog<ButtonType>();
        dialog.initOwner(owner);
        dialog.setTitle(title);
        dialog.setHeaderText(null);
        dialog.getDialogPane().setContent(form);
        dialog.getDialogPane().getButtonTypes().addAll(ButtonType.OK, ButtonType.CANCEL);
        Node ok = dialog.getDialogPane().lookupButton(ButtonType.OK);
        ok.setDisable(nameInput.getText().isBlank());
        nameInput.textProperty().addListener((o, a, text) -> ok.setDisable(text == null || text.isBlank()));
        Platform.runLater(() -> {
            nameInput.requestFocus();
            if (!nameInput.getText().isEmpty()) nameInput.selectAll();
        });
        if (dialog.showAndWait().filter(b -> b == ButtonType.OK).isEmpty()) return null;
        String clean = nameInput.getText().trim();
        return clean.isEmpty() ? null : clean;
    }

    private void openKeyManagerDialog() {
        var dialog = new Dialog<Void>();
        dialog.initOwner(window());
        dialog.setTitle(t("dlg.keyManager"));
        dialog.setHeaderText(null);
        dialog.setResizable(true);
        dialog.getDialogPane().getButtonTypes().add(ButtonType.CLOSE);
        if (!styleFallback) {
            try {
                dialog.getDialogPane().getStylesheets().add(PanelText.stylesheetDataUrl());
            } catch (RuntimeException ignored) {}
        }

        var table = new TableView<PublisherProfileMeta>();
        table.setColumnResizePolicy(TableView.CONSTRAINED_RESIZE_POLICY);
        table.setPlaceholder(new Label(t("hint.keyManagerEmpty")));
        table.setPrefWidth(740);
        table.setPrefHeight(280);

        var nameCol = new TableColumn<PublisherProfileMeta, String>(t("col.keyName"));
        nameCol.setCellValueFactory(c -> new SimpleStringProperty(c.getValue().displayName()));
        nameCol.setPrefWidth(190);

        var roleCol = new TableColumn<PublisherProfileMeta, String>(t("col.keyRole"));
        roleCol.setCellValueFactory(c -> new SimpleStringProperty(PanelText.keyRoleLabel(locale, c.getValue())));
        roleCol.setPrefWidth(175);

        var syncCol = new TableColumn<PublisherProfileMeta, String>(t("col.keySync"));
        syncCol.setCellValueFactory(c -> new SimpleStringProperty(
                PanelText.syncStateLabel(locale, c.getValue().syncState())));
        syncCol.setPrefWidth(120);

        var createdCol = new TableColumn<PublisherProfileMeta, String>(t("col.keyCreated"));
        createdCol.setCellValueFactory(c -> new SimpleStringProperty(
                PanelText.compactDate(c.getValue().createdAtEpochMs())));
        createdCol.setPrefWidth(125);

        var lastUsedCol = new TableColumn<PublisherProfileMeta, String>(t("col.keyLastUsed"));
        lastUsedCol.setCellValueFactory(c -> new SimpleStringProperty(
                PanelText.compactDate(c.getValue().lastUsedAtEpochMs())));
        lastUsedCol.setPrefWidth(125);

        table.getColumns().addAll(List.of(nameCol, roleCol, syncCol, createdCol, lastUsedCol));
        if (local != null) table.getItems().setAll(local.keys());

        Label dlgStatus = new Label();
        style(dlgStatus, "cp-hint");
        dlgStatus.setWrapText(true);
        dlgStatus.setMinHeight(Region.USE_PREF_SIZE);
        dlgStatus.setMaxWidth(Double.MAX_VALUE);

        Button renameBtn = new Button(t("btn.keyRename"));
        Button deleteBtn = new Button(t("btn.keyDelete"));
        Button exportBtn = new Button(t("btn.keyExportRecovery"));
        Button importBtn = new Button(t("btn.keyImportRecovery"));
        for (var b : List.of(renameBtn, deleteBtn, exportBtn, importBtn)) {
            b.setMinWidth(Region.USE_PREF_SIZE);
        }

        var dlgBusy = new java.util.concurrent.atomic.AtomicBoolean(false);
        Runnable updateButtons = () -> {
            boolean isBusy = dlgBusy.get();
            boolean hasSel = table.getSelectionModel().getSelectedItem() != null;
            renameBtn.setDisable(isBusy || !hasSel);
            deleteBtn.setDisable(isBusy || !hasSel);
            exportBtn.setDisable(isBusy || !hasSel);
            importBtn.setDisable(isBusy);
        };
        table.getSelectionModel().selectedItemProperty().addListener((o, a, b) -> updateButtons.run());
        updateButtons.run();

        Consumer<String> setDlgStatus = msg -> dlgStatus.setText(Objects.toString(msg, ""));
        Consumer<String> refreshTable = selectKeyId -> {
            if (local == null) return;
            table.getItems().setAll(local.keys());
            if (selectKeyId != null && !selectKeyId.isBlank()) {
                table.getItems().stream()
                        .filter(p -> p.keyId().equals(selectKeyId))
                        .findFirst()
                        .ifPresent(p -> table.getSelectionModel().select(p));
            }
            updateButtons.run();
        };

        renameBtn.setOnAction(e -> {
            var sel = table.getSelectionModel().getSelectedItem();
            if (sel == null) return;
            String newName = promptDisplayName(dialogWindow(dialog), t("btn.keyRename"), t("dlg.keyRename"),
                    sel.displayName(), null);
            if (newName == null || newName.equals(sel.displayName())) return;
            dlgBusy.set(true);
            updateButtons.run();
            submit(null, token -> {
                var renamed = ChickPkgKeyStore.renameProfile(dataDir, sel.keyId(), newName);
                return Map.entry(renamed, readLocal());
            }, done -> {
                dlgBusy.set(false);
                applyLocal(done.getValue(), false);
                refreshTable.accept(done.getKey().keyId());
                String msg = t("st.keyRenamed", done.getKey().displayName());
                setDlgStatus.accept(msg);
                status(msg);
            }, err -> {
                dlgBusy.set(false);
                updateButtons.run();
                setDlgStatus.accept(t("st.error", PanelText.message(err)));
            });
        });

        deleteBtn.setOnAction(e -> {
            var sel = table.getSelectionModel().getSelectedItem();
            if (sel == null) return;
            if (!confirmOn(dialogWindow(dialog), t("dlg.keyDelete", sel.displayName(),
                    PanelText.keyRoleLabel(locale, sel)))) return;
            dlgBusy.set(true);
            updateButtons.run();
            submit(null, token -> {
                ChickPkgKeyStore.deleteProfile(dataDir, sel.keyId());
                return readLocal();
            }, loaded -> {
                dlgBusy.set(false);
                applyLocal(loaded, false);
                refreshTable.accept(null);
                String msg = t("st.keyDeleted", sel.displayName());
                setDlgStatus.accept(msg);
                status(msg);
            }, err -> {
                dlgBusy.set(false);
                updateButtons.run();
                setDlgStatus.accept(t("st.error", PanelText.message(err)));
            });
        });

        exportBtn.setOnAction(e -> {
            var sel = table.getSelectionModel().getSelectedItem();
            if (sel == null) return;
            char[] pass = promptExportPassphrase(dialogWindow(dialog), sel.displayName());
            if (pass == null) return;
            if (disposed) {
                Arrays.fill(pass, '\0');
                return;
            }
            dlgBusy.set(true);
            updateButtons.run();
            submit(null, token -> {
                try {
                    return ChickPkgKeyStore.exportRecoveryCode(dataDir, sel.keyId(), pass);
                } finally {
                    Arrays.fill(pass, '\0');
                }
            }, code -> {
                dlgBusy.set(false);
                updateButtons.run();
                showRecoveryCodeDialog(dialogWindow(dialog), code);
            }, err -> {
                dlgBusy.set(false);
                updateButtons.run();
                setDlgStatus.accept(t("st.error", PanelText.message(err)));
            });
        });

        importBtn.setOnAction(e -> {
            var req = promptImportRecovery(dialogWindow(dialog));
            if (req == null) return;
            if (disposed) {
                Arrays.fill(req.passphrase(), '\0');
                return;
            }
            dlgBusy.set(true);
            updateButtons.run();
            submit(null, token -> {
                try {
                    var imported = ChickPkgKeyStore.importRecoveryCode(dataDir, req.code(), req.passphrase());
                    return Map.entry(imported, readLocal());
                } finally {
                    Arrays.fill(req.passphrase(), '\0');
                }
            }, done -> {
                dlgBusy.set(false);
                applyLocal(done.getValue(), false);
                refreshTable.accept(done.getKey().keyId());
                String msg = t("st.keyRecovered", done.getKey().displayName());
                setDlgStatus.accept(msg);
                status(msg);
            }, err -> {
                dlgBusy.set(false);
                updateButtons.run();
                setDlgStatus.accept(t("st.error", PanelText.message(err)));
            });
        });

        HBox bar = new HBox(8, renameBtn, deleteBtn, new Separator(Orientation.VERTICAL), exportBtn, importBtn);
        bar.setAlignment(Pos.CENTER_LEFT);
        VBox content = new VBox(10, table, bar, dlgStatus);
        VBox.setVgrow(table, Priority.ALWAYS);
        dialog.getDialogPane().setContent(content);
        dialog.showAndWait();
        if (local != null) refreshKeyCombos(null, null);
        else reloadLocal(false);
    }

    private char[] promptExportPassphrase(Window owner, String displayName) {
        Label prompt = new Label(t("dlg.keyExportPrompt", displayName));
        prompt.setWrapText(true);
        prompt.setMaxWidth(420);
        var pass1 = new PasswordField();
        pass1.setPrefColumnCount(24);
        var pass2 = new PasswordField();
        pass2.setPrefColumnCount(24);
        Label errLabel = new Label();
        style(errLabel, "cp-hint");
        errLabel.setWrapText(true);

        GridPane form = dialogGrid();
        addRow(form, 0, t("lbl.passphrase"), pass1);
        addRow(form, 1, t("lbl.passphraseConfirm"), pass2);
        VBox content = new VBox(8, prompt, form, errLabel);

        var dialog = new Dialog<ButtonType>();
        dialog.initOwner(owner);
        dialog.setTitle(t("dlg.keyExportTitle"));
        dialog.setHeaderText(null);
        dialog.getDialogPane().setContent(content);
        dialog.getDialogPane().getButtonTypes().addAll(ButtonType.OK, ButtonType.CANCEL);
        Node ok = dialog.getDialogPane().lookupButton(ButtonType.OK);
        Runnable validate = () -> {
            String p1 = pass1.getText();
            String p2 = pass2.getText();
            if (p1.length() < 8) {
                ok.setDisable(true);
                errLabel.setText(p1.isEmpty() ? "" : t("err.passphraseShort"));
            } else if (!p1.equals(p2)) {
                ok.setDisable(true);
                errLabel.setText(p2.isEmpty() ? "" : t("err.passphraseMismatch"));
            } else {
                ok.setDisable(false);
                errLabel.setText("");
            }
        };
        pass1.textProperty().addListener((o, a, b) -> validate.run());
        pass2.textProperty().addListener((o, a, b) -> validate.run());
        validate.run();
        Platform.runLater(pass1::requestFocus);

        boolean accepted = dialog.showAndWait().filter(b -> b == ButtonType.OK).isPresent();
        char[] out = accepted ? pass1.getText().toCharArray() : null;
        pass1.clear();
        pass2.clear();
        return out;
    }

    private void showRecoveryCodeDialog(Window owner, String code) {
        Label note = new Label(t("dlg.keyExportResult"));
        note.setWrapText(true);
        note.setMaxWidth(480);
        TextField codeField = new TextField(code);
        codeField.setEditable(false);
        codeField.setPrefColumnCount(42);
        Label copiedLabel = new Label();
        style(copiedLabel, "cp-hint");
        Button copyBtn = new Button(t("btn.copy"));
        copyBtn.setMinWidth(Region.USE_PREF_SIZE);
        copyBtn.setOnAction(e -> {
            copyTextToClipboard(code);
            copiedLabel.setText(t("st.copiedClipboard"));
        });
        HBox row = new HBox(6, codeField, copyBtn);
        row.setAlignment(Pos.CENTER_LEFT);
        HBox.setHgrow(codeField, Priority.ALWAYS);

        var dialog = new Dialog<Void>();
        dialog.initOwner(owner);
        dialog.setTitle(t("dlg.keyExportTitle"));
        dialog.setHeaderText(null);
        dialog.getDialogPane().setContent(new VBox(8, note, row, copiedLabel));
        dialog.getDialogPane().getButtonTypes().add(ButtonType.CLOSE);
        Platform.runLater(codeField::selectAll);
        dialog.showAndWait();
    }

    private RecoveryImportRequest promptImportRecovery(Window owner) {
        TextField codeField = new TextField();
        codeField.setPromptText(ChickPkgKeyStore.RECOVERY_PREFIX + "...");
        codeField.setPrefColumnCount(36);
        PasswordField passField = new PasswordField();
        passField.setPrefColumnCount(24);
        Label errLabel = new Label();
        style(errLabel, "cp-hint");
        errLabel.setWrapText(true);

        GridPane form = dialogGrid();
        addRow(form, 0, t("lbl.recoveryCode"), codeField);
        addRow(form, 1, t("lbl.passphrase"), passField);
        VBox content = new VBox(8, form, errLabel);

        var dialog = new Dialog<ButtonType>();
        dialog.initOwner(owner);
        dialog.setTitle(t("dlg.keyImportTitle"));
        dialog.setHeaderText(null);
        dialog.getDialogPane().setContent(content);
        dialog.getDialogPane().getButtonTypes().addAll(ButtonType.OK, ButtonType.CANCEL);
        Node ok = dialog.getDialogPane().lookupButton(ButtonType.OK);
        Runnable validate = () -> {
            String c = codeField.getText().trim();
            String p = passField.getText();
            boolean okPass = p.length() >= 8;
            ok.setDisable(c.isEmpty() || !okPass);
            errLabel.setText(!p.isEmpty() && !okPass ? t("err.passphraseShort") : "");
        };
        codeField.textProperty().addListener((o, a, b) -> validate.run());
        passField.textProperty().addListener((o, a, b) -> validate.run());
        validate.run();
        Platform.runLater(codeField::requestFocus);

        boolean accepted = dialog.showAndWait().filter(b -> b == ButtonType.OK).isPresent();
        RecoveryImportRequest req = accepted
                ? new RecoveryImportRequest(codeField.getText().trim(), passField.getText().toCharArray())
                : null;
        passField.clear();
        return req;
    }

    private Window dialogWindow(Dialog<?> dialog) {
        var pane = dialog.getDialogPane();
        return pane != null && pane.getScene() != null && pane.getScene().getWindow() != null
                ? pane.getScene().getWindow() : window();
    }

    private static GridPane dialogGrid() {
        GridPane grid = new GridPane();
        grid.setHgap(8);
        grid.setVgap(8);
        ColumnConstraints labels = new ColumnConstraints();
        labels.setMinWidth(Region.USE_PREF_SIZE);
        labels.setHalignment(HPos.RIGHT);
        ColumnConstraints values = new ColumnConstraints();
        values.setHgrow(Priority.ALWAYS);
        values.setFillWidth(true);
        grid.getColumnConstraints().addAll(labels, values);
        return grid;
    }

    private record Probe(String endpoint, String peerId, boolean remote, boolean peerChanged, boolean peerUnknown) {
        boolean needsConfirm() { return remote || peerChanged || peerUnknown; }
    }

    private Probe probeForKeyExport(boolean unconfirmedPeerChange) throws IOException {
        // One config snapshot feeds both the opened node and the endpoint shown for approval.
        var cfg = ChickPkgConfig.load(dataDir);
        var svc = new PackageService(dataDir, gameRoot);
        String peer;
        try (var kubo = svc.openKubo(cfg)) {
            peer = kubo.tryPeerId().orElse("");
        }
        var st = ChickPkgConfig.State.load(dataDir);
        String last = st.lastActivePeerId;
        boolean remote = PanelText.isRemoteRpc(cfg.kuboEndpoint);
        boolean peerUnknown = peer.isBlank();
        boolean peerChanged = unconfirmedPeerChange
                || (!last.isBlank() && !peerUnknown && !last.equals(peer))
                || (!peerUnknown && peer.equals(st.keyExportPendingPeerId));
        return new Probe(cfg.kuboEndpoint, peer, remote, peerChanged, peerUnknown);
    }

    private boolean confirmKeyExport(Probe probe) {
        if (!probe.needsConfirm()) return true;
        StringBuilder msg = new StringBuilder(t("dlg.importKey", orNone(probe.endpoint())));
        msg.append('\n').append(t("lbl.peerId", probe.peerId().isBlank() ? t("peer.unknown") : probe.peerId()));
        if (probe.remote()) msg.append('\n').append(t("dlg.remote"));
        if (probe.peerChanged()) msg.append('\n').append(t("dlg.peer"));
        if (probe.peerUnknown()) msg.append('\n').append(t("dlg.peerUnknown"));
        return confirm(msg.toString());
    }

    private void withConfirmedKeyExport(Consumer<Probe> proceed) {
        long generation = editGeneration;
        boolean unconfirmed = peerChangedUnconfirmed;
        submit(t("st.checking"), token -> probeForKeyExport(unconfirmed), probe -> {
            if (!GuiHelpers.connectionCurrent(connectionDirty, generation, editGeneration)) {
                if (connectionDirty) status(t("tip.unsavedConn"));
                return;
            }
            if (!confirmKeyExport(probe)) return;
            // Confirmation can run a nested FX event loop.
            if (GuiHelpers.connectionCurrent(connectionDirty, generation, editGeneration)) proceed.accept(probe);
        });
    }

    private void importKey() {
        if (blockIfConnectionDirty()) return;
        PublisherProfileMeta profile = ipnsKeyBox.getValue();
        if (profile == null || !profile.isPackageKey()) {
            status(t("err.selectPackIpnsKey"));
            return;
        }
        withConfirmedKeyExport(probe -> {
            var approval = new PackageService.KeyExportApproval(probe.endpoint(), probe.peerId(), probe.peerUnknown());
            submit(null, token -> {
                new PackageService(dataDir, gameRoot).importKeyToKubo(profile.keyId(), approval);
                return readLocal();
            }, loaded -> {
                peerChangedUnconfirmed = false;
                applyLocal(loaded, false);
                status(t("st.keyImported", profile.displayName() + " " + profile.ipnsId()));
            });
        });
    }

    private void publish() {
        if (blockIfConnectionDirty()) return;
        String folder = folderField.getText().trim();
        if (folder.isEmpty()) return;
        PublisherProfileMeta publisherKey = publisherKeyBox.getValue();
        if (publisherKey == null || !publisherKey.isPublisher()) {
            warnAlert(t("err.selectPublisherKey"));
            return;
        }
        boolean keep = keepBox.isSelected(), ipns = ipnsBox.isSelected();
        PublisherProfileMeta ipnsKey = ipns ? ipnsKeyBox.getValue() : null;
        if (ipns && (ipnsKey == null || !ipnsKey.isPackageKey())) {
            warnAlert(t("err.selectPackIpnsKey"));
            return;
        }
        if (isMetadataFormDirty()) {
            warnAlert(t("st.saveTomlFirst"));
            return;
        }
        String base = !nameField.getText().isBlank() ? nameField.getText().trim()
                : Objects.toString(Path.of(folder).getFileName(), folder);
        String id = idField.getText().trim();
        String displayName = id.isEmpty() || id.equals(base) ? base : base + " (" + id + ")";
        var req = new PublishRequest(folder, publisherKey.keyId(),
                ipns ? ipnsKey.keyId() : null,
                ipns ? ipnsKey.displayName() : "",
                keep, ipns);
        startPublish(new PublishJob(req, displayName));
    }

    private void warnAlert(String message) {
        status(message);
        var alert = new Alert(Alert.AlertType.WARNING, message, ButtonType.OK);
        alert.initOwner(window());
        alert.setHeaderText(null);
        alert.showAndWait();
    }

    /** Confirms the key export target first when IPNS is requested, then runs the job. */
    private void startPublish(PublishJob job) {
        if (blockIfConnectionDirty()) return;
        if (!job.req.ipns()) {
            runPublish(job, null);
            return;
        }
        withConfirmedKeyExport(probe -> runPublish(job, probe));
    }

    private void retryPublish(PublishBanner.Row row) {
        startPublish(jobOf(row));
    }

    private static PublishJob jobOf(PublishBanner.Row row) {
        return (PublishJob) row.tag();
    }

    private void runPublish(PublishJob job, Probe verifiedProbe) {
        var req = job.req;
        String folder = req.folder();
        boolean keep = req.keep(), ipns = req.ipns();
        String displayName = job.displayName;
        job.result = null;
        job.token = null;
        job.cancelRequested = false;
        // Stage 1 (CID issuance) starts; a result of another folder is cleared, one of the same folder is kept.
        publishFlow.started(folder);
        showPublishResult();
        if (job.row == null) job.row = publishBanner.addRow(displayName, job);
        var row = job.row;
        row.showProgress(PublishBanner.Stage.WAITING, "", -1.0);
        var lastUiMs = new java.util.concurrent.atomic.AtomicLong(0L);
        PackagePublisher.PublishProgress progress = (stage, done, total, bytes, totalBytes, detail) -> {
            long now = System.currentTimeMillis();
            boolean force = stage != PackagePublisher.PublishStage.UPLOADING
                    || (totalBytes > 0 ? bytes >= totalBytes : (total > 0 && done >= total));
            long prev = lastUiMs.get();
            if (!force && (now - prev < 180L || !lastUiMs.compareAndSet(prev, now))) return;
            if (force) lastUiMs.set(now);
            PublishBanner.Stage rowStage;
            String rowDetail;
            String label;
            double pct;
            switch (stage) {
                case SIGNING -> {
                    rowStage = PublishBanner.Stage.SIGNING; rowDetail = "";
                    label = t("pub.signing", displayName); pct = -1.0;
                }
                case UPLOADING -> {
                    rowStage = PublishBanner.Stage.UPLOADING;
                    rowDetail = t("pub.d.uploading", done, total, formatBytes(bytes), formatBytes(totalBytes));
                    label = t("pub.uploading", displayName, done, total, formatBytes(bytes), formatBytes(totalBytes));
                    double frac = totalBytes > 0 ? (double) bytes / totalBytes
                            : (total > 0 ? (double) done / total : 0.0);
                    pct = Math.max(0.05, Math.min(0.80, 0.05 + 0.75 * frac));
                }
                case MFS_LINKING -> {
                    rowStage = PublishBanner.Stage.MFS; rowDetail = "";
                    label = t("pub.mfs", displayName); pct = 0.85;
                }
                case IPNS_PUBLISHING -> {
                    rowStage = PublishBanner.Stage.IPNS; rowDetail = "";
                    label = t("pub.ipns", displayName); pct = -1.0;
                }
                default -> {
                    rowStage = PublishBanner.Stage.SIGNING; rowDetail = "";
                    label = t("st.publishing"); pct = -1.0;
                }
            }
            fx(() -> {
                publishFlow.progressed(stage);
                row.showProgress(rowStage, rowDetail, pct);
            });
            status(label);
        };
        submit(t("st.publishing"), token -> {
            job.token = token;
            if (job.cancelRequested) token.cancel();
            token.throwIfCancelled();
            long t0 = DebugLog.isEnabled() ? System.nanoTime() : 0L;
            PackageService.KeyExportApproval approval = verifiedProbe == null ? null
                    : new PackageService.KeyExportApproval(
                            verifiedProbe.endpoint(), verifiedProbe.peerId(), verifiedProbe.peerUnknown());
            try {
                var result = PackagePublisher.publish(dataDir, gameRoot, Path.of(folder),
                        req.publisherKeyId(), ipns ? req.ipnsKeyId() : null,
                        keep, ipns, null, approval, token, null, progress, false);
                DebugLog.logElapsed("gui.publish", t0, "id=" + result.id() + " cid=" + result.cid()
                        + " ipns=" + result.ipnsPublished() + " mfs=" + result.mfsPath()
                        + " warnings=" + result.warnings().size());
                // The CID is committed from here on: a failed local re-read must not turn it into FAILED.
                return new PublishOutcome(result, GuiHelpers.refreshAfterSync(this::readLocal), null,
                        PackagePublisher.PublishOutcomeReason.OK);
            } catch (PackagePublisher.PartialPublishException partial) {
                DebugLog.logElapsed("gui.publish.partial", t0, "id=" + partial.partialResult().id()
                        + " cid=" + partial.partialResult().cid() + " err=" + PanelText.message(partial.getCause()));
                return new PublishOutcome(partial.partialResult(), GuiHelpers.refreshAfterSync(this::readLocal),
                        partial.getCause() == null ? partial : partial.getCause(), partial.reason());
            }
        }, done -> {
            var res = done.result();
            var info = PublishedInfo.from(res, req.publisherKeyId(), req.ipnsKeyId(), req.ipnsKeyName());
            job.result = info;
            var stage = publishFlow.committed(folder, info, ipns, done.ipnsError() != null);
            showPublishResult();
            // A failed post-commit re-read keeps the committed result and only adds a warning.
            Exception refreshError = done.refresh().error();
            String refreshNote = refreshError == null ? ""
                    : " · " + t("pub.refreshFailed", PanelText.message(refreshError));
            if (refreshError == null) applyLocal(done.refresh().value(), false);
            boolean ipnsActive = info.hasActiveIpns();
            if (done.ipnsError() != null) {
                String detail = partialDetail(res.cid(), done.reason(), done.ipnsError());
                row.showOutcome(PublishBanner.Stage.PARTIAL, detail, !info.ipnsKeyId().isBlank(), true, ipnsActive, false);
                status(displayName + " · " + detail + refreshNote);
                return;
            }
            if (stage == PublishFlowModel.Stage.PARTIAL) {
                // IPNS_STALE: the CID is committed but the IPNS pointer was deliberately not updated.
                String detail = t("pub.ipnsStale", shortCid(res.cid()));
                row.showOutcome(PublishBanner.Stage.PARTIAL, detail, !info.ipnsKeyId().isBlank(), true, ipnsActive, false);
                status(displayName + " · " + detail + refreshNote);
                return;
            }
            if (ipns) peerChangedUnconfirmed = false;
            String warnings = PanelText.formatMessages(locale, res.warningMessages(), "; ");
            if (!warnings.isBlank()) {
                row.showOutcome(PublishBanner.Stage.DONE, t("pub.d.warnMfs", shortCid(res.cid()), warnings),
                        false, true, ipnsActive, false);
                status(t("pub.warnMfs", res.name(), shortCid(res.cid()), warnings) + refreshNote);
            } else {
                row.showOutcome(PublishBanner.Stage.DONE,
                        t(res.ipnsPublished() ? "pub.d.okIpns" : "pub.d.ok", shortCid(res.cid())),
                        false, true, ipnsActive, false);
                status(t("st.published", res.cid()) + refreshNote);
            }
        }, err -> {
            // Before the CID commit: a cancel clears the Step 3 result, a failure keeps the previous one. A user
            // cancel wins over the error type (e.g. InterruptedIOException while waiting for the data lock).
            boolean cancelled = publishFlow.aborted(job.cancelRequested || err instanceof KuboClient.CancelledException)
                    == PublishFlowModel.Stage.CANCELLED;
            showPublishResult();
            row.showOutcome(cancelled ? PublishBanner.Stage.CANCELLED : PublishBanner.Stage.FAILED,
                    cancelled ? "" : PanelText.message(err), false, false, false, true);
            status(displayName + " · " + (cancelled ? t("pub.cancelled") : t("pub.failed", PanelText.message(err))));
        });
    }

    private String partialDetail(String cid, PackagePublisher.PublishOutcomeReason reason, Throwable err) {
        String shortCid = shortCid(cid);
        return switch (reason) {
            case CANCELLED -> t("pub.partialCancelled", shortCid);
            case REMOTE_OUTCOME_UNKNOWN -> t("pub.partialUnknown", shortCid, PanelText.message(err));
            default -> t("pub.partialIpns", shortCid, PanelText.message(err));
        };
    }

    private static PackagePublisher.PublishOutcomeReason reasonOf(Throwable err) {
        if (err instanceof KuboClient.CancelledException) return PackagePublisher.PublishOutcomeReason.CANCELLED;
        if (err instanceof KuboClient.RemoteOutcomeUnknownException)
            return PackagePublisher.PublishOutcomeReason.REMOTE_OUTCOME_UNKNOWN;
        return PackagePublisher.PublishOutcomeReason.FAILED;
    }

    private void retryIpnsOnly(PublishBanner.Row row) {
        if (blockIfConnectionDirty()) return;
        var job = jobOf(row);
        var pub = job.result;
        if (pub == null || pub.cid().isBlank() || pub.ipnsKeyId().isBlank()) return;
        String ipnsKeyRef = pub.ipnsKeyId();
        withConfirmedKeyExport(probe -> {
            var approval = new PackageService.KeyExportApproval(probe.endpoint(), probe.peerId(), probe.peerUnknown());
            job.token = null;
            job.cancelRequested = false;
            row.showProgress(PublishBanner.Stage.IPNS, "", -1.0);
            submit(t("pub.ipns", pub.name()), token -> {
                job.token = token;
                if (job.cancelRequested) token.cancel();
                token.throwIfCancelled();
                long t0 = DebugLog.isEnabled() ? System.nanoTime() : 0L;
                String ipnsId = PackagePublisher.publishIpnsOnly(dataDir, gameRoot, pub.id(), pub.cid(),
                        ipnsKeyRef, null, approval, token, null);
                DebugLog.logElapsed("gui.publish.ipns_retry", t0, "id=" + pub.id() + " cid=" + pub.cid() + " ipns=" + ipnsId);
                return Map.entry(ipnsId, readLocal());
            }, done -> {
                peerChangedUnconfirmed = false;
                String ipnsId = done.getKey();
                var updated = pub.withIpnsPublished(ipnsId);
                job.result = updated;
                publishFlow.ipnsRetried(updated);
                showPublishResult();
                applyLocal(done.getValue(), false);
                String msg = t("pub.ipnsRetried", ipnsId);
                row.showOutcome(PublishBanner.Stage.DONE, msg, false, true, updated.hasActiveIpns(), false);
                status(msg);
            }, err -> {
                publishFlow.ipnsRetryFailed();
                String detail = partialDetail(pub.cid(), reasonOf(err), err);
                row.showOutcome(PublishBanner.Stage.PARTIAL, detail, true, true, pub.hasActiveIpns(), false);
                status(job.displayName + " · " + detail);
            });
        });
    }

    private void cancelPublish(PublishBanner.Row row) {
        var job = jobOf(row);
        job.cancelRequested = true;
        var token = job.token;
        if (token != null) token.cancel();
        row.markCancelling(t("pub.cancelling"));
        status(t("pub.cancelling"));
    }

    /** Step 3 Copy and the banner's Copy both copy the share address: ipns://… while IPNS is active, else the CID. */
    private void copyShareAddress(PublishedInfo pub) {
        String address = pub == null ? "" : pub.shareAddress();
        if (address.isBlank()) return;
        copyTextToClipboard(address);
        status(t("st.copied", address.startsWith("ipns://") ? address : shortCid(address)));
    }

    /** Renders the Step 3 CID field and actions from {@link #publishFlow}. */
    private void showPublishResult() {
        if (cidField != null) cidField.setText(publishFlow.cidText());
        updatePublishResultButtons();
    }

    /** Step 3 actions exist only for a committed CID of the selected folder. */
    private void updatePublishResultButtons() {
        if (publishCopyBtn == null || publishAddSubBtn == null) return;
        boolean has = publishFlow.lastPublish() != null;
        publishCopyBtn.setDisable(!has);
        publishCopyBtn.setText(t(publishFlow.hasActiveIpns() ? "btn.copyIpns" : "btn.copy"));
        publishAddSubBtn.setDisable(busy > 0 || !has);
    }

    private void copyTextToClipboard(String text) {
        if (text == null || text.isBlank()) return;
        var content = new ClipboardContent();
        content.putString(text);
        Clipboard.getSystemClipboard().setContent(content);
    }

    private static String shortCid(String cid) {
        if (cid == null || cid.length() <= 18) return Objects.toString(cid, "");
        return cid.substring(0, 10) + "…" + cid.substring(cid.length() - 6);
    }

    private void addPublishedSubscription(PublishedInfo pub) {
        if (pub == null) return;
        String source = pub.shareAddress();
        boolean exists = local != null && local.cfg().subscriptions.stream().anyMatch(s -> s.id().equals(pub.id()));
        if (exists && !confirm(t("dlg.replaceSub", pub.id(), source))) return;
        submit(null, token -> {
            var current = ChickPkgConfig.load(dataDir).subscriptions.stream()
                    .filter(s -> s.id().equals(pub.id())).findFirst().orElse(null);
            if (current != null) {
                if (!exists) throw new IOException("Subscription '" + pub.id() + "' was added meanwhile; retry to confirm");
                // Same contract as the CLI: an explicit, confirmed conversion that resets signer trust when needed.
                var kind = "cid".equals(KuboClient.parseAddress(source).kind())
                        ? ChickPkgConfig.SourceKind.snapshot : ChickPkgConfig.SourceKind.subscription;
                new PackageService(dataDir, gameRoot).convertSubscriptionSource(pub.id(), source, kind,
                        current.mode(), true);
            } else {
                String name = PathSafety.validatePackageName(pub.name());
                ChickPkgConfig.update(dataDir, cfg -> {
                    if (cfg.subscriptions.stream().anyMatch(s -> s.id().equals(pub.id())))
                        throw new IOException("Subscription '" + pub.id() + "' was added meanwhile; retry to confirm");
                    cfg.subscriptions.add(new ChickPkgConfig.Subscription(pub.id(), name, source, true));
                });
            }
            return readLocal();
        }, loaded -> {
            applyLocal(loaded, false);
            status(t("st.saved") + ": " + source);
        });
    }

    // ---- worker plumbing ----

    /** Runs a job on the serialized worker. */
    private <T> void submit(String start, Job<T> job, Consumer<T> done) {
        submit(start, job, done, null);
    }

    private <T> void submit(String start, Job<T> job, Consumer<T> done, Consumer<Throwable> onError) {
        if (disposed) return;
        if (start != null) status(start);
        setBusy(+1);
        try {
            worker.execute(() -> {
                if (disposed) {
                    fx(() -> setBusy(-1));
                    return;
                }
                var token = new KuboClient.CancellationToken();
                running = token;
                if (disposed) {
                    token.cancel();
                    running = null;
                    return;
                }
                try {
                    T result = job.run(token);
                    fx(() -> done.accept(result));
                } catch (Throwable e) {
                    DebugLog.logError("gui.job_error", e);
                    if (onError != null) fx(() -> onError.accept(e));
                    else status(t("st.error", PanelText.message(e)));
                } finally {
                    running = null;
                    fx(() -> setBusy(-1));
                }
            });
        } catch (RejectedExecutionException e) {
            setBusy(-1);
        }
    }

    private void setBusy(int delta) {
        busy = Math.max(0, busy + delta);
        boolean now = busy > 0;
        actions.forEach(c -> c.setDisable(now));
        if (publishBanner != null) publishBanner.setBusy(now);
        if (peerChangeBanner != null) peerChangeBanner.setBusy(now);
        if (driftActionBar != null) driftActionBar.setBusy(now);
        updateKuboGating();
        updatePublishResultButtons();
    }

    private void fx(Runnable r) {
        if (disposed) return;
        try {
            Platform.runLater(() -> {
                if (!disposed) r.run();
            });
        } catch (IllegalStateException ignored) {}
    }

    private void status(String message) {
        if (!disposed && statusLabel != null) fx(() -> statusLabel.setText(message));
    }

    // ---- layout helpers ----

    private String t(String key) {
        return PanelText.t(locale, key);
    }

    private String t(String key, Object... args) {
        return PanelText.t(locale, key, args);
    }

    private String orNone(String value) {
        return PanelText.orNone(locale, value);
    }

    private Button action(String text, Runnable handler) {
        Button b = new Button(text);
        b.setOnAction(e -> handler.run());
        actions.add(b);
        return b;
    }

    private void style(Node node, String styleClass) {
        node.getStyleClass().add(styleClass);
        if (styleFallback) node.setStyle(PanelText.fallbackStyle(styleClass));
    }

    private VBox card(Node... children) {
        VBox box = new VBox(8, children);
        style(box, "cp-card");
        return box;
    }

    private HBox header(String title, Node... right) {
        Label label = new Label(title);
        style(label, "cp-section-title");
        HBox box = new HBox(8, label, spacer());
        box.getChildren().addAll(right);
        box.setAlignment(Pos.CENTER_LEFT);
        return box;
    }

    private Label stepTitle(String key) {
        Label label = new Label(t(key));
        style(label, "cp-section-title");
        return label;
    }

    private static Region spacer() {
        Region r = new Region();
        HBox.setHgrow(r, Priority.ALWAYS);
        return r;
    }

    private static GridPane grid() {
        GridPane grid = new GridPane();
        grid.setHgap(8);
        grid.setVgap(6);
        ColumnConstraints labels = new ColumnConstraints(LABEL_WIDTH);
        labels.setPrefWidth(LABEL_WIDTH);
        labels.setHalignment(HPos.RIGHT);
        ColumnConstraints values = new ColumnConstraints();
        values.setHgrow(Priority.ALWAYS);
        values.setFillWidth(true);
        grid.getColumnConstraints().addAll(labels, values);
        return grid;
    }

    private static void addRow(GridPane grid, int row, String label, Node value) {
        grid.add(new Label(label), 0, row);
        grid.add(value, 1, row);
    }

    private Window window() {
        return root == null || root.getScene() == null ? null : root.getScene().getWindow();
    }

    private void chooseDirectory(TextField target, Path fallback) {
        var chooser = new DirectoryChooser();
        File current = target.getText().isBlank() ? null : new File(target.getText().trim());
        if (current != null && !current.isAbsolute()) current = gameRoot.resolve(current.getPath()).toFile();
        File initial = current != null && current.isDirectory() ? current
                : fallback != null && fallback.toFile().isDirectory() ? fallback.toFile() : gameRoot.toFile();
        if (initial.isDirectory()) chooser.setInitialDirectory(initial);
        File picked = chooser.showDialog(window());
        if (picked != null) target.setText(picked.getAbsolutePath());
    }

    private boolean confirm(String message) {
        return confirmOn(window(), message);
    }

    private boolean confirmOn(Window owner, String message) {
        var alert = new Alert(Alert.AlertType.CONFIRMATION, message, ButtonType.OK, ButtonType.CANCEL);
        alert.initOwner(owner);
        alert.setHeaderText(null);
        return alert.showAndWait().filter(b -> b == ButtonType.OK).isPresent();
    }
}
