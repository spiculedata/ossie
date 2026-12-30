package bi.saiku.ossie.sql.internal;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.ArrayList;
import java.util.List;
import org.apache.calcite.plan.RelOptUtil;
import org.apache.calcite.rel.RelNode;
import org.apache.calcite.rel.logical.LogicalAggregate;
import org.apache.calcite.runtime.Hook;
import org.apache.calcite.sql.fun.SqlStdOperatorTable;
import org.apache.calcite.tools.Frameworks;
import org.apache.calcite.tools.Program;
import org.apache.calcite.tools.RelBuilder;
import org.apache.calcite.util.Holder;
import org.junit.jupiter.api.Test;

/**
 * The statement program Ossie installs through {@link Hook#PROGRAM} runs {@link
 * DivisionGuardRules#FILTER_TO_CASE} first, also when another handler has already set a program.
 */
class DivisionGuardProgramTest {

    @Test
    void filterToCaseRunsBeforeAProgramAnotherHandlerSet() {
        // Arrange
        OssieAutoJoinRule.installPlannerHook();
        List<RelNode> seen = new ArrayList<>();
        Program earlier = (planner, rel, traits, materializations, lattices) -> {
            seen.add(rel);
            return rel;
        };
        Holder<Program> holder = Holder.of(earlier);

        // Act
        Hook.PROGRAM.run(holder);
        RelNode query = aggregateWithDividingFilter();
        holder.get().run(query.getCluster().getPlanner(), query, null, List.of(), List.of());

        // Assert
        assertEquals(1, seen.size(), "the earlier program still runs, once");
        String plan = RelOptUtil.toString(seen.get(0));
        assertTrue(plan.contains("CASE"), plan);
        assertFalse(plan.contains("FILTER"), plan);
    }

    @Test
    void wrappingTwiceAddsTheStepOnce() {
        Holder<Program> holder = Holder.of(null);

        DivisionGuardRules.wrapProgram(holder);
        Program once = holder.get();
        DivisionGuardRules.wrapProgram(holder);

        assertSame(once, holder.get());
    }

    /** {@code SUM(a / b) FILTER (WHERE b <> 0)} over two rows. */
    private static RelNode aggregateWithDividingFilter() {
        RelBuilder b = RelBuilder.create(Frameworks.newConfigBuilder()
                .defaultSchema(Frameworks.createRootSchema(true))
                .build());
        b.values(new String[] {"a", "b"}, 6, 2, 4, 0);
        b.project(
                b.field("a"),
                b.field("b"),
                b.alias(b.call(SqlStdOperatorTable.NOT_EQUALS, b.field("b"), b.literal(0)), "c"),
                b.alias(b.call(SqlStdOperatorTable.DIVIDE, b.field("a"), b.field("b")), "q"));
        b.aggregate(b.groupKey(), b.sum(b.field("q")).filter(b.field("c")));
        RelNode rel = b.build();
        assertInstanceOf(LogicalAggregate.class, rel);
        return rel;
    }
}
