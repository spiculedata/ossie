/*
 *   Copyright 2026 Spicule Ltd
 *   Apache License, Version 2.0.
 */
package bi.saiku.ossie.sql.internal;

import bi.saiku.ossie.sql.OssieSql2026Rewriter.TargetEngine;
import java.util.List;
import java.util.Locale;
import org.apache.calcite.jdbc.JavaTypeFactoryImpl;
import org.apache.calcite.rel.type.RelDataType;
import org.apache.calcite.rex.RexBuilder;
import org.apache.calcite.rex.RexCall;
import org.apache.calcite.rex.RexNode;
import org.apache.calcite.sql.SqlFunction;
import org.apache.calcite.sql.SqlFunctionCategory;
import org.apache.calcite.sql.SqlKind;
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
 * {@link WarehouseError}. A string is valid for an integer type when it is an optional sign and at
 * most 18 significant digits, for a DECIMAL or floating-point type when it is a decimal number with
 * an optional exponent, each with optional surrounding whitespace, which is what Calcite accepts
 * (Calcite also accepts integers of 19 digits within range and, for DOUBLE, {@code NaN} and
 * {@code Infinity}; those fail here). For a date or time type (MySQL) the cast itself decides: a
 * non-NULL string whose cast is NULL fails.
 */
final class StringCastGuard {

    private static final RexBuilder REX = new RexBuilder(new JavaTypeFactoryImpl());

    private static final String INTEGER_PATTERN = "^[[:space:]]*[-+]?0*[0-9]{1,18}[[:space:]]*$";

    private static final String NUMBER_PATTERN =
            "^[[:space:]]*[-+]?([0-9]+[.]?[0-9]*|[.][0-9]+)([eE][-+]?[0-9]+)?[[:space:]]*$";

    private static final String MESSAGE = "Invalid character value for CAST to %s: ";

    /** The cast inside the guard; a distinct operator so the guard is not applied to it again. */
    private static final SqlCastFunction GUARDED_CAST = new SqlCastFunction();

    private static final SqlFunction MYSQL_REGEXP_LIKE = booleanFunction("REGEXP_LIKE");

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
                : REX.makeCall(bool(), regexp(engine), List.of(value, REX.makeLiteral(check.pattern)));
        String message =
                String.format(Locale.ROOT, MESSAGE, target.getSqlTypeName().getName());
        RexNode error = REX.makeCall(target, WarehouseError.function(engine), List.of(REX.makeLiteral(message), value));
        return REX.makeCall(
                target,
                SqlStdOperatorTable.CASE,
                List.of(
                        REX.makeCall(SqlStdOperatorTable.IS_NULL, value),
                        REX.makeNullLiteral(target),
                        valid,
                        cast,
                        error));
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

    private static SqlFunction regexp(TargetEngine engine) {
        return engine == TargetEngine.MYSQL ? MYSQL_REGEXP_LIKE : DUCKDB_REGEXP_MATCHES;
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
    }
}
