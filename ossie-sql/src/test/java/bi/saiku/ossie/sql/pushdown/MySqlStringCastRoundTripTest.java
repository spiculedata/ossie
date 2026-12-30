/*
 *   Copyright 2026 Spicule Ltd
 *   Apache License, Version 2.0.
 */
package bi.saiku.ossie.sql.pushdown;

import bi.saiku.ossie.sql.filters.LiveDatabase;
import java.util.List;

class MySqlStringCastRoundTripTest extends StringCastRoundTripContract {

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

    /** MySQL has no infinite DOUBLE: Calcite's infinite result must fail rather than be clamped. */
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
}
