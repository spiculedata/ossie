/*
 *   Copyright 2026 Spicule Ltd
 *   Apache License, Version 2.0.
 */
package bi.saiku.ossie.sql.internal;

import bi.saiku.ossie.sql.OssieSql2026Rewriter.TargetEngine;
import org.apache.calcite.rex.RexCall;
import org.apache.calcite.rex.RexNode;
import org.apache.calcite.sql.SqlCall;
import org.apache.calcite.sql.SqlWriter;

/**
 * String operations written so that each warehouse returns Calcite's (standard SQL) value, or fails,
 * where its native function would return a different value without an error. Used by the pushdown
 * dialects of H2, DuckDB, MySQL and Postgres for documents of every version.
 *
 * <ul>
 *   <li>{@code SUBSTRING} with a start of zero or less, or a negative length, on H2, DuckDB and
 *       MySQL ({@link SubstringUnparse}); Postgres follows the standard.
 *   <li>The trailing pad of CHAR(n) values inside expressions, on every warehouse, and DuckDB's
 *       {@code CAST(x AS CHAR(n))} ({@link CharPadding}).
 *   <li>Casts that drop decimal places, which H2, Postgres, MySQL and DuckDB round where Calcite
 *       truncates ({@link NumericTruncation}).
 *   <li>Trailing spaces in comparisons of strings on MySQL and MariaDB, whose PAD SPACE collations
 *       ignore them ({@link PadSpaceComparison}).
 *   <li>A cast of a character string that is not a valid number, date, time or timestamp in Calcite,
 *       which each warehouse can answer with a value ({@link StringCastGuard}).
 *   <li>{@code SUBSTRING} whose start + length is beyond the INTEGER range on H2 ({@link
 *       SubstringUnparse}).
 *   <li>A {@code TIME} or {@code TIMESTAMP} cast to text, which the warehouses print with its
 *       fraction of a second where Calcite drops it ({@link DatetimeText}).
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
            case MYSQL, H2 -> SubstringUnparse.write(writer, call, leftPrec, rightPrec, engine);
            case DUCKDB ->
                SubstringUnparse.write(writer, call, leftPrec, rightPrec, engine)
                        || CharPadding.writeDuckDbCast(writer, call, leftPrec, rightPrec);
            default -> false;
        };
    }

    /** The dialect's {@code prepareUnparse} step for {@code engine}: {@code rex} as it is to be written. */
    static RexNode prepare(RexNode rex, TargetEngine engine) {
        if (engine == TargetEngine.OTHER) return rex;
        RexNode shortened = VarcharLength.prepare(rex, engine);
        RexNode guarded = StringCastGuard.prepare(CharPadding.prepare(CharComparison.prepare(shortened)), engine);
        RexNode prepared = NumericTruncation.prepare(DatetimeText.prepare(guarded, engine), engine);
        return engine == TargetEngine.MYSQL ? PadSpaceComparison.prepare(prepared) : prepared;
    }

    /**
     * The dialect's {@code supportsImplicitTypeCoercion}: whether a cast in a comparison may be
     * written as its operand alone ({@link StringCastGuard#allowsImplicitCoercion}).
     */
    static boolean allowsImplicitCoercion(RexCall cast) {
        return StringCastGuard.allowsImplicitCoercion(cast);
    }
}
