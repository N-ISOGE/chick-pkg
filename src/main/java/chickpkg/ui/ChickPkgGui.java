package chickpkg.ui;

import chickpkg.crypto.ChickPkgKeyStore;
import chickpkg.ipfs.KuboClient;
import chickpkg.ipfs.PathSafety;
import chickpkg.pkg.BgaClassifier;
import chickpkg.pkg.ChickPkgConfig;
import chickpkg.pkg.ChickPkgConfig.Seeding;
import chickpkg.pkg.ChickPkgToml;
import chickpkg.pkg.PackagePublisher;
import chickpkg.pkg.PackageService;
import chickpkg.util.DebugLog;
import javafx.application.Platform;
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
import java.util.function.Consumer;

/**
 * Standalone JavaFX 17 settings and publishing window launched via {@code --gui}.
 * Opening the window reads only local config, state and keystore files;
 * Kubo is contacted only from explicit user actions on one serialized background worker.
 */
public final class ChickPkgGui {
    private static final double LABEL_WIDTH = 102;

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
    private Button syncBtn, unpinBtn, removeBtn, detachMfsBtn;
    private Label statusLabel;

    private Local local;
    private PackageService.ReconcileReport report;
    private PackagePublisher.PublishResult lastPublish;
    private final Set<String> expanded = new HashSet<>();
    /** Optimistic-concurrency token and form snapshot captured when chick-pkg.toml was last scanned or saved. */
    private String loadedSourceSha256 = "";
    private FormSnapshot loadedFormSnapshot;
    private boolean loadedExists;

    private VBox root;
    private Label badge;
    private TextField rpcField, tokenField, saveField;
    private Label summaryLabel, legacyHint, policyHint;
    private PublishBanner publishBanner;
    private TreeView<PackageTreeRow> tree;
    private TextField addName, addSource;
    private ComboBox<Seeding> seedingBox;
    private CheckBox bgaBox, preserveBox, debugBox;
    private TextField folderField, idField, nameField, versionField, eventField, cidField;
    private TextArea authorsArea;
    private CheckBox stagefileBox, absorbNestedBox, keepBox, ipnsBox;
    private ComboBox<String> keyBox;

    /** Snapshot of local files; collected off the JavaFX thread. */
    private record Local(ChickPkgConfig cfg, String rpcUrl, ChickPkgConfig.State state, List<String> keys,
            Path ipfsRoot, Set<String> installedDirs) {}

    private record PublishRequest(String folder, String keyName, boolean keep, boolean ipns) {}

    private record PublishOutcome(PackagePublisher.PublishResult result, Local local, Throwable ipnsError,
            PackagePublisher.PublishOutcomeReason reason) {}

    /** Metadata form values compared against what was last loaded from or saved to chick-pkg.toml. */
    private record FormSnapshot(String folder, String id, String name, String version, List<String> authors,
            String event, boolean stagefile, boolean absorbNested) {}

    /** One publish attempt shown as a banner row; retries reuse the same job and row. */
    private static final class PublishJob {
        final PublishRequest req;
        final String displayName;
        PublishBanner.Row row;
        PackagePublisher.PublishResult result;
        volatile KuboClient.CancellationToken token;
        volatile boolean cancelRequested;

        PublishJob(PublishRequest req, String displayName) {
            this.req = req;
            this.displayName = displayName;
        }
    }

    private interface Job<T> { T run(KuboClient.CancellationToken token) throws Exception; }

    public ChickPkgGui() {}

    /** Starts the JavaFX runtime and shows the standalone settings window. */
    public static void launch(Path dataDir, Path gameRoot) {
        Locale loc = Locale.getDefault() == null ? Locale.ENGLISH : Locale.getDefault();
        Path resolvedData = dataDir == null ? ChickPkgConfig.defaultDataDir() : dataDir.toAbsolutePath().normalize();
        Path resolvedGame = gameRoot == null ? Path.of("").toAbsolutePath().normalize()
                : gameRoot.toAbsolutePath().normalize();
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

        BorderPane frame = new BorderPane(scroll);
        frame.setBottom(bottom);
        try {
            frame.getStylesheets().add(PanelText.stylesheetDataUrl());
        } catch (RuntimeException e) {
            styleFallback = true;
        }

        configInputs.forEach(c -> c.setDisable(true));
        updateSelectionButtons();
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
        ButtonType close = new ButtonType(t("btn.close"), ButtonBar.ButtonData.YES);
        ButtonType cancel = ButtonType.CANCEL;
        var alert = new Alert(Alert.AlertType.CONFIRMATION, t("dlg.unsavedConn"), close, cancel);
        alert.initOwner(owner);
        alert.setHeaderText(null);
        return alert.showAndWait().orElse(cancel) == close;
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
        configInputs.addAll(List.of(rpcField, tokenField, saveField, browse));
        HBox saveRow = new HBox(6, saveField, browse);
        HBox.setHgrow(saveField, Priority.ALWAYS);
        GridPane grid = grid();
        addRow(grid, 0, t("lbl.rpc"), rpcField);
        addRow(grid, 1, t("lbl.token"), tokenField);
        addRow(grid, 2, t("lbl.save"), saveRow);
        return card(header(t("title.conn"), badge, check), grid);
    }

    // ---- Card 2: subscriptions & packages ----

    private Node subscriptionsCard() {
        summaryLabel = new Label();
        style(summaryLabel, "cp-hint");
        syncBtn = action(t("btn.sync"), this::syncNow);
        unpinBtn = action(t("btn.unpin"), this::unpinSelected);
        unpinBtn.setTooltip(new Tooltip(t("tip.unpin")));
        removeBtn = action(t("btn.remove"), this::removeSelected);
        removeBtn.setTooltip(new Tooltip(t("tip.remove")));
        detachMfsBtn = action(t("btn.detachMfs"), this::detachMfsSelected);
        detachMfsBtn.setTooltip(new Tooltip(t("tip.detachMfs")));
        HBox toolbar = new HBox(6, syncBtn, unpinBtn, detachMfsBtn, new Separator(Orientation.VERTICAL), removeBtn);
        toolbar.setAlignment(Pos.CENTER_LEFT);

        legacyHint = new Label(t("hint.legacy"));
        legacyHint.setWrapText(true);
        style(legacyHint, "cp-hint");
        legacyHint.setVisible(false);
        legacyHint.setManaged(false);

        tree = new TreeView<>();
        tree.setShowRoot(false);
        tree.setPrefHeight(220);
        tree.getSelectionModel().selectedItemProperty().addListener((o, a, b) -> updateSelectionButtons());
        VBox.setVgrow(tree, Priority.ALWAYS);

        addName = new TextField();
        addName.setPromptText(t("lbl.name"));
        addName.setPrefWidth(140);
        addSource = new TextField();
        addSource.setPromptText(t("lbl.source"));
        HBox.setHgrow(addSource, Priority.ALWAYS);
        Button add = action(t("btn.add"), this::addSubscription);
        HBox addBar = new HBox(6, addName, addSource, add);
        addBar.setAlignment(Pos.CENTER_LEFT);

        return card(header(t("title.subs"), summaryLabel), toolbar, legacyHint, tree, addBar);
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
        Button browse = new Button(t("btn.browse"));
        browse.setOnAction(e -> chooseDirectory(folderField, gameRoot));
        Button scan = action(t("btn.scan"), this::scanFolder);
        HBox folderRow = new HBox(6, folderField, browse, scan);
        HBox.setHgrow(folderField, Priority.ALWAYS);
        idField = new TextField();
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

        keyBox = new ComboBox<>();
        keyBox.setPrefWidth(180);
        Button newKey = action(t("btn.newKey"), this::newKey);
        Button importKey = action(t("btn.importKey"), this::importKey);
        HBox keyRow = new HBox(6, keyBox, newKey, importKey);
        keyRow.setAlignment(Pos.CENTER_LEFT);
        keepBox = new CheckBox(t("chk.keep"));
        keepBox.setSelected(true);
        ipnsBox = new CheckBox(t("chk.ipns"));
        Button publish = action(t("btn.publish"), this::publish);
        HBox publishRow = new HBox(12, keepBox, ipnsBox, spacer(), publish);
        publishRow.setAlignment(Pos.CENTER_LEFT);
        Label keyBackupHint = new Label(t("hint.keyBackup", dataDir.resolve("keys")));
        style(keyBackupHint, "cp-hint");
        keyBackupHint.setWrapText(true);
        GridPane step2 = grid();
        addRow(step2, 0, t("lbl.key"), keyRow);
        step2.add(keyBackupHint, 1, 1);
        step2.add(publishRow, 1, 2);

        cidField = new TextField();
        cidField.setEditable(false);
        Button copy = new Button(t("btn.copy"));
        copy.setOnAction(e -> copyCidToClipboard(cidField.getText()));
        Button addSub = action(t("btn.addSub"), () -> addPublishedSubscription(lastPublish));
        HBox cidRow = new HBox(6, cidField, copy, addSub);
        HBox.setHgrow(cidField, Priority.ALWAYS);
        GridPane step3 = grid();
        addRow(step3, 0, t("lbl.cid"), cidRow);

        publishBanner = new PublishBanner(
                locale,
                this::cancelPublish,
                this::retryIpnsOnly,
                row -> {
                    var res = jobOf(row).result;
                    if (res != null) copyCidToClipboard(res.cid());
                },
                row -> addPublishedSubscription(jobOf(row).result),
                this::retryPublish);

        VBox content = new VBox(8, publishBanner.node(), stepTitle("step.source"), step1, new Separator(),
                stepTitle("step.sign"), step2, new Separator(), stepTitle("step.result"), step3);
        TitledPane pane = new TitledPane(t("title.publish"), content);
        pane.setExpanded(false);
        pane.setAnimated(false);
        return pane;
    }

    // ---- local state ----

    private Local readLocal() throws IOException {
        var cfg = ChickPkgConfig.load(dataDir);
        var state = ChickPkgConfig.State.load(dataDir);
        List<String> keys = new ArrayList<>();
        for (var key : ChickPkgKeyStore.listKeys(dataDir)) keys.add(key.name());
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
        return new Local(cfg, Objects.toString(kubo.get("rpc_url"), ""), state, keys, ipfsRoot, installed);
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
        String selectedKey = keyBox.getValue();
        keyBox.getItems().setAll(loaded.keys());
        if (selectedKey != null && loaded.keys().contains(selectedKey)) keyBox.setValue(selectedKey);
        else if (keyBox.getValue() == null && !loaded.keys().isEmpty()) keyBox.setValue(loaded.keys().get(0));
        rebuildTree();
    }

    private void connectionEdited() {
        if (populating || !initialLoaded) return;
        connectionDirty = true;
        editGeneration++;
        checkGeneration++;
        if (report != null) {
            report = null;
            rebuildTree();
        }
        updateBadge();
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
        if (invalidatesCheck) {
            checkGeneration++;
            if (report != null) {
                report = null;
                updateBadge();
            }
        }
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

    private void autoSaveSaveFolder() {
        if (populating || !initialLoaded) return;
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

    private void savePending(PendingSave save) throws IOException {
        if (save == null) return;
        ChickPkgConfig.update(dataDir, save.edit());
        fx(() -> {
            if (editGeneration == save.generation()) connectionDirty = false;
        });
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
            boolean seeding = entry != null ? !"UNPINNED".equals(entry.seedingState())
                    : pins != null ? !pins.pinnedCid.isBlank() || !pins.directPins.isEmpty()
                    : rec != null && rec.seedingState() != ChickPkgConfig.SeedingState.UNPINNED;
            if (seeding) seedingCount++;
            List<String> drifts = entry == null ? List.of() : entry.drifts().stream().map(Enum::name).toList();
            String lifecycle = ChickPkgConfig.lifecycleOf(sub, rec).name();
            var item = new TreeItem<>(new PackageTreeRow(PanelText.subscriptionSummary(locale, sub.name(), lifecycle,
                    entry != null, drifts, PanelText.seedingLabel(locale, cfg.seeding)), sub.id(), null));
            Consumer<String> row = text -> item.getChildren().add(new TreeItem<>(new PackageTreeRow(text, sub.id(), null)));
            row.accept(t("row.source") + ": " + sub.source());
            row.accept(t("row.root") + ": " + orNone(rec == null ? "" : rec.lastCid));
            row.accept(t("row.pin") + ": " + (entry == null ? unchecked
                    : orNone(entry.pinnedCid()) + " (" + entry.seedingState() + ")"));
            String mfsPath = entry != null ? entry.mfsPath() : pins == null ? "" : pins.mfsPath;
            if (cfg.seeding != Seeding.full_pack && mfsPath.isBlank()) {
                row.accept(t("row.mfs") + ": " + t("none"));
            } else {
                String recorded = entry != null ? entry.mfsCid() : pins == null ? "" : pins.mfsCid;
                row.accept(t("row.mfs") + ": " + orNone(mfsPath) + " · " + orNone(recorded) + " → "
                        + (entry == null ? unchecked : orNone(entry.actualMfsCid())));
            }
            String name = rec == null || rec.name == null ? sub.name() : rec.name;
            String localStatus = rec == null || rec.lastCid == null || rec.lastCid.isBlank() ? "unsynced"
                    : (entry != null && entry.localDrift()) || !local.installedDirs().contains(sub.id())
                    ? "local_missing" : "installed";
            row.accept(t("row.local") + ": " + local.ipfsRoot().resolve(name) + " · " + localStatus);
            row.accept(t("row.peer") + ": " + orNone(peerId) + " · " + t("row.checked") + ": "
                    + PanelText.time(locale, checkedAt));
            row.accept(t("row.drift") + ": " + (entry == null ? unchecked
                    : drifts.isEmpty() ? t("none") : String.join(", ", drifts)));
            if (entry != null) entry.details().forEach(d -> row.accept("· " + d));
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
                Consumer<String> row = text -> item.getChildren().add(new TreeItem<>(new PackageTreeRow(text, null, pub.id)));
                row.accept(t("lbl.cid") + ": " + orNone(pub.cid));
                String mfsPath = entry != null ? entry.mfsPath() : pins == null ? "" : pins.mfsPath;
                row.accept(t("row.mfs") + ": " + orNone(mfsPath)
                        + (mfsPath.isBlank() ? "" : " → " + (entry == null ? unchecked : orNone(entry.actualMfsCid()))));
                row.accept(t("row.pin") + ": " + (entry == null ? unchecked : orNone(entry.pinnedCid())));
                if (pub.ipnsPublished) row.accept("IPNS: " + pub.ipnsId);
                if (entry != null) entry.details().forEach(d -> row.accept("· " + d));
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
        boolean disabled = busy > 0;
        var row = selected();
        boolean isPublished = row != null && row.publishedId() != null && row.subscriptionId() == null;
        boolean hasTarget = row != null && (row.subscriptionId() != null || row.publishedId() != null);
        boolean isSub = row != null && row.subscriptionId() != null;
        syncBtn.setDisable(disabled || isPublished);
        unpinBtn.setDisable(disabled || !hasTarget);
        removeBtn.setDisable(disabled || !isSub);
        detachMfsBtn.setDisable(disabled || !hasMfsDrift(row));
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
        if (report == null) badge.setText(t("badge.unchecked"));
        else badge.setText(PanelText.badge(locale, report.nodeState().name(), report.kuboVersion(),
                report.peerId(), report.peerChanged()));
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
        boolean alreadyPeerChanged = (report != null && report.peerChanged());
        long t0 = DebugLog.isEnabled() ? System.nanoTime() : 0L;
        submit(t("st.checking"), token -> {
            ChickPkgConfig transientCfg = null;
            if (edit != null) {
                var copy = ChickPkgConfig.load(dataDir);
                edit.edit().apply(copy);
                transientCfg = ChickPkgConfig.fromMap(copy.toMap(null));
            }
            var svc = new PackageService(dataDir, gameRoot);
            var rep = svc.reconcile(transientCfg, null, false, token);
            boolean applied = false;
            boolean reachable = rep.nodeState() == PackageService.NodeReconcileState.ONLINE
                    || (rep.nodeState() == PackageService.NodeReconcileState.DEGRADED
                            && rep.kuboVersion() != null && !rep.kuboVersion().isBlank());
            if (edit != null && reachable) {
                savePending(edit);
                applied = true;
                // Record the explicitly applied node as the active peer so subsequent checks do not stick on PEER_CHANGED,
                // while keeping keyExportPendingPeerId armed in state.json for private key export confirmation.
                if (rep.peerChanged() && !rep.peerId().isBlank()) {
                    svc.acknowledgePeer(rep.peerId());
                }
            } else if (edit == null && alreadyPeerChanged && rep.peerChanged()
                    && reachable
                    && !rep.peerId().isBlank()) {
                svc.acknowledgePeer(rep.peerId());
                rep = svc.reconcile(null, false, token);
            }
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
            status((applied ? t("st.connApplied") : t("st.checked")) + " · " + badge.getText());
        });
    }

    private void syncNow() {
        var row = selected();
        if (row != null && row.publishedId() != null && row.subscriptionId() == null) return;
        String target = row == null ? null : row.subscriptionId();
        long gen = checkGeneration;
        long t0 = DebugLog.isEnabled() ? System.nanoTime() : 0L;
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
                    if (total > 0) status(t("st.syncingFiles", doneFiles.get(), total, formatBytes(bytesWritten)));
                    else status(t("st.syncingBytes", formatBytes(bytesWritten)));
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
                    status(t("st.syncingFiles", completed, total, formatBytes(totalBytes)));
                }
            }
        };
        submit(t("st.syncing"), token -> {
            var results = new PackageService(dataDir, gameRoot).syncSubscriptions(target, token, progress);
            DebugLog.logElapsed("gui.sync", t0, "target=" + Objects.toString(target, "*") + " count=" + results.size());
            for (var s : results) s.warnings().forEach(w -> status(s.name() + ": " + w));
            status(t("st.synced", results.size()));
            return reconcileAndRead(token);
        }, result -> applyChecked(result, gen));
    }

    private static String formatBytes(long bytes) {
        if (bytes < 1024L) return bytes + " B";
        if (bytes < 1024L * 1024L) return String.format(Locale.ROOT, "%.1f KB", bytes / 1024.0);
        return String.format(Locale.ROOT, "%.1f MB", bytes / (1024.0 * 1024.0));
    }

    private void unpinSelected() {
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
            status(t(confirmed ? "st.unpinned" : "st.unpinUnverified", id)
                    + (result.warning().isBlank() ? "" : " · " + result.warning()));
            return reconcileAndRead(token);
        }, result -> applyChecked(result, gen));
    }

    private record RemoveOutcome(PackageService.RemoveResult result, Local local) {}

    private void removeSelected() {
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
            status(t("st.removed", name) + (res.warning().isBlank() ? "" : " · " + res.warning()));
        });
    }

    private void detachMfsSelected() {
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

    private void addSubscription() {
        String source = addSource.getText().trim();
        String name = addName.getText().trim();
        if (source.isEmpty()) {
            status(t("st.error", t("err.source")));
            return;
        }
        submit(null, token -> {
            KuboClient.parseAddress(source);
            ChickPkgConfig.update(dataDir, cfg -> {
                var ids = cfg.subscriptions.stream().map(ChickPkgConfig.Subscription::id).toList();
                String id = PanelText.subscriptionId(name, source, ids);
                cfg.subscriptions.add(new ChickPkgConfig.Subscription(id,
                        PathSafety.validatePackageName(name.isEmpty() ? id : name), source, true));
            });
            return readLocal();
        }, loaded -> {
            addName.clear();
            addSource.clear();
            applyLocal(loaded, false);
            status(t("st.saved"));
        });
    }

    private void scanFolder() {
        String folder = folderField.getText().trim();
        if (folder.isEmpty()) return;
        submit(null, token -> {
            Path dir = Path.of(folder);
            var meta = PackagePublisher.readMetadata(dir);
            String files = "";
            if (Boolean.TRUE.equals(meta.get("exists"))) {
                var scan = BgaClassifier.scanLocalPackage(dir);
                files = " · " + scan.files().size() + " files";
                scan.cp932Warnings().forEach(w -> status("CP932: " + w));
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

    private void newKey() {
        var nameInput = new TextField();
        nameInput.setPrefColumnCount(24);
        var scopeBox = new ComboBox<ChickPkgToml.KeyScope>();
        scopeBox.getItems().setAll(ChickPkgToml.KeyScope.values());
        scopeBox.setValue(ChickPkgToml.KeyScope.publisher);
        scopeBox.setMaxWidth(Double.MAX_VALUE);
        scopeBox.setConverter(new StringConverter<>() {
            @Override public String toString(ChickPkgToml.KeyScope s) {
                return s == null ? "" : t(s == ChickPkgToml.KeyScope.package_scope ? "scope.package" : "scope.publisher");
            }
            @Override public ChickPkgToml.KeyScope fromString(String s) { return null; }
        });
        GridPane form = grid();
        addRow(form, 0, t("dlg.newKey"), nameInput);
        addRow(form, 1, t("lbl.keyScope"), scopeBox);

        var dialog = new Dialog<ButtonType>();
        dialog.initOwner(window());
        dialog.setTitle(t("btn.newKey"));
        dialog.setHeaderText(null);
        dialog.getDialogPane().setContent(form);
        dialog.getDialogPane().getButtonTypes().addAll(ButtonType.OK, ButtonType.CANCEL);
        Node ok = dialog.getDialogPane().lookupButton(ButtonType.OK);
        ok.setDisable(true);
        nameInput.textProperty().addListener((o, a, text) -> ok.setDisable(text.isBlank()));
        Platform.runLater(nameInput::requestFocus);
        if (dialog.showAndWait().filter(b -> b == ButtonType.OK).isEmpty()) return;
        String name = nameInput.getText().trim();
        var scope = scopeBox.getValue() == null ? ChickPkgToml.KeyScope.publisher : scopeBox.getValue();
        if (name.isEmpty()) return;
        submit(null, token -> {
            ChickPkgKeyStore.generateKey(dataDir, name, scope);
            return readLocal();
        }, loaded -> {
            applyLocal(loaded, false);
            keyBox.setValue(name);
        });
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

    private void importKey() {
        String keyName = keyBox.getValue();
        if (keyName == null) return;
        boolean unconfirmed = peerChangedUnconfirmed;
        submit(t("st.checking"), token -> probeForKeyExport(unconfirmed), probe -> {
            if (!confirmKeyExport(probe)) return;
            var approval = new PackageService.KeyExportApproval(probe.endpoint(), probe.peerId(), probe.peerUnknown());
            submit(null, token -> {
                var key = ChickPkgKeyStore.loadKey(dataDir, keyName);
                new PackageService(dataDir, gameRoot).importKeyToKubo(key, approval);
                return key.ipnsId();
            }, ipnsId -> {
                peerChangedUnconfirmed = false;
                status(t("st.keyImported", keyName + " " + ipnsId));
            });
        });
    }

    private void publish() {
        String folder = folderField.getText().trim();
        String keyName = keyBox.getValue();
        boolean keep = keepBox.isSelected(), ipns = ipnsBox.isSelected();
        if (folder.isEmpty() || keyName == null) return;
        if (isMetadataFormDirty()) {
            status(t("st.saveTomlFirst"));
            var alert = new Alert(Alert.AlertType.WARNING, t("st.saveTomlFirst"), ButtonType.OK);
            alert.initOwner(window());
            alert.setHeaderText(null);
            alert.showAndWait();
            return;
        }
        String base = !nameField.getText().isBlank() ? nameField.getText().trim()
                : Objects.toString(Path.of(folder).getFileName(), folder);
        String id = idField.getText().trim();
        String displayName = id.isEmpty() || id.equals(base) ? base : base + " (" + id + ")";
        startPublish(new PublishJob(new PublishRequest(folder, keyName, keep, ipns), displayName));
    }

    /** Confirms the key export target first when IPNS is requested, then runs the job. */
    private void startPublish(PublishJob job) {
        if (!job.req.ipns()) {
            runPublish(job, null);
            return;
        }
        boolean unconfirmed = peerChangedUnconfirmed;
        submit(t("st.checking"), token -> probeForKeyExport(unconfirmed), probe -> {
            if (!confirmKeyExport(probe)) return;
            runPublish(job, probe);
        });
    }

    private void retryPublish(PublishBanner.Row row) {
        startPublish(jobOf(row));
    }

    private static PublishJob jobOf(PublishBanner.Row row) {
        return (PublishJob) row.tag();
    }

    private void runPublish(PublishJob job, Probe verifiedProbe) {
        var req = job.req;
        String folder = req.folder(), keyName = req.keyName();
        boolean keep = req.keep(), ipns = req.ipns();
        String displayName = job.displayName;
        job.result = null;
        job.token = null;
        job.cancelRequested = false;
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
            fx(() -> row.showProgress(rowStage, rowDetail, pct));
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
                var result = PackagePublisher.publish(dataDir, gameRoot, Path.of(folder), keyName, keep, ipns, null,
                        approval, token, null, progress);
                DebugLog.logElapsed("gui.publish", t0, "id=" + result.id() + " cid=" + result.cid()
                        + " ipns=" + result.ipnsPublished() + " mfs=" + result.mfsPath()
                        + " warnings=" + result.warnings().size());
                return new PublishOutcome(result, readLocal(), null, PackagePublisher.PublishOutcomeReason.OK);
            } catch (PackagePublisher.PartialPublishException partial) {
                DebugLog.logElapsed("gui.publish.partial", t0, "id=" + partial.partialResult().id()
                        + " cid=" + partial.partialResult().cid() + " err=" + PanelText.message(partial.getCause()));
                return new PublishOutcome(partial.partialResult(), readLocal(),
                        partial.getCause() == null ? partial : partial.getCause(), partial.reason());
            }
        }, done -> {
            var res = done.result();
            job.result = res;
            lastPublish = res;
            cidField.setText(res.cid());
            applyLocal(done.local(), false);
            if (done.ipnsError() != null) {
                String detail = partialDetail(res.cid(), done.reason(), done.ipnsError());
                row.showOutcome(PublishBanner.Stage.PARTIAL, detail, true, true, false);
                status(displayName + " · " + detail);
                return;
            }
            if (ipns) peerChangedUnconfirmed = false;
            if (!res.warnings().isEmpty()) {
                String warnings = String.join("; ", res.warnings());
                row.showOutcome(PublishBanner.Stage.DONE, t("pub.d.warnMfs", shortCid(res.cid()), warnings),
                        false, true, false);
                status(t("pub.warnMfs", res.name(), shortCid(res.cid()), warnings));
            } else {
                row.showOutcome(PublishBanner.Stage.DONE,
                        t(res.ipnsPublished() ? "pub.d.okIpns" : "pub.d.ok", shortCid(res.cid())), false, true, false);
                status(t("st.published", res.cid()));
            }
        }, err -> {
            boolean cancelled = err instanceof KuboClient.CancelledException;
            row.showOutcome(cancelled ? PublishBanner.Stage.CANCELLED : PublishBanner.Stage.FAILED,
                    cancelled ? "" : PanelText.message(err), false, false, true);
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
        var job = jobOf(row);
        var pub = job.result;
        if (pub == null || pub.cid().isBlank() || pub.keyName().isBlank()) return;
        boolean unconfirmed = peerChangedUnconfirmed;
        submit(t("st.checking"), token -> probeForKeyExport(unconfirmed), probe -> {
            if (!confirmKeyExport(probe)) return;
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
                        pub.keyName(), null, approval, token, null);
                DebugLog.logElapsed("gui.publish.ipns_retry", t0, "id=" + pub.id() + " cid=" + pub.cid() + " ipns=" + ipnsId);
                return Map.entry(ipnsId, readLocal());
            }, done -> {
                peerChangedUnconfirmed = false;
                String ipnsId = done.getKey();
                var updated = new PackagePublisher.PublishResult(pub.id(), pub.name(), pub.version(), pub.cid(),
                        ipnsId, true, pub.fileCount(), pub.totalBytes(), pub.keyName(), pub.mfsPath(), pub.warnings());
                job.result = updated;
                lastPublish = updated;
                cidField.setText(updated.cid());
                applyLocal(done.getValue(), false);
                String msg = t("pub.ipnsRetried", ipnsId);
                row.showOutcome(PublishBanner.Stage.DONE, msg, false, true, false);
                status(msg);
            }, err -> {
                String detail = partialDetail(pub.cid(), reasonOf(err), err);
                row.showOutcome(PublishBanner.Stage.PARTIAL, detail, true, true, false);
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

    private void copyCidToClipboard(String cid) {
        if (cid == null || cid.isBlank()) return;
        var content = new ClipboardContent();
        content.putString(cid);
        Clipboard.getSystemClipboard().setContent(content);
    }

    private static String shortCid(String cid) {
        if (cid == null || cid.length() <= 18) return Objects.toString(cid, "");
        return cid.substring(0, 10) + "…" + cid.substring(cid.length() - 6);
    }

    private void addPublishedSubscription(PackagePublisher.PublishResult pub) {
        if (pub == null) return;
        String source = pub.ipnsPublished() && !pub.ipnsId().isBlank() ? "ipns://" + pub.ipnsId() : pub.cid();
        boolean exists = local != null && local.cfg().subscriptions.stream().anyMatch(s -> s.id().equals(pub.id()));
        if (exists && !confirm(t("dlg.replaceSub", pub.id(), source))) return;
        submit(null, token -> {
            ChickPkgConfig.update(dataDir, cfg -> {
                cfg.subscriptions.removeIf(s -> s.id().equals(pub.id()));
                cfg.subscriptions.add(new ChickPkgConfig.Subscription(pub.id(),
                        PathSafety.validatePackageName(pub.name()), source, true));
            });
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
        updateSelectionButtons();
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
        if (!styleFallback) return;
        switch (styleClass) {
            case "cp-card" -> node.setStyle("-fx-border-color: -fx-box-border; -fx-border-radius: 6; -fx-padding: 10;");
            case "cp-section-title" -> node.setStyle("-fx-font-weight: bold;");
            case "cp-badge" -> node.setStyle("-fx-border-color: -fx-box-border; -fx-border-radius: 10; -fx-padding: 2 8 2 8;");
            default -> node.setStyle("-fx-opacity: 0.8;");
        }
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
        var alert = new Alert(Alert.AlertType.CONFIRMATION, message, ButtonType.OK, ButtonType.CANCEL);
        alert.initOwner(window());
        alert.setHeaderText(null);
        return alert.showAndWait().filter(b -> b == ButtonType.OK).isPresent();
    }
}
