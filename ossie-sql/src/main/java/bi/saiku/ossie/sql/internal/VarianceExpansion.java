/*
 *   Copyright 2026 Spicule Ltd
 *   Apache License, Version 2.0.
 */
package bi.saiku.ossie.sql.internal;

import java.util.Collections;
import java.util.IdentityHashMap;
import java.util.Set;
import org.apache.calcite.rel.type.RelDataType;
import org.apache.calcite.rex.RexCall;
import org.apache.calcite.rex.RexNode;
import org.apache.calcite.rex.RexOver;
import org.apache.calcite.sql.SqlKind;

/**
 * The casts Calcite's expansion of a windowed {@code STDDEV} or {@code VAR} writes. Calcite writes
 * {@code VAR_POP(x) OVER w} as {@code CAST((CAST(SUM(x * x) OVER w AS T) - CAST(SUM(x) OVER w *
 * SUM(x) OVER w / COUNT(x) OVER w AS T)) / COUNT(x) OVER w AS T)}, with {@code T} the variance's
 * type, and {@code STDDEV} as the square root of that. Each quotient is rounded once at {@code T}'s
 * scale, as any quotient is, so these casts drop nothing a common type would.
 *
 * <p>Only casts of that expansion are returned: those inside the last quotient (a difference
 * divided by a windowed {@code COUNT}), outside the window aggregates' own operands, and the chain
 * of casts to {@code T} directly around it. A quotient elsewhere, a windowed {@code AVG} included,
 * cast to the fewer places of a {@code CASE}, {@code COALESCE} or set operation's common type is not
 * returned, so it still fails.
 */
final class VarianceExpansion {

    private VarianceExpansion() {}

    /** The casts of every windowed variance's expansion in {@code expression}, by identity. */
    static Set<RexNode> casts(RexNode expression) {
        Set<RexNode> casts = Collections.newSetFromMap(new IdentityHashMap<>());
        collect(expression, casts);
        return casts;
    }

    private static void collect(RexNode node, Set<RexNode> casts) {
        if (!(node instanceof RexCall call) || node instanceof RexOver) return;
        RexCall variance = wrapped(call);
        if (variance != null) {
            RelDataType type = expansionType(variance);
            if (type != null) {
                markChain(call, variance, type, casts);
                markInside(variance, casts);
                return;
            }
        }
        call.getOperands().forEach(operand -> collect(operand, casts));
    }

    /** The variance {@code call} is, or that a chain of casts {@code call} heads wraps, or null. */
    private static RexCall wrapped(RexCall call) {
        RexNode core = call;
        while (core instanceof RexCall c && c.getKind() == SqlKind.CAST)
            core = c.getOperands().get(0);
        return core instanceof RexCall quotient && isVariance(quotient) ? quotient : null;
    }

    private static void markChain(RexCall head, RexCall variance, RelDataType type, Set<RexNode> casts) {
        // From the variance outwards: only the casts next to it that cast to T are its own.
        java.util.List<RexCall> chain = new java.util.ArrayList<>();
        RexNode node = head;
        while (node != variance && node instanceof RexCall c) {
            chain.add(c);
            node = c.getOperands().get(0);
        }
        for (int k = chain.size() - 1; k >= 0 && chain.get(k).getType().equals(type); k--) {
            casts.add(chain.get(k));
        }
        // Casts outside the run of T casts are someone else's: check what they wrap normally.
    }

    private static void markInside(RexNode node, Set<RexNode> casts) {
        if (!(node instanceof RexCall call) || node instanceof RexOver) return;
        if (call.getKind() == SqlKind.CAST) casts.add(call);
        call.getOperands().forEach(operand -> markInside(operand, casts));
    }

    /**
     * A difference divided by a windowed {@code COUNT} (under casts only): the last step of a
     * variance.
     */
    private static boolean isVariance(RexCall call) {
        return call.getKind() == SqlKind.DIVIDE
                && isWindowCount(call.getOperands().get(1))
                && difference(call.getOperands().get(0)) != null;
    }

    /**
     * The expansion's type {@code T}: the type the sum of squares, the difference's first operand,
     * is cast to; null when it is not cast, so the quotient is not Calcite's expansion.
     */
    private static RelDataType expansionType(RexCall variance) {
        RexCall difference = difference(variance.getOperands().get(0));
        RexNode squares = difference.getOperands().get(0);
        if (!(squares instanceof RexCall cast) || cast.getKind() != SqlKind.CAST) return null;
        RexNode quotient = difference.getOperands().get(1);
        while (quotient instanceof RexCall c && c.getKind() == SqlKind.CAST)
            quotient = c.getOperands().get(0);
        boolean meanOfSquares = quotient instanceof RexCall q
                && q.getKind() == SqlKind.DIVIDE
                && isWindowCount(q.getOperands().get(1));
        return meanOfSquares ? cast.getType() : null;
    }

    /** The difference {@code node} is, under casts and products by a constant, or null. */
    private static RexCall difference(RexNode node) {
        while (node instanceof RexCall c) {
            if (c.getKind() == SqlKind.MINUS) return c;
            if (c.getKind() == SqlKind.CAST) node = c.getOperands().get(0);
            else if (c.getKind() == SqlKind.TIMES && c.getOperands().get(1).isA(SqlKind.LITERAL))
                node = c.getOperands().get(0);
            else return null;
        }
        return null;
    }

    private static boolean isWindowCount(RexNode node) {
        while (node instanceof RexCall c && !(node instanceof RexOver) && c.getKind() == SqlKind.CAST) {
            node = c.getOperands().get(0);
        }
        return node instanceof RexOver over && over.getAggOperator().getKind() == SqlKind.COUNT;
    }
}
