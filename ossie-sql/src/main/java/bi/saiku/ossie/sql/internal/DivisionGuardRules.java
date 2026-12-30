/*
 *   Copyright 2026 Spicule Ltd
 *   Apache License, Version 2.0.
 */
package bi.saiku.ossie.sql.internal;

import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.function.Predicate;
import org.apache.calcite.plan.RelOptLattice;
import org.apache.calcite.plan.RelOptMaterialization;
import org.apache.calcite.plan.RelOptPlanner;
import org.apache.calcite.plan.RelOptRule;
import org.apache.calcite.plan.RelOptRuleCall;
import org.apache.calcite.plan.RelTraitSet;
import org.apache.calcite.plan.hep.HepProgramBuilder;
import org.apache.calcite.rel.RelNode;
import org.apache.calcite.rel.core.Aggregate;
import org.apache.calcite.rel.core.AggregateCall;
import org.apache.calcite.rel.core.Project;
import org.apache.calcite.rel.logical.LogicalAggregate;
import org.apache.calcite.rel.logical.LogicalProject;
import org.apache.calcite.rel.metadata.DefaultRelMetadataProvider;
import org.apache.calcite.rel.rules.CoreRules;
import org.apache.calcite.rel.type.RelDataType;
import org.apache.calcite.rex.RexBuilder;
import org.apache.calcite.rex.RexCall;
import org.apache.calcite.rex.RexNode;
import org.apache.calcite.sql.SqlKind;
import org.apache.calcite.sql.fun.SqlStdOperatorTable;
import org.apache.calcite.sql.type.SqlTypeUtil;
import org.apache.calcite.tools.Program;
import org.apache.calcite.tools.Programs;
import org.apache.calcite.tools.RelBuilder;
import org.apache.calcite.util.Holder;

/**
 * Keeps the condition of {@code AGG(CASE WHEN c THEN e END)} and {@code AGG(e) FILTER (WHERE c)}
 * around an expression {@code e} that can raise an error ({@link #canRaise}), so {@code e} is
 * evaluated only for rows where {@code c} holds. A FILTER whose condition {@code c} itself can raise
 * is rewritten the same way ({@code COUNT(*)} as {@code COUNT(CASE WHEN c THEN 1 END)}), since
 * DuckDB evaluates every conjunct of a FILTER condition for every row, while a CASE condition
 * stops at the first false conjunct (which {@link DivisionGuard} writes first).
 *
 * <p>Calcite's {@code AGGREGATE_CASE_TO_FILTER} rewrites the CASE form into the FILTER form. A
 * warehouse that evaluates the argument of an aggregate before its FILTER (DuckDB), and Calcite
 * itself when it aggregates for a warehouse without FILTER (MySQL), then evaluates {@code e} on the
 * rows {@code c} excluded: {@code SUM(CASE WHEN z <> 0 THEN i / z END)} divides by zero and {@code
 * SUM(CASE WHEN ok THEN CAST(s AS INTEGER) END)} casts a non-numeric string, an error where
 * PostgreSQL and H2 return the sum. So that rule is replaced by one that leaves an aggregate alone
 * when a CASE in its input contains such an expression, and a FILTER over one is rewritten into the
 * CASE form, which every warehouse evaluates lazily, for the aggregates that ignore NULL (where the
 * two forms are equal).
 *
 * <p>That rewrite runs before the cost-based planner ({@link #wrapProgram}), not only inside it: there
 * the aggregate with the FILTER and the rewritten one are alternatives, and when Calcite aggregates
 * either itself (as when a {@code COUNT(*) FILTER} next to it cannot be pushed to MySQL) the cheaper
 * plan can be the original, which computes {@code e} for every row.
 */
final class DivisionGuardRules {

    private static final Set<String> SUBSTRINGS = Set.of("SUBSTRING", "SUBSTR");

    /** Functions that fail outside their domain (a negative or zero argument) on some warehouse. */
    private static final Set<String> PARTIAL_MATH = Set.of("LN", "LOG", "LOG10", "LOG2", "SQRT", "POWER");

    /**
     * The calls that can raise an error for some rows: division and MOD (by zero), a cast of a character
     * value to a number, date or time (an unparseable string), SUBSTRING (a negative length), and
     * logarithms, square roots and powers (a negative argument). A
     * guard that raises an error inside a CASE (such as a string-cast guard) adds its test here.
     */
    private static final List<Predicate<RexCall>> CAN_RAISE = List.of(
            call -> call.getKind() == SqlKind.DIVIDE || call.getKind() == SqlKind.MOD,
            DivisionGuardRules::castsCharacterToNumberOrDatetime,
            call -> SUBSTRINGS.contains(call.getOperator().getName().toUpperCase(Locale.ROOT)),
            call -> PARTIAL_MATH.contains(call.getOperator().getName().toUpperCase(Locale.ROOT)),
            // a cast StringCastGuard guards is a cast of a string to a number or datetime, matched
            // above; its WarehouseError is matched too, should a rule see the guarded form
            call -> WarehouseError.isError(call.getOperator()));

    /** {@code AGGREGATE_CASE_TO_FILTER}, except where a CASE guards an expression that can raise. */
    static final RelOptRule CASE_TO_FILTER = CoreRules.AGGREGATE_CASE_TO_FILTER
            .config
            .withOperandSupplier(b0 -> b0.operand(Aggregate.class).oneInput(b1 -> b1.operand(Project.class)
                    .predicate(p -> p.getProjects().stream().noneMatch(DivisionGuardRules::caseGuardsRaising))
                    .anyInputs()))
            .toRule();

    /** {@code AGG(e) FILTER (WHERE c)} to {@code AGG(CASE WHEN c THEN e END)}, {@code e} can raise. */
    static final RelOptRule FILTER_TO_CASE = new FilterToCaseRule();

    private static final Set<SqlKind> NULL_IGNORING =
            Set.of(SqlKind.SUM, SqlKind.SUM0, SqlKind.AVG, SqlKind.MIN, SqlKind.MAX, SqlKind.COUNT);

    private DivisionGuardRules() {}

    /** {@link #FILTER_TO_CASE} on the logical plan, before the cost-based planner. */
    private static final Program FILTER_TO_CASE_STEP = Programs.of(
            new HepProgramBuilder().addRuleInstance(FILTER_TO_CASE).build(), true, DefaultRelMetadataProvider.INSTANCE);

    /**
     * Puts {@link #FILTER_TO_CASE} in front of the statement program in {@code holder}: the program
     * another {@link org.apache.calcite.runtime.Hook#PROGRAM} handler set, or Calcite's standard
     * program when none did. A program this method made is left as it is, so the step runs once.
     *
     * <p>Calcite runs thread-local PROGRAM handlers after global ones, so a thread-local handler
     * that sets its own program replaces this one. A FILTER whose aggregate divides then reaches
     * the warehouse as it is, and the query fails with an error rather than a value: the FILTER
     * is only made into a CASE here.
     */
    static void wrapProgram(Holder<Program> holder) {
        Program current = holder.get();
        if (current instanceof FilterToCaseFirst) return;
        holder.set(new FilterToCaseFirst(
                Programs.sequence(FILTER_TO_CASE_STEP, current == null ? Programs.standard() : current)));
    }

    /** A statement program that starts with {@link #FILTER_TO_CASE}. */
    private record FilterToCaseFirst(Program program) implements Program {
        @Override
        public RelNode run(
                RelOptPlanner planner,
                RelNode rel,
                RelTraitSet requiredOutputTraits,
                List<RelOptMaterialization> materializations,
                List<RelOptLattice> lattices) {
            return program.run(planner, rel, requiredOutputTraits, materializations, lattices);
        }
    }

    /** Replaces the stock rule in {@code planner} and adds {@link #FILTER_TO_CASE}. */
    static void apply(RelOptPlanner planner) {
        if (planner.removeRule(CoreRules.AGGREGATE_CASE_TO_FILTER)) {
            planner.addRule(CASE_TO_FILTER);
        }
        planner.addRule(FILTER_TO_CASE);
    }

    /** Whether {@code node} contains a call that can raise an error for some rows. */
    static boolean canRaise(RexNode node) {
        if (!(node instanceof RexCall call)) return false;
        if (CAN_RAISE.stream().anyMatch(test -> test.test(call))) return true;
        return call.getOperands().stream().anyMatch(DivisionGuardRules::canRaise);
    }

    private static boolean caseGuardsRaising(RexNode node) {
        if (!(node instanceof RexCall call)) return false;
        if (call.getKind() == SqlKind.CASE && canRaise(call)) return true;
        return call.getOperands().stream().anyMatch(DivisionGuardRules::caseGuardsRaising);
    }

    private static boolean castsCharacterToNumberOrDatetime(RexCall call) {
        if (call.getKind() != SqlKind.CAST || call.getOperands().isEmpty()) return false;
        RelDataType target = call.getType();
        return SqlTypeUtil.inCharFamily(call.getOperands().get(0).getType())
                && (SqlTypeUtil.isNumeric(target) || SqlTypeUtil.isDatetime(target));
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
                if (!filtersRaising(aggCall, project)) {
                    aggCalls.add(aggCall);
                    continue;
                }
                // COUNT(*) FILTER (WHERE c) counts the rows where CASE WHEN c THEN 1 END is not NULL
                RexNode arg = aggCall.getArgList().isEmpty()
                        ? rexBuilder.makeExactLiteral(BigDecimal.ONE)
                        : project.getProjects().get(aggCall.getArgList().get(0));
                RexNode condition = project.getProjects().get(aggCall.filterArg);
                RexNode nullValue = rexBuilder.makeNullLiteral(
                        rexBuilder.getTypeFactory().createTypeWithNullability(arg.getType(), true));
                exprs.add(rexBuilder.makeCall(SqlStdOperatorTable.CASE, condition, arg, nullValue));
                aggCalls.add(aggCall.withArgList(List.of(exprs.size() - 1)).withFilter(-1));
                changed = true;
            }
            if (!changed) return;
            // RelBuilder drops the input fields no aggregate uses any longer, such as the raising
            // expression itself: Calcite computes every field of the input when it aggregates for a
            // warehouse without FILTER, and would evaluate it for the rows the FILTER excludes
            RelBuilder builder = call.builder().push(project.getInput()).project(exprs, List.of(), true);
            builder.aggregate(builder.groupKey(aggregate.getGroupSet(), aggregate.getGroupSets()), aggCalls);
            call.transformTo(builder.build());
            call.getPlanner().prune(aggregate);
        }

        /**
         * A FILTER over an argument that can raise, or whose condition can raise (DuckDB evaluates
         * both sides of an AND in a FILTER for every row), on an aggregate that ignores NULL.
         */
        private static boolean filtersRaising(AggregateCall aggCall, Project project) {
            if (aggCall.filterArg < 0
                    || !NULL_IGNORING.contains(aggCall.getAggregation().getKind())) return false;
            List<Integer> args = aggCall.getArgList();
            boolean countStar = args.isEmpty() && aggCall.getAggregation().getKind() == SqlKind.COUNT;
            if (args.size() != 1 && !countStar) return false;
            return canRaise(project.getProjects().get(aggCall.filterArg))
                    || (!countStar && canRaise(project.getProjects().get(args.get(0))));
        }
    }
}
