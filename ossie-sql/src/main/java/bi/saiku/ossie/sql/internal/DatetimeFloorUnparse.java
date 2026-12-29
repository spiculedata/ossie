/*
 *   Copyright 2026 Spicule Ltd
 *   Apache License, Version 2.0.
 */
package bi.saiku.ossie.sql.internal;

import java.util.Map;
import org.apache.calcite.avatica.util.TimeUnitRange;
import org.apache.calcite.sql.SqlCall;
import org.apache.calcite.sql.SqlKind;
import org.apache.calcite.sql.SqlLiteral;
import org.apache.calcite.sql.SqlWriter;
import org.apache.calcite.sql.fun.SqlFloorFunction;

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
 *       type. {@code time_bucket(INTERVAL 'n unit', d)} keeps the operand's type; its default
 *       origins (2000-01-03, a Monday, for day-based widths; 2000-01-01 for months and years) make
 *       its buckets the calendar's.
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
     * Writes {@code call} for DuckDB if it is a datetime FLOOR of a unit {@code time_bucket} takes
     * and returns true; otherwise false (Calcite's Postgres unparse then applies).
     */
    static boolean duckDb(SqlWriter writer, SqlCall call) {
        TimeUnitRange unit = datetimeFloorUnit(call);
        String width = unit == null ? null : DUCKDB_WIDTHS.get(unit);
        if (width == null) return false;
        SqlWriter.Frame frame = writer.startFunCall("TIME_BUCKET");
        writer.literal("INTERVAL '" + width + "'");
        writer.sep(",", true);
        call.operand(0).unparse(writer, 0, 0);
        writer.endFunCall(frame);
        return true;
    }

    /** The unit of a {@code FLOOR(d TO unit)} call, or null for any other call. */
    private static TimeUnitRange datetimeFloorUnit(SqlCall call) {
        if (call.getKind() != SqlKind.FLOOR || call.operandCount() != 2) return null;
        if (!(call.operand(1) instanceof SqlLiteral unitNode)) return null;
        return unitNode.getValueAs(TimeUnitRange.class);
    }
}
