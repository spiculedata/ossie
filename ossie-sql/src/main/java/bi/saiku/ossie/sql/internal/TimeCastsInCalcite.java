/*
 *   Copyright 2026 Spicule Ltd
 *   Apache License, Version 2.0.
 */
package bi.saiku.ossie.sql.internal;

import java.util.Locale;
import java.util.function.Consumer;
import org.apache.calcite.adapter.jdbc.JdbcConvention;
import org.apache.calcite.rel.RelNode;
import org.apache.calcite.rel.RelRoot;
import org.apache.calcite.rel.RelVisitor;
import org.apache.calcite.rel.type.RelDataType;
import org.apache.calcite.rex.RexCall;
import org.apache.calcite.rex.RexLiteral;
import org.apache.calcite.rex.RexNode;
import org.apache.calcite.rex.RexShuttle;
import org.apache.calcite.runtime.Hook;
import org.apache.calcite.sql.SqlKind;
import org.apache.calcite.sql.type.SqlTypeFamily;
import org.apache.calcite.sql.type.SqlTypeName;

/**
 * Fails a statement whose plan leaves Calcite to cast text to a TIME(p) or TIMESTAMP(p) with p
 * below 3 itself, at run time, on a connection that holds an Ossie schema.
 *
 * <p>Ossie keeps p fractional digits of such text and drops the rest, for a column's text and a
 * bound string on the warehouse ({@link CastConversions}) and for a literal ({@link
 * LiteralTimeTruncation}). Calcite reads the text to milliseconds first, rounding at the fourth
 * digit, so where it evaluates the cast (an {@code EnumerableCalc} over a VALUES list, or any part
 * of a plan not pushed to the warehouse) {@code '... 10:00:00.9995'} as TIMESTAMP(0) would be
 * 10:00:01 where a column gives 10:00:00. Every node outside the warehouse's (JDBC) part of the
 * final plan is checked, just before Calcite implements it ({@link Hook#PLAN_BEFORE_IMPLEMENTATION}).
 * A cast of a literal already cut to p digits is allowed: nothing is left for Calcite to round.
 */
final class TimeCastsInCalcite {

    private TimeCastsInCalcite() {}

    static void install() {
        Hook.PLAN_BEFORE_IMPLEMENTATION.add((Consumer<RelRoot>) root -> {
            if (InListConversion.preparingOnOssieConnection()) check(root.rel);
        });
    }

    private static void check(RelNode rel) {
        new RelVisitor() {
            @Override
            public void visit(
                    RelNode node, int ordinal, @org.checkerframework.checker.nullness.qual.Nullable RelNode parent) {
                if (node.getConvention() instanceof JdbcConvention) return;
                node.accept(FINDER);
                super.visit(node, ordinal, parent);
            }
        }.go(rel);
    }

    private static final RexShuttle FINDER = new RexShuttle() {
        @Override
        public RexNode visitCall(RexCall call) {
            if (call.getKind() == SqlKind.CAST && call.getOperands().size() == 1) refuse(call);
            return super.visitCall(call);
        }
    };

    private static void refuse(RexCall cast) {
        RexNode operand = cast.getOperands().get(0);
        if (!SqlTypeFamily.CHARACTER.contains(operand.getType())) return;
        RelDataType type = cast.getType();
        SqlTypeName name = type.getSqlTypeName();
        int digits = LiteralTimeTruncation.truncatedDigits(name, type.getPrecision());
        if (digits < 0) return;
        if (operand instanceof RexLiteral literal) {
            String text = literal.getValueAs(String.class);
            if (text == null
                    || LiteralTimeTruncation.cut(text, name == SqlTypeName.TIME, digits)
                            .equals(text)) return;
        }
        String target = name.getName() + "(" + digits + ")";
        throw new IllegalArgumentException(String.format(
                Locale.ROOT,
                "Cannot cast text to %s here: Ossie keeps %d fractional digits of such text and drops the"
                        + " rest, but this cast is not run by the warehouse, and Calcite, which would run"
                        + " it, rounds at the fourth digit first. Cast the text of a table column or a"
                        + " literal, or cast to %s(3).",
                target,
                digits,
                name.getName()));
    }
}
