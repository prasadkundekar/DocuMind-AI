package com.documind.processing;

import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.atomic.AtomicInteger;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import tools.jackson.databind.ObjectMapper;

/**
 * Dedicated daemon executors and HTTP client created ONLY when {@code documind.processing.enabled=true}.
 * Keeping {@code processingExpiryGuardExecutor} isolated from JDBC heartbeat threads ensures
 * a stalled {@code renewLease()} call can never delay local expiry-guard cancellation.
 */
@Configuration
@ConditionalOnProperty(name = "documind.processing.enabled", havingValue = "true")
public class ProcessingExecutorConfig {
    @Bean
    AiDocumentProcessingClient aiDocumentProcessingClient(
            ProcessingProperties processingProperties,
            AiServiceProcessingProperties aiProperties,
            ObjectMapper objectMapper) {
        processingProperties.validateEnabledInvariants();
        aiProperties.validateForProcessing();
        return new AiDocumentProcessingClient(aiProperties, objectMapper);
    }

    @Bean(name = "processingWorkerExecutor", destroyMethod = "shutdownNow")
    ExecutorService processingWorkerExecutor(ProcessingProperties properties) {
        AtomicInteger idx = new AtomicInteger(1);
        return Executors.newFixedThreadPool(properties.workerConcurrency(), r -> daemonThread(r, "documind-worker-" + idx.getAndIncrement()));
    }

    @Bean(name = "processingHeartbeatExecutor", destroyMethod = "shutdownNow")
    ScheduledExecutorService processingHeartbeatExecutor(ProcessingProperties properties) {
        AtomicInteger idx = new AtomicInteger(1);
        int threads = Math.max(1, properties.workerConcurrency());
        return Executors.newScheduledThreadPool(threads, r -> daemonThread(r, "documind-heartbeat-" + idx.getAndIncrement()));
    }

    @Bean(name = "processingExpiryGuardExecutor", destroyMethod = "shutdownNow")
    ScheduledExecutorService processingExpiryGuardExecutor() {
        return Executors.newSingleThreadScheduledExecutor(r -> daemonThread(r, "documind-expiry-guard"));
    }

    @Bean(name = "processingReaperExecutor", destroyMethod = "shutdownNow")
    ScheduledExecutorService processingReaperExecutor() {
        return Executors.newSingleThreadScheduledExecutor(r -> daemonThread(r, "documind-reaper"));
    }

    private static Thread daemonThread(Runnable runnable, String name) {
        Thread thread = new Thread(runnable, name);
        thread.setDaemon(true);
        return thread;
    }
}
