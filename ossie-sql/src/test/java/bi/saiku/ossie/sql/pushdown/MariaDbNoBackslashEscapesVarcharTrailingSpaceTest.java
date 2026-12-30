/*
 *   Copyright 2026 Spicule Ltd
 *   Apache License, Version 2.0.
 */
package bi.saiku.ossie.sql.pushdown;

import bi.saiku.ossie.sql.filters.LiveDatabase;

class MariaDbNoBackslashEscapesVarcharTrailingSpaceTest extends VarcharTrailingSpaceContract {

    private final LiveDatabase db = LiveDatabase.require("mariadb");

    @Override
    protected String jdbcUrl() {
        return db.url() + (db.url().contains("?") ? "&" : "?") + "sessionVariables=sql_mode=NO_BACKSLASH_ESCAPES";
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
    protected boolean testsCollation() {
        return true;
    }

    @Override
    protected boolean padsSpaces() {
        return true;
    }
}
