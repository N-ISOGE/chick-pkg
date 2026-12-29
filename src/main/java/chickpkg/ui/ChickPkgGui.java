package chickpkg.ui;

import chickpkg.crypto.ChickPkgKeyStore;
import chickpkg.crypto.PublisherProfileMeta;
import chickpkg.ipfs.KuboClient;
import chickpkg.ipfs.PathSafety;
import chickpkg.pkg.BgaClassifier;
import chickpkg.pkg.ChickPkgConfig;
import chickpkg.pkg.ChickPkgConfig.Seeding;
import chickpkg.pkg.ChickPkgToml;
import chickpkg.pkg.PackagePublisher;
import chickpkg.pkg.PackageService;
import chickpkg.pkg.WalUpdater;
import chickpkg.util.DebugLog;

import javax.swing.*;
import javax.swing.border.CompoundBorder;
import javax.swing.border.EmptyBorder;
import javax.swing.border.LineBorder;
import javax.swing.border.MatteBorder;
import javax.swing.event.DocumentEvent;
import javax.swing.event.DocumentListener;
import javax.swing.table.AbstractTableModel;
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
import java.util.regex.Pattern;

/**
 * Standalone Swing settings and publishing window launched via {@code --gui}.
 * Uses standard Java 17 {@code java.desktop} Swing components with zero JavaFX or host dependencies.
 * Opening the window reads only local config, state and keystore files;
 * Kubo is contacted only from explicit user actions on one serialized background worker.
 */
public final class ChickPkgGui {
    private static final int LABEL_WIDTH = 112;
    private static final Pattern PACKAGE_ID_PATTERN = Pattern.compile("[a-z0-9][a-z0-9-]{0,63}");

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
    private JButton syncBtn, unpinBtn, removeBtn, detachMfsBtn;
    private JTextArea statusLabel;

    private Local local;
    private PackageService.ReconcileReport report;
    private PublishedInfo lastPublish;
    private final Set<String> expanded = new HashSet<>();
    /** Optimistic-concurrency token and form snapshot captured when chick-pkg.toml was last scanned or saved. */
    private String loadedSourceSha256 = "";
    private FormSnapshot loadedFormSnapshot;
    private boolean loadedExists;

    private JPanel frameRoot;
    private JLabel badge;
    private PlaceholderTextField rpcField;
    private JTextField tokenField, saveField;
    private JButton saveBrowse;
    private JPanel recoveryBar;
    private JLabel summaryLabel, policyHint;
    private JTextArea legacyHint;
    private PublishBanner publishBanner;
    private JTree tree;
    private PlaceholderTextField addName, addSource;
    private JComboBox<Seeding> seedingBox;
    private JCheckBox bgaBox, preserveBox, debugBox;
    private JTextField folderField, idField, nameField, versionField, eventField, cidField;
    private JTextArea authorsArea;
    private JCheckBox stagefileBox, absorbNestedBox, keepBox, ipnsBox;
    private JComboBox<PublisherProfileMeta> publisherKeyBox, ipnsKeyBox;

    /** Snapshot of local files; collected off the Swing EDT (public key metadata only). */
    private record Local(ChickPkgConfig cfg, String rpcUrl, ChickPkgConfig.State state,
            List<PublisherProfileMeta> keys, Path ipfsRoot, Set<String> installedDirs, boolean recoveryPending) {}

    private record PublishRequest(String folder, String publisherKeyId, String ipnsKeyId,
            String ipnsKeyName, boolean keep, boolean ipns) {}

    private record PublishedInfo(String id, String name, String cid, String ipnsId, boolean ipnsPublished,
            String publisherKeyId, String ipnsKeyId, String ipnsKeyName) {
        static PublishedInfo from(PackagePublisher.PublishResult res, String fallbackPublisherKeyId,
                String fallbackIpnsKeyId, String fallbackIpnsKeyName) {
            String pubKey = (res.keyId() != null && !res.keyId().isBlank())
                    ? res.keyId() : Objects.toString(fallbackPublisherKeyId, "");
            String ipnsKey = (res.ipnsKeyId() != null && !res.ipnsKeyId().isBlank())
                    ? res.ipnsKeyId() : Objects.toString(fallbackIpnsKeyId, "");
            String ipnsName = (res.ipnsKeyName() != null && !res.ipnsKeyName().isBlank())
                    ? res.ipnsKeyName() : Objects.toString(fallbackIpnsKeyName, "");
            return new PublishedInfo(res.id(), res.name(), res.cid(), Objects.toString(res.ipnsId(), ""),
                    res.ipnsPublished(), pubKey, ipnsKey, ipnsName);
        }

        PublishedInfo withIpnsPublished(String newIpnsId) {
            return new PublishedInfo(id, name, cid, Objects.toString(newIpnsId, ""), true,
                    publisherKeyId, ipnsKeyId, ipnsKeyName);
        }
    }

    private record PublishOutcome(PackagePublisher.PublishResult result, Local local, Throwable ipnsError,
            PackagePublisher.PublishOutcomeReason reason) {}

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

    /** Builds the 4-card scrollable pane plus top recovery banner and 2-row bottom status/Debug/Close bar. */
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

        statusLabel = wrappingHint("");
        statusLabel.setRows(1);
        statusLabel.setVisible(false);

        JButton closeBtn = new JButton(t("btn.close"));
        closeBtn.addActionListener(e -> {
            Window w = window();
            if (w != null && confirmClose(w)) {
                w.dispose();
            }
        });

        // Row 1: status text (variable height, hidden when blank). Row 2: controls that are never crushed.
        JPanel controlsRow = new JPanel(new BorderLayout(8, 0));
        controlsRow.setOpaque(false);
        controlsRow.add(debugBox, BorderLayout.WEST);
        controlsRow.add(closeBtn, BorderLayout.EAST);

        JPanel footer = new JPanel();
        footer.setLayout(new BoxLayout(footer, BoxLayout.Y_AXIS));
        footer.setBorder(new EmptyBorder(8, 12, 10, 12));
        statusLabel.setAlignmentX(Component.LEFT_ALIGNMENT);
        controlsRow.setAlignmentX(Component.LEFT_ALIGNMENT);
        footer.add(statusLabel);
        footer.add(Box.createVerticalStrut(4));
        footer.add(controlsRow);

        JPanel bottom = new JPanel(new BorderLayout());
        bottom.add(new JSeparator(SwingConstants.HORIZONTAL), BorderLayout.NORTH);
        bottom.add(footer, BorderLayout.CENTER);

        frameRoot = new JPanel(new BorderLayout());
        frameRoot.add(recoveryBar(), BorderLayout.NORTH);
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
        DocumentListener connListener = onDocumentChange(this::connectionEdited);
        rpcField.getDocument().addDocumentListener(connListener);
        tokenField.getDocument().addDocumentListener(connListener);
        saveField.addActionListener(e -> autoSaveSaveFolder());
        saveField.addFocusListener(new FocusAdapter() {
            @Override
            public void focusLost(FocusEvent e) {
                autoSaveSaveFolder();
            }
        });
        JButton browse = new JButton(t("btn.browse"));
        browse.addActionListener(e -> {
            String before = saveField.getText();
            chooseDirectory(saveField, local == null ? gameRoot : local.ipfsRoot());
            if (!Objects.equals(before, saveField.getText())) autoSaveSaveFolder();
        });
        saveBrowse = browse;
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
        detachMfsBtn = action(t("btn.detachMfs"), this::detachMfsSelected);
        detachMfsBtn.setToolTipText(t("tip.detachMfs"));
        removeBtn = action(t("btn.remove"), this::removeSelected);
        removeBtn.setToolTipText(t("tip.remove"));

        JPanel toolbar = new JPanel();
        toolbar.setLayout(new BoxLayout(toolbar, BoxLayout.X_AXIS));
        toolbar.setOpaque(false);
        toolbar.add(syncBtn);
        toolbar.add(Box.createHorizontalStrut(6));
        toolbar.add(unpinBtn);
        toolbar.add(Box.createHorizontalStrut(6));
        toolbar.add(detachMfsBtn);
        toolbar.add(Box.createHorizontalStrut(8));
        JSeparator sep = new JSeparator(SwingConstants.VERTICAL);
        sep.setMaximumSize(new Dimension(2, 24));
        toolbar.add(sep);
        toolbar.add(Box.createHorizontalStrut(8));
        toolbar.add(removeBtn);
        toolbar.add(Box.createHorizontalGlue());

        legacyHint = wrappingHint(t("hint.legacy"));
        legacyHint.setVisible(false);

        tree = new JTree(new DefaultTreeModel(new DefaultMutableTreeNode(PackageTreeRow.group(""))));
        tree.setRootVisible(false);
        tree.setShowsRootHandles(true);
        tree.getSelectionModel().setSelectionMode(TreeSelectionModel.SINGLE_TREE_SELECTION);
        tree.addTreeSelectionListener(e -> updateSelectionButtons());
        JScrollPane treeScroll = new JScrollPane(tree);
        treeScroll.setPreferredSize(new Dimension(560, 220));
        treeScroll.setMinimumSize(new Dimension(300, 140));

        addName = new PlaceholderTextField(t("lbl.name"));
        addName.setPreferredSize(new Dimension(140, addName.getPreferredSize().height));
        addSource = new PlaceholderTextField(t("lbl.source"));
        JButton add = action(t("btn.add"), this::addSubscription);

        JPanel addBar = new JPanel(new GridBagLayout());
        addBar.setOpaque(false);
        GridBagConstraints ac = new GridBagConstraints();
        ac.gridy = 0;
        ac.fill = GridBagConstraints.HORIZONTAL;
        ac.gridx = 0;
        ac.weightx = 0.0;
        ac.insets = new Insets(0, 0, 0, 6);
        addBar.add(addName, ac);
        ac.gridx = 1;
        ac.weightx = 1.0;
        addBar.add(addSource, ac);
        ac.gridx = 2;
        ac.weightx = 0.0;
        ac.insets = new Insets(0, 0, 0, 0);
        addBar.add(add, ac);

        JPanel top = new JPanel();
        top.setLayout(new BoxLayout(top, BoxLayout.Y_AXIS));
        top.setOpaque(false);
        addVertical(top, header(t("title.subs"), summaryLabel), toolbar, legacyHint);

        JPanel box = cardPanel();
        box.setLayout(new BorderLayout(0, 8));
        box.add(top, BorderLayout.NORTH);
        box.add(treeScroll, BorderLayout.CENTER);
        box.add(addBar, BorderLayout.SOUTH);
        return box;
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
            Seeding next = (Seeding) seedingBox.getSelectedItem();
            Seeding prev = lastSeeding;
            lastSeeding = next == null ? Seeding.none : next;
            autoSavePolicy(prev, next, true);
        });
        bgaBox = new JCheckBox(t("chk.bga"));
        preserveBox = new JCheckBox(t("chk.preserve"));
        bgaBox.addActionListener(e -> autoSavePolicy(null, null, true));
        preserveBox.addActionListener(e -> autoSavePolicy(null, null, false));
        configInputs.addAll(List.of(seedingBox, bgaBox, preserveBox));
        updatePolicyHint();

        JPanel checks = new JPanel();
        checks.setLayout(new BoxLayout(checks, BoxLayout.X_AXIS));
        checks.setOpaque(false);
        checks.add(bgaBox);
        checks.add(Box.createHorizontalStrut(16));
        checks.add(preserveBox);
        checks.add(Box.createHorizontalGlue());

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

    // ---- Card 4: publish (collapsible) ----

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
        idField.getDocument().addDocumentListener(onDocumentChange(() -> refreshIpnsKeyChoices(null)));
        nameField = new JTextField();
        versionField = new JTextField();
        versionField.setPreferredSize(new Dimension(160, versionField.getPreferredSize().height));
        versionField.setMaximumSize(new Dimension(160, versionField.getPreferredSize().height));
        JPanel versionWrap = new JPanel(new BorderLayout());
        versionWrap.setOpaque(false);
        versionWrap.add(versionField, BorderLayout.WEST);

        authorsArea = new JTextArea(2, 24);
        authorsArea.setLineWrap(false);
        authorsArea.setToolTipText(t("prompt.authors"));
        JScrollPane authorsScroll = new JScrollPane(authorsArea,
                ScrollPaneConstants.VERTICAL_SCROLLBAR_AS_NEEDED,
                ScrollPaneConstants.HORIZONTAL_SCROLLBAR_AS_NEEDED);

        eventField = new JTextField();
        stagefileBox = new JCheckBox(t("chk.stagefile"), true);
        absorbNestedBox = new JCheckBox(t("chk.absorb"));
        absorbNestedBox.setToolTipText(t("tip.absorb"));
        JButton saveToml = action(t("btn.saveToml"), this::saveToml);
        JPanel metaActions = new JPanel();
        metaActions.setLayout(new BoxLayout(metaActions, BoxLayout.X_AXIS));
        metaActions.setOpaque(false);
        metaActions.add(stagefileBox);
        metaActions.add(Box.createHorizontalStrut(12));
        metaActions.add(absorbNestedBox);
        metaActions.add(Box.createHorizontalGlue());
        metaActions.add(saveToml);

        JPanel step1 = formGrid();
        addFormRow(step1, 0, t("lbl.folder"), folderRow);
        addFormRow(step1, 1, t("lbl.id"), idField);
        addFormRow(step1, 2, t("lbl.name"), nameField);
        addFormRow(step1, 3, t("lbl.version"), versionWrap);
        addFormRowTop(step1, 4, t("lbl.authors"), authorsScroll);
        addFormRow(step1, 5, t("lbl.event"), eventField);
        addFormRow(step1, 6, "", metaActions);

        // Step 2: 2-tier Publisher key + conditional Pack IPNS key
        publisherKeyBox = profileComboBox();
        JButton newPublisherKeyBtn = action(t("btn.newPublisherKey"), this::newPublisherKey);
        JButton manageKeysBtn = action(t("btn.manageKeys"), this::openKeyManagerDialog);
        JPanel pubKeyBtns = new JPanel(new FlowLayout(FlowLayout.RIGHT, 6, 0));
        pubKeyBtns.setOpaque(false);
        pubKeyBtns.add(newPublisherKeyBtn);
        pubKeyBtns.add(manageKeysBtn);
        JPanel publisherKeyRow = new JPanel(new BorderLayout(6, 0));
        publisherKeyRow.setOpaque(false);
        publisherKeyRow.add(publisherKeyBox, BorderLayout.CENTER);
        publisherKeyRow.add(pubKeyBtns, BorderLayout.EAST);
        JTextArea publisherKeyHint = wrappingHint(t("hint.publisherKey"));
        publisherKeyHint.setRows(1);

        JPanel publisherSection = new JPanel();
        publisherSection.setLayout(new BoxLayout(publisherSection, BoxLayout.Y_AXIS));
        publisherSection.setOpaque(false);
        addVerticalTight(publisherSection, new JLabel(t("lbl.publisherKey")), publisherKeyRow, publisherKeyHint);

        keepBox = new JCheckBox(t("chk.keep"), true);
        ipnsBox = new JCheckBox(t("chk.ipns"));
        JButton publish = action(t("btn.publish"), this::publish);
        JPanel publishRow = new JPanel();
        publishRow.setLayout(new BoxLayout(publishRow, BoxLayout.X_AXIS));
        publishRow.setOpaque(false);
        publishRow.add(keepBox);
        publishRow.add(Box.createHorizontalStrut(12));
        publishRow.add(ipnsBox);
        publishRow.add(Box.createHorizontalGlue());
        publishRow.add(publish);

        ipnsKeyBox = profileComboBox();
        JButton newPackIpnsKeyBtn = action(t("btn.newPackIpnsKey"), this::newPackIpnsKey);
        JButton importKeyBtn = action(t("btn.importKey"), this::importKey);
        JPanel ipnsKeyBtns = new JPanel(new FlowLayout(FlowLayout.RIGHT, 6, 0));
        ipnsKeyBtns.setOpaque(false);
        ipnsKeyBtns.add(newPackIpnsKeyBtn);
        ipnsKeyBtns.add(importKeyBtn);
        JPanel ipnsKeyRow = new JPanel(new BorderLayout(6, 0));
        ipnsKeyRow.setOpaque(false);
        ipnsKeyRow.add(ipnsKeyBox, BorderLayout.CENTER);
        ipnsKeyRow.add(ipnsKeyBtns, BorderLayout.EAST);
        JTextArea ipnsKeyHint = wrappingHint(t("hint.packIpnsKey"));
        ipnsKeyHint.setRows(2);

        JPanel ipnsSection = new JPanel();
        ipnsSection.setLayout(new BoxLayout(ipnsSection, BoxLayout.Y_AXIS));
        ipnsSection.setOpaque(false);
        addVerticalTight(ipnsSection, new JLabel(t("lbl.packIpnsKey")), ipnsKeyRow, ipnsKeyHint);
        ipnsSection.setVisible(false);

        ipnsBox.addActionListener(e -> {
            ipnsSection.setVisible(ipnsBox.isSelected());
            ipnsSection.revalidate();
            if (frameRoot != null) {
                frameRoot.revalidate();
                frameRoot.repaint();
            }
        });

        JPanel step2 = new JPanel();
        step2.setLayout(new BoxLayout(step2, BoxLayout.Y_AXIS));
        step2.setOpaque(false);
        addVertical(step2, publisherSection, publishRow, ipnsSection);

        // Step 3: result
        cidField = new JTextField();
        cidField.setEditable(false);
        JButton copy = new JButton(t("btn.copy"));
        copy.addActionListener(e -> copyCidToClipboard(cidField.getText()));
        JButton addSub = action(t("btn.addSub"), () -> addPublishedSubscription(lastPublish));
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

        JPanel body = new JPanel();
        body.setLayout(new BoxLayout(body, BoxLayout.Y_AXIS));
        body.setOpaque(false);
        body.setBorder(new EmptyBorder(8, 0, 0, 0));
        addVertical(body,
                publishBanner.node(),
                stepTitle("step.source"), step1, new JSeparator(SwingConstants.HORIZONTAL),
                stepTitle("step.sign"), step2, new JSeparator(SwingConstants.HORIZONTAL),
                stepTitle("step.result"), step3);
        body.setVisible(false);

        JToggleButton toggle = new JToggleButton("\u25B6 " + t("title.publish"), false);
        toggle.setHorizontalAlignment(SwingConstants.LEFT);
        toggle.setFocusPainted(false);
        toggle.setBorderPainted(false);
        toggle.setContentAreaFilled(false);
        Font tf = toggle.getFont();
        if (tf != null) toggle.setFont(tf.deriveFont(Font.BOLD, tf.getSize2D() * 1.08f));
        toggle.addActionListener(e -> {
            boolean exp = toggle.isSelected();
            toggle.setText((exp ? "\u25BC " : "\u25B6 ") + t("title.publish"));
            body.setVisible(exp);
            body.revalidate();
            if (frameRoot != null) {
                frameRoot.revalidate();
                frameRoot.repaint();
            }
        });

        JPanel container = cardPanel();
        container.setLayout(new BorderLayout());
        container.add(toggle, BorderLayout.NORTH);
        container.add(body, BorderLayout.CENTER);
        return container;
    }

    // ---- interrupted transaction recovery ----

    /** Hidden until a pending tx.journal is seen; recovery runs only when the user asks for it. */
    private JPanel recoveryBar() {
        JTextArea text = new JTextArea(t("rec.banner"));
        text.setLineWrap(true);
        text.setWrapStyleWord(true);
        text.setEditable(false);
        text.setOpaque(false);
        text.setFocusable(false);
        text.setBorder(BorderFactory.createEmptyBorder());
        Font baseFont = UIManager.getFont("Label.font");
        if (baseFont != null) text.setFont(baseFont);

        JButton recover = action(t("btn.recoverNow"), this::recoverNow);
        recoveryBar = new JPanel(new BorderLayout(8, 0));
        recoveryBar.setBackground(new Color(232, 242, 254));
        recoveryBar.setOpaque(true);
        recoveryBar.setBorder(new CompoundBorder(
                new MatteBorder(0, 0, 1, 0, new Color(110, 160, 220)),
                new EmptyBorder(8, 12, 8, 12)));
        recoveryBar.add(text, BorderLayout.CENTER);
        recoveryBar.add(recover, BorderLayout.EAST);
        recoveryBar.setVisible(false);
        return recoveryBar;
    }

    /** Changing ipfs_root while a journal is pending would strand the recovery, so the save folder is locked. */
    private void updateRecoveryUi() {
        boolean pending = local != null && local.recoveryPending();
        recoveryBar.setVisible(pending);
        if (initialLoaded) {
            saveField.setEnabled(!pending);
            saveBrowse.setEnabled(!pending);
        }
        if (frameRoot != null) {
            frameRoot.revalidate();
            frameRoot.repaint();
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
                rpcField.setPlaceholder(cfg.kuboEndpoint);
                tokenField.setText(cfg.authTokenEnv);
                saveField.setText(cfg.ipfsRoot);
                lastSubmittedSaveFolder = cfg.ipfsRoot;
                lastSeeding = cfg.seeding;
                seedingBox.setSelectedItem(cfg.seeding);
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
        updateRecoveryUi();
        refreshKeyCombos(null, null);
        rebuildTree();
    }

    private JComboBox<PublisherProfileMeta> profileComboBox() {
        var box = new JComboBox<PublisherProfileMeta>();
        box.setMinimumSize(new Dimension(140, box.getPreferredSize().height));
        box.setRenderer(new DefaultListCellRenderer() {
            @Override
            public Component getListCellRendererComponent(JList<?> list, Object value, int index,
                    boolean isSelected, boolean cellHasFocus) {
                super.getListCellRendererComponent(list, value, index, isSelected, cellHasFocus);
                setText(value instanceof PublisherProfileMeta meta ? meta.displayName() : "");
                return this;
            }
        });
        return box;
    }

    private void refreshKeyCombos(String preferPublisherKeyId, String preferIpnsKeyId) {
        if (publisherKeyBox == null || ipnsKeyBox == null) return;
        List<PublisherProfileMeta> all = local == null ? List.of() : local.keys();
        List<PublisherProfileMeta> publishers = all.stream().filter(PublisherProfileMeta::isPublisher).toList();
        PublisherProfileMeta currentPub = (PublisherProfileMeta) publisherKeyBox.getSelectedItem();
        String prevPubId = currentPub == null ? null : currentPub.keyId();
        String targetPubId = preferPublisherKeyId != null ? preferPublisherKeyId : prevPubId;

        DefaultComboBoxModel<PublisherProfileMeta> pubModel = new DefaultComboBoxModel<>();
        publishers.forEach(pubModel::addElement);
        publisherKeyBox.setModel(pubModel);
        PublisherProfileMeta selectedPub = targetPubId == null ? null
                : publishers.stream().filter(p -> p.keyId().equals(targetPubId)).findFirst().orElse(null);
        if (selectedPub == null && !publishers.isEmpty()) selectedPub = publishers.get(0);
        publisherKeyBox.setSelectedItem(selectedPub);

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
        PublisherProfileMeta currentIpns = (PublisherProfileMeta) ipnsKeyBox.getSelectedItem();
        String prevId = currentIpns == null ? null : currentIpns.keyId();

        DefaultComboBoxModel<PublisherProfileMeta> ipnsModel = new DefaultComboBoxModel<>();
        matching.forEach(ipnsModel::addElement);
        ipnsKeyBox.setModel(ipnsModel);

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
        ipnsKeyBox.setSelectedItem(selected);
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
        Seeding selectedSeeding = (Seeding) seedingBox.getSelectedItem();
        Seeding seeding = selectedSeeding == null ? Seeding.none : selectedSeeding;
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
        DefaultTreeModel existingModel = (DefaultTreeModel) tree.getModel();
        if (existingModel != null && existingModel.getRoot() instanceof DefaultMutableTreeNode prevRoot) {
            rememberExpanded(prevRoot);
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
        List<DefaultMutableTreeNode> toExpand = new ArrayList<>();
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
            if (expanded.contains(key(subRow))) toExpand.add(item);
        }

        if (!state.published.isEmpty()) {
            PackageTreeRow grpRow = PackageTreeRow.group(t("grp.published") + " (" + state.published.size() + ")");
            DefaultMutableTreeNode group = new DefaultMutableTreeNode(grpRow);
            toExpand.add(group);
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
                if (expanded.contains(key(pubRow))) toExpand.add(item);
            }
            rootNode.add(group);
        }
        tree.setModel(new DefaultTreeModel(rootNode));
        for (DefaultMutableTreeNode node : toExpand) {
            tree.expandPath(new TreePath(node.getPath()));
        }
        summaryLabel.setText(PanelText.summaryLine(locale, cfg.subscriptions.size(), seedingCount, state.published.size()));
        boolean legacy = !state.legacyUnattributed.isEmpty();
        legacyHint.setVisible(legacy);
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
        detachMfsBtn.setEnabled(!disabled && hasMfsDrift(row));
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
        JCheckBox releasePins = new JCheckBox(t("chk.removeReleasePins"), true);
        JTextArea msgArea = dialogMessageArea(t("dlg.remove", name, previewPath));
        JPanel panel = new JPanel();
        panel.setLayout(new BoxLayout(panel, BoxLayout.Y_AXIS));
        msgArea.setAlignmentX(Component.LEFT_ALIGNMENT);
        releasePins.setAlignmentX(Component.LEFT_ALIGNMENT);
        panel.add(msgArea);
        panel.add(Box.createVerticalStrut(10));
        panel.add(releasePins);
        int choice = JOptionPane.showConfirmDialog(window(), panel, t("win.title"),
                JOptionPane.OK_CANCEL_OPTION, JOptionPane.QUESTION_MESSAGE);
        if (choice != JOptionPane.OK_OPTION) return;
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
            var created = ChickPkgKeyStore.generateKey(dataDir, name, ChickPkgToml.KeyScope.publisher, "");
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
            var created = ChickPkgKeyStore.generateKey(dataDir, name, ChickPkgToml.KeyScope.package_scope, boundId);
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
        PlaceholderTextField nameInput = new PlaceholderTextField(promptText);
        nameInput.setColumns(26);
        nameInput.setText(Objects.toString(initialValue, ""));

        JPanel form = formGrid();
        addFormRow(form, 0, labelText, nameInput);

        JDialog dialog = new JDialog(owner, title, Dialog.ModalityType.APPLICATION_MODAL);
        dialog.setDefaultCloseOperation(WindowConstants.DISPOSE_ON_CLOSE);

        JButton okBtn = new JButton(UIManager.getString("OptionPane.okButtonText"));
        JButton cancelBtn = new JButton(t("btn.cancel"));
        okBtn.setEnabled(!nameInput.getText().isBlank());
        nameInput.getDocument().addDocumentListener(onDocumentChange(
                () -> okBtn.setEnabled(!nameInput.getText().isBlank())));

        final boolean[] accepted = { false };
        okBtn.addActionListener(e -> {
            accepted[0] = true;
            dialog.dispose();
        });
        cancelBtn.addActionListener(e -> dialog.dispose());

        JPanel buttons = new JPanel(new FlowLayout(FlowLayout.RIGHT, 8, 0));
        buttons.add(okBtn);
        buttons.add(cancelBtn);

        JPanel content = new JPanel(new BorderLayout(0, 12));
        content.setBorder(new EmptyBorder(12, 12, 12, 12));
        content.add(form, BorderLayout.CENTER);
        content.add(buttons, BorderLayout.SOUTH);

        dialog.setContentPane(content);
        dialog.getRootPane().setDefaultButton(okBtn);
        dialog.pack();
        dialog.setLocationRelativeTo(owner);
        dialog.addWindowListener(new WindowAdapter() {
            @Override
            public void windowOpened(WindowEvent e) {
                nameInput.requestFocusInWindow();
                if (!nameInput.getText().isEmpty()) nameInput.selectAll();
            }
        });
        dialog.setVisible(true);
        if (!accepted[0]) return null;
        String clean = nameInput.getText().trim();
        return clean.isEmpty() ? null : clean;
    }

    private final class KeyTableModel extends AbstractTableModel {
        private final String[] columns = {
                t("col.keyName"), t("col.keyRole"), t("col.keySync"), t("col.keyCreated"), t("col.keyLastUsed")
        };
        private List<PublisherProfileMeta> items = new ArrayList<>();

        void setItems(List<PublisherProfileMeta> next) {
            items = new ArrayList<>(next == null ? List.of() : next);
            fireTableDataChanged();
        }

        PublisherProfileMeta getAt(int row) {
            return row >= 0 && row < items.size() ? items.get(row) : null;
        }

        int indexOfKeyId(String keyId) {
            if (keyId == null) return -1;
            for (int i = 0; i < items.size(); i++) {
                if (keyId.equals(items.get(i).keyId())) return i;
            }
            return -1;
        }

        @Override public int getRowCount() { return items.size(); }
        @Override public int getColumnCount() { return columns.length; }
        @Override public String getColumnName(int col) { return columns[col]; }

        @Override
        public Object getValueAt(int rowIndex, int columnIndex) {
            PublisherProfileMeta m = items.get(rowIndex);
            return switch (columnIndex) {
                case 0 -> m.displayName();
                case 1 -> PanelText.keyRoleLabel(locale, m);
                case 2 -> PanelText.syncStateLabel(locale, m.syncState());
                case 3 -> PanelText.compactDate(m.createdAtEpochMs());
                case 4 -> PanelText.compactDate(m.lastUsedAtEpochMs());
                default -> "";
            };
        }
    }

    private void openKeyManagerDialog() {
        JDialog dialog = new JDialog(window(), t("dlg.keyManager"), Dialog.ModalityType.APPLICATION_MODAL);
        dialog.setDefaultCloseOperation(WindowConstants.DISPOSE_ON_CLOSE);
        dialog.setResizable(true);

        KeyTableModel model = new KeyTableModel();
        if (local != null) model.setItems(local.keys());

        JTable table = new JTable(model);
        table.setSelectionMode(ListSelectionModel.SINGLE_SELECTION);
        table.setFillsViewportHeight(true);
        table.setRowHeight(22);
        table.getColumnModel().getColumn(0).setPreferredWidth(190);
        table.getColumnModel().getColumn(1).setPreferredWidth(175);
        table.getColumnModel().getColumn(2).setPreferredWidth(120);
        table.getColumnModel().getColumn(3).setPreferredWidth(125);
        table.getColumnModel().getColumn(4).setPreferredWidth(125);

        JScrollPane tableScroll = new JScrollPane(table);
        tableScroll.setPreferredSize(new Dimension(740, 280));

        JLabel emptyHint = hintLabel(t("hint.keyManagerEmpty"));
        emptyHint.setVisible(model.getRowCount() == 0);

        JTextArea dlgStatus = wrappingHint("");
        dlgStatus.setRows(1);

        JButton renameBtn = new JButton(t("btn.keyRename"));
        JButton deleteBtn = new JButton(t("btn.keyDelete"));
        JButton exportBtn = new JButton(t("btn.keyExportRecovery"));
        JButton importBtn = new JButton(t("btn.keyImportRecovery"));
        JButton closeBtn = new JButton(t("btn.close"));
        closeBtn.addActionListener(e -> dialog.dispose());

        var dlgBusy = new java.util.concurrent.atomic.AtomicBoolean(false);
        Runnable updateButtons = () -> {
            boolean isBusy = dlgBusy.get();
            boolean hasSel = table.getSelectedRow() >= 0;
            renameBtn.setEnabled(!isBusy && hasSel);
            deleteBtn.setEnabled(!isBusy && hasSel);
            exportBtn.setEnabled(!isBusy && hasSel);
            importBtn.setEnabled(!isBusy);
        };
        table.getSelectionModel().addListSelectionListener(e -> {
            if (!e.getValueIsAdjusting()) updateButtons.run();
        });
        updateButtons.run();

        Consumer<String> setDlgStatus = msg -> dlgStatus.setText(Objects.toString(msg, ""));
        Consumer<String> refreshTable = selectKeyId -> {
            if (local == null) return;
            model.setItems(local.keys());
            emptyHint.setVisible(model.getRowCount() == 0);
            int idx = model.indexOfKeyId(selectKeyId);
            if (idx >= 0) table.setRowSelectionInterval(idx, idx);
            updateButtons.run();
        };

        renameBtn.addActionListener(e -> {
            var sel = model.getAt(table.getSelectedRow());
            if (sel == null) return;
            String newName = promptDisplayName(dialog, t("btn.keyRename"), t("dlg.keyRename"),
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

        deleteBtn.addActionListener(e -> {
            var sel = model.getAt(table.getSelectedRow());
            if (sel == null) return;
            if (!confirmOn(dialog, t("dlg.keyDelete", sel.displayName(),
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

        exportBtn.addActionListener(e -> {
            var sel = model.getAt(table.getSelectedRow());
            if (sel == null) return;
            char[] pass = promptExportPassphrase(dialog, sel.displayName());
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
                showRecoveryCodeDialog(dialog, code);
            }, err -> {
                dlgBusy.set(false);
                updateButtons.run();
                setDlgStatus.accept(t("st.error", PanelText.message(err)));
            });
        });

        importBtn.addActionListener(e -> {
            var req = promptImportRecovery(dialog);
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

        JPanel bar = new JPanel();
        bar.setLayout(new BoxLayout(bar, BoxLayout.X_AXIS));
        bar.add(renameBtn);
        bar.add(Box.createHorizontalStrut(8));
        bar.add(deleteBtn);
        bar.add(Box.createHorizontalStrut(8));
        JSeparator sep = new JSeparator(SwingConstants.VERTICAL);
        sep.setMaximumSize(new Dimension(2, 24));
        bar.add(sep);
        bar.add(Box.createHorizontalStrut(8));
        bar.add(exportBtn);
        bar.add(Box.createHorizontalStrut(8));
        bar.add(importBtn);
        bar.add(Box.createHorizontalGlue());
        bar.add(closeBtn);

        JPanel south = new JPanel();
        south.setLayout(new BoxLayout(south, BoxLayout.Y_AXIS));
        bar.setAlignmentX(Component.LEFT_ALIGNMENT);
        dlgStatus.setAlignmentX(Component.LEFT_ALIGNMENT);
        emptyHint.setAlignmentX(Component.LEFT_ALIGNMENT);
        south.add(emptyHint);
        south.add(Box.createVerticalStrut(6));
        south.add(bar);
        south.add(Box.createVerticalStrut(6));
        south.add(dlgStatus);

        JPanel content = new JPanel(new BorderLayout(0, 10));
        content.setBorder(new EmptyBorder(12, 12, 12, 12));
        content.add(tableScroll, BorderLayout.CENTER);
        content.add(south, BorderLayout.SOUTH);

        dialog.setContentPane(content);
        dialog.pack();
        dialog.setLocationRelativeTo(window());
        dialog.setVisible(true);
        if (local != null) refreshKeyCombos(null, null);
        else reloadLocal(false);
    }

    private char[] promptExportPassphrase(Window owner, String displayName) {
        JTextArea prompt = dialogMessageArea(t("dlg.keyExportPrompt", displayName));
        JPasswordField pass1 = new JPasswordField(24);
        JPasswordField pass2 = new JPasswordField(24);
        JTextArea errLabel = wrappingHint("");
        errLabel.setRows(1);

        JPanel form = formGrid();
        addFormRow(form, 0, t("lbl.passphrase"), pass1);
        addFormRow(form, 1, t("lbl.passphraseConfirm"), pass2);

        JDialog dialog = new JDialog(owner, t("dlg.keyExportTitle"), Dialog.ModalityType.APPLICATION_MODAL);
        dialog.setDefaultCloseOperation(WindowConstants.DISPOSE_ON_CLOSE);

        JButton okBtn = new JButton(UIManager.getString("OptionPane.okButtonText"));
        JButton cancelBtn = new JButton(t("btn.cancel"));
        Runnable validate = () -> {
            char[] c1 = pass1.getPassword();
            char[] c2 = pass2.getPassword();
            try {
                if (c1.length < 8) {
                    okBtn.setEnabled(false);
                    errLabel.setText(c1.length == 0 ? "" : t("err.passphraseShort"));
                } else if (!Arrays.equals(c1, c2)) {
                    okBtn.setEnabled(false);
                    errLabel.setText(c2.length == 0 ? "" : t("err.passphraseMismatch"));
                } else {
                    okBtn.setEnabled(true);
                    errLabel.setText("");
                }
            } finally {
                Arrays.fill(c1, '\0');
                Arrays.fill(c2, '\0');
            }
        };
        DocumentListener dl = onDocumentChange(validate);
        pass1.getDocument().addDocumentListener(dl);
        pass2.getDocument().addDocumentListener(dl);
        validate.run();

        final boolean[] accepted = { false };
        okBtn.addActionListener(e -> {
            accepted[0] = true;
            dialog.dispose();
        });
        cancelBtn.addActionListener(e -> dialog.dispose());

        JPanel buttons = new JPanel(new FlowLayout(FlowLayout.RIGHT, 8, 0));
        buttons.add(okBtn);
        buttons.add(cancelBtn);

        JPanel body = new JPanel();
        body.setLayout(new BoxLayout(body, BoxLayout.Y_AXIS));
        addVertical(body, prompt, form, errLabel);

        JPanel content = new JPanel(new BorderLayout(0, 12));
        content.setBorder(new EmptyBorder(12, 12, 12, 12));
        content.add(body, BorderLayout.CENTER);
        content.add(buttons, BorderLayout.SOUTH);

        dialog.setContentPane(content);
        dialog.getRootPane().setDefaultButton(okBtn);
        dialog.pack();
        dialog.setLocationRelativeTo(owner);
        dialog.addWindowListener(new WindowAdapter() {
            @Override
            public void windowOpened(WindowEvent e) {
                pass1.requestFocusInWindow();
            }
        });
        dialog.setVisible(true);

        char[] out = accepted[0] ? pass1.getPassword() : null;
        pass1.setText("");
        pass2.setText("");
        return out;
    }

    private void showRecoveryCodeDialog(Window owner, String code) {
        JTextArea note = dialogMessageArea(t("dlg.keyExportResult"));
        JTextField codeField = new JTextField(code, 42);
        codeField.setEditable(false);
        JLabel copiedLabel = hintLabel("");
        JButton copyBtn = new JButton(t("btn.copy"));
        copyBtn.addActionListener(e -> {
            copyTextToClipboard(code);
            copiedLabel.setText(t("st.copied"));
        });
        JPanel row = new JPanel(new BorderLayout(6, 0));
        row.setOpaque(false);
        row.add(codeField, BorderLayout.CENTER);
        row.add(copyBtn, BorderLayout.EAST);

        JDialog dialog = new JDialog(owner, t("dlg.keyExportTitle"), Dialog.ModalityType.APPLICATION_MODAL);
        dialog.setDefaultCloseOperation(WindowConstants.DISPOSE_ON_CLOSE);
        JButton closeBtn = new JButton(t("btn.close"));
        closeBtn.addActionListener(e -> dialog.dispose());
        JPanel buttons = new JPanel(new FlowLayout(FlowLayout.RIGHT, 8, 0));
        buttons.add(closeBtn);

        JPanel body = new JPanel();
        body.setLayout(new BoxLayout(body, BoxLayout.Y_AXIS));
        addVertical(body, note, row, copiedLabel);

        JPanel content = new JPanel(new BorderLayout(0, 12));
        content.setBorder(new EmptyBorder(12, 12, 12, 12));
        content.add(body, BorderLayout.CENTER);
        content.add(buttons, BorderLayout.SOUTH);

        dialog.setContentPane(content);
        dialog.getRootPane().setDefaultButton(closeBtn);
        dialog.pack();
        dialog.setLocationRelativeTo(owner);
        dialog.addWindowListener(new WindowAdapter() {
            @Override
            public void windowOpened(WindowEvent e) {
                codeField.selectAll();
            }
        });
        dialog.setVisible(true);
    }

    private RecoveryImportRequest promptImportRecovery(Window owner) {
        PlaceholderTextField codeField = new PlaceholderTextField(ChickPkgKeyStore.RECOVERY_PREFIX + "...");
        codeField.setColumns(36);
        JPasswordField passField = new JPasswordField(24);
        JTextArea errLabel = wrappingHint("");
        errLabel.setRows(1);

        JPanel form = formGrid();
        addFormRow(form, 0, t("lbl.recoveryCode"), codeField);
        addFormRow(form, 1, t("lbl.passphrase"), passField);

        JDialog dialog = new JDialog(owner, t("dlg.keyImportTitle"), Dialog.ModalityType.APPLICATION_MODAL);
        dialog.setDefaultCloseOperation(WindowConstants.DISPOSE_ON_CLOSE);

        JButton okBtn = new JButton(UIManager.getString("OptionPane.okButtonText"));
        JButton cancelBtn = new JButton(t("btn.cancel"));
        Runnable validate = () -> {
            String c = codeField.getText().trim();
            char[] p = passField.getPassword();
            try {
                boolean okPass = p.length >= 8;
                okBtn.setEnabled(!c.isEmpty() && okPass);
                errLabel.setText(p.length > 0 && !okPass ? t("err.passphraseShort") : "");
            } finally {
                Arrays.fill(p, '\0');
            }
        };
        DocumentListener dl = onDocumentChange(validate);
        codeField.getDocument().addDocumentListener(dl);
        passField.getDocument().addDocumentListener(dl);
        validate.run();

        final boolean[] accepted = { false };
        okBtn.addActionListener(e -> {
            accepted[0] = true;
            dialog.dispose();
        });
        cancelBtn.addActionListener(e -> dialog.dispose());

        JPanel buttons = new JPanel(new FlowLayout(FlowLayout.RIGHT, 8, 0));
        buttons.add(okBtn);
        buttons.add(cancelBtn);

        JPanel body = new JPanel();
        body.setLayout(new BoxLayout(body, BoxLayout.Y_AXIS));
        addVertical(body, form, errLabel);

        JPanel content = new JPanel(new BorderLayout(0, 12));
        content.setBorder(new EmptyBorder(12, 12, 12, 12));
        content.add(body, BorderLayout.CENTER);
        content.add(buttons, BorderLayout.SOUTH);

        dialog.setContentPane(content);
        dialog.getRootPane().setDefaultButton(okBtn);
        dialog.pack();
        dialog.setLocationRelativeTo(owner);
        dialog.addWindowListener(new WindowAdapter() {
            @Override
            public void windowOpened(WindowEvent e) {
                codeField.requestFocusInWindow();
            }
        });
        dialog.setVisible(true);

        RecoveryImportRequest req = accepted[0]
                ? new RecoveryImportRequest(codeField.getText().trim(), passField.getPassword())
                : null;
        passField.setText("");
        return req;
    }

    private record Probe(String endpoint, String peerId, boolean remote, boolean peerChanged, boolean peerUnknown) {
        boolean needsConfirm() { return remote || peerChanged || peerUnknown; }
    }

    private Probe probeForKeyExport(boolean unconfirmedPeerChange) throws IOException {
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
        PublisherProfileMeta profile = (PublisherProfileMeta) ipnsKeyBox.getSelectedItem();
        if (profile == null || !profile.isPackageKey()) {
            status(t("err.selectPackIpnsKey"));
            return;
        }
        boolean unconfirmed = peerChangedUnconfirmed;
        submit(t("st.checking"), token -> probeForKeyExport(unconfirmed), probe -> {
            if (!confirmKeyExport(probe)) return;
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
        String folder = folderField.getText().trim();
        if (folder.isEmpty()) return;
        PublisherProfileMeta publisherKey = (PublisherProfileMeta) publisherKeyBox.getSelectedItem();
        if (publisherKey == null || !publisherKey.isPublisher()) {
            warnAlert(t("err.selectPublisherKey"));
            return;
        }
        boolean keep = keepBox.isSelected(), ipns = ipnsBox.isSelected();
        PublisherProfileMeta ipnsKey = ipns ? (PublisherProfileMeta) ipnsKeyBox.getSelectedItem() : null;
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
        JOptionPane.showMessageDialog(window(), dialogMessageArea(message), t("win.title"),
                JOptionPane.WARNING_MESSAGE);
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
        String folder = req.folder();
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
            edt(() -> row.showProgress(rowStage, rowDetail, pct));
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
                return new PublishOutcome(result, readLocal(), null, PackagePublisher.PublishOutcomeReason.OK);
            } catch (PackagePublisher.PartialPublishException partial) {
                DebugLog.logElapsed("gui.publish.partial", t0, "id=" + partial.partialResult().id()
                        + " cid=" + partial.partialResult().cid() + " err=" + PanelText.message(partial.getCause()));
                return new PublishOutcome(partial.partialResult(), readLocal(),
                        partial.getCause() == null ? partial : partial.getCause(), partial.reason());
            }
        }, done -> {
            var res = done.result();
            var info = PublishedInfo.from(res, req.publisherKeyId(), req.ipnsKeyId(), req.ipnsKeyName());
            job.result = info;
            lastPublish = info;
            cidField.setText(res.cid());
            applyLocal(done.local(), false);
            if (done.ipnsError() != null) {
                String detail = partialDetail(res.cid(), done.reason(), done.ipnsError());
                row.showOutcome(PublishBanner.Stage.PARTIAL, detail, !info.ipnsKeyId().isBlank(), true, false);
                status(displayName + " · " + detail);
                return;
            }
            if (ipns && !res.ipnsPublished()) {
                String detail = t("pub.ipnsStale", shortCid(res.cid()));
                row.showOutcome(PublishBanner.Stage.PARTIAL, detail, !info.ipnsKeyId().isBlank(), true, false);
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
        if (pub == null || pub.cid().isBlank() || pub.ipnsKeyId().isBlank()) return;
        String ipnsKeyRef = pub.ipnsKeyId();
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
                        ipnsKeyRef, null, approval, token, null);
                DebugLog.logElapsed("gui.publish.ipns_retry", t0, "id=" + pub.id() + " cid=" + pub.cid() + " ipns=" + ipnsId);
                return Map.entry(ipnsId, readLocal());
            }, done -> {
                peerChangedUnconfirmed = false;
                String ipnsId = done.getKey();
                var updated = pub.withIpnsPublished(ipnsId);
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
        copyTextToClipboard(cid);
    }

    private void copyTextToClipboard(String text) {
        if (text == null || text.isBlank()) return;
        Toolkit.getDefaultToolkit().getSystemClipboard().setContents(new StringSelection(text), null);
    }

    private static String shortCid(String cid) {
        if (cid == null || cid.length() <= 18) return Objects.toString(cid, "");
        return cid.substring(0, 10) + "…" + cid.substring(cid.length() - 6);
    }

    private void addPublishedSubscription(PublishedInfo pub) {
        if (pub == null) return;
        String source = pub.ipnsPublished() && !pub.ipnsId().isBlank() ? "ipns://" + pub.ipnsId() : pub.cid();
        boolean exists = local != null && local.cfg().subscriptions.stream().anyMatch(s -> s.id().equals(pub.id()));
        if (exists && !confirm(t("dlg.replaceSub", pub.id(), source))) return;
        submit(null, token -> {
            var current = ChickPkgConfig.load(dataDir).subscriptions.stream()
                    .filter(s -> s.id().equals(pub.id())).findFirst().orElse(null);
            if (current != null) {
                if (!exists) throw new IOException("Subscription '" + pub.id() + "' was added meanwhile; retry to confirm");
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
        if (publishBanner != null) publishBanner.setBusy(now);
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
        if (!disposed && statusLabel != null) {
            edt(() -> {
                boolean has = message != null && !message.isBlank();
                statusLabel.setText(has ? message : "");
                statusLabel.setVisible(has);
                Container parent = statusLabel.getParent();
                if (parent != null) {
                    parent.revalidate();
                    parent.repaint();
                }
            });
        }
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

    private static DocumentListener onDocumentChange(Runnable action) {
        return new DocumentListener() {
            @Override public void insertUpdate(DocumentEvent e) { action.run(); }
            @Override public void removeUpdate(DocumentEvent e) { action.run(); }
            @Override public void changedUpdate(DocumentEvent e) { action.run(); }
        };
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

    private static void addVerticalTight(JPanel parent, JComponent... children) {
        for (int i = 0; i < children.length; i++) {
            JComponent c = children[i];
            c.setAlignmentX(Component.LEFT_ALIGNMENT);
            parent.add(c);
            if (i + 1 < children.length) {
                parent.add(Box.createVerticalStrut(4));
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

    private static JTextArea dialogMessageArea(String text) {
        JTextArea area = new JTextArea(text);
        area.setColumns(44);
        area.setLineWrap(true);
        area.setWrapStyleWord(true);
        area.setEditable(false);
        area.setOpaque(false);
        area.setFocusable(false);
        area.setBorder(BorderFactory.createEmptyBorder());
        Font base = UIManager.getFont("Label.font");
        if (base != null) area.setFont(base);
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

    private static void addFormRowTop(JPanel grid, int row, String labelText, JComponent value) {
        GridBagConstraints lc = new GridBagConstraints();
        lc.gridx = 0;
        lc.gridy = row;
        lc.weightx = 0.0;
        lc.anchor = GridBagConstraints.NORTHEAST;
        lc.insets = new Insets(row == 0 ? 4 : 10, 0, 0, 8);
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
        return confirmOn(window(), message);
    }

    private boolean confirmOn(Component owner, String message) {
        return JOptionPane.showConfirmDialog(
                owner,
                dialogMessageArea(message),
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
