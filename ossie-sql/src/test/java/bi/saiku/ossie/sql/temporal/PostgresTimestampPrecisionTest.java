/*
 *   Copyright 2026 Spicule Ltd
 *   Apache License, Version 2.0.
 */
package bi.saiku.ossie.sql.temporal;

import bi.saiku.ossie.sql.filters.LiveDatabase;
import java.util.List;

/**
 * {@link TimestampPrecisionContract} on a live PostgreSQL server; skipped unless {@code
 * ossie.test.postgres.url} (or {@code OSSIE_TEST_POSTGRES_URL}) is set.
 */
class PostgresTimestampPrecisionTest extends TimestampPrecisionContract {

    private final LiveDatabase db = LiveDatabase.require("postgres");

    @Override
    protected String jdbcUrl() {
        return db.url();
    }

    @Override
    protected String user() {
        return db.user();
    }

    @Override
    protected String password() {
        return db.password();
    }

    @Override
    protected List<String> otherTimestampTypes() {
        return List.of("TIMESTAMPTZ(6)");
    }
}
