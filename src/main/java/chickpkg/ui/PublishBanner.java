package chickpkg.ui;

import javax.swing.*;
import javax.swing.border.CompoundBorder;
import javax.swing.border.EmptyBorder;
import javax.swing.border.LineBorder;
import java.awt.*;
import java.util.List;
import java.util.Locale;

/**
 * Pure Swing view component rendered above the subscriptions/published tree to display
 * live package publish progress, cancellation, and outcome-specific recovery actions.
 */
final class PublishBanner {
    private final JPanel container;
    private final JTextArea label;
    private final JProgressBar progress;
    private final JPanel actionsRow;
    private final JButton cancelBtn;
    private final JButton retryIpnsBtn;
    private final JButton copyCidBtn;
    private final JButton addSubBtn;
    private final JButton retryBtn;
    private final JButton dismissBtn;

    PublishBanner(
            Locale locale,
            Runnable onCancel,
            Runnable onRetryIpns,
            Runnable onCopyCid,
            Runnable onAddSub,
            Runnable onRetry
    ) {
        label = new JTextArea();
        label.setLineWrap(true);
        label.setWrapStyleWord(true);
        label.setEditable(false);
        label.setOpaque(false);
        label.setFocusable(false);
        label.setBorder(BorderFactory.createEmptyBorder());
        Font labelFont = UIManager.getFont("Label.font");
        if (labelFont != null) label.setFont(labelFont);
        progress = new JProgressBar(0, 100);
        progress.setStringPainted(false);

        cancelBtn = button(PanelText.t(locale, "btn.cancel"), onCancel);
        retryIpnsBtn = button(PanelText.t(locale, "btn.retryIpns"), onRetryIpns);
        copyCidBtn = button(PanelText.t(locale, "btn.copy"), onCopyCid);
        addSubBtn = button(PanelText.t(locale, "btn.addSub"), onAddSub);
        retryBtn = button(PanelText.t(locale, "btn.retry"), onRetry);
        dismissBtn = button(PanelText.t(locale, "btn.dismiss"), this::hide);

        JPanel topRow = new JPanel(new BorderLayout(8, 0));
        topRow.setOpaque(false);
        topRow.add(label, BorderLayout.CENTER);
        topRow.add(cancelBtn, BorderLayout.EAST);

        actionsRow = new JPanel();
        actionsRow.setLayout(new BoxLayout(actionsRow, BoxLayout.X_AXIS));
        actionsRow.setOpaque(false);

        container = new JPanel();
        container.setLayout(new BoxLayout(container, BoxLayout.Y_AXIS));
        Color borderColor = UIManager.getColor("Component.borderColor");
        if (borderColor == null) borderColor = new Color(180, 180, 180);
        container.setBorder(new CompoundBorder(new LineBorder(borderColor, 1, true), new EmptyBorder(8, 8, 8, 8)));

        topRow.setAlignmentX(Component.LEFT_ALIGNMENT);
        progress.setAlignmentX(Component.LEFT_ALIGNMENT);
        actionsRow.setAlignmentX(Component.LEFT_ALIGNMENT);

        container.add(topRow);
        container.add(Box.createVerticalStrut(6));
        container.add(progress);
        container.add(Box.createVerticalStrut(6));
        container.add(actionsRow);
        hide();
    }

    JComponent node() {
        return container;
    }

    /** Buttons that trigger background worker actions and should be disabled while busy. */
    List<JComponent> busyManagedButtons() {
        return List.of(retryIpnsBtn, addSubBtn, retryBtn);
    }

    void showProgress(String text, double value) {
        setLabelText(text);
        if (value < 0) {
            progress.setIndeterminate(true);
        } else {
            progress.setIndeterminate(false);
            progress.setValue(Math.max(0, Math.min(100, (int) Math.round(value * 100.0))));
        }
        progress.setVisible(true);
        cancelBtn.setVisible(true);
        cancelBtn.setEnabled(true);
        actionsRow.removeAll();
        actionsRow.setVisible(false);
        container.setVisible(true);
        refresh();
    }

    void markCancelling(String text) {
        cancelBtn.setEnabled(false);
        setLabelText(text);
        refresh();
    }

    void showOutcome(String text, boolean canRetryIpns, boolean hasCid, boolean canRetry) {
        setLabelText(text);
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
        container.setVisible(true);
        refresh();
    }

    void hide() {
        container.setVisible(false);
        refresh();
    }

    private void setLabelText(String text) {
        label.setText(text == null ? "" : text);
    }

    private void refresh() {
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
}
