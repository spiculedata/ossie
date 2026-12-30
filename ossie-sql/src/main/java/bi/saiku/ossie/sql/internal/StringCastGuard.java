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
import org.apache.calcite.sql.fun.SqlCastFunction;
import org.apache.calcite.sql.fun.SqlStdOperatorTable;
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
 *   <li>for a timestamp, a value Calcite rounds to milliseconds into year 10000 fails: MySQL
 *       returns NULL for it;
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
 *
 * <p>A DECIMAL's pattern on MySQL and DuckDB accepts at most p - s integer digits and no exponent
 * (their casts round, so the value is converted from its digits, {@link CastConversions}); a
 * DECIMAL, TIME or TIMESTAMP is converted as {@link CastConversions} describes on every warehouse.
 * A time Calcite rounds to 24:00:00 ({@code '23:59:59.9995'}) fails on every warehouse.
 */
final class StringCastGuard {

    /** MySQL's largest DECIMAL precision. */
    private static final int MYSQL_MAX_PRECISION = 65;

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

    /**
     * A time Calcite rounds to 24:00:00, which it keeps as such (it is not equal to 00:00:00) and
     * no warehouse has (MySQL: 24:00:00 is a valid TIME, not midnight).
     */
    private static final CastFormats.Format TIME_CARRY = new CastFormats.Format("23:59:59[.]999[5-9]", false);

    /** A timestamp Calcite rounds into year 10000, where MySQL returns NULL. */
    private static final CastFormats.Format TIMESTAMP_CARRY =
            new CastFormats.Format("9999-12-31 23:59:59[.]999[5-9]", false);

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
        if (engine == TargetEngine.OTHER) return rex;
        CastConversions.Conversion conversion = CastConversions.convert(REX, value, target, engine, GUARDED_CAST);
        Check check = check(target, engine);
        if (check == null) return conversion == null ? rex : conversion.value();
        RexNode plainCast = conversion == null ? REX.makeCall(target, GUARDED_CAST, List.of(value)) : conversion.cast();
        RexNode cast = conversion == null ? plainCast : conversion.value();
        RexNode matches = matches(value, CastFormats.pattern(check.format(), engine), engine);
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
            case CAST_NOT_NULL -> conditions.add(REX.makeCall(SqlStdOperatorTable.IS_NOT_NULL, plainCast));
            case FINITE -> conditions.add(below(cast, REX.makeApproxLiteral(LARGEST_DOUBLE)));
            default -> {}
        }
        CastFormats.Format carry = carry(target, engine);
        if (carry != null) {
            RexNode carries = matches(value, CastFormats.prefix(carry, engine), engine);
            conditions.add(REX.makeCall(SqlStdOperatorTable.NOT, carries));
        }
        RexNode valid = RexUtil.composeConjunction(REX, conditions);
        return REX.makeCall(target, SqlStdOperatorTable.CASE, List.of(isNull, nullValue, valid, cast, error));
    }

    private static RexNode matches(RexNode value, String pattern, TargetEngine engine) {
        return REX.makeCall(bool(), CastFormats.matcher(engine), List.of(value, REX.makeLiteral(pattern)));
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
        RexNode number =
                REX.makeCall(decimal, CastConversions.castAs("DECIMAL(" + RANGE_PRECISION + ", 0)"), List.of(value));
        BigDecimal[] bounds = INTEGER_BOUNDS.get(type);
        return REX.makeCall(
                SqlStdOperatorTable.AND,
                REX.makeCall(
                        SqlStdOperatorTable.GREATER_THAN_OR_EQUAL, number, REX.makeExactLiteral(bounds[0], decimal)),
                REX.makeCall(SqlStdOperatorTable.LESS_THAN_OR_EQUAL, number, REX.makeExactLiteral(bounds[1], decimal)));
    }

    /** {@code ABS(number) < bound}. */
    private static RexNode below(RexNode number, RexNode bound) {
        return REX.makeCall(SqlStdOperatorTable.LESS_THAN, REX.makeCall(SqlStdOperatorTable.ABS, number), bound);
    }

    /** How a string is checked before it is cast to {@code target} on {@code engine}, or null if not. */
    private static @Nullable Check check(RelDataType target, TargetEngine engine) {
        SqlTypeName type = target.getSqlTypeName();
        CastFormats.Format digits = CastFormats.decimal(target.getPrecision() - target.getScale());
        return switch (engine) {
            case MYSQL ->
                switch (type) {
                    case TINYINT, SMALLINT, INTEGER, BIGINT -> new Check(CastFormats.INTEGER, Extra.INTEGER_RANGE);
                    case DECIMAL -> new Check(digits, Extra.NONE);
                    case FLOAT, REAL, DOUBLE -> new Check(CastFormats.NUMBER, Extra.FINITE);
                    default -> datetime(type, Extra.CAST_NOT_NULL);
                };
            case DUCKDB ->
                switch (type) {
                    case TINYINT, SMALLINT, INTEGER, BIGINT -> new Check(CastFormats.INTEGER, Extra.INTEGER_RANGE);
                    case DECIMAL -> new Check(digits, Extra.NONE);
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

    /**
     * The values of {@code target} that fail because of the millisecond Calcite rounds up, or null;
     * none below precision 3, which truncates ({@link CastConversions}).
     */
    private static CastFormats.@Nullable Format carry(RelDataType target, TargetEngine engine) {
        SqlTypeName type = target.getSqlTypeName();
        boolean isTemporal = type == SqlTypeName.TIME || type == SqlTypeName.TIMESTAMP;
        if (isTemporal && CastConversions.keptDigits(target) < 3) return null;
        if (type == SqlTypeName.TIME) return TIME_CARRY;
        return type == SqlTypeName.TIMESTAMP && engine == TargetEngine.MYSQL ? TIMESTAMP_CARRY : null;
    }

    private static BigDecimal[] bounds(long min, long max) {
        return new BigDecimal[] {BigDecimal.valueOf(min), BigDecimal.valueOf(max)};
    }

    private static RelDataType bool() {
        return REX.getTypeFactory().createSqlType(SqlTypeName.BOOLEAN);
    }

    /** What, besides the pattern, a string must pass. */
    private enum Extra {
        NONE,
        /** The integer type's range, tested after the pattern. */
        INTEGER_RANGE,
        /** MySQL: a finite DOUBLE. */
        FINITE,
        /** MySQL: the cast is not NULL, and Calcite's milliseconds do not carry out of range. */
        CAST_NOT_NULL
    }

    private record Check(CastFormats.Format format, Extra extra) {}
}
