/*
 *   Copyright 2026 Spicule Ltd
 *   Apache License, Version 2.0.
 */
package bi.saiku.ossie.sql.internal;

import bi.saiku.ossie.sql.OssieSql2026Rewriter.TargetEngine;
import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import org.apache.calcite.jdbc.JavaTypeFactoryImpl;
import org.apache.calcite.rel.type.RelDataType;
import org.apache.calcite.rel.type.RelDataTypeSystemImpl;
import org.apache.calcite.rex.RexBuilder;
import org.apache.calcite.rex.RexCall;
import org.apache.calcite.rex.RexNode;
import org.apache.calcite.rex.RexUtil;
import org.apache.calcite.sql.SqlCall;
import org.apache.calcite.sql.SqlFunction;
import org.apache.calcite.sql.SqlFunctionCategory;
import org.apache.calcite.sql.SqlKind;
import org.apache.calcite.sql.SqlWriter;
import org.apache.calcite.sql.fun.SqlCastFunction;
import org.apache.calcite.sql.fun.SqlStdOperatorTable;
import org.apache.calcite.sql.type.OperandTypes;
import org.apache.calcite.sql.type.ReturnTypes;
import org.apache.calcite.sql.type.SqlTypeFamily;
import org.apache.calcite.sql.type.SqlTypeName;
import org.apache.calcite.sql.type.SqlTypeUtil;
import org.checkerframework.checker.nullness.qual.Nullable;

/**
 * Makes a cast of a character string to a number or a datetime fail on the warehouse when the
 * string is not a valid value of the target type, as it does in Calcite and standard SQL (the spec's
 * {@code TRY_CAST} "Returns NULL on failure", core-spec/expression_language.md, so {@code CAST} must
 * not), instead of returning a wrong value.
 *
 * <ul>
 *   <li>MySQL casts any string to a number without an error: {@code CAST('abc' AS SIGNED)} is 0,
 *       {@code '1.5'} is 1, {@code '1e2'} is 1, an out-of-range value is clamped (also to the
 *       largest value of a DECIMAL(p, s) or a DOUBLE); an invalid date is NULL; and it reads many
 *       strings as dates and times that Calcite rejects ({@code '10:11:12'} is the DATE 2010-11-12,
 *       {@code '2024-02-29'} the TIME 00:20:24, {@code '2023-02-03abc'} 2023-02-03).
 *   <li>DuckDB rounds a string with a fraction or an exponent to an integer ({@code CAST('1.5' AS
 *       INTEGER)} is 2, {@code '1e2'} is 100), reads {@code '1_000'} as a DECIMAL or DOUBLE and
 *       {@code 'inf'} as a DOUBLE.
 *   <li>Postgres reads {@code '0x1A'} and {@code '1_000'} as numbers and {@code 'inf'} as a DOUBLE.
 *   <li>Every warehouse, H2 included, reads dates and timestamps in formats Calcite rejects, such as
 *       {@code '20240229'}, {@code '2023/02/03'}, {@code '2023-02-03T10:11:12'} or one with a time
 *       zone, some of them to a different value.
 * </ul>
 *
 * <p>In the dialects' {@code prepareUnparse}, where types are known, such a cast becomes {@code CASE
 * WHEN s IS NULL THEN NULL WHEN <s is valid> THEN CAST(s AS type) ELSE <error> END}, the error a
 * {@link WarehouseError} (on H2 and Postgres, the message itself cast to the type). A string is valid when it matches the type's {@link CastFormats} pattern
 * and, on MySQL:
 *
 * <ul>
 *   <li>for a date or time type, its cast is not NULL (MySQL's verdict on a day that does not
 *       exist);
 *   <li>for DECIMAL(p, s), its value read as a DECIMAL(65, w) with w > s, {@code ABS(CAST(s AS
 *       DECIMAL(65, w)))}, is below 10^(p - s) - 0.5 * 10^-s, so that it does not round to a value
 *       with more than p - s integer digits. MySQL clamps too large a value, also when it reads it
 *       as a DECIMAL(65, w), to a value that fails the check. A string with more than w fractional
 *       digits within 0.5 * 10^-w of the bound fails although it rounds into range;
 *   <li>for a floating-point type, the absolute value of its cast is below the largest DOUBLE:
 *       Calcite's result for a larger value is infinite, which MySQL cannot return (a string that is
 *       exactly the largest DOUBLE fails).
 * </ul>
 *
 * <p>For an integer type on MySQL and DuckDB the string must be an optional sign and up to 19
 * significant digits (after any leading zeros), with optional surrounding whitespace, and its value,
 * compared as a {@code DECIMAL(38, 0)}, must lie within the type's range: {@code CASE WHEN s IS NULL
 * THEN NULL WHEN NOT <pattern> THEN <error> WHEN CAST(s AS DECIMAL(38, 0)) BETWEEN <min> AND <max>
 * THEN CAST(s AS type) ELSE <error> END}. The pattern is tested first, so the DECIMAL cast only sees
 * digits. Postgres checks the range itself. H2 reads numbers as Calcite does and is not guarded.
 */
final class StringCastGuard {

    /** MySQL's largest DECIMAL precision and scale. */
    private static final int MYSQL_MAX_PRECISION = 65;

    private static final int MYSQL_MAX_SCALE = 30;

    /** Builds the guard; its DECIMALs go up to MySQL's 65 digits, so a bound of any target fits. */
    private static final RexBuilder REX = new RexBuilder(new JavaTypeFactoryImpl(new RelDataTypeSystemImpl() {
        @Override
        public int getMaxPrecision(SqlTypeName typeName) {
            return typeName == SqlTypeName.DECIMAL ? MYSQL_MAX_PRECISION : super.getMaxPrecision(typeName);
        }

        @Override
        public int getMaxScale(SqlTypeName typeName) {
            return typeName == SqlTypeName.DECIMAL ? MYSQL_MAX_PRECISION : super.getMaxScale(typeName);
        }
    }));

    /** Precision of the DECIMAL an integer string is range-checked as; holds any 19-digit value. */
    private static final int RANGE_PRECISION = 38;

    /** Smallest and largest value of each integer type. */
    private static final Map<SqlTypeName, BigDecimal[]> INTEGER_BOUNDS = Map.of(
            SqlTypeName.TINYINT, bounds(Byte.MIN_VALUE, Byte.MAX_VALUE),
            SqlTypeName.SMALLINT, bounds(Short.MIN_VALUE, Short.MAX_VALUE),
            SqlTypeName.INTEGER, bounds(Integer.MIN_VALUE, Integer.MAX_VALUE),
            SqlTypeName.BIGINT, bounds(Long.MIN_VALUE, Long.MAX_VALUE));

    private static final BigDecimal LARGEST_DOUBLE = new BigDecimal(Double.toString(Double.MAX_VALUE));

    private static final String MESSAGE = "Invalid character value for CAST to %s: ";

    /** The cast inside the guard; a distinct operator so the guard is not applied to it again. */
    private static final SqlCastFunction GUARDED_CAST = new SqlCastFunction();

    private StringCastGuard() {}

    /**
     * {@code rex} guarded when it is a cast of a character string that {@code engine} would turn
     * into a wrong value instead of failing; otherwise {@code rex} itself.
     */
    static RexNode prepare(RexNode rex, TargetEngine engine) {
        if (!(rex instanceof RexCall call) || call.getOperator() != SqlStdOperatorTable.CAST) return rex;
        if (call.getOperands().size() != 1) return rex;
        RexNode value = call.getOperands().get(0);
        if (!SqlTypeFamily.CHARACTER.contains(value.getType())) return DecimalCastGuard.prepare(call, engine);
        RelDataType target = call.getType();
        Check check = check(target.getSqlTypeName(), engine);
        if (check == null) return rex;
        RexNode cast = REX.makeCall(target, GUARDED_CAST, List.of(NumericTruncation.operand(value, target, engine)));
        RexNode matches = REX.makeCall(
                bool(),
                CastFormats.matcher(engine),
                List.of(value, REX.makeLiteral(CastFormats.pattern(check.pattern(), engine))));
        String message =
                String.format(Locale.ROOT, MESSAGE, target.getSqlTypeName().getName());
        RexNode error = error(engine, message, value, target);
        RexNode isNull = REX.makeCall(SqlStdOperatorTable.IS_NULL, value);
        RexNode nullValue = REX.makeNullLiteral(target);
        if (check.extra() == Extra.INTEGER_RANGE) {
            RexNode invalid = REX.makeCall(SqlStdOperatorTable.NOT, matches);
            return REX.makeCall(
                    target,
                    SqlStdOperatorTable.CASE,
                    List.of(isNull, nullValue, invalid, error, inRange(value, target.getSqlTypeName()), cast, error));
        }
        List<RexNode> conditions = new ArrayList<>(List.of(matches));
        switch (check.extra()) {
            case CAST_NOT_NULL -> conditions.add(REX.makeCall(SqlStdOperatorTable.IS_NOT_NULL, cast));
            case DECIMAL_RANGE -> conditions.add(decimalInRange(value, target));
            case FINITE -> conditions.add(below(cast, REX.makeApproxLiteral(LARGEST_DOUBLE)));
            default -> {}
        }
        RexNode valid = RexUtil.composeConjunction(REX, conditions);
        return REX.makeCall(target, SqlStdOperatorTable.CASE, List.of(isNull, nullValue, valid, cast, error));
    }

    /**
     * An expression of type {@code target} that fails with {@code message} and {@code value}: on H2
     * and Postgres the message cast to {@code target}, {@code CAST(message || value AS target)},
     * which neither reads as a value and whose type matches the other branches of the CASE;
     * elsewhere a {@link WarehouseError}.
     */
    private static RexNode error(TargetEngine engine, String message, RexNode value, RelDataType target) {
        RexNode text = REX.makeLiteral(message);
        if (engine != TargetEngine.H2 && engine != TargetEngine.POSTGRES)
            return REX.makeCall(target, WarehouseError.function(engine, target), List.of(text, value));
        RexNode concat = REX.makeCall(SqlStdOperatorTable.CONCAT, text, value);
        return REX.makeCall(target, GUARDED_CAST, List.of(concat));
    }

    /**
     * Whether a dialect may write {@code cast}, an operand of a comparison, as its operand alone and
     * leave the conversion to the warehouse (Calcite's {@code SqlDialect#supportsImplicitTypeCoercion}
     * allows it for any character operand): only for a character operand that is a literal, whose
     * cast Calcite has already checked, or whose target is itself a character type. A column's
     * string compared with a number or a date keeps its (guarded) cast; MySQL and H2 would otherwise
     * compare the string natively, so {@code s = 1} matches {@code '1abc'} on MySQL and {@code s =
     * DATE '2024-02-29'} matches {@code '20240229'} on H2.
     */
    static boolean allowsImplicitCoercion(RexCall cast) {
        RexNode operand = cast.getOperands().get(0);
        if (!SqlTypeUtil.isCharacter(operand.getType())) return false;
        return RexUtil.isLiteral(operand, false) || SqlTypeUtil.isCharacter(cast.getType());
    }

    /** {@code CAST(value AS DECIMAL(38, 0)) BETWEEN <min> AND <max>} for integer type {@code type}. */
    private static RexNode inRange(RexNode value, SqlTypeName type) {
        RelDataType decimal = REX.getTypeFactory().createSqlType(SqlTypeName.DECIMAL, RANGE_PRECISION, 0);
        RexNode number = REX.makeCall(decimal, decimalCast(RANGE_PRECISION, 0), List.of(value));
        BigDecimal[] bounds = INTEGER_BOUNDS.get(type);
        return REX.makeCall(
                SqlStdOperatorTable.AND,
                REX.makeCall(
                        SqlStdOperatorTable.GREATER_THAN_OR_EQUAL, number, REX.makeExactLiteral(bounds[0], decimal)),
                REX.makeCall(SqlStdOperatorTable.LESS_THAN_OR_EQUAL, number, REX.makeExactLiteral(bounds[1], decimal)));
    }

    /**
     * {@code ABS(CAST(value AS DECIMAL(65, w))) < bound}: {@code value} rounds to a value that fits
     * {@code target}, a DECIMAL(p, s) (see the class comment).
     */
    private static RexNode decimalInRange(RexNode value, RelDataType target) {
        int integerDigits = target.getPrecision() - target.getScale();
        int scale = target.getScale();
        int wideScale = Math.max(scale, Math.min(MYSQL_MAX_SCALE, MYSQL_MAX_PRECISION - 1 - integerDigits));
        BigDecimal limit = BigDecimal.TEN.pow(integerDigits);
        BigDecimal bound =
                wideScale > scale ? limit.subtract(new BigDecimal("5").scaleByPowerOfTen(-scale - 1)) : limit;
        RelDataType wide = REX.getTypeFactory().createSqlType(SqlTypeName.DECIMAL, MYSQL_MAX_PRECISION, wideScale);
        RexNode number = REX.makeCall(wide, decimalCast(MYSQL_MAX_PRECISION, wideScale), List.of(value));
        return below(number, REX.makeExactLiteral(bound));
    }

    /** {@code ABS(number) < bound}. */
    private static RexNode below(RexNode number, RexNode bound) {
        return REX.makeCall(SqlStdOperatorTable.LESS_THAN, REX.makeCall(SqlStdOperatorTable.ABS, number), bound);
    }

    /** How a string is checked before it is cast to {@code type} on {@code engine}, or null if not. */
    private static @Nullable Check check(SqlTypeName type, TargetEngine engine) {
        return switch (engine) {
            case MYSQL ->
                switch (type) {
                    case TINYINT, SMALLINT, INTEGER, BIGINT -> new Check(CastFormats.INTEGER, Extra.INTEGER_RANGE);
                    case DECIMAL -> new Check(CastFormats.NUMBER, Extra.DECIMAL_RANGE);
                    case FLOAT, REAL, DOUBLE -> new Check(CastFormats.NUMBER, Extra.FINITE);
                    default -> datetime(type, Extra.CAST_NOT_NULL);
                };
            case DUCKDB ->
                switch (type) {
                    case TINYINT, SMALLINT, INTEGER, BIGINT -> new Check(CastFormats.INTEGER, Extra.INTEGER_RANGE);
                    default -> numberOrDatetime(type);
                };
            case POSTGRES ->
                switch (type) {
                    case TINYINT, SMALLINT, INTEGER, BIGINT -> new Check(CastFormats.DIGITS, Extra.NONE);
                    default -> numberOrDatetime(type);
                };
            case H2 -> datetime(type, Extra.NONE);
            case OTHER -> null;
        };
    }

    private static @Nullable Check numberOrDatetime(SqlTypeName type) {
        return switch (type) {
            case DECIMAL -> new Check(CastFormats.NUMBER, Extra.NONE);
            case FLOAT, REAL, DOUBLE -> new Check(CastFormats.FLOATING, Extra.NONE);
            default -> datetime(type, Extra.NONE);
        };
    }

    private static @Nullable Check datetime(SqlTypeName type, Extra extra) {
        return switch (type) {
            case DATE -> new Check(CastFormats.DATE, extra);
            case TIME -> new Check(CastFormats.TIME, extra);
            case TIMESTAMP -> new Check(CastFormats.TIMESTAMP, extra);
            default -> null;
        };
    }

    private static BigDecimal[] bounds(long min, long max) {
        return new BigDecimal[] {BigDecimal.valueOf(min), BigDecimal.valueOf(max)};
    }

    private static RelDataType bool() {
        return REX.getTypeFactory().createSqlType(SqlTypeName.BOOLEAN);
    }

    /**
     * {@code CAST(x AS DECIMAL(precision, scale))} as a function: Calcite drops a cast of a string
     * compared with a number when the dialect coerces types implicitly, and MySQL would then compare
     * the string as a DOUBLE, which cannot tell 9223372036854775807 from 9223372036854775808. The
     * type is written as given, beyond the type system's DECIMAL precision.
     */
    private static SqlFunction decimalCast(int precision, int scale) {
        return new SqlFunction(
                "CAST", SqlKind.OTHER_FUNCTION, ReturnTypes.ARG0, null, OperandTypes.ANY, SqlFunctionCategory.NUMERIC) {
            @Override
            public void unparse(SqlWriter writer, SqlCall call, int leftPrec, int rightPrec) {
                SqlWriter.Frame frame = writer.startFunCall("CAST");
                call.operand(0).unparse(writer, 0, 0);
                writer.sep("AS");
                writer.keyword("DECIMAL(" + precision + ", " + scale + ")");
                writer.endFunCall(frame);
            }
        };
    }

    /** What, besides the pattern, a string must pass. */
    private enum Extra {
        NONE,
        /** The integer type's range, tested after the pattern. */
        INTEGER_RANGE,
        /** MySQL: the DECIMAL(p, s) range. */
        DECIMAL_RANGE,
        /** MySQL: a finite DOUBLE. */
        FINITE,
        /** MySQL: the cast is not NULL. */
        CAST_NOT_NULL
    }

    private record Check(String pattern, Extra extra) {}
}
