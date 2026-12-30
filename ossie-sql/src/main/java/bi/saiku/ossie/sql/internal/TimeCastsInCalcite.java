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
import org.apache.calcite.rex.RexSubQuery;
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
 *
 * <p>The cut of text Calcite folds while it optimizes depends on Ossie's statement program, which
 * puts the cutting executor on the planner ({@link LiteralTimeTruncation}). A statement that casts
 * such text fails if that program did not run, because another {@link Hook#PROGRAM} handler
 * replaced it instead of wrapping it, as {@code AutoJoinGuard} does for Ossie's auto-join.
 */
final class TimeCastsInCalcite {

    /**
     * Set when the statement being prepared on this thread casts text to a TIME(p) or TIMESTAMP(p)
     * below precision 3, cleared when Ossie's program puts the cutting executor on the planner: still
     * set at implementation means another {@link Hook#PROGRAM} handler replaced that program.
     */
    private static final ThreadLocal<Boolean> CUT_PENDING = new ThreadLocal<>();

    private TimeCastsInCalcite() {}

    static void install() {
        Hook.CONVERTED.add((Consumer<RelNode>) rel -> {
            if (InListConversion.preparingOnOssieConnection() && castsText(rel)) CUT_PENDING.set(Boolean.TRUE);
            else CUT_PENDING.remove();
        });
        Hook.PLAN_BEFORE_IMPLEMENTATION.add((Consumer<RelRoot>) root -> {
            requireCutInstalled();
            if (InListConversion.preparingOnOssieConnection()) check(root.rel);
        });
    }

    /** Record that the cutting executor is on the planner for the statement being prepared on this thread. */
    static void cutInstalled() {
        CUT_PENDING.remove();
    }

    private static void requireCutInstalled() {
        if (CUT_PENDING.get() == null) return;
        CUT_PENDING.remove();
        throw new IllegalStateException("Ossie's planner program was replaced for this query: a Calcite"
                + " Hook.PROGRAM handler added after Ossie's set a new program instead of wrapping the one the"
                + " holder already has, so Calcite would fold text cast to a TIME or TIMESTAMP below precision"
                + " 3 with its own rounding. Wrap it with Programs.sequence(yours, holder.get())");
    }

    /** Whether {@code rel} (or a sub-query in it) casts text to a TIME(p) or TIMESTAMP(p) with p below 3. */
    private static boolean castsText(RelNode rel) {
        boolean[] found = {false};
        RexShuttle finder = new RexShuttle() {
            @Override
            public RexNode visitCall(RexCall call) {
                if (call.getKind() == SqlKind.CAST && call.getOperands().size() == 1 && isTextCut(call))
                    found[0] = true;
                return super.visitCall(call);
            }

            @Override
            public RexNode visitSubQuery(RexSubQuery subQuery) {
                found[0] |= castsText(subQuery.rel);
                return super.visitSubQuery(subQuery);
            }
        };
        new RelVisitor() {
            @Override
            public void visit(
                    RelNode node, int ordinal, @org.checkerframework.checker.nullness.qual.Nullable RelNode parent) {
                if (found[0]) return;
                node.accept(finder);
                super.visit(node, ordinal, parent);
            }
        }.go(rel);
        return found[0];
    }

    private static boolean isTextCut(RexCall cast) {
        RelDataType type = cast.getType();
        return SqlTypeFamily.CHARACTER.contains(cast.getOperands().get(0).getType())
                && LiteralTimeTruncation.truncatedDigits(type.getSqlTypeName(), type.getPrecision()) >= 0;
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
