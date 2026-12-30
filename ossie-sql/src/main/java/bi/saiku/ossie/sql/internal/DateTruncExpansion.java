/*
 *   Copyright 2026 Spicule Ltd
 *   Apache License, Version 2.0.
 */
package bi.saiku.ossie.sql.internal;

import bi.saiku.ossie.sql.OssieSql2026Rewriter.TargetEngine;
import java.util.Locale;
import java.util.Map;
import org.apache.calcite.sql.SqlCall;
import org.apache.calcite.sql.SqlCharStringLiteral;
import org.apache.calcite.sql.SqlNode;

/**
 * {@code DATE_TRUNC(part, d)} (core-spec/expression_language.md, "Date Truncation") as Calcite's
 * {@code FLOOR(d TO unit)}, which every pushdown dialect unparses as the warehouse's own truncation:
 * {@code DATE_TRUNC} on Postgres, {@code DATE_FORMAT} on MySQL, and through {@link
 * DatetimeFloorUnparse} {@code time_bucket} on DuckDB for a DATE or TIMESTAMP ({@link
 * OssieSqlDialects#DUCKDB}, keeping the operand's type; {@code date_trunc} for a TIMESTAMPTZ) and {@code DATE_TRUNC} on H2 ({@link OssieSqlDialects#H2}). Weeks start on
 * Monday: Postgres truncates to the ISO week, DuckDB's buckets start on a Monday, MySQL's form uses
 * the ISO year and week ({@code %x%v}), and H2 gets {@code ISO_WEEK}.
 *
 * <ul>
 *   <li>MySQL has no quarter truncation, so a quarter is the year's start plus 0, 3, 6 or 9
 *       months, chosen from the month.
 *   <li>An unrecognised engine ({@link TargetEngine#OTHER}) is rejected for {@code week}, whose
 *       first day differs between warehouses; the calendar parts go to its dialect.
 * </ul>
 */
final class DateTruncExpansion {

    /** Ossie DATE_TRUNC parts and the FLOOR unit of each. */
    private static final Map<String, String> UNITS = Map.of(
            "year", "YEAR",
            "quarter", "QUARTER",
            "month", "MONTH",
            "week", "WEEK",
            "day", "DAY",
            "hour", "HOUR",
            "minute", "MINUTE",
            "second", "SECOND");

    private static final String PARTS = "year, quarter, month, week, day, hour, minute, second";

    private static final String MONTH = "EXTRACT(MONTH FROM {0})";
    // The operand is parenthesised in every FLOOR template, so an operand ending in an interval
    // literal (x + INTERVAL '2' DAY) does not re-parse as a compound interval (DAY TO HOUR).
    private static final String YEAR_START = "FLOOR(({0}) TO YEAR)";

    /** MySQL quarter start: the year's start plus the months before the quarter. */
    private static final String MYSQL_QUARTER = "CASE WHEN " + MONTH + " <= 3 THEN " + YEAR_START
            + " WHEN " + MONTH + " <= 6 THEN " + YEAR_START + " + INTERVAL '3' MONTH"
            + " WHEN " + MONTH + " <= 9 THEN " + YEAR_START + " + INTERVAL '6' MONTH"
            + " ELSE " + YEAR_START + " + INTERVAL '9' MONTH END";

    /**
     * The Monday a week starts on. Calcite's {@code FLOOR(d TO WEEK)} is the Sunday; the day before
     * {@code d} has the Sunday before that Monday. {@link WeekStart} writes this form as the
     * warehouse's own week truncation.
     */
    private static final String MONDAY = "FLOOR((({0}) - INTERVAL '1' DAY) TO WEEK) + INTERVAL '1' DAY";

    private DateTruncExpansion() {}

    /**
     * @throws IllegalArgumentException when the call does not have a string-literal part and one
     *     date argument, the part is not an Ossie part, or the part is {@code week} on {@link
     *     TargetEngine#OTHER}
     */
    static SqlNode expand(SqlCall call, TargetEngine engine) {
        if (call.operandCount() != 2 || !(call.operand(0) instanceof SqlCharStringLiteral literal)) {
            throw new IllegalArgumentException("DATE_TRUNC takes a string-literal part and a date, as in"
                    + " DATE_TRUNC('month', d); got " + Sql2026Text.unparse(call));
        }
        String part = literal.getValueAs(String.class).toLowerCase(Locale.ROOT);
        String unit = UNITS.get(part);
        if (unit == null) {
            throw new IllegalArgumentException(
                    "Unsupported DATE_TRUNC part '" + part + "'; OSSIE_SQL_2026 allows " + PARTS);
        }
        if (engine == TargetEngine.OTHER && part.equals("week")) {
            throw new IllegalArgumentException("DATE_TRUNC('week', ...) truncates to Monday in OSSIE_SQL_2026,"
                    + " and the first day of the week is engine-specific; it is supported on Postgres, DuckDB,"
                    + " MySQL and H2 but the warehouse engine is not recognised from its JDBC URL");
        }
        String template = engine == TargetEngine.MYSQL && part.equals("quarter")
                ? MYSQL_QUARTER
                : part.equals("week") ? MONDAY : "FLOOR(({0}) TO " + unit + ")";
        return Sql2026Shuttle.Templates.build(template, call.operand(1));
    }
}
