/*
 *   Copyright 2026 Spicule Ltd
 *   Apache License, Version 2.0.
 */
package bi.saiku.ossie.sql.pushdown;

import java.nio.file.Path;
import java.util.Map;
import org.junit.jupiter.api.io.TempDir;

/** {@link ExactDecimalComparisonContract} on DuckDB. */
class DuckDbExactDecimalComparisonTest extends ExactDecimalComparisonContract {

    @TempDir
    static Path dir;

    @Override
    protected String jdbcUrl() {
        return "jdbc:duckdb:" + dir.resolve("xc.duckdb").toAbsolutePath();
    }

    /**
     * DuckDB compares a {@code DECIMAL(38, 0)} with the column of an {@code IN}, {@code SOME} or
     * {@code ALL} subquery of more places in {@code DECIMAL(38, 0)}, rounding the column: there it
     * answers as Calcite did. These are the exact answers.
     */
    @Override
    protected Map<String, String> exactAnswers() {
        String ids = "SELECT id FROM xc WHERE ";
        return Map.of(
                ids + "k IN (SELECT s FROM xc) ORDER BY id", "[1, 3, 5]",
                ids + "k NOT IN (SELECT s FROM xc WHERE s IS NOT NULL) ORDER BY id", "[2, 4, 6]",
                ids + "s IN (SELECT k FROM xc) ORDER BY id", "[1, 3, 5]",
                ids + "k IN (SELECT 1.5 FROM xc) ORDER BY id", "[]",
                ids + "k IN (SELECT CAST(-1.5 AS DECIMAL(2,1)) FROM xc) ORDER BY id", "[]",
                ids + "k >= ALL (SELECT s FROM xc WHERE id = 2) ORDER BY id", "[3, 4, 5, 6]",
                ids + "k < SOME (SELECT s FROM xc WHERE id IN (2, 4)) ORDER BY id", "[1, 2, 3, 4]",
                ids + "k IN (SELECT w FROM xc) ORDER BY id", "[1, 3, 4, 6]");
    }
}
