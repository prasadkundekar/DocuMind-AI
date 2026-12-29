package com.documind.processing;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.documind.document.DocumentStorage;
import java.io.ByteArrayInputStream;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

class ProcessingWorkerTest {
    private final ExecutorService workers = Executors.newSingleThreadExecutor();
    private final ScheduledExecutorService heartbeats = Executors.newSingleThreadScheduledExecutor();
    private final ScheduledExecutorService expiryGuards = Executors.newSingleThreadScheduledExecutor();
    private final ScheduledExecutorService reaper = Executors.newSingleThreadScheduledExecutor();

    @AfterEach
    void tearDown() {
        workers.shutdownNow();
        heartbeats.shutdownNow();
        expiryGuards.shutdownNow();
        reaper.shutdownNow();
    }

    @Test
    void localExpiryGuardCancelsHttpEvenWhenHeartbeatNeverReturns() {
        ProcessingJobService jobService = mock(ProcessingJobService.class);
        DocumentStorage storage = mock(DocumentStorage.class);
        AiDocumentProcessingClient aiClient = mock(AiDocumentProcessingClient.class);

        // Short lease guard (120ms) with slow heartbeat (10s) proves expiry guard is independent!
        ProcessingProperties props = new ProcessingProperties(
                false, Duration.ofMillis(50), Duration.ofSeconds(10), Duration.ofMillis(200),
                Duration.ofSeconds(10), Duration.ofMillis(80), 1, Duration.ofSeconds(2));
        AiServiceProcessingProperties aiProps = new AiServiceProcessingProperties(
                "http://127.0.0.1:8000", "x".repeat(32), Duration.ofSeconds(2), Duration.ofSeconds(10), 65_536);

        CompletableFuture<HttpResponse<String>> neverCompletes = new CompletableFuture<>();
        when(storage.open(anyString())).thenReturn(new ByteArrayInputStream(new byte[] {1}));
        when(aiClient.sendProcessRequest(any())).thenReturn(neverCompletes);
        when(aiClient.interpretException(any())).thenReturn(new AiProcessingResult.Cancelled());

        ProcessingWorker worker = new ProcessingWorker(
                jobService, storage, aiClient, props, aiProps, workers, heartbeats, expiryGuards, reaper);
        ProcessingJobService.ClaimedJob job = new ProcessingJobService.ClaimedJob(
                UUID.randomUUID(), UUID.randomUUID(), UUID.randomUUID(), "a.txt", "text/plain",
                1, "a".repeat(64), "k/a.txt", 1, 3, 1L, UUID.randomUUID(), System.nanoTime());

        worker.executeJob(job);

        assertThat(neverCompletes.isCancelled()).isTrue();
        verify(jobService, never()).completeJob(any(), any());
        verify(jobService, never()).recordRetryableFailure(any(), anyString(), anyString());
        verify(jobService, never()).recordNonRetryableFailure(any(), anyString(), anyString(), any());
    }

    @Test
    void staleFenceResultNeverUpdatesDocumentOrRetries() {
        ProcessingJobService jobService = mock(ProcessingJobService.class);
        DocumentStorage storage = mock(DocumentStorage.class);
        AiDocumentProcessingClient aiClient = mock(AiDocumentProcessingClient.class);

        ProcessingProperties props = new ProcessingProperties(
                false, Duration.ofSeconds(2), Duration.ofSeconds(15), Duration.ofSeconds(120),
                Duration.ofSeconds(30), Duration.ofSeconds(10), 1, Duration.ofSeconds(2));
        AiServiceProcessingProperties aiProps = new AiServiceProcessingProperties(
                "http://127.0.0.1:8000", "x".repeat(32), Duration.ofSeconds(2), Duration.ofSeconds(10), 65_536);

        @SuppressWarnings("unchecked")
        HttpResponse<String> resp = mock(HttpResponse.class);
        when(aiClient.sendProcessRequest(any())).thenReturn(CompletableFuture.completedFuture(resp));
        when(aiClient.interpretResponse(any(), eq(resp)))
                .thenReturn(new AiProcessingResult.Failure(
                        AiProcessingResult.FailureCategory.STALE_FENCE, 409, "STALE_FENCING_TOKEN"));

        ProcessingWorker worker = new ProcessingWorker(
                jobService, storage, aiClient, props, aiProps, workers, heartbeats, expiryGuards, reaper);
        ProcessingJobService.ClaimedJob job = new ProcessingJobService.ClaimedJob(
                UUID.randomUUID(), UUID.randomUUID(), UUID.randomUUID(), "a.txt", "text/plain",
                1, "a".repeat(64), "k/a.txt", 1, 3, 1L, UUID.randomUUID(), System.nanoTime());

        worker.executeJob(job);

        verify(jobService, never()).completeJob(any(), any());
        verify(jobService, never()).recordRetryableFailure(any(), anyString(), anyString());
        verify(jobService, never()).recordNonRetryableFailure(any(), anyString(), anyString(), any());
    }
}

