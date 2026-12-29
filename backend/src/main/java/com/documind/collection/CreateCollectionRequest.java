package com.documind.collection;

import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Size;

/** Never accepts {@code ownerId}; ownership is always derived from the authenticated principal. */
public record CreateCollectionRequest(
        @NotBlank(message = "Collection name is required.")
        @Size(max = 200, message = "Collection name must be at most 100 characters.")
        String name,

        @Size(max = 1000, message = "Description must be at most 500 characters.")
        String description) {}

