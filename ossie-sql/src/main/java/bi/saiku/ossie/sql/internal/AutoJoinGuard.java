/*
 *   Copyright 2026 Spicule Ltd
 *   Apache License, Version 2.0.
 */
package bi.saiku.ossie.sql.internal;

import java.util.function.Consumer;
import org.apache.calcite.rel.RelNode;
import org.apache.calcite.rel.RelRoot;
import org.apache.calcite.rel.RelVisitor;
import org.apache.calcite.rex.RexNode;
import org.apache.calcite.rex.RexShuttle;
import org.apache.calcite.rex.RexSubQuery;
import org.apache.calcite.runtime.Hook;

/**
 * Fails a statement whose comma joins over Ossie datasets reach implementation without {@link
 * OssieAutoJoinRule}'s rewrite. That happens when a {@link Hook#PROGRAM} handler added after
 * Ossie's replaces the program instead of wrapping it; the comma joins would then stay cross joins
 * that repeat every row.
 */
final class AutoJoinGuard {

    /**
     * Set when the statement being prepared on this thread has a comma join over Ossie datasets,
     * cleared when the rewrite runs: still set at implementation means the rewrite was skipped.
     */
    private static final ThreadLocal<Boolean> REWRITE_PENDING = new ThreadLocal<>();

    private AutoJoinGuard() {}

    /** Register the guard's hooks; {@link OssieAutoJoinRule#installPlannerHook} calls it once. */
    static void install() {
        Hook.CONVERTED.add((Consumer<RelNode>) rel -> {
            if (hasOssieCommaJoin(rel)) REWRITE_PENDING.set(Boolean.TRUE);
            else REWRITE_PENDING.remove();
        });
        Hook.PLAN_BEFORE_IMPLEMENTATION.add((Consumer<RelRoot>) root -> requireRewriteRan());
    }

    /** Record that the rewrite ran for the statement being prepared on this thread. */
    static void rewriteRan() {
        REWRITE_PENDING.remove();
    }

    private static void requireRewriteRan() {
        if (REWRITE_PENDING.get() == null) return;
        REWRITE_PENDING.remove();
        throw new IllegalStateException("Ossie's auto-join did not run for this query: a Calcite Hook.PROGRAM"
                + " handler added after Ossie's replaced the program instead of wrapping the one the holder"
                + " already has, so the query's comma joins would stay cross joins. Wrap it with"
                + " Programs.sequence(yours, holder.get()), or write every join in the query as JOIN ... ON");
    }

    /** Whether {@code rel} (or a subquery in it) has a comma join over an Ossie dataset. */
    private static boolean hasOssieCommaJoin(RelNode rel) {
        boolean[] found = {false};
        new RelVisitor() {
            @Override
            public void visit(RelNode node, int ordinal, RelNode parent) {
                if (found[0]) return;
                if (OssieAutoJoinRule.isCommaJoin(node)
                        && !OssieAutoJoinRule.datasetsRead(node).isEmpty()) {
                    found[0] = true;
                    return;
                }
                node.accept(new RexShuttle() {
                    @Override
                    public RexNode visitSubQuery(RexSubQuery subQuery) {
                        found[0] |= hasOssieCommaJoin(subQuery.rel);
                        return subQuery;
                    }
                });
                super.visit(node, ordinal, parent);
            }
        }.go(rel);
        return found[0];
    }
}
