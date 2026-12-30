/*
 *   Copyright 2026 Spicule Ltd
 *   Apache License, Version 2.0.
 */
package bi.saiku.ossie.sql.internal;

import java.util.Set;
import org.apache.calcite.sql.SqlCall;
import org.apache.calcite.sql.SqlKind;
import org.apache.calcite.sql.SqlNode;
import org.apache.calcite.sql.fun.SqlCase;
import org.apache.calcite.sql.util.SqlBasicVisitor;

/**
 * What the SQL written for a DuckDB expression says about its value, for the forms of {@link
 * NumericUnparse} that read it.
 *
 * <p>A quotient keeps more places than Calcite's type of it ({@link DuckDbWorkingScale}); where it
 * is read in the same expression the reader knows, but a quotient a projection computes below an
 * aggregate is read above it with Calcite's type: the sum in {@code AVG(d / 3)} is typed with the
 * quotient's 13 places though DuckDB sums quotients of 18, and reading it at 13 rounded it before the
 * mean was divided ({@code AVG(d / 3)} of 0.02 and 0.03 was 0.0083333333334, not 0.0083333333333).
 * Calcite writes the aggregate's SQL into the SQL that reads it, so the places are found there
 * ({@link #places}).
 */
final class DuckDbPlaces {

    /** Calls whose DECIMAL value has the most places of any of their operands in DuckDB. */
    private static final Set<SqlKind> CARRIERS = Set.of(
            SqlKind.SUM,
            SqlKind.SUM0,
            SqlKind.MIN,
            SqlKind.MAX,
            SqlKind.COALESCE,
            SqlKind.PLUS,
            SqlKind.MINUS,
            SqlKind.MINUS_PREFIX,
            SqlKind.OVER);

    private DuckDbPlaces() {}

    /**
     * The decimal places DuckDB gives {@code node} when they are more than Calcite's type of it says
     * and are known from its SQL (it is, or carries, a quotient of {@link NumericUnparse}); otherwise
     * -1.
     */
    static int places(SqlNode node) {
        if (!(node instanceof SqlCall call)) return -1;
        if (call.getOperator() instanceof NumericUnparse.QuotientForm form) return form.scale();
        if (call instanceof SqlCase kase) {
            int places = places(kase.getElseOperand());
            for (SqlNode then : kase.getThenOperands()) places = Math.max(places, places(then));
            return places;
        }
        if (!CARRIERS.contains(call.getKind())) return -1;
        int places = -1;
        for (SqlNode operand : call.getOperandList()) places = Math.max(places, places(operand));
        return places;
    }

    /**
     * Whether {@code nodes} hold an aggregate or a window function. DuckDB does not bind a lambda
     * over one in {@code HAVING} ("column ... must appear in the GROUP BY clause"), so a quotient of
     * one is written without a lambda.
     */
    static boolean aggregates(SqlNode... nodes) {
        SqlBasicVisitor<Void> finder = new SqlBasicVisitor<>() {
            @Override
            public Void visit(SqlCall call) {
                if (call.getOperator().isAggregator() || call.getKind() == SqlKind.OVER) throw FOUND;
                return super.visit(call);
            }
        };
        try {
            for (SqlNode node : nodes) {
                if (node != null) node.accept(finder);
            }
            return false;
        } catch (Found found) {
            return true;
        }
    }

    private static final Found FOUND = new Found();

    /** Ends the search of {@link #aggregates} at the first one found. */
    private static final class Found extends RuntimeException {
        Found() {
            super(null, null, false, false);
        }
    }
}
