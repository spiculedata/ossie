/*
 *   Copyright 2026 Spicule Ltd
 *   Apache License, Version 2.0.
 */
package bi.saiku.ossie.sql.internal;

import static bi.saiku.ossie.sql.internal.ExactDecimalForms.narrows;
import static bi.saiku.ossie.sql.internal.ExactDecimalForms.operand;
import static bi.saiku.ossie.sql.internal.ExactDecimalForms.whole;

import com.google.common.collect.ImmutableList;
import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import org.apache.calcite.rel.RelHomogeneousShuttle;
import org.apache.calcite.rel.RelNode;
import org.apache.calcite.rel.core.Join;
import org.apache.calcite.rel.core.Project;
import org.apache.calcite.rel.type.RelDataType;
import org.apache.calcite.rex.RexBuilder;
import org.apache.calcite.rex.RexCall;
import org.apache.calcite.rex.RexInputRef;
import org.apache.calcite.rex.RexLiteral;
import org.apache.calcite.rex.RexNode;
import org.apache.calcite.rex.RexShuttle;
import org.apache.calcite.rex.RexSubQuery;
import org.apache.calcite.rex.RexUtil;
import org.apache.calcite.sql.SqlKind;
import org.apache.calcite.sql.fun.SqlQuantifyOperator;

/**
 * Makes exact the comparisons that Calcite would make in a DECIMAL too narrow for both operands
 * ({@link ExactDecimalForms}), wherever the narrowing cast sits: an operand of a comparison, a join
 * condition (whose casts Calcite computes in a project below the join), or the column of an {@code
 * IN} or {@code SOME}/{@code ALL} subquery. A comparison with no exact form fails.
 */
final class ExactDecimalRewrite {

    static final Set<SqlKind> COMPARISONS = Set.of(
            SqlKind.EQUALS,
            SqlKind.NOT_EQUALS,
            SqlKind.LESS_THAN,
            SqlKind.LESS_THAN_OR_EQUAL,
            SqlKind.GREATER_THAN,
            SqlKind.GREATER_THAN_OR_EQUAL,
            SqlKind.IS_DISTINCT_FROM,
            SqlKind.IS_NOT_DISTINCT_FROM);

    private ExactDecimalRewrite() {}

    /**
     * {@code rel} with its narrowing comparisons made exact; {@code rel} itself when it has none.
     * With {@code explicitCasts} (the statement casts to a wide DECIMAL itself, so a narrowing cast
     * may be meant), every narrowing comparison fails. The casts left in comparisons with a guarded
     * column, whose reading fails anyway, are added to {@code guarded}.
     */
    static RelNode rewrite(RelNode rel, boolean explicitCasts, Set<RexNode> guarded) {
        return rel.accept(new RelHomogeneousShuttle() {
            @Override
            public RelNode visit(RelNode other) {
                RelNode node = super.visit(other);
                if (node instanceof Join join) node = withJoinCasts(join);
                return node.accept(new Comparisons(node, explicitCasts, guarded));
            }
        });
    }

    /**
     * {@code join} with each comparison of a field that a project below computes as a narrowing
     * cast comparing that cast of the project's own field instead, for {@link Comparisons} to make
     * exact.
     */
    private static RelNode withJoinCasts(Join join) {
        int leftCount = join.getLeft().getRowType().getFieldCount();
        RexBuilder rexBuilder = join.getCluster().getRexBuilder();
        RexNode condition = join.getCondition().accept(new RexShuttle() {
            @Override
            public RexNode visitCall(RexCall original) {
                RexNode visited = super.visitCall(original);
                if (!(visited instanceof RexCall call)
                        || !COMPARISONS.contains(call.getKind())
                        || call.getOperands().size() != 2) {
                    return visited;
                }
                List<RexNode> operands = new ArrayList<>(call.getOperands());
                boolean changed = false;
                for (int side = 0; side < 2; side++) {
                    if (!(operands.get(side) instanceof RexInputRef ref)) continue;
                    boolean left = ref.getIndex() < leftCount;
                    RelNode input = left ? join.getLeft() : join.getRight();
                    int field = left ? ref.getIndex() : ref.getIndex() - leftCount;
                    if (!(input instanceof Project project)
                            || !narrows(rexBuilder, project.getProjects().get(field))) {
                        continue;
                    }
                    RexNode cast = project.getProjects().get(field);
                    int source = project.getProjects().indexOf(operand(cast));
                    if (source < 0)
                        throw notExact(
                                operands.get(1 - side).getType(), operand(cast).getType());
                    RexNode passed = new RexInputRef(
                            (left ? 0 : leftCount) + source, operand(cast).getType());
                    operands.set(side, rexBuilder.makeCast(cast.getType(), passed, true, false));
                    changed = true;
                }
                return changed ? call.clone(call.getType(), operands) : call;
            }
        });
        if (condition == join.getCondition()) return join;
        return join.copy(
                join.getTraitSet(),
                condition,
                join.getLeft(),
                join.getRight(),
                join.getJoinType(),
                join.isSemiJoinDone());
    }

    /** Rewrites the comparisons of one node's expressions. */
    private static final class Comparisons extends RexShuttle {
        private final RexBuilder rexBuilder;
        private final boolean explicitCasts;
        private final RelNode node;
        private final Set<RexNode> guarded;

        Comparisons(RelNode node, boolean explicitCasts, Set<RexNode> guarded) {
            this.node = node;
            this.rexBuilder = node.getCluster().getRexBuilder();
            this.explicitCasts = explicitCasts;
            this.guarded = guarded;
        }

        @Override
        public RexNode visitSubQuery(RexSubQuery subQuery) {
            RexSubQuery visited = (RexSubQuery) super.visitSubQuery(subQuery);
            RelNode rel = rewrite(visited.rel, explicitCasts, guarded);
            return quantified(rel == visited.rel ? visited : visited.clone(rel));
        }

        @Override
        public RexNode visitCall(RexCall original) {
            RexNode visited = super.visitCall(original);
            if (visited instanceof RexCall nullTest
                    && (nullTest.getKind() == SqlKind.IS_NULL || nullTest.getKind() == SqlKind.IS_NOT_NULL)
                    && narrows(rexBuilder, nullTest.getOperands().get(0))) {
                // a cast keeps NULLs: test its operand
                return nullTest.clone(
                        nullTest.getType(),
                        List.of(operand(nullTest.getOperands().get(0))));
            }
            if (!(visited instanceof RexCall call)
                    || !COMPARISONS.contains(call.getKind())
                    || call.getOperands().size() != 2) {
                return visited;
            }
            for (int side = 0; side < 2; side++) {
                RexNode cast = call.getOperands().get(side);
                if (!narrows(rexBuilder, cast)) continue;
                RexNode other = call.getOperands().get(1 - side);
                RexNode x = operand(cast);
                if (GuardReads.reads(node, other)) {
                    guarded.add(cast);
                    return visited;
                }
                SqlKind kind = side == 0 ? call.getKind().reverse() : call.getKind();
                if (explicitCasts) throw notExact(other.getType(), x.getType());
                if (x instanceof RexLiteral literal) {
                    return ExactDecimalForms.literal(
                            rexBuilder, kind, other, literal.getValueAs(BigDecimal.class), cast.getType());
                }
                if (cast.getType().getScale() != 0) throw notExact(other.getType(), x.getType());
                return ExactDecimalForms.column(rexBuilder, kind, other, x, cast.getType());
            }
            return visited;
        }

        /**
         * An {@code IN} or {@code SOME} subquery whose single compared column, or operand, Calcite
         * casts narrowing: for an ordering, the column's whole-number neighbour; for {@code IN} (and
         * {@code = SOME}), both neighbours, which a value matches only when they are one and equal
         * it: {@code k IN (SELECT s …)} is {@code (k, k) IN (SELECT FLOOR(s), CEIL(s) …)}.
         */
        private RexNode quantified(RexSubQuery subQuery) {
            if (subQuery.getKind() != SqlKind.IN && subQuery.getKind() != SqlKind.SOME) return subQuery;
            if (!(subQuery.rel instanceof Project project)) return subQuery;
            List<RexNode> operands = subQuery.getOperands();
            List<RexNode> columns = project.getProjects();
            boolean anyNarrows = false;
            for (int i = 0; i < operands.size() && i < columns.size(); i++) {
                anyNarrows |= narrows(rexBuilder, operands.get(i)) || narrows(rexBuilder, columns.get(i));
            }
            if (!anyNarrows) return subQuery;
            if (subQuery.getKind() == SqlKind.IN) return in(subQuery, project);
            RexNode outer = operands.get(0);
            RexNode inner = columns.get(0);
            boolean innerNarrows = narrows(rexBuilder, inner);
            RexNode cast = innerNarrows ? inner : outer;
            RexNode other = innerNarrows ? outer : inner;
            if (innerNarrows ? GuardReads.reads(node, outer) : GuardReads.reads(project, inner)) {
                guarded.add(cast);
                return subQuery;
            }
            if (explicitCasts || operands.size() != 1 || cast.getType().getScale() != 0) {
                throw notExact(other.getType(), operand(cast).getType());
            }
            RelDataType type = cast.getType();
            RexNode x = operand(cast);
            SqlKind kind = subQuery.getKind() == SqlKind.IN
                    ? SqlKind.EQUALS
                    : ((SqlQuantifyOperator) subQuery.getOperator()).comparisonKind;
            if (kind == SqlKind.EQUALS) {
                List<RexNode> pair = List.of(whole(rexBuilder, x, type, false), whole(rexBuilder, x, type, true));
                return innerNarrows
                        ? RexSubQuery.in(withColumns(project, pair), ImmutableList.of(outer, outer))
                        : RexSubQuery.in(withColumns(project, List.of(inner, inner)), ImmutableList.copyOf(pair));
            }
            if (!ExactDecimalForms.isOrdering(kind)) throw notExact(other.getType(), x.getType());
            SqlQuantifyOperator op = (SqlQuantifyOperator) subQuery.getOperator();
            if (innerNarrows) {
                RexNode neighbour = whole(rexBuilder, x, type, ExactDecimalForms.roundsUp(kind));
                return RexSubQuery.some(withColumns(project, List.of(neighbour)), ImmutableList.of(outer), op);
            }
            RexNode neighbour = whole(rexBuilder, x, type, ExactDecimalForms.roundsUp(kind.reverse()));
            return RexSubQuery.some(withColumns(project, List.of(inner)), ImmutableList.of(neighbour), op);
        }

        /**
         * {@code (a, b, …) IN (SELECT x, y, …)} with each pair whose common type narrows one side
         * made exact as for a single column: the narrowed side becomes its two whole-number
         * neighbours and the other side is compared with both.
         */
        private RexNode in(RexSubQuery subQuery, Project project) {
            List<RexNode> operands = subQuery.getOperands();
            List<RexNode> columns = project.getProjects();
            List<RexNode> outers = new ArrayList<>();
            List<RexNode> inners = new ArrayList<>();
            for (int i = 0; i < operands.size(); i++) {
                RexNode outer = operands.get(i);
                RexNode inner = columns.get(i);
                boolean innerNarrows = narrows(rexBuilder, inner);
                if (!innerNarrows && !narrows(rexBuilder, outer)) {
                    outers.add(outer);
                    inners.add(inner);
                    continue;
                }
                RexNode cast = innerNarrows ? inner : outer;
                RexNode other = innerNarrows ? outer : inner;
                if (innerNarrows ? GuardReads.reads(node, outer) : GuardReads.reads(project, inner)) {
                    guarded.add(cast);
                    outers.add(outer);
                    inners.add(inner);
                    continue;
                }
                if (explicitCasts || cast.getType().getScale() != 0) {
                    throw notExact(other.getType(), operand(cast).getType());
                }
                RexNode x = operand(cast);
                RexNode floor = whole(rexBuilder, x, cast.getType(), false);
                RexNode ceil = whole(rexBuilder, x, cast.getType(), true);
                outers.addAll(innerNarrows ? List.of(outer, outer) : List.of(floor, ceil));
                inners.addAll(innerNarrows ? List.of(floor, ceil) : List.of(inner, inner));
            }
            return RexSubQuery.in(withColumns(project, inners), ImmutableList.copyOf(outers));
        }

        private static Project withColumns(Project project, List<RexNode> columns) {
            RelDataType rowType = RexUtil.createStructType(project.getCluster().getTypeFactory(), columns, null, null);
            return project.copy(project.getTraitSet(), project.getInput(), columns, rowType);
        }
    }

    static IllegalStateException notExact(RelDataType a, RelDataType b) {
        return new IllegalStateException("A " + a.getFullTypeString().replace(" NOT NULL", "") + " and a "
                + b.getFullTypeString().replace(" NOT NULL", "")
                + " cannot be compared exactly here: their common DECIMAL type would drop decimal places;"
                + " cast one side to a DECIMAL that holds both values, or compare with a literal");
    }
}
