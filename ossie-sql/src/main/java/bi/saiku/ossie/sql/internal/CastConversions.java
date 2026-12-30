/*
 *   Copyright 2026 Spicule Ltd
 *   Apache License, Version 2.0.
 */
package bi.saiku.ossie.sql.internal;

import bi.saiku.ossie.sql.OssieSql2026Rewriter.TargetEngine;
import java.math.BigDecimal;
import java.util.List;
import org.apache.calcite.rel.type.RelDataType;
import org.apache.calcite.rex.RexBuilder;
import org.apache.calcite.rex.RexNode;
import org.apache.calcite.sql.SqlCall;
import org.apache.calcite.sql.SqlFunction;
import org.apache.calcite.sql.SqlFunctionCategory;
import org.apache.calcite.sql.SqlKind;
import org.apache.calcite.sql.SqlOperator;
import org.apache.calcite.sql.SqlWriter;
import org.apache.calcite.sql.fun.SqlStdOperatorTable;
import org.apache.calcite.sql.type.OperandTypes;
import org.apache.calcite.sql.type.ReturnTypes;
import org.apache.calcite.sql.type.SqlTypeName;
import org.checkerframework.checker.nullness.qual.Nullable;

/**
 * Casts of a valid string ({@link StringCastGuard}) to a DECIMAL, a TIME or a TIMESTAMP written so
 * that the warehouse returns Calcite's value, where its own cast rounds differently.
 *
 * <ul>
 *   <li>Calcite truncates a string to the DECIMAL's scale ({@code CAST('1.25' AS DECIMAL(3, 1))} is
 *       1.2, {@code '99.96'} is 99.9); every warehouse rounds (1.3, and an overflow). Postgres and H2
 *       read the string as an exact number and truncate it ({@code TRUNC(CAST(s AS NUMERIC), s)},
 *       H2: {@code DECFLOAT}). MySQL and DuckDB have no exact type for any string (a DECIMAL(65, 30)
 *       rounds at its 30th digit, DuckDB's DECIMAL(38, s) at its scale), so they cast the string's
 *       start up to its scale-th fractional digit, which needs no rounding; their pattern rejects
 *       an exponent and a value with too many integer digits.
 *   <li>A TIME(3) or TIMESTAMP(3): Calcite reads a time or timestamp to milliseconds, rounding up
 *       when the fourth fractional digit is 5 or more; the warehouses round to the target's
 *       precision, MariaDB truncates, Postgres rounds a time before 1970 down. The string's start up
 *       to its third fractional digit is cast to TIME(3) or TIMESTAMP(3), exactly, and a millisecond
 *       added when Calcite rounds up.
 *   <li>A TIME(p) or TIMESTAMP(p) with p below 3 (TIME and TIMESTAMP are precision 0): Ossie
 *       truncates to p digits, as it truncates a narrowing cast of a time or timestamp. Calcite's
 *       runtime keeps the milliseconds under the narrower type, where a wider value compared with
 *       it sees them ({@code CAST(s AS TIMESTAMP(0)) = TIMESTAMP '... 10:00:00.1'} would match
 *       '10:00:00.123' on some warehouses and not on others). The string's start up to its p-th
 *       fractional digit is cast, exactly.
 * </ul>
 */
final class CastConversions {

    private static final int MILLIS_DIGITS = 3;

    private CastConversions() {}

    /** A conversion, and the plain cast whose NULL tells MySQL rejected the value. */
    record Conversion(RexNode value, RexNode cast) {}

    /**
     * {@code value}, a valid string, converted to {@code target} on {@code engine} as Calcite
     * converts it, or null where {@code castOperator} itself does.
     */
    static @Nullable Conversion convert(
            RexBuilder rex, RexNode value, RelDataType target, TargetEngine engine, SqlOperator castOperator) {
        return switch (target.getSqlTypeName()) {
            case DECIMAL -> {
                RexNode decimal = truncatedDecimal(rex, value, target, engine, castOperator);
                yield new Conversion(decimal, decimal);
            }
            case TIME, TIMESTAMP -> toMillis(rex, value, target, engine, castOperator);
            default -> null;
        };
    }

    private static RexNode truncatedDecimal(
            RexBuilder rex, RexNode value, RelDataType target, TargetEngine engine, SqlOperator castOperator) {
        int scale = target.getScale();
        RexNode exact =
                switch (engine) {
                    case POSTGRES, H2 -> {
                        String type = engine == TargetEngine.H2 ? "DECFLOAT" : "NUMERIC";
                        RexNode number = rex.makeCall(target, castAs(type), List.of(value));
                        yield rex.makeCall(
                                target, TRUNC, List.of(number, rex.makeExactLiteral(BigDecimal.valueOf(scale))));
                    }
                    default -> {
                        RexNode digits = extract(rex, value, CastFormats.decimalToScale(scale), engine);
                        // the start of '.5' or '-.5' to scale 0 is '' or '-', which only MySQL reads as 0
                        yield scale > 0 ? digits : rex.makeCall(CONCAT, digits, rex.makeLiteral(".0"));
                    }
                };
        return rex.makeCall(target, castOperator, List.of(exact));
    }

    /** The fractional digits Ossie keeps of a string cast to {@code target}, a TIME or TIMESTAMP. */
    static int keptDigits(RelDataType target) {
        return Math.min(Math.max(target.getPrecision(), 0), MILLIS_DIGITS);
    }

    private static Conversion toMillis(
            RexBuilder rex, RexNode value, RelDataType target, TargetEngine engine, SqlOperator castOperator) {
        int digits = keptDigits(target);
        boolean isTime = target.getSqlTypeName() == SqlTypeName.TIME;
        CastFormats.Format prefix = isTime ? CastFormats.timeToDigits(digits) : CastFormats.timestampToDigits(digits);
        RelDataType millis = rex.getTypeFactory()
                .createTypeWithNullability(
                        rex.getTypeFactory().createSqlType(target.getSqlTypeName(), MILLIS_DIGITS),
                        target.isNullable());
        // MySQL's dialect writes TIMESTAMP(3) as DATETIME, which rounds to seconds
        SqlOperator castToMillis = engine == TargetEngine.MYSQL
                ? castAs((isTime ? "TIME" : "DATETIME") + "(" + MILLIS_DIGITS + ")")
                : castOperator;
        RexNode cast = rex.makeCall(millis, castToMillis, List.of(extract(rex, value, prefix, engine)));
        // below precision 3 the digits past p are dropped, not rounded
        if (digits < MILLIS_DIGITS) return new Conversion(cast, cast);
        RexNode roundsUp = rex.makeCall(
                rex.getTypeFactory().createSqlType(SqlTypeName.BOOLEAN),
                CastFormats.matcher(engine),
                List.of(value, rex.makeLiteral(CastFormats.anywhere(CastFormats.ROUNDS_UP, engine))));
        RexNode plus = rex.makeCall(millis, plusMillisecond(engine), List.of(cast));
        return new Conversion(rex.makeCall(millis, SqlStdOperatorTable.CASE, List.of(roundsUp, plus, cast)), cast);
    }

    /**
     * The start of {@code value} that matches {@code format}. MySQL's {@code CAST(REGEXP_SUBSTR(...)
     * AS DECIMAL(3, 1))} drops the fraction of '1.2' (8.4: 1.0), and casts the same text right once
     * it has passed through CONCAT, so there it is {@code CONCAT(REGEXP_SUBSTR(...), '')}.
     */
    private static RexNode extract(RexBuilder rex, RexNode value, CastFormats.Format format, TargetEngine engine) {
        RexNode start =
                rex.makeCall(CastFormats.extractor(engine), value, rex.makeLiteral(CastFormats.prefix(format, engine)));
        return engine == TargetEngine.MYSQL ? rex.makeCall(CONCAT, start, rex.makeLiteral("")) : start;
    }

    /** {@code TRUNC(number, scale)}. */
    private static final SqlFunction TRUNC = new SqlFunction(
            "TRUNC", SqlKind.OTHER_FUNCTION, ReturnTypes.ARG0, null, OperandTypes.ANY_ANY, SqlFunctionCategory.NUMERIC);

    /** {@code CONCAT(a, b)} (MySQL reads {@code ||} as OR). */
    private static final SqlFunction CONCAT = new SqlFunction(
            "CONCAT",
            SqlKind.OTHER_FUNCTION,
            ReturnTypes.ARG0_NULLABLE,
            null,
            OperandTypes.STRING_STRING,
            SqlFunctionCategory.STRING);

    /**
     * {@code CAST(x AS <type>)} with the type written as given (beyond the type system, such as
     * DECIMAL(65, 0), or a type Calcite has no name for, such as DECFLOAT), as a function: Calcite
     * does not drop it from a comparison as it may drop a CAST.
     */
    static SqlFunction castAs(String type) {
        return new SqlFunction(
                "CAST", SqlKind.OTHER_FUNCTION, ReturnTypes.ARG0, null, OperandTypes.ANY, SqlFunctionCategory.NUMERIC) {
            @Override
            public void unparse(SqlWriter writer, SqlCall call, int leftPrec, int rightPrec) {
                SqlWriter.Frame frame = writer.startFunCall("CAST");
                call.operand(0).unparse(writer, 0, 0);
                writer.sep("AS");
                writer.keyword(type);
                writer.endFunCall(frame);
            }
        };
    }

    /** {@code x} plus one millisecond on {@code engine}; a time wraps past midnight. */
    private static SqlFunction plusMillisecond(TargetEngine engine) {
        return new SqlFunction(
                "PLUS_MILLISECOND",
                SqlKind.OTHER_FUNCTION,
                ReturnTypes.ARG0,
                null,
                OperandTypes.ANY,
                SqlFunctionCategory.TIMEDATE) {
            @Override
            public void unparse(SqlWriter writer, SqlCall call, int leftPrec, int rightPrec) {
                if (engine == TargetEngine.H2) {
                    SqlWriter.Frame frame = writer.startFunCall("DATEADD");
                    writer.keyword("MILLISECOND");
                    writer.sep(",", true);
                    writer.literal("1");
                    writer.sep(",", true);
                    call.operand(0).unparse(writer, 0, 0);
                    writer.endFunCall(frame);
                    return;
                }
                SqlWriter.Frame frame = writer.startList("(", ")");
                call.operand(0).unparse(writer, 0, 0);
                writer.sep("+");
                writer.literal(
                        switch (engine) {
                            case POSTGRES -> "INTERVAL '0.001' SECOND";
                            case DUCKDB -> "INTERVAL 1 MILLISECOND";
                            default -> "INTERVAL 1000 MICROSECOND";
                        });
                writer.endList(frame);
            }
        };
    }
}
