/*
 *   Copyright 2026 Spicule Ltd
 *   Apache License, Version 2.0.
 */
package bi.saiku.ossie.sql.pushdown;

import bi.saiku.ossie.sql.filters.LiveDatabase;

/** {@link DatetimeTextZoneContract} on a live Postgres server with the session zone set to America/New_York; skipped unless {@code ossie.test.postgres.url} is set. */
class PostgresServerZoneDatetimeTextZoneTest extends DatetimeTextZoneContract {

    private final LiveDatabase db = LiveDatabase.require("postgres");

    @Override
    protected String jdbcUrl() {
        return db.url() + "?options=-c%20TimeZone%3DAmerica/New_York";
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
