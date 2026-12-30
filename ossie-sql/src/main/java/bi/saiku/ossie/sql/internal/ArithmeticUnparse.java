/*
 *   Copyright 2026 Spicule Ltd
 *   Apache License, Version 2.0.
 */
package bi.saiku.ossie.sql.internal;

import java.math.BigDecimal;
import org.apache.calcite.rex.RexCall;
import org.apache.calcite.rex.RexNode;
import org.apache.calcite.sql.SqlBinaryOperator;
import org.apache.calcite.sql.SqlCall;
import org.apache.calcite.sql.SqlKind;
import org.apache.calcite.sql.SqlNode;
import org.apache.calcite.sql.SqlNumericLiteral;
import org.apache.calcite.sql.SqlOperator;
import org.apache.calcite.sql.SqlSpecialOperator;
import org.apache.calcite.sql.SqlWriter;
import org.apache.calcite.sql.parser.SqlParserPos;
import org.apache.calcite.sql.type.InferTypes;
import org.apache.calcite.sql.type.OperandTypes;
import org.apache.calcite.sql.type.ReturnTypes;
import org.apache.calcite.sql.type.SqlTypeUtil;

/**
 * Writes Calcite's arithmetic operators so that each warehouse computes Calcite's value, or fails
 * where Calcite's value does not exist. The Ossie specification does not define {@code ^}, integer
 * division outside OSSIE_SQL_2026 or division by zero, so Calcite's (standard SQL's) semantics
 * apply.
 *
 * <ul>
 *   <li>{@code ^} is bitwise XOR in Calcite, with the precedence of {@code +} and left
 *       associativity. PostgreSQL and DuckDB read {@code ^} as POWER, H2 has no {@code ^}, and
 *       MySQL's {@code ^} binds tighter than {@code +} and returns an unsigned 64-bit value
 *       ({@code -7 ^ 2} is 18446744073709551611). It is written as {@code (a # b)} on PostgreSQL,
 *       {@code xor(a, b)} on DuckDB, {@code BITXOR(a, b)} on H2 and {@code CAST((a) ^ (b) AS
 *       SIGNED)} on MySQL, operands in parentheses, so no warehouse precedence applies.
 *   <li>Integer divided by integer truncates toward zero in Calcite ({@code -7 / 2} is -3). MySQL
 *       and DuckDB divide exactly, so a nested quotient such as {@code (i / j) * 2} or {@code i / j =
 *       -3} came out wrong; such a division ({@link #prepare}, where operand types are known) is
 *       written with MySQL's {@code DIV} or DuckDB's {@code //}, both of which truncate toward zero.
 *       OSSIE_SQL_2026 expressions (0.3 documents) never reach here with an integer division: they
 *       are rewritten to true division first.
 *   <li>Division by zero is an error in standard SQL and on PostgreSQL and H2, for integer, DECIMAL
 *       and DOUBLE operands alike. MySQL returns NULL and DuckDB NULL or infinity, so on those two
 *       the divisor {@code b} of every division {@code a / b} is written as {@code CASE WHEN (b) = 0
 *       AND (a) IS NOT NULL THEN <error> ELSE (b) END}, unless it is a non-zero numeric literal (a
 *       NULL dividend gives NULL, as in standard SQL; this matters for the NULL measures of a
 *       wide-table query). The error expression is typed NULL,
 *       so the divisor keeps its type, and it is evaluated only for a row whose divisor is zero and dividend not NULL: on
 *       DuckDB {@code error('Division by zero')}; on MySQL an out-of-range BIGINT UNSIGNED sum whose
 *       message quotes {@code 'Division by zero'} (MySQL has no function that raises an error in a
 *       query). A NULL divisor still gives NULL; {@code NULLIF(b, 0)} still gives NULL on purpose.
 * </ul>
 */
final class ArithmeticUnparse {

    /** Text every division-by-zero error raised by a guard contains. */
    static final String DIVISION_BY_ZERO = "Division by zero";

    /** How a warehouse writes the operators. */
    enum Style {
        POSTGRES,
        DUCKDB,
        H2,
        MYSQL;

        private boolean dividesExactly() {
            return this == DUCKDB || this == MYSQL;
        }
    }

    /** MySQL's integer division, which truncates toward zero. */
    static final SqlBinaryOperator MYSQL_DIV = integerDivision("DIV");

    /** DuckDB's integer division, which truncates toward zero. */
    static final SqlBinaryOperator DUCKDB_DIV = integerDivision("//");

    private static final SqlSpecialOperator MYSQL_ZERO_GUARD =
            zeroGuard("IF(~0 + ('" + DIVISION_BY_ZERO + "' IS NOT NULL) > 0, NULL, NULL)");

    private static final SqlSpecialOperator DUCKDB_ZERO_GUARD = zeroGuard("error('" + DIVISION_BY_ZERO + "')");

    private ArithmeticUnparse() {}

    /**
     * For a dialect's {@code prepareUnparse}: an integer-by-integer division becomes {@link
     * #MYSQL_DIV} or {@link #DUCKDB_DIV} on those warehouses; anything else is returned as is.
     */
    static RexNode prepare(RexNode rex, Style style) {
        if (!style.dividesExactly() || !(rex instanceof RexCall call) || call.getKind() != SqlKind.DIVIDE) return rex;
        if (call.getOperands().size() != 2) return rex;
        if (!SqlTypeUtil.isIntType(call.getOperands().get(0).getType())) return rex;
        if (!SqlTypeUtil.isIntType(call.getOperands().get(1).getType())) return rex;
        return new IntegerDivisionCall(call, style == Style.MYSQL ? MYSQL_DIV : DUCKDB_DIV);
    }

    /**
     * For a dialect's {@code unparseCall}: writes {@code call} and returns true if it is an XOR or a
     * division this class writes for {@code style}; otherwise writes nothing and returns false.
     */
    static boolean unparse(SqlWriter writer, SqlCall call, int leftPrec, int rightPrec, Style style) {
        if (call.getKind() == SqlKind.BITXOR && call.operandCount() == 2) {
            xor(writer, call, style);
            return true;
        }
        if (style.dividesExactly() && isDivision(call) && needsGuard(call.operand(1))) {
            SqlSpecialOperator guard = style == Style.MYSQL ? MYSQL_ZERO_GUARD : DUCKDB_ZERO_GUARD;
            SqlParserPos pos = call.getParserPosition();
            SqlNode dividend = call.operand(0);
            SqlNode divisor = call.operand(1);
            SqlNode guarded = guard.createCall(pos, dividend, divisor);
            call.getOperator().createCall(pos, dividend, guarded).unparse(writer, leftPrec, rightPrec);
            return true;
        }
        return false;
    }

    private static boolean isDivision(SqlCall call) {
        SqlOperator op = call.getOperator();
        return call.operandCount() == 2 && (call.getKind() == SqlKind.DIVIDE || op == MYSQL_DIV || op == DUCKDB_DIV);
    }

    /** False for a divisor that is already guarded or a non-zero numeric literal. */
    private static boolean needsGuard(SqlNode divisor) {
        if (divisor instanceof SqlCall c
                && (c.getOperator() == MYSQL_ZERO_GUARD || c.getOperator() == DUCKDB_ZERO_GUARD)) return false;
        return !(divisor instanceof SqlNumericLiteral lit
                && lit.getValueAs(BigDecimal.class).signum() != 0);
    }

    private static void xor(SqlWriter writer, SqlCall call, Style style) {
        switch (style) {
            case POSTGRES -> {
                SqlWriter.Frame frame = writer.startList("(", ")");
                parenthesized(writer, call.operand(0));
                writer.sep("#");
                parenthesized(writer, call.operand(1));
                writer.endList(frame);
            }
            case MYSQL -> {
                SqlWriter.Frame frame = writer.startFunCall("CAST");
                parenthesized(writer, call.operand(0));
                writer.sep("^");
                parenthesized(writer, call.operand(1));
                writer.keyword("AS SIGNED");
                writer.endFunCall(frame);
            }
            case DUCKDB -> function(writer, "xor", call);
            case H2 -> function(writer, "BITXOR", call);
        }
    }

    private static void function(SqlWriter writer, String name, SqlCall call) {
        SqlWriter.Frame frame = writer.startFunCall(name);
        call.operand(0).unparse(writer, 0, 0);
        writer.sep(",", true);
        call.operand(1).unparse(writer, 0, 0);
        writer.endFunCall(frame);
    }

    /** Writes {@code operand} in parentheses, so no warehouse precedence splits it. */
    private static void parenthesized(SqlWriter writer, SqlNode operand) {
        SqlWriter.Frame frame = writer.startList("(", ")");
        operand.unparse(writer, 0, 0);
        writer.endList(frame);
    }

    private static SqlBinaryOperator integerDivision(String name) {
        return new SqlBinaryOperator(
                name,
                SqlKind.OTHER,
                60,
                true,
                ReturnTypes.ARG0_NULLABLE,
                InferTypes.FIRST_KNOWN,
                OperandTypes.EXACT_NUMERIC_EXACT_NUMERIC);
    }

    /**
     * {@code CASE WHEN (b) = 0 AND (a) IS NOT NULL THEN <error> ELSE (b) END} for the operands {@code
     * a} (the dividend) and {@code b} (the divisor): a NULL dividend makes the quotient NULL, without
     * an error, as in standard SQL.
     */
    private static SqlSpecialOperator zeroGuard(String error) {
        return new SqlSpecialOperator("ZERO_GUARD", SqlKind.OTHER, 100) {
            @Override
            public void unparse(SqlWriter writer, SqlCall call, int leftPrec, int rightPrec) {
                SqlWriter.Frame frame = writer.startList("", "");
                writer.keyword("CASE WHEN");
                parenthesized(writer, call.operand(1));
                writer.sep("=");
                writer.literal("0");
                writer.keyword("AND");
                parenthesized(writer, call.operand(0));
                writer.keyword("IS NOT NULL THEN");
                writer.literal(error);
                writer.keyword("ELSE");
                parenthesized(writer, call.operand(1));
                writer.keyword("END");
                writer.endList(frame);
            }
        };
    }

    /** A call of an integer-division operator with the type and operands of a DIVIDE call. */
    private static final class IntegerDivisionCall extends RexCall {
        IntegerDivisionCall(RexCall divide, SqlOperator operator) {
            super(divide.getType(), operator, divide.getOperands());
        }
    }
}
