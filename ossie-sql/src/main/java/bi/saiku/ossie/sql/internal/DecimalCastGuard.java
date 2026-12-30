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
import org.apache.calcite.rel.type.RelDataType;
import org.apache.calcite.rex.RexBuilder;
import org.apache.calcite.rex.RexCall;
import org.apache.calcite.rex.RexNode;
import org.apache.calcite.sql.fun.SqlCastFunction;
import org.apache.calcite.sql.fun.SqlStdOperatorTable;
import org.apache.calcite.sql.type.SqlTypeFactoryImpl;
import org.apache.calcite.sql.type.SqlTypeFamily;
import org.apache.calcite.sql.type.SqlTypeName;
import org.apache.calcite.sql.type.SqlTypeUtil;

/**
 * Makes a cast of a number to a DECIMAL or an integer type it does not fit fail on MySQL and
 * MariaDB, as it does in Calcite and on H2, Postgres and DuckDB. MySQL clamps the value to the
 * type's largest instead ({@code CAST(12345.67 AS DECIMAL(5, 2))} is 999.99) or wraps it (a
 * DECIMAL UNSIGNED of 2^64 - 1 cast to BIGINT is -1). Such a cast becomes {@code CASE WHEN v IS
 * NULL THEN NULL WHEN <v in range> THEN CAST(v AS t) ELSE <error> END}, the error a {@link
 * WarehouseError}. The range is on the integer part, as Calcite truncates the fraction: {@code
 * ABS(v) < 10^(p - s)} for DECIMAL(p, s), {@code v > min - 1 AND v < max + 1} for an integer type. A
 * cast whose operand always fits (an exact number with fewer integer digits) is left alone, as is
 * one to a DECIMAL with as many integer digits as the largest DECIMAL. Casts of strings are guarded by {@link StringCastGuard}.
 */
final class DecimalCastGuard {

    private static final RexBuilder REX = new RexBuilder(new SqlTypeFactoryImpl(OssieTypeSystem.INSTANCE));

    private static final String MESSAGE = "Numeric value out of range for CAST to %s: ";

    /** The cast inside the guard; a distinct operator so the guard is not applied to it again. */
    private static final SqlCastFunction GUARDED_CAST = new SqlCastFunction();

    /** Decimal digits of the largest value of each integer type. */
    private static final Map<SqlTypeName, Integer> INTEGER_DIGITS =
            Map.of(SqlTypeName.TINYINT, 3, SqlTypeName.SMALLINT, 5, SqlTypeName.INTEGER, 10, SqlTypeName.BIGINT, 19);

    private static final Map<SqlTypeName, long[]> INTEGER_RANGE = Map.of(
            SqlTypeName.TINYINT, new long[] {Byte.MIN_VALUE, Byte.MAX_VALUE},
            SqlTypeName.SMALLINT, new long[] {Short.MIN_VALUE, Short.MAX_VALUE},
            SqlTypeName.INTEGER, new long[] {Integer.MIN_VALUE, Integer.MAX_VALUE},
            SqlTypeName.BIGINT, new long[] {Long.MIN_VALUE, Long.MAX_VALUE});

    /**
     * The largest DECIMAL precision of the type system Calcite's JDBC schema types columns with: a
     * wider column (DECIMAL(25, 2)) is typed DECIMAL(19, 2), so a DECIMAL that wide is not taken to
     * fit anything.
     */
    private static final int JDBC_MAX_PRECISION = 19;

    private DecimalCastGuard() {}

    /** {@code call} guarded when it is a MySQL cast of a number to a type it may not fit. */
    static RexNode prepare(RexCall call, TargetEngine engine) {
        if (engine != TargetEngine.MYSQL) return call;
        RelDataType target = call.getType();
        SqlTypeName to = target.getSqlTypeName();
        if (to != SqlTypeName.DECIMAL && !INTEGER_DIGITS.containsKey(to)) return call;
        RexNode value = call.getOperands().get(0);
        RelDataType source = value.getType();
        int maxPrecision = REX.getTypeFactory().getTypeSystem().getMaxPrecision(SqlTypeName.DECIMAL);
        if (integerDigits(target) >= maxPrecision) return call;
        if (!numeric(source) || alwaysFits(source, integerDigits(target), to != SqlTypeName.DECIMAL)) return call;
        RexNode fits = to == SqlTypeName.DECIMAL ? decimalRange(value, target) : integerRange(value, to);
        String name = to == SqlTypeName.DECIMAL
                ? "DECIMAL(" + target.getPrecision() + ", " + target.getScale() + ")"
                : to.getName();
        RexNode error = REX.makeCall(
                target,
                WarehouseError.function(engine, target),
                List.of(REX.makeLiteral(String.format(Locale.ROOT, MESSAGE, name)), value));
        return REX.makeCall(
                target,
                SqlStdOperatorTable.CASE,
                List.of(
                        REX.makeCall(SqlStdOperatorTable.IS_NULL, value),
                        REX.makeNullLiteral(target),
                        fits,
                        REX.makeCall(target, GUARDED_CAST, List.of(NumericTruncation.operand(value, target, engine))),
                        error));
    }

    /**
     * A number, or an untyped column with a precision: Calcite types a MySQL column it has no type
     * for, such as DECIMAL(20, 0) UNSIGNED or BIGINT UNSIGNED, as ANY(20, 0).
     */
    private static boolean numeric(RelDataType type) {
        if (SqlTypeFamily.NUMERIC.contains(type)) return true;
        return type.getSqlTypeName() == SqlTypeName.ANY && type.getPrecision() != RelDataType.PRECISION_NOT_SPECIFIED;
    }

    private static int integerDigits(RelDataType type) {
        Integer digits = INTEGER_DIGITS.get(type.getSqlTypeName());
        return digits != null ? digits : type.getPrecision() - Math.max(type.getScale(), 0);
    }

    /** {@code value} as a DECIMAL literal: a bound may lie outside BIGINT. */
    private static RexNode decimal(BigDecimal value) {
        int precision = Math.max(value.precision(), value.scale() + 1);
        return REX.makeExactLiteral(
                value, REX.getTypeFactory().createSqlType(SqlTypeName.DECIMAL, precision, Math.max(value.scale(), 0)));
    }

    /** {@code ABS(v) < 10^(p - s)}. */
    private static RexNode decimalRange(RexNode value, RelDataType target) {
        BigDecimal limit = BigDecimal.TEN.pow(target.getPrecision() - target.getScale());
        return REX.makeCall(
                SqlStdOperatorTable.LESS_THAN, REX.makeCall(SqlStdOperatorTable.ABS, value), decimal(limit));
    }

    /** {@code v > min - 1 AND v < max + 1}. */
    private static RexNode integerRange(RexNode value, SqlTypeName type) {
        long[] range = INTEGER_RANGE.get(type);
        BigDecimal below = BigDecimal.valueOf(range[0]).subtract(BigDecimal.ONE);
        BigDecimal above = BigDecimal.valueOf(range[1]).add(BigDecimal.ONE);
        return REX.makeCall(
                SqlStdOperatorTable.AND,
                REX.makeCall(SqlStdOperatorTable.GREATER_THAN, value, decimal(below)),
                REX.makeCall(SqlStdOperatorTable.LESS_THAN, value, decimal(above)));
    }

    /**
     * Whether every value of exact type {@code source} fits a type of {@code targetDigits} integer
     * digits: no more digits for an integer source or a DECIMAL target (a DECIMAL(p, s) bound is
     * 10^(p - s), above every value of p - s digits), fewer for a DECIMAL source and an integer
     * target (DECIMAL(10, 0) holds 9999999999, which no INTEGER does).
     */
    private static boolean alwaysFits(RelDataType source, int targetDigits, boolean integerTarget) {
        if (!SqlTypeUtil.isExactNumeric(source)) return false;
        Integer digits = INTEGER_DIGITS.get(source.getSqlTypeName());
        if (digits != null) return digits <= targetDigits;
        if (source.getPrecision() == JDBC_MAX_PRECISION) return false;
        int sourceDigits = source.getPrecision() - Math.max(source.getScale(), 0);
        return integerTarget ? sourceDigits < targetDigits : sourceDigits <= targetDigits;
    }
}
