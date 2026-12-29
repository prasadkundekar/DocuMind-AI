package com.documind.collection;

import jakarta.validation.constraints.Size;

/** Partial update request; {@code null} fields are left unchanged. Never accepts {@code ownerId}. */
public record UpdateCollectionRequest(
        @Size(max = 200, message = "Collection name must be at most 100 characters.")
        String name,

        @Size(max = 1000, message = "Description must be at most 500 characters.")
        String description) {}

