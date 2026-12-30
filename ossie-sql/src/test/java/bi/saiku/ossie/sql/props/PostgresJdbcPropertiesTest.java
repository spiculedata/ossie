/*
 *   Copyright 2026 Spicule Ltd
 *   Apache License, Version 2.0.
 */
package bi.saiku.ossie.sql.props;

import bi.saiku.ossie.sql.filters.LiveDatabase;
import java.util.Properties;

class PostgresJdbcPropertiesTest extends JdbcPropertiesContract {

    private final LiveDatabase db = LiveDatabase.require("postgres");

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
        return of("currentSchema", "xp_other");
    }

    @Override
    protected Properties rejectedProperties() {
        return of("sslmode", "not-a-mode");
    }
}
