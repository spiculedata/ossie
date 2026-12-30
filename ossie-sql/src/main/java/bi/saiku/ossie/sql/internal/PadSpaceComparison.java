/*
 *   Copyright 2026 Spicule Ltd
 *   Apache License, Version 2.0.
 */
package bi.saiku.ossie.sql.internal;

import java.util.List;
import org.apache.calcite.jdbc.JavaTypeFactoryImpl;
import org.apache.calcite.rel.type.RelDataType;
import org.apache.calcite.rex.RexBuilder;
import org.apache.calcite.rex.RexCall;
import org.apache.calcite.rex.RexNode;
import org.apache.calcite.rex.RexUtil;
import org.apache.calcite.sql.SqlKind;
import org.apache.calcite.sql.SqlOperator;
import org.apache.calcite.sql.fun.SqlStdOperatorTable;
import org.apache.calcite.sql.type.SqlTypeFamily;
import org.apache.calcite.sql.type.SqlTypeName;

/**
 * Makes trailing spaces count when MySQL or MariaDB compares two strings, as in Calcite. A PAD SPACE
 * collation (every MariaDB default, MySQL's {@code utf8mb4_bin} and its pre-8.0 collations) compares
 * strings as if the shorter were padded with spaces, so {@code v = 'abc'} also holds for {@code 'abc
 * '}. A comparison of two character values is written with their lengths as a tie-break: {@code a =
 * b AND CHAR_LENGTH(a) = CHAR_LENGTH(b)}, {@code a <> b OR CHAR_LENGTH(a) <> CHAR_LENGTH(b)}, {@code
 * a < b OR (a = b AND CHAR_LENGTH(a) < CHAR_LENGTH(b))} (the shorter of two strings equal but for
 * trailing spaces sorts first in Calcite) and so on; an IN list or range over strings is expanded
 * into comparisons first. On a NO PAD collation (MySQL 8's {@code utf8mb4_0900_*} defaults) the
 * tie-break never changes the result. {@code LIKE} does not pad on either. Not covered: two strings
 * that differ only by trailing characters that sort below a space ({@code 'abc'} and {@code
 * 'abc\t'}) still order as padded; grouping, {@code DISTINCT}, {@code UNION} and joins evaluated by
 * MySQL use the collation's equality.
 */
final class PadSpaceComparison {

    private static final RexBuilder REX = new RexBuilder(new JavaTypeFactoryImpl());

    private PadSpaceComparison() {}

    /** {@code rex} with trailing spaces counted, when it compares two strings; else {@code rex}. */
    static RexNode prepare(RexNode rex) {
        if (rex.getClass() != RexCall.class) return rex;
        RexCall call = (RexCall) rex;
        if (call.getKind() == SqlKind.SEARCH) {
            return isString(call.getOperands().get(0)) ? RexUtil.expandSearch(REX, null, call) : rex;
        }
        if (call.getOperands().size() != 2) return rex;
        RexNode a = call.getOperands().get(0);
        RexNode b = call.getOperands().get(1);
        if (!isString(a) || !isString(b)) return rex;
        return switch (call.getKind()) {
            case EQUALS -> and(same(call, SqlStdOperatorTable.EQUALS, a, b), lengths(SqlStdOperatorTable.EQUALS, a, b));
            case NOT_EQUALS ->
                or(same(call, SqlStdOperatorTable.NOT_EQUALS, a, b), lengths(SqlStdOperatorTable.NOT_EQUALS, a, b));
            case LESS_THAN -> ordered(call, SqlStdOperatorTable.LESS_THAN, SqlStdOperatorTable.LESS_THAN, a, b);
            case LESS_THAN_OR_EQUAL ->
                ordered(call, SqlStdOperatorTable.LESS_THAN, SqlStdOperatorTable.LESS_THAN_OR_EQUAL, a, b);
            case GREATER_THAN ->
                ordered(call, SqlStdOperatorTable.GREATER_THAN, SqlStdOperatorTable.GREATER_THAN, a, b);
            case GREATER_THAN_OR_EQUAL ->
                ordered(call, SqlStdOperatorTable.GREATER_THAN, SqlStdOperatorTable.GREATER_THAN_OR_EQUAL, a, b);
            case IS_NOT_DISTINCT_FROM ->
                and(same(call, call.getOperator(), a, b), or(isNull(a), lengths(SqlStdOperatorTable.EQUALS, a, b)));
            case IS_DISTINCT_FROM ->
                or(
                        same(call, call.getOperator(), a, b),
                        and(
                                REX.makeCall(SqlStdOperatorTable.IS_NOT_NULL, a),
                                lengths(SqlStdOperatorTable.NOT_EQUALS, a, b)));
            default -> rex;
        };
    }

    /** {@code a strict b OR (a = b AND CHAR_LENGTH(a) inclusive CHAR_LENGTH(b))}. */
    private static RexNode ordered(RexCall call, SqlOperator strict, SqlOperator byLength, RexNode a, RexNode b) {
        return or(same(call, strict, a, b), and(same(call, SqlStdOperatorTable.EQUALS, a, b), lengths(byLength, a, b)));
    }

    /** {@code a op b} as the collation compares them; not rewritten again. */
    private static RexNode same(RexCall call, SqlOperator op, RexNode a, RexNode b) {
        return new Collated(call.getType(), op, List.of(a, b));
    }

    private static RexNode lengths(SqlOperator op, RexNode a, RexNode b) {
        return REX.makeCall(
                op, REX.makeCall(SqlStdOperatorTable.CHAR_LENGTH, a), REX.makeCall(SqlStdOperatorTable.CHAR_LENGTH, b));
    }

    private static RexNode isNull(RexNode a) {
        return REX.makeCall(SqlStdOperatorTable.IS_NULL, a);
    }

    private static RexNode and(RexNode x, RexNode y) {
        return REX.makeCall(SqlStdOperatorTable.AND, x, y);
    }

    private static RexNode or(RexNode x, RexNode y) {
        return REX.makeCall(SqlStdOperatorTable.OR, x, y);
    }

    private static boolean isString(RexNode node) {
        RelDataType type = node.getType();
        return SqlTypeFamily.CHARACTER.contains(type) && type.getSqlTypeName() != SqlTypeName.ANY;
    }

    /** A comparison already written with the tie-break around it. */
    private static final class Collated extends RexCall {
        Collated(RelDataType type, SqlOperator op, List<RexNode> operands) {
            super(type, op, operands);
        }
    }
}
