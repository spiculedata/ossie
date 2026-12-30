/*
 *   Copyright 2026 Spicule Ltd
 *   Apache License, Version 2.0.
 */
package bi.saiku.ossie.sql.internal;

import java.util.ArrayList;
import java.util.Collections;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.apache.calcite.plan.RelOptUtil;
import org.apache.calcite.rel.RelNode;
import org.apache.calcite.rel.core.Filter;
import org.apache.calcite.rel.core.Join;
import org.apache.calcite.rel.core.JoinRelType;
import org.apache.calcite.rel.core.Project;
import org.apache.calcite.rel.core.TableScan;
import org.apache.calcite.rex.RexCall;
import org.apache.calcite.rex.RexNode;
import org.apache.calcite.rex.RexShuttle;
import org.apache.calcite.rex.RexSubQuery;
import org.apache.calcite.sql.SqlKind;

/**
 * The query blocks of a statement and the table reads its predicates equate, by node identity.
 *
 * <p>A block is the scans reachable from a block's top through filters, projections and joins
 * only; an aggregate, a set operation, a sort or a subquery starts another block. Two scans are
 * related when one conjunct of a filter or of an inner join's condition is a positive equality
 * ({@code =} or {@code IS NOT DISTINCT FROM}) whose one side reads only columns of the first and
 * whose other side reads only columns of the second, traced through filters, projections and joins.
 * An outer join's own condition does not relate in that sense, as it does not filter its preserved
 * side; its positive equalities are kept apart ({@link #outerRelated}).
 */
final class QueryBlocks {

    private final Map<TableScan, Integer> blockOf = new IdentityHashMap<>();
    private final Map<RelNode, Set<RelNode>> related = new IdentityHashMap<>();
    private final Map<RelNode, Set<RelNode>> outerRelated = new IdentityHashMap<>();
    private int blocks;

    QueryBlocks(RelNode root) {
        visit(root, blocks++);
    }

    /** The scans of the block {@code scan} is in, {@code scan} included. */
    List<TableScan> blockScans(TableScan scan) {
        Integer block = blockOf.get(scan);
        List<TableScan> scans = new ArrayList<>();
        if (block == null) return scans;
        for (Map.Entry<TableScan, Integer> e : blockOf.entrySet()) {
            if (e.getValue().equals(block)) scans.add(e.getKey());
        }
        return scans;
    }

    /** Whether a positive equality in a filter or inner join relates the reads {@code a} and {@code b}. */
    boolean related(RelNode a, RelNode b) {
        return related.getOrDefault(a, Set.of()).contains(b);
    }

    /** Whether a positive equality in an outer join's own condition relates {@code a} and {@code b}. */
    boolean outerRelated(RelNode a, RelNode b) {
        return outerRelated.getOrDefault(a, Set.of()).contains(b);
    }

    private void visit(RelNode rel, int block) {
        if (rel instanceof TableScan scan) blockOf.put(scan, block);
        if (rel instanceof Filter filter) {
            relate(filter.getCondition(), filter.getInput(), related);
        } else if (rel instanceof Join join && join.getJoinType() == JoinRelType.INNER) {
            relate(join.getCondition(), join, related);
        } else if (rel instanceof Join join && join.getJoinType().projectsRight()) {
            relate(join.getCondition(), join, outerRelated);
        }
        rel.accept(new RexShuttle() {
            @Override
            public RexNode visitSubQuery(RexSubQuery subQuery) {
                visit(subQuery.rel, blocks++);
                return subQuery;
            }
        });
        boolean sameBlock = rel instanceof Filter || rel instanceof Project || rel instanceof Join;
        for (RelNode input : rel.getInputs()) visit(input, sameBlock ? block : blocks++);
    }

    /** Relate the reads each positive-equality conjunct of {@code condition} over {@code input}'s row equates. */
    private static void relate(RexNode condition, RelNode input, Map<RelNode, Set<RelNode>> pairs) {
        for (RexNode e : RelOptUtil.conjunctions(condition)) {
            // SQL-to-rel expands IS NOT DISTINCT FROM over nullable columns into OR/CASE form.
            RexNode conjunct = e instanceof RexCall expanded
                    ? RelOptUtil.collapseExpandedIsNotDistinctFromExpr(
                            expanded, input.getCluster().getRexBuilder())
                    : e;
            if (!(conjunct instanceof RexCall call)
                    || (call.getKind() != SqlKind.EQUALS && call.getKind() != SqlKind.IS_NOT_DISTINCT_FROM)) {
                continue;
            }
            Set<RelNode> left = reads(call.getOperands().get(0), input);
            Set<RelNode> right = reads(call.getOperands().get(1), input);
            if (left.size() != 1 || right.size() != 1) continue;
            RelNode a = left.iterator().next();
            RelNode b = right.iterator().next();
            if (a == b) continue;
            pairs.computeIfAbsent(a, k -> identitySet()).add(b);
            pairs.computeIfAbsent(b, k -> identitySet()).add(a);
        }
    }

    /** The scans the columns {@code e} reads of {@code input}'s row come from (empty when untraceable). */
    private static Set<RelNode> reads(RexNode e, RelNode input) {
        Set<RelNode> scans = identitySet();
        for (int i : RelOptUtil.InputFinder.bits(e)) {
            if (!trace(input, i, scans)) return identitySet();
        }
        return scans;
    }

    /** Add the scans column {@code i} of {@code rel} comes from; false when it can't be traced. */
    private static boolean trace(RelNode rel, int i, Set<RelNode> scans) {
        if (rel instanceof TableScan) {
            scans.add(rel);
            return true;
        }
        if (rel instanceof Filter filter) return trace(filter.getInput(), i, scans);
        if (rel instanceof Project project) {
            for (int j : RelOptUtil.InputFinder.bits(project.getProjects().get(i))) {
                if (!trace(project.getInput(), j, scans)) return false;
            }
            return true;
        }
        if (rel instanceof Join join && join.getJoinType().projectsRight()) {
            int leftCount = join.getLeft().getRowType().getFieldCount();
            return i < leftCount ? trace(join.getLeft(), i, scans) : trace(join.getRight(), i - leftCount, scans);
        }
        return false;
    }

    private static Set<RelNode> identitySet() {
        return Collections.newSetFromMap(new IdentityHashMap<>());
    }
}
