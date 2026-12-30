/*
 *   Copyright 2026 Spicule Ltd
 *   Apache License, Version 2.0.
 */
package bi.saiku.ossie.sql.internal;

import java.math.BigDecimal;
import java.util.List;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Consumer;
import org.apache.calcite.plan.RelOptLattice;
import org.apache.calcite.plan.RelOptMaterialization;
import org.apache.calcite.plan.RelOptPlanner;
import org.apache.calcite.plan.RelOptUtil;
import org.apache.calcite.plan.RelTraitSet;
import org.apache.calcite.rel.RelCollations;
import org.apache.calcite.rel.RelHomogeneousShuttle;
import org.apache.calcite.rel.RelNode;
import org.apache.calcite.rel.core.AggregateCall;
import org.apache.calcite.rel.logical.LogicalAggregate;
import org.apache.calcite.rel.logical.LogicalFilter;
import org.apache.calcite.rel.logical.LogicalProject;
import org.apache.calcite.rex.RexBuilder;
import org.apache.calcite.rex.RexNode;
import org.apache.calcite.rex.RexShuttle;
import org.apache.calcite.rex.RexSubQuery;
import org.apache.calcite.rex.RexUtil;
import org.apache.calcite.runtime.Hook;
import org.apache.calcite.sql.SqlKind;
import org.apache.calcite.sql.fun.SqlStdOperatorTable;
import org.apache.calcite.tools.Program;
import org.apache.calcite.tools.Programs;
import org.apache.calcite.util.Holder;
import org.apache.calcite.util.ImmutableBitSet;

/**
 * Puts the conditions of a sub-query over a derived table, {@code SELECT ... FROM (SELECT ... WHERE
 * p) WHERE q}, in one filter below its projection before Calcite plans the statement. Calcite's
 * decorrelator answers such a sub-query wrongly, with no error, when {@code p} compares with the
 * outer row by anything but equality and {@code q} refers to the outer row too: it joins on the
 * wrong values. With one filter it is right. {@code EXISTS} of a query that refers to no outer row
 * and has a sub-query of its own was true for every row; it becomes {@code COUNT(*) > 0}. {@link RowValueInRewrite} writes {@code NOT IN} so.
 */
final class SubQueryFilters {

    private static final AtomicBoolean INSTALLED = new AtomicBoolean();

    private SubQueryFilters() {}

    /** Registers the step once per JVM. It changes only statements that read a warehouse table. */
    static void install() {
        if (!INSTALLED.compareAndSet(false, true)) return;
        Hook.PROGRAM.add((Consumer<Holder<Program>>)
                holder -> holder.set(new MergeFirst(holder.get() == null ? Programs.standard() : holder.get())));
    }

    /** A statement program that first merges the filters of sub-queries. */
    private record MergeFirst(Program program) implements Program {
        @Override
        public RelNode run(
                RelOptPlanner planner,
                RelNode rel,
                RelTraitSet requiredOutputTraits,
                List<RelOptMaterialization> materializations,
                List<RelOptLattice> lattices) {
            return program.run(planner, rewrite(rel), requiredOutputTraits, materializations, lattices);
        }
    }

    /** {@code rel} with the filters of each of its sub-queries merged, checked by {@link SubQueryCheck}. */
    static RelNode rewrite(RelNode rel) {
        if (UntypedColumnUses.warehouseScans(rel).isEmpty()) return rel;
        RelNode merged = rel.accept(new Plan(false));
        SubQueryCheck.check(merged);
        return merged;
    }

    private static final class Plan extends RelHomogeneousShuttle {
        private final boolean isSubQuery;

        Plan(boolean isSubQuery) {
            this.isSubQuery = isSubQuery;
        }

        @Override
        public RelNode visit(RelNode other) {
            RelNode visited = super.visit(other).accept(new RexShuttle() {
                @Override
                public RexNode visitSubQuery(RexSubQuery subQuery) {
                    RexSubQuery inner = (RexSubQuery) super.visitSubQuery(subQuery);
                    RelNode rel = inner.rel.accept(new Plan(true));
                    if (inner.getKind() == SqlKind.EXISTS && SubQueryCheck.isUncorrelatedWithSubQuery(rel)) {
                        return hasRows(rel);
                    }
                    return rel == inner.rel ? inner : inner.clone(rel);
                }
            });
            return isSubQuery && visited instanceof LogicalFilter filter ? merged(filter) : visited;
        }
    }

    /** {@code (SELECT COUNT(*) FROM rel) > 0}. */
    private static RexNode hasRows(RelNode rel) {
        RexBuilder rex = rel.getCluster().getRexBuilder();
        RelNode count = LogicalAggregate.create(
                rel,
                List.of(),
                ImmutableBitSet.of(),
                null,
                List.of(AggregateCall.create(
                        SqlStdOperatorTable.COUNT,
                        false,
                        false,
                        false,
                        List.of(),
                        List.of(),
                        -1,
                        null,
                        RelCollations.EMPTY,
                        0,
                        rel,
                        null,
                        "n")));
        RexNode rows = RexSubQuery.scalar(count);
        return rex.makeCall(
                SqlStdOperatorTable.IS_TRUE,
                rex.makeCall(
                        SqlStdOperatorTable.GREATER_THAN, rows, rex.makeExactLiteral(BigDecimal.ZERO, rows.getType())));
    }

    /** {@code filter} below the projections under it, in one filter with those it meets. */
    private static RelNode merged(LogicalFilter filter) {
        RelNode input = filter.getInput().stripped();
        // the condition's own sub-queries may refer to this filter's row, whose fields would move
        if (!filter.getVariablesSet().isEmpty()) return filter;
        if (input instanceof LogicalFilter below && below.getVariablesSet().isEmpty()) {
            RexNode both = RexUtil.composeConjunction(
                    filter.getCluster().getRexBuilder(), List.of(below.getCondition(), filter.getCondition()));
            return LogicalFilter.create(below.getInput(), both);
        }
        if (input instanceof LogicalProject project
                && project.getVariablesSet().isEmpty()
                && !project.containsOver()
                && project.getProjects().stream().allMatch(RexUtil::isDeterministic)
                && project.getInput().stripped() instanceof LogicalFilter) {
            RexNode condition = RelOptUtil.pushPastProject(filter.getCondition(), project);
            RelNode below = merged(LogicalFilter.create(project.getInput(), condition));
            return project.copy(project.getTraitSet(), List.of(below));
        }
        return filter;
    }
}
