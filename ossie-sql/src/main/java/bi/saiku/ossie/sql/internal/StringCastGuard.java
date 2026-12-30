/*
 *   Copyright 2026 Spicule Ltd
 *   Apache License, Version 2.0.
 */
package bi.saiku.ossie.sql.internal;

import bi.saiku.ossie.sql.OssieSql2026Rewriter.TargetEngine;
import java.math.BigDecimal;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import org.apache.calcite.jdbc.JavaTypeFactoryImpl;
import org.apache.calcite.rel.type.RelDataType;
import org.apache.calcite.rex.RexBuilder;
import org.apache.calcite.rex.RexCall;
import org.apache.calcite.rex.RexNode;
import org.apache.calcite.sql.SqlCall;
import org.apache.calcite.sql.SqlFunction;
import org.apache.calcite.sql.SqlFunctionCategory;
import org.apache.calcite.sql.SqlKind;
import org.apache.calcite.sql.SqlOperator;
import org.apache.calcite.sql.SqlWriter;
import org.apache.calcite.sql.fun.SqlCastFunction;
import org.apache.calcite.sql.fun.SqlStdOperatorTable;
import org.apache.calcite.sql.type.OperandTypes;
import org.apache.calcite.sql.type.ReturnTypes;
import org.apache.calcite.sql.type.SqlTypeFamily;
import org.apache.calcite.sql.type.SqlTypeName;
import org.checkerframework.checker.nullness.qual.Nullable;

/**
 * Makes a cast of a character string to a number or a datetime fail on the warehouse when the
 * string is not a valid value of the target type, as it does in Calcite, in standard SQL and on H2
 * (the spec's {@code TRY_CAST} "Returns NULL on failure", core-spec/expression_language.md,
 * so {@code CAST} must not).
 *
 * <ul>
 *   <li>MySQL casts any string to a number without an error: {@code CAST('abc' AS SIGNED)} is 0,
 *       {@code '1.5'} is 1, {@code '1e2'} is 1, an out-of-range value is clamped; and an invalid date
 *       is NULL. Each warns, which no caller sees.
 *   <li>DuckDB rounds a string with a fraction or an exponent to an integer ({@code CAST('1.5' AS
 *       INTEGER)} is 2, {@code '1e2'} is 100), where Calcite rejects it, reads {@code '1_000'} as a
 *       number and {@code 'inf'} as infinity.
 *   <li>Postgres reads {@code '0x1A'}, {@code '0o17'}, {@code '0b101'} and {@code '1_000'} as
 *       numbers, and {@code 'inf'} as infinity.
 *   <li>MySQL and MariaDB clamp a string beyond a DECIMAL's or a floating-point type's range to its
 *       largest value ({@code CAST('123456789' AS DECIMAL(10, 2))} is 99999999.99, {@code '1e400'}
 *       to DOUBLE 1.7976931348623157E308; Calcite fails, or gives Infinity).
 * </ul>
 *
 * <p>In the dialects' {@code prepareUnparse}, where types are known, such a cast becomes {@code CASE
 * WHEN s IS NULL THEN NULL WHEN <s is valid> THEN CAST(s AS type) ELSE <error> END}, the error a
 * {@link WarehouseError}. For a DECIMAL or floating-point type a string is valid when it is a
 * decimal number with an optional exponent and optional surrounding whitespace, which is what
 * Calcite accepts, or for a floating-point type {@code NaN} or {@code Infinity} except on MySQL,
 * which has neither ({@link NumberPatterns}). On MySQL its value must also be in range: {@code
 * |v| < 10^(p - s)} for DECIMAL(p, s), below the largest DOUBLE or no larger than the largest REAL.
 * For a date or time type (MySQL) the cast itself decides: a non-NULL string whose cast is NULL
 * fails.
 *
 * <p>For an integer type the string must be an optional sign and up to 19 significant digits (after
 * any leading zeros), with optional surrounding whitespace, and its value, compared as a {@code
 * DECIMAL(38, 0)}, must lie within the type's range: {@code CASE WHEN s IS NULL THEN NULL WHEN NOT
 * <pattern> THEN <error> WHEN CAST(s AS DECIMAL(38, 0)) BETWEEN <min> AND <max> THEN CAST(s AS
 * type) ELSE <error> END}. The pattern is tested first, so the DECIMAL cast only sees digits.
 */
final class StringCastGuard {

    private static final RexBuilder REX = new RexBuilder(new JavaTypeFactoryImpl());

    /** Precision of the DECIMAL an integer string is range-checked as; holds any 19-digit value. */
    private static final int RANGE_PRECISION = 38;

    /** Smallest and largest value of each integer type. */
    private static final Map<SqlTypeName, BigDecimal[]> INTEGER_BOUNDS = Map.of(
            SqlTypeName.TINYINT, bounds(Byte.MIN_VALUE, Byte.MAX_VALUE),
            SqlTypeName.SMALLINT, bounds(Short.MIN_VALUE, Short.MAX_VALUE),
            SqlTypeName.INTEGER, bounds(Integer.MIN_VALUE, Integer.MAX_VALUE),
            SqlTypeName.BIGINT, bounds(Long.MIN_VALUE, Long.MAX_VALUE));

    private static final String MESSAGE = "Invalid character value for CAST to %s: ";

    private static final String RANGE_MESSAGE = "Numeric value out of range for CAST to %s: ";

    /** The cast inside the guard; a distinct operator so the guard is not applied to it again. */
    private static final SqlCastFunction GUARDED_CAST = new SqlCastFunction();

    /**
     * {@code CAST(s AS DECIMAL(38, 0))} for the range check, as a function: Calcite drops a cast of a
     * string compared with a number when the dialect coerces types implicitly (MySQL), and MySQL
     * would then compare the string as a DOUBLE, which cannot tell 9223372036854775807 from
     * 9223372036854775808.
     */
    private static final SqlFunction DECIMAL_38 = castAs("DECIMAL(" + RANGE_PRECISION + ", 0)");

    /**
     * MySQL: {@code CAST(s AS DECIMAL(65, 20))} for the range check of a DECIMAL: 45 integer digits,
     * more than any DECIMAL Calcite types; MySQL clamps a larger value to 45 nines, still out of range.
     */
    private static final SqlFunction MYSQL_DECIMAL_65 = castAs("DECIMAL(65, 20)");

    /** MySQL: {@code CAST(s AS DOUBLE)} for the range check of a floating-point type. */
    private static final SqlFunction MYSQL_DOUBLE = castAs("DOUBLE");

    /**
     * MySQL and MariaDB clamp a value beyond the type's range to its largest value ({@code '1e400'}
     * to 1.7976931348623157E308) where Calcite gives Infinity; such a string fails. The largest
     * DOUBLE itself fails too: it cannot be told from a clamped value.
     */
    private static final BigDecimal DOUBLE_LIMIT = new BigDecimal(Double.MAX_VALUE);

    private static final BigDecimal REAL_LIMIT = new BigDecimal(Float.MAX_VALUE);

    /** {@code (value REGEXP pattern)}: MariaDB, which shares the MySQL dialect, has no REGEXP_LIKE. */
    private static final SqlFunction MYSQL_REGEXP =
            new SqlFunction(
                    "REGEXP",
                    SqlKind.OTHER_FUNCTION,
                    ReturnTypes.BOOLEAN_NULLABLE,
                    null,
                    OperandTypes.STRING_STRING,
                    SqlFunctionCategory.STRING) {
                @Override
                public void unparse(SqlWriter writer, SqlCall call, int leftPrec, int rightPrec) {
                    SqlWriter.Frame frame = writer.startList("(", ")");
                    call.operand(0).unparse(writer, 0, 0);
                    writer.sep("REGEXP");
                    call.operand(1).unparse(writer, 0, 0);
                    writer.endList(frame);
                }
            };

    private static final SqlFunction DUCKDB_REGEXP_MATCHES = booleanFunction("REGEXP_MATCHES");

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
        RexNode isNull = REX.makeCall(SqlStdOperatorTable.IS_NULL, value);
        RexNode nullValue = REX.makeNullLiteral(target);
        RexNode error = error(MESSAGE, target, value, engine);
        if (check == Check.NOT_NULL) {
            RexNode valid = REX.makeCall(SqlStdOperatorTable.IS_NOT_NULL, cast);
            return REX.makeCall(target, SqlStdOperatorTable.CASE, List.of(isNull, nullValue, valid, cast, error));
        }
        RexNode matches = REX.makeCall(bool(), regexp(engine), List.of(value, REX.makeLiteral(check.pattern(engine))));
        RexNode invalid = REX.makeCall(SqlStdOperatorTable.NOT, matches);
        RexNode inRange = inRange(check, value, target, engine);
        if (inRange == null) {
            return REX.makeCall(target, SqlStdOperatorTable.CASE, List.of(isNull, nullValue, invalid, error, cast));
        }
        RexNode outOfRange = error(check == Check.INTEGER ? MESSAGE : RANGE_MESSAGE, target, value, engine);
        return REX.makeCall(
                target,
                SqlStdOperatorTable.CASE,
                List.of(isNull, nullValue, invalid, error, inRange, cast, outOfRange));
    }

    private static RexNode error(String message, RelDataType target, RexNode value, TargetEngine engine) {
        String text = String.format(Locale.ROOT, message, typeName(target));
        return REX.makeCall(target, WarehouseError.function(engine, target), List.of(REX.makeLiteral(text), value));
    }

    private static String typeName(RelDataType type) {
        return type.getSqlTypeName() == SqlTypeName.DECIMAL
                ? "DECIMAL(" + type.getPrecision() + ", " + type.getScale() + ")"
                : type.getSqlTypeName().getName();
    }

    /**
     * The condition a valid string's value must meet, or null if the warehouse fails by itself:
     * within an integer type's range; on MySQL, within a DECIMAL's range ({@code |v| < 10^(p - s)},
     * as Calcite truncates the fraction) or a floating-point type's.
     */
    private static @Nullable RexNode inRange(Check check, RexNode value, RelDataType target, TargetEngine engine) {
        if (check == Check.INTEGER) return inRange(value, target.getSqlTypeName());
        if (engine != TargetEngine.MYSQL) return null;
        if (check == Check.DECIMAL) {
            RelDataType wide = REX.getTypeFactory().createSqlType(SqlTypeName.DECIMAL, 65, 20);
            BigDecimal limit = BigDecimal.TEN.pow(target.getPrecision() - target.getScale());
            return below(REX.makeCall(wide, MYSQL_DECIMAL_65, List.of(value)), limit, true);
        }
        RelDataType dbl = REX.getTypeFactory().createSqlType(SqlTypeName.DOUBLE);
        RexNode number = REX.makeCall(dbl, MYSQL_DOUBLE, List.of(value));
        return target.getSqlTypeName() == SqlTypeName.REAL
                ? below(number, REAL_LIMIT, false)
                : below(number, DOUBLE_LIMIT, true);
    }

    /** {@code ABS(number) < limit}, or {@code <=} when not {@code strict}. */
    private static RexNode below(RexNode number, BigDecimal limit, boolean strict) {
        RexNode abs = REX.makeCall(SqlStdOperatorTable.ABS, number);
        RexNode bound = REX.makeExactLiteral(limit);
        return REX.makeCall(
                strict ? SqlStdOperatorTable.LESS_THAN : SqlStdOperatorTable.LESS_THAN_OR_EQUAL, abs, bound);
    }

    /** {@code CAST(value AS DECIMAL(38, 0)) BETWEEN <min> AND <max>} for integer type {@code type}. */
    private static RexNode inRange(RexNode value, SqlTypeName type) {
        RelDataType decimal = REX.getTypeFactory().createSqlType(SqlTypeName.DECIMAL, RANGE_PRECISION, 0);
        RexNode number = REX.makeCall(decimal, DECIMAL_38, List.of(value));
        BigDecimal[] bounds = INTEGER_BOUNDS.get(type);
        return REX.makeCall(
                SqlStdOperatorTable.AND,
                REX.makeCall(
                        SqlStdOperatorTable.GREATER_THAN_OR_EQUAL, number, REX.makeExactLiteral(bounds[0], decimal)),
                REX.makeCall(SqlStdOperatorTable.LESS_THAN_OR_EQUAL, number, REX.makeExactLiteral(bounds[1], decimal)));
    }

    /** How a string is checked before it is cast to {@code type} on {@code engine}, or null if not. */
    private static @Nullable Check check(SqlTypeName type, TargetEngine engine) {
        boolean mysql = engine == TargetEngine.MYSQL;
        if (!mysql && engine != TargetEngine.DUCKDB && engine != TargetEngine.POSTGRES) return null;
        return switch (type) {
            case TINYINT, SMALLINT, INTEGER, BIGINT -> Check.INTEGER;
            case DECIMAL -> Check.DECIMAL;
            case FLOAT, REAL, DOUBLE -> Check.FLOATING;
            case DATE, TIME, TIMESTAMP -> mysql ? Check.NOT_NULL : null;
            default -> null;
        };
    }

    private static BigDecimal[] bounds(long min, long max) {
        return new BigDecimal[] {BigDecimal.valueOf(min), BigDecimal.valueOf(max)};
    }

    private static SqlOperator regexp(TargetEngine engine) {
        return switch (engine) {
            case MYSQL -> MYSQL_REGEXP;
            case DUCKDB -> DUCKDB_REGEXP_MATCHES;
            default -> SqlStdOperatorTable.POSIX_REGEX_CASE_SENSITIVE;
        };
    }

    /** {@code CAST(value AS sqlType)}, written as is: a function, so Calcite keeps it. */
    private static SqlFunction castAs(String sqlType) {
        return new SqlFunction(
                "CAST", SqlKind.OTHER_FUNCTION, ReturnTypes.ARG0, null, OperandTypes.ANY, SqlFunctionCategory.NUMERIC) {
            @Override
            public void unparse(SqlWriter writer, SqlCall call, int leftPrec, int rightPrec) {
                SqlWriter.Frame frame = writer.startFunCall("CAST");
                call.operand(0).unparse(writer, 0, 0);
                writer.sep("AS");
                writer.keyword(sqlType);
                writer.endFunCall(frame);
            }
        };
    }

    private static RelDataType bool() {
        return REX.getTypeFactory().createSqlType(SqlTypeName.BOOLEAN);
    }

    private static SqlFunction booleanFunction(String name) {
        return new SqlFunction(
                name,
                SqlKind.OTHER_FUNCTION,
                ReturnTypes.BOOLEAN_NULLABLE,
                null,
                OperandTypes.STRING_STRING,
                SqlFunctionCategory.STRING);
    }

    private enum Check {
        INTEGER,
        DECIMAL,
        FLOATING,
        NOT_NULL;

        /** The pattern a valid string matches on {@code engine} ({@link NumberPatterns}). */
        String pattern(TargetEngine engine) {
            return switch (this) {
                case INTEGER -> NumberPatterns.integer(engine);
                case DECIMAL -> NumberPatterns.decimal(engine);
                case FLOATING -> NumberPatterns.floating(engine);
                case NOT_NULL -> throw new IllegalStateException("no pattern");
            };
        }
    }
}
