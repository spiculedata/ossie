/*
 *   Copyright 2026 Spicule Ltd
 *   Apache License, Version 2.0.
 */
package bi.saiku.ossie.sql.unsigned;

import java.nio.file.Path;
import org.junit.jupiter.api.io.TempDir;

/**
 * {@link UnsignedReadContract} on an embedded DuckDB database. Its JDBC driver reports unsigned and
 * 128-bit columns untyped (ANY), so Calcite passes their values through as the driver returns them
 * or rejects the operation; no type that could wrap them is involved.
 */
class DuckDbUnsignedReadTest extends UnsignedReadContract {

    @TempDir
    static Path dir;

    @Override
    protected String jdbcUrl() {
        return "jdbc:duckdb:" + dir.resolve("unsigned.duckdb").toAbsolutePath();
    }

    @Override
    protected String[] unsignedTypes() {
        return new String[] {"UBIGINT", "UINTEGER"};
    }

    @Override
    protected String hugeintType() {
        return "HUGEINT";
    }

    @Override
    protected boolean guardsLegacyUnsignedBigint() {
        return false;
    }

    @Override
    protected boolean currentDocumentIsExact() {
        return false;
    }

    /**
     * Also Calcite refusing an operation on an untyped column (AVG of a UBIGINT fails to prepare,
     * as on main): a failed query, not a value.
     */
    @Override
    protected boolean namesTheProblem(Exception e) {
        return super.namesTheProblem(e) || messages(e).contains("Unable to implement");
    }
}
