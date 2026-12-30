package com.documind.processing;

import java.time.Duration;
import java.util.Objects;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;
import java.util.function.LongSupplier;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Thread-safe, atomic monitor coordinating one active job execution's lease generation,
 * local expiry-guard timers, heartbeat schedule, completion, and shutdown.
 *
 * <p>All mutable state is guarded by {@link #lock}. Generation checks and phase transitions
 * happen atomically inside one synchronized block so a stale expiry timer can NEVER cancel
 * a renewed lease. No DB or HTTP calls execute while holding {@link #lock}; all Future
 * cancellations happen strictly outside the lock.
 */
final class LeaseGuard {
    private static final Logger log = LoggerFactory.getLogger(LeaseGuard.class);

    enum Phase {
        ACTIVE,
        LEASE_LOST,
        FINISHED,
        SHUTTING_DOWN
    }

    private final Object lock = new Object();
    private final UUID jobId;
    private final ScheduledExecutorService expiryScheduler;
    private final Duration localGuardDelay;
    private final LongSupplier nanoClock;
    private final Runnable beforeExpiryLockHook;

    private Phase phase = Phase.ACTIVE;
    private long generation = 1L;
    private long currentDeadlineNanos;
    private boolean shutdownRequested;
    private ScheduledFuture<?> currentExpiryTimer;
    private ScheduledFuture<?> heartbeatTask;
    private CompletableFuture<?> activeHttpFuture;

    LeaseGuard(
            UUID jobId,
            ScheduledExecutorService expiryScheduler,
            Duration localGuardDelay,
            long tBeforeClaimNanos) {
        this(jobId, expiryScheduler, localGuardDelay, System::nanoTime, () -> {}, tBeforeClaimNanos);
    }

    LeaseGuard(
            UUID jobId,
            ScheduledExecutorService expiryScheduler,
            Duration localGuardDelay,
            LongSupplier nanoClock,
            Runnable beforeExpiryLockHook,
            long tBeforeClaimNanos) {
        this.jobId = Objects.requireNonNull(jobId, "jobId must not be null");
        this.expiryScheduler = Objects.requireNonNull(expiryScheduler, "expiryScheduler must not be null");
        this.localGuardDelay = Objects.requireNonNull(localGuardDelay, "localGuardDelay must not be null");
        this.nanoClock = Objects.requireNonNull(nanoClock, "nanoClock must not be null");
        this.beforeExpiryLockHook = Objects.requireNonNull(beforeExpiryLockHook, "beforeExpiryLockHook must not be null");
        armInitialExpiry(tBeforeClaimNanos);
    }

    private void armInitialExpiry(long tBeforeClaimNanos) {
        long remainingNanos = remainingNanos(tBeforeClaimNanos);
        long deadlineNanos = nanoClock.getAsLong() + remainingNanos;
        boolean expiredImmediately = false;
        synchronized (lock) {
            currentDeadlineNanos = deadlineNanos;
            if (remainingNanos <= 0L) {
                phase = Phase.LEASE_LOST;
                expiredImmediately = true;
            } else {
                long gen = generation;
                currentExpiryTimer = expiryScheduler.schedule(
                        () -> onExpiryTimerFired(gen), remainingNanos, TimeUnit.NANOSECONDS);
            }
        }
        if (expiredImmediately) {
            log.warn("Local lease expiry guard expired immediately after claim for jobId={}", jobId);
        }
    }

    /** Attaches the in-flight HTTP future and heartbeat task; cancels immediately if lease already ended. */
    boolean attachExecution(CompletableFuture<?> httpFuture, ScheduledFuture<?> hbTask) {
        boolean cancelNow;
        synchronized (lock) {
            if (phase == Phase.ACTIVE) {
                this.activeHttpFuture = httpFuture;
                this.heartbeatTask = hbTask;
                return true;
            }
            cancelNow = true;
        }
        if (cancelNow) {
            cancelQuietly(hbTask, false);
            cancelQuietly(httpFuture, true);
        }
        return false;
    }

    void attachHttpFuture(CompletableFuture<?> httpFuture) {
        boolean cancelNow = false;
        synchronized (lock) {
            if (phase == Phase.ACTIVE) {
                this.activeHttpFuture = httpFuture;
            } else {
                cancelNow = true;
            }
        }
        if (cancelNow) {
            cancelQuietly(httpFuture, true);
        }
    }

    void attachHeartbeatTask(ScheduledFuture<?> hbTask) {
        boolean cancelNow = false;
        synchronized (lock) {
            if (phase == Phase.ACTIVE) {
                this.heartbeatTask = hbTask;
            } else {
                cancelNow = true;
            }
        }
        if (cancelNow) {
            cancelQuietly(hbTask, false);
        }
    }

    /** Advances lease generation and atomically swaps the one-shot expiry guard after a successful DB renewal. */
    void onRenewSuccess(long tBeforeRenewNanos) {
        long remainingNanos = remainingNanos(tBeforeRenewNanos);
        long deadlineNanos = nanoClock.getAsLong() + remainingNanos;
        ScheduledFuture<?> oldTimer = null;
        ScheduledFuture<?> hbToCancel = null;
        CompletableFuture<?> httpToCancel = null;
        boolean expired = false;

        synchronized (lock) {
            if (phase != Phase.ACTIVE) {
                return;
            }
            oldTimer = currentExpiryTimer;
            currentExpiryTimer = null;
            currentDeadlineNanos = deadlineNanos;
            if (remainingNanos <= 0L) {
                phase = Phase.LEASE_LOST;
                hbToCancel = heartbeatTask;
                httpToCancel = activeHttpFuture;
                heartbeatTask = null;
                activeHttpFuture = null;
                expired = true;
            } else {
                long nextGen = ++generation;
                currentExpiryTimer = expiryScheduler.schedule(
                        () -> onExpiryTimerFired(nextGen), remainingNanos, TimeUnit.NANOSECONDS);
            }
        }

        cancelQuietly(oldTimer, false);
        if (expired) {
            log.warn("Local lease expiry guard fired upon slow renewal for jobId={}", jobId);
            cancelQuietly(hbToCancel, false);
            cancelQuietly(httpToCancel, true);
        }
    }

    /**
     * Fires on the dedicated expiry-guard thread. Validates generation AND transitions phase
     * atomically inside one synchronized block so a stale timer can NEVER cancel a newer lease.
     */
    void onExpiryTimerFired(long expectedGen) {
        beforeExpiryLockHook.run();
        ScheduledFuture<?> hbToCancel;
        CompletableFuture<?> httpToCancel;
        synchronized (lock) {
            if (phase != Phase.ACTIVE || generation != expectedGen) {
                return;
            }
            phase = Phase.LEASE_LOST;
            currentExpiryTimer = null;
            hbToCancel = heartbeatTask;
            httpToCancel = activeHttpFuture;
            heartbeatTask = null;
            activeHttpFuture = null;
        }
        log.warn("Local lease expiry guard fired before DB lease deadline for jobId={}", jobId);
        cancelQuietly(hbToCancel, false);
        cancelQuietly(httpToCancel, true);
    }

    /** Definitive lease loss reported by {@code renewLease() == 0}. */
    void onRenewReturnedZero() {
        ScheduledFuture<?> timerToCancel;
        ScheduledFuture<?> hbToCancel;
        CompletableFuture<?> httpToCancel;
        synchronized (lock) {
            if (phase != Phase.ACTIVE) {
                return;
            }
            phase = Phase.LEASE_LOST;
            timerToCancel = currentExpiryTimer;
            hbToCancel = heartbeatTask;
            httpToCancel = activeHttpFuture;
            currentExpiryTimer = null;
            heartbeatTask = null;
            activeHttpFuture = null;
        }
        log.warn("Heartbeat renewal returned 0 rows (lease lost) for jobId={}", jobId);
        cancelQuietly(timerToCancel, false);
        cancelQuietly(hbToCancel, false);
        cancelQuietly(httpToCancel, true);
    }

    /** Transient DB failure during heartbeat: keeps the previously armed expiry guard untouched. */
    void onRenewTransientError(Throwable ex) {
        log.warn("Transient heartbeat renewal error for jobId={}; existing expiry guard remains armed: {}",
                jobId, ex.getClass().getSimpleName());
    }

    /** Atomically marks execution finished if still ACTIVE; returns {@code false} if lease was lost or shutting down. */
    boolean tryFinish() {
        ScheduledFuture<?> timerToCancel;
        ScheduledFuture<?> hbToCancel;
        synchronized (lock) {
            if (phase != Phase.ACTIVE) {
                return false;
            }
            phase = Phase.FINISHED;
            timerToCancel = currentExpiryTimer;
            hbToCancel = heartbeatTask;
            currentExpiryTimer = null;
            heartbeatTask = null;
            activeHttpFuture = null;
        }
        cancelQuietly(timerToCancel, false);
        cancelQuietly(hbToCancel, false);
        return true;
    }

    /** Atomically marks shutdown requested and cancels timers and in-flight HTTP when ACTIVE. */
    void onShutdown() {
        ScheduledFuture<?> timerToCancel;
        ScheduledFuture<?> hbToCancel;
        CompletableFuture<?> httpToCancel;
        synchronized (lock) {
            shutdownRequested = true;
            if (phase != Phase.ACTIVE) {
                return;
            }
            phase = Phase.SHUTTING_DOWN;
            timerToCancel = currentExpiryTimer;
            hbToCancel = heartbeatTask;
            httpToCancel = activeHttpFuture;
            currentExpiryTimer = null;
            heartbeatTask = null;
            activeHttpFuture = null;
        }
        cancelQuietly(timerToCancel, false);
        cancelQuietly(hbToCancel, false);
        cancelQuietly(httpToCancel, true);
    }

    /** Always cancels lingering timers on exit without changing terminal phase. */
    void cleanupTimers() {
        ScheduledFuture<?> timerToCancel;
        ScheduledFuture<?> hbToCancel;
        synchronized (lock) {
            timerToCancel = currentExpiryTimer;
            hbToCancel = heartbeatTask;
            currentExpiryTimer = null;
            heartbeatTask = null;
        }
        cancelQuietly(timerToCancel, false);
        cancelQuietly(hbToCancel, false);
    }

    boolean isActive() {
        synchronized (lock) {
            return phase == Phase.ACTIVE;
        }
    }

    /**
     * Returns {@code true} only when this execution has NOT lost its lease, shutdown has NOT been
     * requested, and the local monotonic lease safety deadline has not yet elapsed. Permits
     * outcome persistence immediately after {@link #tryFinish()} transitions {@code ACTIVE -> FINISHED}.
     */
    boolean canPersistOutcome() {
        synchronized (lock) {
            return (phase == Phase.ACTIVE || phase == Phase.FINISHED)
                    && !shutdownRequested
                    && (nanoClock.getAsLong() - currentDeadlineNanos) < 0L;
        }
    }

    Phase phase() {
        synchronized (lock) {
            return phase;
        }
    }

    long generation() {
        synchronized (lock) {
            return generation;
        }
    }

    private long remainingNanos(long tBeforeOpNanos) {
        long elapsed = Math.max(0L, nanoClock.getAsLong() - tBeforeOpNanos);
        return localGuardDelay.toNanos() - elapsed;
    }

    private static void cancelQuietly(ScheduledFuture<?> future, boolean mayInterrupt) {
        if (future != null) {
            future.cancel(mayInterrupt);
        }
    }

    private static void cancelQuietly(CompletableFuture<?> future, boolean mayInterrupt) {
        if (future != null) {
            future.cancel(mayInterrupt);
        }
    }
}

