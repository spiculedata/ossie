/*
 *   Copyright 2026 Spicule Ltd
 *   Apache License, Version 2.0.
 */
package bi.saiku.ossie.sql.internal;

import static bi.saiku.ossie.sql.internal.NumericUnparse.approx;
import static bi.saiku.ossie.sql.internal.NumericUnparse.call;
import static bi.saiku.ossie.sql.internal.NumericUnparse.cast;
import static bi.saiku.ossie.sql.internal.NumericUnparse.decimal;
import static bi.saiku.ossie.sql.internal.NumericUnparse.doubleType;
import static bi.saiku.ossie.sql.internal.NumericUnparse.duckDbError;
import static bi.saiku.ossie.sql.internal.NumericUnparse.exact;
import static bi.saiku.ossie.sql.internal.NumericUnparse.varchar;

import java.util.ArrayList;
import java.util.List;
import org.apache.calcite.sql.SqlCall;
import org.apache.calcite.sql.SqlIdentifier;
import org.apache.calcite.sql.SqlKind;
import org.apache.calcite.sql.SqlLiteral;
import org.apache.calcite.sql.SqlNode;
import org.apache.calcite.sql.SqlNodeList;
import org.apache.calcite.sql.SqlSpecialOperator;
import org.apache.calcite.sql.SqlWriter;
import org.apache.calcite.sql.fun.SqlStdOperatorTable;
import org.apache.calcite.sql.parser.SqlParserPos;

/**
 * {@code ROUND(x, d)} of a DOUBLE on DuckDB, as Calcite computes it: the shortest decimal form of
 * {@code x} ({@code BigDecimal.valueOf}) rounded half away from zero at {@code d} places, read back
 * as a DOUBLE. {@code x} is written once: a column or a literal as it is, anything else named in a
 * lambda ({@code list_transform([x], v -> ...)[1]}).
 *
 * <ul>
 *   <li>NULL gives NULL.
 *   <li>Fast path: DuckDB's own {@code ROUND} of a DOUBLE computes {@code round(x * 10^d) / 10^d}.
 *       With {@code t = |x| * 10^d} below 1e15 and at least {@code t * 1e-15} from a tie (far more
 *       than the error of {@code t} and than the distance between {@code x} and its shortest form),
 *       the integer {@code round(t)} is exact and the division is correctly rounded, so the result
 *       is Calcite's. Used for {@code |d| <= 22}, where {@code 10^d} is an exact DOUBLE. Zero is
 *       written as {@code 0.0}, not {@code -0.0}, as Calcite gives it.
 *   <li>Otherwise the shortest form ({@code CAST(x AS VARCHAR)}, at most 17 significant digits) is
 *       read into a DECIMAL that holds it exactly, chosen by magnitude, and rounded there: from
 *       1e17 every DOUBLE is an integer (unchanged at {@code d >= 0} places, or at {@code d < 0}
 *       places from {@code 10^(16 - d)}; DECIMAL(38, 0) otherwise), from 0.001 DECIMAL(38, 20),
 *       from 1e-20 DECIMAL(38, 37). A smaller value rounds to zero at fewer than 20 places.
 *   <li>Left as errors: below 1e-20 at 20 or more places, and from 1e38 at fewer than -21 places,
 *       where no DuckDB DECIMAL holds the digits.
 * </ul>
 *
 * <p>Places that are not a constant ({@link #withPlaces}) take the same paths; as DuckDB's {@code
 * ROUND} of a DECIMAL needs constant places, the slow paths choose the call by the places' value.
 */
final class DuckDbRound {

    private static final SqlParserPos POS = SqlParserPos.ZERO;

    private static final String VALUE = "ossie_v";

    private static final String PLACES = "ossie_p";

    private static final String DECIMAL_VALUE = "ossie_m";

    /** Largest {@code |d|} for which {@code 10^d} is an exact DOUBLE: the fast path's range. */
    private static final int MAX_EXACT_POWER = 22;

    /** {@code t = |x| * 10^d} below this has an exact integer part in a DOUBLE. */
    private static final String FAST_LIMIT = "1E15";

    /** The fast path's distance from a tie, relative to {@code t}. */
    private static final String TIE_MARGIN = "1E-15";

    private static final String LARGE_FROM = "1E17";

    private static final int LARGE_DIGITS = 16;

    private static final String MIDDLE_FROM = "1E-3";

    private static final int MIDDLE_SCALE = 20;

    /** At this many places or more a DOUBLE from 1e-3 is unchanged. */
    private static final int MIDDLE_EXACT_PLACES = 19;

    /** At fewer places than minus this a DOUBLE below 1e17 rounds to zero. */
    private static final int MIDDLE_ZERO_PLACES = 17;

    private static final String SMALL_FROM = "1E-20";

    private static final int SMALL_SCALE = 37;

    /** A DOUBLE below 1e-20 rounds to zero at fewer places than this. */
    private static final int TINY_MAX_PLACES = 20;

    /** Fewest places DECIMAL(38, 0) rounds a DOUBLE from 1e17 to. */
    private static final int LARGE_MIN_PLACES = -21;

    private static final int MAX_PRECISION = 38;

    /** Largest power of ten below DOUBLE's maximum. */
    private static final int MAX_EXPONENT = 308;

    private DuckDbRound() {}

    /** {@code ROUND(x, d)} for constant {@code d}; {@code simple} when {@code x} is a column or literal. */
    static SqlNode withConstantPlaces(SqlNode x, int d, boolean simple) {
        if (simple) return constantPlaces(x, d);
        return lambda(VALUE, x, constantPlaces(new SqlIdentifier(VALUE, POS), d));
    }

    /** {@code ROUND(x, p)} for places {@code p} that are not a constant. */
    static SqlNode withPlaces(SqlNode x, SqlNode p) {
        SqlNode v = new SqlIdentifier(VALUE, POS);
        SqlNode places = new SqlIdentifier(PLACES, POS);
        SqlNode body = variablePlaces(v, places);
        return lambda(PLACES, p, lambda(VALUE, x, body));
    }

    private static SqlNode constantPlaces(SqlNode v, int d) {
        SqlNode abs = call(SqlStdOperatorTable.ABS, v);
        List<SqlNode> when = new ArrayList<>();
        List<SqlNode> then = new ArrayList<>();
        when.add(call(SqlStdOperatorTable.IS_NULL, v));
        then.add(v);
        if (Math.abs(d) <= MAX_EXACT_POWER) {
            when.add(fastPathApplies(times(abs, approx("1E" + d))));
            then.add(withoutNegativeZero(call(SqlStdOperatorTable.ROUND, v, exact(Integer.toString(d)))));
        }
        if (d >= 0) {
            when.add(atLeast(abs, LARGE_FROM));
            then.add(v);
        } else {
            int unchangedFrom = LARGE_DIGITS - d;
            when.add(atLeast(abs, "1E" + unchangedFrom));
            then.add(v);
            if (d < LARGE_MIN_PLACES) {
                when.add(atLeast(abs, "1E" + MAX_PRECISION));
                then.add(call(duckDbError("ROUND of a DOUBLE from 1E38 to " + d + " places is not supported")));
            }
            when.add(atLeast(abs, LARGE_FROM));
            then.add(roundedAsDecimal(v, 0, d));
        }
        when.add(atLeast(abs, MIDDLE_FROM));
        then.add(
                d >= MIDDLE_EXACT_PLACES ? v : d < -MIDDLE_ZERO_PLACES ? zero() : roundedAsDecimal(v, MIDDLE_SCALE, d));
        when.add(atLeast(abs, SMALL_FROM));
        then.add(d >= SMALL_SCALE ? v : d < 0 ? zero() : roundedAsDecimal(v, SMALL_SCALE, d));
        SqlNode tiny = d < TINY_MAX_PLACES
                ? zero()
                : NumericUnparse.caseWhen(
                        call(SqlStdOperatorTable.EQUALS, v, exact("0")),
                        v,
                        call(duckDbError("ROUND of a DOUBLE below 1E-20 to " + d + " places is not supported")));
        return cases(when, then, tiny);
    }

    private static SqlNode variablePlaces(SqlNode v, SqlNode p) {
        SqlNode abs = call(SqlStdOperatorTable.ABS, v);
        List<SqlNode> when = new ArrayList<>();
        List<SqlNode> then = new ArrayList<>();
        when.add(call(
                SqlStdOperatorTable.OR, call(SqlStdOperatorTable.IS_NULL, v), call(SqlStdOperatorTable.IS_NULL, p)));
        then.add(cast(SqlLiteral.createNull(POS), doubleType()));
        SqlNode power = call(SqlStdOperatorTable.POWER, approx("10E0"), p);
        when.add(call(
                SqlStdOperatorTable.AND,
                call(
                        SqlStdOperatorTable.BETWEEN,
                        p,
                        exact(Integer.toString(-MAX_EXACT_POWER)),
                        exact(Integer.toString(MAX_EXACT_POWER))),
                fastPathApplies(times(abs, power))));
        then.add(withoutNegativeZero(call(SqlStdOperatorTable.ROUND, v, p)));
        // from 1e17: unchanged at p >= 0 places, or from 10^(16 - p); DECIMAL(38, 0) down to -21
        SqlNode unchanged = call(
                SqlStdOperatorTable.OR,
                atLeast(p, 0),
                call(
                        SqlStdOperatorTable.GREATER_THAN_OR_EQUAL,
                        abs,
                        call(
                                SqlStdOperatorTable.POWER,
                                approx("10E0"),
                                cappedExponent(
                                        call(SqlStdOperatorTable.MINUS, exact(Integer.toString(LARGE_DIGITS)), p)))));
        when.add(atLeast(abs, LARGE_FROM));
        then.add(NumericUnparse.caseWhen(
                unchanged,
                v,
                NumericUnparse.caseWhen(
                        atLeast(p, LARGE_MIN_PLACES),
                        byPlaces(v, p, 0, LARGE_MIN_PLACES, -1),
                        call(duckDbError("ROUND of a DOUBLE from 1E38 to fewer than " + LARGE_MIN_PLACES
                                + " places is not supported")))));
        when.add(atLeast(abs, MIDDLE_FROM));
        then.add(NumericUnparse.caseWhen(
                atLeast(p, MIDDLE_EXACT_PLACES),
                v,
                NumericUnparse.caseWhen(
                        atLeast(p, -MIDDLE_ZERO_PLACES),
                        byPlaces(v, p, MIDDLE_SCALE, -MIDDLE_ZERO_PLACES, MIDDLE_EXACT_PLACES - 1),
                        zero())));
        when.add(atLeast(abs, SMALL_FROM));
        then.add(NumericUnparse.caseWhen(
                atLeast(p, SMALL_SCALE),
                v,
                NumericUnparse.caseWhen(atLeast(p, 0), byPlaces(v, p, SMALL_SCALE, 0, SMALL_SCALE - 1), zero())));
        when.add(call(
                SqlStdOperatorTable.OR,
                call(SqlStdOperatorTable.LESS_THAN, p, exact(Integer.toString(TINY_MAX_PLACES))),
                call(SqlStdOperatorTable.EQUALS, v, exact("0"))));
        then.add(zero());
        return cases(
                when, then, call(duckDbError("ROUND of a DOUBLE below 1E-20 to 20 or more places is not supported")));
    }

    /**
     * {@code ROUND} of {@code v}'s shortest form as DECIMAL(38, scale) at {@code p} places, for
     * each {@code p} from {@code from} to {@code to}: the DECIMAL is named in a lambda and each
     * branch is a constant-places {@code ROUND}, cast to DOUBLE in the branch (a CASE of DECIMALs
     * would take the smallest scale).
     */
    private static SqlNode byPlaces(SqlNode v, SqlNode p, int scale, int from, int to) {
        SqlNode m = new SqlIdentifier(DECIMAL_VALUE, POS);
        List<SqlNode> when = new ArrayList<>();
        List<SqlNode> then = new ArrayList<>();
        for (int k = from; k <= to; k++) {
            when.add(call(SqlStdOperatorTable.EQUALS, p, exact(Integer.toString(k))));
            then.add(asDouble(call(SqlStdOperatorTable.ROUND, m, exact(Integer.toString(k)))));
        }
        SqlNode decimal = cast(cast(v, varchar()), decimal(MAX_PRECISION, scale));
        return lambda(DECIMAL_VALUE, decimal, cases(when, then, null));
    }

    /** {@code LEAST(e, 308)}: a power of ten that stays a finite DOUBLE. */
    static SqlNode cappedExponent(SqlNode e) {
        return call(org.apache.calcite.sql.fun.SqlLibraryOperators.LEAST, e, exact(Integer.toString(MAX_EXPONENT)));
    }

    /** {@code t < 1e15 AND ABS(t - FLOOR(t) - 0.5) > t * 1e-15}. */
    private static SqlNode fastPathApplies(SqlNode t) {
        SqlNode fraction = call(SqlStdOperatorTable.MINUS, t, call(SqlStdOperatorTable.FLOOR, t));
        SqlNode fromTie = call(SqlStdOperatorTable.ABS, call(SqlStdOperatorTable.MINUS, fraction, exact("0.5")));
        return call(
                SqlStdOperatorTable.AND,
                call(SqlStdOperatorTable.LESS_THAN, t, approx(FAST_LIMIT)),
                call(SqlStdOperatorTable.GREATER_THAN, fromTie, times(t, approx(TIE_MARGIN))));
    }

    /** {@code r + 0.0}: IEEE addition turns {@code -0.0} into {@code 0.0} and keeps every other value. */
    private static SqlNode withoutNegativeZero(SqlNode r) {
        return call(SqlStdOperatorTable.PLUS, r, approx("0E0"));
    }

    /** {@code CAST(ROUND(CAST(CAST(v AS VARCHAR) AS DECIMAL(38, scale)), d) AS DOUBLE)}. */
    private static SqlNode roundedAsDecimal(SqlNode v, int scale, int d) {
        SqlNode decimal = cast(cast(v, varchar()), decimal(MAX_PRECISION, scale));
        return asDouble(call(SqlStdOperatorTable.ROUND, decimal, exact(Integer.toString(d))));
    }

    /**
     * A DECIMAL as the nearest DOUBLE, through its text: DuckDB's direct cast divides the unscaled
     * value by a power of ten in DOUBLE, which can be off by one unit in the last place.
     */
    private static SqlNode asDouble(SqlNode decimal) {
        return cast(cast(decimal, varchar()), doubleType());
    }

    private static SqlNode zero() {
        return cast(exact("0"), doubleType());
    }

    private static SqlNode atLeast(SqlNode value, String from) {
        return call(SqlStdOperatorTable.GREATER_THAN_OR_EQUAL, value, approx(from));
    }

    private static SqlNode atLeast(SqlNode value, int from) {
        return call(SqlStdOperatorTable.GREATER_THAN_OR_EQUAL, value, exact(Integer.toString(from)));
    }

    private static SqlNode times(SqlNode left, SqlNode right) {
        return call(SqlStdOperatorTable.MULTIPLY, left, right);
    }

    private static SqlNode cases(List<SqlNode> when, List<SqlNode> then, SqlNode otherwise) {
        return SqlStdOperatorTable.CASE.createCall(
                null, POS, null, SqlNodeList.of(POS, when), SqlNodeList.of(POS, then), otherwise);
    }

    /** {@code list_transform([value], name -> body)[1]}: {@code body} reads {@code value} as {@code name}. */
    private static SqlNode lambda(String name, SqlNode value, SqlNode body) {
        return new Lambda(name).createCall(POS, value, body);
    }

    private static final class Lambda extends SqlSpecialOperator {
        private final String name;

        Lambda(String name) {
            super("OSSIE_LAMBDA", SqlKind.OTHER_FUNCTION, 100);
            this.name = name;
        }

        @Override
        public void unparse(SqlWriter writer, SqlCall call, int leftPrec, int rightPrec) {
            writer.print("list_transform([");
            call.operand(0).unparse(writer, 0, 0);
            writer.print("], " + writer.getDialect().quoteIdentifier(name) + " -> ");
            call.operand(1).unparse(writer, 0, 0);
            writer.print(")[1]");
            writer.setNeedWhitespace(true);
        }
    }
}
