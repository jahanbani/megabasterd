package com.tonikelope.megabasterd;

import static com.tonikelope.megabasterd.I18n.tr;
import java.awt.BorderLayout;
import java.awt.Desktop;
import java.awt.Dimension;
import java.awt.FlowLayout;
import java.awt.GridLayout;
import java.awt.Toolkit;
import java.awt.datatransfer.StringSelection;
import java.io.IOException;
import java.net.URI;
import java.nio.file.Path;
import javax.swing.BorderFactory;
import javax.swing.JButton;
import javax.swing.JDialog;
import javax.swing.JLabel;
import javax.swing.JOptionPane;
import javax.swing.JPanel;
import javax.swing.JScrollPane;
import javax.swing.JTable;
import javax.swing.JTextArea;
import javax.swing.JTextField;
import javax.swing.ListSelectionModel;
import javax.swing.WindowConstants;
import javax.swing.table.AbstractTableModel;

final class DownloadImportPreview extends JDialog {
    private boolean confirmed;

    DownloadImportPreview(LinkGrabberDialog owner, DownloadImport batch, String destination, Path history) {
        super(owner, tr("import.preview"), true);
        setDefaultCloseOperation(WindowConstants.DISPOSE_ON_CLOSE);
        JPanel panel = new JPanel(new BorderLayout(0, 8));
        panel.setBorder(BorderFactory.createEmptyBorder(12, 12, 12, 12));
        setContentPane(panel);

        JTextField path = new JTextField(destination);
        path.setEditable(false);
        path.setCaretPosition(0);
        JLabel destinationLabel = new JLabel(tr("import.destination"));
        destinationLabel.setLabelFor(path);

        JPanel header = new JPanel(new BorderLayout(8, 6));
        header.add(destinationLabel, BorderLayout.LINE_START);
        header.add(path, BorderLayout.CENTER);
        header.add(new JLabel(tr("import.preview_summary", batch.readyCount(), batch.rows.size() - batch.readyCount())),
                BorderLayout.SOUTH);
        panel.add(header, BorderLayout.NORTH);

        JTable table = new JTable(new AbstractTableModel() {
            private final String[] columns = {
                tr("import.column.line"), tr("import.column.status"), tr("import.column.entry")
            };

            @Override
            public int getRowCount() {
                return batch.rows.size();
            }

            @Override
            public int getColumnCount() {
                return columns.length;
            }

            @Override
            public String getColumnName(int column) {
                return columns[column];
            }

            @Override
            public Object getValueAt(int row, int column) {
                DownloadImport.Row entry = batch.rows.get(row);
                if (column == 0) {
                    return entry.line;
                }
                return column == 1 ? tr(entry.status) : entry.link;
            }
        });
        table.setSelectionMode(ListSelectionModel.SINGLE_SELECTION);
        table.setPreferredScrollableViewportSize(new Dimension(780, 240));
        table.getColumnModel().getColumn(0).setPreferredWidth(48);
        table.getColumnModel().getColumn(0).setMaxWidth(90);
        table.getColumnModel().getColumn(1).setPreferredWidth(255);
        table.getColumnModel().getColumn(2).setPreferredWidth(470);

        JTextArea detail = new JTextArea(2, 50);
        detail.setEditable(false);
        detail.setLineWrap(true);
        detail.setWrapStyleWord(false);
        detail.getAccessibleContext().setAccessibleName(tr("import.column.entry"));
        JButton browser = new JButton(tr("import.open_share"));
        browser.setVisible(batch.external.stream().anyMatch(DownloadImportPreview::isBrowserShare));
        browser.setEnabled(false);
        browser.addActionListener(event -> {
            int row = table.getSelectedRow();
            if (row >= 0) {
                openShare(batch.rows.get(row).link);
            }
        });
        table.getSelectionModel().addListSelectionListener(event -> {
            int row = table.getSelectedRow();
            detail.setText(row < 0 ? "" : batch.rows.get(row).detail);
            detail.setCaretPosition(0);
            if (row >= 0) {
                String link = batch.rows.get(row).link;
                browser.setEnabled(batch.external.contains(link) && isBrowserShare(link));
            } else {
                browser.setEnabled(false);
            }
        });
        if (!batch.rows.isEmpty()) {
            table.setRowSelectionInterval(0, 0);
        }
        JPanel results = new JPanel(new BorderLayout(0, 6));
        results.add(new JScrollPane(table), BorderLayout.CENTER);
        results.add(new JScrollPane(detail), BorderLayout.SOUTH);
        panel.add(results, BorderLayout.CENTER);

        JButton save = new JButton(tr("import.save_history"));
        save.setEnabled(!batch.found.isEmpty());
        save.addActionListener(event -> {
            if (saveHistory(history, batch)) {
                save.setEnabled(false);
            }
        });
        JButton copy = new JButton(tr("import.copy_external"));
        copy.setEnabled(!batch.external.isEmpty());
        copy.addActionListener(event -> {
            try {
                Toolkit.getDefaultToolkit().getSystemClipboard()
                        .setContents(new StringSelection(String.join("\n", batch.external)), null);
                if (saveHistory(history, batch)) {
                    save.setEnabled(false);
                }
            } catch (IllegalStateException ex) {
                JOptionPane.showMessageDialog(this, tr("import.clipboard_error"), getTitle(), JOptionPane.WARNING_MESSAGE);
            }
        });
        JButton back = new JButton(tr("import.back"));
        back.addActionListener(event -> dispose());
        JButton queue = new JButton(tr("import.queue"));
        queue.setEnabled(batch.readyCount() > 0);
        queue.addActionListener(event -> {
            if (saveHistory(history, batch) || JOptionPane.showConfirmDialog(this,
                    tr("import.queue_without_history"), getTitle(), JOptionPane.YES_NO_OPTION) == JOptionPane.YES_OPTION) {
                confirmed = true;
                dispose();
            }
        });

        JPanel buttons = new JPanel(new FlowLayout(FlowLayout.TRAILING));
        buttons.add(browser);
        buttons.add(copy);
        buttons.add(save);
        buttons.add(back);
        buttons.add(queue);
        JPanel notes = new JPanel(new GridLayout(0, 1, 0, 2));
        notes.add(new JLabel(tr("import.preview_note")));
        notes.add(new JLabel(tr("import.history_note")));
        JPanel footer = new JPanel(new BorderLayout());
        footer.add(notes, BorderLayout.NORTH);
        footer.add(buttons, BorderLayout.SOUTH);
        panel.add(footer, BorderLayout.SOUTH);
        getRootPane().setDefaultButton(queue.isEnabled() ? queue : back);
        pack();
        setLocationRelativeTo(owner);
    }

    boolean isConfirmed() {
        return confirmed;
    }

    private static boolean isBrowserShare(String link) {
        return GoFileClient.isShare(link) || TransferItClient.shareUrl(link) != null;
    }

    private void openShare(String link) {
        if (!isBrowserShare(link)) {
            return;
        }
        try {
            if (!Desktop.isDesktopSupported() || !Desktop.getDesktop().isSupported(Desktop.Action.BROWSE)) {
                throw new IOException("Desktop browsing unavailable");
            }
            Desktop.getDesktop().browse(URI.create(link));
        } catch (IOException | SecurityException ex) {
            JOptionPane.showMessageDialog(this, tr("import.browser_error"), getTitle(), JOptionPane.WARNING_MESSAGE);
        }
    }

    private boolean saveHistory(Path history, DownloadImport batch) {
        try {
            DownloadImportFiles.saveLinks(history, batch.found);
            return true;
        } catch (IOException ex) {
            JOptionPane.showMessageDialog(this, tr("import.history_error", history), getTitle(), JOptionPane.ERROR_MESSAGE);
            return false;
        }
    }
}
