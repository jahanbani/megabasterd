package com.tonikelope.megabasterd;

import java.awt.GraphicsEnvironment;
import java.io.ByteArrayInputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Base64;
import java.util.Collections;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.stream.Collectors;
import java.util.stream.Stream;
import javax.crypto.AEADBadTagException;
import javax.swing.SwingUtilities;
import net.lingala.zip4j.ZipFile;
import net.lingala.zip4j.model.ZipParameters;
import net.lingala.zip4j.model.enums.EncryptionMethod;

/**
 * After mvn package, run from the repository root (Windows classpath syntax):
 * javac -cp target/MegaBasterd-8.61-jar-with-dependencies.jar -d target/test-classes scripts/DownloadImportSmoke.java
 * java -cp "target/test-classes;target/MegaBasterd-8.61-jar-with-dependencies.jar" com.tonikelope.megabasterd.DownloadImportSmoke
 */
class DownloadImportSmoke {
    private static final String MODERN = "https://mega.nz/file/AbCd1234#file_key";
    private static final String LEGACY = "https://mega.nz/#!AbCd1234!file_key";
    private static final String FOLDER_FILE = "https://mega.nz/#F*XyZ12345!EfGh5678!folder_key";
    private static final String GOFILE = "https://gofile.io/d/abc123";

    public static void main(String[] args) throws Exception {
        Path temp = Files.createTempDirectory("megabasterd-import-smoke-");
        try {
            checkImport(temp);
            checkPasswords(temp);
        } finally {
            try (Stream<Path> paths = Files.walk(temp)) {
                for (Path path : paths.sorted(Comparator.reverseOrder()).collect(Collectors.toList())) {
                    Files.deleteIfExists(path);
                }
            }
        }
        System.out.println("Download import, history, and ZIP password smoke checks passed.");
    }

    private static void checkImport(Path temp) throws Exception {
        Base64.Encoder encoder = Base64.getUrlEncoder().withoutPadding();
        String once = encoder.encodeToString(MODERN.getBytes(StandardCharsets.UTF_8));
        String twice = encoder.encodeToString(once.getBytes(StandardCharsets.UTF_8));
        String text = "\n" + twice + "\r\n" + MODERN + "?source=copy\r\n" + GOFILE.substring("https://".length())
                + " https://example.org/file.zip\r\nhttps://mega.nz/file/invalid\r\nnotes"
                + "\r\nhttps://mega.nz/#P!example\r\nhttps://mega.nz/folder/EfGh5678#folder_key/file/XyZ12345"
                + "\r\nmega://enc2?example";
        Path input = temp.resolve("input.txt");
        Files.write(input, text.getBytes(StandardCharsets.UTF_16));
        require(text.equals(DownloadImportFiles.readImport(input)), "UTF-16 BOM");
        Files.write(input, ("\uFEFF" + text).getBytes(StandardCharsets.UTF_8));
        require(text.equals(DownloadImportFiles.readImport(input)), "UTF-8 BOM");

        DownloadImport batch = DownloadImport.parse(text);
        require(new ArrayList<>(batch.ready).equals(Arrays.asList(LEGACY, FOLDER_FILE, "mega://enc2?example")),
                "ready URLs");
        require(batch.rows.get(0).line == 2 && batch.rows.get(0).ready(), "line number and acceptance");
        require(batch.rows.get(1).status.equals("import.status.duplicate"), "normalized duplicate");
        require(batch.rows.get(2).status.equals("import.status.gofile"), "GoFile handoff");
        require(batch.rows.get(3).status.equals("import.status.external"), "generic web handoff");
        require(batch.rows.get(4).status.equals("import.status.invalid_mega"), "incomplete MEGA URL");
        require(batch.rows.get(5).status.equals("import.status.no_link"), "plain text");
        require(batch.rows.get(6).status.equals("import.status.protected"), "password-protected share");

        Path history = temp.resolve("links.txt");
        if (!GraphicsEnvironment.isHeadless()) {
            SwingUtilities.invokeAndWait(() -> {
                DownloadImportPreview preview = new DownloadImportPreview(null, batch, temp.toString(), history);
                require(!preview.isConfirmed() && Files.notExists(history), "review before any queue action");
                preview.getRootPane().getDefaultButton().doClick();
                require(preview.isConfirmed(), "explicit queue confirmation");
            });
        }
        DownloadImportFiles.saveLinks(history, batch.found);
        DownloadImportFiles.saveLinks(history, batch.found);
        List<String> saved = DownloadImportFiles.history(history);
        require(saved.equals(new ArrayList<>(batch.found)) && saved.contains(GOFILE)
                && saved.contains("https://mega.nz/#P!example"), "ordered deduplicated history");
    }

    private static void checkPasswords(Path temp) throws Exception {
        Path file = temp.resolve("passwords.dat");
        char[] vaultPassword = "test vault secret".toCharArray();
        Map<String, String> candidates = new LinkedHashMap<>();
        candidates.put("Another archive", "wrong candidate");
        candidates.put("Test archive", "saved ZIP password");
        ArchivePasswords vault = ArchivePasswords.open(file, vaultPassword);
        vault.entries.putAll(candidates);
        vault.save();
        vault.close();
        require(!new String(Files.readAllBytes(file), StandardCharsets.UTF_8).contains("saved ZIP password"),
                "vault file does not store password in plaintext");
        try {
            ArchivePasswords.open(file, "wrong vault password".toCharArray()).close();
            throw new AssertionError("wrong vault password should fail");
        } catch (AEADBadTagException expected) {
            // GCM authentication must fail with the wrong password.
        }
        vault = ArchivePasswords.open(file, vaultPassword);
        require(vault.entries.equals(candidates), "saved passwords restored");

        for (EncryptionMethod method : Arrays.asList(EncryptionMethod.AES, EncryptionMethod.ZIP_STANDARD)) {
            Path zip = temp.resolve(method.name() + ".zip");
            char[] archivePassword = candidates.get("Test archive").toCharArray();
            try (ZipFile fixture = new ZipFile(zip.toFile(), archivePassword)) {
                ZipParameters params = new ZipParameters();
                params.setEncryptFiles(true);
                params.setEncryptionMethod(method);
                params.setFileNameInZip("fixture.txt");
                fixture.addStream(new ByteArrayInputStream("fixture data".getBytes(StandardCharsets.UTF_8)), params);
            }
            ArchivePasswords.Match match = ArchivePasswords.tryZip(zip, vault.entries);
            require(match.encrypted && "Test archive".equals(match.label), "saved password matches " + method);
            require(ArchivePasswords.tryZip(zip, Collections.singletonMap("Wrong", "wrong candidate")).label == null,
                    "nonmatch for " + method);
        }
        vault.close();
    }

    private static void require(boolean result, String label) {
        if (!result) {
            throw new AssertionError(label);
        }
    }
}
