/*
 *   Copyright 2026 Spicule Ltd
 *   Apache License, Version 2.0.
 */
package bi.saiku.ossie.sql.internal;

import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import org.apache.calcite.plan.RelOptPlanner;
import org.apache.calcite.plan.RelOptRule;
import org.apache.calcite.plan.RelOptRuleCall;
import org.apache.calcite.rel.RelNode;
import org.apache.calcite.rel.core.Aggregate;
import org.apache.calcite.rel.core.AggregateCall;
import org.apache.calcite.rel.core.Project;
import org.apache.calcite.rel.logical.LogicalAggregate;
import org.apache.calcite.rel.logical.LogicalProject;
import org.apache.calcite.rel.rules.CoreRules;
import org.apache.calcite.rex.RexBuilder;
import org.apache.calcite.rex.RexCall;
import org.apache.calcite.rex.RexNode;
import org.apache.calcite.sql.SqlKind;
import org.apache.calcite.sql.fun.SqlStdOperatorTable;

/**
 * Keeps the condition of {@code AGG(CASE WHEN c THEN x / y END)} and {@code AGG(x / y) FILTER (WHERE
 * c)} around the division, so the division is evaluated only for rows where {@code c} holds.
 *
 * <p>Calcite's {@code AGGREGATE_CASE_TO_FILTER} rewrites the CASE form into the FILTER form. A
 * warehouse that evaluates the argument of an aggregate before its FILTER (DuckDB), and Calcite
 * itself when it aggregates for a warehouse without FILTER (MySQL), then divides by the zero that
 * {@code c} excluded: an error where PostgreSQL and H2 return the sum. So that rule is replaced by
 * one that leaves an aggregate alone when a CASE in its input contains a division, and a FILTER over
 * a division is rewritten into the CASE form, which every warehouse evaluates lazily, for the
 * aggregates that ignore NULL (where the two forms are equal).
 */
final class DivisionGuardRules {

    /** {@code AGGREGATE_CASE_TO_FILTER}, except where a CASE guards a division. */
    static final RelOptRule CASE_TO_FILTER = CoreRules.AGGREGATE_CASE_TO_FILTER
            .config
            .withOperandSupplier(b0 -> b0.operand(Aggregate.class).oneInput(b1 -> b1.operand(Project.class)
                    .predicate(p -> p.getProjects().stream().noneMatch(DivisionGuardRules::caseGuardsDivision))
                    .anyInputs()))
            .toRule();

    /** {@code AGG(x / y) FILTER (WHERE c)} to {@code AGG(CASE WHEN c THEN x / y END)}. */
    static final RelOptRule FILTER_TO_CASE = new FilterToCaseRule();

    private static final Set<SqlKind> NULL_IGNORING =
            Set.of(SqlKind.SUM, SqlKind.SUM0, SqlKind.AVG, SqlKind.MIN, SqlKind.MAX, SqlKind.COUNT);

    private DivisionGuardRules() {}

    /** Replaces the stock rule in {@code planner} and adds {@link #FILTER_TO_CASE}. */
    static void apply(RelOptPlanner planner) {
        if (planner.removeRule(CoreRules.AGGREGATE_CASE_TO_FILTER)) {
            planner.addRule(CASE_TO_FILTER);
        }
        planner.addRule(FILTER_TO_CASE);
    }

    private static boolean caseGuardsDivision(RexNode node) {
        if (!(node instanceof RexCall call)) return false;
        if (call.getKind() == SqlKind.CASE && containsDivision(call)) return true;
        return call.getOperands().stream().anyMatch(DivisionGuardRules::caseGuardsDivision);
    }

    private static boolean containsDivision(RexNode node) {
        if (!(node instanceof RexCall call)) return false;
        if (call.getKind() == SqlKind.DIVIDE) return true;
        return call.getOperands().stream().anyMatch(DivisionGuardRules::containsDivision);
    }

    private static final class FilterToCaseRule extends RelOptRule {

        FilterToCaseRule() {
            super(operand(LogicalAggregate.class, operand(LogicalProject.class, any())), "OssieFilterToCaseRule");
        }

        @Override
        public void onMatch(RelOptRuleCall call) {
            Aggregate aggregate = call.rel(0);
            Project project = call.rel(1);
            RexBuilder rexBuilder = aggregate.getCluster().getRexBuilder();
            List<RexNode> exprs = new ArrayList<>(project.getProjects());
            List<AggregateCall> aggCalls = new ArrayList<>();
            boolean changed = false;
            for (AggregateCall aggCall : aggregate.getAggCallList()) {
                if (!filtersDivision(aggCall, project)) {
                    aggCalls.add(aggCall);
                    continue;
                }
                RexNode arg = project.getProjects().get(aggCall.getArgList().get(0));
                RexNode condition = project.getProjects().get(aggCall.filterArg);
                RexNode nullValue = rexBuilder.makeNullLiteral(
                        rexBuilder.getTypeFactory().createTypeWithNullability(arg.getType(), true));
                exprs.add(rexBuilder.makeCall(SqlStdOperatorTable.CASE, condition, arg, nullValue));
                aggCalls.add(aggCall.withArgList(List.of(exprs.size() - 1)).withFilter(-1));
                changed = true;
            }
            if (!changed) return;
            RelNode input = call.builder()
                    .push(project.getInput())
                    .project(exprs, List.of(), true)
                    .build();
            call.transformTo(aggregate.copy(
                    aggregate.getTraitSet(), input, aggregate.getGroupSet(), aggregate.getGroupSets(), aggCalls));
            call.getPlanner().prune(aggregate);
        }

        private static boolean filtersDivision(AggregateCall aggCall, Project project) {
            return aggCall.filterArg >= 0
                    && aggCall.getArgList().size() == 1
                    && NULL_IGNORING.contains(aggCall.getAggregation().getKind())
                    && containsDivision(
                            project.getProjects().get(aggCall.getArgList().get(0)));
        }
    }
}
