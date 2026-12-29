package com.documind.processing;

import java.io.IOException;
import java.io.InputStream;
import java.net.http.HttpRequest;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.Flow;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.Supplier;

/**
 * Non-buffering JDK 21 {@link HttpRequest.BodyPublisher} streaming multipart/form-data directly
 * from an {@link InputStream} in 64 KiB chunks with exact precomputed {@code Content-Length}.
 * Closes the underlying stream cleanly on completion, error, or subscription cancellation.
 */
public final class MultipartBodyPublisher implements HttpRequest.BodyPublisher {
    static final int CHUNK_SIZE_BYTES = 64 * 1024;
    private static final String CRLF = "\r\n";

    private final byte[] prefixBytes;
    private final byte[] suffixBytes;
    private final long fileSizeBytes;
    private final Supplier<InputStream> fileStreamSupplier;
    private final String contentType;

    public MultipartBodyPublisher(
            String boundary,
            Map<String, String> formFields,
            String fileFieldName,
            String filename,
            String fileMediaType,
            long fileSizeBytes,
            Supplier<InputStream> fileStreamSupplier) {
        if (boundary == null || boundary.isBlank()) {
            throw new IllegalArgumentException("Multipart boundary must not be blank.");
        }
        if (fileSizeBytes < 0) {
            throw new IllegalArgumentException("fileSizeBytes must not be negative.");
        }
        Objects.requireNonNull(fileStreamSupplier, "fileStreamSupplier must not be null");
        String safeFilename = sanitizeHeaderValue(filename);
        String safeMediaType = sanitizeHeaderValue(fileMediaType);
        String safeFieldName = sanitizeHeaderValue(fileFieldName);

        StringBuilder prefix = new StringBuilder();
        for (Map.Entry<String, String> entry : formFields.entrySet()) {
            prefix.append("--").append(boundary).append(CRLF)
                    .append("Content-Disposition: form-data; name=\"")
                    .append(sanitizeHeaderValue(entry.getKey())).append('"').append(CRLF)
                    .append(CRLF)
                    .append(entry.getValue()).append(CRLF);
        }
        prefix.append("--").append(boundary).append(CRLF)
                .append("Content-Disposition: form-data; name=\"").append(safeFieldName)
                .append("\"; filename=\"").append(safeFilename).append('"').append(CRLF)
                .append("Content-Type: ").append(safeMediaType).append(CRLF)
                .append(CRLF);

        this.prefixBytes = prefix.toString().getBytes(StandardCharsets.UTF_8);
        this.suffixBytes = (CRLF + "--" + boundary + "--" + CRLF).getBytes(StandardCharsets.UTF_8);
        this.fileSizeBytes = fileSizeBytes;
        this.fileStreamSupplier = fileStreamSupplier;
        this.contentType = "multipart/form-data; boundary=" + boundary;
    }

    public String contentType() {
        return contentType;
    }

    @Override
    public long contentLength() {
        return prefixBytes.length + fileSizeBytes + suffixBytes.length;
    }

    @Override
    public void subscribe(Flow.Subscriber<? super ByteBuffer> subscriber) {
        Objects.requireNonNull(subscriber, "subscriber must not be null");
        StreamingSubscription subscription = new StreamingSubscription(subscriber);
        subscriber.onSubscribe(subscription);
    }

    private static String sanitizeHeaderValue(String value) {
        if (value == null) {
            return "";
        }
        return value.replace('\r', ' ').replace('\n', ' ').replace('"', '_').replace('\\', '_');
    }

    private final class StreamingSubscription implements Flow.Subscription {
        private static final int STAGE_PREFIX = 0;
        private static final int STAGE_FILE = 1;
        private static final int STAGE_SUFFIX = 2;
        private static final int STAGE_DONE = 3;

        private final Flow.Subscriber<? super ByteBuffer> subscriber;
        private final AtomicLong demand = new AtomicLong();
        private final AtomicBoolean cancelled = new AtomicBoolean();
        private final AtomicBoolean terminated = new AtomicBoolean();
        private final AtomicBoolean emitting = new AtomicBoolean();

        private int stage = STAGE_PREFIX;
        private InputStream stream;
        private long fileBytesEmitted;

        StreamingSubscription(Flow.Subscriber<? super ByteBuffer> subscriber) {
            this.subscriber = subscriber;
        }

        @Override
        public void request(long n) {
            if (n <= 0) {
                fail(new IllegalArgumentException("Demand must be positive."));
                return;
            }
            addDemand(n);
            drain();
        }

        @Override
        public void cancel() {
            if (cancelled.compareAndSet(false, true)) {
                closeStreamQuietly();
            }
        }

        private void addDemand(long n) {
            demand.updateAndGet(cur -> {
                long sum = cur + n;
                return sum < 0 ? Long.MAX_VALUE : sum;
            });
        }

        private void drain() {
            if (!emitting.compareAndSet(false, true)) {
                return;
            }
            try {
                while (!cancelled.get() && !terminated.get() && demand.get() > 0) {
                    ByteBuffer next = nextChunk();
                    if (next == null) {
                        if (stage == STAGE_DONE) {
                            complete();
                        }
                        return;
                    }
                    demand.decrementAndGet();
                    subscriber.onNext(next);
                }
            } catch (Throwable ex) {
                fail(ex);
            } finally {
                emitting.set(false);
                if (!cancelled.get() && !terminated.get() && demand.get() > 0) {
                    drain();
                }
            }
        }

        private ByteBuffer nextChunk() throws IOException {
            while (stage != STAGE_DONE) {
                if (stage == STAGE_PREFIX) {
                    stage = STAGE_FILE;
                    if (prefixBytes.length > 0) {
                        return ByteBuffer.wrap(prefixBytes);
                    }
                } else if (stage == STAGE_FILE) {
                    if (stream == null) {
                        stream = Objects.requireNonNull(
                                fileStreamSupplier.get(), "fileStreamSupplier returned null stream");
                    }
                    byte[] buffer = new byte[CHUNK_SIZE_BYTES];
                    int read = stream.read(buffer);
                    if (read == -1) {
                        closeStreamQuietly();
                        if (fileBytesEmitted != fileSizeBytes) {
                            throw new IOException(
                                    "Stream length mismatch: expected " + fileSizeBytes + " bytes, read " + fileBytesEmitted);
                        }
                        stage = STAGE_SUFFIX;
                    } else if (read > 0) {
                        fileBytesEmitted += read;
                        if (fileBytesEmitted > fileSizeBytes) {
                            closeStreamQuietly();
                            throw new IOException("Stream exceeded declared fileSizeBytes=" + fileSizeBytes);
                        }
                        return ByteBuffer.wrap(buffer, 0, read);
                    }
                } else if (stage == STAGE_SUFFIX) {
                    stage = STAGE_DONE;
                    if (suffixBytes.length > 0) {
                        return ByteBuffer.wrap(suffixBytes);
                    }
                }
            }
            return null;
        }

        private void complete() {
            closeStreamQuietly();
            if (terminated.compareAndSet(false, true)) {
                subscriber.onComplete();
            }
        }

        private void fail(Throwable error) {
            closeStreamQuietly();
            if (terminated.compareAndSet(false, true)) {
                subscriber.onError(error);
            }
        }

        private void closeStreamQuietly() {
            InputStream toClose = stream;
            stream = null;
            if (toClose != null) {
                try {
                    toClose.close();
                } catch (IOException ignored) {
                    // Best-effort stream cleanup after completion, error, or cancellation.
                }
            }
        }
    }

    /** Convenience helper for testing or simple ordered emission checks. */
    static List<String> requiredFieldNames() {
        return List.of(
                "document_id",
                "owner_id",
                "filename",
                "media_type",
                "sha256",
                "fencing_token",
                "lease_token");
    }
}

