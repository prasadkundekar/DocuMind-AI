package com.documind.document;

import java.util.UUID;

/** Presence-aware update DTO. Only {@code collectionId} is mutable in Phase 3 (filenames are immutable). */
public record UpdateDocumentRequest(UUID collectionId, boolean collectionIdPresent) {}

