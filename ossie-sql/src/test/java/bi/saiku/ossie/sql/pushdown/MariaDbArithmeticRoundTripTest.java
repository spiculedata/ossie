/*
 *   Copyright 2026 Spicule Ltd
 *   Apache License, Version 2.0.
 */
package bi.saiku.ossie.sql.pushdown;

import bi.saiku.ossie.sql.filters.LiveDatabase;

/**
 * {@link ArithmeticRoundTripContract} on a live MariaDB server, which shares the MySQL dialect;
 * skipped unless {@code ossie.test.mariadb.url} (or {@code OSSIE_TEST_MARIADB_URL}) is set.
 */
class MariaDbArithmeticRoundTripTest extends ArithmeticRoundTripContract {

    private final LiveDatabase db = LiveDatabase.require("mariadb");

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
