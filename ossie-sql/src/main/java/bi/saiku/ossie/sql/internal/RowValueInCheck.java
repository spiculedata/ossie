/*
 *   Copyright 2026 Spicule Ltd
 *   Apache License, Version 2.0.
 */
package bi.saiku.ossie.sql.internal;

import org.apache.calcite.rel.RelNode;
import org.apache.calcite.rel.RelVisitor;
import org.apache.calcite.rel.core.Filter;
import org.apache.calcite.rel.core.Join;
import org.apache.calcite.rel.type.RelDataTypeField;
import org.apache.calcite.rex.RexCall;
import org.apache.calcite.rex.RexNode;
import org.apache.calcite.rex.RexShuttle;
import org.apache.calcite.rex.RexSubQuery;
import org.apache.calcite.sql.SqlKind;

/**
 * Refuses a row-value {@code IN} subquery that {@link RowValueInRewrite} left to Calcite (one with
 * an aggregate or window on its left, or in a {@code HAVING} condition it does not move to {@code
 * WHERE}) when Calcite would get its answer wrong: anywhere but a
 * condition reached through {@code AND} / {@code OR} (where Calcite's IN is right), when a
 * compared column on either side can be NULL.
 */
final class RowValueInCheck {

    /** Starts the message of a refused row-value IN. */
    static final String REFUSED = "Ossie cannot run this row-value IN / NOT IN subquery:";

    private RowValueInCheck() {}

    /** Throws when {@code rel} holds a row-value IN that Calcite would answer wrongly. */
    static void check(RelNode rel) {
        new RelVisitor() {
            @Override
            public void visit(RelNode node, int ordinal, RelNode parent) {
                if (node instanceof Filter filter) {
                    condition(filter.getCondition(), true);
                } else if (node instanceof Join join) {
                    condition(join.getCondition(), true);
                } else {
                    node.accept(new RexShuttle() {
                        @Override
                        public RexNode visitSubQuery(RexSubQuery subQuery) {
                            condition(subQuery, false);
                            return subQuery;
                        }
                    });
                }
                super.visit(node, ordinal, parent);
            }
        }.go(rel);
    }

    /** Checks {@code rex}; {@code positive} if UNKNOWN acts as FALSE where it stands. */
    private static void condition(RexNode rex, boolean positive) {
        if (rex instanceof RexSubQuery subQuery) {
            if (!positive && isRowValueIn(subQuery) && comparesNullable(subQuery)) {
                throw new UnsupportedOperationException(REFUSED
                        + " a compared column can be NULL, where Calcite returns NULL instead of FALSE, and"
                        + " Ossie does not rewrite this form (an aggregate on the left side, or a HAVING"
                        + " condition that is not a NOT IN of GROUP BY columns joined by AND). Compute the"
                        + " aggregate in a derived table first, or filter out the NULLs.");
            }
            check(subQuery.rel);
        }
        if (rex instanceof RexCall call) {
            boolean logical = positive && (call.getKind() == SqlKind.AND || call.getKind() == SqlKind.OR);
            for (RexNode operand : call.getOperands()) condition(operand, logical);
        }
    }

    private static boolean isRowValueIn(RexSubQuery subQuery) {
        return subQuery.getKind() == SqlKind.IN && subQuery.getOperands().size() >= 2;
    }

    private static boolean comparesNullable(RexSubQuery subQuery) {
        for (RexNode operand : subQuery.getOperands()) {
            if (operand.getType().isNullable()) return true;
        }
        for (RelDataTypeField field : subQuery.rel.getRowType().getFieldList()) {
            if (field.getType().isNullable()) return true;
        }
        return false;
    }
}
