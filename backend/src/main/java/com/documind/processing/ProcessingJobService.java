package com.documind.processing;

import com.documind.collection.CollectionRepository;
import com.documind.document.DocumentEntity;
import com.documind.document.DocumentNotFoundException;
import com.documind.document.DocumentRepository;
import com.documind.document.DocumentResponse;
import com.documind.document.DocumentStatus;
import java.sql.SQLException;
import java.time.Clock;
import java.time.Instant;
import java.util.EnumSet;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.function.LongSupplier;
import org.hibernate.exception.ConstraintViolationException;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.dao.CannotAcquireLockException;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.dao.DeadlockLoserDataAccessException;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionOperations;

/**
 * Orchestrates processing jobs under ONE strict global lock hierarchy:
 * {@code app.documents (id, owner_id)} -> {@code app.processing_jobs (id)}.
 *
 * <p>All production claiming and reaping use the sequential parent-first repository methods
 * (never the Stage 4A two-table CTE methods {@code claimNextJob()} / {@code reapExpiredJobs()}).
 * Deadlock / lock-timeout exceptions are caught strictly OUTSIDE {@link TransactionOperations#execute}
 * after the failed PostgreSQL transaction has completely rolled back.
 */
@Service
public class ProcessingJobService {
    private static final Logger log = LoggerFactory.getLogger(ProcessingJobService.class);

    static final int CLAIM_CANDIDATE_BATCH_SIZE = 10;
    static final int REAPER_CANDIDATE_BATCH_SIZE = 50;
    static final long[] FAIL_RETRY_BACKOFF_MS = {50L, 150L, 500L, 1000L, 2000L};
    static final Set<ProcessingJobState> ACTIVE_STATES = EnumSet.of(
            ProcessingJobState.PENDING,
            ProcessingJobState.RUNNING,
            ProcessingJobState.RETRY_WAIT);
    private static final String ACTIVE_JOB_UNIQUE_INDEX = "uq_processing_jobs_active_doc";
    private static final String SQLSTATE_UNIQUE_VIOLATION = "23505";

    private final ProcessingJobRepository processingJobs;
    private final DocumentRepository documents;
    private final CollectionRepository collections;
    private final TransactionOperations transactions;
    private final ProcessingProperties properties;
    private final Clock clock;
    private final LongSupplier nanoClock;

    public ProcessingJobService(
            ProcessingJobRepository processingJobs,
            DocumentRepository documents,
            CollectionRepository collections,
            TransactionOperations transactions,
            ProcessingProperties properties,
            Clock clock) {
        this(processingJobs, documents, collections, transactions, properties, clock, System::nanoTime);
    }

    ProcessingJobService(
            ProcessingJobRepository processingJobs,
            DocumentRepository documents,
            CollectionRepository collections,
            TransactionOperations transactions,
            ProcessingProperties properties,
            Clock clock,
            LongSupplier nanoClock) {
        this.processingJobs = processingJobs;
        this.documents = documents;
        this.collections = collections;
        this.transactions = transactions;
        this.properties = properties;
        this.clock = clock;
        this.nanoClock = nanoClock;
    }

    public record ClaimedJob(
            UUID jobId,
            UUID documentId,
            UUID ownerId,
            String filename,
            String mediaType,
            long sizeBytes,
            String sha256,
            String storageKey,
            int attempts,
            int maxAttempts,
            long fencingToken,
            UUID leaseToken,
            long tBeforeClaimNanos) {}

    /**
     * Non-blocking parent-first claim loop: unlocked peek of eligible candidates followed by
     * per-candidate {@code app.documents SKIP LOCKED} -> {@code app.processing_jobs SKIP LOCKED}.
     */
    public Optional<ClaimedJob> claimNextEligibleJob() {
        List<ProcessingJobRepository.JobCandidateProjection> candidates =
                processingJobs.peekEligibleJobCandidates(CLAIM_CANDIDATE_BATCH_SIZE);
        int leaseSeconds = (int) Math.max(1L, properties.leaseDuration().toSeconds());

        for (ProcessingJobRepository.JobCandidateProjection candidate : candidates) {
            UUID leaseToken = UUID.randomUUID();
            long tBeforeClaim = nanoClock.getAsLong();
            try {
                ClaimedJob claimed = transactions.execute(status -> tryClaimCandidateInTx(
                        candidate.getId(),
                        candidate.getDocumentId(),
                        candidate.getOwnerId(),
                        leaseToken,
                        leaseSeconds,
                        tBeforeClaim));
                if (claimed != null) {
                    return Optional.of(claimed);
                }
            } catch (DeadlockLoserDataAccessException | CannotAcquireLockException ex) {
                // Transaction has already completely rolled back; retry naturally on next poll tick.
                log.warn("Transient lock conflict while claiming candidate jobId={}", candidate.getId());
            }
        }
        return Optional.empty();
    }

    private ClaimedJob tryClaimCandidateInTx(
            UUID jobId,
            UUID docId,
            UUID ownerId,
            UUID leaseToken,
            int leaseSeconds,
            long tBeforeClaim) {
        Optional<DocumentEntity> docOpt = documents.findByIdAndOwnerIdForUpdateSkipLocked(docId, ownerId);
        if (docOpt.isEmpty()) {
            return null;
        }
        Optional<ProcessingJobEntity> jobOpt =
                processingJobs.claimSpecificJob(jobId, docId, ownerId, leaseToken, leaseSeconds);
        if (jobOpt.isEmpty()) {
            return null;
        }

        DocumentEntity doc = docOpt.get();
        ProcessingJobEntity job = jobOpt.get();
        Instant now = clock.instant();
        long fencingToken = Objects.requireNonNull(job.getFencingToken(), "claimed job must have fencingToken");

        return switch (doc.getStatus()) {
            case UPLOADED -> {
                doc.markProcessing(now);
                documents.saveAndFlush(doc);
                yield toClaimedJob(doc, job, fencingToken, leaseToken, tBeforeClaim);
            }
            case READY -> toClaimedJob(doc, job, fencingToken, leaseToken, tBeforeClaim);
            case FAILED -> {
                log.error(
                        "Inconsistent job state: claimed jobId={} for already-FAILED documentId={}; failing job only",
                        jobId,
                        docId);
                processingJobs.markFailed(
                        jobId,
                        ownerId,
                        leaseToken,
                        fencingToken,
                        ProcessingErrorCodes.INCONSISTENT_DOCUMENT_STATE,
                        "Processing job could not run because document is already FAILED.",
                        now);
                yield null;
            }
            case PROCESSING -> {
                log.error(
                        "Inconsistent job state: claimed jobId={} for stuck PROCESSING documentId={}; reconciling to FAILED",
                        jobId,
                        docId);
                int updated = processingJobs.markFailed(
                        jobId,
                        ownerId,
                        leaseToken,
                        fencingToken,
                        ProcessingErrorCodes.INCONSISTENT_DOCUMENT_STATE,
                        "Processing job could not run because document was left in PROCESSING state.",
                        now);
                if (updated == 1
                        && !processingJobs.existsByDocumentIdAndOwnerIdAndStateIn(docId, ownerId, ACTIVE_STATES)) {
                    doc.markFailed(ProcessingErrorCodes.SAFE_STUCK_PROCESSING_FAILURE, now);
                    documents.saveAndFlush(doc);
                }
                yield null;
            }
        };
    }

    /** Single-table leaf update inside an explicit transaction; cannot AB-BA deadlock with {@code app.documents}. */
    public int renewLease(ClaimedJob job) {
        int leaseSeconds = (int) Math.max(1L, properties.leaseDuration().toSeconds());
        Integer updated = transactions.execute(status -> processingJobs.renewLease(
                job.jobId(), job.ownerId(), job.leaseToken(), job.fencingToken(), leaseSeconds));
        return updated == null ? 0 : updated;
    }

    /** Fenced completion under parent-first lock order: {@code app.documents} -> {@code app.processing_jobs}. */
    public boolean completeJob(ClaimedJob job, Integer pageCount) {
        return runWithLockRetry("completeJob", job.jobId(), () -> transactions.execute(status -> {
            Optional<DocumentEntity> docOpt =
                    documents.findByIdAndOwnerIdForUpdate(job.documentId(), job.ownerId());
            if (docOpt.isEmpty()) {
                return false;
            }
            Instant now = clock.instant();
            int updated = processingJobs.markCompleted(
                    job.jobId(), job.ownerId(), job.leaseToken(), job.fencingToken(), now);
            if (updated != 1) {
                log.warn("Stale worker skipped markCompleted for jobId={}", job.jobId());
                return false;
            }
            DocumentEntity doc = docOpt.get();
            if (doc.getStatus() == DocumentStatus.PROCESSING) {
                doc.markReady(pageCount, now);
                documents.saveAndFlush(doc);
            } else if (doc.getStatus() == DocumentStatus.READY) {
                doc.refreshReadyMetadata(pageCount, now);
                documents.saveAndFlush(doc);
            } else {
                log.error(
                        "Completed jobId={} found unexpected documentId={} status={}; leaving document unchanged",
                        job.jobId(),
                        job.documentId(),
                        doc.getStatus());
            }
            return true;
        }));
    }

    /** Fenced retry scheduling (30s / 120s) or terminal failure on attempt 3. */
    public boolean recordRetryableFailure(ClaimedJob job, String errorCode, String lastError) {
        if (job.attempts() >= job.maxAttempts()) {
            return recordNonRetryableFailure(
                    job,
                    ProcessingErrorCodes.MAX_ATTEMPTS_EXCEEDED,
                    ProcessingErrorCodes.SAFE_MAX_ATTEMPTS_FAILURE,
                    null);
        }
        return runWithLockRetry("retryJob", job.jobId(), () -> transactions.execute(status -> {
            Optional<DocumentEntity> docOpt =
                    documents.findByIdAndOwnerIdForUpdate(job.documentId(), job.ownerId());
            if (docOpt.isEmpty()) {
                return false;
            }
            Instant now = clock.instant();
            int updated = processingJobs.markRetryWait(
                    job.jobId(),
                    job.ownerId(),
                    job.leaseToken(),
                    job.fencingToken(),
                    errorCode,
                    lastError,
                    now);
            if (updated != 1) {
                log.warn("Stale worker skipped markRetryWait for jobId={}", job.jobId());
                return false;
            }
            DocumentEntity doc = docOpt.get();
            if (doc.getStatus() == DocumentStatus.PROCESSING) {
                doc.resetForRetry(now);
                documents.saveAndFlush(doc);
            }
            // READY and FAILED documents are intentionally preserved untouched.
            return true;
        }));
    }

    /**
     * Durably persists a non-retryable failure while holding a valid unexpired lease:
     * retries the parent-first two-table transaction with bounded backoff while {@code leaseGuard}
     * stays active, then falls back to fenced single-table {@code recordNonRetryableError(...)}.
     */
    public boolean recordNonRetryableFailure(
            ClaimedJob job,
            String errorCode,
            String safeLastError,
            LeaseGuard leaseGuard) {
        if (!ProcessingErrorCodes.isNonRetryable(errorCode)
                && !ProcessingErrorCodes.MAX_ATTEMPTS_EXCEEDED.equals(errorCode)) {
            throw new IllegalArgumentException("Expected non-retryable error code, got: " + errorCode);
        }
        String userMessage = ProcessingErrorCodes.safeUserMessage(errorCode);
        String internalMessage = (safeLastError == null || safeLastError.isBlank()) ? userMessage : safeLastError;

        for (int attempt = 0; attempt <= FAIL_RETRY_BACKOFF_MS.length; attempt++) {
            if (leaseGuard != null && !leaseGuard.canPersistOutcome()) {
                return false;
            }
            try {
                Boolean done = transactions.execute(status -> {
                    Optional<DocumentEntity> docOpt =
                            documents.findByIdAndOwnerIdForUpdate(job.documentId(), job.ownerId());
                    if (docOpt.isEmpty()) {
                        return false;
                    }
                    Instant now = clock.instant();
                    int updated = processingJobs.markFailed(
                            job.jobId(),
                            job.ownerId(),
                            job.leaseToken(),
                            job.fencingToken(),
                            errorCode,
                            internalMessage,
                            now);
                    if (updated != 1) {
                        log.warn("Stale worker skipped markFailed for jobId={}", job.jobId());
                        return false;
                    }
                    applyTerminalFailureToDocument(docOpt.get(), userMessage, now);
                    return true;
                });
                return Boolean.TRUE.equals(done);
            } catch (DeadlockLoserDataAccessException | CannotAcquireLockException ex) {
                log.warn(
                        "Transient lock conflict persisting terminal failure for jobId={} (attempt={})",
                        job.jobId(),
                        attempt + 1);
                if (attempt < FAIL_RETRY_BACKOFF_MS.length) {
                    if (!sleepQuietly(FAIL_RETRY_BACKOFF_MS[attempt])) {
                        break;
                    }
                }
            }
        }

        // Single-table fenced durability fallback so reapExpiredJobs() terminates as FAILED (never RETRY_WAIT).
        if (ProcessingErrorCodes.isNonRetryable(errorCode) && (leaseGuard == null || leaseGuard.canPersistOutcome())) {
            try {
                Integer recorded = transactions.execute(status -> processingJobs.recordNonRetryableError(
                        job.jobId(),
                        job.ownerId(),
                        job.leaseToken(),
                        job.fencingToken(),
                        errorCode,
                        internalMessage));
                if (recorded != null && recorded == 1) {
                    log.warn(
                            "Recorded fenced non-retryable error_code={} on jobId={} for reaper finalization",
                            errorCode,
                            job.jobId());
                }
            } catch (RuntimeException fallbackEx) {
                log.error("Failed fenced single-table error fallback for jobId={}", job.jobId(), fallbackEx);
            }
        }
        return false;
    }

    /**
     * Distinguishes expected concurrent deletion from unexpected cross-schema integrity mismatch
     * when FastAPI returns {@code 404 DOCUMENT_NOT_FOUND}.
     */
    public void handleAiDocumentNotFound(ClaimedJob job, LeaseGuard leaseGuard) {
        Boolean exists = transactions.execute(status ->
                documents.findByIdAndOwnerId(job.documentId(), job.ownerId()).isPresent());
        if (!Boolean.TRUE.equals(exists)) {
            log.info("Document {} was deleted concurrently during jobId={}", job.documentId(), job.jobId());
            return;
        }
        log.error(
                "Integrity mismatch: FastAPI returned 404 DOCUMENT_NOT_FOUND but documentId={} still exists for jobId={}",
                job.documentId(),
                job.jobId());
        recordNonRetryableFailure(
                job,
                ProcessingErrorCodes.INTEGRITY_MISMATCH,
                "AI service could not locate document while app record still exists.",
                leaseGuard);
    }

    /**
     * Sequential per-row parent-first reaper replacing two-table CTE lock-order ambiguity.
     * Evaluates ONLY the current attempt's {@code error_code} (cleared atomically on claim).
     */
    public int reapExpiredJobs() {
        List<ProcessingJobRepository.JobCandidateProjection> candidates =
                processingJobs.peekExpiredJobCandidates(REAPER_CANDIDATE_BATCH_SIZE);
        int reaped = 0;

        for (ProcessingJobRepository.JobCandidateProjection candidate : candidates) {
            try {
                Boolean didReap = transactions.execute(status -> reapSingleExpiredJobInTx(
                        candidate.getId(), candidate.getDocumentId(), candidate.getOwnerId()));
                if (Boolean.TRUE.equals(didReap)) {
                    reaped++;
                }
            } catch (DeadlockLoserDataAccessException | CannotAcquireLockException ex) {
                log.warn("Transient lock conflict while reaping candidate jobId={}", candidate.getId());
            }
        }
        return reaped;
    }

    private boolean reapSingleExpiredJobInTx(UUID jobId, UUID docId, UUID ownerId) {
        Optional<DocumentEntity> docOpt = documents.findByIdAndOwnerIdForUpdateSkipLocked(docId, ownerId);
        if (docOpt.isEmpty()) {
            return false;
        }
        Optional<ProcessingJobEntity> jobOpt =
                processingJobs.lockExpiredRunningJobSkipLocked(jobId, docId, ownerId);
        if (jobOpt.isEmpty()) {
            return false;
        }

        DocumentEntity doc = docOpt.get();
        ProcessingJobEntity job = jobOpt.get();
        Instant now = clock.instant();
        long fence = Objects.requireNonNull(job.getFencingToken(), "running job must have fencingToken");
        UUID lease = Objects.requireNonNull(job.getLeaseToken(), "running job must have leaseToken");
        String currentErrorCode = job.getErrorCode();

        if (ProcessingErrorCodes.isNonRetryable(currentErrorCode)) {
            String preservedError = (job.getLastError() == null || job.getLastError().isBlank())
                    ? ProcessingErrorCodes.safeUserMessage(currentErrorCode)
                    : job.getLastError();
            int updated = processingJobs.reapMarkFailed(
                    jobId, ownerId, lease, fence, currentErrorCode, preservedError, now);
            if (updated == 1) {
                applyTerminalFailureToDocument(doc, ProcessingErrorCodes.safeUserMessage(currentErrorCode), now);
                return true;
            }
            return false;
        }

        if (job.getAttempts() < job.getMaxAttempts() && (job.getAttempts() == 1 || job.getAttempts() == 2)) {
            int updated = processingJobs.reapMarkRetryWait(
                    jobId,
                    ownerId,
                    lease,
                    fence,
                    ProcessingErrorCodes.LEASE_EXPIRED,
                    "Worker lease expired before completion.",
                    now);
            if (updated == 1) {
                if (doc.getStatus() == DocumentStatus.PROCESSING) {
                    doc.resetForRetry(now);
                    documents.saveAndFlush(doc);
                }
                // READY and FAILED documents are intentionally preserved untouched.
                return true;
            }
            return false;
        }

        int updated = processingJobs.reapMarkFailed(
                jobId,
                ownerId,
                lease,
                fence,
                ProcessingErrorCodes.MAX_ATTEMPTS_EXCEEDED,
                "Processing exceeded maximum retry attempts after worker lease expired.",
                now);
        if (updated == 1) {
            applyTerminalFailureToDocument(doc, ProcessingErrorCodes.SAFE_MAX_ATTEMPTS_FAILURE, now);
            return true;
        }
        return false;
    }

    /**
     * Owner-scoped reprocess request:
     * <ul>
     *   <li>{@code READY}: keeps document status {@code READY} (chunks live) and enqueues a new {@code PENDING} job.</li>
     *   <li>{@code FAILED}: transitions {@code FAILED -> UPLOADED} (preserving {@code pageCount}) and enqueues a new {@code PENDING} job.</li>
     *   <li>{@code UPLOADED} / {@code PROCESSING} / active job: throws {@link ProcessingConflictException} (HTTP 409).</li>
     * </ul>
     */
    public DocumentResponse requestReprocess(UUID ownerId, UUID documentId) {
        try {
            return transactions.execute(status -> {
                DocumentEntity doc = documents.findByIdAndOwnerIdForUpdate(documentId, ownerId)
                        .orElseThrow(() -> new DocumentNotFoundException("Document not found."));
                if (doc.getStatus() != DocumentStatus.READY && doc.getStatus() != DocumentStatus.FAILED) {
                    throw new ProcessingConflictException("Document is already queued or currently processing.");
                }
                if (processingJobs.existsByDocumentIdAndOwnerIdAndStateIn(documentId, ownerId, ACTIVE_STATES)) {
                    throw new ProcessingConflictException("A processing job is already active for this document.");
                }
                Instant now = clock.instant();
                if (doc.getStatus() == DocumentStatus.FAILED) {
                    doc.resetForReprocess(now);
                    doc = documents.saveAndFlush(doc);
                }
                // READY documents stay READY throughout reprocessing.
                processingJobs.saveAndFlush(ProcessingJobEntity.pending(doc.getId(), ownerId, now));
                String collectionName = doc.getCollectionId() == null
                        ? null
                        : collections.findByIdAndOwnerId(doc.getCollectionId(), ownerId)
                                .map(c -> c.getName())
                                .orElse(null);
                return DocumentResponse.from(doc, collectionName);
            });
        } catch (DataIntegrityViolationException ex) {
            if (isActiveJobUniqueViolation(ex)) {
                throw new ProcessingConflictException("A processing job is already active for this document.");
            }
            throw ex;
        }
    }

    @Transactional(readOnly = true)
    public ProcessingStatusResponse getStatus(UUID ownerId, UUID documentId) {
        DocumentEntity doc = documents.findByIdAndOwnerId(documentId, ownerId)
                .orElseThrow(() -> new DocumentNotFoundException("Document not found."));
        ProcessingJobEntity latestJob = processingJobs
                .findFirstByDocumentIdAndOwnerIdOrderByCreatedAtDescIdDesc(documentId, ownerId)
                .orElse(null);
        return ProcessingStatusResponse.from(doc, latestJob);
    }

    private void applyTerminalFailureToDocument(DocumentEntity doc, String safeMessage, Instant now) {
        if (doc.getStatus() == DocumentStatus.PROCESSING) {
            doc.markFailed(safeMessage, now);
            documents.saveAndFlush(doc);
        } else if (doc.getStatus() == DocumentStatus.UPLOADED) {
            doc.markFailedFromUploaded(safeMessage, now);
            documents.saveAndFlush(doc);
        }
        // READY and FAILED documents are intentionally preserved untouched (failure_reason and updated_at unchanged).
    }

    private boolean runWithLockRetry(String op, UUID jobId, java.util.function.Supplier<Boolean> txCall) {
        for (int attempt = 1; attempt <= 2; attempt++) {
            try {
                return Boolean.TRUE.equals(txCall.get());
            } catch (DeadlockLoserDataAccessException | CannotAcquireLockException ex) {
                log.warn("Transient lock conflict in {} for jobId={} (attempt={})", op, jobId, attempt);
            }
        }
        return false;
    }

    private static ClaimedJob toClaimedJob(
            DocumentEntity doc,
            ProcessingJobEntity job,
            long fencingToken,
            UUID leaseToken,
            long tBeforeClaim) {
        return new ClaimedJob(
                job.getId(),
                doc.getId(),
                doc.getOwnerId(),
                doc.getFilename(),
                doc.getMediaType(),
                doc.getSizeBytes(),
                doc.getSha256(),
                doc.getStorageKey(),
                job.getAttempts(),
                job.getMaxAttempts(),
                fencingToken,
                leaseToken,
                tBeforeClaim);
    }

    private static boolean isActiveJobUniqueViolation(Throwable error) {
        Throwable cur = error;
        while (cur != null) {
            if (cur instanceof ConstraintViolationException cve) {
                String name = cve.getConstraintName();
                if (SQLSTATE_UNIQUE_VIOLATION.equals(cve.getSQLState())
                        && name != null
                        && name.toLowerCase().contains(ACTIVE_JOB_UNIQUE_INDEX)) {
                    return true;
                }
            } else if (cur instanceof SQLException sqlEx) {
                String msg = sqlEx.getMessage();
                if (SQLSTATE_UNIQUE_VIOLATION.equals(sqlEx.getSQLState())
                        && msg != null
                        && msg.toLowerCase().contains(ACTIVE_JOB_UNIQUE_INDEX)) {
                    return true;
                }
            }
            cur = cur.getCause();
        }
        return false;
    }

    private static boolean sleepQuietly(long millis) {
        try {
            Thread.sleep(millis);
            return true;
        } catch (InterruptedException ex) {
            Thread.currentThread().interrupt();
            return false;
        }
    }
}

