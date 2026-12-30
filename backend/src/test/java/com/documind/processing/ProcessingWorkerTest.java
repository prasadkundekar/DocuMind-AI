package com.documind.processing;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.documind.collection.CollectionRepository;
import com.documind.document.DocumentEntity;
import com.documind.document.DocumentRepository;
import com.documind.document.DocumentStatus;
import com.documind.document.DocumentStorage;
import com.documind.document.StorageException;
import java.io.ByteArrayInputStream;
import java.lang.reflect.Field;
import java.net.http.HttpResponse;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.transaction.support.TransactionOperations;

class ProcessingWorkerTest {
    private static final Instant T0 = Instant.parse("2026-12-30T01:00:00Z");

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
        ProcessingJobService.ClaimedJob job = sampleClaimedJob();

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

        ProcessingProperties props = standardProps();
        AiServiceProcessingProperties aiProps = standardAiProps();

        @SuppressWarnings("unchecked")
        HttpResponse<String> resp = mock(HttpResponse.class);
        when(aiClient.sendProcessRequest(any())).thenReturn(CompletableFuture.completedFuture(resp));
        when(aiClient.interpretResponse(any(), eq(resp)))
                .thenReturn(new AiProcessingResult.Failure(
                        AiProcessingResult.FailureCategory.STALE_FENCE, 409, "STALE_FENCING_TOKEN"));

        ProcessingWorker worker = new ProcessingWorker(
                jobService, storage, aiClient, props, aiProps, workers, heartbeats, expiryGuards, reaper);
        worker.executeJob(sampleClaimedJob());

        verify(jobService, never()).completeJob(any(), any());
        verify(jobService, never()).recordRetryableFailure(any(), anyString(), anyString());
        verify(jobService, never()).recordNonRetryableFailure(any(), anyString(), anyString(), any());
    }

    @Test
    void storageFailureWithValidLeasePersistsStorageErrorThroughFinishedGuard() throws Exception {
        ProcessingJobRepository jobRepo = mock(ProcessingJobRepository.class);
        DocumentRepository docRepo = mock(DocumentRepository.class);
        CollectionRepository colRepo = mock(CollectionRepository.class);
        DocumentStorage storage = mock(DocumentStorage.class);
        AiDocumentProcessingClient aiClient = mock(AiDocumentProcessingClient.class);

        ProcessingProperties props = standardProps();
        ProcessingJobService realService = new ProcessingJobService(
                jobRepo, docRepo, colRepo, TransactionOperations.withoutTransaction(),
                props, Clock.fixed(T0, ZoneOffset.UTC), System::nanoTime);

        ProcessingJobService.ClaimedJob job = sampleClaimedJob();
        DocumentEntity doc = processingDoc(job.documentId(), job.ownerId());
        when(docRepo.findByIdAndOwnerIdForUpdate(job.documentId(), job.ownerId())).thenReturn(Optional.of(doc));
        when(jobRepo.markFailed(
                        eq(job.jobId()),
                        eq(job.ownerId()),
                        eq(job.leaseToken()),
                        eq(job.fencingToken()),
                        eq(ProcessingErrorCodes.STORAGE_ERROR),
                        anyString(),
                        eq(T0)))
                .thenReturn(1);

        CompletableFuture<HttpResponse<String>> failedFuture = new CompletableFuture<>() {
            @Override
            public HttpResponse<String> join() {
                throw new StorageException("File missing");
            }
        };
        when(aiClient.sendProcessRequest(any())).thenReturn(failedFuture);

        ProcessingWorker worker = new ProcessingWorker(
                realService, storage, aiClient, props, standardAiProps(), workers, heartbeats, expiryGuards, reaper);
        worker.executeJob(job);

        verify(jobRepo).markFailed(
                eq(job.jobId()),
                eq(job.ownerId()),
                eq(job.leaseToken()),
                eq(job.fencingToken()),
                eq(ProcessingErrorCodes.STORAGE_ERROR),
                anyString(),
                eq(T0));
        assertThat(doc.getStatus()).isEqualTo(DocumentStatus.FAILED);
    }

    @Test
    void aiDocumentNotFoundPersistsIntegrityMismatchWhenAppDocExistsAndNoOpsWhenDeleted() throws Exception {
        ProcessingJobRepository jobRepo = mock(ProcessingJobRepository.class);
        DocumentRepository docRepo = mock(DocumentRepository.class);
        CollectionRepository colRepo = mock(CollectionRepository.class);
        DocumentStorage storage = mock(DocumentStorage.class);
        AiDocumentProcessingClient aiClient = mock(AiDocumentProcessingClient.class);

        ProcessingProperties props = standardProps();
        ProcessingJobService realService = new ProcessingJobService(
                jobRepo, docRepo, colRepo, TransactionOperations.withoutTransaction(),
                props, Clock.fixed(T0, ZoneOffset.UTC), System::nanoTime);

        ProcessingJobService.ClaimedJob job = sampleClaimedJob();
        @SuppressWarnings("unchecked")
        HttpResponse<String> resp = mock(HttpResponse.class);
        when(aiClient.sendProcessRequest(any())).thenReturn(CompletableFuture.completedFuture(resp));
        when(aiClient.interpretResponse(any(), eq(resp)))
                .thenReturn(new AiProcessingResult.Failure(
                        AiProcessingResult.FailureCategory.NOT_FOUND, 404, "DOCUMENT_NOT_FOUND"));

        // Case 1: app document still exists -> persists INTEGRITY_MISMATCH through finished valid guard
        DocumentEntity existingDoc = processingDoc(job.documentId(), job.ownerId());
        when(docRepo.findByIdAndOwnerId(job.documentId(), job.ownerId())).thenReturn(Optional.of(existingDoc));
        when(docRepo.findByIdAndOwnerIdForUpdate(job.documentId(), job.ownerId())).thenReturn(Optional.of(existingDoc));
        when(jobRepo.markFailed(
                        eq(job.jobId()),
                        eq(job.ownerId()),
                        eq(job.leaseToken()),
                        eq(job.fencingToken()),
                        eq(ProcessingErrorCodes.INTEGRITY_MISMATCH),
                        anyString(),
                        eq(T0)))
                .thenReturn(1);

        ProcessingWorker worker = new ProcessingWorker(
                realService, storage, aiClient, props, standardAiProps(), workers, heartbeats, expiryGuards, reaper);
        worker.executeJob(job);

        verify(jobRepo).markFailed(
                eq(job.jobId()),
                eq(job.ownerId()),
                eq(job.leaseToken()),
                eq(job.fencingToken()),
                eq(ProcessingErrorCodes.INTEGRITY_MISMATCH),
                anyString(),
                eq(T0));
        assertThat(existingDoc.getStatus()).isEqualTo(DocumentStatus.FAILED);

        // Case 2: app document deleted concurrently -> silent no-op
        ProcessingJobRepository jobRepo2 = mock(ProcessingJobRepository.class);
        DocumentRepository docRepo2 = mock(DocumentRepository.class);
        ProcessingJobService realService2 = new ProcessingJobService(
                jobRepo2, docRepo2, colRepo, TransactionOperations.withoutTransaction(),
                props, Clock.fixed(T0, ZoneOffset.UTC), System::nanoTime);
        when(docRepo2.findByIdAndOwnerId(job.documentId(), job.ownerId())).thenReturn(Optional.empty());

        ProcessingWorker worker2 = new ProcessingWorker(
                realService2, storage, aiClient, props, standardAiProps(), workers, heartbeats, expiryGuards, reaper);
        worker2.executeJob(job);

        verify(jobRepo2, never()).markFailed(any(), any(), any(), eq(job.fencingToken()), anyString(), anyString(), any());
    }

    @Test
    void leaseLossBeforeOutcomePersistenceSkipsOutcomeWriteEvenWhenHttpReturns200() {
        ProcessingJobService jobService = mock(ProcessingJobService.class);
        DocumentStorage storage = mock(DocumentStorage.class);
        AiDocumentProcessingClient aiClient = mock(AiDocumentProcessingClient.class);

        // Fast heartbeat (20ms) returns 0 rows (lease lost) while HTTP future waits to complete with 200 OK.
        ProcessingProperties props = new ProcessingProperties(
                false, Duration.ofMillis(50), Duration.ofSeconds(10), Duration.ofSeconds(10),
                Duration.ofMillis(20), Duration.ofSeconds(1), 1, Duration.ofSeconds(2));
        when(jobService.renewLease(any())).thenReturn(0);

        @SuppressWarnings("unchecked")
        HttpResponse<String> resp = mock(HttpResponse.class);
        CompletableFuture<HttpResponse<String>> httpFuture = new CompletableFuture<>();
        when(aiClient.sendProcessRequest(any())).thenReturn(httpFuture);
        when(aiClient.interpretException(any())).thenReturn(new AiProcessingResult.Cancelled());
        when(aiClient.interpretResponse(any(), eq(resp)))
                .thenReturn(new AiProcessingResult.Success(new AiProcessingResult.PersistedSummary(
                        "d", "PERSISTED", 2, 1, 10, "m", 384, 1L, "a".repeat(64), false, 1L)));

        ProcessingWorker worker = new ProcessingWorker(
                jobService, storage, aiClient, props, standardAiProps(), workers, heartbeats, expiryGuards, reaper);
        worker.executeJob(sampleClaimedJob());

        // Heartbeat cancelled the HTTP future via guard.onRenewReturnedZero().
        assertThat(httpFuture.isCancelled()).isTrue();
        verify(jobService, never()).completeJob(any(), any());
        verify(jobService, never()).recordRetryableFailure(any(), anyString(), anyString());
        verify(jobService, never()).recordNonRetryableFailure(any(), anyString(), anyString(), any());
    }

    @Test
    void shutdownDuringInFlightRequestCancelsHttpAndSkipsOutcomePersistence() throws Exception {
        ProcessingJobService jobService = mock(ProcessingJobService.class);
        DocumentStorage storage = mock(DocumentStorage.class);
        AiDocumentProcessingClient aiClient = mock(AiDocumentProcessingClient.class);

        ProcessingProperties props = standardProps();
        CompletableFuture<HttpResponse<String>> inFlight = new CompletableFuture<>();
        CountDownLatch requestStarted = new CountDownLatch(1);
        when(aiClient.sendProcessRequest(any())).thenAnswer(inv -> {
            requestStarted.countDown();
            return inFlight;
        });
        when(aiClient.interpretException(any())).thenReturn(new AiProcessingResult.Cancelled());

        ProcessingWorker worker = new ProcessingWorker(
                jobService, storage, aiClient, props, standardAiProps(), workers, heartbeats, expiryGuards, reaper);
        worker.start();

        // Execute job on a separate thread and stop worker strictly while the HTTP request is in flight.
        CompletableFuture<Void> jobRun = CompletableFuture.runAsync(() -> worker.executeJob(sampleClaimedJob()));
        assertThat(requestStarted.await(5, TimeUnit.SECONDS)).isTrue();
        worker.stop();
        jobRun.join();

        assertThat(inFlight.isCancelled()).isTrue();
        verify(jobService, never()).completeJob(any(), any());
        verify(jobService, never()).recordRetryableFailure(any(), anyString(), anyString());
        verify(jobService, never()).recordNonRetryableFailure(any(), anyString(), anyString(), any());
    }

    private static ProcessingProperties standardProps() {
        return new ProcessingProperties(
                false, Duration.ofSeconds(2), Duration.ofSeconds(15), Duration.ofSeconds(120),
                Duration.ofSeconds(30), Duration.ofSeconds(10), 1, Duration.ofSeconds(2));
    }

    private static AiServiceProcessingProperties standardAiProps() {
        return new AiServiceProcessingProperties(
                "http://127.0.0.1:8000", "x".repeat(32), Duration.ofSeconds(2), Duration.ofSeconds(10), 65_536);
    }

    private static ProcessingJobService.ClaimedJob sampleClaimedJob() {
        return new ProcessingJobService.ClaimedJob(
                UUID.randomUUID(), UUID.randomUUID(), UUID.randomUUID(), "a.txt", "text/plain",
                1, "a".repeat(64), "k/a.txt", 1, 3, 1L, UUID.randomUUID(), System.nanoTime());
    }

    private static DocumentEntity processingDoc(UUID id, UUID ownerId) throws Exception {
        DocumentEntity entity = new DocumentEntity(
                ownerId, null, "a.txt", "text/plain", 1, "a".repeat(64), "k/a.txt", DocumentStatus.PROCESSING, T0);
        Field idField = DocumentEntity.class.getDeclaredField("id");
        idField.setAccessible(true);
        idField.set(entity, id);
        return entity;
    }
}

