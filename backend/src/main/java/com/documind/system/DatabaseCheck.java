package com.documind.system;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.dao.DataAccessException;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Component;

@Component
public class DatabaseCheck {
    private static final Logger log = LoggerFactory.getLogger(DatabaseCheck.class);
    private final JdbcClient jdbc;

    DatabaseCheck(JdbcClient jdbc) {
        this.jdbc = jdbc;
    }

    /** True only if the database answers and migrations have been applied. */
    public boolean isReady() {
        try {
            return jdbc.sql("SELECT count(*) FROM app.system_metadata WHERE key = 'foundation'")
                    .query(Integer.class)
                    .single() == 1;
        } catch (DataAccessException ex) {
            log.warn("Database check failed: {}", ex.getMostSpecificCause().getMessage());
            return false;
        }
    }
}
