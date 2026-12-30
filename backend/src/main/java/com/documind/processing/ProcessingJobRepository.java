package com.documind.processing;

import java.time.Instant;
import java.util.Collection;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Modifying;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;
import org.springframework.transaction.annotation.Transactional;

public interface ProcessingJobRepository extends JpaRepository<ProcessingJobEntity, UUID> {
    interface JobCandidateProjection {
        UUID getId();

        UUID getDocumentId();

        UUID getOwnerId();
    }

    Optional<ProcessingJobEntity> findByIdAndOwnerId(UUID id, UUID ownerId);

    Optional<ProcessingJobEntity> findFirstByDocumentIdAndOwnerIdOrderByCreatedAtDescIdDesc(
            UUID documentId, UUID ownerId);

    boolean existsByDocumentIdAndOwnerIdAndStateIn(
            UUID documentId, UUID ownerId, Collection<ProcessingJobState> states);

    /** Unlocked peek of eligible jobs for parent-first worker claiming (zero locks acquired). */
    @Query(value = """
            SELECT j.id AS "id", j.document_id AS "documentId", j.owner_id AS "ownerId"
            FROM app.processing_jobs j
            WHERE j.state IN ('PENDING', 'RETRY_WAIT')
              AND j.attempts < j.max_attempts
              AND j.next_run_at <= now()
            ORDER BY j.next_run_at ASC, j.created_at ASC
            LIMIT :limit
            """, nativeQuery = true)
    List<JobCandidateProjection> peekEligibleJobCandidates(@Param("limit") int limit);

    /**
     * Claims a specific job AFTER the caller has already locked {@code app.documents}
     * (strict parent -> child lock order). Atomically clears attempt-scoped diagnostic fields
     * ({@code error_code}, {@code last_error}, {@code completed_at}) so prior-attempt metadata
     * can never leak into the new attempt.
     */
    @Query(value = """
            WITH locked_job AS (
                SELECT id
                FROM app.processing_jobs
                WHERE id = :jobId
                  AND document_id = :documentId
                  AND owner_id = :ownerId
                  AND state IN ('PENDING', 'RETRY_WAIT')
                  AND attempts < max_attempts
                  AND next_run_at <= now()
                FOR UPDATE SKIP LOCKED
            )
            UPDATE app.processing_jobs j
            SET state = 'RUNNING',
                attempts = j.attempts + 1,
                fencing_token = nextval('app.processing_fence_seq'),
                lease_token = :leaseToken,
                locked_at = now(),
                lease_expires_at = now() + make_interval(secs => :leaseSeconds),
                error_code = NULL,
                last_error = NULL,
                completed_at = NULL,
                updated_at = now()
            FROM locked_job l
            WHERE j.id = l.id
            RETURNING j.*
            """, nativeQuery = true)
    Optional<ProcessingJobEntity> claimSpecificJob(
            @Param("jobId") UUID jobId,
            @Param("documentId") UUID documentId,
            @Param("ownerId") UUID ownerId,
            @Param("leaseToken") UUID leaseToken,
            @Param("leaseSeconds") int leaseSeconds);

    /** Unlocked peek of expired {@code RUNNING} jobs for parent-first reaping (zero locks acquired). */
    @Query(value = """
            SELECT j.id AS "id", j.document_id AS "documentId", j.owner_id AS "ownerId"
            FROM app.processing_jobs j
            WHERE j.state = 'RUNNING'
              AND j.lease_expires_at <= now()
            ORDER BY j.lease_expires_at ASC
            LIMIT :limit
            """, nativeQuery = true)
    List<JobCandidateProjection> peekExpiredJobCandidates(@Param("limit") int limit);

    /**
     * Re-locks and re-validates an expired {@code RUNNING} job AFTER the caller has already locked
     * {@code app.documents} (strict parent -> child lock order). Uses {@code clock_timestamp()} so
     * a reaper transaction that started before expiry still sees leases expired by current DB time.
     */
    @Query(value = """
            SELECT *
            FROM app.processing_jobs
            WHERE id = :jobId
              AND document_id = :documentId
              AND owner_id = :ownerId
              AND state = 'RUNNING'
              AND lease_expires_at <= clock_timestamp()
            FOR UPDATE SKIP LOCKED
            """, nativeQuery = true)
    Optional<ProcessingJobEntity> lockExpiredRunningJobSkipLocked(
            @Param("jobId") UUID jobId,
            @Param("documentId") UUID documentId,
            @Param("ownerId") UUID ownerId);

    /**
     * Single-table fenced durability fallback for non-retryable errors. Cannot AB-BA deadlock
     * with {@code app.documents}, never overwrites a superseded attempt, refuses leases expired
     * by current DB wall-clock time ({@code clock_timestamp()}) even after row-lock waits, and
     * stamps {@code updated_at} with the actual wall-clock write time.
     */
    @Transactional
    @Modifying(flushAutomatically = true, clearAutomatically = true)
    @Query(value = """
            UPDATE app.processing_jobs
            SET error_code = :errorCode,
                last_error = :lastError,
                updated_at = clock_timestamp()
            WHERE id = :jobId
              AND owner_id = :ownerId
              AND lease_token = :leaseToken
              AND fencing_token = :fencingToken
              AND state = 'RUNNING'
              AND lease_expires_at > clock_timestamp()
            """, nativeQuery = true)
    int recordNonRetryableError(
            @Param("jobId") UUID jobId,
            @Param("ownerId") UUID ownerId,
            @Param("leaseToken") UUID leaseToken,
            @Param("fencingToken") long fencingToken,
            @Param("errorCode") String errorCode,
            @Param("lastError") String lastError);

    /**
     * Atomically claims the next eligible job using {@code FOR UPDATE SKIP LOCKED}, increments
     * {@code attempts}, assigns a fresh monotonic {@code fencing_token} from
     * {@code app.processing_fence_seq}, and sets lease timestamps using PostgreSQL's authoritative
     * clock to eliminate worker-to-DB clock skew.
     */
    @Query(value = """
            WITH candidate AS (
                SELECT j.id
                FROM app.processing_jobs j
                WHERE j.state IN ('PENDING', 'RETRY_WAIT')
                  AND j.attempts < j.max_attempts
                  AND j.next_run_at <= now()
                ORDER BY j.next_run_at ASC, j.created_at ASC
                LIMIT 1
                FOR UPDATE SKIP LOCKED
            ),
            claimed AS (
                UPDATE app.processing_jobs j
                SET state = 'RUNNING',
                    attempts = j.attempts + 1,
                    fencing_token = nextval('app.processing_fence_seq'),
                    lease_token = :leaseToken,
                    locked_at = now(),
                    lease_expires_at = now() + make_interval(secs => :leaseSeconds),
                    updated_at = now()
                FROM candidate c
                WHERE j.id = c.id
                RETURNING j.*
            )
            SELECT * FROM claimed
            """, nativeQuery = true)
    Optional<ProcessingJobEntity> claimNextJob(
            @Param("leaseToken") UUID leaseToken,
            @Param("leaseSeconds") int leaseSeconds);

    /**
     * Renews an active lease only while it is still unexpired under current DB wall-clock time
     * ({@code lease_expires_at > clock_timestamp()}), and extends {@code lease_expires_at} and
     * {@code updated_at} from {@code clock_timestamp()} so the new DB lease window always reflects
     * actual renewal time (even inside long transactions or after row-lock waits) and never falls
     * behind the worker's monotonic {@code tBeforeRenew + (leaseDuration - safetyMargin)} guard.
     */
    @Transactional
    @Modifying(flushAutomatically = true, clearAutomatically = true)
    @Query(value = """
            UPDATE app.processing_jobs
            SET lease_expires_at = clock_timestamp() + make_interval(secs => :leaseSeconds),
                updated_at = clock_timestamp()
            WHERE id = :jobId
              AND owner_id = :ownerId
              AND lease_token = :leaseToken
              AND fencing_token = :fencingToken
              AND state = 'RUNNING'
              AND lease_expires_at > clock_timestamp()
            """, nativeQuery = true)
    int renewLease(
            @Param("jobId") UUID jobId,
            @Param("ownerId") UUID ownerId,
            @Param("leaseToken") UUID leaseToken,
            @Param("fencingToken") long fencingToken,
            @Param("leaseSeconds") int leaseSeconds);

    /**
     * Fenced completion update for live workers: clears lease fields while retaining
     * {@code fencing_token}, and rejects leases expired by wall-clock time even after lock waits.
     */
    @Modifying(flushAutomatically = true, clearAutomatically = true)
    @Query(value = """
            UPDATE app.processing_jobs
            SET state = 'COMPLETED',
                lease_token = NULL,
                locked_at = NULL,
                lease_expires_at = NULL,
                error_code = NULL,
                last_error = NULL,
                completed_at = :now,
                updated_at = :now
            WHERE id = :jobId
              AND owner_id = :ownerId
              AND lease_token = :leaseToken
              AND fencing_token = :fencingToken
              AND state = 'RUNNING'
              AND lease_expires_at > clock_timestamp()
            """, nativeQuery = true)
    int markCompleted(
            @Param("jobId") UUID jobId,
            @Param("ownerId") UUID ownerId,
            @Param("leaseToken") UUID leaseToken,
            @Param("fencingToken") long fencingToken,
            @Param("now") Instant now);

    /**
     * Fenced retry scheduling for live workers enforcing the approved three-total-attempt backoff
     * policy: attempt 1 retries after 30 seconds, attempt 2 retries after 120 seconds, and attempt 3
     * must transition to {@code FAILED} via {@link #markFailed}. Rejects expired leases.
     */
    @Modifying(flushAutomatically = true, clearAutomatically = true)
    @Query(value = """
            UPDATE app.processing_jobs
            SET state = 'RETRY_WAIT',
                lease_token = NULL,
                locked_at = NULL,
                lease_expires_at = NULL,
                error_code = :errorCode,
                last_error = :lastError,
                next_run_at = CASE
                    WHEN attempts = 1 THEN now() + interval '30 seconds'
                    WHEN attempts = 2 THEN now() + interval '120 seconds'
                END,
                completed_at = NULL,
                updated_at = :now
            WHERE id = :jobId
              AND owner_id = :ownerId
              AND lease_token = :leaseToken
              AND fencing_token = :fencingToken
              AND state = 'RUNNING'
              AND lease_expires_at > clock_timestamp()
              AND attempts < max_attempts
              AND attempts IN (1, 2)
            """, nativeQuery = true)
    int markRetryWait(
            @Param("jobId") UUID jobId,
            @Param("ownerId") UUID ownerId,
            @Param("leaseToken") UUID leaseToken,
            @Param("fencingToken") long fencingToken,
            @Param("errorCode") String errorCode,
            @Param("lastError") String lastError,
            @Param("now") Instant now);

    /**
     * Fenced terminal failure update for live workers: clears lease fields while retaining
     * {@code fencing_token}, and rejects leases expired by wall-clock time even after lock waits.
     */
    @Modifying(flushAutomatically = true, clearAutomatically = true)
    @Query(value = """
            UPDATE app.processing_jobs
            SET state = 'FAILED',
                lease_token = NULL,
                locked_at = NULL,
                lease_expires_at = NULL,
                error_code = :errorCode,
                last_error = :lastError,
                completed_at = :now,
                updated_at = :now
            WHERE id = :jobId
              AND owner_id = :ownerId
              AND lease_token = :leaseToken
              AND fencing_token = :fencingToken
              AND state = 'RUNNING'
              AND lease_expires_at > clock_timestamp()
            """, nativeQuery = true)
    int markFailed(
            @Param("jobId") UUID jobId,
            @Param("ownerId") UUID ownerId,
            @Param("leaseToken") UUID leaseToken,
            @Param("fencingToken") long fencingToken,
            @Param("errorCode") String errorCode,
            @Param("lastError") String lastError,
            @Param("now") Instant now);

    /**
     * Reaper-only fenced retry scheduling for expired leases ({@code lease_expires_at <= clock_timestamp()}).
     * Complementary with live-worker {@link #markRetryWait} ({@code > clock_timestamp()}).
     */
    @Modifying(flushAutomatically = true, clearAutomatically = true)
    @Query(value = """
            UPDATE app.processing_jobs
            SET state = 'RETRY_WAIT',
                lease_token = NULL,
                locked_at = NULL,
                lease_expires_at = NULL,
                error_code = :errorCode,
                last_error = :lastError,
                next_run_at = CASE
                    WHEN attempts = 1 THEN now() + interval '30 seconds'
                    WHEN attempts = 2 THEN now() + interval '120 seconds'
                END,
                completed_at = NULL,
                updated_at = :now
            WHERE id = :jobId
              AND owner_id = :ownerId
              AND lease_token = :leaseToken
              AND fencing_token = :fencingToken
              AND state = 'RUNNING'
              AND lease_expires_at <= clock_timestamp()
              AND attempts < max_attempts
              AND attempts IN (1, 2)
            """, nativeQuery = true)
    int reapMarkRetryWait(
            @Param("jobId") UUID jobId,
            @Param("ownerId") UUID ownerId,
            @Param("leaseToken") UUID leaseToken,
            @Param("fencingToken") long fencingToken,
            @Param("errorCode") String errorCode,
            @Param("lastError") String lastError,
            @Param("now") Instant now);

    /**
     * Reaper-only fenced terminal failure update for expired leases
     * ({@code lease_expires_at <= clock_timestamp()}). Complementary with live-worker
     * {@link #markFailed} ({@code > clock_timestamp()}).
     */
    @Modifying(flushAutomatically = true, clearAutomatically = true)
    @Query(value = """
            UPDATE app.processing_jobs
            SET state = 'FAILED',
                lease_token = NULL,
                locked_at = NULL,
                lease_expires_at = NULL,
                error_code = :errorCode,
                last_error = :lastError,
                completed_at = :now,
                updated_at = :now
            WHERE id = :jobId
              AND owner_id = :ownerId
              AND lease_token = :leaseToken
              AND fencing_token = :fencingToken
              AND state = 'RUNNING'
              AND lease_expires_at <= clock_timestamp()
            """, nativeQuery = true)
    int reapMarkFailed(
            @Param("jobId") UUID jobId,
            @Param("ownerId") UUID ownerId,
            @Param("leaseToken") UUID leaseToken,
            @Param("fencingToken") long fencingToken,
            @Param("errorCode") String errorCode,
            @Param("lastError") String lastError,
            @Param("now") Instant now);

    /**
     * Atomically reaps expired {@code RUNNING} leases across both {@code app.processing_jobs} and
     * {@code app.documents} inside one statement using the approved three-total-attempt policy:
     * attempt 1 retries after 30 seconds, attempt 2 retries after 120 seconds, and attempt 3 (or
     * {@code attempts >= max_attempts}) transitions to terminal {@code FAILED}. Preserves
     * {@code page_count} and never touches previously committed chunks in {@code ai.document_chunks}.
     */
    @Modifying(flushAutomatically = true, clearAutomatically = true)
    @Query(value = """
            WITH expired AS (
                SELECT id, document_id, owner_id, attempts, max_attempts
                FROM app.processing_jobs
                WHERE state = 'RUNNING'
                  AND lease_expires_at <= now()
                FOR UPDATE SKIP LOCKED
            ),
            updated_jobs AS (
                UPDATE app.processing_jobs j
                SET state = CASE
                        WHEN e.attempts < e.max_attempts AND e.attempts IN (1, 2) THEN 'RETRY_WAIT'
                        ELSE 'FAILED'
                    END,
                    lease_token = NULL,
                    locked_at = NULL,
                    lease_expires_at = NULL,
                    error_code = CASE
                        WHEN e.attempts < e.max_attempts AND e.attempts IN (1, 2) THEN 'LEASE_EXPIRED'
                        ELSE 'MAX_ATTEMPTS_EXCEEDED'
                    END,
                    last_error = CASE
                        WHEN e.attempts < e.max_attempts AND e.attempts IN (1, 2)
                            THEN 'Worker lease expired before completion.'
                        ELSE 'Processing exceeded maximum retry attempts after worker lease expired.'
                    END,
                    next_run_at = CASE
                        WHEN e.attempts < e.max_attempts AND e.attempts = 1 THEN now() + interval '30 seconds'
                        WHEN e.attempts < e.max_attempts AND e.attempts = 2 THEN now() + interval '120 seconds'
                        ELSE j.next_run_at
                    END,
                    completed_at = CASE
                        WHEN e.attempts < e.max_attempts AND e.attempts IN (1, 2) THEN NULL
                        ELSE now()
                    END,
                    updated_at = now()
                FROM expired e
                WHERE j.id = e.id
                RETURNING j.document_id, j.owner_id, j.state
            )
            UPDATE app.documents d
            SET status = CASE WHEN u.state = 'RETRY_WAIT' THEN 'UPLOADED' ELSE 'FAILED' END,
                failure_reason = CASE
                    WHEN u.state = 'RETRY_WAIT' THEN NULL
                    ELSE 'Document processing failed after multiple attempts. You can retry processing.'
                END,
                updated_at = now()
            FROM updated_jobs u
            WHERE d.id = u.document_id AND d.owner_id = u.owner_id
            """, nativeQuery = true)
    int reapExpiredJobs();
}

