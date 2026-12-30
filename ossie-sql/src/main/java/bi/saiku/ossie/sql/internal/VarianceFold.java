/*
 *   Copyright 2026 Spicule Ltd
 *   Apache License, Version 2.0.
 */
package bi.saiku.ossie.sql.internal;

import java.util.List;
import org.apache.calcite.rex.RexBuilder;
import org.apache.calcite.rex.RexCall;
import org.apache.calcite.rex.RexLiteral;
import org.apache.calcite.rex.RexNode;
import org.apache.calcite.sql.SqlKind;
import org.apache.calcite.sql.fun.SqlStdOperatorTable;

/**
 * Calcite's variance as one DECIMAL division: {@code (A - B / C) / D} is {@code (A * C - B) / (D
 * * C)} for any non-zero {@code C} (a zero {@code C} fails the division either way), and {@code
 * CASE WHEN A - B / C < 0 THEN 0 ELSE A - B / C END} has the sign of {@code (A * C - B) *
 * SIGN(C)}. Calcite writes {@code VAR_POP}, {@code VAR_SAMP} and the variance in {@code STDDEV_*}
 * in this shape, with {@code A = SUM(x * x)}, {@code B = SUM(x) * SUM(x)} and {@code C = COUNT(x)}.
 */
final class VarianceFold {

    private VarianceFold() {}

    /** {@code quotient} with one division, or null when it is not of that shape. */
    static RexCall fold(RexCall quotient) {
        RexNode dividend = quotient.getOperands().get(0);
        RexNode divisor = quotient.getOperands().get(1);
        RexBuilder rex = DuckDbWorkingScale.REX;
        RexCall difference = difference(dividend);
        if (difference != null) {
            RexCall inner = (RexCall) difference.getOperands().get(1);
            RexNode c = inner.getOperands().get(1);
            RexNode folded = folded(rex, difference, inner);
            return (RexCall) quotient.clone(quotient.getType(), List.of(folded, times(rex, divisor, c)));
        }
        if (!(dividend instanceof RexCall kase)
                || kase.getKind() != SqlKind.CASE
                || kase.getOperands().size() != 3) {
            return null;
        }
        RexNode when = kase.getOperands().get(0);
        RexNode then = kase.getOperands().get(1);
        RexNode otherwise = kase.getOperands().get(2);
        RexCall elseDifference = difference(otherwise);
        if (elseDifference == null
                || !(when instanceof RexCall test)
                || test.getKind() != SqlKind.LESS_THAN
                || !test.getOperands().get(0).equals(otherwise)
                || !isZero(test.getOperands().get(1))
                || !isZero(then)) {
            return null;
        }
        RexCall inner = (RexCall) elseDifference.getOperands().get(1);
        RexNode c = inner.getOperands().get(1);
        RexNode folded = folded(rex, elseDifference, inner);
        RexNode signed = times(rex, folded, rex.makeCall(SqlStdOperatorTable.SIGN, c));
        RexNode zero = rex.makeZeroLiteral(folded.getType());
        RexNode kept = rex.makeCall(
                folded.getType(),
                SqlStdOperatorTable.CASE,
                List.of(rex.makeCall(SqlStdOperatorTable.LESS_THAN, signed, zero), zero, folded));
        return (RexCall) quotient.clone(quotient.getType(), List.of(kept, times(rex, divisor, c)));
    }

    /** {@code A - B / C} with {@code B / C} an exact DECIMAL quotient, or null. */
    private static RexCall difference(RexNode node) {
        if (!(node instanceof RexCall minus)
                || minus.getKind() != SqlKind.MINUS
                || minus.getOperands().size() != 2) {
            return null;
        }
        if (!(minus.getOperands().get(1) instanceof RexCall inner) || !NumericUnparse.isDecimalQuotient(inner)) {
            return null;
        }
        return minus;
    }

    /** {@code A * C - B}. */
    private static RexNode folded(RexBuilder rex, RexCall difference, RexCall inner) {
        RexNode a = difference.getOperands().get(0);
        RexNode b = inner.getOperands().get(0);
        RexNode c = inner.getOperands().get(1);
        return rex.makeCall(SqlStdOperatorTable.MINUS, times(rex, a, c), b);
    }

    private static RexNode times(RexBuilder rex, RexNode left, RexNode right) {
        return rex.makeCall(SqlStdOperatorTable.MULTIPLY, left, right);
    }

    private static boolean isZero(RexNode node) {
        RexNode literal = node;
        while (literal instanceof RexCall cast && cast.getKind() == SqlKind.CAST)
            literal = cast.getOperands().get(0);
        return literal instanceof RexLiteral value
                && value.getValueAs(java.math.BigDecimal.class) != null
                && value.getValueAs(java.math.BigDecimal.class).signum() == 0;
    }
}
