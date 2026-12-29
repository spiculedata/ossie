/*
 *   Copyright 2026 Spicule Ltd
 *   Apache License, Version 2.0.
 */
package bi.saiku.ossie.sql.filters;

/**
 * {@link CharColumnFilterContract} on a live server; skipped unless {@code ossie.test.postgres.url} (or
 * {@code OSSIE_TEST_POSTGRES_URL}) is set.
 */
class PostgresCharColumnFilterTest extends CharColumnFilterContract {

    private final LiveDatabase db = LiveDatabase.require("postgres");

    @Override
    protected String jdbcUrl() {
        return db.url();
    }

    @Override
    protected boolean matchesLongInListsOnChar() {
        return false;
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
