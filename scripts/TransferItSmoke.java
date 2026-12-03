package com.tonikelope.megabasterd;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.Comparator;
import java.util.List;
import java.util.stream.Collectors;
import java.util.stream.Stream;

/** Compile and run with the packaged MegaBasterd JAR on the classpath. */
class TransferItSmoke {
    private static final String SHARE = "https://transfer.it/t/Abcdef123456";
    private static final byte[] CONTENT = "fixture for Transfer.it".getBytes(StandardCharsets.UTF_8);
    private static final ObjectMapper JSON = new ObjectMapper();

    public static void main(String[] args) throws Exception {
        Path directory = Files.createTempDirectory("megabasterd-transferit-smoke-");
        try {
            checkImport(directory);
        } finally {
            try (Stream<Path> paths = Files.walk(directory)) {
                for (Path path : paths.sorted(Comparator.reverseOrder()).collect(Collectors.toList())) {
                    Files.deleteIfExists(path);
                }
            }
        }
        System.out.println("Transfer.it preview, password, download, and integrity smoke checks passed.");
    }

    private static void checkImport(Path directory) throws Exception {
        String key = fileKey();
        byte[] folderKey = new byte[16];
        byte[] aesKey = CryptTools.initMEGALinkKey(key);
        String folder = MiscTools.Bin2UrlBASE64(folderKey);
        ObjectNode tree = JSON.createObjectNode();
        tree.putArray("f")
                .add(JSON.createObjectNode().put("h", "Root0000").put("t", 1))
                .add(JSON.createObjectNode().put("h", "Fold0000").put("p", "Root0000").put("t", 1)
                        .put("a", attributes("Reports", folderKey)).put("k", folder))
                .add(JSON.createObjectNode().put("h", "File0001").put("p", "Fold0000").put("t", 0)
                        .put("a", attributes("Report.txt", aesKey)).put("k", key).put("s", CONTENT.length));
        String nodeResponse = JSON.writeValueAsString(JSON.createArrayNode().add(tree));
        TransferItClient client = new TransferItClient(url -> {
            require("bt7.api.mega.co.nz".equals(url.getHost()) || "store.mega.co.nz".equals(url.getHost()),
                    "provider hosts only");
            return new Fixture(url, nodeResponse, true);
        });

        DownloadImport batch = DownloadImport.parse("transfer.it/t/Abcdef123456\n" + SHARE + "?tracking=yes");
        require(batch.hasHostedDownloads() && !batch.needsGoFileToken(), "Transfer.it is recognized without a GoFile token");
        require(batch.found.size() == 1 && batch.found.contains(SHARE), "canonical link and deduplicated history");
        require("import.status.duplicate".equals(batch.rows.get(1).status), "duplicate preview status");
        DownloadImport locked = batch.resolveHosted(directory, GoFileClient.DEFAULT, client, (link, reason) -> null);
        require(locked.readyCount() == 0 && "transferit.password".equals(locked.rows.get(0).status),
                "locked shares show the password reason");

        char[] password = "fixture-password".toCharArray();
        DownloadImport ready = batch.resolveHosted(directory, GoFileClient.DEFAULT, client, (link, reason) -> {
            require(SHARE.equals(link) && "transferit.password".equals(reason), "provider password prompt");
            return password;
        });
        require(password[0] == '\0', "password array cleared after preview");
        require(ready.readyCount() == 1 && ready.external.isEmpty(), "protected file is ready");
        Path target = directory.resolve("Fixture").resolve("Reports").resolve("Report.txt");
        require(ready.rows.get(0).link.equals(target.toString()) && Files.notExists(target), "preview gives exact destination");
        HttpDownloadFile file = ready.httpDownloads.get(0);
        require(file.url.equals(SHARE + "?node=File0001&protected=1"), "queue identity excludes credential");
        require(client.findFile(file.url).relativePath.equals(file.relativePath), "saved queue identity resolves the same file");
        expectFailure(() -> new TransferItClient(url -> {
            throw new AssertionError("a missing password should stop before network I/O");
        }).openDownload(file), "transferit.unlock_again");

        HttpFileTransfer.download(client, file, directory, null, () -> true, bytes -> { }, path -> verify(path, file));
        require(Arrays.equals(Files.readAllBytes(target), CONTENT), "file downloaded and verified");
        HttpDownloadFile corrupt = new HttpDownloadFile(file.url, file.relativePath.resolveSibling("corrupt.txt"),
                file.size, fileKeyFor("different fixture data".getBytes(StandardCharsets.UTF_8)));
        expectFailure(() -> HttpFileTransfer.download(client, corrupt, directory, null, () -> true,
                bytes -> { }, path -> verify(path, corrupt)), "transferit.integrity");
        require(Files.notExists(directory.resolve(corrupt.relativePath)), "incorrect MAC leaves no published file");

        TransferItClient publicClient = new TransferItClient(url -> new Fixture(url, nodeResponse, false));
        Path publicDestination = directory.resolve("public");
        DownloadImport publicBatch = batch.resolveHosted(publicDestination, GoFileClient.DEFAULT, publicClient,
                (link, reason) -> { throw new AssertionError("public transfers need no password"); });
        require(publicBatch.readyCount() == 1, "public share is ready");
        HttpDownloadFile publicFile = publicBatch.httpDownloads.get(0);
        HttpFileTransfer.download(publicClient, publicFile, publicDestination, null, () -> true,
                bytes -> { }, path -> verify(path, publicFile));
        require(Arrays.equals(Files.readAllBytes(publicDestination.resolve(publicFile.relativePath)), CONTENT),
                "public file downloads through the same queue transport");
    }

    private static void verify(Path path, HttpDownloadFile file) throws IOException {
        boolean valid;
        try {
            valid = Download.verifyFileCBCMAC(path, file.integrityKey, file.size, () -> false, bytes -> { });
        } catch (java.security.GeneralSecurityException ex) {
            throw new IOException(ex);
        }
        if (!valid) {
            throw new TransferItClient.Failure("transferit.integrity");
        }
    }

    private static String fileKey() throws Exception {
        return fileKeyFor(CONTENT);
    }

    private static String fileKeyFor(byte[] content) throws Exception {
        int[] aes = {1, 2, 3, 4};
        int[] iv = {8, 9, 8, 9};
        byte[] aesKey = MiscTools.i32a2bin(aes);
        byte[] blocks = Arrays.copyOf(content, ((content.length + 15) / 16) * 16);
        byte[] encrypted = CryptTools.aes_cbc_encrypt_nopadding(blocks, aesKey, MiscTools.i32a2bin(iv));
        byte[] chunkMac = Arrays.copyOfRange(encrypted, encrypted.length - 16, encrypted.length);
        int[] fileMac = MiscTools.bin2i32a(CryptTools.aes_cbc_encrypt_nopadding(chunkMac, aesKey, new byte[16]));
        int first = fileMac[0] ^ fileMac[1];
        int second = fileMac[2] ^ fileMac[3];
        return MiscTools.Bin2UrlBASE64(MiscTools.i32a2bin(new int[]{
            aes[0] ^ iv[0], aes[1] ^ iv[1], aes[2] ^ first, aes[3] ^ second, iv[0], iv[1], first, second
        }));
    }

    private static String attributes(String name, byte[] key) throws Exception {
        byte[] plain = ("MEGA" + JSON.writeValueAsString(JSON.createObjectNode().put("n", name)))
                .getBytes(StandardCharsets.UTF_8);
        byte[] padded = Arrays.copyOf(plain, ((plain.length + 15) / 16) * 16);
        return MiscTools.Bin2UrlBASE64(CryptTools.aes_cbc_encrypt_nopadding(padded, key, new byte[16]));
    }

    private static final class Fixture extends HttpURLConnection {
        private final ByteArrayOutputStream body = new ByteArrayOutputStream();
        private final String nodes;
        private final boolean secured;

        Fixture(URL url, String nodes, boolean secured) {
            super(url);
            this.nodes = nodes;
            this.secured = secured;
        }

        @Override
        public OutputStream getOutputStream() {
            return body;
        }

        @Override
        public int getResponseCode() {
            if (url.getPath().equals("/cs/g")) {
                require(url.getQuery().contains("n=File0001") && url.getQuery().contains("&pw=") == secured,
                        "storage request uses the session token when required");
                require("https://transfer.it".equals(getRequestProperty("Origin")), "origin header");
                return 302;
            }
            return 200;
        }

        @Override
        public String getHeaderField(String field) {
            return "Location".equals(field) ? "https://store.mega.co.nz/file" : null;
        }

        @Override
        public long getContentLengthLong() {
            return CONTENT.length;
        }

        @Override
        public InputStream getInputStream() throws IOException {
            if (url.getHost().equals("store.mega.co.nz")) {
                require(url.getQuery() == null, "storage redirect carries no share password token");
                return new ByteArrayInputStream(CONTENT);
            }
            String command = JSON.readTree(body.toByteArray()).get(0).path("a").asText();
            String response;
            switch (command) {
                case "xi":
                    response = secured ? "[{\"pw\":1,\"t\":\"Rml4dHVyZQ\"}]" : "[{\"t\":\"Rml4dHVyZQ\"}]";
                    break;
                case "xv":
                    require(!body.toString("UTF-8").contains("fixture-password"), "password is derived before sending");
                    response = "[1]";
                    break;
                case "f":
                    require(url.getQuery().contains("x=Abcdef123456") && url.getQuery().contains("&pw=") == secured,
                            "listing uses the session token when required");
                    response = nodes;
                    break;
                default:
                    throw new AssertionError("unexpected provider command " + command);
            }
            return new ByteArrayInputStream(response.getBytes(StandardCharsets.UTF_8));
        }

        @Override public void connect() { }
        @Override public void disconnect() { }
        @Override public boolean usingProxy() { return false; }
    }

    private interface Check {
        void run() throws IOException;
    }

    private static void expectFailure(Check action, String key) throws IOException {
        try {
            action.run();
            throw new AssertionError("expected " + key);
        } catch (TransferItClient.Failure error) {
            require(key.equals(error.messageKey), key);
        }
    }

    private static void require(boolean condition, String label) {
        if (!condition) {
            throw new AssertionError(label);
        }
    }
}
