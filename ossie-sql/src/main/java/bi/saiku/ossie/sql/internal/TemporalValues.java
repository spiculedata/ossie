/*
 *   Copyright 2026 Spicule Ltd
 *   Apache License, Version 2.0.
 */
package bi.saiku.ossie.sql.internal;

import java.sql.SQLException;
import java.sql.Time;
import java.sql.Timestamp;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.LocalTime;
import java.time.OffsetDateTime;
import java.time.OffsetTime;
import java.time.ZoneOffset;
import java.time.ZonedDateTime;
import java.time.format.DateTimeFormatter;
import java.time.format.DateTimeParseException;
import java.util.Locale;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.apache.calcite.sql.type.SqlTypeName;

/**
 * Dates, times and timestamps bound as parameters, as Calcite holds them: a wall-clock value
 * without a time zone, with at most milliseconds.
 */
final class TemporalValues {

    private static final int MAX_FRACTION_DIGITS = 3;
    private static final int MIN_YEAR = 1;
    private static final int MAX_YEAR = 9999;
    private static final String FIRST_DAY_TEXT = "0001-01-01";
    private static final int NANOS_PER_MILLI = 1_000_000;
    private static final long MILLIS_PER_SECOND = 1000;
    private static final DateTimeFormatter TIME_TEXT = DateTimeFormatter.ofPattern("HH:mm:ss.SSS", Locale.ROOT);
    private static final DateTimeFormatter TIMESTAMP_TEXT =
            DateTimeFormatter.ofPattern("uuuu-MM-dd HH:mm:ss.SSS", Locale.ROOT);

    /** {@code yyyy-MM-dd[( |T)HH:mm[:ss[.f...]]]}. */
    private static final Pattern TIMESTAMP_PATTERN =
            Pattern.compile("(\\d{4}-\\d{2}-\\d{2})(?:[ T](\\d{2}:\\d{2}(?::\\d{2}(?:\\.(\\d+))?)?))?");

    /** {@code HH:mm[:ss[.f...]]}. */
    private static final Pattern TIME_PATTERN = Pattern.compile("(\\d{2}:\\d{2}(?::\\d{2}(?:\\.(\\d+))?)?)");

    private TemporalValues() {}

    /**
     * The text, as the warehouse reads it, of a value bound to a parameter of type {@code kind}
     * (DATE, TIME or TIMESTAMP). Calcite's number for the type (days since 1970-01-01, milliseconds
     * of the day, milliseconds since 1970-01-01 00:00:00), a {@code java.time} or {@code java.sql}
     * value, or text in the forms above.
     *
     * @throws SQLException for a value with a time zone, more than milliseconds, or that is not of
     *     the type
     */
    static String text(SqlTypeName kind, Object value) throws SQLException {
        requireNoZone(value);
        Object local = local(kind, value);
        requireMilliseconds(local);
        requireFourDigitYear(local, value);
        return switch (kind) {
            case DATE -> {
                if (local instanceof LocalDate d) yield d.toString();
                if (local instanceof LocalDateTime t && t.toLocalTime().equals(LocalTime.MIDNIGHT)) {
                    yield t.toLocalDate().toString();
                }
                throw notOfType(kind, value);
            }
            case TIME -> {
                if (local instanceof LocalTime t) yield TIME_TEXT.format(t);
                throw notOfType(kind, value);
            }
            default -> {
                if (local instanceof LocalDateTime t) yield TIMESTAMP_TEXT.format(t);
                if (local instanceof LocalDate d) yield TIMESTAMP_TEXT.format(d.atStartOfDay());
                throw notOfType(kind, value);
            }
        };
    }

    /**
     * @throws SQLException when {@code local} is a date or timestamp outside years 0001 to 9999, which
     *     warehouses do not read back from text (MySQL turns {@code +10000-01-01} into NULL)
     */
    private static void requireFourDigitYear(Object local, Object value) throws SQLException {
        LocalDate date = local instanceof LocalDateTime t ? t.toLocalDate() : local instanceof LocalDate d ? d : null;
        if (date == null || (date.getYear() >= MIN_YEAR && date.getYear() <= MAX_YEAR)) return;
        throw new SQLException("Date or timestamp parameter '" + value + "' has year " + date.getYear()
                + "; bind a year from " + MIN_YEAR + " to " + MAX_YEAR + ".");
    }

    /**
     * @throws SQLException when a {@code java.sql} value is before 0001-01-01 00:00 in the JVM's
     *     calendar: {@code toLocalDateTime} and {@code toLocalDate} drop the era, so 6 BC would be
     *     bound as 0006-01-01
     */
    static void requireCommonEra(Object value) throws SQLException {
        long millis;
        long firstMillis;
        if (value instanceof Timestamp t) {
            millis = t.getTime();
            firstMillis = Timestamp.valueOf(FIRST_DAY_TEXT + " 00:00:00").getTime();
        } else if (value instanceof java.sql.Date d) {
            millis = d.getTime();
            firstMillis = java.sql.Date.valueOf(FIRST_DAY_TEXT).getTime();
        } else {
            return;
        }
        if (millis >= firstMillis) return;
        throw new SQLException("Date or timestamp parameter '" + value + "' is before year " + MIN_YEAR
                + "; bind a year from " + MIN_YEAR + " to " + MAX_YEAR + ".");
    }

    /** {@code value} as a {@code java.time} local value where it is one; otherwise itself. */
    private static Object local(SqlTypeName kind, Object value) throws SQLException {
        if (value instanceof Number n && !(value instanceof Double) && !(value instanceof Float)) {
            long v = n.longValue();
            return switch (kind) {
                case DATE -> LocalDate.ofEpochDay(v);
                case TIME -> LocalTime.ofNanoOfDay(Math.floorMod(v, 86_400_000L) * NANOS_PER_MILLI);
                default ->
                    LocalDateTime.ofEpochSecond(
                            Math.floorDiv(v, MILLIS_PER_SECOND),
                            (int) Math.floorMod(v, MILLIS_PER_SECOND) * NANOS_PER_MILLI,
                            ZoneOffset.UTC);
            };
        }
        requireCommonEra(value);
        if (value instanceof Timestamp t) return t.toLocalDateTime();
        if (value instanceof java.sql.Date d) return d.toLocalDate();
        if (value instanceof Time t) {
            return t.toLocalTime().withNano((int) Math.floorMod(t.getTime(), MILLIS_PER_SECOND) * NANOS_PER_MILLI);
        }
        if (value instanceof String s) return parse(kind, s.trim());
        return value;
    }

    private static Object parse(SqlTypeName kind, String text) throws SQLException {
        try {
            if (kind == SqlTypeName.TIME) {
                Matcher m = TIME_PATTERN.matcher(text);
                if (m.matches()) return checkedFraction(text, m.group(2), LocalTime.parse(m.group(1)));
            } else {
                Matcher m = TIMESTAMP_PATTERN.matcher(text);
                if (m.matches()) {
                    LocalDate date = LocalDate.parse(m.group(1));
                    if (m.group(2) == null) return date;
                    return checkedFraction(text, m.group(3), date.atTime(LocalTime.parse(m.group(2))));
                }
            }
        } catch (DateTimeParseException e) {
            throw notOfType(kind, text);
        }
        throw notOfType(kind, text);
    }

    /** {@code value} after checking the fraction digits of its text; java.time parses nanoseconds. */
    private static Object checkedFraction(String text, String fraction, Object value) throws SQLException {
        if (fraction != null && fraction.replaceAll("0+$", "").length() > MAX_FRACTION_DIGITS) {
            throw tooPrecise(text);
        }
        return value;
    }

    /**
     * Throws when {@code value} is a time or timestamp with more than milliseconds. Any other value
     * passes.
     */
    static void requireMilliseconds(Object value) throws SQLException {
        int nanos;
        if (value instanceof Timestamp t) nanos = t.getNanos();
        else if (value instanceof LocalDateTime t) nanos = t.getNano();
        else if (value instanceof LocalTime t) nanos = t.getNano();
        else if (value instanceof OffsetDateTime t) nanos = t.getNano();
        else if (value instanceof OffsetTime t) nanos = t.getNano();
        else if (value instanceof ZonedDateTime t) nanos = t.getNano();
        else if (value instanceof Instant t) nanos = t.getNano();
        else return;
        if (nanos % NANOS_PER_MILLI != 0) throw tooPrecise(value);
    }

    /**
     * For a parameter compared with a column Calcite types as ANY: throws when {@code value} is a
     * time or timestamp, or text in the forms of {@link #text}, with more than milliseconds. A
     * value with a time zone is allowed here, as such a column may have one.
     */
    static void requireUntypedMilliseconds(Object value) throws SQLException {
        requireMilliseconds(value);
        if (!(value instanceof String s)) return;
        Matcher timestamp = TIMESTAMP_PATTERN.matcher(s.trim());
        Matcher time = TIME_PATTERN.matcher(s.trim());
        String fraction = timestamp.lookingAt() ? timestamp.group(3) : time.lookingAt() ? time.group(2) : null;
        checkedFraction(s, fraction, value);
    }

    /** Throws when {@code value} carries a time zone or offset. */
    static void requireNoZone(Object value) throws SQLException {
        if (value instanceof OffsetDateTime
                || value instanceof OffsetTime
                || value instanceof ZonedDateTime
                || value instanceof Instant) {
            throw new SQLException("Parameter '" + value + "' has a time zone or offset; Calcite's TIME and TIMESTAMP"
                    + " have none, so it can't be compared exactly. Bind the wall-clock value as a LocalDateTime or"
                    + " LocalTime.");
        }
    }

    private static SQLException tooPrecise(Object value) {
        return new SQLException("Time or timestamp parameter '" + value
                + "' has more than 3 fractional digits; Calcite compares times and timestamps at"
                + " millisecond precision and would truncate it. Bind at most milliseconds.");
    }

    private static SQLException notOfType(SqlTypeName kind, Object value) {
        String form =
                switch (kind) {
                    case DATE -> "yyyy-MM-dd";
                    case TIME -> "HH:mm:ss.SSS";
                    default -> "yyyy-MM-dd HH:mm:ss.SSS";
                };
        return new SQLException("Parameter '" + value + "' (" + value.getClass().getSimpleName() + ") is not a "
                + kind.getName() + "; bind a " + kind.getName() + " value or text like '" + form + "'.");
    }
}
