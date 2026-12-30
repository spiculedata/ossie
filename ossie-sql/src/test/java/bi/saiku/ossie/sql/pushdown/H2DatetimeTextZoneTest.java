/*
 *   Copyright 2026 Spicule Ltd
 *   Apache License, Version 2.0.
 */
package bi.saiku.ossie.sql.pushdown;

import java.nio.file.Path;
import org.junit.jupiter.api.io.TempDir;

/** {@link DatetimeTextZoneContract} on H2, whose session zone is the JVM zone. */
class H2DatetimeTextZoneTest extends DatetimeTextZoneContract {

    @TempDir
    static Path dir;

    @Override
    protected String jdbcUrl() {
        return "jdbc:h2:" + dir.resolve("zones").toAbsolutePath();
    }
}
