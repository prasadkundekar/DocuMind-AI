package com.documind.processing;

import com.documind.common.RequestIdFilter;
import com.documind.document.DocumentStorage;
import com.documind.document.StorageException;
import java.net.http.HttpResponse;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.LongSupplier;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.slf4j.MDC;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.SmartLifecycle;
import org.springframework.stereotype.Component;

/**
 * Background processing worker enabled ONLY when {@code documind.processing.enabled=true}.
 * Uses dedicated executors for polling, heartbeat DB renewals, one-shot local expiry guards,
 * and expired-job reaping.
 */
@Component
@ConditionalOnProperty(name = "documind.processing.enabled", havingValue = "true")
public class ProcessingWorker implements SmartLifecycle {
    private static final Logger log = LoggerFactory.getLogger(ProcessingWorker.class);

    private final ProcessingJobService jobService;
    private final DocumentStorage storage;
    private final AiDocumentProcessingClient aiClient;
    private final ProcessingProperties properties;
    private final AiServiceProcessingProperties aiProperties;
    private final ExecutorService workerExecutor;
    private final ScheduledExecutorService heartbeatExecutor;
    private final ScheduledExecutorService expiryGuardExecutor;
    private final ScheduledExecutorService reaperExecutor;
    private final LongSupplier nanoClock;

    private final AtomicBoolean running = new AtomicBoolean();
    private final Set<LeaseGuard> activeGuards = ConcurrentHashMap.newKeySet();
    private ScheduledFuture<?> reaperFuture;

    public ProcessingWorker(
            ProcessingJobService jobService,
            DocumentStorage storage,
            AiDocumentProcessingClient aiClient,
            ProcessingProperties properties,
            AiServiceProcessingProperties aiProperties,
            @Qualifier("processingWorkerExecutor") ExecutorService workerExecutor,
            @Qualifier("processingHeartbeatExecutor") ScheduledExecutorService heartbeatExecutor,
            @Qualifier("processingExpiryGuardExecutor") ScheduledExecutorService expiryGuardExecutor,
            @Qualifier("processingReaperExecutor") ScheduledExecutorService reaperExecutor) {
        this(
                jobService,
                storage,
                aiClient,
                properties,
                aiProperties,
                workerExecutor,
                heartbeatExecutor,
                expiryGuardExecutor,
                reaperExecutor,
                System::nanoTime);
    }

    ProcessingWorker(
            ProcessingJobService jobService,
            DocumentStorage storage,
            AiDocumentProcessingClient aiClient,
            ProcessingProperties properties,
            AiServiceProcessingProperties aiProperties,
            ExecutorService workerExecutor,
            ScheduledExecutorService heartbeatExecutor,
            ScheduledExecutorService expiryGuardExecutor,
            ScheduledExecutorService reaperExecutor,
            LongSupplier nanoClock) {
        this.jobService = jobService;
        this.storage = storage;
        this.aiClient = aiClient;
        this.properties = properties;
        this.aiProperties = aiProperties;
        this.workerExecutor = workerExecutor;
        this.heartbeatExecutor = heartbeatExecutor;
        this.expiryGuardExecutor = expiryGuardExecutor;
        this.reaperExecutor = reaperExecutor;
        this.nanoClock = nanoClock;
    }

    @Override
    public void start() {
        if (!running.compareAndSet(false, true)) {
            return;
        }
        properties.validateEnabledInvariants();
        aiProperties.validateForProcessing();

        long reaperMs = properties.reaperInterval().toMillis();
        reaperFuture = reaperExecutor.scheduleWithFixedDelay(this::runReaperTick, reaperMs, reaperMs, TimeUnit.MILLISECONDS);
        for (int i = 0; i < properties.workerConcurrency(); i++) {
            workerExecutor.submit(this::workerLoop);
        }
        log.info(
                "Processing worker started (concurrency={}, lease={}s, heartbeat={}s, expiryMargin={}s)",
                properties.workerConcurrency(),
                properties.leaseDuration().toSeconds(),
                properties.heartbeatInterval().toSeconds(),
                properties.expirySafetyMargin().toSeconds());
    }

    @Override
    public void stop() {
        if (!running.compareAndSet(true, false)) {
            return;
        }
        if (reaperFuture != null) {
            reaperFuture.cancel(false);
        }
        for (LeaseGuard guard : activeGuards) {
            guard.onShutdown();
        }
        workerExecutor.shutdownNow();
        heartbeatExecutor.shutdownNow();
        expiryGuardExecutor.shutdownNow();
        reaperExecutor.shutdownNow();
        awaitTermination(workerExecutor);
        log.info("Processing worker stopped");
    }

    @Override
    public boolean isRunning() {
        return running.get();
    }

    private void workerLoop() {
        while (running.get() && !Thread.currentThread().isInterrupted()) {
            try {
                Optional<ProcessingJobService.ClaimedJob> claimed = jobService.claimNextEligibleJob();
                if (claimed.isPresent()) {
                    executeJob(claimed.get());
                } else {
                    Thread.sleep(properties.pollInterval().toMillis());
                }
            } catch (InterruptedException ex) {
                Thread.currentThread().interrupt();
                return;
            } catch (RuntimeException ex) {
                log.error("Unexpected error in processing worker loop", ex);
                try {
                    Thread.sleep(properties.pollInterval().toMillis());
                } catch (InterruptedException ie) {
                    Thread.currentThread().interrupt();
                    return;
                }
            }
        }
    }

    void runReaperTick() {
        try {
            int reaped = jobService.reapExpiredJobs();
            if (reaped > 0) {
                log.info("Reaped {} expired processing job(s)", reaped);
            }
        } catch (RuntimeException ex) {
            log.error("Unexpected error in expired-job reaper", ex);
        }
    }

    void executeJob(ProcessingJobService.ClaimedJob job) {
        String requestId = UUID.randomUUID().toString();
        String previousMdc = MDC.get(RequestIdFilter.MDC_KEY);
        MDC.put(RequestIdFilter.MDC_KEY, requestId);

        LeaseGuard guard = new LeaseGuard(
                job.jobId(),
                expiryGuardExecutor,
                properties.localExpiryGuardDelay(),
                nanoClock,
                () -> {},
                job.tBeforeClaimNanos());
        activeGuards.add(guard);

        try {
            long hbMs = properties.heartbeatInterval().toMillis();
            ScheduledFuture<?> hbTask = heartbeatExecutor.scheduleAtFixedRate(
                    () -> runHeartbeat(job, guard), hbMs, hbMs, TimeUnit.MILLISECONDS);
            guard.attachHeartbeatTask(hbTask);

            if (!guard.isActive()) {
                return;
            }

            AiDocumentProcessingClient.ProcessCallRequest req = new AiDocumentProcessingClient.ProcessCallRequest(
                    job.documentId(),
                    job.ownerId(),
                    job.filename(),
                    job.mediaType(),
                    job.sizeBytes(),
                    job.sha256(),
                    job.fencingToken(),
                    job.leaseToken(),
                    requestId,
                    () -> storage.open(job.storageKey()));

            CompletableFuture<HttpResponse<String>> httpFuture = aiClient.sendProcessRequest(req);
            guard.attachHttpFuture(httpFuture);

            AiProcessingResult result;
            try {
                HttpResponse<String> response = httpFuture.join();
                result = aiClient.interpretResponse(req, response);
            } catch (StorageException ex) {
                log.error("Storage error opening documentId={} for jobId={}", job.documentId(), job.jobId());
                if (guard.tryFinish()) {
                    jobService.recordNonRetryableFailure(
                            job,
                            ProcessingErrorCodes.STORAGE_ERROR,
                            "Document file could not be read for processing.",
                            guard);
                }
                return;
            } catch (RuntimeException ex) {
                result = aiClient.interpretException(ex);
            }

            if (!guard.tryFinish()) {
                log.info("Skipping outcome write for jobId={} because lease was lost or shutting down", job.jobId());
                return;
            }

            applyOutcome(job, result, guard);
        } finally {
            guard.cleanupTimers();
            activeGuards.remove(guard);
            if (previousMdc == null) {
                MDC.remove(RequestIdFilter.MDC_KEY);
            } else {
                MDC.put(RequestIdFilter.MDC_KEY, previousMdc);
            }
        }
    }

    private void runHeartbeat(ProcessingJobService.ClaimedJob job, LeaseGuard guard) {
        if (!guard.isActive()) {
            return;
        }
        long tBeforeRenew = nanoClock.getAsLong();
        try {
            int updated = jobService.renewLease(job);
            if (updated == 1) {
                guard.onRenewSuccess(tBeforeRenew);
            } else {
                guard.onRenewReturnedZero();
            }
        } catch (RuntimeException ex) {
            guard.onRenewTransientError(ex);
        }
    }

    private void applyOutcome(
            ProcessingJobService.ClaimedJob job,
            AiProcessingResult result,
            LeaseGuard guard) {
        switch (result) {
            case AiProcessingResult.Success success ->
                jobService.completeJob(job, success.summary().pageCount());
            case AiProcessingResult.Cancelled ignored ->
                log.info("Processing request cancelled for jobId={}", job.jobId());
            case AiProcessingResult.Failure failure -> {
                switch (failure.category()) {
                    case STALE_FENCE ->
                        log.warn("AI service rejected stale fencing token for jobId={}; leaving document untouched",
                                job.jobId());
                    case NOT_FOUND ->
                        jobService.handleAiDocumentNotFound(job, guard);
                    case NON_RETRYABLE ->
                        jobService.recordNonRetryableFailure(
                                job,
                                failure.errorCode(),
                                ProcessingErrorCodes.safeUserMessage(failure.errorCode()),
                                guard);
                    case RETRYABLE ->
                        jobService.recordRetryableFailure(
                                job,
                                failure.errorCode(),
                                ProcessingErrorCodes.safeUserMessage(failure.errorCode()));
                }
            }
        }
    }

    private void awaitTermination(ExecutorService executor) {
        try {
            long waitMs = Math.max(100L, properties.shutdownTimeout().toMillis());
            executor.awaitTermination(waitMs, TimeUnit.MILLISECONDS);
        } catch (InterruptedException ex) {
            Thread.currentThread().interrupt();
        }
    }
}

