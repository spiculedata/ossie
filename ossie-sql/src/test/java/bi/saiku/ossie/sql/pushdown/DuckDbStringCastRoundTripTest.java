/*
 *   Copyright 2026 Spicule Ltd
 *   Apache License, Version 2.0.
 */
package bi.saiku.ossie.sql.pushdown;

import java.nio.file.Path;
import java.util.List;
import org.junit.jupiter.api.io.TempDir;

class DuckDbStringCastRoundTripTest extends StringCastRoundTripContract {

    @TempDir
    static Path dir;

    @Override
    protected String jdbcUrl() {
        return "jdbc:duckdb:" + dir.resolve("casts.duckdb").toAbsolutePath();
    }

    @Override
    protected List<Case> cases() {
        return withCases(List.of(
                new Case("CASE WHEN CAST(infinity AS DOUBLE) > 1e308 THEN 'inf' END", "inf"),
                new Case("CASE WHEN CAST(nan AS DOUBLE) <> 0 THEN 'nan' END", "nan")));
    }

    @Override
    protected boolean castsExponentToDecimal() {
        return false;
    }
}
