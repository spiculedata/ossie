/*
 *   Copyright 2026 Spicule Ltd
 *   Apache License, Version 2.0.
 */
package bi.saiku.ossie.sql.pushdown;

import bi.saiku.ossie.sql.filters.LiveDatabase;

/**
 * {@link LikeRoundTripContract} on a live MariaDB server, which shares the MySQL dialect; skipped
 * unless {@code ossie.test.mariadb.url} (or {@code OSSIE_TEST_MARIADB_URL}) is set. The text column
 * uses a binary collation so that matching is case-sensitive, as on the other engines.
 */
class MariaDbLikeRoundTripTest extends LikeRoundTripContract {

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
    protected String textColumnType() {
        return "VARCHAR(64) CHARACTER SET utf8mb4 COLLATE utf8mb4_bin";
    }
}
