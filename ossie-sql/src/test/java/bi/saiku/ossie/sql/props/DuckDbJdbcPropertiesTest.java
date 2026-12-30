/*
 *   Copyright 2026 Spicule Ltd
 *   Apache License, Version 2.0.
 */
package bi.saiku.ossie.sql.props;

import java.nio.file.Path;
import java.util.Properties;
import org.junit.jupiter.api.io.TempDir;

class DuckDbJdbcPropertiesTest extends JdbcPropertiesContract {

    @TempDir
    static Path dir;

    @Override
    protected String jdbcUrl() {
        return "jdbc:duckdb:" + dir.resolve("xp.duckdb").toAbsolutePath();
    }

    /** DuckDB sets {@code search_path} only per session, not as a connection option. */
    @Override
    protected Properties otherSchemaProperties() {
        return null;
    }

    @Override
    protected Properties rejectedProperties() {
        return of("not_a_setting", "1");
    }
}
