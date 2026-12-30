/*
 *   Copyright 2026 Spicule Ltd
 *   Apache License, Version 2.0.
 */
package bi.saiku.ossie.sql.factory;

import bi.saiku.ossie.sql.filters.LiveDatabase;

/**
 * {@link LargeAverageContract} on a live server; skipped unless {@code ossie.test.postgres.url} (or
 * {@code OSSIE_TEST_POSTGRES_URL}) is set.
 */
class PostgresLargeAverageTest extends LargeAverageContract {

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
