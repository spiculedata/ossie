/*
 *   Copyright 2026 Spicule Ltd
 *   Apache License, Version 2.0.
 */
package bi.saiku.ossie.sql.subqueries;

import java.nio.file.Path;
import org.junit.jupiter.api.io.TempDir;

class DuckDbMultiColumnInTest extends MultiColumnInContract {

    @TempDir
    static Path dir;

    @Override
    protected String jdbcUrl() {
        return "jdbc:duckdb:" + dir.resolve("mc.duckdb").toAbsolutePath();
    }
}
