/*
 *   Copyright 2026 Spicule Ltd
 *   Apache License, Version 2.0.
 */
package bi.saiku.ossie.sql.pushdown;

import bi.saiku.ossie.sql.filters.LiveDatabase;

/**
 * {@link NumericPushdownContract} on a live Postgres server; skipped unless {@code ossie.test.postgres.url}
 * (or {@code OSSIE_TEST_POSTGRES_URL}) is set.
 */
class PostgresNumericPushdownTest extends NumericPushdownContract {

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
    protected String doubleType() {
        return "DOUBLE PRECISION";
    }
}
