package com.tonikelope.megabasterd;

import java.io.IOException;
import java.io.InputStream;
import java.io.InterruptedIOException;
import java.net.HttpURLConnection;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.Callable;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorCompletionService;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.LongConsumer;

final class GoFileRanges {
    private static final long MIN_BYTES_PER_SLOT = 16L * 1024 * 1024;

    private static final class UnsupportedRange extends IOException {
    }

    private GoFileRanges() {
    }

    static int slotsFor(long size, int configuredSlots) {
        return (int) Math.max(1, Math.min(Math.min(configuredSlots, Transference.MAX_WORKERS), size / MIN_BYTES_PER_SLOT));
    }

    static boolean transfer(GoFileClient client, HttpDownloadFile entry, Path temporary, int slots,
            StreamThrottlerSupervisor throttle, HttpFileTransfer.Gate gate, LongConsumer progress) throws IOException {
        int count = slotsFor(entry.size, slots);
        if (count < 2) {
            return false;
        }

        HttpFileTransfer.checkGate(gate);
        String etag;
        HttpURLConnection probe = client.openRange(entry.url, 0, 0, null);
        try {
            requireRange(probe, 0, 0, entry.size);
            String validator = probe.getHeaderField("ETag");
            etag = validator != null && validator.startsWith("\"") && validator.endsWith("\"") ? validator : null;
            if (etag == null && entry.integrityKey.isEmpty()) {
                return false;
            }
        } catch (UnsupportedRange ex) {
            return false;
        } finally {
            probe.disconnect();
        }

        AtomicReference<IOException> failure = new AtomicReference<>();
        long[] transferred = {0};
        LongConsumer addProgress = bytes -> {
            synchronized (transferred) {
                transferred[0] += bytes;
                progress.accept(transferred[0]);
            }
        };
        List<Callable<Void>> tasks = new ArrayList<>(count);
        long partSize = entry.size / count;
        for (int part = 0; part < count; part++) {
            long start = part * partSize;
            long end = part == count - 1 ? entry.size - 1 : start + partSize - 1;
            tasks.add(() -> {
                try {
                    fetchPart(client, entry, temporary, throttle, gate, failure, addProgress, etag, start, end);
                } catch (IOException ex) {
                    boolean interrupted = ex instanceof InterruptedIOException || Thread.currentThread().isInterrupted();
                    failure.updateAndGet(first -> first == null
                            || (first instanceof UnsupportedRange && !interrupted)
                            ? ex : first);
                }
                return null;
            });
        }

        ExecutorService workers = Executors.newFixedThreadPool(count);
        ExecutorCompletionService<Void> completed = new ExecutorCompletionService<>(workers);
        try {
            for (Callable<Void> task : tasks) {
                completed.submit(task);
            }
            for (int i = 0; i < count && failure.get() == null; i++) {
                completed.take().get();
            }
        } catch (InterruptedException ex) {
            Thread.currentThread().interrupt();
            throw new InterruptedIOException();
        } catch (ExecutionException ex) {
            throw new IOException("GoFile range worker failed", ex.getCause());
        } finally {
            stopWorkers(workers);
        }

        IOException error = failure.get();
        if (error instanceof UnsupportedRange) {
            progress.accept(0);
            return false;
        }
        if (error != null) {
            throw error;
        }
        return true;
    }

    private static void fetchPart(GoFileClient client, HttpDownloadFile entry, Path temporary,
            StreamThrottlerSupervisor throttle, HttpFileTransfer.Gate gate, AtomicReference<IOException> failure,
            LongConsumer progress, String etag, long start, long end) throws IOException {
        HttpFileTransfer.Gate active = () -> failure.get() == null && gate.continueTransfer();
        HttpFileTransfer.checkGate(active);
        HttpURLConnection connection = client.openRange(entry.url, start, end, etag);
        try {
            requireRange(connection, start, end, entry.size);
            String returnedTag = connection.getHeaderField("ETag");
            if (etag != null && returnedTag != null && !etag.equals(returnedTag)) {
                throw new UnsupportedRange();
            }
            try (InputStream source = connection.getInputStream();
                    InputStream in = throttle == null ? source : new ThrottledInputStream(source, throttle);
                    FileChannel file = FileChannel.open(temporary, StandardOpenOption.WRITE)) {
                byte[] buffer = new byte[64 * 1024];
                long position = start;
                while (position <= end) {
                    HttpFileTransfer.checkGate(active);
                    int read = in.read(buffer, 0, (int) Math.min(buffer.length, end - position + 1));
                    if (read < 0) {
                        throw new GoFileClient.Failure("gofile.size_changed");
                    }
                    ByteBuffer bytes = ByteBuffer.wrap(buffer, 0, read);
                    while (bytes.hasRemaining()) {
                        position += file.write(bytes, position);
                    }
                    progress.accept(read);
                }
                if (in.read() != -1) {
                    throw new UnsupportedRange();
                }
            }
        } finally {
            connection.disconnect();
        }
    }

    private static void requireRange(HttpURLConnection connection, long start, long end, long size) throws IOException {
        int status = connection.getResponseCode();
        if (status == 200 || status == 400 || status == 405 || status == 412 || status == 416 || status == 501) {
            throw new UnsupportedRange();
        }
        GoFileClient.requireFileResponse(connection, 206);
        long bytes = connection.getContentLengthLong();
        String encoding = connection.getHeaderField("Content-Encoding");
        if (!("bytes " + start + "-" + end + "/" + size).equals(connection.getHeaderField("Content-Range"))
                || (bytes >= 0 && bytes != end - start + 1)
                || (encoding != null && !"identity".equalsIgnoreCase(encoding))) {
            throw new UnsupportedRange();
        }
    }

    private static void stopWorkers(ExecutorService workers) {
        workers.shutdownNow();
        boolean interrupted = Thread.interrupted();
        try {
            while (!workers.isTerminated()) {
                try {
                    workers.awaitTermination(1, TimeUnit.SECONDS);
                } catch (InterruptedException ex) {
                    interrupted = true;
                }
            }
        } finally {
            if (interrupted) {
                Thread.currentThread().interrupt();
            }
        }
    }
}
