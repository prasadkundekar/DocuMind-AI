package com.documind.document;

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
@Table(name = "documents", schema = "app")
public class DocumentEntity {
    @Id
    @GeneratedValue(strategy = GenerationType.UUID)
    @Column(name = "id", nullable = false, updatable = false)
    private UUID id;

    @Column(name = "owner_id", nullable = false, updatable = false)
    private UUID ownerId;

    @Column(name = "collection_id")
    private UUID collectionId;

    @Column(name = "filename", nullable = false, updatable = false)
    private String filename;

    @Column(name = "media_type", nullable = false, updatable = false)
    private String mediaType;

    @Column(name = "size_bytes", nullable = false, updatable = false)
    private long sizeBytes;

    @Column(name = "sha256", nullable = false, updatable = false, length = 64)
    private String sha256;

    @Column(name = "storage_key", nullable = false, unique = true, updatable = false)
    private String storageKey;

    @Enumerated(EnumType.STRING)
    @Column(name = "status", nullable = false)
    private DocumentStatus status = DocumentStatus.UPLOADED;

    @Column(name = "failure_reason")
    private String failureReason;

    @Column(name = "page_count")
    private Integer pageCount;

    @Column(name = "created_at", nullable = false, updatable = false)
    private Instant createdAt;

    @Column(name = "updated_at", nullable = false)
    private Instant updatedAt;

    protected DocumentEntity() {}

    public DocumentEntity(
            UUID ownerId,
            UUID collectionId,
            String filename,
            String mediaType,
            long sizeBytes,
            String sha256,
            String storageKey,
            DocumentStatus status,
            Instant now) {
        this.ownerId = ownerId;
        this.collectionId = collectionId;
        this.filename = filename;
        this.mediaType = mediaType;
        this.sizeBytes = sizeBytes;
        this.sha256 = sha256;
        this.storageKey = storageKey;
        this.status = status;
        this.createdAt = now;
        this.updatedAt = now;
    }

    public UUID getId() {
        return id;
    }

    public UUID getOwnerId() {
        return ownerId;
    }

    public UUID getCollectionId() {
        return collectionId;
    }

    public String getFilename() {
        return filename;
    }

    public String getMediaType() {
        return mediaType;
    }

    public long getSizeBytes() {
        return sizeBytes;
    }

    public String getSha256() {
        return sha256;
    }

    public String getStorageKey() {
        return storageKey;
    }

    public DocumentStatus getStatus() {
        return status;
    }

    public String getFailureReason() {
        return failureReason;
    }

    public Integer getPageCount() {
        return pageCount;
    }

    public Instant getCreatedAt() {
        return createdAt;
    }

    public Instant getUpdatedAt() {
        return updatedAt;
    }

    public void assignCollection(UUID collectionId, Instant now) {
        this.collectionId = collectionId;
        this.updatedAt = Objects.requireNonNull(now, "now must not be null");
    }

    /** Marks an {@code UPLOADED} document as actively processing while preserving {@code pageCount}. */
    public void markProcessing(Instant now) {
        if (this.status != DocumentStatus.UPLOADED) {
            throw new IllegalStateException("Cannot mark document as PROCESSING from status " + this.status + ".");
        }
        this.status = DocumentStatus.PROCESSING;
        this.failureReason = null;
        this.updatedAt = Objects.requireNonNull(now, "now must not be null");
    }

    /** Marks a {@code PROCESSING} document as {@code READY} after chunks have been committed. */
    public void markReady(Integer pageCount, Instant now) {
        if (this.status != DocumentStatus.PROCESSING) {
            throw new IllegalStateException("Cannot mark document as READY from status " + this.status + ".");
        }
        if (pageCount != null && pageCount <= 0) {
            throw new IllegalArgumentException("pageCount must be positive when provided.");
        }
        this.status = DocumentStatus.READY;
        this.pageCount = pageCount;
        this.failureReason = null;
        this.updatedAt = Objects.requireNonNull(now, "now must not be null");
    }

    /** Marks a {@code PROCESSING} document as {@code FAILED}, preserving any prior {@code pageCount}. */
    public void markFailed(String safeFailureReason, Instant now) {
        if (this.status != DocumentStatus.PROCESSING) {
            throw new IllegalStateException("Cannot mark document as FAILED from status " + this.status + ".");
        }
        if (safeFailureReason == null || safeFailureReason.isBlank()) {
            throw new IllegalArgumentException("failureReason must not be blank.");
        }
        this.status = DocumentStatus.FAILED;
        this.failureReason = safeFailureReason.strip();
        this.updatedAt = Objects.requireNonNull(now, "now must not be null");
    }

    /** Marks an {@code UPLOADED} document as {@code FAILED} (e.g. reaper terminal failure), preserving {@code pageCount}. */
    public void markFailedFromUploaded(String safeFailureReason, Instant now) {
        if (this.status != DocumentStatus.UPLOADED) {
            throw new IllegalStateException("Cannot mark document as FAILED from status " + this.status + ".");
        }
        if (safeFailureReason == null || safeFailureReason.isBlank()) {
            throw new IllegalArgumentException("failureReason must not be blank.");
        }
        this.status = DocumentStatus.FAILED;
        this.failureReason = safeFailureReason.strip();
        this.updatedAt = Objects.requireNonNull(now, "now must not be null");
    }

    /** Updates metadata on an already-{@code READY} document after successful reprocessing. */
    public void refreshReadyMetadata(Integer pageCount, Instant now) {
        if (this.status != DocumentStatus.READY) {
            throw new IllegalStateException("Cannot refresh READY metadata from status " + this.status + ".");
        }
        if (pageCount != null && pageCount <= 0) {
            throw new IllegalArgumentException("pageCount must be positive when provided.");
        }
        this.pageCount = pageCount;
        this.failureReason = null;
        this.updatedAt = Objects.requireNonNull(now, "now must not be null");
    }

    /** Returns a {@code PROCESSING} document to {@code UPLOADED} for retry, preserving {@code pageCount}. */
    public void resetForRetry(Instant now) {
        if (this.status != DocumentStatus.PROCESSING) {
            throw new IllegalStateException("Cannot reset document for retry from status " + this.status + ".");
        }
        this.status = DocumentStatus.UPLOADED;
        this.failureReason = null;
        this.updatedAt = Objects.requireNonNull(now, "now must not be null");
    }

    /** Queues a {@code FAILED} or {@code READY} document for reprocessing, preserving {@code pageCount}. */
    public void resetForReprocess(Instant now) {
        if (this.status != DocumentStatus.FAILED && this.status != DocumentStatus.READY) {
            throw new IllegalStateException("Cannot reprocess document from status " + this.status + ".");
        }
        this.status = DocumentStatus.UPLOADED;
        this.failureReason = null;
        this.updatedAt = Objects.requireNonNull(now, "now must not be null");
    }
}

