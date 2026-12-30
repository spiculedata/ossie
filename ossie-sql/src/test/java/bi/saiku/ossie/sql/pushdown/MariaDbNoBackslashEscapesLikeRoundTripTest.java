/*
 *   Copyright 2026 Spicule Ltd
 *   Apache License, Version 2.0.
 */
package bi.saiku.ossie.sql.pushdown;

import bi.saiku.ossie.sql.filters.LiveDatabase;

/**
 * {@link LikeRoundTripContract} on a live MariaDB server (which shares the MySQL dialect) whose
 * sessions use the {@code NO_BACKSLASH_ESCAPES} sql_mode; skipped
 * unless {@code ossie.test.mariadb.url} (or {@code OSSIE_TEST_MARIADB_URL}) is set. The text column
 * uses a binary collation so that matching is case-sensitive, as on the other engines.
 */
class MariaDbNoBackslashEscapesLikeRoundTripTest extends LikeRoundTripContract {

    private final LiveDatabase db = LiveDatabase.require("mariadb");

    @Override
    protected String jdbcUrl() {
        // every connection, including the engine's and the factory's, runs with this sql_mode
        String separator = db.url().contains("?") ? "&" : "?";
        return db.url() + separator + "sessionVariables=sql_mode=NO_BACKSLASH_ESCAPES";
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
