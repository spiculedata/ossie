/*
 *   Copyright 2026 Spicule Ltd
 *   Apache License, Version 2.0.
 */
package bi.saiku.ossie.sql.internal;

import static bi.saiku.ossie.sql.internal.NumericUnparse.approx;
import static bi.saiku.ossie.sql.internal.NumericUnparse.call;
import static bi.saiku.ossie.sql.internal.NumericUnparse.cast;
import static bi.saiku.ossie.sql.internal.NumericUnparse.decimal;
import static bi.saiku.ossie.sql.internal.NumericUnparse.exact;

import java.util.ArrayList;
import java.util.List;
import org.apache.calcite.sql.SqlBinaryOperator;
import org.apache.calcite.sql.SqlCall;
import org.apache.calcite.sql.SqlKind;
import org.apache.calcite.sql.SqlNode;
import org.apache.calcite.sql.SqlNodeList;
import org.apache.calcite.sql.SqlSpecialOperator;
import org.apache.calcite.sql.SqlWriter;
import org.apache.calcite.sql.fun.SqlStdOperatorTable;
import org.apache.calcite.sql.parser.SqlParserPos;
import org.apache.calcite.sql.type.ReturnTypes;

/**
 * {@code ROUND(x, d)} of a DOUBLE on MySQL and MariaDB, as Calcite computes it (the shortest
 * decimal form rounded half away from zero). MySQL's {@code CAST(x AS DECIMAL(65, 30))} reads the
 * shortest form exactly from 1e-13 (at most 17 significant digits end by the 30th place) to 1e35,
 * and its {@code ROUND} of a DECIMAL breaks ties half away from zero. Outside that range:
 *
 * <ul>
 *   <li>A DOUBLE's shortest form has at most 17 significant digits, so from {@code 10^(16 - d)}
 *       its last digit is at or above the {@code d}-th place, and {@code ROUND} returns it
 *       unchanged.
 *   <li>Below 1e-13 a DOUBLE rounds to zero at up to 12 places; at more, its digits may lie past
 *       the 30th place, and the {@code ROUND} fails with an error that says so.
 *   <li>MySQL's cast clamps values from 1e35 to 99999…: the result is multiplied and divided by
 *       2^908, exact for every smaller result, which overflows DOUBLE (an error) from about 8.3e34.
 * </ul>
 *
 * <p>When {@code x} (and places that are not a constant) is a column or a literal, it is written
 * several times, so the ranges above can be tested: {@link #simple}. Otherwise {@code x} is written
 * once and the ranges cannot be told apart, so {@link #compound} uses the DECIMAL alone, with the
 * overflow check, and fails at more than 12 places.
 */
final class MySqlRound {

    private static final SqlParserPos POS = SqlParserPos.ZERO;

    private static final int PRECISION = 65;

    private static final int SCALE = 30;

    /** Most places the DECIMAL rounds every DOUBLE it holds to exactly. */
    static final int MAX_PLACES = 12;

    private static final int INTEGER_DIGITS = 16;

    private static final String EXACT_FROM = "1E-13";

    /**
     * 2^908 times any value MySQL's DECIMAL(65, 30) clamps (about 1e35) overflows DOUBLE, an error,
     * while the multiplication and division by it are exact for every smaller result.
     */
    private static final String OVERFLOW_POWER = "908";

    private static final String TOO_MANY_PLACES = "ROUND of a DOUBLE to more than " + MAX_PLACES
            + " decimal places cannot be computed exactly on MySQL; round a DECIMAL instead";

    private static final String TINY = "ROUND of a DOUBLE below 1E-13 to more than " + MAX_PLACES
            + " decimal places cannot be computed exactly on MySQL; round a DECIMAL instead";

    /**
     * MySQL's {@code /}, as the overflow check divides by a power of two it has just multiplied by:
     * not a DIVIDE, so no rewrite of divisions (a division-by-zero guard) applies to it.
     */
    private static final SqlBinaryOperator OVERFLOW_CHECK_DIVIDE =
            new SqlBinaryOperator("/", SqlKind.OTHER, 60, true, ReturnTypes.ARG0, null, null);

    private MySqlRound() {}

    /** {@code x} and its places (null for none, or an Integer constant, or a node) written as needed. */
    static SqlNode simple(SqlNode x, Integer constant, SqlNode places) {
        SqlNode abs = call(SqlStdOperatorTable.ABS, x);
        List<SqlNode> when = new ArrayList<>();
        List<SqlNode> then = new ArrayList<>();
        if (places == null || constant != null) {
            int d = constant == null ? 0 : constant;
            when.add(atLeast(abs, "1E" + (INTEGER_DIGITS - d)));
            then.add(x);
            if (d > MAX_PLACES) {
                when.add(tiny(x, abs));
                then.add(error(TINY, x));
            }
            SqlNode at = places == null ? null : exact(Integer.toString(Math.min(d, SCALE)));
            return cases(when, then, d < 0 ? checked(x, at) : rounded(x, at));
        }
        SqlNode unchangedFrom = call(
                SqlStdOperatorTable.POWER,
                exact("10"),
                DuckDbRound.cappedExponent(
                        call(SqlStdOperatorTable.MINUS, exact(Integer.toString(INTEGER_DIGITS)), places)));
        when.add(atLeast(abs, unchangedFrom));
        then.add(x);
        when.add(call(SqlStdOperatorTable.AND, atLeast(places, exact(Integer.toString(MAX_PLACES + 1))), tiny(x, abs)));
        then.add(error(TINY, x));
        return cases(when, then, checked(x, places));
    }

    /** {@code x} written once: the DECIMAL with the overflow check, an error past 12 places. */
    static SqlNode compound(SqlNode x, Integer constant, SqlNode places) {
        if (places == null) return checked(x, null);
        if (constant != null) return constant > MAX_PLACES ? error(TOO_MANY_PLACES, x) : checked(x, places);
        SqlNode tooMany = call(SqlStdOperatorTable.GREATER_THAN, places, exact(Integer.toString(MAX_PLACES)));
        return NumericUnparse.caseWhen(tooMany, error(TOO_MANY_PLACES, places), checked(x, places));
    }

    /** {@code x <> 0 AND ABS(x) < 1e-13}. */
    private static SqlNode tiny(SqlNode x, SqlNode abs) {
        return call(
                SqlStdOperatorTable.AND,
                call(SqlStdOperatorTable.NOT_EQUALS, x, exact("0")),
                call(SqlStdOperatorTable.LESS_THAN, abs, approx(EXACT_FROM)));
    }

    /** {@code ROUND(CAST(x AS DECIMAL(65, 30))[, d])}. */
    private static SqlNode rounded(SqlNode x, SqlNode places) {
        SqlNode decimal = cast(x, decimal(PRECISION, SCALE));
        return places == null
                ? call(SqlStdOperatorTable.ROUND, decimal)
                : call(SqlStdOperatorTable.ROUND, decimal, places);
    }

    /** {@link #rounded} {@code * POWER(2, 908) / POWER(2, 908)}: an error where the cast clamped. */
    private static SqlNode checked(SqlNode x, SqlNode places) {
        SqlNode power = call(SqlStdOperatorTable.POWER, exact("2"), exact(OVERFLOW_POWER));
        return call(OVERFLOW_CHECK_DIVIDE, call(SqlStdOperatorTable.MULTIPLY, rounded(x, places), power), power);
    }

    private static SqlNode atLeast(SqlNode value, String from) {
        return call(SqlStdOperatorTable.GREATER_THAN_OR_EQUAL, value, approx(from));
    }

    private static SqlNode atLeast(SqlNode value, SqlNode from) {
        return call(SqlStdOperatorTable.GREATER_THAN_OR_EQUAL, value, from);
    }

    private static SqlNode cases(List<SqlNode> when, List<SqlNode> then, SqlNode otherwise) {
        return SqlStdOperatorTable.CASE.createCall(
                null, POS, null, SqlNodeList.of(POS, when), SqlNodeList.of(POS, then), otherwise);
    }

    /**
     * Fails where it is evaluated, with {@code message}, unless {@code operand} is NULL: MySQL and
     * MariaDB have no function that raises an error, and {@code ~0 + CHAR_LENGTH(CONCAT('…', x))}
     * overflows BIGINT UNSIGNED with a message that quotes the text (and is NULL for a NULL x).
     */
    private static SqlNode error(String message, SqlNode operand) {
        return new SqlSpecialOperator("OSSIE_ERROR", SqlKind.OTHER_FUNCTION, 100) {
            @Override
            public void unparse(SqlWriter writer, SqlCall call, int leftPrec, int rightPrec) {
                writer.print("IF(~0 + CHAR_LENGTH(CONCAT('" + message.replace("'", "''") + "', ");
                call.operand(0).unparse(writer, 0, 0);
                writer.print(")) > 0, NULL, NULL)");
                writer.setNeedWhitespace(true);
            }
        }.createCall(POS, operand);
    }
}
