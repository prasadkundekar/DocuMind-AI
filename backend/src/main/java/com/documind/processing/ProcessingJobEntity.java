package com.documind.processing;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.EnumType;
import jakarta.persistence.Enumerated;
import jakarta.persistence.GeneratedValue;
import jakarta.persistence.GenerationType;
import jakarta.persistence.Id;
import jakarta.persistence.Table;
import java.time.Instant;
import java.util.Objects;
import java.util.UUID;

@Entity
@Table(name = "processing_jobs", schema = "app")
public class ProcessingJobEntity {
    public static final int DEFAULT_MAX_ATTEMPTS = 3;
    public static final int MIN_MAX_ATTEMPTS = 1;
    public static final int MAX_ALLOWED_ATTEMPTS = 10;

    @Id
    @GeneratedValue(strategy = GenerationType.UUID)
    @Column(name = "id", nullable = false, updatable = false)
    private UUID id;

    @Column(name = "document_id", nullable = false, updatable = false)
    private UUID documentId;

    @Column(name = "owner_id", nullable = false, updatable = false)
    private UUID ownerId;

    @Enumerated(EnumType.STRING)
    @Column(name = "state", nullable = false)
    private ProcessingJobState state = ProcessingJobState.PENDING;

    @Column(name = "attempts", nullable = false)
    private int attempts;

    @Column(name = "max_attempts", nullable = false, updatable = false)
    private int maxAttempts = DEFAULT_MAX_ATTEMPTS;

    @Column(name = "fencing_token")
    private Long fencingToken;

    @Column(name = "lease_token")
    private UUID leaseToken;

    @Column(name = "locked_at")
    private Instant lockedAt;

    @Column(name = "lease_expires_at")
    private Instant leaseExpiresAt;

    @Column(name = "next_run_at", nullable = false)
    private Instant nextRunAt;

    @Column(name = "last_error")
    private String lastError;

    @Column(name = "error_code")
    private String errorCode;

    @Column(name = "completed_at")
    private Instant completedAt;

    @Column(name = "created_at", nullable = false, updatable = false)
    private Instant createdAt;

    @Column(name = "updated_at", nullable = false)
    private Instant updatedAt;

    protected ProcessingJobEntity() {}

    public ProcessingJobEntity(UUID documentId, UUID ownerId, int maxAttempts, Instant now) {
        this.documentId = Objects.requireNonNull(documentId, "documentId must not be null");
        this.ownerId = Objects.requireNonNull(ownerId, "ownerId must not be null");
        if (maxAttempts < MIN_MAX_ATTEMPTS || maxAttempts > MAX_ALLOWED_ATTEMPTS) {
            throw new IllegalArgumentException(
                    "maxAttempts must be between " + MIN_MAX_ATTEMPTS + " and " + MAX_ALLOWED_ATTEMPTS + ".");
        }
        Instant timestamp = Objects.requireNonNull(now, "now must not be null");
        this.state = ProcessingJobState.PENDING;
        this.attempts = 0;
        this.maxAttempts = maxAttempts;
        this.nextRunAt = timestamp;
        this.createdAt = timestamp;
        this.updatedAt = timestamp;
    }

    public static ProcessingJobEntity pending(UUID documentId, UUID ownerId, Instant now) {
        return new ProcessingJobEntity(documentId, ownerId, DEFAULT_MAX_ATTEMPTS, now);
    }

    public static ProcessingJobEntity pending(UUID documentId, UUID ownerId, int maxAttempts, Instant now) {
        return new ProcessingJobEntity(documentId, ownerId, maxAttempts, now);
    }

    public UUID getId() {
        return id;
    }

    public UUID getDocumentId() {
        return documentId;
    }

    public UUID getOwnerId() {
        return ownerId;
    }

    public ProcessingJobState getState() {
        return state;
    }

    public int getAttempts() {
        return attempts;
    }

    public int getMaxAttempts() {
        return maxAttempts;
    }

    public Long getFencingToken() {
        return fencingToken;
    }

    public UUID getLeaseToken() {
        return leaseToken;
    }

    public Instant getLockedAt() {
        return lockedAt;
    }

    public Instant getLeaseExpiresAt() {
        return leaseExpiresAt;
    }

    public Instant getNextRunAt() {
        return nextRunAt;
    }

    public String getLastError() {
        return lastError;
    }

    public String getErrorCode() {
        return errorCode;
    }

    public Instant getCompletedAt() {
        return completedAt;
    }

    public Instant getCreatedAt() {
        return createdAt;
    }

    public Instant getUpdatedAt() {
        return updatedAt;
    }

    public boolean isTerminal() {
        return state == ProcessingJobState.COMPLETED || state == ProcessingJobState.FAILED;
    }
}

