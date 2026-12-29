package com.documind.processing;

import com.documind.document.DocumentEntity;
import com.documind.document.DocumentStatus;
import java.time.Instant;
import java.util.UUID;

/**
 * Public additive processing-status DTO. Intentionally omits {@code storageKey},
 * {@code fencingToken}, {@code leaseToken}, internal URLs, and raw AI diagnostics.
 */
public record ProcessingStatusResponse(
        UUID documentId,
        DocumentStatus documentStatus,
        Integer pageCount,
        String failureReason,
        ProcessingJobState jobState,
        Integer attempts,
        Integer maxAttempts,
        Instant nextRunAt,
        String errorCode,
        Instant updatedAt) {

    public static ProcessingStatusResponse from(DocumentEntity document, ProcessingJobEntity latestJob) {
        if (latestJob == null) {
            return new ProcessingStatusResponse(
                    document.getId(),
                    document.getStatus(),
                    document.getPageCount(),
                    document.getFailureReason(),
                    null,
                    null,
                    null,
                    null,
                    null,
                    document.getUpdatedAt());
        }
        return new ProcessingStatusResponse(
                document.getId(),
                document.getStatus(),
                document.getPageCount(),
                document.getFailureReason(),
                latestJob.getState(),
                latestJob.getAttempts(),
                latestJob.getMaxAttempts(),
                latestJob.getNextRunAt(),
                latestJob.getErrorCode(),
                latestJob.getUpdatedAt());
    }
}

