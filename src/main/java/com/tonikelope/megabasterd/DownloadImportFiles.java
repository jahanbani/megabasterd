package com.tonikelope.megabasterd;

import java.io.IOException;
import java.nio.channels.FileChannel;
import java.nio.channels.FileLock;
import java.nio.ByteBuffer;
import java.nio.charset.Charset;
import java.nio.charset.StandardCharsets;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.util.Collections;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;

final class DownloadImportFiles {
    private DownloadImportFiles() {
    }

    static Path userFile(String name) {
        return Paths.get(MainPanel.MEGABASTERD_HOME_DIR, ".megabasterd-data", name);
    }

    static List<String> history(Path file) throws IOException {
        return Files.notExists(file) ? Collections.emptyList() : Files.readAllLines(file, StandardCharsets.UTF_8);
    }

    static String readImport(Path file) throws IOException {
        byte[] data = Files.readAllBytes(file);
        Charset charset = StandardCharsets.UTF_8;
        int offset = 0;
        if (data.length >= 2 && ((data[0] == (byte) 0xFF && data[1] == (byte) 0xFE)
                || (data[0] == (byte) 0xFE && data[1] == (byte) 0xFF))) {
            charset = StandardCharsets.UTF_16;
        } else if (data.length >= 3 && data[0] == (byte) 0xEF && data[1] == (byte) 0xBB
                && data[2] == (byte) 0xBF) {
            offset = 3;
        }
        return charset.newDecoder().decode(ByteBuffer.wrap(data, offset, data.length - offset)).toString();
    }

    static synchronized void saveLinks(Path file, Set<String> links) throws IOException {
        if (links.isEmpty()) {
            return;
        }
        Files.createDirectories(file.getParent());
        Path lockFile = file.resolveSibling(file.getFileName() + ".lock");
        try (FileChannel channel = FileChannel.open(lockFile, StandardOpenOption.CREATE, StandardOpenOption.WRITE);
                FileLock lock = channel.lock()) {
            Set<String> saved = new LinkedHashSet<>(history(file));
            if (saved.addAll(links)) {
                replace(file, (String.join("\n", saved) + "\n").getBytes(StandardCharsets.UTF_8));
            }
        }
    }

    static void replace(Path file, byte[] data) throws IOException {
        Files.createDirectories(file.getParent());
        Path temp = Files.createTempFile(file.getParent(), ".megabasterd-", ".tmp");
        try {
            Files.write(temp, data);
            try {
                Files.move(temp, file, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
            } catch (AtomicMoveNotSupportedException ex) {
                Files.move(temp, file, StandardCopyOption.REPLACE_EXISTING);
            }
        } finally {
            Files.deleteIfExists(temp);
        }
    }
}
