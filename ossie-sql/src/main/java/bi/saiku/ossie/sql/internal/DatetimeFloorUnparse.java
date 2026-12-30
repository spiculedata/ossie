/*
 *   Copyright 2026 Spicule Ltd
 *   Apache License, Version 2.0.
 */
package bi.saiku.ossie.sql.internal;

import java.util.Map;
import org.apache.calcite.avatica.util.TimeUnitRange;
import org.apache.calcite.rex.RexCall;
import org.apache.calcite.rex.RexLiteral;
import org.apache.calcite.rex.RexNode;
import org.apache.calcite.sql.SqlCall;
import org.apache.calcite.sql.SqlFunction;
import org.apache.calcite.sql.SqlFunctionCategory;
import org.apache.calcite.sql.SqlKind;
import org.apache.calcite.sql.SqlLiteral;
import org.apache.calcite.sql.SqlNode;
import org.apache.calcite.sql.SqlWriter;
import org.apache.calcite.sql.fun.SqlFloorFunction;
import org.apache.calcite.sql.type.OperandTypes;
import org.apache.calcite.sql.type.ReturnTypes;
import org.apache.calcite.sql.type.SqlTypeName;

/**
 * Unparses Calcite's {@code FLOOR(d TO unit)}, the form {@link DateTruncExpansion} gives {@code
 * DATE_TRUNC}, for warehouses where Calcite's stock unparse does not fit. Weeks start on Monday, as
 * the warehouses' and an OSSIE_SQL_2026 week do; {@link WeekStart} writes Calcite's Sunday weeks
 * from them, except a DuckDB DATE or TIMESTAMP, which is bucketed from a Sunday.
 *
 * <ul>
 *   <li>H2 has no {@code FLOOR ... TO} syntax: {@code DATE_TRUNC('unit', d)}, with {@code ISO_WEEK}
 *       for weeks.
 *   <li>DuckDB's {@code date_trunc} returns a DATE for the date parts of a TIMESTAMP and a
 *       TIMESTAMP for the clock parts of a DATE, which the JDBC adapter then reads as the wrong
 *       type. For a DATE or TIMESTAMP operand, {@link #duckDbPrepare} (the dialect's {@code
 *       prepareUnparse}, where operand types are known) substitutes {@code time_bucket(INTERVAL 'n
 *       unit', d)}, which keeps the operand's type; its default origins (2000-01-03, a Monday, for
 *       day-based widths; 2000-01-01 for months and years) make its buckets the calendar's.
 *       <p>An operand Calcite only knows as ANY (any type DuckDB's JDBC driver reports without a
 *       standard type, among them TIMESTAMPTZ, TIMESTAMP_S, TIMESTAMP_MS and TIMESTAMP_NS) becomes
 *       {@code (date_trunc('unit', (d)) + ((d) - (d)))}, each {@code d} in parentheses so an
 *       expression operand stays whole: adding the zero interval {@code d - d} turns a DATE
 *       result back into a TIMESTAMP, keeps a TIMESTAMPTZ (truncated in the session time zone, where
 *       {@code time_bucket} would truncate in UTC), and keeps NULL.
 *       <p>Any other operand keeps the PostgreSQL dialect's {@code date_trunc}.
 * </ul>
 */
final class DatetimeFloorUnparse {

    /** DuckDB {@code time_bucket} width of each FLOOR unit. */
    private static final Map<TimeUnitRange, String> DUCKDB_WIDTHS = Map.of(
            TimeUnitRange.YEAR, "1 year",
            TimeUnitRange.QUARTER, "3 months",
            TimeUnitRange.MONTH, "1 month",
            TimeUnitRange.WEEK, "7 days",
            TimeUnitRange.DAY, "1 day",
            TimeUnitRange.HOUR, "1 hour",
            TimeUnitRange.MINUTE, "1 minute",
            TimeUnitRange.SECOND, "1 second");

    private DatetimeFloorUnparse() {}

    /** Writes {@code call} for H2 if it is a datetime FLOOR and returns true; otherwise false. */
    static boolean h2(SqlWriter writer, SqlCall call) {
        TimeUnitRange unit = datetimeFloorUnit(call);
        if (unit == null) return false;
        String h2Unit = unit == TimeUnitRange.WEEK ? "ISO_WEEK" : unit.name();
        SqlLiteral unitNode = call.operand(1);
        SqlCall truncation = SqlFloorFunction.replaceTimeUnitOperand(call, h2Unit, unitNode.getParserPosition());
        SqlFloorFunction.unparseDatetimeFunction(writer, truncation, "DATE_TRUNC", false);
        return true;
    }

    /**
     * DuckDB's {@code time_bucket} in place of a {@code FLOOR(d TO unit)}; see {@link #duckDbPrepare}.
     * Operands: the date or timestamp, and the FLOOR unit.
     */
    static final SqlFunction DUCKDB_TIME_BUCKET =
            new SqlFunction(
                    "TIME_BUCKET",
                    SqlKind.OTHER_FUNCTION,
                    ReturnTypes.ARG0,
                    null,
                    OperandTypes.ANY_ANY,
                    SqlFunctionCategory.TIMEDATE) {
                @Override
                public void unparse(SqlWriter writer, SqlCall call, int leftPrec, int rightPrec) {
                    TimeUnitRange unit = ((SqlLiteral) call.operand(1)).getValueAs(TimeUnitRange.class);
                    SqlWriter.Frame frame = writer.startFunCall("TIME_BUCKET");
                    writer.literal("INTERVAL '" + DUCKDB_WIDTHS.get(unit) + "'");
                    writer.sep(",", true);
                    call.operand(0).unparse(writer, 0, 0);
                    writer.endFunCall(frame);
                }
            };

    /**
     * DuckDB's {@code time_bucket(INTERVAL '7 days', d, origin)} with a Sunday origin, in place of
     * Calcite's {@code FLOOR(d TO WEEK)}, whose weeks start on Sunday ({@link WeekStart}); see {@link
     * #duckDbPrepare}. Operands: the date or timestamp, and the FLOOR unit.
     */
    private static SqlFunction duckDbSundayBucket(String origin) {
        return new SqlFunction(
                "TIME_BUCKET",
                SqlKind.OTHER_FUNCTION,
                ReturnTypes.ARG0,
                null,
                OperandTypes.ANY_ANY,
                SqlFunctionCategory.TIMEDATE) {
            @Override
            public void unparse(SqlWriter writer, SqlCall call, int leftPrec, int rightPrec) {
                SqlWriter.Frame frame = writer.startFunCall("TIME_BUCKET");
                writer.literal("INTERVAL '7 days'");
                writer.sep(",", true);
                call.operand(0).unparse(writer, 0, 0);
                writer.sep(",", true);
                writer.literal(origin);
                writer.endFunCall(frame);
            }
        };
    }

    /** {@link #duckDbSundayBucket} of a DATE: 2000-01-02 is a Sunday. */
    private static final SqlFunction DUCKDB_SUNDAY_BUCKET_DATE = duckDbSundayBucket("DATE '2000-01-02'");

    /** {@link #duckDbSundayBucket} of a TIMESTAMP. */
    private static final SqlFunction DUCKDB_SUNDAY_BUCKET_TIMESTAMP =
            duckDbSundayBucket("TIMESTAMP '2000-01-02 00:00:00'");

    /**
     * DuckDB's {@code date_trunc} plus a zero interval, {@code (date_trunc('unit', (d)) + ((d) - (d)))}, in
     * place of a {@code FLOOR(d TO unit)} of an untyped operand; see {@link #duckDbPrepare}. Operands:
     * the timestamp, and the FLOOR unit.
     */
    static final SqlFunction DUCKDB_DATE_TRUNC_KEEPING_TYPE =
            new SqlFunction(
                    "DATE_TRUNC",
                    SqlKind.OTHER_FUNCTION,
                    ReturnTypes.ARG0,
                    null,
                    OperandTypes.ANY_ANY,
                    SqlFunctionCategory.TIMEDATE) {
                @Override
                public void unparse(SqlWriter writer, SqlCall call, int leftPrec, int rightPrec) {
                    TimeUnitRange unit = ((SqlLiteral) call.operand(1)).getValueAs(TimeUnitRange.class);
                    SqlWriter.Frame sum = writer.startList("(", ")");
                    SqlWriter.Frame truncation = writer.startFunCall("DATE_TRUNC");
                    writer.literal("'" + unit.name() + "'");
                    writer.sep(",", true);
                    parenthesized(writer, call.operand(0));
                    writer.endFunCall(truncation);
                    writer.sep("+");
                    SqlWriter.Frame zero = writer.startList("(", ")");
                    parenthesized(writer, call.operand(0));
                    writer.sep("-");
                    parenthesized(writer, call.operand(0));
                    writer.endList(zero);
                    writer.endList(sum);
                }
            };

    /** Writes {@code operand} in parentheses, so an expression such as {@code x + i} stays whole. */
    private static void parenthesized(SqlWriter writer, SqlNode operand) {
        SqlWriter.Frame frame = writer.startList("(", ")");
        operand.unparse(writer, 0, 0);
        writer.endList(frame);
    }

    /**
     * For the DuckDB dialect's {@code prepareUnparse}: a {@code FLOOR(d TO unit)} of a DATE or
     * TIMESTAMP (without time zone) becomes {@link #DUCKDB_TIME_BUCKET}, and one of an operand
     * Calcite types as ANY becomes {@link #DUCKDB_DATE_TRUNC_KEEPING_TYPE}; anything else is
     * returned as is (a FLOOR of another type then unparses as {@code date_trunc}).
     */
    static RexNode duckDbPrepare(RexNode rex) {
        if (!(rex instanceof RexCall call) || call.getKind() != SqlKind.FLOOR) return rex;
        if (call.getOperands().size() != 2) return rex;
        if (!(call.getOperands().get(1) instanceof RexLiteral unitLiteral)) return rex;
        Object unit = unitLiteral.getValue();
        if (!(unit instanceof TimeUnitRange range) || !DUCKDB_WIDTHS.containsKey(range)) return rex;
        SqlTypeName operandType = call.getOperands().get(0).getType().getSqlTypeName();
        if (WeekStart.isWeekFloor(call)) return duckDbSundayWeek(call, operandType);
        return switch (operandType) {
            case DATE, TIMESTAMP -> new DuckDbFloorCall(call, DUCKDB_TIME_BUCKET);
            case ANY -> new DuckDbFloorCall(call, DUCKDB_DATE_TRUNC_KEEPING_TYPE);
            default -> rex;
        };
    }

    /**
     * For the legacy DuckDB dialect's {@code prepareUnparse}: Calcite's {@code FLOOR(d TO WEEK)} of a
     * DATE or TIMESTAMP becomes a time bucket from a Sunday; anything else is returned as is.
     */
    static RexNode duckDbWeekPrepare(RexNode rex) {
        if (!(rex instanceof RexCall call) || !WeekStart.isWeekFloor(call)) return rex;
        return duckDbSundayWeek(call, call.getOperands().get(0).getType().getSqlTypeName());
    }

    /** A Sunday time bucket of a DATE or TIMESTAMP week FLOOR; {@code call} itself for another type. */
    private static RexNode duckDbSundayWeek(RexCall call, SqlTypeName operandType) {
        return switch (operandType) {
            case DATE -> new DuckDbFloorCall(call, DUCKDB_SUNDAY_BUCKET_DATE);
            case TIMESTAMP -> new DuckDbFloorCall(call, DUCKDB_SUNDAY_BUCKET_TIMESTAMP);
            default -> call;
        };
    }

    /** A call of {@code function} with the type and operands of a FLOOR call. */
    private static final class DuckDbFloorCall extends RexCall {
        DuckDbFloorCall(RexCall floor, SqlFunction function) {
            super(floor.getType(), function, floor.getOperands());
        }
    }

    /** The unit of a {@code FLOOR(d TO unit)} call, or null for any other call. */
    private static TimeUnitRange datetimeFloorUnit(SqlCall call) {
        if (call.getKind() != SqlKind.FLOOR || call.operandCount() != 2) return null;
        if (!(call.operand(1) instanceof SqlLiteral unitNode)) return null;
        return unitNode.getValueAs(TimeUnitRange.class);
    }
}
