/*
 *   Copyright 2026 Spicule Ltd
 *   Apache License, Version 2.0.
 */
package bi.saiku.ossie.sql.pushdown;

import java.nio.file.Path;
import org.junit.jupiter.api.io.TempDir;

class DuckDbSubstringRoundTripTest extends SubstringRoundTripContract {

    @TempDir
    static Path dir;

    @Override
    protected String jdbcUrl() {
        return "jdbc:duckdb:" + dir.resolve("substr.duckdb").toAbsolutePath();
    }
}
