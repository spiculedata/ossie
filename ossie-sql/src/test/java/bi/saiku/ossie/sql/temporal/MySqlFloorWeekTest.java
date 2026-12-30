/*
 *   Copyright 2026 Spicule Ltd
 *   Apache License, Version 2.0.
 */
package bi.saiku.ossie.sql.temporal;

import bi.saiku.ossie.sql.filters.LiveDatabase;

/** {@link FloorWeekContract} on a live MySQL database. */
class MySqlFloorWeekTest extends FloorWeekContract {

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
    protected String timestampType() {
        return "DATETIME";
    }
}
