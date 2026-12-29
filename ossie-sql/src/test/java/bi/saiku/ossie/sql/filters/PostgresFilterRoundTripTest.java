/*
 *   Copyright 2026 Spicule Ltd
 *   Apache License, Version 2.0.
 */
package bi.saiku.ossie.sql.filters;

/**
 * {@link FilterRoundTripContract} on a live PostgreSQL server; skipped unless {@code
 * ossie.test.postgres.url} (or {@code OSSIE_TEST_POSTGRES_URL}) is set.
 */
class PostgresFilterRoundTripTest extends FilterRoundTripContract {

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
    protected boolean storesNulCharacters() {
        return false;
    }
}
