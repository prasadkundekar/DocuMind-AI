package com.documind.processing;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.time.Duration;
import org.junit.jupiter.api.Test;

class ProcessingPropertiesTest {
    private static final String VALID_TOKEN = "a".repeat(32);

    @Test
    void disabledWorkerStartsWithoutInternalToken() {
        var proc = new ProcessingProperties(
                false, Duration.ofSeconds(2), Duration.ofSeconds(15), Duration.ofSeconds(120),
                Duration.ofSeconds(30), Duration.ofSeconds(10), 1, Duration.ofSeconds(10));
        var ai = new AiServiceProcessingProperties("http://ai:8000", "", Duration.ofSeconds(5), Duration.ofSeconds(310), 65_536);

        assertThat(proc.enabled()).isFalse();
        assertThat(proc.localExpiryGuardDelay()).isEqualTo(Duration.ofSeconds(110));
        assertThat(ai.toString()).doesNotContain(VALID_TOKEN).contains("internalToken=****");
    }

    @Test
    void enabledWorkerRejectsMissingOrShortSecretAndInvalidIntervals() {
        var blank = new AiServiceProcessingProperties("http://ai:8000", "   ", Duration.ofSeconds(5), Duration.ofSeconds(310), 65_536);
        assertThatThrownBy(blank::validateForProcessing).isInstanceOf(IllegalArgumentException.class);

        var shortTok = new AiServiceProcessingProperties("http://ai:8000", "too-short", Duration.ofSeconds(5), Duration.ofSeconds(310), 65_536);
        assertThatThrownBy(shortTok::validateForProcessing).isInstanceOf(IllegalArgumentException.class);

        var ok = new AiServiceProcessingProperties("http://ai:8000", VALID_TOKEN, Duration.ofSeconds(5), Duration.ofSeconds(310), 65_536);
        ok.validateForProcessing();
        assertThat(ok.toString()).doesNotContain(VALID_TOKEN).contains("internalToken=****");

        assertThatThrownBy(() -> new ProcessingProperties(
                true, Duration.ofSeconds(2), Duration.ofSeconds(15), Duration.ofSeconds(60),
                Duration.ofSeconds(30), Duration.ofSeconds(10), 1, Duration.ofSeconds(10)))
                .isInstanceOf(IllegalArgumentException.class);
    }
}

