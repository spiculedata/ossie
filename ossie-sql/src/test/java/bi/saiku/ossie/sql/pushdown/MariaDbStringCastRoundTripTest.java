/*
 *   Copyright 2026 Spicule Ltd
 *   Apache License, Version 2.0.
 */
package bi.saiku.ossie.sql.pushdown;

import bi.saiku.ossie.sql.filters.LiveDatabase;
import java.util.List;

/**
 * {@link StringCastRoundTripContract} on a live MariaDB server, which shares the MySQL dialect; skipped
 * unless {@code ossie.test.mariadb.url} (or {@code OSSIE_TEST_MARIADB_URL}) is set.
 */
class MariaDbStringCastRoundTripTest extends StringCastRoundTripContract {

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

    /** MariaDB has no infinite DOUBLE: Calcite's infinite result must fail rather than be clamped. */
    @Override
    protected List<Case> cases() {
        return withCases(List.of(new Case("CAST(dbig AS DOUBLE)", ERROR), new Case("CAST(infinity AS DOUBLE)", ERROR)));
    }

    @Override
    protected boolean skipsOnlySpaceAndTabBeforeNumbers() {
        return true;
    }

    @Override
    protected boolean castsExponentToDecimal() {
        return false;
    }

    /**
     * VARCHAR(64), which InnoDB may store off the row (more than 255 bytes in utf8mb4): MariaDB's
     * strict mode rejects a row of this many VARCHAR(30) columns as too large. Not TEXT, which
     * Calcite reads as a column of type ANY (see the PR notes).
     */
    @Override
    protected String columnType(String type) {
        return type.startsWith("VARCHAR") ? "VARCHAR(64)" : type;
    }
}
