/*
 *   Copyright 2026 Spicule Ltd
 *   Apache License, Version 2.0.
 */
package bi.saiku.ossie.sql.filters;

/**
 * {@link CharColumnFilterContract} on a live server; skipped unless {@code ossie.test.mysql.url} (or
 * {@code OSSIE_TEST_MYSQL_URL}) is set. The table keeps the server's default collation (utf8mb4_0900_ai_ci on MySQL 8, a no-pad collation).
 */
class MySqlCharColumnFilterTest extends CharColumnFilterContract {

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
}
