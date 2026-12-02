package com.tonikelope.megabasterd;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.io.IOException;
import java.io.InputStream;
import java.net.HttpURLConnection;
import java.net.URI;
import java.net.URL;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

final class GoFileClient {
    private static final Pattern SHARE = Pattern.compile("/(?:d|dl)/([A-Za-z0-9-]{6,36})/?");
    private static final Pattern DIRECT = Pattern.compile("/download/(?:direct|web)/[^/]+/[^/]+");
    private static final Pattern CONTENT_ID = Pattern.compile("[A-Za-z0-9-]{6,36}");
    private static final Pattern FIRST_BYTE_RANGE = Pattern.compile("bytes 0-0/(\\d+)");
    private static final String API = "https://api.gofile.io/contents/";
    private static final ObjectMapper JSON = new ObjectMapper();
    private static volatile String sessionToken;

    interface Transport {
        HttpURLConnection open(URL url) throws IOException;
    }

    static final GoFileClient DEFAULT = new GoFileClient(url -> (HttpURLConnection) url.openConnection());
    private final Transport transport;

    GoFileClient(Transport transport) {
        this.transport = transport;
    }

    static final class Entry {
        final String url;
        final Path relativePath;
        final long size;
        final String md5;

        Entry(String url, Path relativePath, long size, String md5) {
            this.url = url;
            this.relativePath = relativePath;
            this.size = size;
            this.md5 = md5;
        }
    }

    static final class Failure extends IOException {
        final String messageKey;

        Failure(String messageKey) {
            super(messageKey);
            this.messageKey = messageKey;
        }
    }

    static void setSessionToken(String token) {
        sessionToken = token;
    }

    static String token() {
        String current = sessionToken;
        if (current != null) {
            return current;
        }
        String configured = System.getenv("GOFILE_API_TOKEN");
        return configured == null ? "" : configured.trim();
    }

    static boolean isShare(String url) {
        URI uri = goFileUri(url);
        return uri != null && SHARE.matcher(uri.getPath()).matches()
                && ("gofile.io".equalsIgnoreCase(uri.getHost()) || "www.gofile.io".equalsIgnoreCase(uri.getHost()));
    }

    static boolean isDownloadUrl(String url) {
        URI uri = goFileUri(url);
        return uri != null && DIRECT.matcher(uri.getRawPath()).matches();
    }

    private static URI goFileUri(String raw) {
        if (raw == null) {
            return null;
        }
        try {
            URI uri = URI.create(raw);
            String host = uri.getHost();
            if (host != null && "https".equalsIgnoreCase(uri.getScheme()) && uri.getUserInfo() == null
                    && (uri.getPort() == -1 || uri.getPort() == 443)
                    && (host.equalsIgnoreCase("gofile.io") || host.toLowerCase(Locale.ROOT).endsWith(".gofile.io"))) {
                return uri;
            }
        } catch (IllegalArgumentException ignored) {
        }
        return null;
    }

    List<Entry> resolve(String url, char[] password) throws IOException {
        List<Entry> files = new ArrayList<>();
        if (isShare(url)) {
            String token = token();
            if (token.isEmpty()) {
                throw new Failure("gofile.token_required");
            }
            Matcher share = SHARE.matcher(URI.create(url).getPath());
            share.matches();
            list(share.group(1), Paths.get(""), true, digestPassword(password), token, files, new HashSet<>());
        } else if (isDownloadUrl(url)) {
            files.add(inspectDirect(url));
        } else {
            throw new Failure("gofile.unsupported");
        }
        if (files.isEmpty()) {
            throw new Failure("gofile.empty");
        }
        return files;
    }

    private Entry inspectDirect(String url) throws IOException {
        HttpURLConnection connection = connect(url, "HEAD", null, null, downloadToken(url));
        long size = -1;
        try {
            if (connection.getResponseCode() != 405 && connection.getResponseCode() != 501) {
                requireFileResponse(connection);
                size = connection.getContentLengthLong();
            }
        } finally {
            connection.disconnect();
        }
        if (size < 0) {
            connection = connect(url, "GET", "bytes=0-0", null, downloadToken(url));
            try {
                if (connection.getResponseCode() == 206) {
                    String contentRange = connection.getHeaderField("Content-Range");
                    Matcher range = FIRST_BYTE_RANGE.matcher(contentRange == null ? "" : contentRange);
                    if (range.matches()) {
                        try {
                            size = Long.parseLong(range.group(1));
                        } catch (NumberFormatException ignored) {
                            // Unusable size.
                        }
                    }
                } else {
                    requireFileResponse(connection);
                    size = connection.getContentLengthLong();
                }
            } finally {
                connection.disconnect();
            }
        }
        if (size < 0) {
            throw new Failure("gofile.size_unavailable");
        }
        String path = URI.create(url).getRawPath();
        String last = path.substring(path.lastIndexOf('/') + 1);
        String name = URLDecoder.decode(last.replace("+", "%2B"), "UTF-8");
        return new Entry(url, safeComponent(name), size, "");
    }

    private void list(String id, Path parent, boolean root, String password, String token,
            List<Entry> files, Set<String> ancestors) throws IOException {
        if (!CONTENT_ID.matcher(id).matches() || ancestors.size() >= 128 || !ancestors.add(id)) {
            throw new Failure("gofile.bad_response");
        }
        try {
            for (int page = 1; ; page++) {
                if (Thread.currentThread().isInterrupted()) {
                    throw new java.io.InterruptedIOException();
                }
                JsonNode response = request(id, page, password, token);
                JsonNode data = response.path("data");
                if (!data.isObject()) {
                    throw new Failure("gofile.bad_response");
                }
                if ("file".equals(data.path("type").asText()) && root) {
                    files.add(file(data, parent));
                    return;
                }
                if (!"folder".equals(data.path("type").asText())) {
                    throw new Failure("gofile.bad_response");
                }
                Path folder = parent.resolve(safeComponent(data.path("name").asText(id)));
                for (JsonNode child : data.path("children")) {
                    if ("folder".equals(child.path("type").asText())) {
                        list(child.path("id").asText(), folder, false, password, token, files, ancestors);
                    } else if ("file".equals(child.path("type").asText())) {
                        files.add(file(child, folder));
                    }
                }
                JsonNode metadata = response.path("metadata");
                if (!metadata.path("hasNextPage").asBoolean(page < metadata.path("totalPages").asInt(1))) {
                    return;
                }
                if (metadata.has("page") && metadata.path("page").asInt() != page) {
                    throw new Failure("gofile.bad_response");
                }
            }
        } finally {
            ancestors.remove(id);
        }
    }

    private JsonNode request(String id, int page, String password, String token) throws IOException {
        String url = API + id + "?page=" + page + "&pageSize=100"
                + (password.isEmpty() ? "" : "&password=" + password);
        HttpURLConnection connection = connect(url, "GET", null, null, token);
        try {
            int status = connection.getResponseCode();
            if (status == 429) {
                throw new Failure("gofile.rate_limit");
            }
            JsonNode response;
            try (InputStream input = status == 200 ? connection.getInputStream() : connection.getErrorStream()) {
                if (input == null) {
                    throw new Failure(status == 401 || status == 403 ? "gofile.auth" : "gofile.unavailable");
                }
                response = JSON.readTree(input);
            }
            String result = response == null ? "" : response.path("status").asText();
            switch (result.toLowerCase(Locale.ROOT)) {
                case "ok":
                    if (status == 200) {
                        return response;
                    }
                    break;
                case "error-notpremium":
                    throw new Failure("gofile.premium");
                case "error-passwordrequired":
                case "error-passwordwrong":
                case "error-password":
                    throw new Failure("gofile.share_password");
                case "error-notfound":
                case "error-notpublic":
                case "error-accessdenied":
                case "error-owner":
                case "error-notowner":
                    throw new Failure("gofile.unavailable");
                case "error-ratelimit":
                    throw new Failure("gofile.rate_limit");
                case "error-token":
                case "error-notauthenticated":
                case "error-invalidtoken":
                    throw new Failure("gofile.auth");
                default:
                    break;
            }
            throw new Failure(status == 401 || status == 403 ? "gofile.auth" : "gofile.unavailable");
        } finally {
            connection.disconnect();
        }
    }

    private static Entry file(JsonNode node, Path parent) throws IOException {
        String link = node.path("link").asText();
        long size = node.path("size").asLong(-1);
        if (!isDownloadUrl(link) || size < 0) {
            throw new Failure("gofile.bad_response");
        }
        String md5 = node.path("md5").asText();
        return new Entry(link, parent.resolve(safeComponent(node.path("name").asText())), size,
                md5.matches("(?i)[a-f0-9]{32}") ? md5 : "");
    }

    private static Path safeComponent(String name) throws IOException {
        // Replace separators on every platform before applying the app's filename rules.
        String cleaned = MiscTools.cleanFilename(name.replace('/', '_').replace('\\', '_')).trim();
        if (cleaned.isEmpty() || ".".equals(cleaned) || "..".equals(cleaned)) {
            throw new Failure("gofile.bad_response");
        }
        try {
            return Paths.get(cleaned);
        } catch (java.nio.file.InvalidPathException ex) {
            throw new Failure("gofile.bad_response");
        }
    }

    HttpURLConnection openDownload(String url) throws IOException {
        return openFile(url, null, null);
    }

    HttpURLConnection openRange(String url, long start, long end, String etag) throws IOException {
        return openFile(url, "bytes=" + start + "-" + end, etag);
    }

    private HttpURLConnection openFile(String url, String range, String etag) throws IOException {
        if (!isDownloadUrl(url)) {
            throw new Failure("gofile.unsupported");
        }
        return connect(url, "GET", range, etag, downloadToken(url));
    }

    private HttpURLConnection connect(String url, String method, String range, String etag, String token) throws IOException {
        for (int redirect = 0; redirect <= 5; redirect++) {
            URI uri = goFileUri(url);
            if (uri == null) {
                throw new Failure("gofile.bad_response");
            }
            HttpURLConnection connection = transport.open(uri.toURL());
            connection.setInstanceFollowRedirects(false);
            connection.setConnectTimeout(12000);
            connection.setReadTimeout(15000);
            connection.setRequestMethod(method);
            connection.setRequestProperty("Accept-Encoding", "identity");
            if (range != null) {
                connection.setRequestProperty("Range", range);
                if (etag != null) {
                    connection.setRequestProperty("If-Range", etag);
                }
            }
            if (!token.isEmpty()) {
                connection.setRequestProperty("Authorization", "Bearer " + token);
                if (uri.getRawPath().startsWith("/download/web/") && token.matches("[A-Za-z0-9._~+/=-]+")) {
                    connection.setRequestProperty("Cookie", "accountToken=" + token);
                }
            }
            try {
                int status = connection.getResponseCode();
                if (status != 301 && status != 302 && status != 303 && status != 307 && status != 308) {
                    return connection;
                }
                String location = connection.getHeaderField("Location");
                if (location == null) {
                    throw new Failure("gofile.bad_response");
                }
                url = uri.resolve(location).toString();
            } catch (IOException | RuntimeException ex) {
                connection.disconnect();
                throw ex;
            }
            connection.disconnect();
        }
        throw new Failure("gofile.bad_response");
    }

    private static String downloadToken(String url) {
        return URI.create(url).getPath().startsWith("/download/direct/") ? "" : token();
    }

    static void requireFileResponse(HttpURLConnection connection) throws IOException {
        requireFileResponse(connection, 200);
    }

    static void requireFileResponse(HttpURLConnection connection, int expected) throws IOException {
        int status = connection.getResponseCode();
        if (status == 401 || status == 403) {
            throw new Failure(token().isEmpty() ? "gofile.token_required" : "gofile.auth");
        }
        if (status == 429) {
            throw new Failure("gofile.rate_limit");
        }
        if (status != expected || !isDownloadUrl(connection.getURL().toString())) {
            throw new Failure("gofile.unavailable");
        }
    }

    private static String digestPassword(char[] password) {
        if (password == null || password.length == 0) {
            return "";
        }
        java.nio.ByteBuffer encoded = StandardCharsets.UTF_8.encode(java.nio.CharBuffer.wrap(password));
        try {
            MessageDigest digest = MessageDigest.getInstance("SHA-256");
            digest.update(encoded);
            return MiscTools.bin2hex(digest.digest());
        } catch (NoSuchAlgorithmException ex) {
            throw new IllegalStateException(ex);
        } finally {
            java.util.Arrays.fill(encoded.array(), (byte) 0);
        }
    }
}
