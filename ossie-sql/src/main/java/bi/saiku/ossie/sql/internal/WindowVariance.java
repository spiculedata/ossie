/*
 *   Copyright 2026 Spicule Ltd
 *   Apache License, Version 2.0.
 */
package bi.saiku.ossie.sql.internal;

import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import org.apache.calcite.rel.type.RelDataType;
import org.apache.calcite.rex.RexCall;
import org.apache.calcite.rex.RexNode;
import org.apache.calcite.rex.RexOver;
import org.apache.calcite.sql.SqlKind;
import org.apache.calcite.sql.fun.SqlStdOperatorTable;
import org.apache.calcite.sql.type.SqlTypeName;

/**
 * A windowed variance whose parts keep their places. Calcite writes {@code VAR_POP(x) OVER w} as
 * {@code (SUM(x * x) OVER w - SUM(x) OVER w * SUM(x) OVER w / COUNT(x) OVER w) / COUNT(x) OVER w}
 * and casts each product and quotient inside it to the variance's type. Under 0.2 that type has
 * four places, so {@code STDDEV_POP(d) OVER (PARTITION BY g)} of 0.02 and 0.03 squared a variance
 * of 0.000025 cut to 0.0000 and gave 0.00, where the grouped {@code STDDEV_POP(d)}, which Calcite
 * writes without those casts, gave 0.01. Inside such a variance, and around it where {@code SQRT}
 * reads it, a cast that drops places is left out, so the warehouse computes the parts as the
 * grouped form does and the result is rounded once, by the cast to the declared type around it.
 */
final class WindowVariance {

    /** The calls a variance is built from, whose casts are looked at. */
    private static final Set<SqlKind> PARTS =
            Set.of(SqlKind.CAST, SqlKind.MINUS, SqlKind.PLUS, SqlKind.TIMES, SqlKind.DIVIDE);

    private WindowVariance() {}

    /** {@code rex} with the narrowing casts inside each windowed variance left out. */
    static RexNode unnarrowed(RexNode rex) {
        return visit(rex, false);
    }

    private static RexNode visit(RexNode node, boolean inVariance) {
        if (!(node instanceof RexCall call) || node instanceof RexOver) {
            return node;
        }
        SqlKind kind = call.getKind();
        // a CASE gives a windowed sum over no rows as NULL
        if (inVariance && !PARTS.contains(kind) && kind != SqlKind.CASE) {
            return node;
        }
        boolean inside = inVariance || isVariance(call);
        boolean isPower = call.getOperator() == SqlStdOperatorTable.POWER;
        List<RexNode> operands = new ArrayList<>();
        boolean changed = false;
        for (int k = 0; k < call.getOperands().size(); k++) {
            RexNode operand = call.getOperands().get(k);
            RexNode visited = isPower && k == 0 ? underRoot(operand) : visit(operand, inside);
            changed |= visited != operand;
            operands.add(visited);
        }
        if (inVariance
                && kind == SqlKind.CAST
                && (isNarrowing(call.getOperands().get(0).getType(), call.getType())
                        || isNarrowing(operands.get(0).getType(), call.getType()))) {
            return operands.get(0);
        }
        if (!changed) {
            return call;
        }
        if (kind == SqlKind.CAST) {
            return DuckDbWorkingScale.REX.makeCast(call.getType(), operands.get(0));
        }
        return inside
                ? DuckDbWorkingScale.REX.makeCall(call.getOperator(), operands)
                : call.clone(call.getType(), operands);
    }

    /** The operand of {@code POWER}: casts around a variance, then the variance, without narrowing. */
    private static RexNode underRoot(RexNode operand) {
        RexNode core = operand;
        while (core instanceof RexCall c && c.getKind() == SqlKind.CAST) {
            core = c.getOperands().get(0);
        }
        if (!(core instanceof RexCall variance) || !isVariance(variance)) {
            return visit(operand, false);
        }
        return visit(core, true);
    }

    /** A quotient by a windowed count whose dividend holds a difference: a variance's last step. */
    private static boolean isVariance(RexCall call) {
        return call.getKind() == SqlKind.DIVIDE
                && WindowVarianceCasts.isCountOrOneLess(call.getOperands().get(1))
                && holds(call.getOperands().get(0), SqlKind.MINUS);
    }

    private static boolean holds(RexNode node, SqlKind kind) {
        if (!(node instanceof RexCall call) || node instanceof RexOver) {
            return false;
        }
        if (call.getKind() == kind) {
            return true;
        }
        if (!PARTS.contains(call.getKind())) {
            return false;
        }
        for (RexNode operand : call.getOperands()) {
            if (holds(operand, kind)) {
                return true;
            }
        }
        return false;
    }

    /**
     * Whether a cast adds no places. One that keeps them is left out too: it changes no value, and on
     * MySQL each cast is checked for range ({@link DecimalCastGuard}), which writes its operand more
     * than once, so the nested casts of a variance grew the SQL past MySQL's limit of 127 windows.
     */
    private static boolean isNarrowing(RelDataType from, RelDataType to) {
        return from.getSqlTypeName() == SqlTypeName.DECIMAL
                && to.getSqlTypeName() == SqlTypeName.DECIMAL
                && to.getScale() <= from.getScale();
    }
}
