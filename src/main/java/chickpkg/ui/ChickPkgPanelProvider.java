package chickpkg.ui;

import bms.player.beatoraja.tool.ToolPanelContext;
import bms.player.beatoraja.tool.ToolPanelProvider;
import chickpkg.Main;
import chickpkg.crypto.ChickPkgKeyStore;
import chickpkg.ipfs.KuboClient;
import chickpkg.ipfs.PathSafety;
import chickpkg.pkg.BgaClassifier;
import chickpkg.pkg.ChickPkgConfig;
import chickpkg.pkg.ChickPkgConfig.Seeding;
import chickpkg.pkg.ChickPkgToml;
import chickpkg.pkg.PackagePublisher;
import chickpkg.pkg.PackageService;
import javafx.application.Platform;
import javafx.geometry.HPos;
import javafx.geometry.Insets;
import javafx.geometry.Orientation;
import javafx.geometry.Pos;
import javafx.scene.Node;
import javafx.scene.control.*;
import javafx.scene.input.Clipboard;
import javafx.scene.input.ClipboardContent;
import javafx.scene.layout.*;
import javafx.stage.DirectoryChooser;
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
 * Embedded launcher panel. Opening it reads only local config, state and keystore files;
 * Kubo is contacted only from explicit actions, on one serialized background worker.
 */
public final class ChickPkgPanelProvider implements ToolPanelProvider {
    private static final double LABEL_WIDTH = 102;

    private ToolPanelContext context;
    private Locale locale = Locale.ENGLISH;
    private Path dataDir;
    private Path gameRoot;
    private ExecutorService worker;
    private volatile boolean disposed;
    private volatile KuboClient.CancellationToken running;
    private boolean styleFallback;
    private boolean populating;
    private boolean initialLoaded;
    private boolean dirty;
    private long editGeneration;
    private long checkGeneration;
    private boolean peerChangedUnconfirmed;
    private int busy;
    private final List<Control> actions = new ArrayList<>();
    private final List<Control> configInputs = new ArrayList<>();
    private Button syncBtn, unpinBtn, removeBtn;

    private Local local;
    private PackageService.ReconcileReport report;
    private PackagePublisher.PublishResult lastPublish;
    private final Set<String> expanded = new HashSet<>();

    private VBox root;
    private Label badge;
    private TextField rpcField, tokenField, saveField;
    private Label summaryLabel, legacyHint, policyHint;
    private TreeView<PackageTreeRow> tree;
    private TextField addName, addSource;
    private ComboBox<Seeding> seedingBox;
    private CheckBox bgaBox, preserveBox, gatewayBox;
    private TextField folderField, idField, nameField, versionField, authorsField, eventField, cidField;
    private CheckBox stagefileBox, keepBox, ipnsBox;
    private ComboBox<String> keyBox;

    /** Snapshot of local files; collected off the JavaFX thread. */
    private record Local(ChickPkgConfig cfg, String rpcUrl, ChickPkgConfig.State state, List<String> keys,
            Path ipfsRoot, Set<String> installedDirs) {}

    private interface Job<T> { T run(KuboClient.CancellationToken token) throws Exception; }

    public ChickPkgPanelProvider() {}

    @Override
    public Node createPanel(ToolPanelContext ctx) {
        context = ctx;
        locale = ctx.locale() == null ? Locale.ENGLISH : ctx.locale();
        // Same data directory as the stdio daemon, so the panel and the RPC process share one state.
        dataDir = ChickPkgConfig.defaultDataDir();
        gameRoot = ctx.gameRoot() == null ? Path.of("").toAbsolutePath() : ctx.gameRoot().toAbsolutePath().normalize();
        worker = Executors.newSingleThreadExecutor(r -> {
            Thread t = new Thread(r, "chick-pkg-panel");
            t.setDaemon(true);
            return t;
        });
        root = new VBox(12);
        root.setPadding(new Insets(6));
        try {
            root.getStylesheets().add(PanelText.stylesheetDataUrl());
        } catch (RuntimeException e) {
            styleFallback = true;
        }
        root.getChildren().addAll(connectionCard(), subscriptionsCard(), policyCard(), publishCard());
        VBox.setVgrow(root.getChildren().get(1), Priority.ALWAYS);
        configInputs.forEach(c -> c.setDisable(true));
        updateSelectionButtons();
        reloadLocal(true);
        return root;
    }

    @Override
    public void commit() {
        if (disposed || root == null || !initialLoaded || !dirty) return;
        try {
            ChickPkgConfig.update(dataDir, fieldEdit());
            dirty = false;
            status(t("st.saved"));
        } catch (IOException | RuntimeException e) {
            status(t("st.error", PanelText.message(e)));
        }
    }

    @Override
    public void dispose() {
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
        rpcField.textProperty().addListener((o, a, b) -> edited(true));
        tokenField.textProperty().addListener((o, a, b) -> edited(false));
        saveField.textProperty().addListener((o, a, b) -> edited(false));
        Button browse = new Button(t("btn.browse"));
        browse.setOnAction(e -> chooseDirectory(saveField, local == null ? gameRoot : local.ipfsRoot()));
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
        removeBtn = action(t("btn.remove"), this::removeSelected);
        HBox toolbar = new HBox(6, syncBtn, unpinBtn, new Separator(Orientation.VERTICAL), removeBtn);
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

        VBox card = card(header(t("title.subs"), summaryLabel), toolbar, legacyHint, tree, addBar);
        return card;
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
        seedingBox.valueProperty().addListener((o, a, b) -> edited(true));
        bgaBox = new CheckBox(t("chk.bga"));
        preserveBox = new CheckBox(t("chk.preserve"));
        gatewayBox = new CheckBox(t("chk.gateway"));
        bgaBox.selectedProperty().addListener((o, a, b) -> edited(true));
        preserveBox.selectedProperty().addListener((o, a, b) -> edited(false));
        gatewayBox.selectedProperty().addListener((o, a, b) -> edited(false));
        configInputs.addAll(List.of(seedingBox, bgaBox, preserveBox, gatewayBox));
        updatePolicyHint();
        GridPane grid = grid();
        addRow(grid, 0, t("lbl.seeding"), seedingBox);
        HBox checks = new HBox(16, bgaBox, preserveBox, gatewayBox);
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
        versionField.setPrefWidth(130);
        versionField.setMaxWidth(130);
        authorsField = new TextField();
        eventField = new TextField();
        stagefileBox = new CheckBox(t("chk.stagefile"));
        stagefileBox.setSelected(true);
        Button saveToml = action(t("btn.saveToml"), this::saveToml);
        HBox metaActions = new HBox(12, stagefileBox, spacer(), saveToml);
        metaActions.setAlignment(Pos.CENTER_LEFT);
        GridPane step1 = grid();
        addRow(step1, 0, t("lbl.folder"), folderRow);
        addRow(step1, 1, t("lbl.id"), idField);
        addRow(step1, 2, t("lbl.name"), nameField);
        addRow(step1, 3, t("lbl.version"), versionField);
        addRow(step1, 4, t("lbl.authors"), authorsField);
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
        GridPane step2 = grid();
        addRow(step2, 0, t("lbl.key"), keyRow);
        step2.add(publishRow, 1, 1);

        cidField = new TextField();
        cidField.setEditable(false);
        Button copy = new Button(t("btn.copy"));
        copy.setOnAction(e -> {
            var content = new ClipboardContent();
            content.putString(cidField.getText());
            Clipboard.getSystemClipboard().setContent(content);
        });
        Button addSub = action(t("btn.addSub"), this::addPublishedSubscription);
        HBox cidRow = new HBox(6, cidField, copy, addSub);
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
        if (fields && (!initialLoaded || !dirty)) {
            populating = true;
            try {
                var cfg = loaded.cfg();
                rpcField.setText(loaded.rpcUrl());
                rpcField.setPromptText(cfg.kuboEndpoint);
                tokenField.setText(cfg.authTokenEnv);
                saveField.setText(cfg.ipfsRoot);
                seedingBox.setValue(cfg.seeding);
                bgaBox.setSelected(cfg.includeBga);
                preserveBox.setSelected(cfg.preserveOrig);
                gatewayBox.setSelected(cfg.gatewayFallback);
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

    private void edited(boolean invalidatesCheck) {
        if (populating || !initialLoaded) return;
        dirty = true;
        editGeneration++;
        updatePolicyHint();
        if (invalidatesCheck) {
            checkGeneration++;
            if (report != null) {
                report = null;
                rebuildTree();
            }
        }
        updateBadge();
    }

    private record PendingSave(ChickPkgConfig.Edit edit, long generation) {}

    private ChickPkgConfig.Edit fieldEdit() {
        String rpc = rpcField.getText().trim();
        String token = tokenField.getText().trim();
        String save = saveField.getText().trim();
        Seeding seeding = seedingBox.getValue() == null ? Seeding.none : seedingBox.getValue();
        boolean bga = bgaBox.isSelected(), preserve = preserveBox.isSelected(), gateway = gatewayBox.isSelected();
        return cfg -> {
            cfg.kuboEndpoint = rpc;
            cfg.authTokenEnv = token;
            cfg.ipfsRoot = save.isEmpty() ? ChickPkgConfig.DEFAULT_IPFS_ROOT : save;
            cfg.seeding = seeding;
            cfg.includeBga = bga;
            cfg.preserveOrig = preserve;
            cfg.gatewayFallback = gateway;
        };
    }

    /** Captures unsaved field edits without clearing dirty until persistence succeeds. */
    private PendingSave pendingEdit() {
        return initialLoaded && dirty ? new PendingSave(fieldEdit(), editGeneration) : null;
    }

    private void savePending(PendingSave save) throws IOException {
        if (save == null) return;
        ChickPkgConfig.update(dataDir, save.edit());
        fx(() -> {
            if (editGeneration == save.generation()) dirty = false;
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
                    entry != null, drifts, cfg.seeding.name()), sub.id(), null));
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

    private void applyChecked(Checked result, long expectedCheckGen) {
        if (expectedCheckGen == checkGeneration) {
            report = result.report();
            if (report != null && report.peerChanged()) peerChangedUnconfirmed = true;
        }
        applyLocal(result.local(), false);
    }

    private void checkKubo() {
        var edit = pendingEdit();
        long gen = checkGeneration;
        submit(t("st.checking"), token -> {
            savePending(edit);
            var rep = new PackageService(dataDir, gameRoot).reconcile(null, false, token);
            return new Checked(rep, readLocal());
        }, result -> {
            applyChecked(result, gen);
            status(t("st.checked") + " · " + badge.getText());
        });
    }

    private void syncNow() {
        var row = selected();
        if (row != null && row.publishedId() != null && row.subscriptionId() == null) return;
        String target = row == null ? null : row.subscriptionId();
        var edit = pendingEdit();
        long gen = checkGeneration;
        submit(t("st.syncing"), token -> {
            savePending(edit);
            var results = new PackageService(dataDir, gameRoot).syncSubscriptions(target, token, null);
            for (var s : results) s.warnings().forEach(w -> status(s.name() + ": " + w));
            status(t("st.synced", results.size()));
            return reconcileAndRead(token);
        }, result -> applyChecked(result, gen));
    }

    private void unpinSelected() {
        var row = selected();
        if (row == null || (row.subscriptionId() == null && row.publishedId() == null)) return;
        String id = row.subscriptionId() != null ? row.subscriptionId() : row.publishedId();
        var scope = row.subscriptionId() != null
                ? PackageService.UnpinScope.SUBSCRIPTION_ONLY
                : PackageService.UnpinScope.PUBLISHED_ONLY;
        var edit = pendingEdit();
        long gen = checkGeneration;
        submit(t("st.checking"), token -> {
            savePending(edit);
            var result = new PackageService(dataDir, gameRoot).unpinTarget(id, scope);
            status(t("st.unpinned", id) + (result.warning().isBlank() ? "" : " · " + result.warning()));
            return reconcileAndRead(token);
        }, result -> applyChecked(result, gen));
    }

    private void removeSelected() {
        var row = selected();
        if (row == null || row.subscriptionId() == null || local == null) return;
        String id = row.subscriptionId();
        String name = local.cfg().subscriptions.stream().filter(s -> s.id().equals(id))
                .map(ChickPkgConfig.Subscription::name).findFirst().orElse(id);
        if (!confirm(t("dlg.remove", name))) return;
        submit(null, token -> {
            ChickPkgConfig.update(dataDir, cfg -> cfg.subscriptions.removeIf(s -> s.id().equals(id)));
            return readLocal();
        }, loaded -> {
            applyLocal(loaded, false);
            status(t("st.saved"));
        });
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
            var meta = Main.readMetadata(dir);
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
            authorsField.setText(meta.get("authors") instanceof List<?> l
                    ? String.join(", ", l.stream().map(String::valueOf).toList()) : "");
            eventField.setText(Objects.toString(meta.get("event"), ""));
            stagefileBox.setSelected(!Boolean.FALSE.equals(meta.get("preserve_stagefile")));
        });
    }

    private void saveToml() {
        String folder = folderField.getText().trim();
        String id = idField.getText().trim(), name = nameField.getText().trim(), version = versionField.getText().trim();
        List<String> authors = Arrays.stream(authorsField.getText().split(","))
                .map(String::trim).filter(s -> !s.isEmpty()).toList();
        String event = eventField.getText().trim();
        boolean stagefile = stagefileBox.isSelected();
        if (folder.isEmpty()) return;
        submit(null, token -> PackagePublisher.writeMetadataToml(Path.of(folder), id, name, version, authors, event, stagefile),
                path -> status(t("st.saved") + ": " + path));
    }

    private void newKey() {
        var dialog = new TextInputDialog();
        dialog.initOwner(window());
        dialog.setHeaderText(null);
        dialog.setTitle(t("btn.newKey"));
        dialog.setContentText(t("dlg.newKey"));
        var name = dialog.showAndWait().map(String::trim).filter(s -> !s.isEmpty()).orElse(null);
        if (name == null) return;
        submit(null, token -> {
            ChickPkgKeyStore.generateKey(dataDir, name, ChickPkgToml.KeyScope.publisher);
            return readLocal();
        }, loaded -> {
            applyLocal(loaded, false);
            keyBox.setValue(name);
        });
    }

    private record Probe(String endpoint, String peerId, boolean remote, boolean peerChanged, boolean peerUnknown) {
        boolean needsConfirm() { return remote || peerChanged || peerUnknown; }
    }

    private Probe probeForKeyExport(PendingSave edit, boolean unconfirmedPeerChange) throws IOException {
        savePending(edit);
        var svc = new PackageService(dataDir, gameRoot);
        String peer;
        try (var kubo = svc.openKubo()) {
            peer = kubo.tryPeerId().orElse("");
        }
        var cfg = ChickPkgConfig.load(dataDir);
        String last = ChickPkgConfig.State.load(dataDir).lastActivePeerId;
        boolean remote = PanelText.isRemoteRpc(cfg.kuboEndpoint);
        boolean peerUnknown = peer.isBlank();
        boolean peerChanged = unconfirmedPeerChange
                || (!last.isBlank() && !peerUnknown && !last.equals(peer));
        return new Probe(cfg.kuboEndpoint, peer, remote, peerChanged, peerUnknown);
    }

    private boolean confirmKeyExport(Probe probe) {
        if (!probe.needsConfirm()) return true;
        StringBuilder msg = new StringBuilder(t("dlg.importKey", probe.endpoint()));
        if (probe.remote()) msg.append('\n').append(t("dlg.remote"));
        if (probe.peerChanged()) msg.append('\n').append(t("dlg.peer"));
        if (probe.peerUnknown()) msg.append('\n').append(t("dlg.peerUnknown"));
        return confirm(msg.toString());
    }

    private void verifyProbedEndpoint(Probe probe) throws IOException {
        var cfg = ChickPkgConfig.load(dataDir);
        if (!Objects.equals(cfg.kuboEndpoint, probe.endpoint()))
            throw new IOException(t("err.endpointChanged"));
        if (!probe.peerId().isBlank()) {
            try (var kubo = new PackageService(dataDir, gameRoot).openKubo()) {
                String current = kubo.tryPeerId().orElse("");
                if (!probe.peerId().equals(current))
                    throw new IOException(t("err.endpointChanged"));
            }
        }
    }

    private void importKey() {
        String keyName = keyBox.getValue();
        if (keyName == null) return;
        var edit = pendingEdit();
        boolean unconfirmed = peerChangedUnconfirmed;
        submit(t("st.checking"), token -> probeForKeyExport(edit, unconfirmed), probe -> {
            if (!confirmKeyExport(probe)) return;
            submit(null, token -> {
                verifyProbedEndpoint(probe);
                var key = ChickPkgKeyStore.loadKey(dataDir, keyName);
                Main.importKeyToKubo(new PackageService(dataDir, gameRoot), key);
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
        var edit = pendingEdit();
        if (!ipns) {
            runPublish(folder, keyName, keep, false, edit, null);
            return;
        }
        boolean unconfirmed = peerChangedUnconfirmed;
        submit(t("st.checking"), token -> probeForKeyExport(edit, unconfirmed), probe -> {
            if (!confirmKeyExport(probe)) return;
            runPublish(folder, keyName, keep, true, null, probe);
        });
    }

    private void runPublish(String folder, String keyName, boolean keep, boolean ipns,
            PendingSave edit, Probe verifiedProbe) {
        submit(t("st.publishing"), token -> {
            savePending(edit);
            if (verifiedProbe != null) verifyProbedEndpoint(verifiedProbe);
            var result = PackagePublisher.publish(dataDir, gameRoot, Path.of(folder), keyName, keep, ipns, null,
                    token, this::status);
            return Map.entry(result, readLocal());
        }, done -> {
            if (ipns) peerChangedUnconfirmed = false;
            lastPublish = done.getKey();
            cidField.setText(lastPublish.cid());
            applyLocal(done.getValue(), false);
            status(t("st.published", lastPublish.cid()));
        });
    }

    private void addPublishedSubscription() {
        var pub = lastPublish;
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
                    status(t("st.error", PanelText.message(e)));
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
        boolean was = busy > 0;
        busy = Math.max(0, busy + delta);
        boolean now = busy > 0;
        actions.forEach(c -> c.setDisable(now));
        updateSelectionButtons();
        if (was != now && !disposed) context.setBusy(now);
    }

    private void fx(Runnable r) {
        if (disposed) return;
        Platform.runLater(() -> {
            if (!disposed) r.run();
        });
    }

    private void status(String message) {
        if (!disposed && context != null) context.reportStatus(message);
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
