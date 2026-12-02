package com.tonikelope.megabasterd;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.io.IOException;
import java.io.InputStream;
import java.io.InterruptedIOException;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.channels.FileLock;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.security.GeneralSecurityException;
import java.security.SecureRandom;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import javax.crypto.Cipher;
import javax.crypto.SecretKeyFactory;
import javax.crypto.spec.GCMParameterSpec;
import javax.crypto.spec.PBEKeySpec;
import javax.crypto.spec.SecretKeySpec;
import net.lingala.zip4j.ZipFile;
import net.lingala.zip4j.exception.ZipException;
import net.lingala.zip4j.model.FileHeader;

final class ArchivePasswords {
    private static final byte FORMAT = 1;
    private static final int SALT_BYTES = 16;
    private static final int NONCE_BYTES = 12;
    private static final int TAG_BITS = 128;
    private static final SecureRandom RANDOM = new SecureRandom();
    private static final ObjectMapper JSON = new ObjectMapper();

    final Map<String, String> entries;
    private final Path file;
    private final byte[] salt;
    private final byte[] key;
    private byte[] saved;

    private ArchivePasswords(Path file, byte[] salt, byte[] key, byte[] saved, Map<String, String> entries) {
        this.file = file;
        this.salt = salt;
        this.key = key;
        this.saved = saved;
        this.entries = entries;
    }

    static ArchivePasswords open(Path file, char[] password) throws IOException, GeneralSecurityException {
        byte[] saved = Files.notExists(file) ? null : Files.readAllBytes(file);
        byte[] salt = new byte[SALT_BYTES];
        if (saved == null) {
            RANDOM.nextBytes(salt);
        } else {
            if (saved.length < 1 + SALT_BYTES + NONCE_BYTES + TAG_BITS / 8 || saved[0] != FORMAT) {
                throw new IOException("Invalid ZIP password vault format");
            }
            System.arraycopy(saved, 1, salt, 0, SALT_BYTES);
        }
        PBEKeySpec spec = new PBEKeySpec(password, salt, 600000, 128);
        byte[] key;
        try {
            key = SecretKeyFactory.getInstance("PBKDF2WithHmacSHA256").generateSecret(spec).getEncoded();
        } finally {
            spec.clearPassword();
        }
        try {
            Map<String, String> entries = new LinkedHashMap<>();
            if (saved != null) {
                int nonceOffset = 1 + SALT_BYTES;
                byte[] nonce = Arrays.copyOfRange(saved, nonceOffset, nonceOffset + NONCE_BYTES);
                int dataOffset = nonceOffset + NONCE_BYTES;
                byte[] plain = cipher(Cipher.DECRYPT_MODE, key, nonce).doFinal(saved, dataOffset, saved.length - dataOffset);
                try {
                    entries = JSON.readValue(plain, new TypeReference<LinkedHashMap<String, String>>() { });
                } finally {
                    Arrays.fill(plain, (byte) 0);
                }
            }
            return new ArchivePasswords(file, salt, key, saved, entries);
        } catch (IOException | GeneralSecurityException e) {
            Arrays.fill(key, (byte) 0);
            throw e;
        }
    }

    void save() throws IOException, GeneralSecurityException {
        byte[] nonce = new byte[NONCE_BYTES];
        RANDOM.nextBytes(nonce);
        byte[] plain = JSON.writeValueAsBytes(entries);
        byte[] ciphertext;
        try {
            ciphertext = cipher(Cipher.ENCRYPT_MODE, key, nonce).doFinal(plain);
        } finally {
            Arrays.fill(plain, (byte) 0);
        }
        byte[] data = ByteBuffer.allocate(1 + salt.length + nonce.length + ciphertext.length)
                .put(FORMAT).put(salt).put(nonce).put(ciphertext).array();
        Files.createDirectories(file.getParent());
        Path lockFile = file.resolveSibling(file.getFileName() + ".lock");
        try (FileChannel channel = FileChannel.open(lockFile, StandardOpenOption.CREATE, StandardOpenOption.WRITE);
                FileLock lock = channel.lock()) {
            byte[] current = Files.notExists(file) ? null : Files.readAllBytes(file);
            if (!Arrays.equals(current, saved)) {
                throw new IOException("ZIP password vault changed while open");
            }
            DownloadImportFiles.replace(file, data);
            saved = data;
        }
    }

    void close() {
        Arrays.fill(key, (byte) 0);
        entries.clear();
    }

    private static Cipher cipher(int mode, byte[] key, byte[] nonce) throws GeneralSecurityException {
        Cipher cipher = Cipher.getInstance("AES/GCM/NoPadding");
        cipher.init(mode, new SecretKeySpec(key, "AES"), new GCMParameterSpec(TAG_BITS, nonce));
        cipher.updateAAD(new byte[]{FORMAT});
        return cipher;
    }

    static final class Match {
        final boolean encrypted;
        final String label;

        Match(boolean encrypted, String label) {
            this.encrypted = encrypted;
            this.label = label;
        }
    }

    static Match tryZip(Path file, Map<String, String> candidates) throws IOException {
        try (ZipFile zip = new ZipFile(file.toFile())) {
            List<FileHeader> files = new ArrayList<>();
            for (FileHeader entry : zip.getFileHeaders()) {
                if (entry.isEncrypted() && !entry.isDirectory()) {
                    files.add(entry);
                }
            }
            if (files.isEmpty()) {
                return new Match(false, null);
            }
            files.sort(Comparator.comparingLong(FileHeader::getUncompressedSize));
            byte[] buffer = new byte[32768];
            for (Map.Entry<String, String> candidate : candidates.entrySet()) {
                char[] password = candidate.getValue().toCharArray();
                zip.setPassword(password);
                try {
                    for (FileHeader entry : files) {
                        try (InputStream input = zip.getInputStream(entry)) {
                            while (input.read(buffer) != -1) {
                                if (Thread.currentThread().isInterrupted()) {
                                    throw new InterruptedIOException();
                                }
                            }
                        }
                    }
                    return new Match(true, candidate.getKey());
                } catch (ZipException e) {
                    if (e.getType() != ZipException.Type.WRONG_PASSWORD
                            && e.getType() != ZipException.Type.CHECKSUM_MISMATCH) {
                        throw e;
                    }
                } finally {
                    Arrays.fill(password, '\0');
                    Arrays.fill(buffer, (byte) 0);
                }
            }
            return new Match(true, null);
        }
    }
}
