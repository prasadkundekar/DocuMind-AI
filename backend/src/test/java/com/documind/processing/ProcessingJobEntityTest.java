package com.documind.processing;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.UUID;
import org.junit.jupiter.api.Test;

class ProcessingJobEntityTest {
    private static final Clock CLOCK = Clock.fixed(Instant.parse("2026-12-29T10:00:00Z"), ZoneOffset.UTC);

    @Test
    void createsPendingJobWithInjectedClockAndDefaultMaxAttempts() {
        UUID docId = UUID.randomUUID();
        UUID ownerId = UUID.randomUUID();

        ProcessingJobEntity job = ProcessingJobEntity.pending(docId, ownerId, CLOCK.instant());

        assertThat(job.getDocumentId()).isEqualTo(docId);
        assertThat(job.getOwnerId()).isEqualTo(ownerId);
        assertThat(job.getState()).isEqualTo(ProcessingJobState.PENDING);
        assertThat(job.getAttempts()).isZero();
        assertThat(job.getMaxAttempts()).isEqualTo(3);
        assertThat(job.getFencingToken()).isNull();
        assertThat(job.getLeaseToken()).isNull();
        assertThat(job.getLockedAt()).isNull();
        assertThat(job.getLeaseExpiresAt()).isNull();
        assertThat(job.getCompletedAt()).isNull();
        assertThat(job.getNextRunAt()).isEqualTo(CLOCK.instant());
        assertThat(job.getCreatedAt()).isEqualTo(CLOCK.instant());
        assertThat(job.getUpdatedAt()).isEqualTo(CLOCK.instant());
        assertThat(job.isTerminal()).isFalse();
    }

    @Test
    void rejectsOutOfRangeMaxAttemptsAndNullInputs() {
        UUID docId = UUID.randomUUID();
        UUID ownerId = UUID.randomUUID();
        Instant now = CLOCK.instant();

        assertThatThrownBy(() -> ProcessingJobEntity.pending(docId, ownerId, 0, now))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> ProcessingJobEntity.pending(docId, ownerId, 11, now))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> ProcessingJobEntity.pending(null, ownerId, now))
                .isInstanceOf(NullPointerException.class);
        assertThatThrownBy(() -> ProcessingJobEntity.pending(docId, null, now))
                .isInstanceOf(NullPointerException.class);
        assertThatThrownBy(() -> ProcessingJobEntity.pending(docId, ownerId, null))
                .isInstanceOf(NullPointerException.class);
    }
}

