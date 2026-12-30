/*
 *   Copyright 2026 Spicule Ltd
 *   Apache License, Version 2.0.
 */
package bi.saiku.ossie.sql.pushdown;

import bi.saiku.ossie.sql.filters.LiveDatabase;

/** {@link ExactDecimalComparisonContract} on a live PostgreSQL server; skipped unless it is configured. */
class PostgresExactDecimalComparisonTest extends ExactDecimalComparisonContract {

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
