package com.tonikelope.megabasterd;

import java.nio.file.Path;

/** File metadata resolved before an HTTP download is approved. */
final class HttpDownloadFile {
    final String url;
    final Path relativePath;
    final long size;
    final String integrityKey;

    HttpDownloadFile(String url, Path relativePath, long size, String integrityKey) {
        this.url = url;
        this.relativePath = relativePath;
        this.size = size;
        this.integrityKey = integrityKey;
    }
}
