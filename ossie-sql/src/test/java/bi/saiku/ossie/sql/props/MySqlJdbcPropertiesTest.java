/*
 *   Copyright 2026 Spicule Ltd
 *   Apache License, Version 2.0.
 */
package bi.saiku.ossie.sql.props;

import bi.saiku.ossie.sql.filters.LiveDatabase;
import java.util.Properties;

/** MySQL schemas are databases; the test does not create one, so it checks only a rejected value. */
class MySqlJdbcPropertiesTest extends JdbcPropertiesContract {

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
    protected Properties otherSchemaProperties() {
        return null;
    }

    @Override
    protected Properties rejectedProperties() {
        return of("sslMode", "NOT_A_MODE");
    }
}
