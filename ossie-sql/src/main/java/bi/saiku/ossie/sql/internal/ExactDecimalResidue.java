/*
 *   Copyright 2026 Spicule Ltd
 *   Apache License, Version 2.0.
 */
package bi.saiku.ossie.sql.internal;

import java.util.List;
import java.util.Set;
import org.apache.calcite.plan.RelOptUtil;
import org.apache.calcite.rel.RelNode;
import org.apache.calcite.rel.core.Aggregate;
import org.apache.calcite.rel.core.AggregateCall;
import org.apache.calcite.rel.core.Filter;
import org.apache.calcite.rel.core.Join;
import org.apache.calcite.rel.core.Project;
import org.apache.calcite.rel.core.Sort;
import org.apache.calcite.rel.type.RelDataType;
import org.apache.calcite.rex.RexCall;
import org.apache.calcite.rex.RexLiteral;
import org.apache.calcite.rex.RexNode;
import org.apache.calcite.rex.RexOver;
import org.apache.calcite.rex.RexShuttle;
import org.apache.calcite.rex.RexSubQuery;
import org.apache.calcite.sql.SqlKind;
import org.apache.calcite.sql.type.SqlTypeName;
import org.apache.calcite.util.ImmutableBitSet;

/**
 * Fails for any value of a plan that a narrowing cast ({@link ExactDecimalForms#narrows}) would
 * change, once {@link ExactDecimalRewrite} has made the comparisons it can exact.
 *
 * <p>Calcite writes such a cast wherever two exact numbers need a common DECIMAL type too narrow
 * for both: a value of {@code COALESCE}, {@code CASE} or {@code NULLIF} (or what is left of one when
 * Calcite drops the {@code CASE}), a column of {@code UNION}, {@code INTERSECT}, {@code EXCEPT} or
 * {@code VALUES}, the column of a subquery. No DECIMAL of the type system's precision holds both
 * values, so there is no exact type to widen to. The cast is found by type, in every expression of
 * every node, whatever it casts (a literal, a column, a subquery). An explicit {@code CAST} to the
 * full precision with fewer places looks the same and fails too.
 *
 * <p>Only the fields a plan uses are checked: a project below a join computes Calcite's casts of
 * the join keys, which {@link ExactDecimalRewrite} stops using.
 */
final class ExactDecimalResidue {

    /** Throws for the first narrowing cast that {@code rel} uses. */
    static void check(RelNode rel, Set<RexNode> guarded) {
        new ExactDecimalResidue(guarded).check(rel);
    }

    private final Set<RexNode> guarded;

    private ExactDecimalResidue(Set<RexNode> guarded) {
        this.guarded = guarded;
    }

    private void check(RelNode rel) {
        check(rel, ImmutableBitSet.range(rel.getRowType().getFieldCount()));
    }

    private void check(RelNode rel, ImmutableBitSet used) {
        if (rel instanceof Project project) {
            ImmutableBitSet.Builder inputs = ImmutableBitSet.builder();
            for (int i : used) {
                RexNode expression = project.getProjects().get(i);
                checkExpression(project, expression);
                inputs.addAll(RelOptUtil.InputFinder.bits(expression));
            }
            check(project.getInput(), inputs.build());
            return;
        }
        if (rel instanceof Join join) {
            checkExpression(join, join.getCondition());
            int leftCount = join.getLeft().getRowType().getFieldCount();
            ImmutableBitSet all = used.union(RelOptUtil.InputFinder.bits(join.getCondition()));
            ImmutableBitSet.Builder left = ImmutableBitSet.builder();
            ImmutableBitSet.Builder right = ImmutableBitSet.builder();
            for (int i : all) {
                if (i < leftCount) left.set(i);
                else if (i - leftCount < join.getRight().getRowType().getFieldCount()) right.set(i - leftCount);
            }
            check(join.getLeft(), left.build());
            check(join.getRight(), right.build());
            return;
        }
        if (rel instanceof Aggregate aggregate) {
            ImmutableBitSet.Builder inputs = ImmutableBitSet.builder();
            inputs.addAll(aggregate.getGroupSet());
            for (AggregateCall call : aggregate.getAggCallList()) {
                inputs.addAll(call.getArgList());
                if (call.filterArg >= 0) inputs.set(call.filterArg);
            }
            check(aggregate.getInput(), inputs.build());
            return;
        }
        if (rel instanceof Filter filter) {
            checkExpression(filter, filter.getCondition());
            check(filter.getInput(), used.union(RelOptUtil.InputFinder.bits(filter.getCondition())));
            return;
        }
        if (rel instanceof Sort sort && sort.offset == null && sort.fetch == null) {
            ImmutableBitSet.Builder keys = ImmutableBitSet.builder();
            sort.getCollation().getFieldCollations().forEach(c -> keys.set(c.getFieldIndex()));
            check(sort.getInput(), used.union(keys.build()));
            return;
        }
        rel.accept(new RexShuttle() {
            @Override
            public RexNode visitCall(RexCall call) {
                checkCall(rel, call, Set.of());
                return super.visitCall(call);
            }

            @Override
            public RexNode visitSubQuery(RexSubQuery subQuery) {
                check(subQuery.rel);
                return super.visitSubQuery(subQuery);
            }
        });
        for (RelNode input : rel.getInputs()) check(input);
    }

    private void checkExpression(RelNode node, RexNode expression) {
        Set<RexNode> expansion = VarianceExpansion.casts(expression);
        expression.accept(new RexShuttle() {
            @Override
            public RexNode visitCall(RexCall call) {
                checkCall(node, call, expansion);
                return super.visitCall(call);
            }

            @Override
            public RexNode visitSubQuery(RexSubQuery subQuery) {
                check(subQuery.rel);
                return super.visitSubQuery(subQuery);
            }
        });
    }

    private void checkCall(RelNode node, RexCall call, Set<RexNode> expansion) {
        if (ExactDecimalForms.narrows(node.getCluster().getRexBuilder(), call)
                && !guarded.contains(call)
                && !expansion.contains(call)
                && !isExactProduct(call)
                && !GuardReads.reads(node, ExactDecimalForms.operand(call))) {
            throw notExact(call);
        }
    }

    /**
     * Whether a narrowing {@code cast} is of a product whose operands' own places fit the cast's:
     * Calcite's {@code x * x} and {@code SUM(x) * SUM(x)} in a windowed {@code STDDEV} or {@code
     * VAR}, with {@code x} widened to the variance's type, have twice the places of the type but no
     * more than twice {@code x}'s, so nothing is dropped. The variance's quotients are exempted by
     * {@link VarianceExpansion} instead, only where Calcite's expansion wrote them.
     */
    private static boolean isExactProduct(RexCall cast) {
        RexNode operand = cast.getOperands().get(0);
        if (operand.getKind() != SqlKind.TIMES || !(operand instanceof RexCall product)) return false;
        int places = 0;
        for (RexNode factor : product.getOperands()) places += ownPlaces(factor);
        return places <= cast.getType().getScale();
    }

    /**
     * The most places {@code node}'s value can have: its scale, under casts that only add places,
     * the value branches of a {@code CASE} and a windowed {@code SUM}, {@code MIN} or {@code MAX}
     * (which keep their operand's places).
     */
    private static int ownPlaces(RexNode node) {
        if (node instanceof RexLiteral literal && literal.isNull()) return 0;
        if (node instanceof RexOver over
                && WINDOW_KEEPS_PLACES.contains(over.getAggOperator().getKind())) {
            return over.getOperands().stream()
                    .mapToInt(ExactDecimalResidue::ownPlaces)
                    .max()
                    .orElse(0);
        }
        if (node instanceof RexCall call) {
            if (call.getKind() == SqlKind.CAST
                    && call.getOperands().get(0).getType().getScale()
                            <= call.getType().getScale()) {
                return ownPlaces(call.getOperands().get(0));
            }
            if (call.getKind() == SqlKind.CASE) {
                int places = 0;
                List<RexNode> operands = call.getOperands();
                for (int k = 1; k < operands.size(); k += 2) places = Math.max(places, ownPlaces(operands.get(k)));
                return Math.max(places, ownPlaces(operands.get(operands.size() - 1)));
            }
        }
        RelDataType type = node.getType();
        return type.getSqlTypeName() == SqlTypeName.DECIMAL ? Math.max(type.getScale(), 0) : 0;
    }

    private static final Set<SqlKind> WINDOW_KEEPS_PLACES = Set.of(SqlKind.SUM, SqlKind.SUM0, SqlKind.MIN, SqlKind.MAX);

    private static IllegalStateException notExact(RexCall cast) {
        RelDataType source = cast.getOperands().get(0).getType();
        return new IllegalStateException("A " + source.getFullTypeString().replace(" NOT NULL", "")
                + " cannot be given its common type with the other values here, "
                + cast.getType().getFullTypeString().replace(" NOT NULL", "")
                + ", which would drop decimal places; cast the values to a DECIMAL that holds every value,"
                + " with fewer integer digits");
    }
}
