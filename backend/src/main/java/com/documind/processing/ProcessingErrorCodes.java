package com.documind.processing;

import java.util.Set;

/** Single source of truth for non-retryable processing error codes and curated public messages. */
public final class ProcessingErrorCodes {
    public static final String AI_AUTH_ERROR = "AI_AUTH_ERROR";
    public static final String CORRUPT_DOCUMENT = "CORRUPT_DOCUMENT";
    public static final String ENCRYPTED_DOCUMENT = "ENCRYPTED_DOCUMENT";
    public static final String CHECKSUM_MISMATCH = "CHECKSUM_MISMATCH";
    public static final String INVALID_ENCODING = "INVALID_ENCODING";
    public static final String EMPTY_EXTRACTED_TEXT = "EMPTY_EXTRACTED_TEXT";
    public static final String EXTRACTION_LIMIT_EXCEEDED = "EXTRACTION_LIMIT_EXCEEDED";
    public static final String UNSUPPORTED_MEDIA_TYPE = "UNSUPPORTED_MEDIA_TYPE";
    public static final String DOCUMENT_TOO_LARGE = "DOCUMENT_TOO_LARGE";
    public static final String INVALID_REQUEST = "INVALID_REQUEST";
    public static final String INGESTION_MODEL_CONFLICT = "INGESTION_MODEL_CONFLICT";
    public static final String INTEGRITY_MISMATCH = "INTEGRITY_MISMATCH";
    public static final String STORAGE_ERROR = "STORAGE_ERROR";
    public static final String INCONSISTENT_DOCUMENT_STATE = "INCONSISTENT_DOCUMENT_STATE";

    public static final String INVALID_AI_RESPONSE = "INVALID_AI_RESPONSE";
    public static final String LEASE_EXPIRED = "LEASE_EXPIRED";
    public static final String MAX_ATTEMPTS_EXCEEDED = "MAX_ATTEMPTS_EXCEEDED";
    public static final String AI_SERVICE_ERROR = "AI_SERVICE_ERROR";

    public static final Set<String> NON_RETRYABLE_ERROR_CODES = Set.of(
            AI_AUTH_ERROR,
            CORRUPT_DOCUMENT,
            ENCRYPTED_DOCUMENT,
            CHECKSUM_MISMATCH,
            INVALID_ENCODING,
            EMPTY_EXTRACTED_TEXT,
            EXTRACTION_LIMIT_EXCEEDED,
            UNSUPPORTED_MEDIA_TYPE,
            DOCUMENT_TOO_LARGE,
            INVALID_REQUEST,
            INGESTION_MODEL_CONFLICT,
            INTEGRITY_MISMATCH,
            STORAGE_ERROR,
            INCONSISTENT_DOCUMENT_STATE);

    public static final String SAFE_GENERIC_FAILURE =
            "Document processing failed. You can retry processing.";
    public static final String SAFE_MAX_ATTEMPTS_FAILURE =
            "Document processing failed after multiple attempts. You can retry processing.";
    public static final String SAFE_STUCK_PROCESSING_FAILURE =
            "Document processing was interrupted in an inconsistent state. You can retry processing.";

    private ProcessingErrorCodes() {}

    public static boolean isNonRetryable(String code) {
        return code != null && NON_RETRYABLE_ERROR_CODES.contains(code);
    }

    /** Curated user-facing messages only; never echoes raw AI service details or filesystem paths. */
    public static String safeUserMessage(String code) {
        if (code == null) {
            return SAFE_GENERIC_FAILURE;
        }
        return switch (code) {
            case AI_AUTH_ERROR ->
                "Document processing could not be completed due to a service configuration error.";
            case CORRUPT_DOCUMENT ->
                "The document appears to be corrupted or unreadable.";
            case ENCRYPTED_DOCUMENT ->
                "Password-protected or encrypted documents cannot be processed.";
            case CHECKSUM_MISMATCH ->
                "Document integrity verification failed during processing.";
            case INVALID_ENCODING ->
                "The text document must use valid UTF-8 encoding.";
            case EMPTY_EXTRACTED_TEXT ->
                "No readable text could be extracted from this document.";
            case EXTRACTION_LIMIT_EXCEEDED ->
                "This document exceeds processing limits for text or page count.";
            case UNSUPPORTED_MEDIA_TYPE ->
                "This document format is not supported for processing.";
            case DOCUMENT_TOO_LARGE ->
                "This document exceeds the maximum supported file size.";
            case STORAGE_ERROR ->
                "Document file could not be read for processing.";
            case INTEGRITY_MISMATCH, INGESTION_MODEL_CONFLICT ->
                "Document processing encountered a consistency conflict. Please contact support.";
            case INCONSISTENT_DOCUMENT_STATE ->
                SAFE_STUCK_PROCESSING_FAILURE;
            case MAX_ATTEMPTS_EXCEEDED ->
                SAFE_MAX_ATTEMPTS_FAILURE;
            default -> SAFE_GENERIC_FAILURE;
        };
    }
}

