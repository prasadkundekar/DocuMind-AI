package com.documind.processing;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.documind.collection.CollectionRepository;
import com.documind.document.DocumentEntity;
import com.documind.document.DocumentNotFoundException;
import com.documind.document.DocumentRepository;
import com.documind.document.DocumentResponse;
import com.documind.document.DocumentStatus;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.InOrder;
import org.springframework.dao.DeadlockLoserDataAccessException;
import org.springframework.data.jpa.repository.Query;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.SimpleTransactionStatus;
import org.springframework.transaction.support.TransactionCallback;
import org.springframework.transaction.support.TransactionOperations;

class ProcessingJobServiceTest {
    private static final Instant T0 = Instant.parse("2026-12-30T01:00:00Z");
    private static final Instant T1 = Instant.parse("2026-12-30T01:05:00Z");

    private ProcessingJobRepository jobRepo;
    private DocumentRepository docRepo;
    private CollectionRepository colRepo;
    private ProcessingProperties props;
    private ProcessingJobService service;

    private UUID ownerId;
    private UUID docId;
    private UUID jobId;
    private UUID leaseToken;

    @BeforeEach
    void setUp() {
        jobRepo = mock(ProcessingJobRepository.class);
        docRepo = mock(DocumentRepository.class);
        colRepo = mock(CollectionRepository.class);
        props = new ProcessingProperties(
                false, Duration.ofSeconds(2), Duration.ofSeconds(15), Duration.ofSeconds(120),
                Duration.ofSeconds(30), Duration.ofSeconds(10), 1, Duration.ofSeconds(10));
        service = new ProcessingJobService(
                jobRepo, docRepo, colRepo, TransactionOperations.withoutTransaction(),
                props, Clock.fixed(T1, ZoneOffset.UTC), () -> 0L);
        ownerId = UUID.randomUUID();
        docId = UUID.randomUUID();
        jobId = UUID.randomUUID();
        leaseToken = UUID.randomUUID();
    }

    @Test
    void claimUsesParentFirstLockOrderAndSkipsLockedDocument() throws Exception {
        UUID doc1 = UUID.randomUUID();
        UUID job1 = UUID.randomUUID();
        var c1 = candidate(job1, doc1, ownerId);
        var c2 = candidate(jobId, docId, ownerId);

        DocumentEntity doc2 = doc(docId, ownerId, DocumentStatus.UPLOADED, null);
        ProcessingJobEntity claimed2 = job(jobId, docId, ownerId, ProcessingJobState.RUNNING, 1, 10L, leaseToken, null, null);

        when(jobRepo.peekEligibleJobCandidates(anyInt())).thenReturn(List.of(c1, c2));
        when(docRepo.findByIdAndOwnerIdForUpdateSkipLocked(doc1, ownerId)).thenReturn(Optional.empty());
        when(docRepo.findByIdAndOwnerIdForUpdateSkipLocked(docId, ownerId)).thenReturn(Optional.of(doc2));
        when(jobRepo.claimSpecificJob(eq(jobId), eq(docId), eq(ownerId), any(UUID.class), eq(120)))
                .thenReturn(Optional.of(claimed2));

        var result = service.claimNextEligibleJob();
        assertThat(result).isPresent();
        assertThat(result.get().jobId()).isEqualTo(jobId);
        assertThat(doc2.getStatus()).isEqualTo(DocumentStatus.PROCESSING);

        InOrder order = inOrder(docRepo, jobRepo);
        order.verify(docRepo).findByIdAndOwnerIdForUpdateSkipLocked(docId, ownerId);
        order.verify(jobRepo).claimSpecificJob(eq(jobId), eq(docId), eq(ownerId), any(UUID.class), eq(120));
        verify(jobRepo, never()).claimNextJob(any(), anyInt());
    }

    @Test
    void claimReconcilesReadyFailedAndStuckProcessingDocumentsProperly() throws Exception {
        // READY stays READY and proceeds to run reprocessing
        DocumentEntity readyDoc = doc(docId, ownerId, DocumentStatus.READY, 7);
        ProcessingJobEntity readyJob = job(jobId, docId, ownerId, ProcessingJobState.RUNNING, 1, 11L, leaseToken, null, null);
        when(jobRepo.peekEligibleJobCandidates(anyInt())).thenReturn(List.of(candidate(jobId, docId, ownerId)));
        when(docRepo.findByIdAndOwnerIdForUpdateSkipLocked(docId, ownerId)).thenReturn(Optional.of(readyDoc));
        when(jobRepo.claimSpecificJob(eq(jobId), eq(docId), eq(ownerId), any(), eq(120))).thenReturn(Optional.of(readyJob));

        assertThat(service.claimNextEligibleJob()).isPresent();
        assertThat(readyDoc.getStatus()).isEqualTo(DocumentStatus.READY);
        assertThat(readyDoc.getPageCount()).isEqualTo(7);

        // FAILED stays FAILED and job fails only
        DocumentEntity failedDoc = doc(docId, ownerId, DocumentStatus.FAILED, 4);
        setField(failedDoc, "failureReason", "Original error");
        when(docRepo.findByIdAndOwnerIdForUpdateSkipLocked(docId, ownerId)).thenReturn(Optional.of(failedDoc));
        when(jobRepo.markFailed(eq(jobId), eq(ownerId), any(), eq(11L), eq(ProcessingErrorCodes.INCONSISTENT_DOCUMENT_STATE), anyString(), eq(T1)))
                .thenReturn(1);
        assertThat(service.claimNextEligibleJob()).isEmpty();
        assertThat(failedDoc.getStatus()).isEqualTo(DocumentStatus.FAILED);
        assertThat(failedDoc.getFailureReason()).isEqualTo("Original error");
        verify(docRepo, never()).saveAndFlush(failedDoc);

        // Stuck PROCESSING transitions to FAILED once updated==1 and zero other active jobs remain
        DocumentEntity stuckDoc = doc(docId, ownerId, DocumentStatus.PROCESSING, 5);
        when(docRepo.findByIdAndOwnerIdForUpdateSkipLocked(docId, ownerId)).thenReturn(Optional.of(stuckDoc));
        when(jobRepo.existsByDocumentIdAndOwnerIdAndStateIn(eq(docId), eq(ownerId), any())).thenReturn(false);
        assertThat(service.claimNextEligibleJob()).isEmpty();
        assertThat(stuckDoc.getStatus()).isEqualTo(DocumentStatus.FAILED);
        assertThat(stuckDoc.getPageCount()).isEqualTo(5);
    }

    @Test
    void readyDocumentIsPreservedOnNonRetryableRetryableAndReaperOutcomes() throws Exception {
        DocumentEntity readyDoc = doc(docId, ownerId, DocumentStatus.READY, 9);
        ProcessingJobService.ClaimedJob claimed = claimed(1, 3, 20L);
        when(docRepo.findByIdAndOwnerIdForUpdate(docId, ownerId)).thenReturn(Optional.of(readyDoc));
        when(jobRepo.markFailed(eq(jobId), eq(ownerId), eq(leaseToken), eq(20L), anyString(), anyString(), eq(T1))).thenReturn(1);
        when(jobRepo.markRetryWait(eq(jobId), eq(ownerId), eq(leaseToken), eq(20L), anyString(), anyString(), eq(T1))).thenReturn(1);

        // Non-retryable failure on READY reprocess
        assertThat(service.recordNonRetryableFailure(claimed, ProcessingErrorCodes.CORRUPT_DOCUMENT, "bad", null)).isTrue();
        assertThat(readyDoc.getStatus()).isEqualTo(DocumentStatus.READY);
        assertThat(readyDoc.getFailureReason()).isNull();
        assertThat(readyDoc.getPageCount()).isEqualTo(9);

        // Retryable failure on READY reprocess
        assertThat(service.recordRetryableFailure(claimed, ProcessingErrorCodes.AI_SERVICE_ERROR, "temp")).isTrue();
        assertThat(readyDoc.getStatus()).isEqualTo(DocumentStatus.READY);
        assertThat(readyDoc.getPageCount()).isEqualTo(9);

        // Reaper on expired READY reprocess job with non-retryable error_code
        ProcessingJobEntity expiredReadyJob = job(jobId, docId, ownerId, ProcessingJobState.RUNNING, 1, 20L, leaseToken, ProcessingErrorCodes.AI_AUTH_ERROR, "auth");
        when(jobRepo.peekExpiredJobCandidates(anyInt())).thenReturn(List.of(candidate(jobId, docId, ownerId)));
        when(docRepo.findByIdAndOwnerIdForUpdateSkipLocked(docId, ownerId)).thenReturn(Optional.of(readyDoc));
        when(jobRepo.lockExpiredRunningJobSkipLocked(jobId, docId, ownerId)).thenReturn(Optional.of(expiredReadyJob));
        when(jobRepo.reapMarkFailed(eq(jobId), eq(ownerId), eq(leaseToken), eq(20L), anyString(), anyString(), eq(T1))).thenReturn(1);
        assertThat(service.reapExpiredJobs()).isEqualTo(1);
        assertThat(readyDoc.getStatus()).isEqualTo(DocumentStatus.READY);
        assertThat(readyDoc.getUpdatedAt()).isEqualTo(T0);
        verify(docRepo, never()).saveAndFlush(readyDoc);
        verify(jobRepo, never()).reapExpiredJobs();
    }

    @Test
    void failedDocumentPreservedOnExpiryAndProcessingTransitionsToFailed() throws Exception {
        DocumentEntity failedDoc = doc(docId, ownerId, DocumentStatus.FAILED, 6);
        setField(failedDoc, "failureReason", "Keep me");
        ProcessingJobEntity expired = job(jobId, docId, ownerId, ProcessingJobState.RUNNING, 2, 21L, leaseToken, null, null);
        when(jobRepo.peekExpiredJobCandidates(anyInt())).thenReturn(List.of(candidate(jobId, docId, ownerId)));
        when(docRepo.findByIdAndOwnerIdForUpdateSkipLocked(docId, ownerId)).thenReturn(Optional.of(failedDoc));
        when(jobRepo.lockExpiredRunningJobSkipLocked(jobId, docId, ownerId)).thenReturn(Optional.of(expired));
        when(jobRepo.reapMarkRetryWait(eq(jobId), eq(ownerId), eq(leaseToken), eq(21L), eq(ProcessingErrorCodes.LEASE_EXPIRED), anyString(), eq(T1)))
                .thenReturn(1);

        assertThat(service.reapExpiredJobs()).isEqualTo(1);
        assertThat(failedDoc.getStatus()).isEqualTo(DocumentStatus.FAILED);
        assertThat(failedDoc.getFailureReason()).isEqualTo("Keep me");
        assertThat(failedDoc.getUpdatedAt()).isEqualTo(T0);

        // PROCESSING + terminal failure (attempt 3) -> FAILED preserving pageCount
        DocumentEntity procDoc = doc(docId, ownerId, DocumentStatus.PROCESSING, 8);
        ProcessingJobEntity expired3 = job(jobId, docId, ownerId, ProcessingJobState.RUNNING, 3, 22L, leaseToken, null, null);
        when(docRepo.findByIdAndOwnerIdForUpdateSkipLocked(docId, ownerId)).thenReturn(Optional.of(procDoc));
        when(jobRepo.lockExpiredRunningJobSkipLocked(jobId, docId, ownerId)).thenReturn(Optional.of(expired3));
        when(jobRepo.reapMarkFailed(eq(jobId), eq(ownerId), eq(leaseToken), eq(22L), eq(ProcessingErrorCodes.MAX_ATTEMPTS_EXCEEDED), anyString(), eq(T1)))
                .thenReturn(1);

        assertThat(service.reapExpiredJobs()).isEqualTo(1);
        assertThat(procDoc.getStatus()).isEqualTo(DocumentStatus.FAILED);
        assertThat(procDoc.getPageCount()).isEqualTo(8);
    }

    @Test
    void staleWorkerNeverMutatesDocumentAndCompleteUsesParentFirstLockOrder() throws Exception {
        DocumentEntity procDoc = doc(docId, ownerId, DocumentStatus.PROCESSING, null);
        when(docRepo.findByIdAndOwnerIdForUpdate(docId, ownerId)).thenReturn(Optional.of(procDoc));
        when(jobRepo.markCompleted(eq(jobId), eq(ownerId), eq(leaseToken), eq(5L), eq(T1))).thenReturn(0);
        when(jobRepo.markFailed(eq(jobId), eq(ownerId), eq(leaseToken), eq(5L), anyString(), anyString(), eq(T1))).thenReturn(0);

        ProcessingJobService.ClaimedJob stale = claimed(1, 3, 5L);
        assertThat(service.completeJob(stale, 10)).isFalse();
        assertThat(service.recordNonRetryableFailure(stale, ProcessingErrorCodes.CORRUPT_DOCUMENT, "x", null)).isFalse();
        assertThat(procDoc.getStatus()).isEqualTo(DocumentStatus.PROCESSING);
        verify(docRepo, never()).saveAndFlush(procDoc);

        InOrder order = inOrder(docRepo, jobRepo);
        order.verify(docRepo).findByIdAndOwnerIdForUpdate(docId, ownerId);
        order.verify(jobRepo).markCompleted(eq(jobId), eq(ownerId), eq(leaseToken), eq(5L), eq(T1));
    }

    @Test
    void nonRetryableDeadlockFallsBackToFencedSingleTableErrorRecord() throws Exception {
        DocumentEntity procDoc = doc(docId, ownerId, DocumentStatus.PROCESSING, 2);
        when(docRepo.findByIdAndOwnerIdForUpdate(docId, ownerId)).thenReturn(Optional.of(procDoc));
        when(jobRepo.markFailed(eq(jobId), eq(ownerId), eq(leaseToken), eq(30L), anyString(), anyString(), eq(T1)))
                .thenThrow(new DeadlockLoserDataAccessException("deadlock", null));
        when(jobRepo.recordNonRetryableError(eq(jobId), eq(ownerId), eq(leaseToken), eq(30L), eq(ProcessingErrorCodes.AI_AUTH_ERROR), anyString()))
                .thenReturn(1);

        assertThat(service.recordNonRetryableFailure(claimed(1, 3, 30L), ProcessingErrorCodes.AI_AUTH_ERROR, "auth err", null))
                .isFalse();
        verify(jobRepo).recordNonRetryableError(
                eq(jobId), eq(ownerId), eq(leaseToken), eq(30L), eq(ProcessingErrorCodes.AI_AUTH_ERROR), eq("auth err"));
    }

    @Test
    void handleAiDocumentNotFoundDistinguishesDeleteFromIntegrityMismatch() throws Exception {
        when(docRepo.findByIdAndOwnerId(docId, ownerId)).thenReturn(Optional.empty());
        service.handleAiDocumentNotFound(claimed(1, 3, 40L), null);
        verify(jobRepo, never()).markFailed(any(), any(), any(), anyLong(), anyString(), anyString(), any());

        DocumentEntity stillThere = doc(docId, ownerId, DocumentStatus.PROCESSING, 1);
        when(docRepo.findByIdAndOwnerId(docId, ownerId)).thenReturn(Optional.of(stillThere));
        when(docRepo.findByIdAndOwnerIdForUpdate(docId, ownerId)).thenReturn(Optional.of(stillThere));
        when(jobRepo.markFailed(eq(jobId), eq(ownerId), eq(leaseToken), eq(40L), eq(ProcessingErrorCodes.INTEGRITY_MISMATCH), anyString(), eq(T1)))
                .thenReturn(1);
        service.handleAiDocumentNotFound(claimed(1, 3, 40L), null);
        assertThat(stillThere.getStatus()).isEqualTo(DocumentStatus.FAILED);
    }

    @Test
    void requestReprocessPreservesReadyTransitionsFailedAndRejectsActiveOrForeign() throws Exception {
        DocumentEntity ready = doc(docId, ownerId, DocumentStatus.READY, 12);
        when(docRepo.findByIdAndOwnerIdForUpdate(docId, ownerId)).thenReturn(Optional.of(ready));
        when(jobRepo.existsByDocumentIdAndOwnerIdAndStateIn(eq(docId), eq(ownerId), any())).thenReturn(false);
        DocumentResponse r1 = service.requestReprocess(ownerId, docId);
        assertThat(r1.status()).isEqualTo(DocumentStatus.READY);
        assertThat(r1.pageCount()).isEqualTo(12);

        DocumentEntity failed = doc(docId, ownerId, DocumentStatus.FAILED, 12);
        when(docRepo.findByIdAndOwnerIdForUpdate(docId, ownerId)).thenReturn(Optional.of(failed));
        when(docRepo.saveAndFlush(failed)).thenReturn(failed);
        DocumentResponse r2 = service.requestReprocess(ownerId, docId);
        assertThat(r2.status()).isEqualTo(DocumentStatus.UPLOADED);
        assertThat(r2.pageCount()).isEqualTo(12);

        DocumentEntity processing = doc(docId, ownerId, DocumentStatus.PROCESSING, null);
        when(docRepo.findByIdAndOwnerIdForUpdate(docId, ownerId)).thenReturn(Optional.of(processing));
        assertThatThrownBy(() -> service.requestReprocess(ownerId, docId)).isInstanceOf(ProcessingConflictException.class);

        when(docRepo.findByIdAndOwnerIdForUpdate(docId, ownerId)).thenReturn(Optional.empty());
        assertThatThrownBy(() -> service.requestReprocess(ownerId, docId)).isInstanceOf(DocumentNotFoundException.class);
    }

    @Test
    void repositorySqlContractsEnforceSkipLockedClearOnClaimAndFencedFallback() throws Exception {
        Method claimSpecific = ProcessingJobRepository.class.getMethod(
                "claimSpecificJob", UUID.class, UUID.class, UUID.class, UUID.class, int.class);
        String claimSql = claimSpecific.getAnnotation(Query.class).value();
        assertThat(claimSql).contains("FOR UPDATE SKIP LOCKED")
                .contains("error_code = NULL")
                .contains("last_error = NULL")
                .contains("completed_at = NULL")
                .contains("nextval('app.processing_fence_seq')");

        Method renewLease = ProcessingJobRepository.class.getMethod(
                "renewLease", UUID.class, UUID.class, UUID.class, long.class, int.class);
        assertThat(renewLease.getAnnotation(Transactional.class)).isNotNull();
        assertThat(renewLease.getAnnotation(Query.class).value())
                .contains("lease_expires_at = clock_timestamp() + make_interval(secs => :leaseSeconds)")
                .contains("updated_at = clock_timestamp()")
                .contains("lease_expires_at > clock_timestamp()");

        Method recordNonRetry = ProcessingJobRepository.class.getMethod(
                "recordNonRetryableError", UUID.class, UUID.class, UUID.class, long.class, String.class, String.class);
        assertThat(recordNonRetry.getAnnotation(Transactional.class)).isNotNull();
        String fallbackSql = recordNonRetry.getAnnotation(Query.class).value();
        assertThat(fallbackSql).contains("owner_id = :ownerId")
                .contains("lease_token = :leaseToken")
                .contains("fencing_token = :fencingToken")
                .contains("state = 'RUNNING'")
                .contains("updated_at = clock_timestamp()")
                .contains("lease_expires_at > clock_timestamp()");

        // Live-worker outcome updates enforce DB wall-clock lease check (even after lock waits).
        for (Method m : new Method[] {
            ProcessingJobRepository.class.getMethod("markCompleted", UUID.class, UUID.class, UUID.class, long.class, Instant.class),
            ProcessingJobRepository.class.getMethod("markRetryWait", UUID.class, UUID.class, UUID.class, long.class, String.class, String.class, Instant.class),
            ProcessingJobRepository.class.getMethod("markFailed", UUID.class, UUID.class, UUID.class, long.class, String.class, String.class, Instant.class)
        }) {
            assertThat(m.getAnnotation(Query.class).value())
                    .contains("state = 'RUNNING'")
                    .contains("lease_expires_at > clock_timestamp()");
        }

        // Reaper-only lock & outcome queries use complementary current DB time (<= clock_timestamp()).
        String lockExpiredSql = ProcessingJobRepository.class.getMethod(
                        "lockExpiredRunningJobSkipLocked", UUID.class, UUID.class, UUID.class)
                .getAnnotation(Query.class).value();
        assertThat(lockExpiredSql).contains("lease_expires_at <= clock_timestamp()");

        String reapRetrySql = ProcessingJobRepository.class.getMethod(
                        "reapMarkRetryWait", UUID.class, UUID.class, UUID.class, long.class, String.class, String.class, Instant.class)
                .getAnnotation(Query.class).value();
        assertThat(reapRetrySql)
                .contains("lease_expires_at <= clock_timestamp()")
                .contains("attempts < max_attempts")
                .contains("attempts IN (1, 2)")
                .contains("WHEN attempts = 1 THEN now() + interval '30 seconds'")
                .contains("WHEN attempts = 2 THEN now() + interval '120 seconds'");

        String reapFailSql = ProcessingJobRepository.class.getMethod(
                        "reapMarkFailed", UUID.class, UUID.class, UUID.class, long.class, String.class, String.class, Instant.class)
                .getAnnotation(Query.class).value();
        assertThat(reapFailSql)
                .contains("lease_expires_at <= clock_timestamp()")
                .contains("state = 'FAILED'");

        Method lockDocSkip = DocumentRepository.class.getMethod(
                "findByIdAndOwnerIdForUpdateSkipLocked", UUID.class, UUID.class);
        assertThat(lockDocSkip.getAnnotation(Query.class).value()).contains("FOR UPDATE SKIP LOCKED");
    }

    @Test
    void renewLeaseAndFallbackExecuteInsideExplicitTransactionBoundaries() throws Exception {
        AtomicInteger txExecutions = new AtomicInteger();
        TransactionOperations trackingTx = new TransactionOperations() {
            @Override
            public <T> T execute(TransactionCallback<T> action) {
                txExecutions.incrementAndGet();
                return action.doInTransaction(new SimpleTransactionStatus());
            }
        };
        ProcessingJobService txService = new ProcessingJobService(
                jobRepo, docRepo, colRepo, trackingTx, props, Clock.fixed(T1, ZoneOffset.UTC), () -> 0L);

        when(jobRepo.renewLease(jobId, ownerId, leaseToken, 30L, 120)).thenReturn(1);
        assertThat(txService.renewLease(claimed(1, 3, 30L))).isEqualTo(1);
        assertThat(txExecutions.get()).isEqualTo(1);

        DocumentEntity procDoc = doc(docId, ownerId, DocumentStatus.PROCESSING, 2);
        when(docRepo.findByIdAndOwnerIdForUpdate(docId, ownerId)).thenReturn(Optional.of(procDoc));
        when(jobRepo.markFailed(eq(jobId), eq(ownerId), eq(leaseToken), eq(30L), anyString(), anyString(), eq(T1)))
                .thenThrow(new DeadlockLoserDataAccessException("deadlock", null));
        when(jobRepo.recordNonRetryableError(eq(jobId), eq(ownerId), eq(leaseToken), eq(30L), eq(ProcessingErrorCodes.AI_AUTH_ERROR), anyString()))
                .thenReturn(1);

        int beforeFallback = txExecutions.get();
        assertThat(txService.recordNonRetryableFailure(claimed(1, 3, 30L), ProcessingErrorCodes.AI_AUTH_ERROR, "auth", null))
                .isFalse();
        // 6 two-table attempts (initial + 5 retries) + 1 single-table fallback tx = 7 executions.
        assertThat(txExecutions.get() - beforeFallback).isEqualTo(ProcessingJobService.FAIL_RETRY_BACKOFF_MS.length + 2);
    }

    @Test
    void finishedValidGuardPersistsStorageAndNotFoundFailuresWhileLostShutdownAndExpiredBlock() throws Exception {
        ScheduledExecutorService sched = Executors.newSingleThreadScheduledExecutor();
        try {
            AtomicLong nano = new AtomicLong(0L);
            LeaseGuard finishedValid = new LeaseGuard(
                    jobId, sched, Duration.ofSeconds(110), nano::get, () -> {}, 0L);
            assertThat(finishedValid.tryFinish()).isTrue();

            DocumentEntity procDoc = doc(docId, ownerId, DocumentStatus.PROCESSING, 3);
            when(docRepo.findByIdAndOwnerId(docId, ownerId)).thenReturn(Optional.of(procDoc));
            when(docRepo.findByIdAndOwnerIdForUpdate(docId, ownerId)).thenReturn(Optional.of(procDoc));
            when(jobRepo.markFailed(eq(jobId), eq(ownerId), eq(leaseToken), eq(40L), eq(ProcessingErrorCodes.INTEGRITY_MISMATCH), anyString(), eq(T1)))
                    .thenReturn(1);

            service.handleAiDocumentNotFound(claimed(1, 3, 40L), finishedValid);
            assertThat(procDoc.getStatus()).isEqualTo(DocumentStatus.FAILED);

            // Delayed/expired outcome (DB rejects with 0 rows) never mutates document.
            DocumentEntity delayedDoc = doc(docId, ownerId, DocumentStatus.PROCESSING, 3);
            when(docRepo.findByIdAndOwnerIdForUpdate(docId, ownerId)).thenReturn(Optional.of(delayedDoc));
            when(jobRepo.markCompleted(eq(jobId), eq(ownerId), eq(leaseToken), eq(41L), eq(T1))).thenReturn(0);
            when(jobRepo.markRetryWait(eq(jobId), eq(ownerId), eq(leaseToken), eq(41L), anyString(), anyString(), eq(T1))).thenReturn(0);
            when(jobRepo.markFailed(eq(jobId), eq(ownerId), eq(leaseToken), eq(41L), anyString(), anyString(), eq(T1))).thenReturn(0);
            assertThat(service.completeJob(claimed(1, 3, 41L), 9)).isFalse();
            assertThat(service.recordRetryableFailure(claimed(1, 3, 41L), ProcessingErrorCodes.AI_SERVICE_ERROR, "x")).isFalse();
            assertThat(service.recordNonRetryableFailure(claimed(1, 3, 41L), ProcessingErrorCodes.STORAGE_ERROR, "x", finishedValid)).isFalse();
            assertThat(delayedDoc.getStatus()).isEqualTo(DocumentStatus.PROCESSING);
            verify(docRepo, never()).saveAndFlush(delayedDoc);

            // Expired local guard blocks persistence without touching DB.
            nano.set(Duration.ofSeconds(111).toNanos());
            assertThat(service.recordNonRetryableFailure(claimed(1, 3, 42L), ProcessingErrorCodes.STORAGE_ERROR, "x", finishedValid))
                    .isFalse();
            verify(jobRepo, never()).markFailed(eq(jobId), eq(ownerId), eq(leaseToken), eq(42L), anyString(), anyString(), any());

            // Shutdown after finish blocks persistence without touching DB.
            AtomicLong nano2 = new AtomicLong(0L);
            LeaseGuard shutdownGuard = new LeaseGuard(
                    jobId, sched, Duration.ofSeconds(110), nano2::get, () -> {}, 0L);
            assertThat(shutdownGuard.tryFinish()).isTrue();
            shutdownGuard.onShutdown();
            assertThat(service.recordNonRetryableFailure(claimed(1, 3, 43L), ProcessingErrorCodes.STORAGE_ERROR, "x", shutdownGuard))
                    .isFalse();
            verify(jobRepo, never()).markFailed(eq(jobId), eq(ownerId), eq(leaseToken), eq(43L), anyString(), anyString(), any());
        } finally {
            sched.shutdownNow();
        }
    }

    private ProcessingJobService.ClaimedJob claimed(int attempts, int maxAttempts, long fence) {
        return new ProcessingJobService.ClaimedJob(
                jobId, docId, ownerId, "a.pdf", "application/pdf", 10, "a".repeat(64), "k/a.pdf",
                attempts, maxAttempts, fence, leaseToken, 0L);
    }

    private static ProcessingJobRepository.JobCandidateProjection candidate(UUID jId, UUID dId, UUID oId) {
        return new ProcessingJobRepository.JobCandidateProjection() {
            @Override public UUID getId() { return jId; }
            @Override public UUID getDocumentId() { return dId; }
            @Override public UUID getOwnerId() { return oId; }
        };
    }

    private static DocumentEntity doc(UUID id, UUID owner, DocumentStatus status, Integer pageCount) throws Exception {
        DocumentEntity entity = new DocumentEntity(owner, null, "a.pdf", "application/pdf", 10, "a".repeat(64), "k/a.pdf", status, T0);
        setField(entity, "id", id);
        setField(entity, "pageCount", pageCount);
        return entity;
    }

    private static ProcessingJobEntity job(
            UUID id, UUID docId, UUID ownerId, ProcessingJobState state, int attempts,
            long fence, UUID lease, String errorCode, String lastError) throws Exception {
        ProcessingJobEntity entity = ProcessingJobEntity.pending(docId, ownerId, T0);
        setField(entity, "id", id);
        setField(entity, "state", state);
        setField(entity, "attempts", attempts);
        setField(entity, "fencingToken", fence);
        setField(entity, "leaseToken", lease);
        setField(entity, "errorCode", errorCode);
        setField(entity, "lastError", lastError);
        return entity;
    }

    private static void setField(Object target, String name, Object value) throws Exception {
        Field f = target.getClass().getDeclaredField(name);
        f.setAccessible(true);
        f.set(target, value);
    }
}

