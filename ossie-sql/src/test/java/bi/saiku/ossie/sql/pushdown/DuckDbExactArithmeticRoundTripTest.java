/*
 *   Copyright 2026 Spicule Ltd
 *   Apache License, Version 2.0.
 */
package bi.saiku.ossie.sql.pushdown;

import java.nio.file.Path;
import org.junit.jupiter.api.io.TempDir;

/**
 * {@link ExactArithmeticRoundTripContract} on an embedded DuckDB database. It fails until #43
 * (NumericUnparse) makes DuckDB's DECIMAL quotients and narrowing casts exact.
 */
class DuckDbExactArithmeticRoundTripTest extends ExactArithmeticRoundTripContract {

    @TempDir
    static Path dir;

    @Override
    protected String jdbcUrl() {
        return "jdbc:duckdb:" + dir.resolve("exact.duckdb").toAbsolutePath();
    }
}
