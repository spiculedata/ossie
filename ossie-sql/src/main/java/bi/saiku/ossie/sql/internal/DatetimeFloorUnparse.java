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
import org.apache.calcite.sql.SqlWriter;
import org.apache.calcite.sql.fun.SqlFloorFunction;
import org.apache.calcite.sql.type.OperandTypes;
import org.apache.calcite.sql.type.ReturnTypes;
import org.apache.calcite.sql.type.SqlTypeName;

/**
 * Unparses Calcite's {@code FLOOR(d TO unit)}, the form {@link DateTruncExpansion} gives {@code
 * DATE_TRUNC}, for warehouses where Calcite's stock unparse does not fit. Weeks start on Monday, as
 * an OSSIE_SQL_2026 week does.
 *
 * <ul>
 *   <li>H2 has no {@code FLOOR ... TO} syntax: {@code DATE_TRUNC('unit', d)}, with {@code ISO_WEEK}
 *       for weeks.
 *   <li>DuckDB's {@code date_trunc} returns a DATE for the date parts of a TIMESTAMP and a
 *       TIMESTAMP for the clock parts of a DATE, which the JDBC adapter then reads as the wrong
 *       type. For a DATE or TIMESTAMP operand, {@link #duckDbPrepare} (the dialect's {@code
 *       prepareUnparse}, where operand types are known) substitutes {@code time_bucket(INTERVAL 'n
 *       unit', d)}, which keeps the operand's type; its default origins (2000-01-03, a Monday, for
 *       day-based widths; 2000-01-01 for months and years) make its buckets the calendar's. Any
 *       other operand, such as a TIMESTAMPTZ, keeps {@code date_trunc}, which returns its type and
 *       truncates in the session time zone ({@code time_bucket} would truncate in UTC).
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
     * For the DuckDB dialect's {@code prepareUnparse}: a {@code FLOOR(d TO unit)} of a DATE or
     * TIMESTAMP (without time zone) becomes {@link #DUCKDB_TIME_BUCKET}; anything else is returned
     * as is (a FLOOR of another type then unparses as {@code date_trunc}).
     */
    static RexNode duckDbPrepare(RexNode rex) {
        if (!(rex instanceof RexCall call) || call.getKind() != SqlKind.FLOOR) return rex;
        if (call.getOperands().size() != 2) return rex;
        SqlTypeName operandType = call.getOperands().get(0).getType().getSqlTypeName();
        if (operandType != SqlTypeName.DATE && operandType != SqlTypeName.TIMESTAMP) return rex;
        if (!(call.getOperands().get(1) instanceof RexLiteral unitLiteral)) return rex;
        Object unit = unitLiteral.getValue();
        if (!(unit instanceof TimeUnitRange range) || !DUCKDB_WIDTHS.containsKey(range)) return rex;
        return new TimeBucketCall(call);
    }

    /** A call of {@link #DUCKDB_TIME_BUCKET} with the type and operands of a FLOOR call. */
    private static final class TimeBucketCall extends RexCall {
        TimeBucketCall(RexCall floor) {
            super(floor.getType(), DUCKDB_TIME_BUCKET, floor.getOperands());
        }
    }

    /** The unit of a {@code FLOOR(d TO unit)} call, or null for any other call. */
    private static TimeUnitRange datetimeFloorUnit(SqlCall call) {
        if (call.getKind() != SqlKind.FLOOR || call.operandCount() != 2) return null;
        if (!(call.operand(1) instanceof SqlLiteral unitNode)) return null;
        return unitNode.getValueAs(TimeUnitRange.class);
    }
}
