/*
 *   Copyright 2026 Spicule Ltd
 *   Apache License, Version 2.0.
 */
package bi.saiku.ossie.sql.temporal;

import java.nio.file.Path;
import java.util.List;
import org.junit.jupiter.api.io.TempDir;

/** {@link TimestampPrecisionContract} on an embedded DuckDB database. */
class DuckDbTimestampPrecisionTest extends TimestampPrecisionContract {

    @TempDir
    static Path dir;

    @Override
    protected String jdbcUrl() {
        return "jdbc:duckdb:" + dir.resolve("tsmicros.duckdb").toAbsolutePath();
    }

    /** DuckDB's TIMESTAMP holds microseconds. */
    @Override
    protected String timestampType() {
        return "TIMESTAMP";
    }

    @Override
    protected String timeType() {
        return "TIME";
    }

    @Override
    protected List<String> otherTimestampTypes() {
        return List.of("TIMESTAMP_NS", "TIMESTAMPTZ");
    }

    @Override
    protected boolean textCastsHonourPrecision() {
        return false;
    }
}
