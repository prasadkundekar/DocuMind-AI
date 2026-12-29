package com.documind.processing;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Flow;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.Test;

class MultipartBodyPublisherTest {
    @Test
    void streamsMultiChunkFileWithExactContentLengthAndClosesStream() throws Exception {
        byte[] payload = new byte[(MultipartBodyPublisher.CHUNK_SIZE_BYTES * 2) + 123];
        for (int i = 0; i < payload.length; i++) {
            payload[i] = (byte) (i % 127);
        }
        AtomicBoolean closed = new AtomicBoolean();
        Map<String, String> fields = new LinkedHashMap<>();
        fields.put("document_id", "doc-1");
        fields.put("fencing_token", "42");

        MultipartBodyPublisher publisher = new MultipartBodyPublisher(
                "TestBoundary",
                fields,
                "file",
                "bad\"name\r\n.txt",
                "text/plain",
                payload.length,
                () -> new ByteArrayInputStream(payload) {
                    @Override
                    public void close() throws IOException {
                        closed.set(true);
                        super.close();
                    }
                });

        ByteArrayOutputStream collected = new ByteArrayOutputStream();
        CountDownLatch done = new CountDownLatch(1);
        AtomicReference<Throwable> error = new AtomicReference<>();

        publisher.subscribe(new Flow.Subscriber<>() {
            @Override
            public void onSubscribe(Flow.Subscription s) {
                s.request(Long.MAX_VALUE);
            }

            @Override
            public void onNext(ByteBuffer item) {
                byte[] b = new byte[item.remaining()];
                item.get(b);
                collected.write(b, 0, b.length);
            }

            @Override
            public void onError(Throwable t) {
                error.set(t);
                done.countDown();
            }

            @Override
            public void onComplete() {
                done.countDown();
            }
        });

        assertThat(done.await(5, TimeUnit.SECONDS)).isTrue();
        assertThat(error.get()).isNull();
        assertThat(closed.get()).isTrue();
        assertThat(collected.size()).isEqualTo(publisher.contentLength());
        String asText = collected.toString(StandardCharsets.ISO_8859_1);
        assertThat(asText).contains("name=\"document_id\"").contains("doc-1");
        assertThat(asText).contains("filename=\"bad_name  .txt\"");
    }

    @Test
    void closesStreamOnCancellation() {
        AtomicBoolean closed = new AtomicBoolean();
        byte[] payload = new byte[MultipartBodyPublisher.CHUNK_SIZE_BYTES * 3];
        MultipartBodyPublisher publisher = new MultipartBodyPublisher(
                "B",
                Map.of("document_id", "1"),
                "file",
                "a.txt",
                "text/plain",
                payload.length,
                () -> new InputStream() {
                    int pos = 0;

                    @Override
                    public int read() {
                        return pos < payload.length ? payload[pos++] : -1;
                    }

                    @Override
                    public void close() {
                        closed.set(true);
                    }
                });

        publisher.subscribe(new Flow.Subscriber<>() {
            Flow.Subscription sub;
            int count;

            @Override
            public void onSubscribe(Flow.Subscription s) {
                this.sub = s;
                s.request(2);
            }

            @Override
            public void onNext(ByteBuffer item) {
                if (++count == 2) {
                    sub.cancel();
                }
            }

            @Override
            public void onError(Throwable t) {}

            @Override
            public void onComplete() {}
        });

        assertThat(closed.get()).isTrue();
    }
}

