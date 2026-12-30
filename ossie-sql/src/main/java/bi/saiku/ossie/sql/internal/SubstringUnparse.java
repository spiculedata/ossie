/*
 *   Copyright 2026 Spicule Ltd
 *   Apache License, Version 2.0.
 */
package bi.saiku.ossie.sql.internal;

import bi.saiku.ossie.sql.OssieSql2026Rewriter.TargetEngine;
import java.math.BigDecimal;
import org.apache.calcite.sql.SqlCall;
import org.apache.calcite.sql.SqlLiteral;
import org.apache.calcite.sql.SqlNode;
import org.apache.calcite.sql.SqlNodeList;
import org.apache.calcite.sql.SqlNumericLiteral;
import org.apache.calcite.sql.SqlWriter;
import org.apache.calcite.sql.fun.SqlCase;
import org.apache.calcite.sql.fun.SqlStdOperatorTable;
import org.apache.calcite.sql.parser.SqlParserPos;
import org.checkerframework.checker.nullness.qual.Nullable;

/**
 * Writes {@code SUBSTRING(s FROM start [FOR length])} so that MySQL, H2 and DuckDB give Calcite's
 * (standard SQL) result, which Postgres gives natively.
 *
 * <p>In standard SQL the result is the characters of {@code s} at positions {@code start} to {@code
 * start + length - 1} that exist: a start of zero or less shortens the result rather than counting
 * from the end of the string ({@code SUBSTRING('abc' FROM 0 FOR 2)} is {@code 'a'}, {@code FROM -1
 * FOR 2} is {@code ''}, {@code FROM -1} is {@code 'abc'}), and a negative length is an error. MySQL,
 * H2 and DuckDB count a negative start from the end of the string, MySQL returns {@code ''} for a
 * start of 0 and H2 treats it as 1, and all three return a value for a negative length.
 *
 * <p>The call is written with the start raised to 1 and the length shortened to match, {@code
 * SUBSTRING(s FROM CASE WHEN start < 1 THEN 1 ELSE start END FOR CASE WHEN length < 0 THEN <error>
 * WHEN start < 1 THEN <max(start + length - 1, 0)> ELSE length END)}, folded where start or length
 * is an integer literal; the error is a {@link WarehouseError}. A call whose start is a literal of
 * at least 1 and whose length is absent or a non-negative literal is written unchanged. A NULL start
 * or length still gives NULL.
 *
 * <p>On H2 the length is also shortened so that start + length does not exceed 2147483647: beyond
 * that H2 returns '' ({@code SUBSTRING('abc' FROM 2 FOR 2147483647)} is 'bc' in Calcite).
 */
final class SubstringUnparse {

    private static final SqlParserPos POS = SqlParserPos.ZERO;

    /** Largest start + length H2 handles; beyond it H2's SUBSTRING returns ''. */
    private static final BigDecimal H2_LIMIT = BigDecimal.valueOf(Integer.MAX_VALUE);

    /** Calcite's message for a negative length. */
    static final String NEGATIVE_LENGTH = "Substring error: negative substring length not allowed: ";

    private SubstringUnparse() {}

    /**
     * Writes {@code call} with standard start and length semantics when it is a {@code SUBSTRING}
     * that needs it on {@code engine} (MySQL, H2 or DuckDB).
     *
     * @return whether {@code call} was written; when false the caller writes it as usual
     */
    static boolean write(SqlWriter writer, SqlCall call, int leftPrec, int rightPrec, TargetEngine engine) {
        if (call.getOperator() != SqlStdOperatorTable.SUBSTRING) return false;
        if (call.operandCount() < 2 || call.operandCount() > 3) return false;
        SqlNode start = call.operand(1);
        SqlNode length = call.operandCount() == 3 ? call.operand(2) : null;
        BigDecimal startValue = integerValue(start);
        BigDecimal lengthValue = length == null ? null : integerValue(length);
        boolean startIsSafe = startValue != null && startValue.signum() > 0;
        boolean lengthIsSafe = length == null || (lengthValue != null && lengthValue.signum() >= 0);
        if (startIsSafe && lengthIsSafe && fitsH2(startValue, lengthValue, length, engine)) return false;

        SqlNode newStart =
                startValue != null ? literal(startValue.max(BigDecimal.ONE)) : whenBelowOne(start, one(), start);
        SqlCall rewritten;
        if (length == null) {
            rewritten = SqlStdOperatorTable.SUBSTRING.createCall(POS, call.operand(0), newStart);
        } else {
            SqlNode newLength = newLength(start, startValue, length, lengthValue, engine);
            if (engine == TargetEngine.H2) newLength = clampForH2(newStart, newLength);
            rewritten = SqlStdOperatorTable.SUBSTRING.createCall(POS, call.operand(0), newStart, newLength);
        }
        SqlStdOperatorTable.SUBSTRING.unparse(writer, rewritten, leftPrec, rightPrec);
        return true;
    }

    /** Whether H2 gives the standard result for these operands: start + length within the INTEGER range. */
    private static boolean fitsH2(
            @Nullable BigDecimal startValue,
            @Nullable BigDecimal lengthValue,
            @Nullable SqlNode length,
            TargetEngine engine) {
        if (engine != TargetEngine.H2 || length == null) return true;
        return startValue != null
                && lengthValue != null
                && startValue.add(lengthValue).compareTo(H2_LIMIT) <= 0;
    }

    /**
     * {@code length} shortened so that {@code start + length} is at most 2147483647, which H2 needs
     * (beyond it H2 returns ''): {@code CASE WHEN start > 2147483647 THEN 0 WHEN length > 2147483647
     * - start THEN 2147483647 - start ELSE length END}, folded where {@code start} or both are
     * literals. {@code start} is at least 1, so no character is lost: a string has fewer than 2^31
     * characters.
     */
    private static SqlNode clampForH2(SqlNode start, SqlNode length) {
        BigDecimal startValue = integerValue(start);
        BigDecimal lengthValue = integerValue(length);
        if (startValue != null) {
            BigDecimal room = H2_LIMIT.subtract(startValue).max(BigDecimal.ZERO);
            if (lengthValue != null) return literal(lengthValue.min(room));
            return caseWhen(greaterThan(length, literal(room)), literal(room), length);
        }
        SqlNode room = SqlStdOperatorTable.MINUS.createCall(POS, literal(H2_LIMIT), start);
        return new SqlCase(
                POS,
                null,
                SqlNodeList.of(greaterThan(start, literal(H2_LIMIT)), greaterThan(length, room)),
                SqlNodeList.of(literal(BigDecimal.ZERO), room),
                length);
    }

    /** The length once the start is raised to 1: {@code length} less the positions before 1. */
    private static SqlNode newLength(
            SqlNode start,
            @Nullable BigDecimal startValue,
            SqlNode length,
            @Nullable BigDecimal lengthValue,
            TargetEngine engine) {
        SqlNode shortened;
        if (startValue != null && startValue.signum() > 0) {
            shortened = length;
        } else if (startValue != null && lengthValue != null) {
            shortened =
                    literal(startValue.add(lengthValue).subtract(BigDecimal.ONE).max(BigDecimal.ZERO));
        } else {
            SqlNode end = SqlStdOperatorTable.MINUS.createCall(
                    POS, SqlStdOperatorTable.PLUS.createCall(POS, start, length), one());
            SqlNode clamped = caseWhen(lessThan(end, literal(BigDecimal.ZERO)), literal(BigDecimal.ZERO), end);
            shortened = startValue != null ? clamped : whenBelowOne(start, clamped, length);
        }
        if (lengthValue != null && lengthValue.signum() >= 0) return shortened;
        SqlNode error = WarehouseError.call(engine, NEGATIVE_LENGTH, length);
        return caseWhen(lessThan(length, literal(BigDecimal.ZERO)), error, shortened);
    }

    /** {@code CASE WHEN start < 1 THEN below ELSE otherwise END}. */
    private static SqlNode whenBelowOne(SqlNode start, SqlNode below, SqlNode otherwise) {
        return caseWhen(lessThan(start, one()), below, otherwise);
    }

    private static SqlNode caseWhen(SqlNode condition, SqlNode then, SqlNode otherwise) {
        return new SqlCase(POS, null, SqlNodeList.of(condition), SqlNodeList.of(then), otherwise);
    }

    private static SqlNode greaterThan(SqlNode left, SqlNode right) {
        return SqlStdOperatorTable.GREATER_THAN.createCall(POS, left, right);
    }

    private static SqlNode lessThan(SqlNode left, SqlNode right) {
        return SqlStdOperatorTable.LESS_THAN.createCall(POS, left, right);
    }

    private static SqlNode one() {
        return literal(BigDecimal.ONE);
    }

    private static SqlNode literal(BigDecimal value) {
        return SqlLiteral.createExactNumeric(value.toPlainString(), POS);
    }

    /** The value of an integer literal (a negated one included), or null for any other operand. */
    private static @Nullable BigDecimal integerValue(SqlNode node) {
        if (node instanceof SqlNumericLiteral literal && literal.isExact()) {
            BigDecimal value = literal.getValueAs(BigDecimal.class);
            return value.stripTrailingZeros().scale() <= 0 ? value : null;
        }
        if (node instanceof SqlCall call
                && call.getOperator() == SqlStdOperatorTable.UNARY_MINUS
                && integerValue(call.operand(0)) instanceof BigDecimal negated) {
            return negated.negate();
        }
        return null;
    }
}
