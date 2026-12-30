/*
 *   Copyright 2026 Spicule Ltd
 *   Apache License, Version 2.0.
 */
package bi.saiku.ossie.sql.pushdown;

import bi.saiku.ossie.sql.filters.LiveDatabase;
import java.util.List;

/**
 * {@link UntypedColumnRoundTripContract} on a live MariaDB 11.8 server; skipped unless {@code
 * ossie.test.mariadb.url} (or {@code OSSIE_TEST_MARIADB_URL}) is set.
 */
class MariaDbUntypedColumnRoundTripTest extends UntypedColumnRoundTripContract {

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
    protected List<String> textTypes() {
        return List.of("TINYTEXT", "TEXT", "MEDIUMTEXT", "LONGTEXT");
    }

    @Override
    protected String untypedType() {
        return "UUID";
    }

    @Override
    protected String untypedValue() {
        return "'a0eebc99-9c0b-4ef8-bb6d-6bb9bd380a11'";
    }

    @Override
    protected String decimalUnsignedType() {
        return "DECIMAL(5,2) UNSIGNED";
    }

    @Override
    protected String textCastType() {
        return "CHAR";
    }

    @Override
    protected String untypedText() {
        return "a0eebc99-9c0b-4ef8-bb6d-6bb9bd380a11";
    }

    @Override
    protected boolean untypedTextIgnoresCase() {
        return true;
    }

    @Override
    protected String untypedOtherText() {
        return "ffffffff-0000-0000-0000-000000000000";
    }
}
