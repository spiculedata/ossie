/*
 *   Copyright 2026 Spicule Ltd
 *   Apache License, Version 2.0.
 */
package bi.saiku.ossie.sql.internal;

import bi.saiku.ossie.sql.OssieSql2026Rewriter.TargetEngine;
import java.math.BigDecimal;
import java.util.List;
import java.util.Locale;
import org.apache.calcite.jdbc.JavaTypeFactoryImpl;
import org.apache.calcite.rel.type.RelDataType;
import org.apache.calcite.rex.RexBuilder;
import org.apache.calcite.rex.RexCall;
import org.apache.calcite.rex.RexNode;
import org.apache.calcite.sql.fun.SqlCastFunction;
import org.apache.calcite.sql.fun.SqlStdOperatorTable;
import org.apache.calcite.sql.type.SqlTypeFamily;
import org.apache.calcite.sql.type.SqlTypeName;
import org.apache.calcite.sql.type.SqlTypeUtil;

/**
 * Makes a cast of a number to a DECIMAL it does not fit fail on MySQL and MariaDB, as it does in
 * Calcite and on H2, Postgres and DuckDB. MySQL clamps the value to the type's largest instead:
 * {@code CAST(12345.67 AS DECIMAL(5, 2))} is 999.99. Such a cast becomes {@code CASE WHEN v IS NULL
 * THEN NULL WHEN ABS(v) < 10^(p - s) THEN CAST(v AS DECIMAL(p, s)) ELSE <error> END}, the error a
 * {@link WarehouseError}. The bound is on the integer part, as Calcite truncates the fraction. A
 * cast whose operand always fits (an exact number with no more integer digits) is left alone. Casts
 * of strings are guarded by {@link StringCastGuard}.
 */
final class DecimalCastGuard {

    private static final RexBuilder REX = new RexBuilder(new JavaTypeFactoryImpl());

    private static final String MESSAGE = "Numeric value out of range for CAST to DECIMAL(%d, %d): ";

    /** The cast inside the guard; a distinct operator so the guard is not applied to it again. */
    private static final SqlCastFunction GUARDED_CAST = new SqlCastFunction();

    private DecimalCastGuard() {}

    /** {@code call} guarded when it is a MySQL cast of a number to a DECIMAL it may not fit. */
    static RexNode prepare(RexCall call, TargetEngine engine) {
        if (engine != TargetEngine.MYSQL) return call;
        RelDataType target = call.getType();
        if (target.getSqlTypeName() != SqlTypeName.DECIMAL) return call;
        RexNode value = call.getOperands().get(0);
        RelDataType source = value.getType();
        if (!SqlTypeFamily.NUMERIC.contains(source) || alwaysFits(source, target)) return call;
        BigDecimal limit = BigDecimal.TEN.pow(target.getPrecision() - target.getScale());
        RexNode fits = REX.makeCall(
                SqlStdOperatorTable.LESS_THAN,
                REX.makeCall(SqlStdOperatorTable.ABS, value),
                REX.makeExactLiteral(limit));
        String message = String.format(Locale.ROOT, MESSAGE, target.getPrecision(), target.getScale());
        RexNode error =
                REX.makeCall(target, WarehouseError.function(engine, target), List.of(REX.makeLiteral(message), value));
        return REX.makeCall(
                target,
                SqlStdOperatorTable.CASE,
                List.of(
                        REX.makeCall(SqlStdOperatorTable.IS_NULL, value),
                        REX.makeNullLiteral(target),
                        fits,
                        REX.makeCall(target, GUARDED_CAST, List.of(value)),
                        error));
    }

    /** Whether every value of exact type {@code source} has no more integer digits than {@code target} allows. */
    private static boolean alwaysFits(RelDataType source, RelDataType target) {
        if (!SqlTypeUtil.isExactNumeric(source)) return false;
        int scale = Math.max(source.getScale(), 0);
        return source.getPrecision() - scale <= target.getPrecision() - target.getScale();
    }
}
