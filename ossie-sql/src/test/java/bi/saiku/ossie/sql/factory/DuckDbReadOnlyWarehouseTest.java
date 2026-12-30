/*
 *   Copyright 2026 Spicule Ltd
 *   Apache License, Version 2.0.
 */
package bi.saiku.ossie.sql.factory;

import java.nio.file.Path;
import org.junit.jupiter.api.io.TempDir;

/** {@link ReadOnlyWarehouseContract} on an embedded DuckDB database. */
class DuckDbReadOnlyWarehouseTest extends ReadOnlyWarehouseContract {

    @TempDir
    static Path dir;

    @Override
    protected String jdbcUrl() {
        return "jdbc:duckdb:" + dir.resolve("readonly.duckdb").toAbsolutePath();
    }
}
