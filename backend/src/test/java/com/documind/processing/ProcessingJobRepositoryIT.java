package com.documind.processing;

import static org.assertj.core.api.Assertions.assertThat;

import com.documind.document.DocumentRepository;
import jakarta.persistence.EntityManager;
import jakarta.persistence.EntityManagerFactory;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.time.Duration;
import java.time.Instant;
import java.util.Properties;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import javax.sql.DataSource;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.springframework.context.annotation.AnnotationConfigApplicationContext;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.data.jpa.repository.config.EnableJpaRepositories;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.orm.jpa.EntityManagerFactoryUtils;
import org.springframework.orm.jpa.JpaTransactionManager;
import org.springframework.orm.jpa.LocalContainerEntityManagerFactoryBean;
import org.springframework.orm.jpa.vendor.HibernateJpaVendorAdapter;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.annotation.EnableTransactionManagement;
import org.springframework.transaction.support.TransactionTemplate;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.postgresql.PostgreSQLContainer;
import org.testcontainers.utility.DockerImageName;
import org.testcontainers.utility.MountableFile;

/**
 * Live PostgreSQL 18 + pgvector integration tests verifying Spring Data JPA repository
 * transaction boundaries, modifying queries, fencing, and {@code clock_timestamp()} lease
 * boundary semantics across two-connection lock waits.
 * Executed via Maven Failsafe ({@code mvn verify}) when Docker is available.
 */
@Testcontainers
class ProcessingJobRepositoryIT {
    private static final Duration LOCK_WAIT_TIMEOUT = Duration.ofSeconds(5);
    private static final Duration DB_EXPIRY_WAIT_TIMEOUT = Duration.ofSeconds(8);

    @Container
    static final PostgreSQLContainer POSTGRES = new PostgreSQLContainer(
                    DockerImageName.parse("pgvector/pgvector:pg18").asCompatibleSubstituteFor("postgres"))
            .withDatabaseName("documind")
            .withEnv("DB_MIGRATOR_PASSWORD", "it-migrator")
            .withEnv("DB_BACKEND_PASSWORD", "it-backend")
            .withEnv("DB_AI_PASSWORD", "it-ai")
            .withCopyFileToContainer(
                    MountableFile.forHostPath("../infrastructure/docker/postgres/init-roles.sh", 0755),
                    "/docker-entrypoint-initdb.d/01-init-roles.sh");

    private static AnnotationConfigApplicationContext context;
    private static EntityManagerFactory emf;
    private static ProcessingJobRepository jobRepo;
    private static DocumentRepository docRepo;
    private static TransactionTemplate tx;

    @Configuration
    @EnableJpaRepositories(basePackageClasses = {ProcessingJobRepository.class, DocumentRepository.class})
    @EnableTransactionManagement
    static class JpaTestConfig {
        @Bean
        DataSource dataSource() {
            return new DriverManagerDataSource(POSTGRES.getJdbcUrl(), "documind_backend", "it-backend");
        }

        @Bean
        LocalContainerEntityManagerFactoryBean entityManagerFactory(DataSource dataSource) {
            LocalContainerEntityManagerFactoryBean factory = new LocalContainerEntityManagerFactoryBean();
            factory.setDataSource(dataSource);
            factory.setPackagesToScan("com.documind.processing", "com.documind.document");
            factory.setJpaVendorAdapter(new HibernateJpaVendorAdapter());
            Properties jpa = new Properties();
            jpa.put("hibernate.hbm2ddl.auto", "none");
            factory.setJpaProperties(jpa);
            return factory;
        }

        @Bean
        PlatformTransactionManager transactionManager(EntityManagerFactory factory) {
            return new JpaTransactionManager(factory);
        }
    }

    @BeforeAll
    static void setUp() {
        Flyway.configure()
                .dataSource(POSTGRES.getJdbcUrl(), "documind_migrator", "it-migrator")
                .schemas("flyway", "app", "ai")
                .defaultSchema("flyway")
                .locations("filesystem:../database/migrations")
                .load()
                .migrate();
        context = new AnnotationConfigApplicationContext(JpaTestConfig.class);
        emf = context.getBean(EntityManagerFactory.class);
        jobRepo = context.getBean(ProcessingJobRepository.class);
        docRepo = context.getBean(DocumentRepository.class);
        tx = new TransactionTemplate(context.getBean(PlatformTransactionManager.class));
    }

    @AfterAll
    static void tearDown() {
        if (context != null) {
            context.close();
        }
    }

    @Test
    void renewLeaseExecutesInOwnTransactionAndRejectsExpiredOrStaleWorkers() throws SQLException {
        Fixture f = createFixture();
        UUID lease1 = UUID.randomUUID();
        ProcessingJobEntity claimed = tx.execute(s ->
                jobRepo.claimSpecificJob(f.jobId, f.docId, f.ownerId, lease1, 60)).orElseThrow();
        long fence1 = claimed.getFencingToken();
        Instant initialExpiry = readLeaseExpiry(f.jobId);

        // Direct call with NO caller transaction must succeed and extend the lease.
        assertThat(jobRepo.renewLease(f.jobId, f.ownerId, lease1, fence1, 180)).isEqualTo(1);
        assertThat(readLeaseExpiry(f.jobId)).isAfter(initialExpiry);

        // Wrong owner / lease / fencing token rejected.
        assertThat(jobRepo.renewLease(f.jobId, UUID.randomUUID(), lease1, fence1, 180)).isZero();
        assertThat(jobRepo.renewLease(f.jobId, f.ownerId, UUID.randomUUID(), fence1, 180)).isZero();
        assertThat(jobRepo.renewLease(f.jobId, f.ownerId, lease1, fence1 + 99, 180)).isZero();

        // Force expiry: expired lease cannot be renewed.
        expireLeaseNow(f.jobId);
        Instant expiredAt = readLeaseExpiry(f.jobId);
        assertThat(jobRepo.renewLease(f.jobId, f.ownerId, lease1, fence1, 180)).isZero();
        assertThat(readLeaseExpiry(f.jobId)).isEqualTo(expiredAt);
    }

    @Test
    void recordNonRetryableErrorExecutesInOwnTransactionAndCannotOverwriteNewerAttempt() throws SQLException {
        Fixture f = createFixture();
        UUID lease1 = UUID.randomUUID();
        long fence1 = tx.execute(s ->
                jobRepo.claimSpecificJob(f.jobId, f.docId, f.ownerId, lease1, 60)).orElseThrow().getFencingToken();

        // Direct call with NO caller transaction succeeds for active lease + fence
        // and stamps updated_at using wall-clock time.
        Instant beforeFallback = readDbClock();
        assertThat(jobRepo.recordNonRetryableError(
                f.jobId, f.ownerId, lease1, fence1, ProcessingErrorCodes.AI_AUTH_ERROR, "auth failed"))
                .isEqualTo(1);
        assertThat(readErrorCode(f.jobId)).isEqualTo(ProcessingErrorCodes.AI_AUTH_ERROR);
        assertThat(readUpdatedAt(f.jobId)).isAfterOrEqualTo(beforeFallback);

        // Expire attempt 1, reap into RETRY_WAIT, and claim attempt 2 (must clear stale error fields).
        expireLeaseNow(f.jobId);
        assertThat(jobRepo.recordNonRetryableError(
                f.jobId, f.ownerId, lease1, fence1, ProcessingErrorCodes.CORRUPT_DOCUMENT, "late"))
                .isZero();
        Instant now = Instant.now();
        Integer reaped = tx.execute(s -> jobRepo.reapMarkRetryWait(
                f.jobId, f.ownerId, lease1, fence1, ProcessingErrorCodes.LEASE_EXPIRED, "expired", now));
        assertThat(reaped).isEqualTo(1);
        makeDueNow(f.jobId);

        UUID lease2 = UUID.randomUUID();
        ProcessingJobEntity attempt2 = tx.execute(s ->
                jobRepo.claimSpecificJob(f.jobId, f.docId, f.ownerId, lease2, 60)).orElseThrow();
        assertThat(attempt2.getFencingToken()).isGreaterThan(fence1);
        assertThat(readErrorCode(f.jobId)).isNull();

        // Attempt 1's stale lease/fence cannot overwrite attempt 2.
        assertThat(jobRepo.recordNonRetryableError(
                f.jobId, f.ownerId, lease1, fence1, ProcessingErrorCodes.STORAGE_ERROR, "stale overwrite"))
                .isZero();
        assertThat(readErrorCode(f.jobId)).isNull();
    }

    /**
     * Test A — Lease renewal lock-wait race:
     * Connection A locks the job row; Connection B starts renewLease() while now() < lease_expires_at,
     * blocks waiting on Connection A's row lock until DB clock_timestamp() > lease_expires_at,
     * then unblocks and MUST update 0 rows.
     */
    @Test
    void renewLeaseRejectsExpiredLeaseAfterBlockingOnJobRowLock() throws Exception {
        Fixture f = createFixture();
        UUID lease = UUID.randomUUID();
        long fence = tx.execute(s ->
                jobRepo.claimSpecificJob(f.jobId, f.docId, f.ownerId, lease, 60)).orElseThrow().getFencingToken();
        Instant expiry = setLeaseSecondsFromClock(f.jobId, 2);

        CountDownLatch txBStarted = new CountDownLatch(1);
        AtomicInteger pidB = new AtomicInteger();
        AtomicReference<Boolean> txBStartedBeforeExpiry = new AtomicReference<>();
        CompletableFuture<Integer> renewResult;

        try (Connection connA = openBackendConnection()) {
            connA.setAutoCommit(false);
            lockJobRow(connA, f.jobId);

            renewResult = CompletableFuture.supplyAsync(() -> tx.execute(s -> {
                EntityManager em = currentEntityManager();
                pidB.set(currentBackendPid(em));
                txBStartedBeforeExpiry.set(isTxStartBeforeExpiry(em, f.jobId));
                txBStarted.countDown();
                return jobRepo.renewLease(f.jobId, f.ownerId, lease, fence, 180);
            }));

            assertThat(txBStarted.await(5, TimeUnit.SECONDS)).isTrue();
            assertThat(txBStartedBeforeExpiry.get()).isTrue();
            awaitBackendBlockedOnLock(pidB.get(), LOCK_WAIT_TIMEOUT);
            awaitDbClockPast(expiry, DB_EXPIRY_WAIT_TIMEOUT);
            connA.commit();
        }

        assertThat(renewResult.get(10, TimeUnit.SECONDS)).isZero();
        assertThat(readLeaseExpiry(f.jobId)).isEqualTo(expiry);
    }

    /**
     * Test D — Delayed renewal SET timestamp semantics:
     * Proves renewLease() sets lease_expires_at and updated_at using clock_timestamp() (actual
     * renewal time), NOT stale transaction-start now(), so a renewal executed later in a
     * transaction cannot fall behind the worker's monotonic tBeforeRenew + (L - M) deadline.
     */
    @Test
    void renewLeaseExtendsLeaseAndUpdatedAtFromClockTimestampNotStaleTxStartNow() throws Exception {
        Fixture f = createFixture();
        UUID lease = UUID.randomUUID();
        long fence = tx.execute(s ->
                jobRepo.claimSpecificJob(f.jobId, f.docId, f.ownerId, lease, 60)).orElseThrow().getFencingToken();

        AtomicReference<Instant> txStartRef = new AtomicReference<>();
        AtomicReference<Instant> beforeRenewRef = new AtomicReference<>();
        Integer updated = tx.execute(s -> {
            EntityManager em = currentEntityManager();
            Instant txStart = ((Timestamp) em.createNativeQuery("SELECT now()").getSingleResult()).toInstant();
            txStartRef.set(txStart);
            try {
                awaitDbClockPast(txStart.plusSeconds(2), DB_EXPIRY_WAIT_TIMEOUT);
                beforeRenewRef.set(readDbClock());
            } catch (Exception ex) {
                throw new RuntimeException(ex);
            }
            return jobRepo.renewLease(f.jobId, f.ownerId, lease, fence, 60);
        });

        assertThat(updated).isEqualTo(1);
        Instant txStart = txStartRef.get();
        Instant beforeRenew = beforeRenewRef.get();
        Instant newExpiry = readLeaseExpiry(f.jobId);
        Instant newUpdatedAt = readUpdatedAt(f.jobId);

        assertThat(newExpiry).isAfterOrEqualTo(beforeRenew.plusSeconds(60));
        assertThat(newExpiry).isAfter(txStart.plusSeconds(60));
        assertThat(newUpdatedAt).isAfterOrEqualTo(beforeRenew);
        assertThat(newUpdatedAt).isAfter(txStart);
    }

    /**
     * Test B — Non-retryable fallback lock-wait race:
     * Connection A locks the job row; Connection B starts recordNonRetryableError() while
     * now() < lease_expires_at, blocks until DB clock_timestamp() > lease_expires_at,
     * then unblocks and MUST update 0 rows without recording the error.
     */
    @Test
    void recordNonRetryableErrorRejectsExpiredLeaseAfterBlockingOnJobRowLock() throws Exception {
        Fixture f = createFixture();
        UUID lease = UUID.randomUUID();
        long fence = tx.execute(s ->
                jobRepo.claimSpecificJob(f.jobId, f.docId, f.ownerId, lease, 60)).orElseThrow().getFencingToken();
        Instant expiry = setLeaseSecondsFromClock(f.jobId, 2);

        CountDownLatch txBStarted = new CountDownLatch(1);
        AtomicInteger pidB = new AtomicInteger();
        AtomicReference<Boolean> txBStartedBeforeExpiry = new AtomicReference<>();
        CompletableFuture<Integer> fallbackResult;

        try (Connection connA = openBackendConnection()) {
            connA.setAutoCommit(false);
            lockJobRow(connA, f.jobId);

            fallbackResult = CompletableFuture.supplyAsync(() -> tx.execute(s -> {
                EntityManager em = currentEntityManager();
                pidB.set(currentBackendPid(em));
                txBStartedBeforeExpiry.set(isTxStartBeforeExpiry(em, f.jobId));
                txBStarted.countDown();
                return jobRepo.recordNonRetryableError(
                        f.jobId, f.ownerId, lease, fence, ProcessingErrorCodes.AI_AUTH_ERROR, "late error");
            }));

            assertThat(txBStarted.await(5, TimeUnit.SECONDS)).isTrue();
            assertThat(txBStartedBeforeExpiry.get()).isTrue();
            awaitBackendBlockedOnLock(pidB.get(), LOCK_WAIT_TIMEOUT);
            awaitDbClockPast(expiry, DB_EXPIRY_WAIT_TIMEOUT);
            connA.commit();
        }

        assertThat(fallbackResult.get(10, TimeUnit.SECONDS)).isZero();
        assertThat(readErrorCode(f.jobId)).isNull();
    }

    /**
     * Test C — Complementary reaper boundary after lock wait:
     * Preserves parent-first lock order (app.documents -> app.processing_jobs).
     * Reaper transaction begins strictly BEFORE lease expiry (now() < lease_expires_at), waits
     * on the parent document row lock until DB clock_timestamp() > lease_expires_at, then
     * re-validates and reaps successfully for both reapMarkRetryWait() and reapMarkFailed().
     */
    @Test
    void reaperRevalidatesUsingClockTimestampEvenWhenTxStartedBeforeExpiry() throws Exception {
        // Sub-case C1: attempt 1 -> RETRY_WAIT via lockExpiredRunningJobSkipLocked + reapMarkRetryWait
        Fixture f1 = createFixture();
        UUID lease1 = UUID.randomUUID();
        long fence1 = tx.execute(s ->
                jobRepo.claimSpecificJob(f1.jobId, f1.docId, f1.ownerId, lease1, 60)).orElseThrow().getFencingToken();

        // Unexpired lease is rejected by reaper-only queries.
        Instant earlyNow = Instant.now();
        Integer reapRetryUnexpired = tx.execute(s -> jobRepo.reapMarkRetryWait(
                f1.jobId, f1.ownerId, lease1, fence1, ProcessingErrorCodes.LEASE_EXPIRED, "exp", earlyNow));
        assertThat(reapRetryUnexpired).isZero();
        Integer reapFailUnexpired = tx.execute(s -> jobRepo.reapMarkFailed(
                f1.jobId, f1.ownerId, lease1, fence1, ProcessingErrorCodes.MAX_ATTEMPTS_EXCEEDED, "exp", earlyNow));
        assertThat(reapFailUnexpired).isZero();

        Instant expiry1 = setLeaseSecondsFromClock(f1.jobId, 2);
        CountDownLatch reaper1Started = new CountDownLatch(1);
        AtomicInteger reaper1Pid = new AtomicInteger();
        AtomicReference<Boolean> reaper1StartedBeforeExpiry = new AtomicReference<>();
        CompletableFuture<Integer> reaper1Result;

        try (Connection connA = openBackendConnection()) {
            connA.setAutoCommit(false);
            lockDocumentRow(connA, f1.docId, f1.ownerId);

            reaper1Result = CompletableFuture.supplyAsync(() -> tx.execute(s -> {
                EntityManager em = currentEntityManager();
                reaper1Pid.set(currentBackendPid(em));
                reaper1StartedBeforeExpiry.set(isTxStartBeforeExpiry(em, f1.jobId));
                reaper1Started.countDown();
                docRepo.findByIdAndOwnerIdForUpdate(f1.docId, f1.ownerId).orElseThrow();
                assertThat(jobRepo.lockExpiredRunningJobSkipLocked(f1.jobId, f1.docId, f1.ownerId)).isPresent();
                return jobRepo.reapMarkRetryWait(
                        f1.jobId, f1.ownerId, lease1, fence1,
                        ProcessingErrorCodes.LEASE_EXPIRED, "expired during wait", Instant.now());
            }));

            assertThat(reaper1Started.await(5, TimeUnit.SECONDS)).isTrue();
            assertThat(reaper1StartedBeforeExpiry.get()).isTrue();
            awaitBackendBlockedOnLock(reaper1Pid.get(), LOCK_WAIT_TIMEOUT);
            awaitDbClockPast(expiry1, DB_EXPIRY_WAIT_TIMEOUT);
            connA.commit();
        }

        assertThat(reaper1Result.get(10, TimeUnit.SECONDS)).isEqualTo(1);
        assertThat(readJobState(f1.jobId)).isEqualTo(ProcessingJobState.RETRY_WAIT.name());

        // Sub-case C2: terminal failure via lockExpiredRunningJobSkipLocked + reapMarkFailed
        Fixture f2 = createFixture();
        UUID lease2 = UUID.randomUUID();
        long fence2 = tx.execute(s ->
                jobRepo.claimSpecificJob(f2.jobId, f2.docId, f2.ownerId, lease2, 60)).orElseThrow().getFencingToken();
        Instant expiry2 = setLeaseSecondsFromClock(f2.jobId, 2);

        CountDownLatch reaper2Started = new CountDownLatch(1);
        AtomicInteger reaper2Pid = new AtomicInteger();
        AtomicReference<Boolean> reaper2StartedBeforeExpiry = new AtomicReference<>();
        CompletableFuture<Integer> reaper2Result;

        try (Connection connA = openBackendConnection()) {
            connA.setAutoCommit(false);
            lockDocumentRow(connA, f2.docId, f2.ownerId);

            reaper2Result = CompletableFuture.supplyAsync(() -> tx.execute(s -> {
                EntityManager em = currentEntityManager();
                reaper2Pid.set(currentBackendPid(em));
                reaper2StartedBeforeExpiry.set(isTxStartBeforeExpiry(em, f2.jobId));
                reaper2Started.countDown();
                docRepo.findByIdAndOwnerIdForUpdate(f2.docId, f2.ownerId).orElseThrow();
                assertThat(jobRepo.lockExpiredRunningJobSkipLocked(f2.jobId, f2.docId, f2.ownerId)).isPresent();
                return jobRepo.reapMarkFailed(
                        f2.jobId, f2.ownerId, lease2, fence2,
                        ProcessingErrorCodes.MAX_ATTEMPTS_EXCEEDED, "expired during wait", Instant.now());
            }));

            assertThat(reaper2Started.await(5, TimeUnit.SECONDS)).isTrue();
            assertThat(reaper2StartedBeforeExpiry.get()).isTrue();
            awaitBackendBlockedOnLock(reaper2Pid.get(), LOCK_WAIT_TIMEOUT);
            awaitDbClockPast(expiry2, DB_EXPIRY_WAIT_TIMEOUT);
            connA.commit();
        }

        assertThat(reaper2Result.get(10, TimeUnit.SECONDS)).isEqualTo(1);
        assertThat(readJobState(f2.jobId)).isEqualTo(ProcessingJobState.FAILED.name());
    }

    @Test
    void workerOutcomeQueriesRejectExpiredLeasesEvenAfterParentLockWait() throws Exception {
        Fixture f = createFixture();
        UUID lease = UUID.randomUUID();
        long fence = tx.execute(s ->
                jobRepo.claimSpecificJob(f.jobId, f.docId, f.ownerId, lease, 60)).orElseThrow().getFencingToken();
        Instant expiry = setLeaseSecondsFromClock(f.jobId, 2);

        CountDownLatch txBStarted = new CountDownLatch(1);
        AtomicInteger pidB = new AtomicInteger();
        AtomicReference<Boolean> txBStartedBeforeExpiry = new AtomicReference<>();
        CompletableFuture<Integer> delayedComplete;

        try (Connection connA = openBackendConnection()) {
            connA.setAutoCommit(false);
            lockDocumentRow(connA, f.docId, f.ownerId);

            delayedComplete = CompletableFuture.supplyAsync(() -> tx.execute(s -> {
                EntityManager em = currentEntityManager();
                pidB.set(currentBackendPid(em));
                txBStartedBeforeExpiry.set(isTxStartBeforeExpiry(em, f.jobId));
                txBStarted.countDown();
                docRepo.findByIdAndOwnerIdForUpdate(f.docId, f.ownerId).orElseThrow();
                return jobRepo.markCompleted(f.jobId, f.ownerId, lease, fence, Instant.now());
            }));

            assertThat(txBStarted.await(5, TimeUnit.SECONDS)).isTrue();
            assertThat(txBStartedBeforeExpiry.get()).isTrue();
            awaitBackendBlockedOnLock(pidB.get(), LOCK_WAIT_TIMEOUT);
            awaitDbClockPast(expiry, DB_EXPIRY_WAIT_TIMEOUT);
            connA.commit();
        }

        assertThat(delayedComplete.get(10, TimeUnit.SECONDS)).isZero();

        Instant afterExpiry = Instant.now();
        Integer lateRetry = tx.execute(s -> jobRepo.markRetryWait(
                f.jobId, f.ownerId, lease, fence, ProcessingErrorCodes.AI_SERVICE_ERROR, "late", afterExpiry));
        assertThat(lateRetry).isZero();
        Integer lateFail = tx.execute(s -> jobRepo.markFailed(
                f.jobId, f.ownerId, lease, fence, ProcessingErrorCodes.STORAGE_ERROR, "late", afterExpiry));
        assertThat(lateFail).isZero();
    }

    private record Fixture(UUID ownerId, UUID docId, UUID jobId) {}

    private static EntityManager currentEntityManager() {
        EntityManager em = EntityManagerFactoryUtils.getTransactionalEntityManager(emf);
        if (em == null) {
            throw new IllegalStateException("Expected active transactional EntityManager");
        }
        return em;
    }

    private static int currentBackendPid(EntityManager em) {
        return ((Number) em.createNativeQuery("SELECT pg_backend_pid()").getSingleResult()).intValue();
    }

    private static boolean isTxStartBeforeExpiry(EntityManager em, UUID jobId) {
        return Boolean.TRUE.equals(em.createNativeQuery(
                        "SELECT now() < lease_expires_at FROM app.processing_jobs WHERE id = :id")
                .setParameter("id", jobId)
                .getSingleResult());
    }

    private void awaitBackendBlockedOnLock(int backendPid, Duration timeout) throws SQLException, InterruptedException {
        long deadlineNanos = System.nanoTime() + timeout.toNanos();
        try (Connection monitor = openBackendConnection();
                PreparedStatement ps = monitor.prepareStatement(
                        "SELECT wait_event_type, state FROM pg_stat_activity WHERE pid = ?")) {
            ps.setInt(1, backendPid);
            while (System.nanoTime() < deadlineNanos) {
                try (ResultSet rs = ps.executeQuery()) {
                    if (rs.next()
                            && "Lock".equals(rs.getString(1))
                            && "active".equals(rs.getString(2))) {
                        return;
                    }
                }
                Thread.sleep(20L);
            }
        }
        throw new AssertionError("Timed out waiting for PostgreSQL backend pid=" + backendPid + " to block on Lock");
    }

    private void awaitDbClockPast(Instant target, Duration timeout) throws SQLException, InterruptedException {
        long deadlineNanos = System.nanoTime() + timeout.toNanos();
        try (Connection monitor = openBackendConnection();
                PreparedStatement ps = monitor.prepareStatement("SELECT clock_timestamp() > ?")) {
            ps.setTimestamp(1, Timestamp.from(target));
            while (System.nanoTime() < deadlineNanos) {
                try (ResultSet rs = ps.executeQuery()) {
                    if (rs.next() && rs.getBoolean(1)) {
                        return;
                    }
                }
                Thread.sleep(25L);
            }
        }
        throw new AssertionError("Timed out waiting for PostgreSQL clock_timestamp() to pass " + target);
    }

    private static void lockJobRow(Connection conn, UUID jobId) throws SQLException {
        try (PreparedStatement ps = conn.prepareStatement(
                "SELECT id FROM app.processing_jobs WHERE id = ? FOR UPDATE")) {
            ps.setObject(1, jobId);
            try (ResultSet rs = ps.executeQuery()) {
                assertThat(rs.next()).isTrue();
            }
        }
    }

    private static void lockDocumentRow(Connection conn, UUID docId, UUID ownerId) throws SQLException {
        try (PreparedStatement ps = conn.prepareStatement(
                "SELECT id FROM app.documents WHERE id = ? AND owner_id = ? FOR UPDATE")) {
            ps.setObject(1, docId);
            ps.setObject(2, ownerId);
            try (ResultSet rs = ps.executeQuery()) {
                assertThat(rs.next()).isTrue();
            }
        }
    }

    private Fixture createFixture() throws SQLException {
        UUID ownerId = UUID.randomUUID();
        UUID docId = UUID.randomUUID();
        UUID jobId = UUID.randomUUID();
        try (Connection conn = openBackendConnection()) {
            try (PreparedStatement u = conn.prepareStatement(
                    "INSERT INTO app.users (id, email, password_hash, display_name) VALUES (?, ?, 'hash', 'IT')")) {
                u.setObject(1, ownerId);
                u.setString(2, "it-" + ownerId + "@example.com");
                u.executeUpdate();
            }
            try (PreparedStatement d = conn.prepareStatement(
                    "INSERT INTO app.documents (id, owner_id, filename, media_type, size_bytes, sha256, storage_key, status) "
                            + "VALUES (?, ?, 'a.pdf', 'application/pdf', 10, ?, ?, 'UPLOADED')")) {
                d.setObject(1, docId);
                d.setObject(2, ownerId);
                d.setString(3, docId.toString().replace("-", "").repeat(2));
                d.setString(4, "keys/" + docId);
                d.executeUpdate();
            }
            try (PreparedStatement j = conn.prepareStatement(
                    "INSERT INTO app.processing_jobs (id, document_id, owner_id, state, attempts, max_attempts) "
                            + "VALUES (?, ?, ?, 'PENDING', 0, 3)")) {
                j.setObject(1, jobId);
                j.setObject(2, docId);
                j.setObject(3, ownerId);
                j.executeUpdate();
            }
        }
        return new Fixture(ownerId, docId, jobId);
    }

    private Instant readLeaseExpiry(UUID jobId) throws SQLException {
        try (Connection conn = openBackendConnection();
                PreparedStatement ps = conn.prepareStatement(
                        "SELECT lease_expires_at FROM app.processing_jobs WHERE id = ?")) {
            ps.setObject(1, jobId);
            try (ResultSet rs = ps.executeQuery()) {
                assertThat(rs.next()).isTrue();
                Timestamp ts = rs.getTimestamp(1);
                return ts == null ? null : ts.toInstant();
            }
        }
    }

    private Instant readUpdatedAt(UUID jobId) throws SQLException {
        try (Connection conn = openBackendConnection();
                PreparedStatement ps = conn.prepareStatement(
                        "SELECT updated_at FROM app.processing_jobs WHERE id = ?")) {
            ps.setObject(1, jobId);
            try (ResultSet rs = ps.executeQuery()) {
                assertThat(rs.next()).isTrue();
                return rs.getTimestamp(1).toInstant();
            }
        }
    }

    private Instant readDbClock() throws SQLException {
        try (Connection conn = openBackendConnection();
                PreparedStatement ps = conn.prepareStatement("SELECT clock_timestamp()")) {
            try (ResultSet rs = ps.executeQuery()) {
                assertThat(rs.next()).isTrue();
                return rs.getTimestamp(1).toInstant();
            }
        }
    }

    private String readErrorCode(UUID jobId) throws SQLException {
        try (Connection conn = openBackendConnection();
                PreparedStatement ps = conn.prepareStatement(
                        "SELECT error_code FROM app.processing_jobs WHERE id = ?")) {
            ps.setObject(1, jobId);
            try (ResultSet rs = ps.executeQuery()) {
                assertThat(rs.next()).isTrue();
                return rs.getString(1);
            }
        }
    }

    private String readJobState(UUID jobId) throws SQLException {
        try (Connection conn = openBackendConnection();
                PreparedStatement ps = conn.prepareStatement(
                        "SELECT state FROM app.processing_jobs WHERE id = ?")) {
            ps.setObject(1, jobId);
            try (ResultSet rs = ps.executeQuery()) {
                assertThat(rs.next()).isTrue();
                return rs.getString(1);
            }
        }
    }

    private void expireLeaseNow(UUID jobId) throws SQLException {
        try (Connection conn = openBackendConnection();
                PreparedStatement ps = conn.prepareStatement(
                        "UPDATE app.processing_jobs SET lease_expires_at = clock_timestamp() - interval '1 second' WHERE id = ?")) {
            ps.setObject(1, jobId);
            assertThat(ps.executeUpdate()).isEqualTo(1);
        }
    }

    private Instant setLeaseSecondsFromClock(UUID jobId, int seconds) throws SQLException {
        try (Connection conn = openBackendConnection();
                PreparedStatement ps = conn.prepareStatement(
                        "UPDATE app.processing_jobs SET lease_expires_at = clock_timestamp() + make_interval(secs => ?) "
                                + "WHERE id = ? RETURNING lease_expires_at")) {
            ps.setInt(1, seconds);
            ps.setObject(2, jobId);
            try (ResultSet rs = ps.executeQuery()) {
                assertThat(rs.next()).isTrue();
                return rs.getTimestamp(1).toInstant();
            }
        }
    }

    private void makeDueNow(UUID jobId) throws SQLException {
        try (Connection conn = openBackendConnection();
                PreparedStatement ps = conn.prepareStatement(
                        "UPDATE app.processing_jobs SET next_run_at = clock_timestamp() - interval '1 second' WHERE id = ?")) {
            ps.setObject(1, jobId);
            assertThat(ps.executeUpdate()).isEqualTo(1);
        }
    }

    private static Connection openBackendConnection() throws SQLException {
        return DriverManager.getConnection(POSTGRES.getJdbcUrl(), "documind_backend", "it-backend");
    }
}
