/*
 *   Copyright 2026 Spicule Ltd
 *   Apache License, Version 2.0.
 */
package bi.saiku.ossie.sql.internal;

import java.util.List;
import org.apache.calcite.rel.type.RelDataType;
import org.apache.calcite.rex.RexCall;
import org.apache.calcite.rex.RexLiteral;
import org.apache.calcite.rex.RexNode;
import org.apache.calcite.rex.RexOver;
import org.apache.calcite.rex.RexShuttle;
import org.apache.calcite.sql.SqlKind;
import org.apache.calcite.sql.type.SqlTypeName;

/**
 * A windowed {@code AVG} divided once. Calcite writes {@code AVG(x) OVER w} as {@code CASE WHEN
 * COUNT(x) OVER w > 0 THEN CAST(SUM(x) OVER w AS T) ELSE NULL END / COUNT(x) OVER w}, cast to the
 * mean's type {@code T}. Where {@code x} is a quotient, each warehouse computes it with more places
 * than Calcite's type of it, so the sum has more places too, and the cast of the sum to {@code T}
 * (whose scale is the sum's) rounded it before the division rounded again: {@code AVG(d / 7) OVER
 * (PARTITION BY g)} of 0.02 and 0.03 gave 0.0035714285715, not 0.0035714285714. A cast that keeps
 * the sum's scale changes no value Calcite's types allow, so the sum is divided as it is and the
 * mean is rounded once, where it is cast to {@code T}.
 */
final class WindowAverage {

    private static final RexShuttle UNROUNDED = new RexShuttle() {
        @Override
        public RexNode visitCall(RexCall call) {
            RexNode visited = super.visitCall(call);
            return visited instanceof RexCall c && c.getKind() == SqlKind.DIVIDE ? divided(c) : visited;
        }
    };

    private WindowAverage() {}

    /**
     * {@code rex} with each windowed mean's sum divided as it is, and each windowed variance's parts
     * kept at their places ({@link WindowVariance}).
     */
    static RexNode unrounded(RexNode rex) {
        return rex instanceof RexCall ? WindowVariance.unnarrowed(rex.accept(UNROUNDED)) : rex;
    }

    private static RexNode divided(RexCall quotient) {
        if (!(quotient.getOperands().get(0) instanceof RexCall kase)
                || kase.getKind() != SqlKind.CASE
                || kase.getOperands().size() != 3
                || !isOver(quotient.getOperands().get(1), SqlKind.COUNT)
                || !(kase.getOperands().get(2) instanceof RexLiteral otherwise)
                || !otherwise.isNull()
                || !(kase.getOperands().get(1) instanceof RexCall cast)
                || cast.getKind() != SqlKind.CAST) {
            return quotient;
        }
        RexNode sum = cast.getOperands().get(0);
        if (!(isOver(sum, SqlKind.SUM) || isOver(sum, SqlKind.SUM0)) || !sameScale(sum.getType(), cast.getType())) {
            return quotient;
        }
        RexNode unrounded =
                kase.clone(kase.getType(), List.of(kase.getOperands().get(0), sum, otherwise));
        return quotient.clone(
                quotient.getType(), List.of(unrounded, quotient.getOperands().get(1)));
    }

    private static boolean isOver(RexNode node, SqlKind kind) {
        return node instanceof RexOver over && over.getAggOperator().getKind() == kind;
    }

    private static boolean sameScale(RelDataType from, RelDataType to) {
        return from.getSqlTypeName() == SqlTypeName.DECIMAL
                && to.getSqlTypeName() == SqlTypeName.DECIMAL
                && from.getScale() == to.getScale();
    }
}
