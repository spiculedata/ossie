/*
 *   Copyright 2026 Spicule Ltd
 *   Apache License, Version 2.0.
 */
package bi.saiku.ossie.sql.pushdown;

import bi.saiku.ossie.sql.filters.LiveDatabase;
import java.util.List;

class PostgresStringCastRoundTripTest extends StringCastRoundTripContract {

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

    @Override
    protected List<Case> cases() {
        return withCases(List.of(
                new Case("CASE WHEN CAST(infinity AS DOUBLE) > 1e308 THEN 'inf' END", "inf"),
                new Case("CASE WHEN CAST(nan AS DOUBLE) <> 0 THEN 'nan' END", "nan")));
    }
}
