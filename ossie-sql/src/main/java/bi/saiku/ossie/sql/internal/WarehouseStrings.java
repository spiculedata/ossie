/*
 *   Copyright 2026 Spicule Ltd
 *   Apache License, Version 2.0.
 */
package bi.saiku.ossie.sql.internal;

import bi.saiku.ossie.sql.OssieSql2026Rewriter.TargetEngine;
import org.apache.calcite.sql.SqlCall;
import org.apache.calcite.sql.SqlWriter;

/**
 * String operations written so that each warehouse returns Calcite's (standard SQL) value, or fails,
 * where its native function would return a different value without an error. Used by the pushdown
 * dialects of H2, DuckDB and MySQL for documents of every version; Postgres already follows the
 * standard for these operations.
 *
 * <ul>
 *   <li>{@code SUBSTRING} with a start of zero or less, or a negative length ({@link
 *       SubstringUnparse}).
 * </ul>
 */
final class WarehouseStrings {

    private WarehouseStrings() {}

    /**
     * Writes {@code call} when one of the rewrites applies to it on {@code engine}.
     *
     * @return whether {@code call} was written; when false the dialect writes it as usual
     */
    static boolean unparse(SqlWriter writer, SqlCall call, int leftPrec, int rightPrec, TargetEngine engine) {
        return switch (engine) {
            case MYSQL, H2, DUCKDB -> SubstringUnparse.write(writer, call, leftPrec, rightPrec, engine);
            default -> false;
        };
    }
}
