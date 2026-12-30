/*
 *   Copyright 2026 Spicule Ltd
 *   Apache License, Version 2.0.
 */
package bi.saiku.ossie.sql.pushdown;

import java.nio.file.Path;
import org.junit.jupiter.api.io.TempDir;

/** {@link DatetimeTextZoneContract} on H2 with the session zone set to America/New_York. */
class H2ServerZoneDatetimeTextZoneTest extends DatetimeTextZoneContract {

    @TempDir
    static Path dir;

    @Override
    protected String jdbcUrl() {
        return "jdbc:h2:" + dir.resolve("zones").toAbsolutePath() + ";TIME ZONE=America/New_York";
    }
}
