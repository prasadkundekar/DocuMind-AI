package com.documind.processing;

import static org.assertj.core.api.Assertions.assertThat;

import java.lang.reflect.Method;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.springframework.data.jpa.repository.Query;

class ProcessingMigrationAndRepositoryContractTest {
    private static final Path MIGRATIONS_DIR = Path.of("..", "database", "migrations");

    @Test
    void v4AndV5MigrationsContainRequiredTenantSafetyFencingAndIndexesWithLfEndings() throws Exception {
        String v4 = Files.readString(MIGRATIONS_DIR.resolve("V4__processing_jobs.sql"));
        String v5 = Files.readString(MIGRATIONS_DIR.resolve("V5__document_chunks.sql"));

        assertThat(v4).doesNotContain("\r\n");
        assertThat(v5).doesNotContain("\r\n");

        // V4 invariants
        assertThat(v4)
                .contains("ADD CONSTRAINT uq_documents_id_owner UNIQUE (id, owner_id)")
                .contains("CREATE SEQUENCE app.processing_fence_seq AS bigint")
                .contains("FOREIGN KEY (document_id, owner_id)")
                .contains("REFERENCES app.documents (id, owner_id)")
                .contains("ON DELETE CASCADE")
                .contains("uq_processing_jobs_active_doc")
                .contains("chk_jobs_lease");
        assertThat(stripComments(v4).toUpperCase()).doesNotContain("GRANT ");

        // V5 invariants
        assertThat(v5)
                .contains("CREATE TABLE ai.document_ingestions")
                .contains("chk_doc_ingestions_model_not_blank")
                .contains("CREATE TABLE ai.document_chunks")
                .contains("embedding           vector(384) NOT NULL")
                .contains("to_tsvector('simple', content)")
                .contains("page_start IS NOT NULL AND page_end IS NOT NULL AND page_start >= 1 AND page_end >= page_start")
                .contains("USING hnsw (embedding vector_cosine_ops)")
                .contains("USING gin (tsv)");
        assertThat(stripComments(v5).toUpperCase()).doesNotContain("GRANT ");
    }

    private static String stripComments(String sql) {
        return sql.lines()
                .filter(line -> !line.stripLeading().startsWith("--"))
                .reduce("", (a, b) -> a + "\n" + b);
    }

    @Test
    void repositoryNativeQueriesEnforceOwnerLeaseAndFencingConditions() throws Exception {
        String claimSql = queryOf("claimNextJob", UUID.class, int.class);
        assertThat(claimSql)
                .contains("FOR UPDATE SKIP LOCKED")
                .contains("nextval('app.processing_fence_seq')")
                .contains("attempts < j.max_attempts");

        String renewSql = queryOf("renewLease", UUID.class, UUID.class, UUID.class, long.class, int.class);
        assertThat(renewSql)
                .contains("owner_id = :ownerId")
                .contains("lease_token = :leaseToken")
                .contains("fencing_token = :fencingToken")
                .contains("lease_expires_at > clock_timestamp()");

        String completeSql = queryOf("markCompleted", UUID.class, UUID.class, UUID.class, long.class, Instant.class);
        assertThat(completeSql)
                .contains("owner_id = :ownerId")
                .contains("lease_token = :leaseToken")
                .contains("fencing_token = :fencingToken")
                .contains("lease_token = NULL");

        String retrySql = queryOf(
                "markRetryWait", UUID.class, UUID.class, UUID.class, long.class, String.class, String.class, Instant.class);
        assertThat(retrySql)
                .contains("state = 'RETRY_WAIT'")
                .contains("attempts < max_attempts")
                .contains("attempts IN (1, 2)")
                .contains("WHEN attempts = 1 THEN now() + interval '30 seconds'")
                .contains("WHEN attempts = 2 THEN now() + interval '120 seconds'")
                .doesNotContain("600 seconds");

        String reapSql = queryOf("reapExpiredJobs");
        assertThat(reapSql)
                .contains("lease_expires_at <= now()")
                .contains("FOR UPDATE SKIP LOCKED")
                .contains("UPDATE app.documents d")
                .contains("e.attempts < e.max_attempts AND e.attempts IN (1, 2) THEN 'RETRY_WAIT'")
                .contains("ELSE 'FAILED'")
                .contains("WHEN e.attempts < e.max_attempts AND e.attempts = 1 THEN now() + interval '30 seconds'")
                .contains("WHEN e.attempts < e.max_attempts AND e.attempts = 2 THEN now() + interval '120 seconds'")
                .doesNotContain("600 seconds")
                .doesNotContain("ai.document_chunks")
                .doesNotContain("page_count =");
    }

    @Test
    void enforcesApprovedThreeTotalAttemptPolicyWithNoFourthAttemptClaim() throws Exception {
        String claimSql = queryOf("claimNextJob", UUID.class, int.class);
        String retrySql = queryOf(
                "markRetryWait", UUID.class, UUID.class, UUID.class, long.class, String.class, String.class, Instant.class);
        String reapSql = queryOf("reapExpiredJobs");
        String failSql = queryOf(
                "markFailed", UUID.class, UUID.class, UUID.class, long.class, String.class, String.class, Instant.class);

        // Attempt 1 -> RETRY_WAIT after 30 seconds
        assertThat(retrySql).contains("WHEN attempts = 1 THEN now() + interval '30 seconds'");
        assertThat(reapSql).contains("WHEN e.attempts < e.max_attempts AND e.attempts = 1 THEN now() + interval '30 seconds'");

        // Attempt 2 -> RETRY_WAIT after 120 seconds
        assertThat(retrySql).contains("WHEN attempts = 2 THEN now() + interval '120 seconds'");
        assertThat(reapSql).contains("WHEN e.attempts < e.max_attempts AND e.attempts = 2 THEN now() + interval '120 seconds'");

        // Attempt 3 -> terminal FAILED (markRetryWait rejects attempts=3 via attempts IN (1, 2),
        // reapExpiredJobs falls into ELSE 'FAILED', and markFailed sets state='FAILED' with completed_at)
        assertThat(retrySql).contains("AND attempts IN (1, 2)").contains("AND attempts < max_attempts");
        assertThat(reapSql).contains("ELSE 'FAILED'").doesNotContain("600 seconds");
        assertThat(failSql).contains("state = 'FAILED'").contains("completed_at = :now");

        // No 4th attempt can be claimed once attempts reaches max_attempts (3)
        assertThat(claimSql).contains("j.attempts < j.max_attempts");
        assertThat(claimSql).contains("j.state IN ('PENDING', 'RETRY_WAIT')");
        assertThat(ProcessingJobEntity.DEFAULT_MAX_ATTEMPTS).isEqualTo(3);
    }

    private static String queryOf(String methodName, Class<?>... params) throws NoSuchMethodException {
        Method method = ProcessingJobRepository.class.getMethod(methodName, params);
        Query query = method.getAnnotation(Query.class);
        assertThat(query).isNotNull();
        return query.value();
    }
}
