package com.documind.document;

import jakarta.persistence.LockModeType;
import java.util.Optional;
import java.util.UUID;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.JpaSpecificationExecutor;
import org.springframework.data.jpa.repository.Lock;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

public interface DocumentRepository
        extends JpaRepository<DocumentEntity, UUID>, JpaSpecificationExecutor<DocumentEntity> {
    Optional<DocumentEntity> findByIdAndOwnerId(UUID id, UUID ownerId);

    boolean existsByOwnerIdAndSha256(UUID ownerId, String sha256);

    /** Parent-first pessimistic lock enforcing global lock order: {@code app.documents} -> {@code app.processing_jobs}. */
    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @Query("SELECT d FROM DocumentEntity d WHERE d.id = :id AND d.ownerId = :ownerId")
    Optional<DocumentEntity> findByIdAndOwnerIdForUpdate(
            @Param("id") UUID id,
            @Param("ownerId") UUID ownerId);

    /** Non-blocking parent-first lock for {@code claim} and {@code reaper} loops. */
    @Query(value = """
            SELECT *
            FROM app.documents
            WHERE id = :id AND owner_id = :ownerId
            FOR UPDATE SKIP LOCKED
            """, nativeQuery = true)
    Optional<DocumentEntity> findByIdAndOwnerIdForUpdateSkipLocked(
            @Param("id") UUID id,
            @Param("ownerId") UUID ownerId);
}

