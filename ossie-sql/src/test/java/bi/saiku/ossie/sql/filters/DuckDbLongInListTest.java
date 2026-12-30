/*
 *   Copyright 2026 Spicule Ltd
 *   Apache License, Version 2.0.
 */
package bi.saiku.ossie.sql.filters;

import java.nio.file.Path;
import org.junit.jupiter.api.io.TempDir;

/** {@link LongInListContract} on an embedded DuckDB database. */
class DuckDbLongInListTest extends LongInListContract {

    @TempDir
    static Path dir;

    @Override
    protected String jdbcUrl() {
        return "jdbc:duckdb:" + dir.resolve("longin.duckdb").toAbsolutePath();
    }
}
