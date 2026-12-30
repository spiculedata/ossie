/*
 *   Copyright 2026 Spicule Ltd
 *   Apache License, Version 2.0.
 */
package bi.saiku.ossie.sql.internal;

import bi.saiku.ossie.sql.OssieSql2026Rewriter.TargetEngine;
import org.apache.calcite.sql.SqlCall;
import org.apache.calcite.sql.SqlFunction;
import org.apache.calcite.sql.SqlFunctionCategory;
import org.apache.calcite.sql.SqlKind;
import org.apache.calcite.sql.SqlWriter;
import org.apache.calcite.sql.type.OperandTypes;
import org.apache.calcite.sql.type.ReturnTypes;

/**
 * The character strings a cast to a number or a datetime accepts in Calcite, as regular expressions
 * each warehouse can test before it casts ({@link StringCastGuard}), and the warehouse's functions
 * that test a string against one or return the part of a string that matches one.
 *
 * <p>A {@link Format} is the body of a pattern; {@link #pattern} anchors it and adds the whitespace
 * the warehouse's cast skips and Calcite trims. Calcite trims every character up to U+0020 from a
 * number, a time or a timestamp, and {@code \s} (space, tab, LF, VT, FF, CR) from a date. The
 * patterns accept, at either end:
 *
 * <ul>
 *   <li>on DuckDB, {@code [[:space:]]}, those six characters in its RE2; on Postgres, whose
 *       {@code [[:space:]]} also matches U+2003 and U+3000, which a value's start (below) would
 *       drop, the six written out;
 *   <li>on H2, whose {@code REGEXP_LIKE} is Java's, {@code \s}, the same six;
 *   <li>on MySQL and MariaDB, before a number only space and tab, the only characters their casts
 *       skip there ({@code CAST('\n5' AS SIGNED)} is 0); before a date or time and after any
 *       value, the six. Their {@code [[:space:]]} also matches Unicode spaces (U+00A0, U+2003,
 *       U+3000, U+0085), which their casts read as the end of the value ({@code '5\u00a0'} is 5)
 *       or as an invalid one ({@code '\u00a05'} is 0), where Calcite fails, so it is not used.
 * </ul>
 *
 * The end of a MySQL, MariaDB or H2 pattern is {@code \z}: their {@code $} also matches before a
 * final line terminator, which for ICU and Java includes U+0085.
 *
 * <p>Calcite reads a date with {@code \s*(\d{1,4})-(\d{1,2})-(\d{1,2})\s*}, a timestamp as a {@code
 * yyyy-mm-dd} date optionally followed by one space and an {@code hh:mm:ss[.f]} time, and a time as
 * {@code h[:m[:s[.f]]]} with any field values (Avatica's {@code DateTimeUtils}). The patterns accept
 * a subset each warehouse reads to the same value:
 *
 * <ul>
 *   <li>the year has 4 digits and is not 0000: MySQL reads a 2-digit year as 19xx or 20xx, Calcite
 *       as 00xx, and Calcite rejects year 0;
 *   <li>months, days, hours, minutes and seconds are in range: Calcite's time adds an hour of 25 or
 *       a minute of 61 to the next field, where the warehouses fail;
 *   <li>a time has at least hours and minutes: MySQL reads {@code '10'} as 10 seconds, Calcite as
 *       10 hours.
 * </ul>
 *
 * Whether a day exists in its month is left to the warehouse's cast, which fails (MySQL: returns
 * NULL) for one that does not.
 *
 * <p>Postgres's {@code SUBSTRING(s FROM pattern)} returns the first parenthesized group of a
 * pattern that has one, so its patterns' groups are written non-capturing, {@code (?:...)}.
 */
final class CastFormats {

    private static final String YEAR = "(000[1-9]|00[1-9][0-9]|0[1-9][0-9][0-9]|[1-9][0-9][0-9][0-9])";

    private static final String FRACTION = "([.][0-9]*)?";

    /** The body of a pattern, and whether it is a number's (MySQL skips less before a number). */
    record Format(String body, boolean isNumber) {}

    /** An optional sign and up to 19 significant digits. */
    static final Format INTEGER = new Format("[-+]?0*[0-9]{1,19}", true);

    /** An optional sign and digits; the warehouse checks the range. */
    static final Format DIGITS = new Format("[-+]?[0-9]+", true);

    private static final String DECIMAL = "[-+]?([0-9]+[.]?[0-9]*|[.][0-9]+)([eE][-+]?[0-9]+)?";

    /** A decimal number with an optional exponent, as {@code new BigDecimal(s.trim())} reads. */
    static final Format NUMBER = new Format(DECIMAL, true);

    /** {@link #NUMBER}, {@code NaN} or {@code Infinity}, as {@code Double.parseDouble(s.trim())} reads. */
    static final Format FLOATING = new Format("(" + DECIMAL + "|[-+]?NaN|[-+]?Infinity)", true);

    static final Format DATE = new Format(YEAR + "-(0?[1-9]|1[0-2])-(0?[1-9]|[12][0-9]|3[01])", false);

    private static final String TIME_OF_DAY = "([01]?[0-9]|2[0-3]):[0-5]?[0-9]";

    private static final String CALENDAR_DAY = YEAR + "-(0[1-9]|1[0-2])-(0[1-9]|[12][0-9]|3[01])";

    private static final String CLOCK = " ([01][0-9]|2[0-3]):[0-5][0-9]:[0-5][0-9]";

    static final Format TIME = new Format(TIME_OF_DAY + "(:[0-5]?[0-9]" + FRACTION + ")?", false);

    static final Format TIMESTAMP = new Format(CALENDAR_DAY + "(" + CLOCK + FRACTION + ")?", false);

    /** The start of a {@link #TIME} up to its {@code digits}-th fractional digit (0 to 3). */
    static Format timeToDigits(int digits) {
        return new Format(TIME_OF_DAY + "(:[0-5]?[0-9]" + fractionTo(digits) + ")?", false);
    }

    /** The start of a {@link #TIMESTAMP} up to its {@code digits}-th fractional digit (0 to 3). */
    static Format timestampToDigits(int digits) {
        return new Format(CALENDAR_DAY + "(" + CLOCK + fractionTo(digits) + ")?", false);
    }

    private static String fractionTo(int digits) {
        return digits > 0 ? "([.][0-9]{1," + digits + "})?" : "";
    }

    /** A fraction of a second whose fourth digit rounds the milliseconds up, as Calcite does. */
    static final String ROUNDS_UP = "[.][0-9]{3}[5-9]";

    /** MySQL and MariaDB whitespace: see the class comment. */
    private static final String MYSQL_NUMBER_SPACE = "[ \\t]*";

    /** Space, tab, LF, VT, FF and CR. */
    private static final String ASCII_SPACE = "[ \\t\\n\\x0B\\f\\r]*";

    /**
     * A decimal number without an exponent and with at most {@code integerDigits} significant
     * digits before its point, so that it fits a DECIMAL(p, s) with p - s = {@code integerDigits}
     * once truncated to s fractional digits.
     */
    static Format decimal(int integerDigits) {
        String integer = integerDigits > 0 ? "0*[0-9]{1," + integerDigits + "}" : "0+";
        return new Format("[-+]?(" + integer + "([.][0-9]*)?|0*[.][0-9]+)", true);
    }

    /** The start of a decimal number up to its {@code scale}-th fractional digit. */
    static Format decimalToScale(int scale) {
        return new Format(scale > 0 ? "[-+]?[0-9]*([.][0-9]{0," + scale + "})?" : "[-+]?[0-9]*", true);
    }

    private static final SqlFunction REGEXP_LIKE = booleanFunction("REGEXP_LIKE");

    /** MySQL's and MariaDB's {@code (value REGEXP pattern)}: MariaDB has no REGEXP_LIKE. */
    private static final SqlFunction REGEXP = infix("REGEXP");

    private static final SqlFunction REGEXP_MATCHES = booleanFunction("REGEXP_MATCHES");

    /** Postgres's {@code (value ~ pattern)}. */
    private static final SqlFunction POSIX_MATCH = infix("~");

    private static final SqlFunction REGEXP_SUBSTR = stringFunction("REGEXP_SUBSTR");

    private static final SqlFunction REGEXP_EXTRACT = stringFunction("REGEXP_EXTRACT");

    /** Postgres's {@code SUBSTRING(value FROM pattern)}. */
    private static final SqlFunction SUBSTRING_FROM =
            new SqlFunction(
                    "SUBSTRING",
                    SqlKind.OTHER_FUNCTION,
                    ReturnTypes.ARG0_NULLABLE,
                    null,
                    OperandTypes.STRING_STRING,
                    SqlFunctionCategory.STRING) {
                @Override
                public void unparse(SqlWriter writer, SqlCall call, int leftPrec, int rightPrec) {
                    SqlWriter.Frame frame = writer.startFunCall("SUBSTRING");
                    call.operand(0).unparse(writer, 0, 0);
                    writer.sep("FROM");
                    call.operand(1).unparse(writer, 0, 0);
                    writer.endFunCall(frame);
                }
            };

    private CastFormats() {}

    /** The function that tests a string against a pattern on {@code engine}. */
    static SqlFunction matcher(TargetEngine engine) {
        return switch (engine) {
            case MYSQL -> REGEXP;
            case H2 -> REGEXP_LIKE;
            case DUCKDB -> REGEXP_MATCHES;
            case POSTGRES -> POSIX_MATCH;
            case OTHER -> throw new IllegalArgumentException("No regular expressions for " + engine);
        };
    }

    /**
     * The function that returns the start of a string that matches a {@link #prefix} on {@code
     * engine}: {@code REGEXP_SUBSTR} (MySQL, MariaDB, H2), {@code REGEXP_EXTRACT} (DuckDB), {@code
     * SUBSTRING(s FROM pattern)} (Postgres).
     */
    static SqlFunction extractor(TargetEngine engine) {
        return switch (engine) {
            case MYSQL, H2 -> REGEXP_SUBSTR;
            case DUCKDB -> REGEXP_EXTRACT;
            case POSTGRES -> SUBSTRING_FROM;
            case OTHER -> throw new IllegalArgumentException("No regular expressions for " + engine);
        };
    }

    /** {@code format} as a whole string on {@code engine}, with surrounding whitespace. */
    static String pattern(Format format, TargetEngine engine) {
        return syntax("^" + leading(format, engine) + format.body() + trailing(engine) + end(engine), engine);
    }

    /** {@code format} at the start of a string on {@code engine}, after leading whitespace. */
    static String prefix(Format format, TargetEngine engine) {
        return syntax("^" + leading(format, engine) + format.body(), engine);
    }

    /** {@code regex}, unanchored, on {@code engine}. */
    static String anywhere(String regex, TargetEngine engine) {
        return syntax(regex, engine);
    }

    private static String leading(Format format, TargetEngine engine) {
        if (engine == TargetEngine.MYSQL && format.isNumber()) return MYSQL_NUMBER_SPACE;
        return trailing(engine);
    }

    private static String trailing(TargetEngine engine) {
        return switch (engine) {
            case MYSQL, POSTGRES -> ASCII_SPACE;
            case H2 -> "\\s*";
            default -> "[[:space:]]*";
        };
    }

    private static String end(TargetEngine engine) {
        return engine == TargetEngine.MYSQL || engine == TargetEngine.H2 ? "\\z" : "$";
    }

    private static String syntax(String regex, TargetEngine engine) {
        return engine == TargetEngine.POSTGRES ? regex.replace("(", "(?:") : regex;
    }

    /** {@code (value <operator> pattern)}. */
    private static SqlFunction infix(String operator) {
        return new SqlFunction(
                operator,
                SqlKind.OTHER_FUNCTION,
                ReturnTypes.BOOLEAN_NULLABLE,
                null,
                OperandTypes.STRING_STRING,
                SqlFunctionCategory.STRING) {
            @Override
            public void unparse(SqlWriter writer, SqlCall call, int leftPrec, int rightPrec) {
                SqlWriter.Frame frame = writer.startList("(", ")");
                call.operand(0).unparse(writer, 0, 0);
                writer.sep(operator);
                call.operand(1).unparse(writer, 0, 0);
                writer.endList(frame);
            }
        };
    }

    private static SqlFunction stringFunction(String name) {
        return new SqlFunction(
                name,
                SqlKind.OTHER_FUNCTION,
                ReturnTypes.ARG0_NULLABLE,
                null,
                OperandTypes.STRING_STRING,
                SqlFunctionCategory.STRING);
    }

    private static SqlFunction booleanFunction(String name) {
        return new SqlFunction(
                name,
                SqlKind.OTHER_FUNCTION,
                ReturnTypes.BOOLEAN_NULLABLE,
                null,
                OperandTypes.STRING_STRING,
                SqlFunctionCategory.STRING);
    }
}
