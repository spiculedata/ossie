/*
 *   Copyright 2026 Spicule Ltd
 *   Apache License, Version 2.0.
 */
package bi.saiku.ossie.sql.internal;

import java.util.HashMap;
import java.util.HashSet;
import java.util.Map;
import java.util.Set;
import org.apache.calcite.plan.RelOptUtil;
import org.apache.calcite.rel.RelNode;
import org.apache.calcite.rel.core.Aggregate;
import org.apache.calcite.rel.core.CorrelationId;
import org.apache.calcite.rel.core.Filter;
import org.apache.calcite.rel.core.Join;
import org.apache.calcite.rel.core.Project;
import org.apache.calcite.rex.RexCall;
import org.apache.calcite.rex.RexCorrelVariable;
import org.apache.calcite.rex.RexFieldAccess;
import org.apache.calcite.rex.RexNode;
import org.apache.calcite.rex.RexShuttle;
import org.apache.calcite.rex.RexSubQuery;
import org.apache.calcite.sql.SqlKind;

/**
 * Refuses the correlated sub-queries Calcite's decorrelator answers wrongly with no error (seen on
 * 1.41 and 1.42 against PostgreSQL's answers), after {@link SubQueryFilters} has merged what it can:
 *
 * <ul>
 *   <li>{@code NOT EXISTS} (or any {@code EXISTS} but one joined by {@code AND} to a filter) that
 *       refers to a row of a query further out than the one it is in;
 *   <li>a sub-query over a derived table with its own {@code DISTINCT}, {@code GROUP BY}, set
 *       operation or {@code LIMIT}, when both refer to the outer row and either the inner one
 *       compares the same outer column by anything but equality, or the outer one is an {@code EXISTS}
 *       with an equality.
 * </ul>
 *
 * <p>{@link RowValueInRewrite} writes a row-value {@code NOT IN} as such a sub-query, so the same
 * holds for it.
 */
final class SubQueryCheck {

    /** Starts the message of a refused sub-query. */
    static final String REFUSED = "Ossie cannot run this correlated sub-query (EXISTS, or row-value IN / NOT IN):";

    private SubQueryCheck() {}

    /** Throws when {@code rel} holds a sub-query described above. */
    static void check(RelNode rel) {
        UntypedOperands.forEachNode(rel, node -> {
            if (node instanceof Filter filter) {
                condition(filter.getCondition(), true, node);
            } else if (node instanceof Join join) {
                condition(join.getCondition(), true, node);
            } else {
                node.accept(new RexShuttle() {
                    @Override
                    public RexNode visitSubQuery(RexSubQuery subQuery) {
                        subQuery(subQuery, false, node);
                        return subQuery;
                    }
                });
            }
        });
    }

    /** Checks the sub-queries of {@code rex}; {@code isConjunct} if it is joined by AND to {@code node}'s filter. */
    private static void condition(RexNode rex, boolean isConjunct, RelNode node) {
        if (rex instanceof RexSubQuery subQuery) {
            subQuery(subQuery, isConjunct, node);
        } else if (rex instanceof RexCall call) {
            for (RexNode operand : call.getOperands()) {
                condition(operand, isConjunct && call.getKind() == SqlKind.AND, node);
            }
        }
    }

    private static void subQuery(RexSubQuery subQuery, boolean isConjunct, RelNode node) {
        boolean isExists = subQuery.getKind() == SqlKind.EXISTS;
        if (!isExists && subQuery.getKind() != SqlKind.SCALAR_QUERY) return;
        References all = new References();
        all.add(subQuery.rel);
        Set<CorrelationId> outer = new HashSet<>(all.fields.keySet());
        outer.removeAll(all.defined);
        if (isExists && !isConjunct && !node.getVariablesSet().containsAll(outer)) {
            throw refuse(
                    "it refers to a row of a query further out than the one it is in",
                    "Join that outer table in the query around the sub-query instead.");
        }
        for (CorrelationId id : node.getVariablesSet()) twoLevels(subQuery, id, isExists);
    }

    /** Whether {@code rel} refers to no outer row and has a sub-query of its own. */
    static boolean isUncorrelatedWithSubQuery(RelNode rel) {
        References all = new References();
        all.add(rel);
        if (!all.defined.containsAll(all.fields.keySet())) return false;
        boolean[] found = {false};
        UntypedOperands.forEachNode(
                rel,
                node -> node.accept(new RexShuttle() {
                    @Override
                    public RexNode visitSubQuery(RexSubQuery subQuery) {
                        found[0] = true;
                        return subQuery;
                    }
                }));
        return found[0];
    }

    /** Checks the references to {@code id} above and below a derived table {@code subQuery} reads. */
    private static void twoLevels(RexSubQuery subQuery, CorrelationId id, boolean isExists) {
        RelNode top = subQuery.rel.stripped();
        while (top instanceof Aggregate || (isExists && top instanceof Project)) {
            top = top.getInput(0).stripped();
        }
        if (!(top instanceof Filter) && !(top instanceof Project)) return;
        References above = new References();
        above.addExpressions(top);
        Set<String> aboveFields = above.fields.getOrDefault(id, Set.of());
        if (aboveFields.isEmpty()) return;
        RelNode input = top.getInput(0);
        References below = new References();
        below.add(input);
        if (!below.fields.containsKey(id)) return;
        boolean isSame = unequalFields(input, id).stream().anyMatch(aboveFields::contains);
        boolean isEquality = isExists
                && RelOptUtil.conjunctions(((Filter) top).getCondition()).stream()
                        .anyMatch(c -> isEquality(c, id));
        if (isSame || isEquality) {
            throw refuse(
                    "both it and a derived table in it refer to the outer row",
                    "Put the comparisons in one WHERE, as in NOT EXISTS (SELECT 1 FROM t WHERE ...).");
        }
    }

    /** The fields of {@code id} that {@code rel} uses other than in {@code x = field} conditions. */
    private static Set<String> unequalFields(RelNode rel, CorrelationId id) {
        References unequal = new References();
        UntypedOperands.forEachNode(rel, node -> {
            if (node instanceof Filter || node instanceof Join) {
                RexNode condition = node instanceof Filter f ? f.getCondition() : ((Join) node).getCondition();
                for (RexNode c : RelOptUtil.conjunctions(condition)) {
                    if (!isEquality(c, id)) c.accept(unequal);
                }
            } else {
                node.accept(unequal);
            }
        });
        return unequal.fields.getOrDefault(id, Set.of());
    }

    /** Whether {@code condition} is {@code x = field}, {@code field} one of {@code id}'s and x free of it. */
    private static boolean isEquality(RexNode condition, CorrelationId id) {
        if (condition.getKind() != SqlKind.EQUALS) return false;
        RexNode left = ((RexCall) condition).getOperands().get(0);
        RexNode right = ((RexCall) condition).getOperands().get(1);
        return refersTo(left, id) != refersTo(right, id);
    }

    private static boolean refersTo(RexNode rex, CorrelationId id) {
        References references = new References();
        rex.accept(references);
        return references.fields.containsKey(id);
    }

    /** Collects the fields of outer rows used, by correlation variable, and the variables set. */
    private static final class References extends RexShuttle {
        final Map<CorrelationId, Set<String>> fields = new HashMap<>();
        final Set<CorrelationId> defined = new HashSet<>();

        /** Adds everything {@code rel} uses and sets, its sub-queries included. */
        void add(RelNode rel) {
            UntypedOperands.forEachNode(rel, node -> {
                defined.addAll(node.getVariablesSet());
                node.accept(this);
            });
        }

        /** Adds what {@code node}'s own expressions use, their sub-queries included. */
        void addExpressions(RelNode node) {
            node.accept(new RexShuttle() {
                @Override
                public RexNode visitSubQuery(RexSubQuery subQuery) {
                    add(subQuery.rel);
                    return super.visitSubQuery(subQuery);
                }
            });
            node.accept(this);
        }

        @Override
        public RexNode visitFieldAccess(RexFieldAccess access) {
            if (access.getReferenceExpr() instanceof RexCorrelVariable variable) {
                fields.computeIfAbsent(variable.id, k -> new HashSet<>())
                        .add(access.getField().getName());
            }
            return super.visitFieldAccess(access);
        }
    }

    private static UnsupportedOperationException refuse(String why, String instead) {
        return new UnsupportedOperationException(
                REFUSED + " " + why + ", and Calcite would answer it wrongly. " + instead);
    }
}
