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
import java.util.Objects;
import org.apache.calcite.jdbc.JavaTypeFactoryImpl;
import org.apache.calcite.rel.type.RelDataType;
import org.apache.calcite.rex.RexBuilder;
import org.apache.calcite.rex.RexCall;
import org.apache.calcite.rex.RexNode;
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
import org.checkerframework.checker.nullness.qual.Nullable;

/**
 * Makes a cast of a character string to a number or a datetime fail on the warehouse when the
 * string is not a valid value of the target type, as it does in Calcite, in standard SQL and on H2
 * and Postgres (the spec's {@code TRY_CAST} "Returns NULL on failure", core-spec/expression_language.md,
 * so {@code CAST} must not).
 *
 * <ul>
 *   <li>MySQL casts any string to a number without an error: {@code CAST('abc' AS SIGNED)} is 0,
 *       {@code '1.5'} is 1, {@code '1e2'} is 1, an out-of-range value is clamped; and an invalid date
 *       is NULL. Each warns, which no caller sees.
 *   <li>DuckDB rounds a string with a fraction or an exponent to an integer ({@code CAST('1.5' AS
 *       INTEGER)} is 2, {@code '1e2'} is 100), where Calcite rejects it.
 * </ul>
 *
 * <p>In the dialects' {@code prepareUnparse}, where types are known, such a cast becomes {@code CASE
 * WHEN s IS NULL THEN NULL WHEN <s is valid> THEN CAST(s AS type) ELSE <error> END}, the error a
 * {@link WarehouseError}. For a DECIMAL or floating-point type a string is valid when it is a
 * decimal number with an optional exponent and optional surrounding whitespace, which is what
 * Calcite accepts (Calcite also accepts {@code NaN} and {@code Infinity} for DOUBLE; those fail
 * here). For a date or time type (MySQL) the cast itself decides: a non-NULL string whose cast is
 * NULL fails.
 *
 * <p>For an integer type the string must be an optional sign and up to 19 significant digits (after
 * any leading zeros), with optional surrounding whitespace, and its value, compared as a {@code
 * DECIMAL(38, 0)}, must lie within the type's range: {@code CASE WHEN s IS NULL THEN NULL WHEN NOT
 * <pattern> THEN <error> WHEN CAST(s AS DECIMAL(38, 0)) BETWEEN <min> AND <max> THEN CAST(s AS
 * type) ELSE <error> END}. The pattern is tested first, so the DECIMAL cast only sees digits.
 */
final class StringCastGuard {

    private static final RexBuilder REX = new RexBuilder(new JavaTypeFactoryImpl());

    private static final String INTEGER_PATTERN = "^[[:space:]]*[-+]?0*[0-9]{1,19}[[:space:]]*$";

    private static final String NUMBER_PATTERN =
            "^[[:space:]]*[-+]?([0-9]+[.]?[0-9]*|[.][0-9]+)([eE][-+]?[0-9]+)?[[:space:]]*$";

    /**
     * MySQL and MariaDB: the characters a cast skips before an integer (space and tab: MySQL 8.4
     * reads 0 for an integer after a newline, VT, FF or CR) and around any number (ASCII
     * whitespace). Each character is written as itself: {@code [[:space:]]} also matches NBSP and
     * other Unicode spaces, which the cast does not skip ({@code CAST(NBSP || '12' AS SIGNED)} is 0),
     * and {@code \v} is not VT in ICU. Every one is a character Calcite trims too.
     */
    private static final String MYSQL_INTEGER_LEAD = "[ \t]*";

    private static final String MYSQL_SPACE = "[ \t\n\u000b\f\r]*";

    /**
     * The end of the string: {@code \z}, not {@code $}, which in MySQL's ICU regular expressions also
     * matches before a final line terminator such as U+2028 or U+0085.
     */
    private static final String MYSQL_END = "\\z";

    private static final String MYSQL_INTEGER_PATTERN =
            "^" + MYSQL_INTEGER_LEAD + "[-+]?0*[0-9]{1,19}" + MYSQL_SPACE + MYSQL_END;

    private static final String MYSQL_NUMBER_PATTERN =
            "^" + MYSQL_SPACE + "[-+]?([0-9]+[.]?[0-9]*|[.][0-9]+)([eE][-+]?[0-9]+)?" + MYSQL_SPACE + MYSQL_END;

    /** Precision of the DECIMAL an integer string is range-checked as; holds any 19-digit value. */
    private static final int RANGE_PRECISION = 38;

    /** Smallest and largest value of each integer type. */
    private static final Map<SqlTypeName, BigDecimal[]> INTEGER_BOUNDS = Map.of(
            SqlTypeName.TINYINT, bounds(Byte.MIN_VALUE, Byte.MAX_VALUE),
            SqlTypeName.SMALLINT, bounds(Short.MIN_VALUE, Short.MAX_VALUE),
            SqlTypeName.INTEGER, bounds(Integer.MIN_VALUE, Integer.MAX_VALUE),
            SqlTypeName.BIGINT, bounds(Long.MIN_VALUE, Long.MAX_VALUE));

    private static final String MESSAGE = "Invalid character value for CAST to %s: ";

    /** The cast inside the guard; a distinct operator so the guard is not applied to it again. */
    private static final SqlCastFunction GUARDED_CAST = new SqlCastFunction();

    /**
     * {@code CAST(s AS DECIMAL(38, 0))} for the range check, as a function: Calcite drops a cast of a
     * string compared with a number when the dialect coerces types implicitly (MySQL), and MySQL
     * would then compare the string as a DOUBLE, which cannot tell 9223372036854775807 from
     * 9223372036854775808.
     */
    private static final SqlFunction DECIMAL_38 =
            new SqlFunction(
                    "CAST",
                    SqlKind.OTHER_FUNCTION,
                    ReturnTypes.ARG0,
                    null,
                    OperandTypes.ANY,
                    SqlFunctionCategory.NUMERIC) {
                @Override
                public void unparse(SqlWriter writer, SqlCall call, int leftPrec, int rightPrec) {
                    SqlWriter.Frame frame = writer.startFunCall("CAST");
                    call.operand(0).unparse(writer, 0, 0);
                    writer.sep("AS");
                    writer.keyword("DECIMAL(" + RANGE_PRECISION + ", 0)");
                    writer.endFunCall(frame);
                }
            };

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
        if (!SqlTypeFamily.CHARACTER.contains(value.getType())) return rex;
        RelDataType target = call.getType();
        Check check = check(target.getSqlTypeName(), engine);
        if (check == null) return rex;
        RexNode cast = REX.makeCall(target, GUARDED_CAST, List.of(value));
        RexNode valid = check == Check.NOT_NULL
                ? REX.makeCall(SqlStdOperatorTable.IS_NOT_NULL, cast)
                : REX.makeCall(bool(), regexp(engine), List.of(value, REX.makeLiteral(check.pattern(engine))));
        String message =
                String.format(Locale.ROOT, MESSAGE, target.getSqlTypeName().getName());
        RexNode error =
                REX.makeCall(target, WarehouseError.function(engine, target), List.of(REX.makeLiteral(message), value));
        RexNode isNull = REX.makeCall(SqlStdOperatorTable.IS_NULL, value);
        RexNode nullValue = REX.makeNullLiteral(target);
        if (check != Check.INTEGER) {
            return REX.makeCall(target, SqlStdOperatorTable.CASE, List.of(isNull, nullValue, valid, cast, error));
        }
        RexNode invalid = REX.makeCall(SqlStdOperatorTable.NOT, valid);
        return REX.makeCall(
                target,
                SqlStdOperatorTable.CASE,
                List.of(isNull, nullValue, invalid, error, inRange(value, target.getSqlTypeName()), cast, error));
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
        if (!mysql && engine != TargetEngine.DUCKDB) return null;
        return switch (type) {
            case TINYINT, SMALLINT, INTEGER, BIGINT -> Check.INTEGER;
            case DECIMAL, FLOAT, REAL, DOUBLE -> mysql ? Check.NUMBER : null;
            case DATE, TIME, TIMESTAMP -> mysql ? Check.NOT_NULL : null;
            default -> null;
        };
    }

    private static BigDecimal[] bounds(long min, long max) {
        return new BigDecimal[] {BigDecimal.valueOf(min), BigDecimal.valueOf(max)};
    }

    private static SqlFunction regexp(TargetEngine engine) {
        return engine == TargetEngine.MYSQL ? MYSQL_REGEXP : DUCKDB_REGEXP_MATCHES;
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
        INTEGER(INTEGER_PATTERN),
        NUMBER(NUMBER_PATTERN),
        NOT_NULL(null);

        final @Nullable String pattern;

        Check(@Nullable String pattern) {
            this.pattern = pattern;
        }

        /** The pattern a valid string matches on {@code engine}; DuckDB's RE2 {@code [[:space:]]} is ASCII. */
        String pattern(TargetEngine engine) {
            if (engine != TargetEngine.MYSQL) return Objects.requireNonNull(pattern);
            return this == INTEGER ? MYSQL_INTEGER_PATTERN : MYSQL_NUMBER_PATTERN;
        }
    }
}
