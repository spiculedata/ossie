/*
 *   Copyright 2026 Spicule Ltd
 *   Apache License, Version 2.0.
 */
package bi.saiku.ossie.sql.pushdown;

import bi.saiku.ossie.sql.filters.LiveDatabase;

class MariaDbVarcharTrailingSpaceTest extends VarcharTrailingSpaceContract {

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
    protected boolean testsCollation() {
        return true;
    }

    @Override
    protected boolean padsSpaces() {
        return true;
    }
}
