/*
 *   Copyright 2026 Spicule Ltd
 *   Apache License, Version 2.0.
 */
package bi.saiku.ossie.sql.pushdown;

import java.nio.file.Path;
import org.junit.jupiter.api.io.TempDir;

/** {@link ArithmeticRoundTripContract} on an embedded DuckDB database. */
class DuckDbArithmeticRoundTripTest extends ArithmeticRoundTripContract {

    @TempDir
    static Path dir;

    @Override
    protected String jdbcUrl() {
        return "jdbc:duckdb:" + dir.resolve("arith.duckdb").toAbsolutePath();
    }

    @Override
    protected String[] unsignedTypes() {
        return new String[] {"UBIGINT", "UINTEGER"};
    }

    @Override
    protected boolean skipsDivisionInOr() {
        return true;
    }

    @Override
    protected boolean typesUnsignedColumns() {
        return false;
    }
}
