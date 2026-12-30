/*
 *   Copyright 2026 Spicule Ltd
 *   Apache License, Version 2.0.
 */
package bi.saiku.ossie.sql.pushdown;

import bi.saiku.ossie.sql.filters.LiveDatabase;

/**
 * {@link ArithmeticRoundTripContract} on a live MySQL server, where {@code ^} is unsigned XOR, {@code
 * /} divides exactly and division by zero returns NULL; skipped unless {@code ossie.test.mysql.url}
 * (or {@code OSSIE_TEST_MYSQL_URL}) is set.
 */
class MySqlArithmeticRoundTripTest extends ArithmeticRoundTripContract {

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
    protected String doubleType() {
        return "DOUBLE";
    }

    @Override
    protected String[] unsignedTypes() {
        return new String[] {"BIGINT UNSIGNED", "INT UNSIGNED"};
    }

    @Override
    protected boolean skipsDivisionInOr() {
        return true;
    }
}
