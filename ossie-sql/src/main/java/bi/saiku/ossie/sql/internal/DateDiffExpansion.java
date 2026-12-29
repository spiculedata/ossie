/*
 *   Copyright 2026 Spicule Ltd
 *   Apache License, Version 2.0.
 */
package bi.saiku.ossie.sql.internal;

import java.util.Locale;
import org.apache.calcite.sql.SqlNode;

/**
 * {@code DATEDIFF(part, start, end)} as the number of {@code part} boundaries crossed
 * (core-spec/expression_language.md, "Date Difference"), built only from {@code EXTRACT},
 * {@code CAST}, {@code FLOOR} and arithmetic, which Calcite pushes down to every dialect.
 *
 * <ul>
 *   <li>{@code year}, {@code quarter}, {@code month}: difference of calendar components, the form
 *       extensions/function_mappings.md gives ("Date Difference Equivalents").
 *   <li>{@code day}: difference of Julian day numbers of the two dates.
 *   <li>{@code week}: difference of {@code FLOOR(jdn / 7)}; Julian day 0 is a Monday, so weeks
 *       start on Monday as {@code DATE_TRUNC('week', ...)} does.
 *   <li>{@code hour}, {@code minute}, {@code second}: days scaled, plus the difference of the
 *       clock components (whole seconds).
 * </ul>
 */
final class DateDiffExpansion {

    private static final String YEAR_DIFF = "(EXTRACT(YEAR FROM {1}) - EXTRACT(YEAR FROM {0}))";

    private DateDiffExpansion() {}

    static SqlNode expand(String part, SqlNode start, SqlNode end) {
        String template =
                switch (part.toLowerCase(Locale.ROOT)) {
                    case "year" -> YEAR_DIFF;
                    case "quarter" -> "(" + YEAR_DIFF + " * 4 + " + diff("QUARTER") + ")";
                    case "month" -> "(" + YEAR_DIFF + " * 12 + " + diff("MONTH") + ")";
                    case "week" -> bigint("FLOOR(" + jdn("{1}") + " / 7.0) - FLOOR(" + jdn("{0}") + " / 7.0)");
                    case "day" -> bigint(days());
                    case "hour" -> bigint(hours());
                    case "minute" -> bigint(minutes());
                    case "second" -> bigint("(" + minutes() + ") * 60 + " + seconds());
                    default ->
                        throw new IllegalArgumentException("Unsupported DATEDIFF part '" + part
                                + "'; OSSIE_SQL_2026 allows year, quarter, month, week, day, hour, minute, second");
                };
        return Sql2026Shuttle.Templates.build(template, start, end);
    }

    private static String diff(String unit) {
        return "EXTRACT(" + unit + " FROM {1}) - EXTRACT(" + unit + " FROM {0})";
    }

    private static String days() {
        return "(" + jdn("{1}") + " - " + jdn("{0}") + ")";
    }

    private static String hours() {
        return days() + " * 24 + " + clockDiff("HOUR");
    }

    private static String minutes() {
        return "(" + hours() + ") * 60 + " + clockDiff("MINUTE");
    }

    private static String seconds() {
        return "FLOOR(EXTRACT(SECOND FROM CAST({1} AS TIMESTAMP))) - FLOOR(EXTRACT(SECOND FROM CAST({0} AS TIMESTAMP)))";
    }

    private static String clockDiff(String unit) {
        return "EXTRACT(" + unit + " FROM CAST({1} AS TIMESTAMP)) - EXTRACT(" + unit + " FROM CAST({0} AS TIMESTAMP))";
    }

    private static String bigint(String expr) {
        return "CAST(" + expr + " AS BIGINT)";
    }

    /** Julian day number of the date part of {@code x} (Fliegel and Van Flandern). */
    private static String jdn(String x) {
        String date = "CAST(" + x + " AS DATE)";
        String y = "EXTRACT(YEAR FROM " + date + ")";
        String m = "EXTRACT(MONTH FROM " + date + ")";
        String d = "EXTRACT(DAY FROM " + date + ")";
        String a = "FLOOR((14 - " + m + ") / 12.0)";
        String yy = "(" + y + " + 4800 - " + a + ")";
        String mm = "(" + m + " + 12 * " + a + " - 3)";
        return "(" + d + " + FLOOR((153 * " + mm + " + 2) / 5.0) + 365 * " + yy + " + FLOOR(" + yy + " / 4.0) - FLOOR("
                + yy + " / 100.0) + FLOOR(" + yy + " / 400.0) - 32045)";
    }
}
