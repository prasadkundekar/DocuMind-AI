package com.documind.collection;

import java.time.Instant;
import java.util.UUID;

public record CollectionResponse(
        UUID id,
        String name,
        String description,
        long documentCount,
        Instant createdAt,
        Instant updatedAt) {

    public static CollectionResponse from(CollectionEntity entity, long documentCount) {
        return new CollectionResponse(
                entity.getId(),
                entity.getName(),
                entity.getDescription(),
                documentCount,
                entity.getCreatedAt(),
                entity.getUpdatedAt());
    }
}

