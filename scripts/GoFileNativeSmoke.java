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
import java.util.Random;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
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
            checkRanges(directory);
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
        require(batch.hasHostedDownloads() && batch.needsGoFileToken(), "GoFile inputs recognized for native preview");
        DownloadImport noToken = batch.resolveHosted(directory, client, TransferItClient.DEFAULT, (link, key) -> null);
        require("gofile.token_required".equals(noToken.rows.get(0).status) && noToken.readyCount() == 1,
                "share listings require a token; direct links do not");
        require(http.size() == 2 && "HEAD".equals(http.get(0).getRequestMethod())
                && "bytes=0-0".equals(http.get(1).getRequestProperty("Range"))
                && http.stream().allMatch(req -> req.getRequestProperty("Authorization") == null),
                "direct metadata falls back to a one-byte range without sending a token");

        GoFileClient.setSessionToken(TOKEN);
        http.clear();
        DownloadImport preview = batch.resolveHosted(directory, client, TransferItClient.DEFAULT, (link, key) -> {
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

        HttpDownloadFile first = preview.httpDownloads.get(0);
        List<Long> progress = new ArrayList<>();
        HttpFileTransfer.download(client, first, directory, 1, null, () -> true, progress::add);
        require(Arrays.equals(CONTENT, Files.readAllBytes(expected)), "native queue transport writes file bytes");
        require(progress.get(progress.size() - 1) == CONTENT.length, "byte progress reported");
        Request get = http.get(http.size() - 1);
        require(("accountToken=" + TOKEN).equals(get.getRequestProperty("Cookie")), "authorized storage request");

        expectFailure(() -> HttpFileTransfer.download(client, first, directory, 1, null, () -> true, n -> { }),
                "gofile.exists");
        require(Arrays.equals(CONTENT, Files.readAllBytes(expected)), "existing file is preserved");
        HttpDownloadFile changed = new HttpDownloadFile(FILE, Paths.get("wrong.txt"), CONTENT.length,
                "00000000000000000000000000000000");
        expectFailure(() -> HttpFileTransfer.download(client, changed, directory, 1, null, () -> true, n -> { }),
                "gofile.integrity_error");
        require(Files.notExists(directory.resolve("wrong.txt")), "failed integrity check leaves no destination file");

        HttpDownloadFile other = preview.httpDownloads.get(1);
        try {
            HttpFileTransfer.download(client, other, directory, 1, null, () -> false, n -> { });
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

    private static void checkRanges(Path directory) throws Exception {
        long mib = 1024L * 1024;
        require(Download.USE_SLOTS_DEFAULT && GoFileRanges.slotsFor(96 * mib, Download.WORKERS_DEFAULT) == 6,
                "default multi-slot mode uses six ranges on eligible GoFile files");
        require(GoFileRanges.slotsFor(320 * mib, 20) == 20 && GoFileRanges.slotsFor(1024 * mib, 100) == 20,
                "GoFile honors the full download slot setting range");
        require(GoFileRanges.slotsFor(32 * mib - 1, 20) == 1 && GoFileRanges.slotsFor(320 * mib, 1) == 1,
                "small files and disabled multi-slot mode use one stream");

        byte[] source = new byte[32 * 1024 * 1024 + 37];
        new Random(42).nextBytes(source);
        String digest = MiscTools.bin2hex(MessageDigest.getInstance("MD5").digest(source));
        CyclicBarrier overlap = new CyclicBarrier(2);
        AtomicInteger parallelRequests = new AtomicInteger();
        GoFileClient rangeServer = new GoFileClient(url ->
            new RangeRequest(url, source, overlap, false, false, parallelRequests));
        HttpDownloadFile rangeFile = new HttpDownloadFile(DIRECT, Paths.get("ranged.bin"), source.length, digest);
        HttpFileTransfer.download(rangeServer, rangeFile, directory, 4, null, () -> true, n -> { });
        require(parallelRequests.get() == 2, "two range requests overlap for a 32 MiB file");
        require(Arrays.equals(source, Files.readAllBytes(directory.resolve("ranged.bin"))), "ranged bytes assemble in order");

        AtomicInteger fullRequests = new AtomicInteger();
        GoFileClient noRanges = new GoFileClient(url ->
            new RangeRequest(url, source, null, true, false, fullRequests));
        HttpDownloadFile fallback = new HttpDownloadFile(DIRECT, Paths.get("fallback.bin"), source.length, digest);
        HttpFileTransfer.download(noRanges, fallback, directory, 4, null, () -> true, n -> { });
        require(fullRequests.get() == 1, "range refusal falls back to exactly one full stream");
        require(Arrays.equals(source, Files.readAllBytes(directory.resolve("fallback.bin"))), "fallback keeps file bytes");

        AtomicInteger lateRequests = new AtomicInteger();
        GoFileClient changesAfterProbe = new GoFileClient(url ->
            new RangeRequest(url, source, null, false, false, lateRequests) {
                @Override
                public int getResponseCode() {
                    String range = getRequestProperty("Range");
                    return range == null || !range.equals("bytes=0-0") ? 200 : super.getResponseCode();
                }
            });
        HttpDownloadFile lateFallback = new HttpDownloadFile(DIRECT, Paths.get("changed.bin"), source.length, digest);
        HttpFileTransfer.download(changesAfterProbe, lateFallback, directory, 4, null, () -> true, n -> { });
        require(lateRequests.get() == 1 && Arrays.equals(source, Files.readAllBytes(directory.resolve("changed.bin"))),
                "a changed representation after the probe restarts with one full stream");

        GoFileClient limited = new GoFileClient(url ->
            new RangeRequest(url, source, null, false, true, fullRequests));
        HttpDownloadFile rejected = new HttpDownloadFile(DIRECT, Paths.get("rate-limited.bin"), source.length, digest);
        expectFailure(() -> HttpFileTransfer.download(limited, rejected, directory, 4, null, () -> true, n -> { }),
                "gofile.rate_limit");
        require(fullRequests.get() == 1 && Files.notExists(directory.resolve("rate-limited.bin")),
                "rate limiting does not trigger a full retry");
    }

    private static class RangeRequest extends HttpURLConnection {
        private final byte[] source;
        private final CyclicBarrier overlap;
        private final boolean refuse;
        private final boolean rateLimit;
        private final AtomicInteger requests;

        RangeRequest(URL url, byte[] source, CyclicBarrier overlap, boolean refuse, boolean rateLimit,
                AtomicInteger requests) {
            super(url);
            this.source = source;
            this.overlap = overlap;
            this.refuse = refuse;
            this.rateLimit = rateLimit;
            this.requests = requests;
        }

        @Override
        public int getResponseCode() {
            return rateLimit ? 429 : range() ? 206 : 200;
        }

        @Override
        public long getContentLengthLong() {
            return end() - start() + 1;
        }

        @Override
        public String getHeaderField(String key) {
            if ("ETag".equals(key)) {
                return "\"fixture\"";
            }
            return "Content-Range".equals(key) && range() ? "bytes " + start() + "-" + end() + "/" + source.length : null;
        }

        @Override
        public InputStream getInputStream() throws IOException {
            if (overlap != null) {
                require("\"fixture\"".equals(getRequestProperty("If-Range")), "ranges pin the same representation");
                try {
                    overlap.await(5, TimeUnit.SECONDS);
                } catch (Exception ex) {
                    throw new IOException("range streams did not overlap", ex);
                }
            }
            requests.incrementAndGet();
            return new ByteArrayInputStream(source, start(), (int) getContentLengthLong());
        }

        private boolean range() {
            return !refuse && getRequestProperty("Range") != null;
        }

        private int start() {
            return range() ? Integer.parseInt(getRequestProperty("Range").substring(6).split("-")[0]) : 0;
        }

        private int end() {
            return range() ? Integer.parseInt(getRequestProperty("Range").substring(6).split("-")[1]) : source.length - 1;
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
