package com.documind.document;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.documind.common.InvalidInputException;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class LocalDocumentStorageTest {
    @TempDir Path tempDir;
    private LocalDocumentStorage storage;

    @BeforeEach
    void setUp() {
        storage = new LocalDocumentStorage(tempDir);
    }

    @Test
    void stagesComputesSha256AndDiscardsUnpromotedFileOnClose() throws Exception {
        byte[] content = "hello documind".getBytes(StandardCharsets.UTF_8);
        String expectedSha = HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(content));

        Path stagingDir = tempDir.resolve(".staging");
        String stagingId;
        try (StagedObject staged = storage.stage(new ByteArrayInputStream(content), 1024)) {
            stagingId = staged.stagingId();
            assertThat(staged.sizeBytes()).isEqualTo(content.length);
            assertThat(staged.sha256()).isEqualTo(expectedSha);
            assertThat(staged.isPromoted()).isFalse();
            assertThat(Files.exists(stagingDir.resolve(stagingId + ".part"))).isTrue();
        }
        assertThat(Files.exists(stagingDir.resolve(stagingId + ".part"))).isFalse();
    }

    @Test
    void promotesAtomicallyAndClosingPromotedObjectDoesNotDeleteIt() throws IOException {
        byte[] content = "%PDF-1.7\nhello".getBytes(StandardCharsets.US_ASCII);
        String key = LocalDocumentStorage.generateStorageKey(UUID.randomUUID(), 2026, 12, "pdf");

        try (StagedObject staged = storage.stage(new ByteArrayInputStream(content), 1024)) {
            storage.promote(staged, key);
            assertThat(staged.isPromoted()).isTrue();
        }

        try (InputStream in = storage.open(key)) {
            assertThat(in.readAllBytes()).isEqualTo(content);
        }

        storage.delete(key);
        // Deleting again is idempotent.
        storage.delete(key);
        assertThat(Files.exists(tempDir.resolve(key))).isFalse();
    }

    @Test
    void promoteRefusesToOverwriteExistingObjectAndDiscardsStagingFile() throws IOException {
        byte[] original = "original-content".getBytes(StandardCharsets.UTF_8);
        byte[] colliding = "colliding-content".getBytes(StandardCharsets.UTF_8);
        String key = LocalDocumentStorage.generateStorageKey(UUID.randomUUID(), 2026, 12, "txt");

        try (StagedObject first = storage.stage(new ByteArrayInputStream(original), 1024)) {
            storage.promote(first, key);
        }

        Path stagingFile;
        try (StagedObject second = storage.stage(new ByteArrayInputStream(colliding), 1024)) {
            stagingFile = tempDir.resolve(".staging").resolve(second.stagingId() + ".part");
            assertThatThrownBy(() -> storage.promote(second, key))
                    .isInstanceOf(StorageObjectAlreadyExistsException.class);
            assertThat(second.isPromoted()).isFalse();
        }

        // Original content preserved and failed staging file discarded.
        assertThat(Files.exists(stagingFile)).isFalse();
        try (InputStream in = storage.open(key)) {
            assertThat(in.readAllBytes()).isEqualTo(original);
        }
    }

    @Test
    void unsupportedHardLinksFailClosedWithoutFallbackOrOverwritingTarget() throws IOException {
        var failingOps = new LocalDocumentStorage.LinkOps(
                (target, existing) -> {
                    throw new UnsupportedOperationException("Hard links not supported");
                },
                Files::deleteIfExists);
        LocalDocumentStorage noLinkStorage = new LocalDocumentStorage(tempDir, failingOps);
        String key = LocalDocumentStorage.generateStorageKey(UUID.randomUUID(), 2026, 12, "txt");

        Path stagingFile;
        try (StagedObject staged = noLinkStorage.stage(
                new ByteArrayInputStream("data".getBytes(StandardCharsets.UTF_8)), 1024)) {
            stagingFile = tempDir.resolve(".staging").resolve(staged.stagingId() + ".part");
            assertThatThrownBy(() -> noLinkStorage.promote(staged, key))
                    .isInstanceOf(StorageException.class)
                    .hasMessageContaining("hard-link support");
            assertThat(staged.isPromoted()).isFalse();
        }
        assertThat(Files.exists(stagingFile)).isFalse();
        assertThat(Files.exists(tempDir.resolve(key))).isFalse();
    }

    @Test
    void stagingUnlinkFailureAfterLinkCreationKeepsPromotedTargetIntact() throws IOException {
        var unlinkFailsOps = new LocalDocumentStorage.LinkOps(
                Files::createLink,
                stagingPath -> {
                    throw new IOException("Simulated unlink failure");
                });
        LocalDocumentStorage flakyUnlinkStorage = new LocalDocumentStorage(tempDir, unlinkFailsOps);
        byte[] content = "important-document".getBytes(StandardCharsets.UTF_8);
        String key = LocalDocumentStorage.generateStorageKey(UUID.randomUUID(), 2026, 12, "txt");

        try (StagedObject staged = flakyUnlinkStorage.stage(new ByteArrayInputStream(content), 1024)) {
            flakyUnlinkStorage.promote(staged, key);
            assertThat(staged.isPromoted()).isTrue();
        }

        // Promoted target must remain intact after close().
        try (InputStream in = flakyUnlinkStorage.open(key)) {
            assertThat(in.readAllBytes()).isEqualTo(content);
        }
    }

    @Test
    void concurrentPromotionsToSameKeyAllowExactlyOneWinner() throws Exception {
        int threads = 8;
        String sharedKey = LocalDocumentStorage.generateStorageKey(UUID.randomUUID(), 2026, 12, "txt");
        CountDownLatch ready = new CountDownLatch(threads);
        CountDownLatch start = new CountDownLatch(1);
        AtomicInteger successes = new AtomicInteger();
        AtomicInteger collisions = new AtomicInteger();
        List<byte[]> payloads = new ArrayList<>();
        List<StagedObject> stagedObjects = new ArrayList<>();

        for (int i = 0; i < threads; i++) {
            byte[] payload = ("winner-payload-" + i).getBytes(StandardCharsets.UTF_8);
            payloads.add(payload);
            stagedObjects.add(storage.stage(new ByteArrayInputStream(payload), 1024));
        }

        try (ExecutorService pool = Executors.newFixedThreadPool(threads)) {
            List<Future<?>> futures = new ArrayList<>();
            for (int i = 0; i < threads; i++) {
                StagedObject staged = stagedObjects.get(i);
                futures.add(pool.submit(() -> {
                    ready.countDown();
                    try {
                        start.await();
                        try (staged) {
                            storage.promote(staged, sharedKey);
                            successes.incrementAndGet();
                        }
                    } catch (StorageObjectAlreadyExistsException ex) {
                        collisions.incrementAndGet();
                    } catch (InterruptedException ex) {
                        Thread.currentThread().interrupt();
                        throw new RuntimeException(ex);
                    }
                }));
            }
            ready.await();
            start.countDown();
            for (Future<?> f : futures) {
                f.get();
            }
        }

        assertThat(successes.get()).isEqualTo(1);
        assertThat(collisions.get()).isEqualTo(threads - 1);
        try (InputStream in = storage.open(sharedKey)) {
            byte[] stored = in.readAllBytes();
            assertThat(payloads).anyMatch(p -> java.util.Arrays.equals(p, stored));
        }
        try (var remaining = Files.list(tempDir.resolve(".staging"))) {
            assertThat(remaining.count()).isZero();
        }
    }

    @Test
    void inspectArchiveAbortsImmediatelyWhenEntryCountExceedsLimit() throws IOException {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        try (ZipOutputStream zip = new ZipOutputStream(out)) {
            for (int i = 0; i < 2000; i++) {
                zip.putNextEntry(new ZipEntry("word/part-" + i + ".xml"));
                zip.write("x".getBytes(StandardCharsets.UTF_8));
                zip.closeEntry();
            }
        }

        AtomicBoolean inspectorInvoked = new AtomicBoolean(false);
        try (StagedObject staged = storage.stage(
                new ByteArrayInputStream(out.toByteArray()), StorageProperties.DEFAULT_MAX_FILE_BYTES)) {
            assertThatThrownBy(() -> staged.inspectArchive(500, archive -> inspectorInvoked.set(true)))
                    .isInstanceOf(UnsupportedDocumentException.class)
                    .hasMessageContaining("entry count");
        }
        assertThat(inspectorInvoked).isFalse();
    }

    @Test
    void enforcesExactLimitLimitPlusOneAndRejectsUnsafeMaxBytes() throws IOException {
        byte[] exact = new byte[1024];
        try (StagedObject staged = storage.stage(new ByteArrayInputStream(exact), 1024)) {
            assertThat(staged.sizeBytes()).isEqualTo(1024);
        }

        byte[] oneOver = new byte[1025];
        assertThatThrownBy(() -> storage.stage(new ByteArrayInputStream(oneOver), 1024))
                .isInstanceOf(DocumentTooLargeException.class);

        assertThatThrownBy(() -> storage.stage(new ByteArrayInputStream(new byte[0]), 1024))
                .isInstanceOf(InvalidInputException.class);

        assertThatThrownBy(() -> storage.stage(new ByteArrayInputStream(exact), Long.MAX_VALUE))
                .isInstanceOf(InvalidInputException.class);

        assertThatThrownBy(() -> storage.stage(
                new ByteArrayInputStream(exact), StorageProperties.DEFAULT_MAX_FILE_BYTES + 1))
                .isInstanceOf(InvalidInputException.class);

        try (var stream = Files.list(tempDir.resolve(".staging"))) {
            assertThat(stream.count()).isZero();
        }
    }

    @Test
    void appliesRestrictivePosixPermissionsWhenSupported() throws IOException {
        Assumptions.assumeTrue(LocalDocumentStorage.isPosixSupported(), "POSIX file attributes not supported");

        Path storageRoot = tempDir.resolve("posix-root");
        LocalDocumentStorage posixStorage = new LocalDocumentStorage(storageRoot);
        assertThat(PosixFilePermissions.toString(Files.getPosixFilePermissions(storageRoot))).isEqualTo("rwx------");
        assertThat(PosixFilePermissions.toString(Files.getPosixFilePermissions(storageRoot.resolve(".staging"))))
                .isEqualTo("rwx------");

        try (StagedObject staged = posixStorage.stage(
                new ByteArrayInputStream("secret".getBytes(StandardCharsets.UTF_8)), 1024)) {
            Path stagedFile = storageRoot.resolve(".staging").resolve(staged.stagingId() + ".part");
            assertThat(PosixFilePermissions.toString(Files.getPosixFilePermissions(stagedFile)))
                    .isEqualTo("rw-------");
        }
    }

    @Test
    void rejectsInvalidStorageKeysAndTraversalAttempts() {
        byte[] data = "safe".getBytes(StandardCharsets.UTF_8);
        try (StagedObject staged = storage.stage(new ByteArrayInputStream(data), 1024)) {
            assertThatThrownBy(() -> storage.promote(staged, "../escape.pdf"))
                    .isInstanceOf(StorageException.class);
            assertThatThrownBy(() -> storage.promote(staged, "/etc/passwd"))
                    .isInstanceOf(StorageException.class);
            assertThatThrownBy(() -> storage.promote(staged, ".staging/abc.txt"))
                    .isInstanceOf(StorageException.class);
            assertThatThrownBy(() -> storage.promote(staged, "not-a-valid-key.exe"))
                    .isInstanceOf(StorageException.class);
            assertThat(staged.isPromoted()).isFalse();
        }
    }

    @Test
    void storagePropertiesRejectsBlankOrOutOfRangeConfig() {
        assertThatThrownBy(() -> new StorageProperties(" ", StorageProperties.DEFAULT_MAX_FILE_BYTES))
                .isInstanceOf(IllegalStateException.class);
        assertThatThrownBy(() -> new StorageProperties("/tmp/docs", 0))
                .isInstanceOf(IllegalStateException.class);
        assertThatThrownBy(() -> new StorageProperties("/tmp/docs", StorageProperties.DEFAULT_MAX_FILE_BYTES + 1))
                .isInstanceOf(IllegalStateException.class);
    }
}
