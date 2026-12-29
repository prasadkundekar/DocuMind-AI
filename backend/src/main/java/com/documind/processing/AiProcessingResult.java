package com.documind.processing;

/** Sealed outcome returned by {@link AiDocumentProcessingClient}. */
public sealed interface AiProcessingResult {
    record PersistedSummary(
            String documentId,
            String status,
            Integer pageCount,
            int chunkCount,
            int totalTokens,
            String embeddingModel,
            int embeddingDimension,
            long fencingToken,
            String sha256,
            boolean idempotentReplay,
            long processingMs) {}

    enum FailureCategory {
        RETRYABLE,
        NON_RETRYABLE,
        STALE_FENCE,
        NOT_FOUND
    }

    record Success(PersistedSummary summary) implements AiProcessingResult {}

    record Failure(FailureCategory category, int httpStatus, String errorCode) implements AiProcessingResult {}

    record Cancelled() implements AiProcessingResult {}
}

