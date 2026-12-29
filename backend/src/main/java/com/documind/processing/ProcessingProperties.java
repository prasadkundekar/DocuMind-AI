package com.documind.processing;

import java.time.Duration;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.bind.DefaultValue;

@ConfigurationProperties("documind.processing")
public record ProcessingProperties(
        @DefaultValue("false") boolean enabled,
        @DefaultValue("2s") Duration pollInterval,
        @DefaultValue("15s") Duration reaperInterval,
        @DefaultValue("120s") Duration leaseDuration,
        @DefaultValue("30s") Duration heartbeatInterval,
        @DefaultValue("10s") Duration expirySafetyMargin,
        @DefaultValue("1") int workerConcurrency,
        @DefaultValue("10s") Duration shutdownTimeout) {

    public ProcessingProperties {
        pollInterval = pollInterval == null ? Duration.ofSeconds(2) : pollInterval;
        reaperInterval = reaperInterval == null ? Duration.ofSeconds(15) : reaperInterval;
        leaseDuration = leaseDuration == null ? Duration.ofSeconds(120) : leaseDuration;
        heartbeatInterval = heartbeatInterval == null ? Duration.ofSeconds(30) : heartbeatInterval;
        expirySafetyMargin = expirySafetyMargin == null ? Duration.ofSeconds(10) : expirySafetyMargin;
        workerConcurrency = workerConcurrency <= 0 ? 1 : workerConcurrency;
        shutdownTimeout = shutdownTimeout == null ? Duration.ofSeconds(10) : shutdownTimeout;

        if (enabled) {
            validateEnabledInvariants(
                    pollInterval,
                    reaperInterval,
                    leaseDuration,
                    heartbeatInterval,
                    expirySafetyMargin,
                    workerConcurrency,
                    shutdownTimeout);
        }
    }

    public void validateEnabledInvariants() {
        validateEnabledInvariants(
                pollInterval,
                reaperInterval,
                leaseDuration,
                heartbeatInterval,
                expirySafetyMargin,
                workerConcurrency,
                shutdownTimeout);
    }

    private static void validateEnabledInvariants(
            Duration pollInterval,
            Duration reaperInterval,
            Duration leaseDuration,
            Duration heartbeatInterval,
            Duration expirySafetyMargin,
            int workerConcurrency,
            Duration shutdownTimeout) {
        if (pollInterval.isZero() || pollInterval.isNegative()) {
            throw new IllegalArgumentException("documind.processing.poll-interval must be positive.");
        }
        if (reaperInterval.isZero() || reaperInterval.isNegative()) {
            throw new IllegalArgumentException("documind.processing.reaper-interval must be positive.");
        }
        if (leaseDuration.isZero() || leaseDuration.isNegative()) {
            throw new IllegalArgumentException("documind.processing.lease-duration must be positive.");
        }
        if (heartbeatInterval.isZero() || heartbeatInterval.isNegative()) {
            throw new IllegalArgumentException("documind.processing.heartbeat-interval must be positive.");
        }
        if (heartbeatInterval.compareTo(leaseDuration.dividedBy(2)) >= 0) {
            throw new IllegalArgumentException(
                    "documind.processing.heartbeat-interval must be less than half of lease-duration.");
        }
        if (expirySafetyMargin.isZero() || expirySafetyMargin.isNegative()) {
            throw new IllegalArgumentException("documind.processing.expiry-safety-margin must be positive.");
        }
        if (expirySafetyMargin.compareTo(leaseDuration.minus(heartbeatInterval)) >= 0) {
            throw new IllegalArgumentException(
                    "documind.processing.expiry-safety-margin must be less than lease-duration minus heartbeat-interval.");
        }
        if (workerConcurrency < 1) {
            throw new IllegalArgumentException("documind.processing.worker-concurrency must be at least 1.");
        }
        if (shutdownTimeout.isNegative()) {
            throw new IllegalArgumentException("documind.processing.shutdown-timeout must not be negative.");
        }
    }

    public Duration localExpiryGuardDelay() {
        return leaseDuration.minus(expirySafetyMargin);
    }
}

