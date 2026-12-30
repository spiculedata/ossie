/*
 *   Copyright 2026 Spicule Ltd
 *   Apache License, Version 2.0.
 */
package bi.saiku.ossie.sql.pushdown;

import bi.saiku.ossie.sql.filters.LiveDatabase;

/**
 * {@link NullOrderingContract} on a live MySQL server; skipped unless {@code
 * ossie.test.mysql.url} (or {@code OSSIE_TEST_MYSQL_URL}) is set.
 */
class MySqlNullOrderingTest extends NullOrderingContract {

    private final LiveDatabase db = LiveDatabase.require("mysql");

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

    /** MySQL rejects {@code GROUP BY f(c) ORDER BY f(c) IS NULL} under {@code only_full_group_by}. */
    @Override
    protected boolean mayRejectGroupedNullKeys() {
        return true;
    }
}
