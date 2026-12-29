/*
 *   Copyright 2026 Spicule Ltd
 *   Apache License, Version 2.0.
 */
package bi.saiku.ossie.sql.filters;

/**
 * {@link FilterRoundTripContract} on a live MySQL server; skipped unless {@code
 * ossie.test.mysql.url} (or {@code OSSIE_TEST_MYSQL_URL}) is set. The text column uses a binary,
 * no-pad collation so that equality is exact, as on the other engines.
 */
class MySqlFilterRoundTripTest extends FilterRoundTripContract {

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
    protected String timestampColumnType() {
        return "DATETIME";
    }

    @Override
    protected String textColumnType() {
        return "VARCHAR(64) CHARACTER SET utf8mb4 COLLATE utf8mb4_0900_bin";
    }
}
