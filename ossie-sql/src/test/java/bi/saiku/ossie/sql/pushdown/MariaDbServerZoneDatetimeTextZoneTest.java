/*
 *   Copyright 2026 Spicule Ltd
 *   Apache License, Version 2.0.
 */
package bi.saiku.ossie.sql.pushdown;

import bi.saiku.ossie.sql.filters.LiveDatabase;

/** {@link DatetimeTextZoneContract} on a live MariaDb server with the session zone set to America/New_York; skipped unless {@code ossie.test.mariadb.url} is set. */
class MariaDbServerZoneDatetimeTextZoneTest extends DatetimeTextZoneContract {

    private final LiveDatabase db = LiveDatabase.require("mariadb");

    @Override
    protected String jdbcUrl() {
        return db.url() + "&sessionVariables=time_zone=%27America/New_York%27";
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
    protected String columnType(String type) {
        return type.equals("TIMESTAMP") ? "DATETIME" : type;
    }
}
