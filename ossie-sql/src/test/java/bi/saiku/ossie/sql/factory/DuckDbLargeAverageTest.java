/*
 *   Copyright 2026 Spicule Ltd
 *   Apache License, Version 2.0.
 */
package bi.saiku.ossie.sql.factory;

import java.nio.file.Path;
import org.junit.jupiter.api.io.TempDir;

/** {@link LargeAverageContract} on an embedded DuckDB database. */
class DuckDbLargeAverageTest extends LargeAverageContract {

    @TempDir
    static Path dir;

    /** DuckDB divides DECIMALs in DOUBLE until #43; see {@link LargeAverageContract#dividesExactly}. */
    @Override
    protected boolean dividesExactly() {
        return false;
    }

    @Override
    protected String jdbcUrl() {
        return "jdbc:duckdb:" + dir.resolve("factory.duckdb").toAbsolutePath();
    }
}
