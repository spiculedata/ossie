/*
 *   Copyright 2026 Spicule Ltd
 *   Apache License, Version 2.0.
 */
package bi.saiku.ossie.sql.internal;

import java.util.ArrayList;
import java.util.List;
import org.apache.calcite.rel.type.RelDataType;
import org.apache.calcite.rex.RexCall;
import org.apache.calcite.rex.RexLiteral;
import org.apache.calcite.rex.RexNode;
import org.apache.calcite.rex.RexOver;
import org.apache.calcite.rex.RexVisitorImpl;
import org.apache.calcite.sql.SqlKind;
import org.apache.calcite.sql.type.SqlTypeName;

/**
 * The casts Calcite writes inside a windowed variance of declared type {@code T}: {@code CAST((s2 -
 * CAST(CAST(s1 * s1 AS T) / n AS T)) / d AS T)}, where {@code s1} and {@code s2} are windowed sums,
 * {@code n} a windowed count and {@code d} that count, or one less, and {@code s2} sums {@code CAST(x
 * * x AS T)} for the {@code x} that {@code s1} sums. They drop decimal places, but
 * they are part of how the variance is computed, not a common type that a user's value was given, so
 * {@link ExactDecimalResidue} lets them pass. Every part and every type is checked: with any other
 * value in it, or a cast to another type, the expression is not Calcite's.
 */
final class WindowVarianceCasts {

    private WindowVarianceCasts() {}

    /**
     * The casts that drop places in {@code call} when it is a whole windowed variance, cast to its
     * type or not; otherwise an empty list.
     */
    static List<RexNode> of(RexCall call) {
        RexNode uncast = call.getKind() == SqlKind.CAST ? call.getOperands().get(0) : call;
        if (!(uncast instanceof RexCall variance) || !divides(variance)) return List.of();
        RelDataType type = call.getKind() == SqlKind.CAST
                ? call.getType()
                : variance.getOperands().get(0).getType();
        if (type.getSqlTypeName() != SqlTypeName.DECIMAL
                || !isCountOrOneLess(variance.getOperands().get(1))
                || !(inner(type, variance.getOperands().get(0)) instanceof RexCall difference)
                || difference.getKind() != SqlKind.MINUS
                || windowSum(difference.getOperands().get(0)) == null) {
            return List.of();
        }
        RexNode mean = difference.getOperands().get(1);
        if (!(castTo(type, mean) instanceof RexCall quotient)
                || !divides(quotient)
                || !isWindowCount(quotient.getOperands().get(1))) {
            return List.of();
        }
        RexNode square = quotient.getOperands().get(0);
        if (!(inner(type, square) instanceof RexCall product)
                || product.getKind() != SqlKind.TIMES
                || !product.getOperands().get(0).equals(product.getOperands().get(1))
                || windowSum(product.getOperands().get(0)) == null) {
            return List.of();
        }
        RexNode squared =
                windowSum(difference.getOperands().get(0)).getOperands().get(0);
        RexNode value = windowSum(product.getOperands().get(0)).getOperands().get(0);
        if (!(inner(type, squared) instanceof RexCall times)
                || times.getKind() != SqlKind.TIMES
                || !times.getOperands().equals(List.of(value, value))) {
            return List.of();
        }
        List<RexNode> casts = new ArrayList<>(List.of(call, mean, square));
        // the sum and the count that guards it each hold their own copy
        difference.getOperands().get(0).accept(new RexVisitorImpl<Void>(true) {
            @Override
            public Void visitCall(RexCall inner) {
                if (inner.equals(squared)) casts.add(inner);
                return super.visitCall(inner);
            }
        });
        return casts;
    }

    private static boolean divides(RexCall call) {
        return call.getKind() == SqlKind.DIVIDE && call.getOperands().size() == 2;
    }

    /** The operand of {@code node} when it is a cast to {@code type}'s DECIMAL; otherwise null. */
    private static RexNode castTo(RelDataType type, RexNode node) {
        if (!(node instanceof RexCall cast) || cast.getKind() != SqlKind.CAST) return null;
        RelDataType to = cast.getType();
        boolean same = to.getSqlTypeName() == SqlTypeName.DECIMAL
                && type.getSqlTypeName() == SqlTypeName.DECIMAL
                && to.getPrecision() == type.getPrecision()
                && to.getScale() == type.getScale();
        return same ? cast.getOperands().get(0) : null;
    }

    /** {@code node} without a cast to {@code type}, which Calcite leaves out where it changes nothing. */
    private static RexNode inner(RelDataType type, RexNode node) {
        RexNode operand = castTo(type, node);
        return operand == null ? node : operand;
    }

    /**
     * The sum in {@code SUM(x) OVER w}, or in {@code CASE WHEN COUNT(x) OVER w > 0 THEN SUM(x) OVER w
     * END}, cast or not; otherwise null.
     */
    private static RexOver windowSum(RexNode node) {
        RexNode core = withoutCasts(node);
        if (core instanceof RexCall kase
                && kase.getKind() == SqlKind.CASE
                && kase.getOperands().size() == 3
                && isNull(kase.getOperands().get(2))) {
            core = withoutCasts(kase.getOperands().get(1));
        }
        return isOver(core, SqlKind.SUM) || isOver(core, SqlKind.SUM0) ? (RexOver) core : null;
    }

    private static boolean isWindowCount(RexNode node) {
        return isOver(withoutCasts(node), SqlKind.COUNT);
    }

    /** {@code n}, or {@code CASE WHEN n = 1 THEN NULL ELSE n - 1 END}, for a windowed count {@code n}. */
    static boolean isCountOrOneLess(RexNode node) {
        if (isWindowCount(node)) return true;
        return withoutCasts(node) instanceof RexCall kase
                && kase.getKind() == SqlKind.CASE
                && kase.getOperands().size() == 3
                && isNull(kase.getOperands().get(1))
                && withoutCasts(kase.getOperands().get(2)) instanceof RexCall less
                && less.getKind() == SqlKind.MINUS
                && isWindowCount(less.getOperands().get(0))
                && less.getOperands().get(1) instanceof RexLiteral;
    }

    private static boolean isNull(RexNode node) {
        return withoutCasts(node) instanceof RexLiteral literal && literal.isNull();
    }

    private static boolean isOver(RexNode node, SqlKind kind) {
        return node instanceof RexOver over && over.getAggOperator().getKind() == kind;
    }

    private static RexNode withoutCasts(RexNode node) {
        RexNode core = node;
        while (core instanceof RexCall call && call.getKind() == SqlKind.CAST) {
            core = call.getOperands().get(0);
        }
        return core;
    }
}
