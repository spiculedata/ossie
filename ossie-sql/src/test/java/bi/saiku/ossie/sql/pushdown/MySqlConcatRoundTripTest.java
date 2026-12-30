/*
 *   Copyright 2026 Spicule Ltd
 *   Apache License, Version 2.0.
 */
package bi.saiku.ossie.sql.pushdown;

import bi.saiku.ossie.sql.filters.LiveDatabase;

/**
 * {@link ConcatRoundTripContract} on a live MySQL server, whose default sql_mode reads {@code ||}
 * as logical OR; skipped unless {@code ossie.test.mysql.url} (or {@code OSSIE_TEST_MYSQL_URL}) is
 * set. The reference queries use MySQL's {@code CONCAT}.
 */
class MySqlConcatRoundTripTest extends ConcatRoundTripContract {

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

    @Override
    protected String concat(String left, String right) {
        return "CONCAT(" + left + ", " + right + ")";
    }

    @Override
    protected String textCastType() {
        return "CHAR";
    }
}
