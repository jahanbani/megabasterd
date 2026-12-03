package com.tonikelope.megabasterd;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URI;
import java.net.URL;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.security.GeneralSecurityException;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicLong;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/** Read-only support for links shared through the Transfer.it web client. */
final class TransferItClient {
    private static final String SITE = "https://transfer.it";
    private static final String API = "https://bt7.api.mega.co.nz/cs";
    private static final String HANDLE = "[A-Za-z0-9_-]";
    private static final Pattern SHARE = Pattern.compile("/t/(" + HANDLE + "{8,32})/?");
    private static final Pattern NODE = Pattern.compile(HANDLE + "{8,32}");
    private static final Pattern FILE_QUERY = Pattern.compile("node=(" + HANDLE + "{8,32})(?:&(protected=1))?");
    private static final ObjectMapper JSON = new ObjectMapper();
    private static final AtomicLong SEQUENCE = new AtomicLong(System.currentTimeMillis());
    static final TransferItClient DEFAULT = new TransferItClient(url -> (HttpURLConnection) url.openConnection());

    interface Transport {
        HttpURLConnection open(URL url) throws IOException;
    }

    static final class Failure extends IOException {
        final String messageKey;

        Failure(String messageKey) {
            super(messageKey);
            this.messageKey = messageKey;
        }
    }

    private final Transport transport;
    private final Map<String, String> unlocked = new ConcurrentHashMap<>();

    TransferItClient(Transport transport) {
        this.transport = transport;
    }

    static String shareUrl(String url) {
        URI uri = parseUri(url);
        if (uri == null || !("http".equalsIgnoreCase(uri.getScheme()) || "https".equalsIgnoreCase(uri.getScheme()))
                || uri.getRawUserInfo() != null || (uri.getPort() != -1 && uri.getPort() != 443)
                || !("transfer.it".equalsIgnoreCase(uri.getHost()) || "www.transfer.it".equalsIgnoreCase(uri.getHost()))) {
            return null;
        }
        Matcher share = SHARE.matcher(uri.getRawPath());
        return share.matches() ? SITE + "/t/" + share.group(1) : null;
    }

    static boolean isDownloadUrl(String url) {
        URI uri = parseUri(url);
        return shareUrl(url) != null && uri.getRawQuery() != null && FILE_QUERY.matcher(uri.getRawQuery()).matches();
    }

    private static URI parseUri(String url) {
        try {
            return url == null ? null : URI.create(url);
        } catch (IllegalArgumentException ex) {
            return null;
        }
    }

    List<HttpDownloadFile> resolve(String url, char[] password) throws IOException {
        String share = shareUrl(url);
        if (share == null) {
            throw new Failure("transferit.unavailable");
        }
        String handle = share.substring(share.lastIndexOf('/') + 1);
        JsonNode info = call(share, "", JSON.createObjectNode().put("a", "xi").put("xh", handle));
        if (!info.isObject()) {
            throw new Failure("transferit.metadata");
        }
        JsonNode protection = info.path("pw");
        boolean secured = protection.asBoolean(false) || protection.asInt(0) != 0;
        String token = "";
        if (secured) {
            token = password == null ? unlocked.get(handle) : passwordToken(handle, password);
            if (token == null || token.isEmpty()) {
                throw new Failure("transferit.password");
            }
            if (password != null && call(share, "", JSON.createObjectNode().put("a", "xv")
                    .put("xh", handle).put("pw", token)).asInt(0) != 1) {
                throw new Failure("transferit.password");
            }
        }
        JsonNode result = call(share, "&x=" + handle + (secured ? "&pw=" + token : ""),
                JSON.createObjectNode().put("a", "f").put("c", 1).put("r", 1));
        List<HttpDownloadFile> files = files(share, info, result.path("f"), secured);
        if (secured) {
            unlocked.put(handle, token);
        }
        return files;
    }

    HttpDownloadFile findFile(String url) throws IOException {
        for (HttpDownloadFile file : resolve(url, null)) {
            if (file.url.equals(url)) {
                return file;
            }
        }
        throw new Failure("transferit.unavailable");
    }

    private static List<HttpDownloadFile> files(String share, JsonNode info, JsonNode nodes, boolean secured)
            throws IOException {
        if (!nodes.isArray()) {
            throw new Failure("transferit.metadata");
        }
        Map<String, JsonNode> byHandle = new LinkedHashMap<>();
        int fileCount = 0;
        for (JsonNode node : nodes) {
            String handle = node.path("h").asText();
            if (!NODE.matcher(handle).matches() || byHandle.put(handle, node) != null) {
                throw new Failure("transferit.metadata");
            }
            if (node.path("t").asInt(-1) == 0) {
                fileCount++;
            }
        }
        if (fileCount == 0) {
            throw new Failure("transferit.empty");
        }
        String label = info.path("t").asText();
        String title = share.substring(share.lastIndexOf('/') + 1);
        if (!label.isEmpty()) {
            try {
                title = new String(MiscTools.UrlBASE642Bin(label), StandardCharsets.UTF_8);
            } catch (IllegalArgumentException ignored) {
                // Use the share handle when no usable title was returned.
            }
        }

        List<HttpDownloadFile> files = new ArrayList<>(fileCount);
        for (Map.Entry<String, JsonNode> item : byHandle.entrySet()) {
            JsonNode node = item.getValue();
            if (node.path("t").asInt(-1) != 0) {
                continue;
            }
            String key = node.path("k").asText();
            long size = node.path("s").asLong(-1);
            if (size < 0) {
                throw new Failure("transferit.metadata");
            }
            Path path = safeName(name(node, true));
            Set<String> ancestors = new HashSet<>();
            ancestors.add(item.getKey());
            String parent = node.path("p").asText();
            while (!parent.isEmpty()) {
                JsonNode folder = byHandle.get(parent);
                if (folder == null || folder.path("t").asInt(0) < 1 || !ancestors.add(parent)) {
                    throw new Failure("transferit.metadata");
                }
                parent = folder.path("p").asText();
                if (!parent.isEmpty()) {
                    path = safeName(name(folder, false)).resolve(path);
                }
            }
            if (fileCount > 1 || path.getNameCount() > 1) {
                path = safeName(title).resolve(path);
            }
            files.add(new HttpDownloadFile(share + "?node=" + item.getKey() + (secured ? "&protected=1" : ""),
                    path, size, key));
        }
        return files;
    }

    private static String name(JsonNode node, boolean file) throws IOException {
        try {
            String key = node.path("k").asText();
            byte[] raw = MiscTools.UrlBASE642Bin(key);
            if (raw.length != (file ? 32 : 16)) {
                throw new Failure("transferit.metadata");
            }
            byte[] aesKey = file ? CryptTools.initMEGALinkKey(key) : raw;
            byte[] bytes = CryptTools.aes_cbc_decrypt_nopadding(MiscTools.UrlBASE642Bin(node.path("a").asText()),
                    aesKey, CryptTools.AES_ZERO_IV);
            String value = new String(bytes, StandardCharsets.UTF_8);
            if (!value.startsWith("MEGA{")) {
                throw new Failure("transferit.metadata");
            }
            String result = JSON.readTree(value.substring(4).replaceAll("\0+$", "")).path("n").asText();
            if (result.isEmpty()) {
                throw new Failure("transferit.metadata");
            }
            return result;
        } catch (GeneralSecurityException | IllegalArgumentException ex) {
            throw new Failure("transferit.metadata");
        }
    }

    private static Path safeName(String name) throws IOException {
        String value = MiscTools.cleanFilename(name.replace('/', '_').replace('\\', '_')).trim();
        if (value.isEmpty() || ".".equals(value) || "..".equals(value)) {
            throw new Failure("transferit.metadata");
        }
        try {
            Path path = Paths.get(value);
            if (path.isAbsolute() || path.getRoot() != null || path.getNameCount() != 1) {
                throw new Failure("transferit.metadata");
            }
            return path;
        } catch (java.nio.file.InvalidPathException ex) {
            throw new Failure("transferit.metadata");
        }
    }

    HttpURLConnection openDownload(HttpDownloadFile file) throws IOException {
        String share = shareUrl(file.url);
        if (share == null || !isDownloadUrl(file.url)) {
            throw new Failure("transferit.unavailable");
        }
        Matcher query = FILE_QUERY.matcher(URI.create(file.url).getRawQuery());
        query.matches();
        String handle = share.substring(share.lastIndexOf('/') + 1);
        String token = "";
        if (query.group(2) != null) {
            token = unlocked.get(handle);
            if (token == null) {
                throw new Failure("transferit.unlock_again");
            }
        }
        String url = API + "/g?x=" + handle + "&n=" + query.group(1)
                + "&fn=" + URLEncoder.encode(file.relativePath.getFileName().toString(), "UTF-8")
                + (token.isEmpty() ? "" : "&pw=" + token);
        for (int redirects = 0; redirects <= 5; redirects++) {
            URI target = parseUri(url);
            if (!isStorage(target)) {
                throw new Failure("transferit.unavailable");
            }
            HttpURLConnection connection = open(target.toURL(), share);
            boolean handedOff = false;
            try {
                int status = connection.getResponseCode();
                if (status == 301 || status == 302 || status == 303 || status == 307 || status == 308) {
                    String location = connection.getHeaderField("Location");
                    if (location == null) {
                        throw new Failure("transferit.unavailable");
                    }
                    url = target.resolve(location).toString();
                    continue;
                }
                checkHttp(status);
                String type = connection.getContentType();
                String disposition = connection.getHeaderField("Content-Disposition");
                if (type != null && type.toLowerCase(Locale.ROOT).startsWith("text/html")
                        && (disposition == null || !disposition.toLowerCase(Locale.ROOT).startsWith("attachment"))) {
                    throw new Failure("transferit.unavailable");
                }
                handedOff = true;
                return connection;
            } finally {
                if (!handedOff) {
                    connection.disconnect();
                }
            }
        }
        throw new Failure("transferit.unavailable");
    }

    private static boolean isStorage(URI uri) {
        if (uri == null || !"https".equalsIgnoreCase(uri.getScheme()) || uri.getRawUserInfo() != null
                || (uri.getPort() != -1 && uri.getPort() != 443) || uri.getHost() == null) {
            return false;
        }
        String host = uri.getHost().toLowerCase(Locale.ROOT);
        return host.endsWith(".mega.co.nz") || host.endsWith(".mega.nz") || host.endsWith(".transfer.it");
    }

    private HttpURLConnection open(URL url, String share) throws IOException {
        HttpURLConnection connection = transport.open(url);
        connection.setInstanceFollowRedirects(false);
        connection.setConnectTimeout(12000);
        connection.setReadTimeout(15000);
        connection.setRequestProperty("Origin", SITE);
        connection.setRequestProperty("Referer", share);
        connection.setRequestProperty("Accept-Encoding", "identity");
        return connection;
    }

    private JsonNode call(String share, String query, ObjectNode request) throws IOException {
        URL url = new URL(API + "?id=" + SEQUENCE.incrementAndGet() + "&domain=transferit&v=3" + query);
        HttpURLConnection connection = open(url, share);
        try {
            connection.setRequestMethod("POST");
            connection.setDoOutput(true);
            connection.setRequestProperty("Content-Type", "application/json");
            try (OutputStream output = connection.getOutputStream()) {
                JSON.writeValue(output, JSON.createArrayNode().add(request));
            }
            checkHttp(connection.getResponseCode());
            try (InputStream input = connection.getInputStream()) {
                JsonNode json = JSON.readTree(input);
                if (json == null || (json.isArray() && json.size() != 1)) {
                    throw new Failure("transferit.metadata");
                }
                JsonNode result = json.isArray() ? json.get(0) : json;
                if (result.isIntegralNumber() && result.asInt() < 0) {
                    switch (result.asInt()) {
                        case -14:
                            throw new Failure("transferit.password");
                        case -3:
                        case -4:
                            throw new Failure("transferit.rate_limit");
                        default:
                            throw new Failure("transferit.unavailable");
                    }
                }
                return result;
            }
        } finally {
            connection.disconnect();
        }
    }

    private static void checkHttp(int status) throws IOException {
        if (status == 429) {
            throw new Failure("transferit.rate_limit");
        }
        if (status != 200) {
            throw new Failure("transferit.unavailable");
        }
    }

    private static String passwordToken(String handle, char[] password) throws IOException {
        try {
            byte[] raw = MiscTools.UrlBASE642Bin(handle);
            int suffix = 0;
            if (handle.length() > 12) {
                raw = MiscTools.UrlBASE642Bin(new String(raw, StandardCharsets.US_ASCII));
                suffix = 1;
            }
            if (raw.length < 6 + suffix) {
                throw new Failure("transferit.metadata");
            }
            byte[] salt = new byte[18];
            for (int offset = 0; offset < salt.length; offset += 6) {
                System.arraycopy(raw, raw.length - 6 - suffix, salt, offset, 6);
            }
            return MiscTools.Bin2UrlBASE64(CryptTools.PBKDF2HMACSHA256(new String(password).trim(), salt, 100000, 256));
        } catch (GeneralSecurityException | IllegalArgumentException ex) {
            throw new Failure("transferit.metadata");
        }
    }
}
