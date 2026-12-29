package com.documind;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.sql.DriverManager;
import java.sql.SQLException;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.postgresql.PostgreSQLContainer;
import org.testcontainers.utility.DockerImageName;
import org.testcontainers.utility.MountableFile;

/** Real PostgreSQL 18 + pgvector, using the same role script and migrations as Compose. */
@Testcontainers
class DatabaseIT {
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

    @BeforeAll
    static void migrate() {
        Flyway.configure()
                .dataSource(POSTGRES.getJdbcUrl(), "documind_migrator", "it-migrator")
                .schemas("flyway", "app", "ai")
                .defaultSchema("flyway")
                .locations("filesystem:../database/migrations")
                .load()
                .migrate();
    }

    @Test
    void backendRoleReadsItsOwnSchema() throws SQLException {
        try (var connection = DriverManager.getConnection(POSTGRES.getJdbcUrl(), "documind_backend", "it-backend");
                var rows = connection.createStatement().executeQuery("SELECT value FROM app.system_metadata")) {
            assertThat(rows.next()).isTrue();
        }
    }

    @Test
    void backendRoleCannotReadAiSchema() throws SQLException {
        try (var connection = DriverManager.getConnection(POSTGRES.getJdbcUrl(), "documind_backend", "it-backend");
                var statement = connection.createStatement()) {
            assertThatThrownBy(() -> statement.executeQuery("SELECT * FROM ai.system_metadata"))
                    .hasMessageContaining("permission denied");
        }
    }

    @Test
    void usersTableEnforcesCaseInsensitiveUniqueEmailAndAiRoleIsDenied() throws SQLException {
        try (var backend = DriverManager.getConnection(POSTGRES.getJdbcUrl(), "documind_backend", "it-backend");
                var stmt = backend.createStatement()) {
            stmt.executeUpdate(
                    "INSERT INTO app.users (email, password_hash, display_name) VALUES ('it@example.com', 'hash', 'IT User')");
            assertThatThrownBy(() -> stmt.executeUpdate(
                    "INSERT INTO app.users (email, password_hash, display_name) VALUES ('IT@example.com', 'hash', 'Dup')"))
                    .hasMessageContaining("uq_users_email_lower");
        }

        try (var ai = DriverManager.getConnection(POSTGRES.getJdbcUrl(), "documind_ai", "it-ai");
                var stmt = ai.createStatement()) {
            assertThatThrownBy(() -> stmt.executeQuery("SELECT * FROM app.users"))
                    .hasMessageContaining("permission denied");
            assertThatThrownBy(() -> stmt.executeQuery("SELECT * FROM app.refresh_tokens"))
                    .hasMessageContaining("permission denied");
        }
    }
}
