package com.documind.processing;

import java.nio.charset.StandardCharsets;
import java.time.Duration;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.bind.DefaultValue;

@ConfigurationProperties("documind.ai-service")
public record AiServiceProcessingProperties(
        @DefaultValue("http://localhost:8000") String url,
        @DefaultValue("") String internalToken,
        @DefaultValue("5s") Duration connectTimeout,
        @DefaultValue("310s") Duration processTimeout,
        @DefaultValue("65536") int maxResponseBytes) {

    public static final int MIN_INTERNAL_TOKEN_BYTES = 32;

    public AiServiceProcessingProperties {
        url = (url == null || url.isBlank()) ? "http://localhost:8000" : url.strip();
        internalToken = internalToken == null ? "" : internalToken;
        connectTimeout = connectTimeout == null ? Duration.ofSeconds(5) : connectTimeout;
        processTimeout = processTimeout == null ? Duration.ofSeconds(310) : processTimeout;
        maxResponseBytes = maxResponseBytes <= 0 ? 65_536 : maxResponseBytes;
    }

    /** Enforced strictly when {@code documind.processing.enabled=true}. */
    public void validateForProcessing() {
        if (url.isBlank()) {
            throw new IllegalArgumentException("documind.ai-service.url must not be blank.");
        }
        if (internalToken.isBlank()
                || internalToken.getBytes(StandardCharsets.UTF_8).length < MIN_INTERNAL_TOKEN_BYTES) {
            throw new IllegalArgumentException(
                    "INTERNAL_SERVICE_TOKEN must be at least " + MIN_INTERNAL_TOKEN_BYTES + " UTF-8 bytes when processing is enabled.");
        }
        if (connectTimeout.isZero() || connectTimeout.isNegative()) {
            throw new IllegalArgumentException("documind.ai-service.connect-timeout must be positive.");
        }
        if (processTimeout.isZero() || processTimeout.isNegative()) {
            throw new IllegalArgumentException("documind.ai-service.process-timeout must be positive.");
        }
        if (maxResponseBytes < 1024) {
            throw new IllegalArgumentException("documind.ai-service.max-response-bytes must be at least 1024.");
        }
    }

    /** Never expose {@code internalToken} in logs, diagnostics, or exception messages. */
    @Override
    public String toString() {
        return "AiServiceProcessingProperties[url="
                + url
                + ", internalToken=****, connectTimeout="
                + connectTimeout
                + ", processTimeout="
                + processTimeout
                + ", maxResponseBytes="
                + maxResponseBytes
                + "]";
    }
}

