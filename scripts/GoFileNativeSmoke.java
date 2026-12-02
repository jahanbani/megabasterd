package com.tonikelope.megabasterd;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.InterruptedIOException;
import java.awt.GraphicsEnvironment;
import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.stream.Collectors;
import java.util.stream.Stream;
import javax.swing.SwingUtilities;

/**
 * After mvn package, run from the repository root (Windows classpath syntax):
 * javac -cp target/MegaBasterd-8.61-jar-with-dependencies.jar -d target/test-classes scripts/GoFileNativeSmoke.java
 * java -cp "target/test-classes;target/MegaBasterd-8.61-jar-with-dependencies.jar" com.tonikelope.megabasterd.GoFileNativeSmoke
 */
class GoFileNativeSmoke {
    private static final String SHARE = "https://gofile.io/d/AbCd12";
    private static final String FILE = "https://store-1.gofile.io/download/web/content-id/readme.txt";
    private static final String DIRECT = "https://store-1.gofile.io/download/direct/content-id/second%20file.txt";
    private static final String TOKEN = "fixture-token";
    private static final byte[] CONTENT = "fixture contents".getBytes(StandardCharsets.UTF_8);

    public static void main(String[] args) throws Exception {
        Path directory = Files.createTempDirectory("megabasterd-gofile-smoke-");
        try {
            checkIntegration(directory);
        } finally {
            GoFileClient.setSessionToken(null);
            try (Stream<Path> files = Files.walk(directory)) {
                for (Path path : files.sorted(Comparator.reverseOrder()).collect(Collectors.toList())) {
                    Files.deleteIfExists(path);
                }
            }
        }
        System.out.println("GoFile native preview and transfer smoke checks passed.");
    }

    private static void checkIntegration(Path directory) throws Exception {
        List<Request> http = new ArrayList<>();
        String checksum = MiscTools.bin2hex(MessageDigest.getInstance("MD5").digest(CONTENT));
        GoFileClient client = new GoFileClient(url -> {
            Request request = new Request(url, checksum);
            http.add(request);
            return request;
        });

        GoFileClient.setSessionToken("");
        DownloadImport batch = DownloadImport.parse(SHARE + "\n" + DIRECT);
        require(batch.hasGoFile() && batch.needsGoFileToken(), "GoFile inputs recognized for native preview");
        DownloadImport noToken = batch.resolveGoFile(directory, client, link -> null);
        require("gofile.token_required".equals(noToken.rows.get(0).status) && noToken.readyCount() == 1,
                "share listings require a token; direct links do not");
        require(http.size() == 2 && "HEAD".equals(http.get(0).getRequestMethod())
                && "bytes=0-0".equals(http.get(1).getRequestProperty("Range"))
                && http.stream().allMatch(req -> req.getRequestProperty("Authorization") == null),
                "direct metadata falls back to a one-byte range without sending a token");

        GoFileClient.setSessionToken(TOKEN);
        http.clear();
        DownloadImport preview = batch.resolveGoFile(directory, client, link -> {
            require(SHARE.equals(link), "prompt names the password-protected share");
            return "fixture password".toCharArray();
        });
        require(preview.readyCount() == 2 && preview.external.isEmpty() && preview.found.contains(SHARE),
                "native preview shows both files and retains the original share for history");
        Path expected = directory.resolve(Paths.get("Share folder", "Subfolder", "readme.txt"));
        require(preview.rows.get(0).link.equals(expected.toString()), "exact nested destination in preview");
        require(http.stream().filter(req -> req.getURL().getHost().equals("api.gofile.io"))
                .allMatch(req -> ("Bearer " + TOKEN).equals(req.getRequestProperty("Authorization"))),
                "only configured authorization is sent to the GoFile API");
        require(http.stream().anyMatch(req -> req.getURL().getQuery().contains("page=2")), "pagination followed");
        require(Files.notExists(expected), "preview writes no file");
        if (!GraphicsEnvironment.isHeadless()) {
            SwingUtilities.invokeAndWait(() -> {
                DownloadImportPreview dialog = new DownloadImportPreview(null, preview, directory.toString(),
                        directory.resolve("link-history.txt"));
                require(!dialog.isConfirmed(), "GoFile preview is not initially approved");
                dialog.getRootPane().getDefaultButton().doClick();
                require(dialog.isConfirmed(), "GoFile-only batch can be approved");
            });
        }

        GoFileClient.Entry first = preview.goFileDownloads.get(0);
        List<Long> progress = new ArrayList<>();
        GoFileTransfer.download(client, first, directory, null, () -> true, progress::add);
        require(Arrays.equals(CONTENT, Files.readAllBytes(expected)), "native queue transport writes file bytes");
        require(progress.get(progress.size() - 1) == CONTENT.length, "byte progress reported");
        Request get = http.get(http.size() - 1);
        require(("accountToken=" + TOKEN).equals(get.getRequestProperty("Cookie")), "authorized storage request");

        expectFailure(() -> GoFileTransfer.download(client, first, directory, null, () -> true, n -> { }),
                "gofile.exists");
        require(Arrays.equals(CONTENT, Files.readAllBytes(expected)), "existing file is preserved");
        GoFileClient.Entry changed = new GoFileClient.Entry(FILE, Paths.get("wrong.txt"), CONTENT.length,
                "00000000000000000000000000000000");
        expectFailure(() -> GoFileTransfer.download(client, changed, directory, null, () -> true, n -> { }),
                "gofile.integrity_error");
        require(Files.notExists(directory.resolve("wrong.txt")), "failed integrity check leaves no destination file");

        GoFileClient.Entry other = preview.goFileDownloads.get(1);
        try {
            GoFileTransfer.download(client, other, directory, null, () -> false, n -> { });
            throw new AssertionError("canceled transfer should stop");
        } catch (InterruptedIOException expectedCancellation) {
            require(Files.notExists(directory.resolve(other.relativePath)), "cancellation leaves no destination file");
        }

        GoFileClient redirect = new GoFileClient(url -> {
            require("store-1.gofile.io".equals(url.getHost()), "refuse off-provider redirect before making a request");
            return new Request(url, checksum) {
                @Override
                public int getResponseCode() {
                    return 302;
                }

                @Override
                public String getHeaderField(String key) {
                    return "Location".equals(key) ? "https://example.org/file" : null;
                }
            };
        });
        expectFailure(() -> redirect.openDownload(FILE), "gofile.bad_response");
    }

    private static class Request extends HttpURLConnection {
        private final String checksum;
        private final Map<String, String> headers = new HashMap<>();

        Request(URL url, String checksum) {
            super(url);
            this.checksum = checksum;
        }

        @Override
        public void setRequestProperty(String key, String value) {
            headers.put(key, value);
        }

        @Override
        public String getRequestProperty(String key) {
            return headers.get(key);
        }

        @Override
        public int getResponseCode() {
            if (url.toString().equals(DIRECT)) {
                return "HEAD".equals(getRequestMethod()) ? 405 : (headers.containsKey("Range") ? 206 : 200);
            }
            return 200;
        }

        @Override
        public long getContentLengthLong() {
            return CONTENT.length;
        }

        @Override
        public String getHeaderField(String key) {
            return "Content-Range".equals(key) ? "bytes 0-0/" + CONTENT.length : null;
        }

        @Override
        public InputStream getInputStream() {
            if (!"api.gofile.io".equals(url.getHost())) {
                return new ByteArrayInputStream(CONTENT);
            }
            String data;
            if (!url.getQuery().contains("password=")) {
                data = "{\"status\":\"error-passwordRequired\"}";
            } else if (url.getPath().endsWith("/AbCd12") && url.getQuery().contains("page=1")) {
                data = "{\"status\":\"ok\",\"data\":{\"type\":\"folder\",\"name\":\"Share folder\","
                        + "\"children\":{}},\"metadata\":{\"page\":1,\"hasNextPage\":true}}";
            } else if (url.getPath().endsWith("/AbCd12")) {
                data = "{\"status\":\"ok\",\"data\":{\"type\":\"folder\",\"name\":\"Share folder\","
                        + "\"children\":{\"folder\":{\"type\":\"folder\",\"id\":\"Child123\"}}}}";
            } else {
                data = "{\"status\":\"ok\",\"data\":{\"type\":\"folder\",\"name\":\"Subfolder\","
                        + "\"children\":{\"file\":{\"type\":\"file\",\"name\":\"readme.txt\",\"link\":\"" + FILE
                        + "\",\"size\":" + CONTENT.length + ",\"md5\":\"" + checksum + "\"}}}}";
            }
            return new ByteArrayInputStream(data.getBytes(StandardCharsets.UTF_8));
        }

        @Override
        public void connect() {
        }

        @Override
        public void disconnect() {
        }

        @Override
        public boolean usingProxy() {
            return false;
        }
    }

    private interface Checked {
        void run() throws IOException;
    }

    private static void expectFailure(Checked action, String key) throws IOException {
        try {
            action.run();
            throw new AssertionError("expected " + key);
        } catch (GoFileClient.Failure failure) {
            require(key.equals(failure.messageKey), key);
        }
    }

    private static void require(boolean result, String description) {
        if (!result) {
            throw new AssertionError(description);
        }
    }
}
