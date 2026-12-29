/*
 *   Copyright 2026 Spicule Ltd
 *   Apache License, Version 2.0.
 */
package bi.saiku.ossie.sql.filters;

import java.nio.file.Path;
import org.junit.jupiter.api.io.TempDir;

/** {@link FilterRoundTripContract} on an embedded DuckDB database. */
class DuckDbFilterRoundTripTest extends FilterRoundTripContract {

    @TempDir
    static Path dir;

    @Override
    protected String jdbcUrl() {
        return "jdbc:duckdb:" + dir.resolve("filters.duckdb").toAbsolutePath();
    }

    @Override
    protected boolean parsesNulInStringLiterals() {
        return false;
    }
}
