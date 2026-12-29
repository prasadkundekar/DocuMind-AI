package com.documind.document;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.documind.collection.CollectionEntity;
import com.documind.collection.CollectionNotFoundException;
import com.documind.collection.CollectionRepository;
import com.documind.common.InvalidInputException;
import com.documind.processing.ProcessingJobEntity;
import com.documind.processing.ProcessingJobRepository;
import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.lang.reflect.Field;
import java.nio.charset.StandardCharsets;
import java.sql.SQLException;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import org.hibernate.exception.ConstraintViolationException;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.data.domain.PageImpl;
import org.springframework.data.domain.Pageable;
import org.springframework.data.jpa.domain.Specification;
import org.springframework.mock.web.MockMultipartFile;
import org.springframework.transaction.support.TransactionOperations;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;

class DocumentServiceTest {
    private static final Instant T0 = Instant.parse("2026-12-29T10:00:00Z");
    private static final Instant T1 = Instant.parse("2026-12-29T11:00:00Z");
    private static final String SHA = "a".repeat(64);

    private DocumentRepository documentRepo;
    private CollectionRepository collectionRepo;
    private ProcessingJobRepository processingJobRepo;
    private DocumentStorage storage;
    private DocumentContentValidator validator;
    private StorageProperties properties;
    private DocumentService service;
    private UUID ownerId;
    private UUID otherUserId;

    @BeforeEach
    void setUp() {
        documentRepo = mock(DocumentRepository.class);
        collectionRepo = mock(CollectionRepository.class);
        processingJobRepo = mock(ProcessingJobRepository.class);
        storage = mock(DocumentStorage.class);
        validator = mock(DocumentContentValidator.class);
        properties = new StorageProperties("/var/lib/documind/uploads", StorageProperties.DEFAULT_MAX_FILE_BYTES);
        service = new DocumentService(
                documentRepo,
                collectionRepo,
                processingJobRepo,
                storage,
                validator,
                properties,
                TransactionOperations.withoutTransaction(),
                Clock.fixed(T0, ZoneOffset.UTC));
        when(processingJobRepo.saveAndFlush(any(ProcessingJobEntity.class)))
                .thenAnswer(inv -> inv.getArgument(0));
        ownerId = UUID.randomUUID();
        otherUserId = UUID.randomUUID();
    }

    @Test
    void uploadsValidDocumentWithOwnedCollectionAndOmitsStorageKey() throws Exception {
        UUID colId = UUID.randomUUID();
        CollectionEntity col = collection(colId, ownerId, "Contracts");
        MockMultipartFile file = new MockMultipartFile("file", "nda.pdf", "application/octet-stream", "%PDF-1.7\nbody".getBytes(StandardCharsets.US_ASCII));
        StagedObject staged = stubStaged(13L, SHA);

        when(collectionRepo.findByIdAndOwnerId(colId, ownerId)).thenReturn(Optional.of(col));
        when(storage.stage(any(InputStream.class), eq(StorageProperties.DEFAULT_MAX_FILE_BYTES))).thenReturn(staged);
        when(validator.validate(staged, "nda.pdf"))
                .thenReturn(new DocumentContentValidator.ValidatedDocument("nda.pdf", "pdf", DocumentContentValidator.MEDIA_PDF));
        when(documentRepo.existsByOwnerIdAndSha256(ownerId, SHA)).thenReturn(false);
        when(documentRepo.saveAndFlush(any(DocumentEntity.class))).thenAnswer(inv -> {
            DocumentEntity entity = inv.getArgument(0);
            setId(entity, UUID.randomUUID());
            return entity;
        });

        DocumentResponse res = service.upload(ownerId, file, colId);

        assertThat(res.id()).isNotNull();
        assertThat(res.collectionId()).isEqualTo(colId);
        assertThat(res.collectionName()).isEqualTo("Contracts");
        assertThat(res.mediaType()).isEqualTo(DocumentContentValidator.MEDIA_PDF);
        assertThat(res.status()).isEqualTo(DocumentStatus.UPLOADED);
        assertThat(res.sha256()).isEqualTo(SHA);
        assertThat(res.createdAt()).isEqualTo(T0);
        verify(storage).promote(eq(staged), anyString());
        verify(processingJobRepo).saveAndFlush(any(ProcessingJobEntity.class));
        verify(storage, never()).delete(anyString());
    }

    @Test
    void rejectsForeignCollectionBeforeStaging() {
        UUID foreignColId = UUID.randomUUID();
        MockMultipartFile file = new MockMultipartFile("file", "nda.pdf", "application/pdf", "%PDF-1.7\nx".getBytes(StandardCharsets.US_ASCII));
        when(collectionRepo.findByIdAndOwnerId(foreignColId, ownerId)).thenReturn(Optional.empty());

        assertThatThrownBy(() -> service.upload(ownerId, file, foreignColId))
                .isInstanceOf(CollectionNotFoundException.class);
        verify(storage, never()).stage(any(), anyLong());
    }

    @Test
    void preCheckDuplicateRejectsBeforePromotion() {
        MockMultipartFile file = new MockMultipartFile("file", "dup.pdf", "application/pdf", "%PDF-1.7\nx".getBytes(StandardCharsets.US_ASCII));
        StagedObject staged = stubStaged(10L, SHA);
        when(storage.stage(any(), anyLong())).thenReturn(staged);
        when(validator.validate(staged, "dup.pdf"))
                .thenReturn(new DocumentContentValidator.ValidatedDocument("dup.pdf", "pdf", DocumentContentValidator.MEDIA_PDF));
        when(documentRepo.existsByOwnerIdAndSha256(ownerId, SHA)).thenReturn(true);

        assertThatThrownBy(() -> service.upload(ownerId, file, null))
                .isInstanceOf(DuplicateDocumentException.class);
        verify(storage, never()).promote(any(), anyString());
    }

    @Test
    void compensatesPromotedFileOnDuplicateRaceFkRaceAndUnexpectedError() {
        MockMultipartFile file = new MockMultipartFile("file", "race.pdf", "application/pdf", "%PDF-1.7\nx".getBytes(StandardCharsets.US_ASCII));
        StagedObject staged = stubStaged(10L, SHA);
        when(storage.stage(any(), anyLong())).thenReturn(staged);
        when(validator.validate(staged, "race.pdf"))
                .thenReturn(new DocumentContentValidator.ValidatedDocument("race.pdf", "pdf", DocumentContentValidator.MEDIA_PDF));
        when(documentRepo.existsByOwnerIdAndSha256(ownerId, SHA)).thenReturn(false);
        when(documentRepo.saveAndFlush(any(DocumentEntity.class)))
                .thenThrow(new DataIntegrityViolationException("violates unique constraint \"uq_documents_owner_sha256\""))
                .thenThrow(new DataIntegrityViolationException("violates foreign key constraint \"fk_documents_collection_owner\""))
                .thenThrow(new DataIntegrityViolationException("violates check constraint \"chk_documents_size_bytes\""));

        assertThatThrownBy(() -> service.upload(ownerId, file, null))
                .isInstanceOf(DuplicateDocumentException.class);
        assertThatThrownBy(() -> service.upload(ownerId, file, null))
                .isInstanceOf(CollectionNotFoundException.class);
        assertThatThrownBy(() -> service.upload(ownerId, file, null))
                .isInstanceOf(DataIntegrityViolationException.class);

        verify(storage, times(3)).promote(eq(staged), anyString());
        verify(storage, times(3)).delete(anyString());
    }

    @Test
    void detectsConstraintsUsingHibernateMetadataSqlStateAndNestedCauses() {
        MockMultipartFile file = new MockMultipartFile("file", "race.pdf", "application/pdf", "%PDF-1.7\nx".getBytes(StandardCharsets.US_ASCII));
        StagedObject staged = stubStaged(10L, SHA);
        when(storage.stage(any(), anyLong())).thenReturn(staged);
        when(validator.validate(staged, "race.pdf"))
                .thenReturn(new DocumentContentValidator.ValidatedDocument("race.pdf", "pdf", DocumentContentValidator.MEDIA_PDF));
        when(documentRepo.existsByOwnerIdAndSha256(ownerId, SHA)).thenReturn(false);

        ConstraintViolationException quotedSchemaDup = new ConstraintViolationException(
                "duplicate", new SQLException("dup", "23505"), "\"app\".\"UQ_DOCUMENTS_OWNER_SHA256\"");
        ConstraintViolationException wrongSqlState = new ConstraintViolationException(
                "mismatch", new SQLException("fk", "23503"), "uq_documents_owner_sha256");
        ConstraintViolationException prefixOtherConstraint = new ConstraintViolationException(
                "uq_documents_owner_sha256 mentioned in message",
                new SQLException("dup", "23505"),
                "uq_documents_owner_sha256_extra");
        ConstraintViolationException fkConstraint = new ConstraintViolationException(
                "fk", new SQLException("fk", "23503"), "fk_documents_collection_owner");
        DataIntegrityViolationException nestedWrongSqlStateFallback = new DataIntegrityViolationException(
                "wrapper",
                new SQLException("violates unique constraint \"uq_documents_owner_sha256\"", "23503"));
        DataIntegrityViolationException partialTokenFallback = new DataIntegrityViolationException(
                "violates unique constraint \"uq_documents_owner_sha256_v2\"");

        when(documentRepo.saveAndFlush(any(DocumentEntity.class)))
                .thenThrow(new DataIntegrityViolationException("wrap", quotedSchemaDup))
                .thenThrow(new DataIntegrityViolationException("wrap", wrongSqlState))
                .thenThrow(new DataIntegrityViolationException("wrap", prefixOtherConstraint))
                .thenThrow(new DataIntegrityViolationException("wrap", fkConstraint))
                .thenThrow(nestedWrongSqlStateFallback)
                .thenThrow(partialTokenFallback);

        assertThatThrownBy(() -> service.upload(ownerId, file, null))
                .isInstanceOf(DuplicateDocumentException.class);
        assertThatThrownBy(() -> service.upload(ownerId, file, null))
                .isInstanceOf(DataIntegrityViolationException.class);
        assertThatThrownBy(() -> service.upload(ownerId, file, null))
                .isInstanceOf(DataIntegrityViolationException.class);
        assertThatThrownBy(() -> service.upload(ownerId, file, null))
                .isInstanceOf(CollectionNotFoundException.class);
        assertThatThrownBy(() -> service.upload(ownerId, file, null))
                .isInstanceOf(DataIntegrityViolationException.class);
        assertThatThrownBy(() -> service.upload(ownerId, file, null))
                .isInstanceOf(DataIntegrityViolationException.class);

        verify(storage, times(6)).delete(anyString());
    }

    @Test
    void compensatesPromotedFileWhenUploadStreamCloseThrowsAfterPromoteAndPreservesPrimaryError() throws Exception {
        InputStream closeFailingStream = new ByteArrayInputStream("%PDF-1.7\nx".getBytes(StandardCharsets.US_ASCII)) {
            @Override
            public void close() throws IOException {
                throw new IOException("simulated close failure");
            }
        };
        MockMultipartFile file = new MockMultipartFile("file", "close-fail.pdf", "application/pdf", "%PDF-1.7\nx".getBytes(StandardCharsets.US_ASCII)) {
            @Override
            public InputStream getInputStream() {
                return closeFailingStream;
            }
        };
        StagedObject staged = stubStaged(10L, SHA);
        when(storage.stage(any(), anyLong())).thenReturn(staged);
        when(validator.validate(staged, "close-fail.pdf"))
                .thenReturn(new DocumentContentValidator.ValidatedDocument("close-fail.pdf", "pdf", DocumentContentValidator.MEDIA_PDF));
        when(documentRepo.existsByOwnerIdAndSha256(ownerId, SHA)).thenReturn(false);
        doThrow(new StorageException("cleanup failed")).when(storage).delete(anyString());

        assertThatThrownBy(() -> service.upload(ownerId, file, null))
                .isInstanceOf(StorageException.class)
                .hasMessage("Failed to read uploaded file.")
                .hasCauseInstanceOf(IOException.class)
                .hasRootCauseMessage("simulated close failure");

        ArgumentCaptor<String> promotedKey = ArgumentCaptor.forClass(String.class);
        verify(storage).promote(eq(staged), promotedKey.capture());
        verify(storage).delete(promotedKey.getValue());
        verify(documentRepo, never()).saveAndFlush(any(DocumentEntity.class));
    }

    @Test
    @SuppressWarnings("unchecked")
    void listsDocumentsWithBatchedCollectionNamesAndValidatesFilters() throws Exception {
        UUID colId = UUID.randomUUID();
        DocumentEntity d1 = doc(ownerId, colId, "report.pdf", "key1");
        DocumentEntity d2 = doc(ownerId, null, "notes.txt", "key2");
        CollectionEntity col = collection(colId, ownerId, "Finance");

        when(documentRepo.findAll(any(Specification.class), any(Pageable.class)))
                .thenReturn(new PageImpl<>(List.of(d1, d2)));
        when(collectionRepo.findAllByOwnerIdAndIdIn(ownerId, Set.of(colId)))
                .thenReturn(List.of(col));

        var page = service.list(ownerId, 0, 20, "createdAt,desc", "100%_test\\", null, false, "UPLOADED", DocumentContentValidator.MEDIA_PDF);

        assertThat(page.content()).hasSize(2);
        assertThat(page.content().get(0).collectionName()).isEqualTo("Finance");
        assertThat(page.content().get(1).collectionName()).isNull();
        verify(collectionRepo, times(1)).findAllByOwnerIdAndIdIn(ownerId, Set.of(colId));

        assertThat(DocumentSpecifications.escapeLike("100%_test\\")).isEqualTo("100\\%\\_test\\\\");

        assertThatThrownBy(() -> service.list(ownerId, 0, 20, "createdAt,desc", null, colId, true, null, null))
                .isInstanceOf(InvalidInputException.class);
        assertThatThrownBy(() -> service.list(ownerId, 0, 101, "createdAt,desc", null, null, false, null, null))
                .isInstanceOf(InvalidInputException.class);
        assertThatThrownBy(() -> service.list(ownerId, 0, 20, "storageKey,asc", null, null, false, null, null))
                .isInstanceOf(InvalidInputException.class);
        assertThatThrownBy(() -> service.list(ownerId, 0, 20, "createdAt,desc", null, null, false, "UNKNOWN", null))
                .isInstanceOf(InvalidInputException.class);
        assertThatThrownBy(() -> service.list(ownerId, 0, 20, "createdAt,desc", null, null, false, null, "text/html"))
                .isInstanceOf(InvalidInputException.class);
    }

    @Test
    void updatesCollectionAssignmentUnassignsAndSkipsNoOp() throws Exception {
        DocumentService laterService = new DocumentService(
                documentRepo, collectionRepo, processingJobRepo, storage, validator, properties,
                TransactionOperations.withoutTransaction(), Clock.fixed(T1, ZoneOffset.UTC));
        UUID oldColId = UUID.randomUUID();
        UUID newColId = UUID.randomUUID();
        UUID foreignColId = UUID.randomUUID();
        DocumentEntity entity = doc(ownerId, oldColId, "memo.txt", "key1");

        when(documentRepo.findByIdAndOwnerId(entity.getId(), ownerId)).thenReturn(Optional.of(entity));
        when(collectionRepo.findByIdAndOwnerId(oldColId, ownerId)).thenReturn(Optional.of(collection(oldColId, ownerId, "Old")));
        when(collectionRepo.findByIdAndOwnerId(newColId, ownerId)).thenReturn(Optional.of(collection(newColId, ownerId, "New")));
        when(collectionRepo.findByIdAndOwnerId(foreignColId, ownerId)).thenReturn(Optional.empty());
        when(documentRepo.saveAndFlush(entity)).thenReturn(entity);

        // Missing collectionId presence -> 400
        assertThatThrownBy(() -> laterService.update(ownerId, entity.getId(), new UpdateDocumentRequest(null, false)))
                .isInstanceOf(InvalidInputException.class);

        // No-op assignment -> does not write or bump updatedAt
        DocumentResponse same = laterService.update(ownerId, entity.getId(), new UpdateDocumentRequest(oldColId, true));
        assertThat(same.updatedAt()).isEqualTo(T0);
        verify(documentRepo, never()).saveAndFlush(any());

        // Assign to foreign collection -> 404
        assertThatThrownBy(() -> laterService.update(ownerId, entity.getId(), new UpdateDocumentRequest(foreignColId, true)))
                .isInstanceOf(CollectionNotFoundException.class);

        // Reassign to owned collection -> updates
        DocumentResponse moved = laterService.update(ownerId, entity.getId(), new UpdateDocumentRequest(newColId, true));
        assertThat(moved.collectionId()).isEqualTo(newColId);
        assertThat(moved.collectionName()).isEqualTo("New");
        assertThat(moved.updatedAt()).isEqualTo(T1);

        // Explicit null unassigns
        DocumentResponse unassigned = laterService.update(ownerId, entity.getId(), new UpdateDocumentRequest(null, true));
        assertThat(unassigned.collectionId()).isNull();
        assertThat(unassigned.collectionName()).isNull();
    }

    @Test
    void deletesFileOnlyAfterCommitAndNeverOnRollback() throws Exception {
        String key = LocalDocumentStorage.generateStorageKey(ownerId, 2026, 12, "pdf");
        DocumentEntity entity = doc(ownerId, null, "delete-me.pdf", key);
        when(documentRepo.findByIdAndOwnerId(entity.getId(), ownerId)).thenReturn(Optional.of(entity));
        when(documentRepo.findByIdAndOwnerId(entity.getId(), otherUserId)).thenReturn(Optional.empty());

        // Cross-user delete -> 404 (with active synchronization)
        TransactionSynchronizationManager.initSynchronization();
        try {
            assertThatThrownBy(() -> service.delete(otherUserId, entity.getId()))
                    .isInstanceOf(DocumentNotFoundException.class);
            verify(documentRepo, never()).delete(any(DocumentEntity.class));
        } finally {
            TransactionSynchronizationManager.clearSynchronization();
        }

        // Active synchronization: file must NOT be deleted on rollback.
        TransactionSynchronizationManager.initSynchronization();
        try {
            service.delete(ownerId, entity.getId());
            verify(storage, never()).delete(key);
            List<TransactionSynchronization> syncs = TransactionSynchronizationManager.getSynchronizations();
            assertThat(syncs).hasSize(1);
            syncs.get(0).afterCompletion(TransactionSynchronization.STATUS_ROLLED_BACK);
            verify(storage, never()).delete(key);
        } finally {
            TransactionSynchronizationManager.clearSynchronization();
        }

        // Committed synchronization: file IS deleted in afterCommit.
        TransactionSynchronizationManager.initSynchronization();
        try {
            service.delete(ownerId, entity.getId());
            verify(storage, never()).delete(key);
            TransactionSynchronizationManager.getSynchronizations().get(0).afterCommit();
            verify(storage).delete(key);
        } finally {
            TransactionSynchronizationManager.clearSynchronization();
        }
    }

    @Test
    void failsSafelyWhenDeleteCalledWithoutActiveTransactionSynchronization() throws Exception {
        String key = LocalDocumentStorage.generateStorageKey(ownerId, 2026, 12, "pdf");
        DocumentEntity entity = doc(ownerId, null, "no-tx.pdf", key);
        when(documentRepo.findByIdAndOwnerId(entity.getId(), ownerId)).thenReturn(Optional.of(entity));

        assertThatThrownBy(() -> service.delete(ownerId, entity.getId()))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("Active transaction synchronization");

        verify(documentRepo, never()).delete(any(DocumentEntity.class));
        verify(documentRepo, never()).flush();
        verify(storage, never()).delete(anyString());
    }

    @Test
    void swallowsAfterCommitStorageDeletionFailureWithoutFailingCommit() throws Exception {
        String key = LocalDocumentStorage.generateStorageKey(ownerId, 2026, 12, "pdf");
        DocumentEntity entity = doc(ownerId, null, "after-commit-fail.pdf", key);
        when(documentRepo.findByIdAndOwnerId(entity.getId(), ownerId)).thenReturn(Optional.of(entity));
        doThrow(new StorageException("disk offline")).when(storage).delete(key);

        TransactionSynchronizationManager.initSynchronization();
        try {
            service.delete(ownerId, entity.getId());
            TransactionSynchronizationManager.getSynchronizations().get(0).afterCommit();
            verify(storage).delete(key);
        } finally {
            TransactionSynchronizationManager.clearSynchronization();
        }
    }

    @Test
    void opensContentOnlyForOwner() throws Exception {
        String key = LocalDocumentStorage.generateStorageKey(ownerId, 2026, 12, "txt");
        DocumentEntity entity = doc(ownerId, null, "notes.txt", key);
        InputStream stream = new ByteArrayInputStream("abc".getBytes(StandardCharsets.UTF_8));
        when(documentRepo.findByIdAndOwnerId(entity.getId(), ownerId)).thenReturn(Optional.of(entity));
        when(documentRepo.findByIdAndOwnerId(entity.getId(), otherUserId)).thenReturn(Optional.empty());
        when(storage.open(key)).thenReturn(stream);

        DocumentDownload download = service.openContent(ownerId, entity.getId());
        assertThat(download.filename()).isEqualTo("notes.txt");
        assertThat(download.content()).isSameAs(stream);

        assertThatThrownBy(() -> service.openContent(otherUserId, entity.getId()))
                .isInstanceOf(DocumentNotFoundException.class);
    }

    private static StagedObject stubStaged(long size, String sha) {
        return new StagedObject() {
            @Override public String stagingId() { return "stg-1"; }
            @Override public long sizeBytes() { return size; }
            @Override public String sha256() { return sha; }
            @Override public boolean isPromoted() { return false; }
            @Override public InputStream openStream() { return InputStream.nullInputStream(); }
            @Override public void inspectArchive(int maxEntries, ArchiveInspector inspector) {}
            @Override public void close() {}
        };
    }

    private static DocumentEntity doc(UUID ownerId, UUID colId, String filename, String key) throws Exception {
        DocumentEntity e = new DocumentEntity(ownerId, colId, filename, DocumentContentValidator.MEDIA_PDF, 100L, SHA, key, DocumentStatus.UPLOADED, T0);
        setId(e, UUID.randomUUID());
        return e;
    }

    private static CollectionEntity collection(UUID id, UUID ownerId, String name) throws Exception {
        CollectionEntity c = new CollectionEntity(ownerId, name, null, T0);
        Field f = CollectionEntity.class.getDeclaredField("id");
        f.setAccessible(true);
        f.set(c, id);
        return c;
    }

    private static void setId(DocumentEntity entity, UUID id) throws Exception {
        Field f = DocumentEntity.class.getDeclaredField("id");
        f.setAccessible(true);
        f.set(entity, id);
    }
}
