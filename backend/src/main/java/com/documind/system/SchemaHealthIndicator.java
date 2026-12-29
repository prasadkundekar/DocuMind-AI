package com.documind.system;

import org.springframework.boot.health.contributor.Health;
import org.springframework.boot.health.contributor.HealthIndicator;
import org.springframework.stereotype.Component;

/** Exposed as the "schema" contributor of the readiness group. */
@Component
class SchemaHealthIndicator implements HealthIndicator {
    private final DatabaseCheck database;

    SchemaHealthIndicator(DatabaseCheck database) {
        this.database = database;
    }

    @Override
    public Health health() {
        return database.isReady() ? Health.up().build() : Health.down().build();
    }
}
