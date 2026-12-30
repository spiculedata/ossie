/*
 *   Copyright 2026 Spicule Ltd
 *   Apache License, Version 2.0.
 */
package bi.saiku.ossie.sql.pushdown;

import bi.saiku.ossie.sql.filters.LiveDatabase;

/**
 * {@link ArithmeticRoundTripContract} on a live PostgreSQL server, where {@code ^} is POWER and
 * {@code #} is XOR; skipped unless {@code ossie.test.postgres.url} (or {@code
 * OSSIE_TEST_POSTGRES_URL}) is set.
 */
class PostgresArithmeticRoundTripTest extends ArithmeticRoundTripContract {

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
}
