package com.documind.processing;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.Duration;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

class LeaseGuardTest {
    private final ScheduledExecutorService scheduler = Executors.newSingleThreadScheduledExecutor();

    @AfterEach
    void tearDown() {
        scheduler.shutdownNow();
    }

    @Test
    void staleExpiryTimerCannotCancelRenewedLeaseEvenWhenPreemptedBeforeLock() throws Exception {
        AtomicLong clock = new AtomicLong(0L);
        CountDownLatch timerPaused = new CountDownLatch(1);
        CountDownLatch releaseTimer = new CountDownLatch(1);

        LeaseGuard guard = new LeaseGuard(
                UUID.randomUUID(),
                scheduler,
                Duration.ofSeconds(110),
                clock::get,
                () -> {
                    timerPaused.countDown();
                    try {
                        assertThat(releaseTimer.await(5, TimeUnit.SECONDS)).isTrue();
                    } catch (InterruptedException e) {
                        Thread.currentThread().interrupt();
                        throw new AssertionError(e);
                    }
                },
                0L);

        CompletableFuture<String> httpFuture = new CompletableFuture<>();
        guard.attachHttpFuture(httpFuture);

        // Start generation-1 expiry timer and pause it RIGHT before acquiring guard lock.
        Thread staleTimerThread = new Thread(() -> guard.onExpiryTimerFired(1L));
        staleTimerThread.start();
        assertThat(timerPaused.await(5, TimeUnit.SECONDS)).isTrue();

        // Meanwhile heartbeat renewal succeeds and advances generation 1 -> 2.
        clock.set(Duration.ofSeconds(30).toNanos());
        guard.onRenewSuccess(clock.get());
        assertThat(guard.generation()).isEqualTo(2L);
        assertThat(guard.phase()).isEqualTo(LeaseGuard.Phase.ACTIVE);

        // Release paused generation-1 timer -> MUST be a no-op!
        releaseTimer.countDown();
        staleTimerThread.join(5_000);

        assertThat(guard.phase()).isEqualTo(LeaseGuard.Phase.ACTIVE);
        assertThat(httpFuture.isCancelled()).isFalse();

        // Now firing current generation 2 DOES cancel the HTTP future.
        guard.onExpiryTimerFired(2L);
        assertThat(guard.phase()).isEqualTo(LeaseGuard.Phase.LEASE_LOST);
        assertThat(httpFuture.isCancelled()).isTrue();
    }

    @Test
    void tryFinishAndExpiryAreMutuallyExclusiveAndShutdownPreventsRearm() {
        AtomicLong clock = new AtomicLong(0L);
        LeaseGuard g1 = new LeaseGuard(UUID.randomUUID(), scheduler, Duration.ofSeconds(10), clock::get, () -> {}, 0L);
        CompletableFuture<String> f1 = new CompletableFuture<>();
        g1.attachHttpFuture(f1);

        assertThat(g1.tryFinish()).isTrue();
        g1.onExpiryTimerFired(1L);
        assertThat(g1.phase()).isEqualTo(LeaseGuard.Phase.FINISHED);
        assertThat(f1.isCancelled()).isFalse();

        LeaseGuard g2 = new LeaseGuard(UUID.randomUUID(), scheduler, Duration.ofSeconds(10), clock::get, () -> {}, 0L);
        CompletableFuture<String> f2 = new CompletableFuture<>();
        g2.attachHttpFuture(f2);
        g2.onShutdown();
        g2.onRenewSuccess(clock.get());
        assertThat(g2.phase()).isEqualTo(LeaseGuard.Phase.SHUTTING_DOWN);
        assertThat(g2.generation()).isEqualTo(1L);
        assertThat(f2.isCancelled()).isTrue();
    }

    @Test
    void slowRenewalPastLocalGuardCancelsImmediately() {
        AtomicLong clock = new AtomicLong(Duration.ofSeconds(120).toNanos());
        LeaseGuard guard = new LeaseGuard(UUID.randomUUID(), scheduler, Duration.ofSeconds(110), clock::get, () -> {}, 0L);
        CompletableFuture<String> http = new CompletableFuture<>();
        guard.attachHttpFuture(http);

        guard.onRenewSuccess(0L); // elapsed 120s >= 110s guard
        assertThat(guard.phase()).isEqualTo(LeaseGuard.Phase.LEASE_LOST);
        assertThat(http.isCancelled()).isTrue();
    }
}

