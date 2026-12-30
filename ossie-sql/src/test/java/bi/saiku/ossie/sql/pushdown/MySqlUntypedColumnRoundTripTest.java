/*
 *   Copyright 2026 Spicule Ltd
 *   Apache License, Version 2.0.
 */
package bi.saiku.ossie.sql.pushdown;

import bi.saiku.ossie.sql.filters.LiveDatabase;
import java.util.List;

/**
 * {@link UntypedColumnRoundTripContract} on a live MySQL 8.4 server; skipped unless {@code
 * ossie.test.mysql.url} (or {@code OSSIE_TEST_MYSQL_URL}) is set.
 */
class MySqlUntypedColumnRoundTripTest extends UntypedColumnRoundTripContract {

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
    protected List<String> textTypes() {
        return List.of("TINYTEXT", "TEXT", "MEDIUMTEXT", "LONGTEXT");
    }

    @Override
    protected String untypedType() {
        return "JSON";
    }

    @Override
    protected String untypedValue() {
        return "'\"7abc\"'";
    }

    @Override
    protected String decimalUnsignedType() {
        return "DECIMAL(5,2) UNSIGNED";
    }

    @Override
    protected String textCastType() {
        return "CHAR";
    }
}
