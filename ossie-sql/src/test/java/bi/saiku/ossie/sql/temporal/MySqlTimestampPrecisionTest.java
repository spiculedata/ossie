/*
 *   Copyright 2026 Spicule Ltd
 *   Apache License, Version 2.0.
 */
package bi.saiku.ossie.sql.temporal;

import bi.saiku.ossie.sql.filters.LiveDatabase;
import java.util.List;

/**
 * {@link TimestampPrecisionContract} on a live MySQL server; skipped unless {@code
 * ossie.test.mysql.url} (or {@code OSSIE_TEST_MYSQL_URL}) is set.
 */
class MySqlTimestampPrecisionTest extends TimestampPrecisionContract {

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
        return "DATETIME(6)";
    }

    @Override
    protected List<String> otherTimestampTypes() {
        return List.of("TIMESTAMP(6) NULL");
    }
}
