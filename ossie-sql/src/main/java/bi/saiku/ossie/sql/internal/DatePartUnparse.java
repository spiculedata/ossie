/*
 *   Copyright 2026 Spicule Ltd
 *   Apache License, Version 2.0.
 */
package bi.saiku.ossie.sql.internal;

import org.apache.calcite.avatica.util.TimeUnitRange;
import org.apache.calcite.sql.SqlCall;
import org.apache.calcite.sql.SqlIntervalQualifier;
import org.apache.calcite.sql.SqlKind;
import org.apache.calcite.sql.SqlLiteral;
import org.apache.calcite.sql.SqlNode;
import org.apache.calcite.sql.SqlWriter;

/**
 * Unparses the {@code EXTRACT} units whose numbering differs between Calcite and a warehouse, so a
 * pushed-down date part returns the value Calcite itself would compute.
 *
 * <p>Calcite's {@code DOW} (also reached through {@code DAYOFWEEK(d)}) counts Sunday as 1 and
 * Saturday as 7, and its {@code WEEK} (also {@code WEEK(d)}) is the ISO 8601 week number. Calcite's
 * stock dialects push both down as {@code EXTRACT(DOW ...)} and {@code EXTRACT(WEEK ...)}, which
 * the warehouses read differently:
 *
 * <ul>
 *   <li>PostgreSQL and DuckDB count {@code DOW} from Sunday as 0. H2's {@code DOW} follows the JVM's
 *       default locale (Monday is 1 in most of Europe). On these three, {@code DOW} is written as
 *       {@code (MOD(EXTRACT(ISODOW FROM d), 7) + 1)}; ISODOW (Monday 1 .. Sunday 7) does not depend
 *       on a locale or session setting.
 *   <li>H2's {@code WEEK} also follows the locale (in the US, weeks start on Sunday and week 1 holds
 *       January 1); it is written as {@code ISO_WEEK(d)}.
 *   <li>MySQL's {@code EXTRACT(WEEK)} is {@code WEEK(d, 0)}: weeks start on Sunday and number from
 *       0. It is written as {@code WEEK(d, 3)}, MySQL's ISO 8601 mode. MySQL's {@code DOW} is
 *       already right: Calcite's MySQL dialect writes it as {@code DAYOFWEEK(d)}, Sunday 1.
 * </ul>
 *
 * <p>PostgreSQL's and DuckDB's {@code WEEK} are ISO already. {@code DOY}, {@code QUARTER} and
 * {@code ISODOW} agree on every engine and are left alone.
 */
final class DatePartUnparse {

    /** Number of days in a week, for the Sunday-first shift of the ISO day number. */
    private static final String DAYS_PER_WEEK = "7";

    /** MySQL {@code WEEK} mode 3: weeks start on Monday, numbered 1 to 53 as in ISO 8601. */
    private static final String MYSQL_ISO_WEEK_MODE = "3";

    private DatePartUnparse() {}

    /**
     * For PostgreSQL and DuckDB: writes an {@code EXTRACT(DOW ...)} call as Calcite's Sunday-first
     * day number and returns true; returns false for any other call.
     */
    static boolean postgresOrDuckDb(SqlWriter writer, SqlCall call) {
        if (extractUnit(call) != TimeUnitRange.DOW) return false;
        sundayFirstDayOfWeek(writer, call.operand(1));
        return true;
    }

    /**
     * For H2: writes an {@code EXTRACT(DOW ...)} or {@code EXTRACT(WEEK ...)} call with Calcite's
     * numbering and returns true; returns false for any other call.
     */
    static boolean h2(SqlWriter writer, SqlCall call) {
        TimeUnitRange unit = extractUnit(call);
        if (unit == TimeUnitRange.DOW) {
            sundayFirstDayOfWeek(writer, call.operand(1));
            return true;
        }
        if (unit != TimeUnitRange.WEEK) return false;
        SqlWriter.Frame frame = writer.startFunCall("ISO_WEEK");
        call.operand(1).unparse(writer, 0, 0);
        writer.endFunCall(frame);
        return true;
    }

    /**
     * For MySQL: writes an {@code EXTRACT(WEEK ...)} call as the ISO week number and returns true;
     * returns false for any other call.
     */
    static boolean mysql(SqlWriter writer, SqlCall call) {
        if (extractUnit(call) != TimeUnitRange.WEEK) return false;
        SqlWriter.Frame frame = writer.startFunCall("WEEK");
        call.operand(1).unparse(writer, 0, 0);
        writer.sep(",", true);
        writer.literal(MYSQL_ISO_WEEK_MODE);
        writer.endFunCall(frame);
        return true;
    }

    /** {@code (MOD(EXTRACT(ISODOW FROM d), 7) + 1)}: Sunday 1 .. Saturday 7. */
    private static void sundayFirstDayOfWeek(SqlWriter writer, SqlNode date) {
        SqlWriter.Frame sum = writer.startList("(", ")");
        SqlWriter.Frame mod = writer.startFunCall("MOD");
        SqlWriter.Frame extract = writer.startFunCall("EXTRACT");
        writer.keyword("ISODOW");
        writer.keyword("FROM");
        date.unparse(writer, 0, 0);
        writer.endFunCall(extract);
        writer.sep(",", true);
        writer.literal(DAYS_PER_WEEK);
        writer.endFunCall(mod);
        writer.sep("+");
        writer.literal("1");
        writer.endList(sum);
    }

    /** The unit of an {@code EXTRACT(unit FROM d)} call, or null for any other call. */
    private static TimeUnitRange extractUnit(SqlCall call) {
        if (call.getKind() != SqlKind.EXTRACT || call.operandCount() != 2) return null;
        SqlNode unit = call.operand(0);
        if (unit instanceof SqlIntervalQualifier qualifier) return qualifier.timeUnitRange;
        if (unit instanceof SqlLiteral literal && literal.getValue() instanceof TimeUnitRange range) return range;
        return null;
    }
}
