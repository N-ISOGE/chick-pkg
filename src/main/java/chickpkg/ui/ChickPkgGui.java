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

import javax.swing.*;
import javax.swing.border.CompoundBorder;
import javax.swing.border.EmptyBorder;
import javax.swing.border.LineBorder;
import javax.swing.event.DocumentEvent;
import javax.swing.event.DocumentListener;
import javax.swing.tree.DefaultMutableTreeNode;
import javax.swing.tree.DefaultTreeModel;
import javax.swing.tree.TreePath;
import javax.swing.tree.TreeSelectionModel;
import java.awt.*;
import java.awt.datatransfer.StringSelection;
import java.awt.event.FocusAdapter;
import java.awt.event.FocusEvent;
import java.awt.event.WindowAdapter;
import java.awt.event.WindowEvent;
import java.io.File;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.util.*;
import java.util.List;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.function.Consumer;

/**
 * Standalone Swing settings and publishing window launched via {@code --gui}.
 * Uses standard Java 17 {@code java.desktop} Swing components with zero JavaFX or host dependencies.
 * Opening the window reads only local config, state and keystore files;
 * Kubo is contacted only from explicit user actions on one serialized background worker.
 */
public final class ChickPkgGui {
    private static final int LABEL_WIDTH = 112;

    private Locale locale = Locale.ENGLISH;
    private Path dataDir;
    private Path gameRoot;
    private ExecutorService worker;
    private volatile boolean disposed;
    private volatile KuboClient.CancellationToken running;
    private boolean populating;
    private boolean initialLoaded;
    private boolean connectionDirty;
    private String lastSubmittedSaveFolder;
    private Seeding lastSeeding = Seeding.none;
    private long editGeneration;
    private long checkGeneration;
    private boolean peerChangedUnconfirmed;
    private int busy;
    private final List<JComponent> actions = new ArrayList<>();
    private final List<JComponent> configInputs = new ArrayList<>();
    private JButton syncBtn, unpinBtn, removeBtn;
    private JLabel statusLabel;

    private Local local;
    private PackageService.ReconcileReport report;
    private PackagePublisher.PublishResult lastPublish;
    private PackagePublisher.PublishResult pendingIpnsPublish;
    private PublishRequest lastPublishReq;
    private final Set<String> expanded = new HashSet<>();

    private JPanel frameRoot;
    private JLabel badge;
    private PlaceholderTextField rpcField;
    private JTextField tokenField, saveField;
    private JLabel summaryLabel, policyHint;
    private JTextArea legacyHint;
    private PublishBanner publishBanner;
    private JTree tree;
    private PlaceholderTextField addName, addSource;
    private JComboBox<Seeding> seedingBox;
    private JCheckBox bgaBox, preserveBox, debugBox;
    private JTextField folderField, idField, nameField, versionField, authorsField, eventField, cidField;
    private JCheckBox stagefileBox, keepBox, ipnsBox;
    private JComboBox<String> keyBox;

    /** Snapshot of local files; collected off the Swing EDT. */
    private record Local(ChickPkgConfig cfg, String rpcUrl, ChickPkgConfig.State state, List<String> keys,
            Path ipfsRoot, Set<String> installedDirs) {}

    private record PublishRequest(String folder, String keyName, boolean keep, boolean ipns) {}

    private record PublishOutcome(PackagePublisher.PublishResult result, Local local, Throwable ipnsError) {}

    private interface Job<T> { T run(KuboClient.CancellationToken token) throws Exception; }

    public ChickPkgGui() {}

    /** Starts the Swing EDT and shows the standalone settings window. */
    public static void launch(Path dataDir, Path gameRoot) {
        Locale loc = Locale.getDefault() == null ? Locale.ENGLISH : Locale.getDefault();
        Path resolvedData = dataDir == null ? ChickPkgConfig.defaultDataDir() : dataDir.toAbsolutePath().normalize();
        Path resolvedGame = gameRoot == null ? Path.of("").toAbsolutePath().normalize()
                : gameRoot.toAbsolutePath().normalize();
        SwingUtilities.invokeLater(() -> {
            try {
                UIManager.setLookAndFeel(UIManager.getSystemLookAndFeelClassName());
            } catch (Exception ignored) {
                // Fall back to default Swing LookAndFeel.
            }
            ChickPkgGui gui = new ChickPkgGui();
            JPanel view = gui.createWindowRoot(resolvedData, resolvedGame, loc);
            JFrame frame = new JFrame(PanelText.t(loc, "win.title"));
            frame.setDefaultCloseOperation(WindowConstants.DO_NOTHING_ON_CLOSE);
            frame.setMinimumSize(new Dimension(660, 520));
            frame.setSize(780, 740);
            frame.setContentPane(view);
            frame.setLocationRelativeTo(null);
            frame.addWindowListener(new WindowAdapter() {
                @Override
                public void windowClosing(WindowEvent e) {
                    if (gui.confirmClose(frame)) {
                        frame.dispose();
                    }
                }

                @Override
                public void windowClosed(WindowEvent e) {
                    gui.dispose();
                }
            });
            frame.setVisible(true);
        });
    }

    /** Builds the 4-card scrollable pane plus bottom status/Debug/Close bar. */
    public JPanel createWindowRoot(Path dataDir, Path gameRoot, Locale locale) {
        this.locale = locale == null ? Locale.ENGLISH : locale;
        this.dataDir = dataDir == null ? ChickPkgConfig.defaultDataDir() : dataDir.toAbsolutePath().normalize();
        this.gameRoot = gameRoot == null ? Path.of("").toAbsolutePath().normalize()
                : gameRoot.toAbsolutePath().normalize();
        worker = Executors.newSingleThreadExecutor(r -> {
            Thread t = new Thread(r, "chick-pkg-gui");
            t.setDaemon(true);
            return t;
        });

        ScrollablePanel content = new ScrollablePanel();
        content.setLayout(new GridBagLayout());
        content.setBorder(new EmptyBorder(10, 10, 10, 10));

        GridBagConstraints gc = new GridBagConstraints();
        gc.gridx = 0;
        gc.weightx = 1.0;
        gc.fill = GridBagConstraints.HORIZONTAL;
        gc.anchor = GridBagConstraints.NORTHWEST;
        gc.insets = new Insets(0, 0, 10, 0);

        gc.gridy = 0;
        gc.weighty = 0.0;
        content.add(connectionCard(), gc);

        gc.gridy = 1;
        gc.weighty = 1.0;
        gc.fill = GridBagConstraints.BOTH;
        content.add(subscriptionsCard(), gc);

        gc.gridy = 2;
        gc.weighty = 0.0;
        gc.fill = GridBagConstraints.HORIZONTAL;
        content.add(policyCard(), gc);

        gc.gridy = 3;
        gc.insets = new Insets(0, 0, 0, 0);
        content.add(publishCard(), gc);

        JScrollPane scroll = new JScrollPane(content,
                ScrollPaneConstants.VERTICAL_SCROLLBAR_AS_NEEDED,
                ScrollPaneConstants.HORIZONTAL_SCROLLBAR_NEVER);
        scroll.setBorder(BorderFactory.createEmptyBorder());
        scroll.getVerticalScrollBar().setUnitIncrement(16);

        debugBox = new JCheckBox(t("chk.debug"));
        debugBox.setToolTipText(t("tip.debug", this.dataDir.resolve("debug.log")));
        debugBox.addActionListener(e -> autoSaveDebugLog());
        configInputs.add(debugBox);

        statusLabel = hintLabel("");
        JButton closeBtn = new JButton(t("btn.close"));
        closeBtn.addActionListener(e -> {
            Window w = window();
            if (w != null && confirmClose(w)) {
                w.dispose();
            }
        });

        JPanel footerRow = new JPanel(new BorderLayout(10, 0));
        footerRow.setBorder(new EmptyBorder(8, 12, 10, 12));
        footerRow.add(debugBox, BorderLayout.WEST);
        footerRow.add(statusLabel, BorderLayout.CENTER);
        footerRow.add(closeBtn, BorderLayout.EAST);

        JPanel bottom = new JPanel(new BorderLayout());
        bottom.add(new JSeparator(SwingConstants.HORIZONTAL), BorderLayout.NORTH);
        bottom.add(footerRow, BorderLayout.CENTER);

        frameRoot = new JPanel(new BorderLayout());
        frameRoot.add(scroll, BorderLayout.CENTER);
        frameRoot.add(bottom, BorderLayout.SOUTH);

        configInputs.forEach(c -> c.setEnabled(false));
        updateSelectionButtons();
        reloadLocal(true);
        return frameRoot;
    }

    private boolean confirmClose(Component owner) {
        if (!initialLoaded) return true;
        if (busy > 0) {
            return confirmCloseDialog(owner, t("dlg.busyClose"));
        }
        if (!connectionDirty) return true;
        return confirmCloseDialog(owner, t("dlg.unsavedConn"));
    }

    private boolean confirmCloseDialog(Component owner, String message) {
        Object[] options = { t("btn.close"), t("btn.cancel") };
        int choice = JOptionPane.showOptionDialog(
                owner,
                message,
                t("win.title"),
                JOptionPane.YES_NO_OPTION,
                JOptionPane.WARNING_MESSAGE,
                null,
                options,
                options[1]);
        return choice == JOptionPane.YES_OPTION;
    }

    public void dispose() {
        if (disposed) return;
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

    private JPanel connectionCard() {
        badge = badgeLabel(t("badge.unchecked"));
        JButton check = action(t("btn.check"), this::checkKubo);

        rpcField = new PlaceholderTextField();
        tokenField = new JTextField();
        saveField = new JTextField();

        DocumentListener connListener = new DocumentListener() {
            @Override public void insertUpdate(DocumentEvent e) { connectionEdited(); }
            @Override public void removeUpdate(DocumentEvent e) { connectionEdited(); }
            @Override public void changedUpdate(DocumentEvent e) { connectionEdited(); }
        };
        rpcField.getDocument().addDocumentListener(connListener);
        tokenField.getDocument().addDocumentListener(connListener);

        saveField.addActionListener(e -> autoSaveSaveFolder());
        saveField.addFocusListener(new FocusAdapter() {
            @Override public void focusLost(FocusEvent e) { autoSaveSaveFolder(); }
        });

        JButton browse = new JButton(t("btn.browse"));
        browse.addActionListener(e -> {
            String before = saveField.getText();
            chooseDirectory(saveField, local == null ? gameRoot : local.ipfsRoot());
            if (!Objects.equals(before, saveField.getText())) autoSaveSaveFolder();
        });

        configInputs.addAll(List.of(rpcField, tokenField, saveField, browse));

        JPanel saveRow = new JPanel(new BorderLayout(6, 0));
        saveRow.setOpaque(false);
        saveRow.add(saveField, BorderLayout.CENTER);
        saveRow.add(browse, BorderLayout.EAST);

        JPanel grid = formGrid();
        addFormRow(grid, 0, t("lbl.rpc"), rpcField);
        addFormRow(grid, 1, t("lbl.token"), tokenField);
        addFormRow(grid, 2, t("lbl.save"), saveRow);

        return card(header(t("title.conn"), badge, check), grid);
    }

    // ---- Card 2: subscriptions & packages ----

    private JPanel subscriptionsCard() {
        summaryLabel = hintLabel("");
        syncBtn = action(t("btn.sync"), this::syncNow);
        unpinBtn = action(t("btn.unpin"), this::unpinSelected);
        unpinBtn.setToolTipText(t("tip.unpin"));
        removeBtn = action(t("btn.remove"), this::removeSelected);
        removeBtn.setToolTipText(t("tip.remove"));

        JPanel toolbar = new JPanel();
        toolbar.setLayout(new BoxLayout(toolbar, BoxLayout.X_AXIS));
        toolbar.setOpaque(false);
        toolbar.add(syncBtn);
        toolbar.add(Box.createHorizontalStrut(6));
        toolbar.add(unpinBtn);
        toolbar.add(Box.createHorizontalStrut(6));
        JSeparator vsep = new JSeparator(SwingConstants.VERTICAL);
        vsep.setMaximumSize(new Dimension(2, 24));
        toolbar.add(vsep);
        toolbar.add(Box.createHorizontalStrut(6));
        toolbar.add(removeBtn);
        toolbar.add(Box.createHorizontalGlue());

        legacyHint = wrappingHint(t("hint.legacy"));
        legacyHint.setVisible(false);

        publishBanner = new PublishBanner(
                locale,
                this::cancelRunningPublish,
                this::retryIpnsOnly,
                () -> copyCidToClipboard(cidField == null ? "" : cidField.getText()),
                this::addPublishedSubscription,
                this::retryLastPublish);
        actions.addAll(publishBanner.busyManagedButtons());

        tree = new JTree(new DefaultMutableTreeNode(PackageTreeRow.group("")));
        tree.setRootVisible(false);
        tree.setShowsRootHandles(true);
        tree.getSelectionModel().setSelectionMode(TreeSelectionModel.SINGLE_TREE_SELECTION);
        tree.addTreeSelectionListener(e -> updateSelectionButtons());

        JScrollPane treeScroll = new JScrollPane(tree);
        treeScroll.setPreferredSize(new Dimension(200, 220));
        treeScroll.setMinimumSize(new Dimension(100, 140));

        addName = new PlaceholderTextField(t("lbl.name"));
        addName.setPreferredSize(new Dimension(150, addName.getPreferredSize().height));
        addName.setToolTipText(t("lbl.name"));
        addSource = new PlaceholderTextField(t("lbl.source"));
        addSource.setToolTipText(t("lbl.source"));
        addSource.addActionListener(e -> addSubscription());
        JButton add = action(t("btn.add"), this::addSubscription);

        JPanel addBar = new JPanel(new GridBagLayout());
        addBar.setOpaque(false);
        GridBagConstraints ac = new GridBagConstraints();
        ac.gridy = 0;
        ac.fill = GridBagConstraints.HORIZONTAL;
        ac.gridx = 0; ac.weightx = 0.0; ac.insets = new Insets(0, 0, 0, 6);
        addBar.add(addName, ac);
        ac.gridx = 1; ac.weightx = 1.0; ac.insets = new Insets(0, 0, 0, 6);
        addBar.add(addSource, ac);
        ac.gridx = 2; ac.weightx = 0.0; ac.insets = new Insets(0, 0, 0, 0);
        addBar.add(add, ac);

        JPanel topStack = new JPanel();
        topStack.setLayout(new BoxLayout(topStack, BoxLayout.Y_AXIS));
        topStack.setOpaque(false);
        JPanel hdr = header(t("title.subs"), summaryLabel);
        hdr.setAlignmentX(Component.LEFT_ALIGNMENT);
        toolbar.setAlignmentX(Component.LEFT_ALIGNMENT);
        legacyHint.setAlignmentX(Component.LEFT_ALIGNMENT);
        publishBanner.node().setAlignmentX(Component.LEFT_ALIGNMENT);

        topStack.add(hdr);
        topStack.add(Box.createVerticalStrut(8));
        topStack.add(toolbar);
        topStack.add(Box.createVerticalStrut(6));
        topStack.add(legacyHint);
        topStack.add(publishBanner.node());
        topStack.add(Box.createVerticalStrut(6));

        JPanel card = cardPanel();
        card.setLayout(new BorderLayout(0, 6));
        card.add(topStack, BorderLayout.NORTH);
        card.add(treeScroll, BorderLayout.CENTER);
        card.add(addBar, BorderLayout.SOUTH);
        return card;
    }

    // ---- Card 3: policy ----

    private JPanel policyCard() {
        policyHint = hintLabel("");
        seedingBox = new JComboBox<>(Seeding.values());
        seedingBox.setSelectedItem(Seeding.none);
        seedingBox.setRenderer(new DefaultListCellRenderer() {
            @Override
            public Component getListCellRendererComponent(JList<?> list, Object value, int index,
                    boolean isSelected, boolean cellHasFocus) {
                super.getListCellRendererComponent(list, value, index, isSelected, cellHasFocus);
                if (value instanceof Seeding s) {
                    setText(PanelText.seedingLabel(locale, s));
                }
                return this;
            }
        });
        seedingBox.addActionListener(e -> {
            if (populating || !initialLoaded) return;
            Seeding next = (Seeding) seedingBox.getSelectedItem();
            Seeding prev = lastSeeding;
            if (next == prev) return;
            lastSeeding = next;
            autoSavePolicy(prev, next, true);
        });

        bgaBox = new JCheckBox(t("chk.bga"));
        bgaBox.setOpaque(false);
        preserveBox = new JCheckBox(t("chk.preserve"));
        preserveBox.setOpaque(false);
        bgaBox.addActionListener(e -> autoSavePolicy(null, null, true));
        preserveBox.addActionListener(e -> autoSavePolicy(null, null, false));

        configInputs.addAll(List.of(seedingBox, bgaBox, preserveBox));
        updatePolicyHint();

        JPanel checks = new JPanel(new FlowLayout(FlowLayout.LEFT, 12, 0));
        checks.setOpaque(false);
        checks.add(bgaBox);
        checks.add(preserveBox);

        JPanel grid = formGrid();
        addFormRow(grid, 0, t("lbl.seeding"), seedingBox);
        addFormRow(grid, 1, "", checks);

        return card(header(t("title.policy"), policyHint), grid);
    }

    private void updatePolicyHint() {
        Seeding s = (Seeding) seedingBox.getSelectedItem();
        if (s == null) s = Seeding.none;
        policyHint.setText(PanelText.seedingHint(locale, s, bgaBox.isSelected()));
    }

    // ---- Card 4: publish ----

    private JPanel publishCard() {
        folderField = new JTextField();
        JButton browse = new JButton(t("btn.browse"));
        browse.addActionListener(e -> chooseDirectory(folderField, gameRoot));
        JButton scan = action(t("btn.scan"), this::scanFolder);

        JPanel folderBtns = new JPanel(new FlowLayout(FlowLayout.RIGHT, 6, 0));
        folderBtns.setOpaque(false);
        folderBtns.add(browse);
        folderBtns.add(scan);
        JPanel folderRow = new JPanel(new BorderLayout(6, 0));
        folderRow.setOpaque(false);
        folderRow.add(folderField, BorderLayout.CENTER);
        folderRow.add(folderBtns, BorderLayout.EAST);

        idField = new JTextField();
        nameField = new JTextField();
        versionField = new JTextField();
        versionField.setPreferredSize(new Dimension(160, versionField.getPreferredSize().height));
        JPanel versionWrap = new JPanel(new FlowLayout(FlowLayout.LEFT, 0, 0));
        versionWrap.setOpaque(false);
        versionWrap.add(versionField);
        authorsField = new JTextField();
        eventField = new JTextField();

        stagefileBox = new JCheckBox(t("chk.stagefile"), true);
        stagefileBox.setOpaque(false);
        JButton saveToml = action(t("btn.saveToml"), this::saveToml);
        JPanel metaActions = new JPanel(new BorderLayout(8, 0));
        metaActions.setOpaque(false);
        metaActions.add(stagefileBox, BorderLayout.WEST);
        metaActions.add(saveToml, BorderLayout.EAST);

        JPanel step1 = formGrid();
        addFormRow(step1, 0, t("lbl.folder"), folderRow);
        addFormRow(step1, 1, t("lbl.id"), idField);
        addFormRow(step1, 2, t("lbl.name"), nameField);
        addFormRow(step1, 3, t("lbl.version"), versionWrap);
        addFormRow(step1, 4, t("lbl.authors"), authorsField);
        addFormRow(step1, 5, t("lbl.event"), eventField);
        addFormRow(step1, 6, "", metaActions);

        keyBox = new JComboBox<>();
        keyBox.setPreferredSize(new Dimension(190, keyBox.getPreferredSize().height));
        JButton newKey = action(t("btn.newKey"), this::newKey);
        JButton importKey = action(t("btn.importKey"), this::importKey);
        JPanel keyRow = new JPanel(new FlowLayout(FlowLayout.LEFT, 6, 0));
        keyRow.setOpaque(false);
        keyRow.add(keyBox);
        keyRow.add(newKey);
        keyRow.add(importKey);

        keepBox = new JCheckBox(t("chk.keep"), true);
        keepBox.setOpaque(false);
        ipnsBox = new JCheckBox(t("chk.ipns"));
        ipnsBox.setOpaque(false);
        JButton publish = action(t("btn.publish"), this::publish);

        JPanel publishChecks = new JPanel(new FlowLayout(FlowLayout.LEFT, 8, 0));
        publishChecks.setOpaque(false);
        publishChecks.add(keepBox);
        publishChecks.add(ipnsBox);
        JPanel publishRow = new JPanel(new BorderLayout(8, 0));
        publishRow.setOpaque(false);
        publishRow.add(publishChecks, BorderLayout.WEST);
        publishRow.add(publish, BorderLayout.EAST);

        JTextArea keyBackupHint = wrappingHint(t("hint.keyBackup", dataDir.resolve("keys")));

        JPanel step2 = formGrid();
        addFormRow(step2, 0, t("lbl.key"), keyRow);
        addFormRow(step2, 1, "", keyBackupHint);
        addFormRow(step2, 2, "", publishRow);

        cidField = new JTextField();
        cidField.setEditable(false);
        JButton copy = new JButton(t("btn.copy"));
        copy.addActionListener(e -> copyCidToClipboard(cidField.getText()));
        JButton addSub = action(t("btn.addSub"), this::addPublishedSubscription);
        JPanel cidBtns = new JPanel(new FlowLayout(FlowLayout.RIGHT, 6, 0));
        cidBtns.setOpaque(false);
        cidBtns.add(copy);
        cidBtns.add(addSub);
        JPanel cidRow = new JPanel(new BorderLayout(6, 0));
        cidRow.setOpaque(false);
        cidRow.add(cidField, BorderLayout.CENTER);
        cidRow.add(cidBtns, BorderLayout.EAST);

        JPanel step3 = formGrid();
        addFormRow(step3, 0, t("lbl.cid"), cidRow);

        JPanel body = new JPanel();
        body.setLayout(new BoxLayout(body, BoxLayout.Y_AXIS));
        body.setOpaque(false);
        body.setBorder(new EmptyBorder(8, 0, 0, 0));
        addVertical(body, stepTitle("step.source"), step1, new JSeparator(),
                stepTitle("step.sign"), step2, new JSeparator(),
                stepTitle("step.result"), step3);
        body.setVisible(false);

        JToggleButton toggle = new JToggleButton("▶ " + t("title.publish"), false);
        toggle.setFocusPainted(false);
        toggle.setBorderPainted(false);
        toggle.setContentAreaFilled(false);
        toggle.setHorizontalAlignment(SwingConstants.LEFT);
        toggle.setCursor(Cursor.getPredefinedCursor(Cursor.HAND_CURSOR));
        Font base = toggle.getFont();
        if (base != null) toggle.setFont(base.deriveFont(Font.BOLD, base.getSize2D() * 1.08f));
        toggle.addActionListener(e -> {
            boolean open = toggle.isSelected();
            toggle.setText((open ? "▼ " : "▶ ") + t("title.publish"));
            body.setVisible(open);
            body.revalidate();
            if (frameRoot != null) {
                frameRoot.revalidate();
                frameRoot.repaint();
            }
        });

        JPanel card = cardPanel();
        card.setLayout(new BorderLayout());
        card.add(toggle, BorderLayout.NORTH);
        card.add(body, BorderLayout.CENTER);
        return card;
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
                rpcField.setPlaceholder(cfg.kuboEndpoint);
                tokenField.setText(cfg.authTokenEnv);
                saveField.setText(cfg.ipfsRoot);
                lastSubmittedSaveFolder = cfg.ipfsRoot;
                seedingBox.setSelectedItem(cfg.seeding);
                lastSeeding = cfg.seeding;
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
                configInputs.forEach(c -> c.setEnabled(true));
            }
        }
        String selectedKey = (String) keyBox.getSelectedItem();
        DefaultComboBoxModel<String> model = new DefaultComboBoxModel<>();
        for (String k : loaded.keys()) model.addElement(k);
        keyBox.setModel(model);
        if (selectedKey != null && loaded.keys().contains(selectedKey)) keyBox.setSelectedItem(selectedKey);
        else if (!loaded.keys().isEmpty()) keyBox.setSelectedItem(loaded.keys().get(0));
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
        Seeding seeding = seedingBox.getSelectedItem() instanceof Seeding s ? s : Seeding.none;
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
        edt(() -> {
            if (editGeneration == save.generation()) connectionDirty = false;
        });
    }

    // ---- tree ----

    private void rebuildTree() {
        updateBadge();
        if (local == null) return;
        if (tree.getModel().getRoot() instanceof DefaultMutableTreeNode existingRoot) {
            rememberExpanded(existingRoot);
        }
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

        DefaultMutableTreeNode rootNode = new DefaultMutableTreeNode(PackageTreeRow.group(""));
        List<DefaultMutableTreeNode> nodesToExpand = new ArrayList<>();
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
            PackageTreeRow subRow = new PackageTreeRow(PanelText.subscriptionSummary(locale, sub.name(), lifecycle,
                    entry != null, drifts, PanelText.seedingLabel(locale, cfg.seeding)), sub.id(), null);
            DefaultMutableTreeNode item = new DefaultMutableTreeNode(subRow);
            Consumer<String> row = text -> item.add(new DefaultMutableTreeNode(new PackageTreeRow(text, sub.id(), null)));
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
            rootNode.add(item);
            if (expanded.contains(key(subRow))) nodesToExpand.add(item);
        }

        if (!state.published.isEmpty()) {
            DefaultMutableTreeNode group = new DefaultMutableTreeNode(
                    PackageTreeRow.group(t("grp.published") + " (" + state.published.size() + ")"));
            for (var pub : state.published.values()) {
                var entry = checkedPub.get(pub.id);
                var pins = peer == null ? null : peer.published.get(pub.id);
                List<String> drifts = entry == null ? List.of() : entry.drifts().stream().map(Enum::name).toList();
                PackageTreeRow pubRow = new PackageTreeRow(PanelText.subscriptionSummary(locale,
                        pub.name.isBlank() ? pub.id : pub.name, "PUBLISHED", entry != null, drifts, "v" + pub.version),
                        null, pub.id);
                DefaultMutableTreeNode item = new DefaultMutableTreeNode(pubRow);
                Consumer<String> row = text -> item.add(new DefaultMutableTreeNode(new PackageTreeRow(text, null, pub.id)));
                row.accept(t("lbl.cid") + ": " + orNone(pub.cid));
                String mfsPath = entry != null ? entry.mfsPath() : pins == null ? "" : pins.mfsPath;
                row.accept(t("row.mfs") + ": " + orNone(mfsPath)
                        + (mfsPath.isBlank() ? "" : " → " + (entry == null ? unchecked : orNone(entry.actualMfsCid()))));
                row.accept(t("row.pin") + ": " + (entry == null ? unchecked : orNone(entry.pinnedCid())));
                if (pub.ipnsPublished) row.accept("IPNS: " + pub.ipnsId);
                if (entry != null) entry.details().forEach(d -> row.accept("· " + d));
                group.add(item);
                if (expanded.contains(key(pubRow))) nodesToExpand.add(item);
            }
            rootNode.add(group);
            nodesToExpand.add(group);
        }

        tree.setModel(new DefaultTreeModel(rootNode));
        for (DefaultMutableTreeNode node : nodesToExpand) {
            tree.expandPath(new TreePath(node.getPath()));
        }
        summaryLabel.setText(PanelText.summaryLine(locale, cfg.subscriptions.size(), seedingCount, state.published.size()));
        legacyHint.setVisible(!state.legacyUnattributed.isEmpty());
        updateSelectionButtons();
    }

    private void updateSelectionButtons() {
        if (syncBtn == null) return;
        boolean disabled = busy > 0;
        var row = selected();
        boolean isPublished = row != null && row.publishedId() != null && row.subscriptionId() == null;
        boolean hasTarget = row != null && (row.subscriptionId() != null || row.publishedId() != null);
        boolean isSub = row != null && row.subscriptionId() != null;
        syncBtn.setEnabled(!disabled && !isPublished);
        unpinBtn.setEnabled(!disabled && hasTarget);
        removeBtn.setEnabled(!disabled && isSub);
    }

    private void rememberExpanded(DefaultMutableTreeNode parent) {
        for (int i = 0; i < parent.getChildCount(); i++) {
            DefaultMutableTreeNode child = (DefaultMutableTreeNode) parent.getChildAt(i);
            if (child.isLeaf()) continue;
            if (child.getUserObject() instanceof PackageTreeRow row) {
                String id = key(row);
                if (tree.isExpanded(new TreePath(child.getPath()))) expanded.add(id);
                else expanded.remove(id);
            }
            rememberExpanded(child);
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
        TreePath path = tree.getSelectionPath();
        if (path == null) return null;
        Object last = path.getLastPathComponent();
        if (last instanceof DefaultMutableTreeNode node && node.getUserObject() instanceof PackageTreeRow row) {
            return row;
        }
        return null;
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
            status(t("st.unpinned", id) + (result.warning().isBlank() ? "" : " · " + result.warning()));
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
        if (!confirm(t("dlg.remove", name, previewPath))) return;
        runRemove(id, name, previewPath, expectedDir, false);
    }

    private void runRemove(String id, String name, String previewPath, Path expectedDir, boolean allowOffline) {
        long t0 = DebugLog.isEnabled() ? System.nanoTime() : 0L;
        submit(t("st.checking"), token -> {
            try {
                var res = new PackageService(dataDir, gameRoot).removeSubscription(id, allowOffline, expectedDir);
                DebugLog.logElapsed("gui.remove", t0, "id=" + id + " filesDeleted=" + res.filesDeleted()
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
                    runRemove(id, name, previewPath, expectedDir, true);
                }
                return;
            }
            applyLocal(done.local(), false);
            status(t("st.removed", name) + (res.warning().isBlank() ? "" : " · " + res.warning()));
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
            addName.setText("");
            addSource.setText("");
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
        String input = JOptionPane.showInputDialog(window(), t("dlg.newKey"), t("btn.newKey"), JOptionPane.PLAIN_MESSAGE);
        String name = input == null ? null : input.trim();
        if (name == null || name.isEmpty()) return;
        submit(null, token -> {
            ChickPkgKeyStore.generateKey(dataDir, name, ChickPkgToml.KeyScope.publisher);
            return readLocal();
        }, loaded -> {
            applyLocal(loaded, false);
            keyBox.setSelectedItem(name);
        });
    }

    private record Probe(String endpoint, String peerId, boolean remote, boolean peerChanged, boolean peerUnknown) {
        boolean needsConfirm() { return remote || peerChanged || peerUnknown; }
    }

    private Probe probeForKeyExport(boolean unconfirmedPeerChange) throws IOException {
        var svc = new PackageService(dataDir, gameRoot);
        String peer;
        try (var kubo = svc.openKubo()) {
            peer = kubo.tryPeerId().orElse("");
        }
        var cfg = ChickPkgConfig.load(dataDir);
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
        StringBuilder msg = new StringBuilder(t("dlg.importKey", probe.endpoint()));
        if (probe.remote()) msg.append('\n').append(t("dlg.remote"));
        if (probe.peerChanged()) msg.append('\n').append(t("dlg.peer"));
        if (probe.peerUnknown()) msg.append('\n').append(t("dlg.peerUnknown"));
        return confirm(msg.toString());
    }

    private void importKey() {
        String keyName = (String) keyBox.getSelectedItem();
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
        String keyName = (String) keyBox.getSelectedItem();
        boolean keep = keepBox.isSelected(), ipns = ipnsBox.isSelected();
        if (folder.isEmpty() || keyName == null) return;
        if (!ipns) {
            runPublish(folder, keyName, keep, false, null);
            return;
        }
        boolean unconfirmed = peerChangedUnconfirmed;
        submit(t("st.checking"), token -> probeForKeyExport(unconfirmed), probe -> {
            if (!confirmKeyExport(probe)) return;
            runPublish(folder, keyName, keep, true, probe);
        });
    }

    private void runPublish(String folder, String keyName, boolean keep, boolean ipns, Probe verifiedProbe) {
        lastPublishReq = new PublishRequest(folder, keyName, keep, ipns);
        pendingIpnsPublish = null;
        String displayName = !nameField.getText().isBlank() ? nameField.getText().trim()
                : Objects.toString(Path.of(folder).getFileName(), folder);
        showPublishProgress(t("pub.signing", displayName), -1.0);
        var lastUiMs = new java.util.concurrent.atomic.AtomicLong(0L);
        PackagePublisher.PublishProgress progress = (stage, done, total, bytes, totalBytes, detail) -> {
            long now = System.currentTimeMillis();
            boolean force = stage != PackagePublisher.PublishStage.UPLOADING
                    || (totalBytes > 0 ? bytes >= totalBytes : (total > 0 && done >= total));
            long prev = lastUiMs.get();
            if (!force && (now - prev < 180L || !lastUiMs.compareAndSet(prev, now))) return;
            if (force) lastUiMs.set(now);
            String label;
            double pct;
            switch (stage) {
                case SIGNING -> { label = t("pub.signing", displayName); pct = -1.0; }
                case UPLOADING -> {
                    label = t("pub.uploading", displayName, done, total, formatBytes(bytes), formatBytes(totalBytes));
                    double frac = totalBytes > 0 ? (double) bytes / totalBytes
                            : (total > 0 ? (double) done / total : 0.0);
                    pct = Math.max(0.05, Math.min(0.80, 0.05 + 0.75 * frac));
                }
                case MFS_LINKING -> { label = t("pub.mfs", displayName); pct = 0.85; }
                case IPNS_PUBLISHING -> { label = t("pub.ipns", displayName); pct = -1.0; }
                default -> { label = t("st.publishing"); pct = -1.0; }
            }
            edt(() -> showPublishProgress(label, pct));
            status(label);
        };
        submit(t("st.publishing"), token -> {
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
                return new PublishOutcome(result, readLocal(), null);
            } catch (PackagePublisher.PartialPublishException partial) {
                DebugLog.logElapsed("gui.publish.partial", t0, "id=" + partial.partialResult().id()
                        + " cid=" + partial.partialResult().cid() + " err=" + PanelText.message(partial.getCause()));
                return new PublishOutcome(partial.partialResult(), readLocal(),
                        partial.getCause() == null ? partial : partial.getCause());
            }
        }, done -> {
            var res = done.result();
            lastPublish = res;
            cidField.setText(res.cid());
            applyLocal(done.local(), false);
            if (done.ipnsError() != null) {
                pendingIpnsPublish = res;
                String msg = t("pub.partialIpns", shortCid(res.cid()), PanelText.message(done.ipnsError()));
                showPublishOutcome(msg, true, true, false);
                status(msg);
                return;
            }
            if (ipns) peerChangedUnconfirmed = false;
            pendingIpnsPublish = null;
            if (!res.warnings().isEmpty()) {
                String msg = t("pub.warnMfs", res.name(), shortCid(res.cid()), String.join("; ", res.warnings()));
                showPublishOutcome(msg, false, true, false);
                status(msg);
            } else {
                String msg = res.ipnsPublished()
                        ? t("pub.okIpns", res.name(), shortCid(res.cid()))
                        : t("pub.ok", res.name(), shortCid(res.cid()));
                showPublishOutcome(msg, false, true, false);
                status(t("st.published", res.cid()));
            }
        }, err -> {
            boolean cancelled = err instanceof KuboClient.CancelledException;
            String msg = cancelled ? t("pub.cancelled") : t("pub.failed", PanelText.message(err));
            showPublishOutcome(msg, false, false, true);
            status(msg);
        });
    }

    private void retryIpnsOnly() {
        var pub = pendingIpnsPublish != null ? pendingIpnsPublish : lastPublish;
        if (pub == null || pub.cid().isBlank() || pub.keyName().isBlank()) return;
        boolean unconfirmed = peerChangedUnconfirmed;
        submit(t("st.checking"), token -> probeForKeyExport(unconfirmed), probe -> {
            if (!confirmKeyExport(probe)) return;
            var approval = new PackageService.KeyExportApproval(probe.endpoint(), probe.peerId(), probe.peerUnknown());
            showPublishProgress(t("pub.ipns", pub.name()), -1.0);
            submit(t("pub.ipns", pub.name()), token -> {
                long t0 = DebugLog.isEnabled() ? System.nanoTime() : 0L;
                String ipnsId = PackagePublisher.publishIpnsOnly(dataDir, gameRoot, pub.id(), pub.cid(),
                        pub.keyName(), null, approval, token, null);
                DebugLog.logElapsed("gui.publish.ipns_retry", t0, "id=" + pub.id() + " cid=" + pub.cid() + " ipns=" + ipnsId);
                return Map.entry(ipnsId, readLocal());
            }, done -> {
                peerChangedUnconfirmed = false;
                String ipnsId = done.getKey();
                lastPublish = new PackagePublisher.PublishResult(pub.id(), pub.name(), pub.version(), pub.cid(),
                        ipnsId, true, pub.fileCount(), pub.totalBytes(), pub.keyName(), pub.mfsPath(), pub.warnings());
                pendingIpnsPublish = null;
                applyLocal(done.getValue(), false);
                String msg = t("pub.ipnsRetried", ipnsId);
                showPublishOutcome(msg, false, true, false);
                status(msg);
            }, err -> {
                String msg = t("pub.partialIpns", shortCid(pub.cid()), PanelText.message(err));
                showPublishOutcome(msg, true, true, false);
                status(msg);
            });
        });
    }

    private void retryLastPublish() {
        var req = lastPublishReq;
        if (req == null) {
            publish();
            return;
        }
        if (!req.ipns()) {
            runPublish(req.folder(), req.keyName(), req.keep(), false, null);
            return;
        }
        boolean unconfirmed = peerChangedUnconfirmed;
        submit(t("st.checking"), token -> probeForKeyExport(unconfirmed), probe -> {
            if (!confirmKeyExport(probe)) return;
            runPublish(req.folder(), req.keyName(), req.keep(), true, probe);
        });
    }

    private void cancelRunningPublish() {
        var token = running;
        if (token != null) {
            token.cancel();
            if (publishBanner != null) publishBanner.markCancelling(t("pub.cancelling"));
            status(t("pub.cancelling"));
        }
    }

    private void showPublishProgress(String label, double progress) {
        if (publishBanner != null) publishBanner.showProgress(label, progress);
    }

    private void showPublishOutcome(String label, boolean canRetryIpns, boolean hasCid, boolean canRetry) {
        if (publishBanner != null) publishBanner.showOutcome(label, canRetryIpns, hasCid, canRetry);
    }

    private void copyCidToClipboard(String cid) {
        if (cid == null || cid.isBlank()) return;
        try {
            Toolkit.getDefaultToolkit().getSystemClipboard().setContents(new StringSelection(cid), null);
        } catch (HeadlessException | IllegalStateException ignored) {}
    }

    private static String shortCid(String cid) {
        if (cid == null || cid.length() <= 18) return Objects.toString(cid, "");
        return cid.substring(0, 10) + "…" + cid.substring(cid.length() - 6);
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
        submit(start, job, done, null);
    }

    private <T> void submit(String start, Job<T> job, Consumer<T> done, Consumer<Throwable> onError) {
        if (disposed) return;
        if (start != null) status(start);
        setBusy(+1);
        try {
            worker.execute(() -> {
                if (disposed) {
                    edt(() -> setBusy(-1));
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
                    edt(() -> done.accept(result));
                } catch (Throwable e) {
                    DebugLog.logError("gui.job_error", e);
                    if (onError != null) edt(() -> onError.accept(e));
                    else status(t("st.error", PanelText.message(e)));
                } finally {
                    running = null;
                    edt(() -> setBusy(-1));
                }
            });
        } catch (RejectedExecutionException e) {
            setBusy(-1);
        }
    }

    private void setBusy(int delta) {
        busy = Math.max(0, busy + delta);
        boolean now = busy > 0;
        actions.forEach(c -> c.setEnabled(!now));
        updateSelectionButtons();
    }

    private void edt(Runnable r) {
        if (disposed) return;
        if (SwingUtilities.isEventDispatchThread()) {
            if (!disposed) r.run();
        } else {
            SwingUtilities.invokeLater(() -> {
                if (!disposed) r.run();
            });
        }
    }

    private void status(String message) {
        if (!disposed && statusLabel != null) edt(() -> statusLabel.setText(message));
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

    private JButton action(String text, Runnable handler) {
        JButton b = new JButton(text);
        b.addActionListener(e -> handler.run());
        actions.add(b);
        return b;
    }

    private static Color borderColor() {
        Color c = UIManager.getColor("Component.borderColor");
        return c != null ? c : new Color(190, 190, 190);
    }

    private static JPanel cardPanel() {
        JPanel p = new JPanel();
        p.setBorder(new CompoundBorder(new LineBorder(borderColor(), 1, true), new EmptyBorder(10, 10, 10, 10)));
        return p;
    }

    private static JPanel card(JComponent... children) {
        JPanel box = cardPanel();
        box.setLayout(new BoxLayout(box, BoxLayout.Y_AXIS));
        addVertical(box, children);
        return box;
    }

    private static void addVertical(JPanel parent, JComponent... children) {
        for (int i = 0; i < children.length; i++) {
            JComponent c = children[i];
            c.setAlignmentX(Component.LEFT_ALIGNMENT);
            parent.add(c);
            if (i + 1 < children.length) {
                parent.add(Box.createVerticalStrut(8));
            }
        }
    }

    private static JPanel header(String title, JComponent... right) {
        JLabel label = new JLabel(title);
        Font f = label.getFont();
        if (f != null) label.setFont(f.deriveFont(Font.BOLD, f.getSize2D() * 1.08f));

        JPanel rightBox = new JPanel();
        rightBox.setLayout(new BoxLayout(rightBox, BoxLayout.X_AXIS));
        rightBox.setOpaque(false);
        for (int i = 0; i < right.length; i++) {
            if (i > 0) rightBox.add(Box.createHorizontalStrut(8));
            rightBox.add(right[i]);
        }

        JPanel row = new JPanel(new BorderLayout(8, 0));
        row.setOpaque(false);
        row.add(label, BorderLayout.WEST);
        row.add(rightBox, BorderLayout.EAST);
        return row;
    }

    private JLabel stepTitle(String key) {
        JLabel label = new JLabel(t(key));
        Font f = label.getFont();
        if (f != null) label.setFont(f.deriveFont(Font.BOLD));
        return label;
    }

    private static JLabel badgeLabel(String text) {
        JLabel label = new JLabel(text);
        label.setOpaque(true);
        Color bg = UIManager.getColor("Panel.background");
        if (bg != null) {
            label.setBackground(new Color(
                    Math.max(0, bg.getRed() - 12),
                    Math.max(0, bg.getGreen() - 12),
                    Math.max(0, bg.getBlue() - 12)));
        }
        label.setBorder(new CompoundBorder(new LineBorder(borderColor(), 1, true), new EmptyBorder(2, 8, 2, 8)));
        Font f = label.getFont();
        if (f != null) label.setFont(f.deriveFont(f.getSize2D() * 0.92f));
        return label;
    }

    private static JLabel hintLabel(String text) {
        JLabel label = new JLabel(text);
        Color muted = UIManager.getColor("Label.disabledForeground");
        label.setForeground(muted != null ? muted : Color.GRAY);
        Font f = label.getFont();
        if (f != null) label.setFont(f.deriveFont(f.getSize2D() * 0.92f));
        return label;
    }

    private static JTextArea wrappingHint(String text) {
        JTextArea area = new JTextArea(text, 2, 42);
        area.setLineWrap(true);
        area.setWrapStyleWord(true);
        area.setEditable(false);
        area.setOpaque(false);
        area.setFocusable(false);
        area.setBorder(BorderFactory.createEmptyBorder());
        Color muted = UIManager.getColor("Label.disabledForeground");
        area.setForeground(muted != null ? muted : Color.GRAY);
        Font base = UIManager.getFont("Label.font");
        if (base != null) area.setFont(base.deriveFont(base.getSize2D() * 0.92f));
        return area;
    }

    private static JPanel formGrid() {
        JPanel grid = new JPanel(new GridBagLayout());
        grid.setOpaque(false);
        return grid;
    }

    private static void addFormRow(JPanel grid, int row, String labelText, JComponent value) {
        GridBagConstraints lc = new GridBagConstraints();
        lc.gridx = 0;
        lc.gridy = row;
        lc.weightx = 0.0;
        lc.anchor = GridBagConstraints.EAST;
        lc.insets = new Insets(row == 0 ? 0 : 6, 0, 0, 8);
        JLabel lbl = new JLabel(labelText, SwingConstants.RIGHT);
        lbl.setPreferredSize(new Dimension(LABEL_WIDTH, lbl.getPreferredSize().height));
        grid.add(lbl, lc);

        GridBagConstraints vc = new GridBagConstraints();
        vc.gridx = 1;
        vc.gridy = row;
        vc.weightx = 1.0;
        vc.fill = GridBagConstraints.HORIZONTAL;
        vc.anchor = GridBagConstraints.WEST;
        vc.insets = new Insets(row == 0 ? 0 : 6, 0, 0, 0);
        grid.add(value, vc);
    }

    private Window window() {
        return frameRoot == null ? null : SwingUtilities.getWindowAncestor(frameRoot);
    }

    private void chooseDirectory(JTextField target, Path fallback) {
        JFileChooser chooser = new JFileChooser();
        chooser.setFileSelectionMode(JFileChooser.DIRECTORIES_ONLY);
        chooser.setAcceptAllFileFilterUsed(false);
        File current = target.getText().isBlank() ? null : new File(target.getText().trim());
        if (current != null && !current.isAbsolute()) current = gameRoot.resolve(current.getPath()).toFile();
        File initial = current != null && current.isDirectory() ? current
                : fallback != null && fallback.toFile().isDirectory() ? fallback.toFile() : gameRoot.toFile();
        if (initial.isDirectory()) chooser.setCurrentDirectory(initial);
        if (chooser.showOpenDialog(window()) == JFileChooser.APPROVE_OPTION && chooser.getSelectedFile() != null) {
            target.setText(chooser.getSelectedFile().getAbsolutePath());
        }
    }

    private boolean confirm(String message) {
        return JOptionPane.showConfirmDialog(
                window(),
                message,
                t("win.title"),
                JOptionPane.OK_CANCEL_OPTION,
                JOptionPane.QUESTION_MESSAGE) == JOptionPane.OK_OPTION;
    }

    /** Panel that tracks viewport width inside a JScrollPane so cards never overflow horizontally. */
    private static final class ScrollablePanel extends JPanel implements Scrollable {
        @Override public Dimension getPreferredScrollableViewportSize() { return getPreferredSize(); }
        @Override public int getScrollableUnitIncrement(Rectangle r, int orientation, int direction) { return 16; }
        @Override public int getScrollableBlockIncrement(Rectangle r, int orientation, int direction) { return 64; }
        @Override public boolean getScrollableTracksViewportWidth() { return true; }
        @Override public boolean getScrollableTracksViewportHeight() { return false; }
    }

    /** Standard JTextField with muted placeholder text when empty. */
    private static final class PlaceholderTextField extends JTextField {
        private String placeholder = "";

        PlaceholderTextField() {}

        PlaceholderTextField(String placeholder) {
            this.placeholder = placeholder == null ? "" : placeholder;
        }

        void setPlaceholder(String placeholder) {
            this.placeholder = placeholder == null ? "" : placeholder;
            repaint();
        }

        @Override
        protected void paintComponent(Graphics g) {
            super.paintComponent(g);
            if (getText().isEmpty() && !placeholder.isEmpty() && !isFocusOwner()) {
                Graphics2D g2 = (Graphics2D) g.create();
                try {
                    g2.setRenderingHint(RenderingHints.KEY_TEXT_ANTIALIASING, RenderingHints.VALUE_TEXT_ANTIALIAS_ON);
                    Color muted = UIManager.getColor("TextField.inactiveForeground");
                    g2.setColor(muted != null ? muted : Color.GRAY);
                    Insets ins = getInsets();
                    FontMetrics fm = g2.getFontMetrics();
                    int y = (getHeight() - fm.getHeight()) / 2 + fm.getAscent();
                    g2.drawString(placeholder, ins.left + 2, y);
                } finally {
                    g2.dispose();
                }
            }
        }
    }
}
