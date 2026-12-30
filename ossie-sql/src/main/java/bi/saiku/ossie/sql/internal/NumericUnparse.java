/*
 *   Copyright 2026 Spicule Ltd
 *   Apache License, Version 2.0.
 */
package bi.saiku.ossie.sql.internal;

import java.math.BigDecimal;
import java.util.List;
import java.util.function.Function;
import org.apache.calcite.rel.type.RelDataType;
import org.apache.calcite.rex.RexCall;
import org.apache.calcite.rex.RexInputRef;
import org.apache.calcite.rex.RexLiteral;
import org.apache.calcite.rex.RexNode;
import org.apache.calcite.sql.SqlAlienSystemTypeNameSpec;
import org.apache.calcite.sql.SqlBasicTypeNameSpec;
import org.apache.calcite.sql.SqlBinaryOperator;
import org.apache.calcite.sql.SqlCall;
import org.apache.calcite.sql.SqlDataTypeSpec;
import org.apache.calcite.sql.SqlIdentifier;
import org.apache.calcite.sql.SqlKind;
import org.apache.calcite.sql.SqlLiteral;
import org.apache.calcite.sql.SqlNode;
import org.apache.calcite.sql.SqlNodeList;
import org.apache.calcite.sql.SqlNumericLiteral;
import org.apache.calcite.sql.SqlOperator;
import org.apache.calcite.sql.SqlSpecialOperator;
import org.apache.calcite.sql.SqlWriter;
import org.apache.calcite.sql.fun.SqlStdOperatorTable;
import org.apache.calcite.sql.parser.SqlParserPos;
import org.apache.calcite.sql.type.ReturnTypes;
import org.apache.calcite.sql.type.SqlTypeName;
import org.apache.calcite.sql.type.SqlTypeUtil;

/**
 * Pushdown forms of DECIMAL division and of {@code ROUND} of an approximate number that give the
 * value Calcite's types describe on every warehouse, for SQL of every document version (computed
 * fields, metrics and raw SQL alike). The pushdown dialects call these from {@code
 * prepareUnparse}, where operand types are known. Every form writes each operand once, so the
 * pushed SQL grows linearly with nesting.
 *
 * <p>On every warehouse a product of quotients is first made one quotient ({@link
 * QuotientProducts}) and a windowed {@code AVG} divides its sum as it is ({@link WindowAverage}).
 *
 * <p><b>DECIMAL division.</b> A quotient of exact numbers (DECIMAL or integer) that Calcite types
 * as {@code DECIMAL(p, s)} must keep at least {@code s} decimal places, rounded at its last place:
 *
 * <ul>
 *   <li>Postgres gives a {@code numeric} quotient as many places as the larger operand scale, but
 *       otherwise only about 16 significant digits ({@code 12345678901234567.89 / 7.00} is {@code
 *       1763668414462081.1271}); MySQL gives it {@code div_precision_increment} (default 4) more
 *       places than the dividend. On both the dividend is multiplied by an exact {@code 1.000…}
 *       with {@code s} places when it has fewer, so the quotient keeps at least {@code s} places;
 *       both round their quotient at its last place.
 *   <li>DuckDB divides DECIMALs in DOUBLE, which keeps about 16 significant digits, and the
 *       DOUBLE is then cut to {@code s} places when it is read ({@code 1657 / 7} became {@code
 *       236.714285}). The quotient is instead computed exactly in {@code HUGEINT} and rounded half
 *       away from zero at {@code s} places ({@link #duckDbExactQuotient}); a value too large for
 *       {@code HUGEINT} fails with DuckDB's overflow error. A zero divisor gives NULL here, as
 *       DuckDB's {@code //} does; raising the division-by-zero error is left to the division guard.
 *       A quotient of aggregates or window functions is written without a lambda, which DuckDB
 *       does not bind in {@code HAVING}; an operand that carries a wider quotient computed below
 *       is read at the places DuckDB gives it ({@link DuckDbPlaces}), and so is an operand of a
 *       product or a cast, which is rounded half away from zero to Calcite's scale of it. A DOUBLE
 *       cast to a DECIMAL is rounded first as Calcite rounds a DOUBLE ({@link DuckDbRound}).
 *       A cast of a DECIMAL to fewer decimal places, which DuckDB truncates, rounds half away from
 *       zero first, as Postgres, MySQL and H2 cast ({@link #isDecimalDownscale}), so a legacy
 *       {@code AVG} of a DECIMAL column, which Calcite casts to the column's type, comes out as on
 *       those warehouses.
 *   <li>H2 gives a quotient a few more places than its dividend, which can be fewer than {@code s}
 *       ({@code n / 0.3} of an INTEGER had 1); its dividend is widened as on Postgres.
 * </ul>
 *
 * <p><b>ROUND of an approximate number.</b> Calcite's {@code ROUND} breaks ties half away from
 * zero, which core-spec/expression_language.md ("Numeric Semantics") makes the rule: "{@code
 * ROUND(2.5, 0)} is {@code 3}, {@code ROUND(-2.5, 0)} is {@code -3}". Calcite and H2 round the
 * DOUBLE's shortest decimal form ({@code BigDecimal.valueOf(double)}), so {@code ROUND(1.005, 2)}
 * is {@code 1.01} and {@code ROUND(123456789012345.67, 2)} keeps every digit. Postgres's {@code
 * round(double precision)} breaks ties to even and has no form with a scale, MySQL's {@code ROUND}
 * of a DOUBLE breaks ties to even, and DuckDB's multiplies by {@code 10^d} in DOUBLE (losing
 * digits above about 2^53 / 10^d). Each instead rounds the shortest decimal form as a DECIMAL,
 * whose {@code ROUND} breaks ties half away from zero, and reads the result back as a DOUBLE:
 *
 * <ul>
 *   <li>Postgres: {@code CAST(ROUND(CAST(CAST(x AS TEXT) AS NUMERIC), d) AS DOUBLE PRECISION)}. A
 *       DOUBLE's text is its shortest form when {@code extra_float_digits} is above 0, as the
 *       PostgreSQL JDBC driver sets it (a direct cast to {@code numeric} keeps only 15 digits).
 *   <li>MySQL: {@code ROUND(CAST(x AS DECIMAL(65, 30)), d) * POWER(2, 908) / POWER(2, 908)}.
 *       DECIMAL(65, 30) holds every DOUBLE from 1e-13 to 1e35 exactly in shortest form; MySQL's
 *       cast silently clamps larger values, so the exact multiplication by a power of two makes
 *       every result from about 8.3e34 up overflow DOUBLE with an error instead. Below 1e-13 a
 *       DOUBLE may have digits past the 30th place, which a {@code ROUND} to more than 12 places
 *       would need: such a {@code ROUND} fails where it is evaluated, with an error that says so
 *       (checked on each row when the places are not a constant).
 *   <li>DuckDB: a lambda gives the value a name, so it is written once, and the DECIMAL that
 *       holds it exactly is picked by its size. DuckDB's {@code ROUND} of a DECIMAL needs constant
 *       places, and rejects other places with its own error.
 * </ul>
 *
 * <p>A {@code ROUND} of a DECIMAL already breaks ties half away from zero and is left as is.
 */
final class NumericUnparse {

    private static final SqlParserPos POS = SqlParserPos.ZERO;

    /** Largest DECIMAL precision of DuckDB. */
    private static final int DUCKDB_MAX_PRECISION = 38;

    private NumericUnparse() {}

    /** Postgres: DECIMAL quotients keep their scale; ROUND of an approximate number is half away. */
    static RexNode postgresPrepare(RexNode original) {
        RexNode rex = QuotientProducts.folded(WindowAverage.unrounded(original));
        RexNode widened = widenedQuotient(rex);
        if (widened != rex || !isApproximateRound(rex)) return widened;
        return new ExpandedCall((RexCall) rex, new Expansion("OSSIE_ROUND", NumericUnparse::postgresRound));
    }

    /**
     * H2: DECIMAL quotients keep their scale. H2 gives a quotient only a few more places than its
     * dividend ({@code n / 0.3} of an INTEGER has 1, so 1 / 0.3 was 3.3, not 3.333333).
     */
    static RexNode h2Prepare(RexNode rex) {
        return widenedQuotient(QuotientProducts.folded(WindowAverage.unrounded(rex)));
    }

    /** MySQL and MariaDB: as {@link #postgresPrepare}, ROUND as {@link MySqlRound} writes it. */
    static RexNode mysqlPrepare(RexNode original) {
        RexNode rex = QuotientProducts.folded(WindowAverage.unrounded(original));
        RexNode widened = widenedQuotient(rex);
        if (widened != rex || !isApproximateRound(rex)) return widened;
        RexCall round = (RexCall) rex;
        Integer constant = roundPlaces(round);
        boolean simple = isSimple(round.getOperands().get(0))
                && (constant != null || isSimple(round.getOperands().get(1)));
        Expansion expansion = new Expansion("OSSIE_ROUND", operands -> {
            SqlNode places = operands.size() == 1 ? null : operands.get(1);
            return simple
                    ? MySqlRound.simple(operands.get(0), constant, places)
                    : MySqlRound.compound(operands.get(0), constant, places);
        });
        return new ExpandedCall(round, expansion);
    }

    /** A column or a literal: cheap to write more than once. */
    private static boolean isSimple(RexNode node) {
        return node instanceof RexInputRef || node instanceof RexLiteral;
    }

    /** DuckDB: DECIMAL quotients are exact at their scale ({@link #duckDbExactQuotient}). */
    static RexNode duckDbPrepare(RexNode rex) {
        if (!(rex instanceof RexCall call)) return rex;
        if (isDecimalRecast(call)) {
            return new ExpandedCall(call, roundingCast(call.getOperands().get(0).getType(), call.getType()));
        }
        if (isDecimalProduct(call)) return new ExpandedCall(call, roundedProduct(call));
        if (isApproximateDecimalCast(call)) {
            boolean simple = isSimple(call.getOperands().get(0));
            int precision = call.getType().getPrecision();
            int scale = call.getType().getScale();
            Expansion rounded = new Expansion(
                    "OSSIE_ROUNDING_CAST",
                    operands -> cast(
                            DuckDbRound.withConstantPlaces(
                                    operands.get(0), scale, simple || DuckDbPlaces.aggregates(operands.get(0))),
                            decimal(precision, scale)));
            return new ExpandedCall(call, rounded);
        }
        if (isApproximateRound(call)) {
            Integer places = roundPlaces(call);
            boolean simple = isSimple(call.getOperands().get(0));
            Expansion round = places == null
                    ? new Expansion("OSSIE_ROUND", operands -> DuckDbRound.withPlaces(operands.get(0), operands.get(1)))
                    : new Expansion(
                            "OSSIE_ROUND",
                            operands -> DuckDbRound.withConstantPlaces(
                                    operands.get(0), places, simple || DuckDbPlaces.aggregates(operands.get(0))));
            return new ExpandedCall(call, round);
        }
        if (!isDecimalQuotient(call)) return rex;
        RelDataType dividend = call.getOperands().get(0).getType();
        RelDataType divisor = call.getOperands().get(1).getType();
        int scale = call.getType().getScale();
        Expansion exact = new QuotientForm(scale, operands -> {
            int sx = Math.max(scaleOf(dividend), DuckDbPlaces.places(operands.get(0)));
            int sy = Math.max(scaleOf(divisor), DuckDbPlaces.places(operands.get(1)));
            return duckDbExactQuotient(
                    unscaled(operands.get(0), dividend, sx),
                    unscaled(operands.get(1), divisor, sy),
                    scale + sy - sx,
                    scale,
                    DuckDbPlaces.aggregates(operands.get(0), operands.get(1)));
        });
        return new ExpandedCall(call, exact);
    }

    /**
     * A DuckDB product of DECIMALs with an operand that has more places than Calcite gave it (a
     * quotient computed below, {@link DuckDbPlaces}): rounded once at the product's scale where
     * {@link DuckDbProduct} can split it; otherwise that operand is first rounded half away from zero
     * to its scale, as Calcite types it, since DuckDB gives a product the sum of its operands' scales
     * and two sums of 18-place quotients made a DECIMAL(38, 36), which overflowed from 100.
     */
    private static Expansion roundedProduct(RexCall call) {
        List<RelDataType> types =
                call.getOperands().stream().map(RexNode::getType).toList();
        int scale = scaleOf(call.getType());
        return new Expansion("OSSIE_PRODUCT", operands -> {
            if (operands.size() == 2) {
                SqlNode split = DuckDbProduct.rounded(
                        new DuckDbProduct.Factor(operands.get(0), types.get(0), DuckDbPlaces.places(operands.get(0))),
                        new DuckDbProduct.Factor(operands.get(1), types.get(1), DuckDbPlaces.places(operands.get(1))),
                        scale);
                if (split != null) return split;
            }
            SqlNode product = null;
            for (int k = 0; k < operands.size(); k++) {
                SqlNode operand = operands.get(k);
                int declared = scaleOf(types.get(k));
                if (DuckDbPlaces.places(operand) > declared) {
                    operand = cast(
                            call(SqlStdOperatorTable.ROUND, operand, exact(Integer.toString(declared))),
                            decimal(DUCKDB_MAX_PRECISION, declared));
                }
                product = product == null ? operand : times(product, operand);
            }
            return product;
        });
    }

    private static boolean isDecimalProduct(RexCall call) {
        return call.getKind() == SqlKind.TIMES
                && call.getType().getSqlTypeName() == SqlTypeName.DECIMAL
                && call.getOperands().stream().anyMatch(o -> o.getType().getSqlTypeName() == SqlTypeName.DECIMAL);
    }

    /** The form of a DuckDB quotient of {@code scale} places, whose places {@link DuckDbPlaces} reads. */
    static final class QuotientForm extends Expansion {
        private final int scale;

        QuotientForm(int scale, Function<List<SqlNode>, SqlNode> expansion) {
            super("OSSIE_EXACT_QUOTIENT", expansion);
            this.scale = scale;
        }

        int scale() {
            return scale;
        }
    }

    /**
     * {@code x / y} of exact numbers as an exact DuckDB expression with {@code s} decimal places,
     * rounded half away from zero, in which {@code x} and {@code y} each appear once. With {@code
     * X} and {@code Y} the operands as unscaled {@code HUGEINT}s and {@code k = s + sy - sx}, the
     * quotient times 10^s is {@code N / D} where {@code N = X * 10^k} and {@code D = Y} (or {@code
     * N = X}, {@code D = Y * 10^-k} for a negative {@code k}). {@code N} and {@code D} are named in
     * a lambda, {@code list_transform([struct_pack(n := N, d := D)], q -> ...)[1]}, and {@code m =
     * |N| // |D|} in another (one HUGEINT division, the slow part); the quotient is {@code m}, plus
     * one when the remainder {@code |N| - m * |D|} is at least half of {@code |D|}, with the sign
     * of {@code N * D}, scaled back by an exact {@code 10^-s}. A zero {@code D} gives NULL.
     */
    static SqlNode duckDbExactQuotient(SqlNode unscaledX, SqlNode unscaledY, int k, int s, boolean inline) {
        SqlNode n = k > 0 ? times(unscaledX, hugeint(powerOfTen(k))) : unscaledX;
        SqlNode d = k < 0 ? times(unscaledY, hugeint(powerOfTen(-k))) : unscaledY;
        if (inline) return scaledBack(inlineQuotient(n, d), s);
        SqlNode lambdaN = field("n");
        SqlNode lambdaD = field("d");
        SqlNode absN = call(SqlStdOperatorTable.ABS, lambdaN);
        SqlNode absD = call(SqlStdOperatorTable.ABS, lambdaD);
        SqlNode m = new SqlIdentifier(QUOTIENT, POS);
        SqlNode remainder = call(SqlStdOperatorTable.MINUS, absN, times(m, absD));
        SqlNode roundUp = caseWhen(
                call(
                        SqlStdOperatorTable.GREATER_THAN_OR_EQUAL,
                        remainder,
                        call(SqlStdOperatorTable.MINUS, absD, remainder)),
                exact("1"),
                exact("0"));
        SqlNode magnitude = call(SqlStdOperatorTable.PLUS, m, roundUp);
        SqlNode sameSign = call(
                SqlStdOperatorTable.EQUALS,
                call(SqlStdOperatorTable.LESS_THAN, lambdaN, exact("0")),
                call(SqlStdOperatorTable.LESS_THAN, lambdaD, exact("0")));
        SqlNode signed = times(magnitude, caseWhen(sameSign, exact("1"), exact("-1")));
        SqlNode quotient = NAMED_QUOTIENT.createCall(POS, call(INTEGER_DIVIDE, absN, absD), scaledBack(signed, s));
        return LAMBDA.createCall(POS, SqlLiteral.createCharString("n,d", POS), n, d, quotient);
    }

    /**
     * {@code N / D} rounded half away from zero without a lambda, for operands that hold aggregates
     * ({@link DuckDbPlaces#aggregates}): {@code (2 * N + SIGN(N) * ABS(D)) // (2 * D)}, as DuckDB's
     * {@code //} truncates toward zero. Each operand is written twice; DuckDB computes an aggregate
     * written twice once.
     */
    private static SqlNode inlineQuotient(SqlNode n, SqlNode d) {
        SqlNode twiceN = times(exact("2"), n);
        SqlNode half = times(call(SqlStdOperatorTable.SIGN, n), call(SqlStdOperatorTable.ABS, d));
        return call(INTEGER_DIVIDE, call(SqlStdOperatorTable.PLUS, twiceN, half), times(exact("2"), d));
    }

    /** The unscaled quotient {@code q} as an exact DECIMAL with {@code s} places. */
    private static SqlNode scaledBack(SqlNode q, int s) {
        SqlNode unscaledQuotient = cast(q, decimal(DUCKDB_MAX_PRECISION, 0));
        return s == 0 ? unscaledQuotient : times(unscaledQuotient, unit(s));
    }

    /** Name of {@code |N| // |D|} in {@link #duckDbExactQuotient}. */
    private static final String QUOTIENT = "ossie_m";

    /** {@code list_transform([value], ossie_m -> body)[1]}. */
    private static final SqlSpecialOperator NAMED_QUOTIENT =
            new SqlSpecialOperator("OSSIE_LAMBDA", SqlKind.OTHER_FUNCTION, 100) {
                @Override
                public void unparse(SqlWriter writer, SqlCall call, int leftPrec, int rightPrec) {
                    writer.print("list_transform([");
                    call.operand(0).unparse(writer, 0, 0);
                    writer.print("], " + quoted(writer, QUOTIENT) + " -> ");
                    call.operand(1).unparse(writer, 0, 0);
                    writer.print(")[1]");
                    writer.setNeedWhitespace(true);
                }
            };

    /**
     * A DuckDB exact number of type {@code type}, with {@code sx} places (its scale, or more where
     * {@link DuckDbPlaces} finds them), as the {@code HUGEINT} of its digits, {@code x * 10^sx}: an
     * integer is cast; a DECIMAL(p, sx) with {@code p + sx <= 38} is multiplied by {@code 10^sx} in
     * DECIMAL(38, sx), which cannot overflow, and cast; any other one's fixed-point text (DuckDB
     * writes exactly {@code sx} places) is read without its point.
     */
    private static SqlNode unscaled(SqlNode x, RelDataType type, int sx) {
        if (sx == 0) return hugeint(x);
        SqlNode widened = cast(x, decimal(DUCKDB_MAX_PRECISION, sx));
        boolean declared = sx == scaleOf(type);
        if (declared && type.getPrecision() + sx <= DUCKDB_MAX_PRECISION) {
            return hugeint(times(widened, powerOfTen(sx)));
        }
        return hugeint(call(
                SqlStdOperatorTable.REPLACE,
                cast(widened, varchar()),
                SqlLiteral.createCharString(".", POS),
                SqlLiteral.createCharString("", POS)));
    }

    /** {@code 10^-s} as an exact DuckDB DECIMAL. */
    private static SqlNode unit(int s) {
        return cast(
                exact(BigDecimal.ONE.scaleByPowerOfTen(-s).toPlainString()),
                decimal(Math.min(DUCKDB_MAX_PRECISION, s + 1), s));
    }

    /**
     * Whether {@code call} casts a DECIMAL to a DECIMAL with fewer decimal places. DuckDB drops the
     * extra places ({@code CAST(276.1667 AS DECIMAL(10, 2))} is {@code 276.16}), where Postgres,
     * MySQL and H2 round half away from zero ({@code 276.17}), as DuckDB itself does when it casts a
     * DOUBLE or an integer target.
     */
    static boolean isDecimalDownscale(RexCall call) {
        if (call.getKind() != SqlKind.CAST || call.getOperands().size() != 1) return false;
        RelDataType from = call.getOperands().get(0).getType();
        RelDataType to = call.getType();
        return from.getSqlTypeName() == SqlTypeName.DECIMAL
                && to.getSqlTypeName() == SqlTypeName.DECIMAL
                && from.getScale() > to.getScale();
    }

    /**
     * Whether {@code call} casts a DOUBLE (or REAL) to a DECIMAL. DuckDB's cast does not round such a
     * value half away from zero at the DECIMAL's scale ({@code CAST(0.005 AS DOUBLE)} as a
     * DECIMAL(10, 2) is 0.00, so {@code STDDEV_POP} of 0.02 and 0.03 was 0.00, not 0.01); the value
     * is first rounded as Calcite rounds a DOUBLE ({@link DuckDbRound}), to a DOUBLE the cast keeps.
     */
    private static boolean isApproximateDecimalCast(RexCall call) {
        return call.getKind() == SqlKind.CAST
                && call.getOperands().size() == 1
                && call.getType().getSqlTypeName() == SqlTypeName.DECIMAL
                && SqlTypeUtil.isApproximateNumeric(call.getOperands().get(0).getType());
    }

    /**
     * Whether {@code call} casts a DECIMAL to a DECIMAL: to fewer places than its operand's type has
     * ({@link #isDecimalDownscale}), or than DuckDB gives the operand ({@link DuckDbPlaces}).
     */
    private static boolean isDecimalRecast(RexCall call) {
        return call.getKind() == SqlKind.CAST
                && call.getOperands().size() == 1
                && call.getType().getSqlTypeName() == SqlTypeName.DECIMAL
                && call.getOperands().get(0).getType().getSqlTypeName() == SqlTypeName.DECIMAL;
    }

    /**
     * {@code CAST(ROUND(x, s) AS DECIMAL(p, s))} where {@code x} has more than {@code s} places, by
     * its type {@code from} or by its SQL ({@link DuckDbPlaces}); otherwise a plain cast. DuckDB's
     * {@code ROUND} of a DECIMAL is half away.
     */
    private static Expansion roundingCast(RelDataType from, RelDataType target) {
        int precision = target.getPrecision();
        int scale = target.getScale();
        return new Expansion("OSSIE_ROUNDING_CAST", operands -> {
            SqlNode x = operands.get(0);
            boolean rounds = Math.max(scaleOf(from), DuckDbPlaces.places(x)) > scale;
            SqlNode rounded = rounds ? call(SqlStdOperatorTable.ROUND, x, exact(Integer.toString(scale))) : x;
            return cast(rounded, decimal(precision, scale));
        });
    }

    /** DuckDB's integer division of {@code HUGEINT}s, which truncates toward zero. */
    private static final SqlBinaryOperator INTEGER_DIVIDE =
            new SqlBinaryOperator("//", SqlKind.OTHER, 60, true, ReturnTypes.ARG0, null, null);

    /** Whether {@code call} divides exact numbers into a DECIMAL. */
    static boolean isDecimalQuotient(RexCall call) {
        return call.getKind() == SqlKind.DIVIDE
                && call.getOperands().size() == 2
                && call.getType().getSqlTypeName() == SqlTypeName.DECIMAL
                && call.getOperands().stream().allMatch(o -> SqlTypeUtil.isExactNumeric(o.getType()));
    }

    /**
     * A DECIMAL quotient whose dividend has fewer places than the quotient's scale, with the
     * dividend multiplied by an exact {@code 1.000…} of that scale; anything else as is. The result
     * is still a DIVIDE of the (widened) dividend by the divisor, and the widening a TIMES of the
     * dividend, so a rewrite of divisions that runs after this one (a division-by-zero guard) sees
     * both.
     */
    private static RexNode widenedQuotient(RexNode rex) {
        if (!(rex instanceof RexCall call) || !isDecimalQuotient(call)) return rex;
        int scale = call.getType().getScale();
        RexNode dividend = call.getOperands().get(0);
        if (scaleOf(dividend.getType()) >= scale) return rex;
        RexNode widened = new PreparedCall(dividend.getType(), new Widening(scale), List.of(dividend));
        return new PreparedCall(
                call.getType(),
                call.getOperator(),
                List.of(widened, call.getOperands().get(1)));
    }

    /** {@code x * 1.000…} with {@code scale} places: a TIMES whose only operand is {@code x}. */
    private static final class Widening extends SqlSpecialOperator {
        private final int scale;

        Widening(int scale) {
            super("OSSIE_WIDENING", SqlKind.TIMES);
            this.scale = scale;
        }

        /** As {@code *}, which it is written as. */
        @Override
        public int getLeftPrec() {
            return SqlStdOperatorTable.MULTIPLY.getLeftPrec();
        }

        @Override
        public int getRightPrec() {
            return SqlStdOperatorTable.MULTIPLY.getRightPrec();
        }

        @Override
        public void unparse(SqlWriter writer, SqlCall call, int leftPrec, int rightPrec) {
            SqlNode one = exact(BigDecimal.ONE.setScale(scale).toPlainString());
            times(call.operand(0), one).unparse(writer, leftPrec, rightPrec);
        }
    }

    /** Whether {@code call} is a {@code ROUND} of a REAL, FLOAT or DOUBLE. */
    private static boolean isApproximateRound(RexNode rex) {
        if (!(rex instanceof RexCall call) || call.getOperator() != SqlStdOperatorTable.ROUND) return false;
        List<RexNode> operands = call.getOperands();
        return !operands.isEmpty()
                && operands.size() <= 2
                && SqlTypeUtil.isApproximateNumeric(operands.get(0).getType());
    }

    /** The places of a {@code ROUND} (0 without them), or null when they are not a constant. */
    private static Integer roundPlaces(RexCall round) {
        if (round.getOperands().size() == 1) return 0;
        RexNode places = round.getOperands().get(1);
        boolean negated = places.getKind() == SqlKind.MINUS_PREFIX;
        if (negated) places = ((RexCall) places).getOperands().get(0);
        if (!(places instanceof RexLiteral literal) || literal.isNull()) return null;
        BigDecimal value = literal.getValueAs(BigDecimal.class);
        if (value == null || value.stripTrailingZeros().scale() > 0) return null;
        int d = value.intValueExact();
        return negated ? -d : d;
    }

    /** Smallest DOUBLE magnitude whose neighbours are 2 or more apart (2^53). */
    private static final String POSTGRES_WIDE_ULP = "9007199254740992";

    /** 2^-52: a DOUBLE {@code x} is less than {@code |x| * 2^-52} from its neighbours. */
    private static final String TWO_TO_MINUS_52 = "0.0000000000000002220446049250313080847263336181640625";

    private static final String POSTGRES_ROUND_ERROR =
            "ROUND of this DOUBLE to negative places cannot be done exactly on PostgreSQL: ";

    /**
     * {@code CAST(ROUND(CAST(CAST(x AS TEXT) AS NUMERIC)[, d]) AS DOUBLE PRECISION)}.
     *
     * <p>From 2^53 up, Postgres's text {@code t} of a DOUBLE is not always its shortest form, which
     * Calcite rounds: where a shorter decimal lies exactly halfway to a neighbour (and reads back as
     * the DOUBLE), Postgres writes a longer one ({@code -2.1021628631604998e+17} for {@code
     * -2.1021628631605E17}). That can only change a {@code ROUND} to negative places {@code d} when
     * the shorter form is a tie at {@code d} places, {@code (n + 0.5) * 10^-d}, that {@code t}
     * rounds away from: {@code t} has a digit below the {@code (d + 1)}-th place, and a tie lies
     * within {@code |t| * 2^-52} of it. Then the {@code ROUND} fails with an error that says so
     * rather than guess. A DOUBLE that large is whole, so other places need no check.
     *
     * <p>The check writes {@code x} several times. When {@code x} holds another expansion (a nested
     * {@code ROUND} or division), which would make the SQL grow with each level, {@code x} is
     * written once and the {@code ROUND} to negative places fails from 2^53 up instead.
     */
    private static SqlNode postgresRound(List<SqlNode> operands) {
        SqlNode x = operands.get(0);
        SqlDataTypeSpec doubleType = alien("DOUBLE PRECISION", SqlTypeName.DOUBLE);
        if (operands.size() == 1) return cast(call(SqlStdOperatorTable.ROUND, postgresNumeric(x)), doubleType);
        SqlNode places = operands.get(1);
        Integer constant = sqlConstantPlaces(places);
        if (constant != null && constant >= 0) {
            return cast(call(SqlStdOperatorTable.ROUND, postgresNumeric(x), places), doubleType);
        }
        SqlNode negative = constant != null ? null : call(SqlStdOperatorTable.LESS_THAN, places, exact("0"));
        if (holdsExpansion(x)) {
            // x once: a DOUBLE from 2^53 up fails, as its rounding cannot be checked
            SqlNode text = cast(x, alien("TEXT", SqlTypeName.VARCHAR));
            SqlNode value = cast(text, alien("NUMERIC", SqlTypeName.DECIMAL));
            SqlNode wide = call(
                    SqlStdOperatorTable.GREATER_THAN_OR_EQUAL,
                    call(SqlStdOperatorTable.ABS, value),
                    exact(POSTGRES_WIDE_ULP));
            SqlNode guarded = postgresRoundOrFail(value, places, negative, wide, text);
            return cast(guarded, doubleType);
        }
        SqlNode t = postgresNumeric(x);
        SqlNode width = times(call(SqlStdOperatorTable.ABS, postgresNumeric(x)), exact(TWO_TO_MINUS_52));
        SqlNode below =
                call(SqlStdOperatorTable.ROUND, call(SqlStdOperatorTable.MINUS, postgresNumeric(x), width), places);
        SqlNode above =
                call(SqlStdOperatorTable.ROUND, call(SqlStdOperatorTable.PLUS, postgresNumeric(x), width), places);
        SqlNode finer = call(
                SqlStdOperatorTable.NOT_EQUALS,
                call(SqlStdOperatorTable.ROUND, postgresNumeric(x), call(SqlStdOperatorTable.PLUS, places, exact("1"))),
                postgresNumeric(x));
        SqlNode ambiguous = and(
                call(
                        SqlStdOperatorTable.GREATER_THAN_OR_EQUAL,
                        call(SqlStdOperatorTable.ABS, x),
                        exact(POSTGRES_WIDE_ULP)),
                and(finer, call(SqlStdOperatorTable.NOT_EQUALS, below, above)));
        SqlNode text = cast(x, alien("TEXT", SqlTypeName.VARCHAR));
        return cast(postgresRoundOrFail(t, places, negative, ambiguous, text), doubleType);
    }

    /** {@code CASE WHEN [d < 0 AND] fails THEN <error naming text> ELSE ROUND(value, d) END}, as NUMERIC. */
    private static SqlNode postgresRoundOrFail(
            SqlNode value, SqlNode places, SqlNode negative, SqlNode fails, SqlNode text) {
        SqlNode condition = negative == null ? fails : and(negative, fails);
        SqlNode error = cast(
                call(SqlStdOperatorTable.CONCAT, SqlLiteral.createCharString(POSTGRES_ROUND_ERROR, POS), text),
                alien("INTEGER", SqlTypeName.INTEGER));
        return caseWhen(condition, error, call(SqlStdOperatorTable.ROUND, value, places));
    }

    private static SqlNode and(SqlNode left, SqlNode right) {
        return call(SqlStdOperatorTable.AND, left, right);
    }

    /** Whether {@code node} holds a call of an {@link Expansion}. */
    private static boolean holdsExpansion(SqlNode node) {
        if (!(node instanceof SqlCall call)) return false;
        if (call.getOperator() instanceof Expansion) return true;
        for (SqlNode operand : call.getOperandList()) {
            if (operand != null && holdsExpansion(operand)) return true;
        }
        return false;
    }

    /** {@code CAST(CAST(x AS TEXT) AS NUMERIC)}: a DOUBLE's text as a NUMERIC. */
    private static SqlNode postgresNumeric(SqlNode x) {
        return cast(cast(x, alien("TEXT", SqlTypeName.VARCHAR)), alien("NUMERIC", SqlTypeName.DECIMAL));
    }

    /** The places of a ROUND as unparsed, when they are an integer literal. */
    private static Integer sqlConstantPlaces(SqlNode places) {
        SqlNode node = places;
        boolean negated = node.getKind() == SqlKind.MINUS_PREFIX;
        if (negated) node = ((SqlCall) node).operand(0);
        if (!(node instanceof SqlNumericLiteral literal) || !literal.isExact()) return null;
        BigDecimal value = literal.getValueAs(BigDecimal.class);
        if (value.stripTrailingZeros().scale() > 0) return null;
        return negated ? -value.intValueExact() : value.intValueExact();
    }

    /** DuckDB's {@code error(message)}, typed NULL, raised only when it is evaluated. */
    static SqlOperator duckDbError(String message) {
        return new SqlSpecialOperator("OSSIE_ERROR", SqlKind.OTHER_FUNCTION, 100) {
            @Override
            public void unparse(SqlWriter writer, SqlCall call, int leftPrec, int rightPrec) {
                writer.literal("error('" + message.replace("'", "''") + "')");
            }
        };
    }

    /**
     * A DuckDB lambda that names its operands once: with field names {@code "a,b"} (a string
     * literal first operand), {@code list_transform([struct_pack(a := A, b := B)], q -> body)[1]},
     * whose body reads {@code q.a} and {@code q.b} ({@link #field}).
     */
    private static final SqlSpecialOperator LAMBDA =
            new SqlSpecialOperator("OSSIE_LAMBDA", SqlKind.OTHER_FUNCTION, 100) {
                @Override
                public void unparse(SqlWriter writer, SqlCall call, int leftPrec, int rightPrec) {
                    String[] fields = ((SqlLiteral) call.operand(0))
                            .getValueAs(String.class)
                            .split(",");
                    List<SqlNode> values = call.getOperandList().subList(1, call.operandCount() - 1);
                    writer.print("list_transform([struct_pack(");
                    for (int i = 0; i < fields.length; i++) {
                        writer.print((i == 0 ? "" : ", ") + fields[i] + " := ");
                        values.get(i).unparse(writer, 0, 0);
                    }
                    writer.print(")], " + quoted(writer, LAMBDA_STRUCT) + " -> ");
                    call.operand(call.operandCount() - 1).unparse(writer, 0, 0);
                    writer.print(")[1]");
                    writer.setNeedWhitespace(true);
                }
            };

    /** Name of the struct inside a DuckDB lambda with named fields. */
    private static final String LAMBDA_STRUCT = "ossie_q";

    private static String quoted(SqlWriter writer, String name) {
        return writer.getDialect().quoteIdentifier(name);
    }

    /** Field {@code name} of the struct inside a DuckDB lambda. */
    private static SqlNode field(String name) {
        return new SqlIdentifier(List.of(LAMBDA_STRUCT, name), POS);
    }

    private static int scaleOf(RelDataType type) {
        return type.getSqlTypeName() == SqlTypeName.DECIMAL ? type.getScale() : 0;
    }

    private static SqlNode powerOfTen(int n) {
        return exact(BigDecimal.ONE.scaleByPowerOfTen(n).toPlainString());
    }

    static SqlNode exact(String digits) {
        return SqlLiteral.createExactNumeric(digits, POS);
    }

    static SqlNode approx(String digits) {
        return SqlLiteral.createApproxNumeric(digits, POS);
    }

    private static SqlNode times(SqlNode left, SqlNode right) {
        return call(SqlStdOperatorTable.MULTIPLY, left, right);
    }

    static SqlNode call(SqlOperator operator, SqlNode... operands) {
        return operator.createCall(POS, operands);
    }

    static SqlNode caseWhen(SqlNode condition, SqlNode then, SqlNode otherwise) {
        return SqlStdOperatorTable.CASE.createCall(
                null, POS, null, SqlNodeList.of(condition), SqlNodeList.of(then), otherwise);
    }

    static SqlNode cast(SqlNode operand, SqlDataTypeSpec type) {
        return SqlStdOperatorTable.CAST.createCall(POS, operand, type);
    }

    static SqlDataTypeSpec decimal(int precision, int scale) {
        return new SqlDataTypeSpec(new SqlBasicTypeNameSpec(SqlTypeName.DECIMAL, precision, scale, POS), POS);
    }

    static SqlDataTypeSpec varchar() {
        return new SqlDataTypeSpec(new SqlBasicTypeNameSpec(SqlTypeName.VARCHAR, POS), POS);
    }

    static SqlDataTypeSpec doubleType() {
        return new SqlDataTypeSpec(new SqlBasicTypeNameSpec(SqlTypeName.DOUBLE, POS), POS);
    }

    private static SqlDataTypeSpec alien(String name, SqlTypeName type) {
        return new SqlDataTypeSpec(new SqlAlienSystemTypeNameSpec(name, type, POS), POS);
    }

    private static SqlNode hugeint(SqlNode operand) {
        return cast(
                operand, new SqlDataTypeSpec(new SqlAlienSystemTypeNameSpec("HUGEINT", SqlTypeName.DECIMAL, POS), POS));
    }

    /** An operator that unparses as the SQL its expansion builds from the call's operands. */
    private static class Expansion extends SqlSpecialOperator {
        private final Function<List<SqlNode>, SqlNode> expansion;

        Expansion(String name, Function<List<SqlNode>, SqlNode> expansion) {
            super(name, SqlKind.OTHER_FUNCTION, 100);
            this.expansion = expansion;
        }

        @Override
        public void unparse(SqlWriter writer, SqlCall call, int leftPrec, int rightPrec) {
            expansion.apply(call.getOperandList()).unparse(writer, leftPrec, rightPrec);
        }
    }

    /** A call of an {@link Expansion} with the type and operands of the call it replaces. */
    /** A call built in {@code prepareUnparse}, of any operator. */
    private static final class PreparedCall extends RexCall {
        PreparedCall(RelDataType type, SqlOperator operator, List<? extends RexNode> operands) {
            super(type, operator, operands);
        }
    }

    private static final class ExpandedCall extends RexCall {
        ExpandedCall(RexCall original, Expansion expansion) {
            super(original.getType(), expansion, original.getOperands());
        }
    }
}
