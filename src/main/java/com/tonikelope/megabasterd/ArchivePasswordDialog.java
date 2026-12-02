package com.tonikelope.megabasterd;

import static com.tonikelope.megabasterd.I18n.tr;
import java.awt.BorderLayout;
import java.awt.FlowLayout;
import java.awt.GridLayout;
import java.awt.Toolkit;
import java.awt.datatransfer.StringSelection;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.GeneralSecurityException;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.concurrent.CancellationException;
import java.util.concurrent.ExecutionException;
import javax.crypto.AEADBadTagException;
import javax.swing.BorderFactory;
import javax.swing.DefaultListModel;
import javax.swing.JButton;
import javax.swing.JDialog;
import javax.swing.JFileChooser;
import javax.swing.JLabel;
import javax.swing.JList;
import javax.swing.JOptionPane;
import javax.swing.JPanel;
import javax.swing.JPasswordField;
import javax.swing.JScrollPane;
import javax.swing.JTextField;
import javax.swing.ListSelectionModel;
import javax.swing.SwingWorker;
import javax.swing.WindowConstants;
import javax.swing.filechooser.FileNameExtensionFilter;

final class ArchivePasswordDialog extends JDialog {
    private final ArchivePasswords vault;
    private final DefaultListModel<String> labels = new DefaultListModel<>();
    private final JList<String> list = new JList<>(labels);
    private final JButton test = new JButton(tr("archive.try_zip"));
    private final JLabel result = new JLabel(" ");
    private SwingWorker<ArchivePasswords.Match, Void> check;

    static void open(LinkGrabberDialog owner) {
        Path file = DownloadImportFiles.userFile("zip-passwords.dat");
        boolean create = Files.notExists(file);
        JPasswordField password = new JPasswordField(24);
        JPasswordField repeat = new JPasswordField(24);
        Object[] fields = create
                ? new Object[]{tr("archive.create"), password, tr("archive.repeat"), repeat}
                : new Object[]{tr("archive.unlock"), password};
        if (JOptionPane.showConfirmDialog(owner, fields, tr("archive.title"), JOptionPane.OK_CANCEL_OPTION)
                != JOptionPane.OK_OPTION) {
            return;
        }
        char[] secret = password.getPassword();
        char[] confirmation = repeat.getPassword();
        password.setText("");
        repeat.setText("");
        try {
            if (secret.length == 0 || (create && !Arrays.equals(secret, confirmation))) {
                JOptionPane.showMessageDialog(owner, tr("archive.password_mismatch"), tr("archive.title"),
                        JOptionPane.WARNING_MESSAGE);
                return;
            }
            ArchivePasswords vault = ArchivePasswords.open(file, secret);
            Arrays.fill(secret, '\0');
            Arrays.fill(confirmation, '\0');
            ArchivePasswordDialog dialog = new ArchivePasswordDialog(owner, vault);
            dialog.setVisible(true);
        } catch (AEADBadTagException ex) {
            JOptionPane.showMessageDialog(owner, tr("archive.unlock_error"), tr("archive.title"), JOptionPane.ERROR_MESSAGE);
        } catch (IOException | GeneralSecurityException ex) {
            JOptionPane.showMessageDialog(owner, tr("archive.read_error", file), tr("archive.title"),
                    JOptionPane.ERROR_MESSAGE);
        } finally {
            Arrays.fill(secret, '\0');
            Arrays.fill(confirmation, '\0');
        }
    }

    private ArchivePasswordDialog(LinkGrabberDialog owner, ArchivePasswords vault) {
        super(owner, tr("archive.title"), true);
        this.vault = vault;
        setDefaultCloseOperation(WindowConstants.DISPOSE_ON_CLOSE);
        JPanel panel = new JPanel(new BorderLayout(0, 8));
        panel.setBorder(BorderFactory.createEmptyBorder(12, 12, 12, 12));
        setContentPane(panel);
        panel.add(new JLabel(tr("archive.note")), BorderLayout.NORTH);

        for (String label : vault.entries.keySet()) {
            labels.addElement(label);
        }
        list.setSelectionMode(ListSelectionModel.SINGLE_SELECTION);
        list.setPrototypeCellValue("                                                        ");
        list.setVisibleRowCount(8);
        panel.add(new JScrollPane(list), BorderLayout.CENTER);

        JButton add = new JButton(tr("archive.add"));
        add.addActionListener(event -> addPassword());

        JButton remove = new JButton(tr("archive.remove"));
        remove.setEnabled(false);
        remove.addActionListener(event -> removePassword(list.getSelectedValue()));

        JButton copy = new JButton(tr("archive.copy"));
        copy.setEnabled(false);
        copy.addActionListener(event -> {
            String current = vault.entries.get(list.getSelectedValue());
            try {
                Toolkit.getDefaultToolkit().getSystemClipboard().setContents(new StringSelection(current), null);
                result.setText(tr("archive.copied"));
            } catch (IllegalStateException ex) {
                result.setText(tr("import.clipboard_error"));
            }
        });
        list.addListSelectionListener(event -> {
            boolean selected = list.getSelectedValue() != null;
            remove.setEnabled(selected);
            copy.setEnabled(selected);
        });

        test.setEnabled(!labels.isEmpty());
        test.addActionListener(event -> tryZip());
        JButton close = new JButton(tr("archive.close"));
        close.addActionListener(event -> dispose());

        JPanel actions = new JPanel(new FlowLayout(FlowLayout.TRAILING));
        actions.add(add);
        actions.add(remove);
        actions.add(copy);
        actions.add(test);
        actions.add(close);
        JPanel footer = new JPanel(new BorderLayout());
        footer.add(result, BorderLayout.NORTH);
        footer.add(actions, BorderLayout.SOUTH);
        panel.add(footer, BorderLayout.SOUTH);
        pack();
        setLocationRelativeTo(owner);
    }

    private void addPassword() {
        JTextField labelField = new JTextField(22);
        JPasswordField passwordField = new JPasswordField(22);
        JPanel fields = new JPanel(new GridLayout(0, 1, 0, 4));
        JLabel label = new JLabel(tr("archive.label"));
        label.setLabelFor(labelField);
        JLabel password = new JLabel(tr("archive.password"));
        password.setLabelFor(passwordField);
        fields.add(label);
        fields.add(labelField);
        fields.add(password);
        fields.add(passwordField);
        if (JOptionPane.showConfirmDialog(this, fields, tr("archive.add"), JOptionPane.OK_CANCEL_OPTION)
                != JOptionPane.OK_OPTION) {
            return;
        }
        String name = labelField.getText().trim();
        char[] secret = passwordField.getPassword();
        passwordField.setText("");
        try {
            if (name.isEmpty() || secret.length == 0) {
                result.setText(tr("archive.entry_required"));
                return;
            }
            if (vault.entries.containsKey(name) && JOptionPane.showConfirmDialog(this,
                    tr("archive.replace", name), getTitle(), JOptionPane.YES_NO_OPTION) != JOptionPane.YES_OPTION) {
                return;
            }
            String original = vault.entries.put(name, new String(secret));
            if (save()) {
                if (original == null) {
                    labels.addElement(name);
                }
                list.setSelectedValue(name, true);
            } else if (original != null) {
                vault.entries.put(name, original);
            } else {
                vault.entries.remove(name);
            }
        } finally {
            Arrays.fill(secret, '\0');
        }
    }

    private void removePassword(String name) {
        if (JOptionPane.showConfirmDialog(this, tr("archive.confirm_remove", name), getTitle(), JOptionPane.YES_NO_OPTION)
                != JOptionPane.YES_OPTION) {
            return;
        }
        Map<String, String> before = new LinkedHashMap<>(vault.entries);
        vault.entries.remove(name);
        if (save()) {
            labels.removeElement(name);
        } else {
            vault.entries.clear();
            vault.entries.putAll(before);
        }
    }

    private boolean save() {
        try {
            vault.save();
            result.setText(tr("archive.saved"));
            test.setEnabled(check == null && !vault.entries.isEmpty());
            return true;
        } catch (IOException | GeneralSecurityException ex) {
            JOptionPane.showMessageDialog(this, tr("archive.write_error"), getTitle(), JOptionPane.ERROR_MESSAGE);
            return false;
        }
    }

    private void tryZip() {
        JFileChooser chooser = new JFileChooser();
        chooser.setFileFilter(new FileNameExtensionFilter(tr("archive.zip_files"), "zip"));
        chooser.setAcceptAllFileFilterUsed(false);
        if (chooser.showOpenDialog(this) != JFileChooser.APPROVE_OPTION) {
            return;
        }
        Path file = chooser.getSelectedFile().toPath();
        Map<String, String> candidates = new LinkedHashMap<>(vault.entries);
        test.setEnabled(false);
        result.setText(tr("archive.checking", file.getFileName()));
        check = new SwingWorker<ArchivePasswords.Match, Void>() {
            @Override
            protected ArchivePasswords.Match doInBackground() throws IOException {
                try {
                    return ArchivePasswords.tryZip(file, candidates);
                } finally {
                    candidates.clear();
                }
            }

            @Override
            protected void done() {
                check = null;
                test.setEnabled(!labels.isEmpty());
                if (!isDisplayable()) {
                    return;
                }
                try {
                    ArchivePasswords.Match match = get();
                    if (!match.encrypted) {
                        result.setText(tr("archive.unencrypted"));
                    } else if (match.label == null) {
                        result.setText(tr("archive.no_match"));
                    } else {
                        list.setSelectedValue(match.label, true);
                        result.setText(tr("archive.match", match.label));
                    }
                } catch (InterruptedException ex) {
                    Thread.currentThread().interrupt();
                } catch (ExecutionException | CancellationException ex) {
                    result.setText(tr("archive.zip_error"));
                }
            }
        };
        check.execute();
    }

    @Override
    public void dispose() {
        if (check != null) {
            check.cancel(true);
        }
        vault.close();
        super.dispose();
    }
}
