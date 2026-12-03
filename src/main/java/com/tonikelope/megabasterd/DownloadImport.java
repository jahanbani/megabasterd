package com.tonikelope.megabasterd;

import java.io.UnsupportedEncodingException;
import java.io.IOException;
import java.net.URI;
import java.net.URISyntaxException;
import java.net.URLDecoder;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.function.BiFunction;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/** The input and decisions displayed before a download batch is confirmed. */
final class DownloadImport {
    private static final Pattern URL = Pattern.compile(
            "(?i)(?:https?://|mega://|(?:moz|chrome)-extension://|(?<![\\w.@-])"
            + "(?:www\\.)?(?:mega(?:\\.co)?\\.nz|gofile\\.io|transfer\\.it)/)[^\\s<>\"'\\[\\]{}]+");
    private static final Pattern MEGA = Pattern.compile("(?i)https?://(?:www\\.)?mega(?:\\.co)?\\.nz(?=/|$)");
    private static final Pattern SHARE_HOST_WITHOUT_SCHEME = Pattern.compile(
            "(?i)(?:www\\.)?(?:mega(?:\\.co)?\\.nz|gofile\\.io|transfer\\.it)/");
    private static final String ID = "[A-Za-z0-9_-]+";
    private static final String KEY = ID + "={0,2}";
    private static final Pattern MEGA_SHARE = Pattern.compile("/#(?:!" + ID + "!" + KEY
            + "|F!" + ID + "(?:@" + ID + ")?!" + KEY + "|F\\*" + ID + "!" + ID + "!" + KEY
            + "|N!" + ID + "!" + KEY + "###n=" + ID + ")");
    private static final Pattern WRAPPED = Pattern.compile("mega://e(?:nc\\d*|lc)\\?[A-Za-z0-9_,=-]+");
    private static final Pattern LEGACY_CRYPTER = Pattern.compile("https?://[^/]+/(?:[^!]*!)" + ID + "!" + KEY);
    private static final Pattern MODERN_SHARE = Pattern.compile("/(?:file|folder)/" + ID + "#" + KEY
            + "(?:/(?:file|folder)/" + ID + ")?");
    private static final String QUEUE = "import.status.ready";
    private static final String EXTERNAL = "import.status.external";
    private static final String GOFILE = "import.status.gofile";
    private static final String TRANSFER_IT = "import.status.transferit";
    private static final String PROTECTED = "import.status.protected";

    static final class Row {
        final int line;
        final String link;
        final String status;
        final String detail;

        Row(int line, String link, String status) {
            this(line, link, status, link);
        }

        Row(int line, String link, String status, String detail) {
            this.line = line;
            this.link = link;
            this.status = status;
            this.detail = detail;
        }

        boolean ready() {
            return QUEUE.equals(status);
        }
    }

    final List<Row> rows;
    final Set<String> ready;
    final Set<String> external;
    final Set<String> found;
    final List<HttpDownloadFile> httpDownloads;

    private DownloadImport(List<Row> rows, Set<String> ready, Set<String> external, Set<String> found,
            List<HttpDownloadFile> httpDownloads) {
        this.rows = Collections.unmodifiableList(rows);
        this.ready = Collections.unmodifiableSet(ready);
        this.external = Collections.unmodifiableSet(external);
        this.found = Collections.unmodifiableSet(found);
        this.httpDownloads = Collections.unmodifiableList(httpDownloads);
    }

    boolean hasHostedDownloads() {
        return rows.stream().anyMatch(row -> GOFILE.equals(row.status) || TRANSFER_IT.equals(row.status));
    }

    boolean needsGoFileToken() {
        return rows.stream().anyMatch(row -> GOFILE.equals(row.status) && GoFileClient.isShare(row.link));
    }

    int readyCount() {
        return ready.size() + httpDownloads.size();
    }

    private interface Resolver {
        List<HttpDownloadFile> resolve(String link, char[] password) throws IOException;
    }

    DownloadImport resolveHosted(Path destination, GoFileClient goFile, TransferItClient transferIt,
            BiFunction<String, String, char[]> askPassword) {
        List<Row> resolved = new ArrayList<>();
        List<HttpDownloadFile> downloads = new ArrayList<>();
        Set<String> remainingExternal = new LinkedHashSet<>(external);
        Set<String> urls = new LinkedHashSet<>();
        Set<Path> paths = new LinkedHashSet<>();
        for (Row row : rows) {
            if (Thread.currentThread().isInterrupted()) {
                break;
            }
            boolean isTransferIt = TRANSFER_IT.equals(row.status);
            if (!GOFILE.equals(row.status) && !isTransferIt) {
                resolved.add(row);
                continue;
            }
            try {
                List<HttpDownloadFile> files = resolveShare(row.link, isTransferIt ? transferIt::resolve : goFile::resolve,
                        isTransferIt ? "transferit.password" : "gofile.share_password", askPassword);
                remainingExternal.remove(row.link);
                for (HttpDownloadFile file : files) {
                    Path target = destination.resolve(file.relativePath);
                    String status = QUEUE;
                    if (urls.contains(file.url) || paths.contains(target)) {
                        status = "import.status.duplicate";
                    } else if (Files.exists(target, LinkOption.NOFOLLOW_LINKS)) {
                        status = "gofile.exists";
                    } else {
                        downloads.add(file);
                        urls.add(file.url);
                        paths.add(target);
                    }
                    resolved.add(new Row(row.line, target.toString(), status,
                            target + "\n" + row.link + "\n" + MiscTools.formatBytes(file.size)));
                }
            } catch (GoFileClient.Failure ex) {
                resolved.add(new Row(row.line, row.link, ex.messageKey));
            } catch (TransferItClient.Failure ex) {
                resolved.add(new Row(row.line, row.link, ex.messageKey));
            } catch (IOException ex) {
                resolved.add(new Row(row.line, row.link, isTransferIt ? "transferit.network_error" : "gofile.network_error"));
            }
        }
        return new DownloadImport(resolved, ready, remainingExternal, found, downloads);
    }

    private static List<HttpDownloadFile> resolveShare(String link, Resolver resolver, String passwordKey,
            BiFunction<String, String, char[]> askPassword) throws IOException {
        try {
            return resolver.resolve(link, null);
        } catch (GoFileClient.Failure | TransferItClient.Failure ex) {
            if (!passwordKey.equals(ex.getMessage())) {
                throw ex;
            }
            char[] password = askPassword.apply(link, passwordKey);
            if (password == null) {
                throw ex;
            }
            try {
                return resolver.resolve(link, password);
            } finally {
                Arrays.fill(password, '\0');
            }
        }
    }

    static DownloadImport parse(String text) {
        List<Row> rows = new ArrayList<>();
        Set<String> ready = new LinkedHashSet<>();
        Set<String> external = new LinkedHashSet<>();
        Set<String> found = new LinkedHashSet<>();
        String[] lines = text.split("\\R");
        for (int i = 0; i < lines.length; i++) {
            String original = lines[i].trim();
            if (original.isEmpty()) {
                continue;
            }
            List<String> candidates = new ArrayList<>();
            Matcher urls = URL.matcher(original);
            int end = 0;
            while (urls.find()) {
                addEncoded(candidates, original.substring(end, urls.start()));
                candidates.add(urls.group());
                end = urls.end();
            }
            addEncoded(candidates, original.substring(end));
            if (candidates.isEmpty()) {
                rows.add(new Row(i + 1, original, "import.status.no_link"));
                continue;
            }

            for (String candidate : candidates) {
                Row row = classify(i + 1, candidate);
                boolean externalLink = EXTERNAL.equals(row.status) || GOFILE.equals(row.status) || TRANSFER_IT.equals(row.status);
                if (row.ready() || externalLink || PROTECTED.equals(row.status)) {
                    if (!found.add(row.link)) {
                        row = new Row(row.line, row.link, "import.status.duplicate");
                    } else if (row.ready()) {
                        ready.add(row.link);
                    } else if (externalLink) {
                        external.add(row.link);
                    }
                }
                rows.add(row);
            }
        }
        return new DownloadImport(rows, ready, external, found, Collections.emptyList());
    }

    private static void addEncoded(List<String> candidates, String text) {
        if (text.trim().isEmpty()) {
            return;
        }
        String decoded = MiscTools.extractMegaLinksFromString(text);
        if (!decoded.isEmpty()) {
            Collections.addAll(candidates, decoded.split("\\R"));
        }
    }

    private static Row classify(int line, String raw) {
        String link = raw.replaceFirst("[),.;]+$", "");
        String lower = link.toLowerCase(Locale.ROOT);
        if (SHARE_HOST_WITHOUT_SCHEME.matcher(link).lookingAt()) {
            link = "https://" + link;
        } else if (lower.startsWith("mega://#") || lower.startsWith("mega:///")) {
            link = "https://mega.nz/" + link.substring(7).replaceFirst("^/", "");
        } else if (lower.startsWith("chrome-extension://") || lower.startsWith("moz-extension://")) {
            if (link.indexOf('#') < 0) {
                return new Row(line, raw, "import.status.invalid");
            }
            link = MiscTools.extensionURL2NormalLink(link);
        }

        Matcher mega = MEGA.matcher(link);
        if (mega.lookingAt()) {
            try {
                String path = URLDecoder.decode(link.substring(mega.end()), "UTF-8").replaceFirst("\\?.*$", "");
                if (path.matches("/#P!" + KEY)) {
                    return new Row(line, "https://mega.nz" + path, PROTECTED);
                }
                if (MODERN_SHARE.matcher(path).matches()) {
                    String normalized = MiscTools.newMegaLinks2Legacy("https://mega.nz" + path).trim();
                    if (MEGA_SHARE.matcher(normalized.substring("https://mega.nz".length())).matches()) {
                        return new Row(line, normalized, QUEUE);
                    }
                }
                if (MEGA_SHARE.matcher(path).matches()) {
                    return new Row(line, "https://mega.nz" + path, QUEUE);
                }
            } catch (IllegalArgumentException | UnsupportedEncodingException ex) {
                // Invalid percent escape.
            }
            return new Row(line, raw, "import.status.invalid_mega");
        }
        if (WRAPPED.matcher(link).matches()) {
            return new Row(line, link, QUEUE);
        }
        try {
            URI uri = new URI(link);
            if (uri.getHost() != null
                    && ("https".equalsIgnoreCase(uri.getScheme()) || "http".equalsIgnoreCase(uri.getScheme()))) {
                String host = uri.getHost().toLowerCase(Locale.ROOT);
                if (host.equals("gofile.io") || host.endsWith(".gofile.io")) {
                    String secure = "https" + link.substring(link.indexOf(':'));
                    return new Row(line, secure, GoFileClient.isShare(secure) || GoFileClient.isDownloadUrl(secure)
                            ? GOFILE : EXTERNAL);
                }
                String transfer = TransferItClient.shareUrl(link);
                if (transfer != null) {
                    return new Row(line, transfer, TRANSFER_IT);
                }
                if (LEGACY_CRYPTER.matcher(link).matches()) {
                    return new Row(line, link, QUEUE);
                }
                return new Row(line, link, EXTERNAL);
            }
        } catch (URISyntaxException ex) {
            // Malformed URL.
        }
        return new Row(line, raw, "import.status.invalid");
    }
}
