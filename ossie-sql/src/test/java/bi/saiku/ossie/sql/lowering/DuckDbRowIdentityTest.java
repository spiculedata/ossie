/*
 *   Copyright 2026 Spicule Ltd
 *   Apache License, Version 2.0.
 */
package bi.saiku.ossie.sql.lowering;

import java.nio.file.Path;
import org.junit.jupiter.api.io.TempDir;

class DuckDbRowIdentityTest extends RowIdentityContract {

    @TempDir
    static Path dir;

    @Override
    protected String jdbcUrl() {
        return "jdbc:duckdb:" + dir.resolve("rid.duckdb").toAbsolutePath();
    }
}
