package chickpkg.ui;

import javax.swing.*;
import javax.swing.border.CompoundBorder;
import javax.swing.border.EmptyBorder;
import javax.swing.border.LineBorder;
import java.awt.*;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.function.Consumer;

/**
 * Pure Swing view component shown at the top of the publish card. It lists one row per publish
 * attempt (accumulated in-session) with live progress, cancellation, and outcome-specific recovery actions.
 * The container is hidden while it has no rows.
 */
final class PublishBanner {
    /** Localized stage/outcome shown next to the package name. */
    enum Stage { WAITING, SIGNING, UPLOADING, MFS, IPNS, DONE, PARTIAL, FAILED, CANCELLED }

    private static final int MAX_LIST_HEIGHT = 180;

    private final Locale locale;
    private final Consumer<Row> onCancel, onRetryIpns, onCopyCid, onAddSub, onRetry;
    private final JPanel container;
    private final JPanel rowsBox;
    private final JScrollPane scroll;
    private final List<Row> rows = new ArrayList<>();
    private boolean busy;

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

        rowsBox = new JPanel();
        rowsBox.setLayout(new BoxLayout(rowsBox, BoxLayout.Y_AXIS));
        rowsBox.setOpaque(false);
        rowsBox.setBorder(new EmptyBorder(1, 1, 1, 1));

        scroll = new JScrollPane(rowsBox,
                ScrollPaneConstants.VERTICAL_SCROLLBAR_AS_NEEDED,
                ScrollPaneConstants.HORIZONTAL_SCROLLBAR_NEVER);
        scroll.setBorder(BorderFactory.createEmptyBorder());
        scroll.setOpaque(false);
        scroll.getViewport().setOpaque(false);
        scroll.getVerticalScrollBar().setUnitIncrement(12);

        container = new JPanel(new BorderLayout()) {
            @Override
            public Dimension getPreferredSize() {
                if (!isVisible()) return new Dimension(0, 0);
                Dimension d = super.getPreferredSize();
                return new Dimension(d.width, Math.min(d.height, MAX_LIST_HEIGHT));
            }

            @Override
            public Dimension getMaximumSize() {
                if (!isVisible()) return new Dimension(0, 0);
                Dimension pref = getPreferredSize();
                return new Dimension(Integer.MAX_VALUE, Math.min(pref.height, MAX_LIST_HEIGHT));
            }
        };
        container.setOpaque(false);
        container.add(scroll, BorderLayout.CENTER);
        updateVisibility();
    }

    JComponent node() {
        return container;
    }

    /** Adds a new row at the top (newest first) in the waiting state. */
    Row addRow(String title, Object tag) {
        Row row = new Row(title, tag);
        rows.add(0, row);
        rebuildRowsBox();
        row.applyBusy();
        updateVisibility();
        return row;
    }

    /** Disables worker-bound recovery actions on every row while the serialized worker is busy. */
    void setBusy(boolean busy) {
        this.busy = busy;
        rows.forEach(Row::applyBusy);
    }

    int rowCount() {
        return rows.size();
    }

    private void remove(Row row) {
        rows.remove(row);
        rebuildRowsBox();
        updateVisibility();
    }

    private void rebuildRowsBox() {
        rowsBox.removeAll();
        for (int i = 0; i < rows.size(); i++) {
            if (i > 0) rowsBox.add(Box.createVerticalStrut(6));
            rowsBox.add(rows.get(i).box);
        }
        refresh();
    }

    private void updateVisibility() {
        boolean any = !rows.isEmpty();
        container.setVisible(any);
        refresh();
    }

    private void refresh() {
        rowsBox.revalidate();
        rowsBox.repaint();
        scroll.revalidate();
        scroll.repaint();
        container.revalidate();
        container.repaint();
        Container parent = container.getParent();
        if (parent != null) {
            parent.revalidate();
            parent.repaint();
        }
    }

    private static JButton button(String text, Runnable handler) {
        JButton b = new JButton(text);
        b.addActionListener(e -> handler.run());
        return b;
    }

    private static Color borderColor() {
        Color c = UIManager.getColor("Component.borderColor");
        return c != null ? c : new Color(180, 180, 180);
    }

    private String t(String key) {
        return PanelText.t(locale, key);
    }

    /** One publish attempt. */
    final class Row {
        private final JPanel box;
        private final JLabel title;
        private final JLabel stageLabel;
        private final JTextArea detail;
        private final JProgressBar progress;
        private final JPanel actionsRow;
        private final JButton cancelBtn, retryIpnsBtn, copyCidBtn, addSubBtn, retryBtn, dismissBtn;
        private final Object tag;
        private boolean cancelling;

        private Row(String titleText, Object tag) {
            this.tag = tag;
            title = new JLabel(titleText);
            Font f = title.getFont();
            if (f != null) title.setFont(f.deriveFont(Font.BOLD));

            stageLabel = new JLabel();

            detail = new JTextArea();
            detail.setLineWrap(true);
            detail.setWrapStyleWord(true);
            detail.setEditable(false);
            detail.setOpaque(false);
            detail.setFocusable(false);
            detail.setBorder(BorderFactory.createEmptyBorder());
            Font baseFont = UIManager.getFont("Label.font");
            if (baseFont != null) detail.setFont(baseFont);

            progress = new JProgressBar(0, 100);
            progress.setStringPainted(false);

            cancelBtn = button(t("btn.cancel"), () -> onCancel.accept(this));
            retryIpnsBtn = button(t("btn.retryIpns"), () -> onRetryIpns.accept(this));
            copyCidBtn = button(t("btn.copyCid"), () -> onCopyCid.accept(this));
            addSubBtn = button(t("btn.addSub"), () -> onAddSub.accept(this));
            retryBtn = button(t("btn.retry"), () -> onRetry.accept(this));
            dismissBtn = button(t("btn.dismissRow"), () -> remove(this));
            dismissBtn.setToolTipText(t("btn.dismiss"));

            JPanel rightTop = new JPanel();
            rightTop.setLayout(new BoxLayout(rightTop, BoxLayout.X_AXIS));
            rightTop.setOpaque(false);
            rightTop.add(stageLabel);
            rightTop.add(Box.createHorizontalStrut(8));
            rightTop.add(cancelBtn);

            JPanel topRow = new JPanel(new BorderLayout(8, 0));
            topRow.setOpaque(false);
            topRow.add(title, BorderLayout.CENTER);
            topRow.add(rightTop, BorderLayout.EAST);

            actionsRow = new JPanel();
            actionsRow.setLayout(new BoxLayout(actionsRow, BoxLayout.X_AXIS));
            actionsRow.setOpaque(false);

            box = new JPanel();
            box.setLayout(new BoxLayout(box, BoxLayout.Y_AXIS));
            box.setBorder(new CompoundBorder(new LineBorder(borderColor(), 1, true), new EmptyBorder(6, 8, 6, 8)));
            box.setAlignmentX(Component.LEFT_ALIGNMENT);

            topRow.setAlignmentX(Component.LEFT_ALIGNMENT);
            detail.setAlignmentX(Component.LEFT_ALIGNMENT);
            progress.setAlignmentX(Component.LEFT_ALIGNMENT);
            actionsRow.setAlignmentX(Component.LEFT_ALIGNMENT);

            box.add(topRow);
            box.add(Box.createVerticalStrut(4));
            box.add(detail);
            box.add(progress);
            box.add(actionsRow);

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
            if (value < 0) {
                progress.setIndeterminate(true);
            } else {
                progress.setIndeterminate(false);
                progress.setValue(Math.max(0, Math.min(100, (int) Math.round(value * 100.0))));
            }
            progress.setVisible(true);
            cancelBtn.setVisible(true);
            cancelBtn.setEnabled(!cancelling);
            actionsRow.removeAll();
            actionsRow.setVisible(false);
            refresh();
        }

        void markCancelling(String text) {
            cancelling = true;
            cancelBtn.setEnabled(false);
            setDetail(text);
            refresh();
        }

        /** Finished (done, partial, failed, or cancelled): recovery actions replace the progress bar. */
        void showOutcome(Stage stage, String detailText, boolean canRetryIpns, boolean hasCid, boolean canRetry) {
            stageLabel.setText(t("pub.stage." + stage.name().toLowerCase(Locale.ROOT)));
            setDetail(detailText);
            progress.setVisible(false);
            cancelBtn.setVisible(false);
            actionsRow.removeAll();
            boolean added = false;
            if (canRetryIpns) {
                actionsRow.add(retryIpnsBtn);
                added = true;
            }
            if (hasCid) {
                if (added) actionsRow.add(Box.createHorizontalStrut(6));
                actionsRow.add(copyCidBtn);
                actionsRow.add(Box.createHorizontalStrut(6));
                actionsRow.add(addSubBtn);
                added = true;
            }
            if (canRetry) {
                if (added) actionsRow.add(Box.createHorizontalStrut(6));
                actionsRow.add(retryBtn);
            }
            actionsRow.add(Box.createHorizontalGlue());
            actionsRow.add(dismissBtn);
            actionsRow.setVisible(true);
            applyBusy();
            refresh();
        }

        private void applyBusy() {
            retryIpnsBtn.setEnabled(!busy);
            addSubBtn.setEnabled(!busy);
            retryBtn.setEnabled(!busy);
        }

        private void setDetail(String text) {
            boolean has = text != null && !text.isBlank();
            detail.setText(has ? text : "");
            detail.setVisible(has);
        }
    }
}
