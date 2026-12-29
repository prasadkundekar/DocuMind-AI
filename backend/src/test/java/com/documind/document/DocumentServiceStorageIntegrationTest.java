package com.documind.document;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import com.documind.collection.CollectionRepository;
import com.documind.processing.ProcessingJobEntity;
import com.documind.processing.ProcessingJobRepository;
import java.io.IOException;
import java.io.InputStream;
import java.lang.reflect.Field;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.Optional;
import java.util.UUID;
import java.util.stream.Stream;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.mock.web.MockMultipartFile;
import org.springframework.transaction.support.TransactionOperations;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;

class DocumentServiceStorageIntegrationTest {
    @TempDir Path tempDir;

    private DocumentRepository documentRepo;
    private LocalDocumentStorage storage;
    private DocumentService service;
    private UUID ownerId;

    @BeforeEach
    void setUp() {
        documentRepo = mock(DocumentRepository.class);
        CollectionRepository collectionRepo = mock(CollectionRepository.class);
        ProcessingJobRepository processingJobRepo = mock(ProcessingJobRepository.class);
        when(processingJobRepo.saveAndFlush(any(ProcessingJobEntity.class)))
                .thenAnswer(inv -> inv.getArgument(0));
        StorageProperties props = new StorageProperties(tempDir.toString(), StorageProperties.DEFAULT_MAX_FILE_BYTES);
        storage = new LocalDocumentStorage(props);
        service = new DocumentService(
                documentRepo,
                collectionRepo,
                processingJobRepo,
                storage,
                new DocumentContentValidator(),
                props,
                TransactionOperations.withoutTransaction(),
                Clock.fixed(Instant.parse("2026-12-29T10:00:00Z"), ZoneOffset.UTC));
        ownerId = UUID.randomUUID();
    }

    @Test
    void uploadStreamsValidatesPromotesAndDownloadsExactBytes() throws Exception {
        byte[] content = "%PDF-1.7\nDocuMind real storage roundtrip.\n".getBytes(StandardCharsets.US_ASCII);
        MockMultipartFile file = new MockMultipartFile("file", "guide.pdf", "application/octet-stream", content);

        DocumentEntity[] savedHolder = new DocumentEntity[1];
        when(documentRepo.existsByOwnerIdAndSha256(any(), any())).thenReturn(false);
        when(documentRepo.saveAndFlush(any(DocumentEntity.class))).thenAnswer(inv -> {
            DocumentEntity e = inv.getArgument(0);
            Field f = DocumentEntity.class.getDeclaredField("id");
            f.setAccessible(true);
            f.set(e, UUID.randomUUID());
            savedHolder[0] = e;
            return e;
        });

        DocumentResponse created = service.upload(ownerId, file, null);
        assertThat(created.mediaType()).isEqualTo(DocumentContentValidator.MEDIA_PDF);
        assertThat(created.sizeBytes()).isEqualTo(content.length);

        try (Stream<Path> staging = Files.list(tempDir.resolve(".staging"))) {
            assertThat(staging.count()).isZero();
        }

        when(documentRepo.findByIdAndOwnerId(created.id(), ownerId)).thenReturn(Optional.of(savedHolder[0]));
        DocumentDownload download = service.openContent(ownerId, created.id());
        try (InputStream in = download.content()) {
            assertThat(in.readAllBytes()).isEqualTo(content);
        }

        // Without transaction synchronization, delete must fail safely and preserve the file.
        assertThatThrownBy(() -> service.delete(ownerId, created.id()))
                .isInstanceOf(IllegalStateException.class);
        assertThat(Files.exists(tempDir.resolve(savedHolder[0].getStorageKey()))).isTrue();

        // Rollback preserves the file; commit removes it.
        TransactionSynchronizationManager.initSynchronization();
        try {
            service.delete(ownerId, created.id());
            TransactionSynchronizationManager.getSynchronizations().get(0)
                    .afterCompletion(TransactionSynchronization.STATUS_ROLLED_BACK);
            assertThat(Files.exists(tempDir.resolve(savedHolder[0].getStorageKey()))).isTrue();
        } finally {
            TransactionSynchronizationManager.clearSynchronization();
        }

        TransactionSynchronizationManager.initSynchronization();
        try {
            service.delete(ownerId, created.id());
            assertThat(Files.exists(tempDir.resolve(savedHolder[0].getStorageKey()))).isTrue();
            TransactionSynchronizationManager.getSynchronizations().get(0).afterCommit();
            assertThat(Files.exists(tempDir.resolve(savedHolder[0].getStorageKey()))).isFalse();
        } finally {
            TransactionSynchronizationManager.clearSynchronization();
        }
    }

    @Test
    void dbFailureCompensatesByDeletingPromotedFileLeavingZeroFiles() throws IOException {
        byte[] content = "MZ Corp legitimate notes.\n".getBytes(StandardCharsets.UTF_8);
        MockMultipartFile file = new MockMultipartFile("file", "mz.txt", "text/plain", content);

        when(documentRepo.existsByOwnerIdAndSha256(any(), any())).thenReturn(false);
        when(documentRepo.saveAndFlush(any(DocumentEntity.class)))
                .thenThrow(new DataIntegrityViolationException("violates unique constraint \"uq_documents_owner_sha256\""));

        assertThatThrownBy(() -> service.upload(ownerId, file, null))
                .isInstanceOf(DuplicateDocumentException.class);

        try (Stream<Path> walk = Files.walk(tempDir)) {
            long regularFiles = walk.filter(Files::isRegularFile).count();
            assertThat(regularFiles).isZero();
        }
    }
}

