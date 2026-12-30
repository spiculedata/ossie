/*
 *   Copyright 2026 Spicule Ltd
 *   Apache License, Version 2.0.
 */
package bi.saiku.ossie.sql.internal;

import org.apache.calcite.rex.RexNode;
import org.apache.calcite.sql.SqlCall;
import org.apache.calcite.sql.SqlKind;
import org.apache.calcite.sql.SqlNode;
import org.apache.calcite.sql.SqlWriter;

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
 *       and DOUBLE operands alike, and a NULL operand gives NULL. MySQL returns NULL and DuckDB NULL
 *       or infinity, so on those two a division is guarded ({@link DivisionGuard}).
 *   <li>Integer division is used only for Calcite's signed integer types: MySQL's {@code DIV} rejects
 *       an unsigned dividend with a negative quotient, so an unsigned operand keeps {@code /}.
 * </ul>
 */
final class ArithmeticUnparse {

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

    private ArithmeticUnparse() {}

    /**
     * For a dialect's {@code prepareUnparse}: on MySQL and DuckDB, a division becomes a guarded or
     * integer division and an AND or OR tests its dividing operands last ({@link
     * DivisionGuard#prepare}); on H2, MOD keeps the fraction of its dividend ({@link
     * DivisionGuard#h2Modulo}); anything else is returned as is.
     */
    static RexNode prepare(RexNode rex, Style style) {
        if (style == Style.DUCKDB) return DivisionGuard.prepare(DuckDbDecimalCasts.rounded(rex), false);
        if (style.dividesExactly()) return DivisionGuard.prepare(rex, style == Style.MYSQL);
        return style == Style.H2 ? DivisionGuard.h2Modulo(rex) : rex;
    }

    /**
     * For a dialect's {@code unparseCall}: writes {@code call} and returns true if it is an XOR, or on
     * MySQL and DuckDB an unguarded division; otherwise writes nothing and returns false.
     */
    static boolean unparse(SqlWriter writer, SqlCall call, int leftPrec, int rightPrec, Style style) {
        if (call.getKind() == SqlKind.BITXOR && call.operandCount() == 2) {
            xor(writer, call, style);
            return true;
        }
        if (!style.dividesExactly()) return false;
        return DivisionGuard.unparseUnprepared(writer, call, leftPrec, rightPrec, style == Style.MYSQL);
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

    private static void parenthesized(SqlWriter writer, SqlNode operand) {
        DivisionGuard.parenthesized(writer, operand);
    }
}
