/*
 *   Copyright 2026 Spicule Ltd
 *   Apache License, Version 2.0.
 */
package bi.saiku.ossie.sql.sources;

import bi.saiku.ossie.sql.filters.LiveDatabase;
import java.sql.SQLException;
import java.sql.Statement;

/** MySQL schemas are databases; the test does not create one, so it qualifies with its own. */
class MySqlSourceSchemaTest extends SourceSchemaContract {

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
    protected String otherSchema() {
        String path = db.url().substring(db.url().lastIndexOf('/') + 1);
        int query = path.indexOf('?');
        return query < 0 ? path : path.substring(0, query);
    }

    @Override
    protected int otherTotal() {
        return 100;
    }

    @Override
    protected void createOtherSchema(Statement st) throws SQLException {}

    /** Schema names here cannot differ only in case. */
    @Override
    protected boolean createCaseTwinSchemas(Statement st) {
        return false;
    }
}
