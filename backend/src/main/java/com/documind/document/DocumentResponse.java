package com.documind.document;

import java.time.Instant;
import java.util.UUID;

/** Public document metadata DTO. Intentionally omits {@code storageKey} and filesystem paths. */
public record DocumentResponse(
        UUID id,
        UUID collectionId,
        String collectionName,
        String filename,
        String mediaType,
        long sizeBytes,
        String sha256,
        DocumentStatus status,
        String failureReason,
        Integer pageCount,
        Instant createdAt,
        Instant updatedAt) {

    public static DocumentResponse from(DocumentEntity entity, String collectionName) {
        return new DocumentResponse(
                entity.getId(),
                entity.getCollectionId(),
                collectionName,
                entity.getFilename(),
                entity.getMediaType(),
                entity.getSizeBytes(),
                entity.getSha256(),
                entity.getStatus(),
                entity.getFailureReason(),
                entity.getPageCount(),
                entity.getCreatedAt(),
                entity.getUpdatedAt());
    }
}

