/*
 *   Copyright 2026 Spicule Ltd
 *   Apache License, Version 2.0.
 */
package bi.saiku.ossie.sql.props;

import java.nio.file.Path;
import java.util.Properties;
import org.junit.jupiter.api.io.TempDir;

class H2JdbcPropertiesTest extends JdbcPropertiesContract {

    @TempDir
    static Path dir;

    @Override
    protected String jdbcUrl() {
        return "jdbc:h2:" + dir.resolve("xp").toAbsolutePath();
    }

    @Override
    protected Properties otherSchemaProperties() {
        return of("SCHEMA", "XP_OTHER");
    }

    @Override
    protected Properties rejectedProperties() {
        return of("MODE", "NotAMode");
    }
}
