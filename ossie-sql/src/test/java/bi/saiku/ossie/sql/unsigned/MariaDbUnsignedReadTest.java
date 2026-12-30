/*
 *   Copyright 2026 Spicule Ltd
 *   Apache License, Version 2.0.
 */
package bi.saiku.ossie.sql.unsigned;

import bi.saiku.ossie.sql.filters.LiveDatabase;

/** {@link UnsignedReadContract} on a live MariaDB server. */
class MariaDbUnsignedReadTest extends UnsignedReadContract {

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
    protected String[] unsignedTypes() {
        return new String[] {"BIGINT UNSIGNED", "INT UNSIGNED", "SMALLINT UNSIGNED", "TINYINT UNSIGNED"};
    }
}
