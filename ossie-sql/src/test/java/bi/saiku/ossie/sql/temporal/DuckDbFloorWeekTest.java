/*
 *   Copyright 2026 Spicule Ltd
 *   Apache License, Version 2.0.
 */
package bi.saiku.ossie.sql.temporal;

import java.nio.file.Path;
import org.junit.jupiter.api.io.TempDir;

/** {@link FloorWeekContract} on an embedded DuckDB database. */
class DuckDbFloorWeekTest extends FloorWeekContract {

    @TempDir
    static Path dir;

    @Override
    protected String jdbcUrl() {
        return "jdbc:duckdb:" + dir.resolve("weeks.duckdb").toAbsolutePath();
    }
}
