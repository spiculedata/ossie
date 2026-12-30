/*
 *   Copyright 2026 Spicule Ltd
 *   Apache License, Version 2.0.
 */
package bi.saiku.ossie.sql.internal;

import java.math.BigDecimal;
import org.apache.calcite.rex.RexCall;
import org.apache.calcite.rex.RexLiteral;
import org.apache.calcite.rex.RexNode;
import org.apache.calcite.rex.RexOver;
import org.apache.calcite.sql.SqlKind;
import org.apache.calcite.sql.fun.SqlStdOperatorTable;
import org.apache.calcite.sql.type.SqlTypeName;
import org.apache.calcite.sql.type.SqlTypeUtil;

/**
 * The cast Calcite writes around {@code STDDEV_POP} and {@code STDDEV_SAMP}: {@code CAST(POWER((SUM(x
 * * x) - SUM(x) * SUM(x) / COUNT(x)) / n, 0.5) AS DECIMAL(p, s))}. It gives an aggregate its declared
 * type, so its value is rounded at the last place, as an {@code AVG} is, where a cast written in the
 * query truncates ({@link NumericTruncation}).
 */
final class StandardDeviation {

    private static final BigDecimal HALF = new BigDecimal("0.5");

    private StandardDeviation() {}

    /** Whether {@code rex} is the cast of a standard deviation to its declared DECIMAL type. */
    static boolean isDeclaredCast(RexNode rex) {
        if (!(rex instanceof RexCall cast)
                || cast.getKind() != SqlKind.CAST
                || cast.getType().getSqlTypeName() != SqlTypeName.DECIMAL
                || !SqlTypeUtil.isApproximateNumeric(cast.getOperands().get(0).getType())) {
            return false;
        }
        return withoutCasts(cast.getOperands().get(0)) instanceof RexCall root
                && root.getOperator() == SqlStdOperatorTable.POWER
                && withoutCasts(root.getOperands().get(1)) instanceof RexLiteral exponent
                && exponent.getValue() instanceof BigDecimal value
                && value.compareTo(HALF) == 0
                && withoutCasts(root.getOperands().get(0)) instanceof RexCall variance
                && variance.getKind() == SqlKind.DIVIDE
                && subtractsSquare(variance.getOperands().get(0));
    }

    /**
     * Whether {@code node} is a difference that takes the square of a sum away, or the {@code CASE}
     * Calcite writes around it to turn a negative difference into 0.
     */
    private static boolean subtractsSquare(RexNode node) {
        if (!(withoutCasts(node) instanceof RexCall call)) return false;
        if (call.getKind() == SqlKind.CASE && call.getOperands().size() == 3) {
            return subtractsSquare(call.getOperands().get(2));
        }
        return call.getKind() == SqlKind.MINUS && holdsSquare(call.getOperands().get(1));
    }

    private static boolean holdsSquare(RexNode node) {
        if (!(withoutCasts(node) instanceof RexCall call) || call instanceof RexOver) return false;
        if (call.getKind() == SqlKind.TIMES) {
            return withoutCasts(call.getOperands().get(0))
                    .equals(withoutCasts(call.getOperands().get(1)));
        }
        return call.getKind() == SqlKind.DIVIDE
                && holdsSquare(call.getOperands().get(0));
    }

    private static RexNode withoutCasts(RexNode node) {
        RexNode core = node;
        while (core instanceof RexCall call
                && call.getKind() == SqlKind.CAST
                && call.getOperands().size() == 1) {
            core = call.getOperands().get(0);
        }
        return core;
    }
}
