package com.documind.document;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.time.Instant;
import java.util.UUID;
import org.junit.jupiter.api.Test;

class DocumentEntityTest {
    private static final Instant T0 = Instant.parse("2026-12-29T10:00:00Z");
    private static final Instant T1 = Instant.parse("2026-12-29T10:01:00Z");
    private static final Instant T2 = Instant.parse("2026-12-29T10:02:00Z");
    private static final Instant T3 = Instant.parse("2026-12-29T10:03:00Z");

    @Test
    void executesValidProcessingLifecycleAndPreservesPageCountOnRetryAndFailure() {
        DocumentEntity doc = new DocumentEntity(
                UUID.randomUUID(),
                null,
                "report.pdf",
                DocumentContentValidator.MEDIA_PDF,
                1024L,
                "a".repeat(64),
                "key/path.pdf",
                DocumentStatus.UPLOADED,
                T0);

        doc.markProcessing(T1);
        assertThat(doc.getStatus()).isEqualTo(DocumentStatus.PROCESSING);
        assertThat(doc.getFailureReason()).isNull();
        assertThat(doc.getUpdatedAt()).isEqualTo(T1);

        doc.markReady(12, T2);
        assertThat(doc.getStatus()).isEqualTo(DocumentStatus.READY);
        assertThat(doc.getPageCount()).isEqualTo(12);
        assertThat(doc.getFailureReason()).isNull();

        // Reprocess a previously READY document -> pageCount stays preserved until new READY commits.
        doc.resetForReprocess(T3);
        assertThat(doc.getStatus()).isEqualTo(DocumentStatus.UPLOADED);
        assertThat(doc.getPageCount()).isEqualTo(12);
        assertThat(doc.getFailureReason()).isNull();

        doc.markProcessing(T3.plusSeconds(5));
        doc.resetForRetry(T3.plusSeconds(10));
        assertThat(doc.getStatus()).isEqualTo(DocumentStatus.UPLOADED);
        assertThat(doc.getPageCount()).isEqualTo(12);

        doc.markProcessing(T3.plusSeconds(20));
        doc.markFailed("  Document processing failed.  ", T3.plusSeconds(30));
        assertThat(doc.getStatus()).isEqualTo(DocumentStatus.FAILED);
        assertThat(doc.getFailureReason()).isEqualTo("Document processing failed.");
        assertThat(doc.getPageCount()).isEqualTo(12);

        // Reprocess a FAILED document clears failureReason while keeping prior pageCount.
        doc.resetForReprocess(T3.plusSeconds(40));
        assertThat(doc.getStatus()).isEqualTo(DocumentStatus.UPLOADED);
        assertThat(doc.getFailureReason()).isNull();
        assertThat(doc.getPageCount()).isEqualTo(12);
    }

    @Test
    void allowsNullPageCountForReadyDocxOrTxt() {
        DocumentEntity doc = new DocumentEntity(
                UUID.randomUUID(),
                null,
                "notes.txt",
                DocumentContentValidator.MEDIA_TXT,
                100L,
                "b".repeat(64),
                "key/notes.txt",
                DocumentStatus.UPLOADED,
                T0);

        doc.markProcessing(T1);
        doc.markReady(null, T2);
        assertThat(doc.getStatus()).isEqualTo(DocumentStatus.READY);
        assertThat(doc.getPageCount()).isNull();
    }

    @Test
    void rejectsInvalidStateTransitionsAndArguments() {
        DocumentEntity doc = new DocumentEntity(
                UUID.randomUUID(),
                null,
                "report.pdf",
                DocumentContentValidator.MEDIA_PDF,
                1024L,
                "c".repeat(64),
                "key/report.pdf",
                DocumentStatus.UPLOADED,
                T0);

        assertThatThrownBy(() -> doc.markReady(5, T1)).isInstanceOf(IllegalStateException.class);
        assertThatThrownBy(() -> doc.markFailed("bad", T1)).isInstanceOf(IllegalStateException.class);
        assertThatThrownBy(() -> doc.resetForRetry(T1)).isInstanceOf(IllegalStateException.class);
        assertThatThrownBy(() -> doc.resetForReprocess(T1)).isInstanceOf(IllegalStateException.class);

        doc.markProcessing(T1);
        assertThatThrownBy(() -> doc.markProcessing(T2)).isInstanceOf(IllegalStateException.class);
        assertThatThrownBy(() -> doc.resetForReprocess(T2)).isInstanceOf(IllegalStateException.class);
        assertThatThrownBy(() -> doc.markReady(0, T2)).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> doc.markReady(-1, T2)).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> doc.markFailed("   ", T2)).isInstanceOf(IllegalArgumentException.class);
    }
}

