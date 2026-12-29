/*
 *   Copyright 2026 Spicule Ltd
 *   Apache License, Version 2.0.
 */
package bi.saiku.ossie.sql.internal;

import java.sql.Types;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.LocalTime;
import java.time.format.DateTimeFormatter;
import java.time.format.DateTimeParseException;
import java.util.Locale;
import java.util.Set;
import java.util.regex.Pattern;

/**
 * The kind of column a shelf filter value is compared with, from the JDBC type Calcite infers for
 * its parameter, and how a value of each non-character kind is written as a SQL literal. A value
 * that is not a valid literal of its kind is rejected rather than left to the warehouse to coerce.
 */
enum FilterValueKind {
    CHARACTER,
    NUMERIC,
    DATE,
    TIME,
    TIMESTAMP,
    BOOLEAN,
    /** Any other type: the value is written as a string literal that Calcite converts. */
    OTHER;

    private static final Pattern PLAIN_NUMBER = Pattern.compile("-?\\d+(\\.\\d+)?");
    private static final DateTimeFormatter TIME_OF_DAY = DateTimeFormatter.ofPattern("HH:mm:ss[.SSSSSSSSS]");

    private static final Set<Integer> CHARACTER_TYPES = Set.of(
            Types.CHAR,
            Types.VARCHAR,
            Types.LONGVARCHAR,
            Types.NCHAR,
            Types.NVARCHAR,
            Types.LONGNVARCHAR,
            Types.CLOB,
            Types.NCLOB);

    private static final Set<Integer> NUMERIC_TYPES = Set.of(
            Types.TINYINT,
            Types.SMALLINT,
            Types.INTEGER,
            Types.BIGINT,
            Types.DECIMAL,
            Types.NUMERIC,
            Types.REAL,
            Types.FLOAT,
            Types.DOUBLE);

    static FilterValueKind of(int jdbcType) {
        if (CHARACTER_TYPES.contains(jdbcType)) return CHARACTER;
        if (NUMERIC_TYPES.contains(jdbcType)) return NUMERIC;
        return switch (jdbcType) {
            case Types.DATE -> DATE;
            case Types.TIME -> TIME;
            case Types.TIMESTAMP -> TIMESTAMP;
            case Types.BOOLEAN, Types.BIT -> BOOLEAN;
            default -> OTHER;
        };
    }

    /**
     * {@code value} as a SQL literal of this kind.
     *
     * @throws IllegalArgumentException when the value is not a valid literal of this kind
     */
    String inline(String value) {
        return switch (this) {
            case NUMERIC -> number(value);
            case DATE -> "DATE '" + parse(value, "a date (yyyy-MM-dd)", LocalDate::parse) + "'";
            case TIME -> "TIME '" + TIME_OF_DAY.format(parse(value, "a time (HH:mm:ss)", LocalTime::parse)) + "'";
            case TIMESTAMP -> "TIMESTAMP '" + timestamp(value) + "'";
            case BOOLEAN -> bool(value);
            case CHARACTER, OTHER -> OssieShelfSqlTranslator.stringLiteral(value);
        };
    }

    private static String number(String value) {
        if (!PLAIN_NUMBER.matcher(value).matches()) throw notA(value, "a number (digits, optional sign and decimals)");
        return value;
    }

    private static String bool(String value) {
        return switch (value.toLowerCase(Locale.ROOT)) {
            case "true", "1" -> "TRUE";
            case "false", "0" -> "FALSE";
            default -> throw notA(value, "a boolean (true, false, 1 or 0)");
        };
    }

    /** {@code yyyy-MM-dd}, or a date and time separated by a space or {@code T}. */
    private static String timestamp(String value) {
        String what = "a timestamp (yyyy-MM-dd HH:mm:ss)";
        LocalDateTime t = value.length() == 10
                ? parse(value, what, LocalDate::parse).atStartOfDay()
                : parse(value, what, v -> LocalDateTime.parse(isoDateTime(v)));
        return t.toLocalDate() + " " + TIME_OF_DAY.format(t.toLocalTime());
    }

    private static String isoDateTime(String value) {
        if (value.length() > 10 && value.charAt(10) == ' ') return value.substring(0, 10) + 'T' + value.substring(11);
        return value;
    }

    private static <T> T parse(String value, String what, java.util.function.Function<String, T> parser) {
        try {
            return parser.apply(value);
        } catch (DateTimeParseException e) {
            throw notA(value, what);
        }
    }

    private static IllegalArgumentException notA(String value, String what) {
        return new IllegalArgumentException(
                "Filter value '" + value + "' is not " + what + ", the type of the field it filters");
    }
}
