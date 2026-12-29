package com.documind.collection;

import java.util.Collection;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.Pageable;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

public interface CollectionRepository extends JpaRepository<CollectionEntity, UUID> {
    Page<CollectionEntity> findAllByOwnerId(UUID ownerId, Pageable pageable);

    Optional<CollectionEntity> findByIdAndOwnerId(UUID id, UUID ownerId);

    List<CollectionEntity> findAllByOwnerIdAndIdIn(UUID ownerId, Collection<UUID> ids);

    boolean existsByOwnerIdAndNameIgnoreCase(UUID ownerId, String name);

    boolean existsByOwnerIdAndNameIgnoreCaseAndIdNot(UUID ownerId, String name, UUID id);

    /**
     * Single grouped count query avoiding N+1 lookups when returning paginated collections.
     * Strictly scoped to {@code ownerId} matching {@code fk_documents_collection_owner}.
     */
    @Query(value = """
            SELECT d.collection_id AS "collectionId", COUNT(*) AS "documentCount"
            FROM app.documents d
            WHERE d.owner_id = :ownerId AND d.collection_id IN (:collectionIds)
            GROUP BY d.collection_id
            """, nativeQuery = true)
    List<CollectionDocumentCount> countDocumentsByCollectionIds(
            @Param("ownerId") UUID ownerId,
            @Param("collectionIds") Collection<UUID> collectionIds);

    interface CollectionDocumentCount {
        UUID getCollectionId();

        long getDocumentCount();
    }
}

