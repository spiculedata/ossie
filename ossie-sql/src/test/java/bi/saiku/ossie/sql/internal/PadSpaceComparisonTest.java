/*
 *   Copyright 2026 Spicule Ltd
 *   Apache License, Version 2.0.
 */
package bi.saiku.ossie.sql.internal;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.apache.calcite.jdbc.JavaTypeFactoryImpl;
import org.apache.calcite.rel.type.RelDataType;
import org.apache.calcite.rex.RexBuilder;
import org.apache.calcite.rex.RexNode;
import org.apache.calcite.sql.SqlOperator;
import org.apache.calcite.sql.fun.SqlStdOperatorTable;
import org.apache.calcite.sql.type.SqlTypeName;
import org.junit.jupiter.api.Test;

/**
 * An ordering comparison of a string column with a literal keeps a plain range on the column, so
 * MySQL can still use an index: a range every row the comparison keeps lies in.
 */
class PadSpaceComparisonTest {

    private static final RexBuilder REX = new RexBuilder(new JavaTypeFactoryImpl());

    private static String prepared(SqlOperator op, String literal, boolean columnFirst) {
        RelDataType varchar = REX.getTypeFactory().createSqlType(SqlTypeName.VARCHAR, 20);
        RexNode column = REX.makeInputRef(varchar, 0);
        RexNode value = REX.makeLiteral(literal);
        RexNode call = columnFirst ? REX.makeCall(op, column, value) : REX.makeCall(op, value, column);
        return PadSpaceComparison.prepare(call).toString();
    }

    @Test
    void lowerBoundDropsTheLastCharacterBeforeTrailingSpaces() {
        assertTrue(prepared(SqlStdOperatorTable.GREATER_THAN, "k999990", true).contains(">=($0, 'k99999')"));
        assertTrue(prepared(SqlStdOperatorTable.GREATER_THAN_OR_EQUAL, "abc  ", true)
                .contains(">=($0, 'ab')"));
        assertTrue(prepared(SqlStdOperatorTable.LESS_THAN, "k5", false).contains(">=($0, 'k')"));
    }

    @Test
    void upperBoundIsTheLiteral() {
        assertTrue(prepared(SqlStdOperatorTable.LESS_THAN, "k1000", true).contains("<=($0, 'k1000')"));
        assertTrue(
                prepared(SqlStdOperatorTable.LESS_THAN_OR_EQUAL, "abc ", true).contains("<=($0, 'abc ')"));
        assertTrue(prepared(SqlStdOperatorTable.GREATER_THAN, "k1000", false).contains("<=($0, 'k1000')"));
    }

    @Test
    void noBoundWhereTheLiteralIsNotPlainAscii() {
        // a TAB or a non-ASCII character can sort below a space, or differently in another charset
        assertFalse(prepared(SqlStdOperatorTable.LESS_THAN, "abc\t", true).contains("<=($0"));
        assertFalse(prepared(SqlStdOperatorTable.GREATER_THAN, "café", true).contains(">=($0"));
        assertFalse(prepared(SqlStdOperatorTable.GREATER_THAN, " ", true).contains(">=($0"));
        assertFalse(prepared(SqlStdOperatorTable.GREATER_THAN, "a", true).contains(">=($0"));
    }
}
