/*
 *   Copyright 2026 Spicule Ltd
 *   Apache License, Version 2.0.
 */
package bi.saiku.ossie.sql.internal;

import org.apache.calcite.plan.RelOptPlanner;
import org.apache.calcite.plan.RelOptRule;
import org.apache.calcite.rel.core.Project;
import org.apache.calcite.rel.logical.LogicalProject;
import org.apache.calcite.rel.rules.CoreRules;

/**
 * Keeps window functions over JDBC tables planning on Calcite 1.42.
 *
 * <p>Calcite's {@code PROJECT_TO_LOGICAL_PROJECT_AND_WINDOW} rule matches any {@code Project} that
 * contains a window function. On Calcite 1.42 it builds the replacement calc and window with the
 * matched project's traits, so when it matches a {@code JdbcProject} (the dialect pushes down
 * window functions: Postgres, MySQL, DuckDB) the new {@code LogicalWindow} carries the JDBC
 * convention, which it cannot implement, and planning fails. The same rule restricted to {@code
 * LogicalProject} still splits window functions out of logical projects, so the planner keeps both
 * alternatives it had on Calcite 1.41: the window pushed down inside a {@code JdbcProject} when the
 * dialect supports it, or computed in Calcite.
 */
final class WindowRuleWorkaround {

    /** The stock rule, matching only logical projects. */
    static final RelOptRule LOGICAL_PROJECT_TO_WINDOW = CoreRules.PROJECT_TO_LOGICAL_PROJECT_AND_WINDOW
            .config
            .withOperandSupplier(b -> b.operand(LogicalProject.class)
                    .predicate(Project::containsOver)
                    .anyInputs())
            .toRule();

    private WindowRuleWorkaround() {}

    /** Replaces the stock rule in {@code planner} with {@link #LOGICAL_PROJECT_TO_WINDOW}. */
    static void apply(RelOptPlanner planner) {
        if (planner.removeRule(CoreRules.PROJECT_TO_LOGICAL_PROJECT_AND_WINDOW)) {
            planner.addRule(LOGICAL_PROJECT_TO_WINDOW);
        }
    }
}
