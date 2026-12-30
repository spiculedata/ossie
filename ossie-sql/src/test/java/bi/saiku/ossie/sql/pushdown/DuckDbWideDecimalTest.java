/*
 *   Copyright 2026 Spicule Ltd
 *   Apache License, Version 2.0.
 */
package bi.saiku.ossie.sql.pushdown;

import java.nio.file.Path;
import org.junit.jupiter.api.io.TempDir;

/** {@link WideDecimalContract} on DuckDB. */
class DuckDbWideDecimalTest extends WideDecimalContract {

    @TempDir
    static Path dir;

    @Override
    protected String jdbcUrl() {
        return "jdbc:duckdb:" + dir.resolve("wide.duckdb").toAbsolutePath();
    }

    /** DuckDB divides DECIMALs in DOUBLE; the exact quotient comes with the DECIMAL division fix. */
    @Override
    protected boolean dividesDecimalsExactly() {
        return false;
    }
}
