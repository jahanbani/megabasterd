package com.tonikelope.megabasterd;

import java.io.BufferedOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.InterruptedIOException;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.nio.file.FileAlreadyExistsException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.function.LongConsumer;

final class HttpFileTransfer {
    interface Gate {
        boolean continueTransfer();
    }

    interface FileAction {
        void run(Path path) throws IOException;
    }

    private HttpFileTransfer() {
    }

    static void download(GoFileClient client, HttpDownloadFile entry, Path destination, int slots,
            StreamThrottlerSupervisor throttle, Gate gate, LongConsumer progress) throws IOException {
        save(entry, destination, gate, temporary -> {
            if (GoFileRanges.transfer(client, entry, temporary, slots, throttle, gate, progress)) {
                verifyFile(temporary, entry, gate);
            } else {
                HttpURLConnection connection = client.openDownload(entry.url);
                try {
                    GoFileClient.requireFileResponse(connection);
                    transfer(connection, entry.size, temporary, entry.integrityKey, throttle, gate, progress);
                } finally {
                    connection.disconnect();
                }
            }
        });
    }

    static void download(TransferItClient client, HttpDownloadFile entry, Path destination,
            StreamThrottlerSupervisor throttle, Gate gate, LongConsumer progress, FileAction verify) throws IOException {
        save(entry, destination, gate, temporary -> {
            HttpURLConnection connection = client.openDownload(entry);
            try {
                transfer(connection, entry.size, temporary, "", throttle, gate, progress);
            } finally {
                connection.disconnect();
            }
            verify.run(temporary);
        });
    }

    private static void save(HttpDownloadFile entry, Path destination, Gate gate, FileAction write) throws IOException {
        checkGate(gate);
        Path root = Files.createDirectories(destination).toRealPath();
        Path target = root.resolve(entry.relativePath).normalize();
        if (target.equals(root) || !target.startsWith(root)) {
            throw new GoFileClient.Failure("gofile.destination_error");
        }
        Path folder = root;
        for (Path part : root.relativize(target.getParent())) {
            Path next = folder.resolve(part);
            try {
                Files.createDirectory(next);
            } catch (FileAlreadyExistsException ignored) {
            }
            if (!Files.isDirectory(next, LinkOption.NOFOLLOW_LINKS) || !next.toRealPath().startsWith(root)) {
                throw new GoFileClient.Failure("gofile.destination_error");
            }
            folder = next;
        }
        if (Files.exists(target, LinkOption.NOFOLLOW_LINKS)) {
            throw new GoFileClient.Failure("gofile.exists");
        }
        if (Files.getFileStore(folder).getUsableSpace() < entry.size) {
            throw new GoFileClient.Failure("gofile.disk_space");
        }
        Path temporary = Files.createTempFile(folder, ".megabasterd-http-", ".part");
        try {
            checkGate(gate);
            write.run(temporary);
            checkGate(gate);
            try {
                Files.move(temporary, target);
            } catch (FileAlreadyExistsException ex) {
                throw new GoFileClient.Failure("gofile.exists");
            }
        } finally {
            Files.deleteIfExists(temporary);
        }
    }

    private static void transfer(HttpURLConnection connection, long size, Path temporary, String checksum,
            StreamThrottlerSupervisor throttle, Gate gate, LongConsumer progress) throws IOException {
        checkGate(gate);
        long advertised = connection.getContentLengthLong();
        if (advertised >= 0 && advertised != size) {
            throw new GoFileClient.Failure("gofile.size_changed");
        }
        MessageDigest digest = checksum.isEmpty() ? null : md5();
        long written = 0;
        byte[] buffer = new byte[64 * 1024];
        try (InputStream source = connection.getInputStream();
                InputStream in = throttle == null ? source : new ThrottledInputStream(source, throttle);
                OutputStream out = new BufferedOutputStream(Files.newOutputStream(temporary))) {
            while (true) {
                checkGate(gate);
                int count = in.read(buffer);
                if (count < 0) {
                    break;
                }
                if (count > size - written) {
                    throw new GoFileClient.Failure("gofile.size_changed");
                }
                out.write(buffer, 0, count);
                if (digest != null) {
                    digest.update(buffer, 0, count);
                }
                written += count;
                progress.accept(written);
            }
        }
        if (written != size) {
            throw new GoFileClient.Failure("gofile.size_changed");
        }
        verifyDigest(checksum, digest);
    }

    private static void verifyFile(Path file, HttpDownloadFile entry, Gate gate) throws IOException {
        if (Files.size(file) != entry.size) {
            throw new GoFileClient.Failure("gofile.size_changed");
        }
        if (!entry.integrityKey.isEmpty()) {
            MessageDigest digest = md5();
            try (InputStream input = Files.newInputStream(file)) {
                byte[] buffer = new byte[128 * 1024];
                int read;
                while ((read = input.read(buffer)) != -1) {
                    checkGate(gate);
                    digest.update(buffer, 0, read);
                }
            }
            verifyDigest(entry.integrityKey, digest);
        }
    }

    private static void verifyDigest(String checksum, MessageDigest digest) throws IOException {
        if (digest != null && !checksum.equalsIgnoreCase(MiscTools.bin2hex(digest.digest()))) {
            throw new GoFileClient.Failure("gofile.integrity_error");
        }
    }

    private static MessageDigest md5() {
        try {
            return MessageDigest.getInstance("MD5");
        } catch (NoSuchAlgorithmException ex) {
            throw new IllegalStateException(ex);
        }
    }

    static void checkGate(Gate gate) throws InterruptedIOException {
        if (Thread.currentThread().isInterrupted() || !gate.continueTransfer()) {
            throw new InterruptedIOException();
        }
    }
}
