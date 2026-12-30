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
 * each warehouse can test before it casts ({@link StringCastGuard}), and the warehouse's function
 * that tests one.
 *
 * <p>The patterns are POSIX extended regular expressions (MySQL's ICU, MariaDB's PCRE, DuckDB's RE2
 * and Postgres read them as written); for H2, whose {@code REGEXP_LIKE} is Java's, {@code [[:space:]]} is written
 * {@code \s}. Both name the same six whitespace characters, which is what Calcite trims.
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
 */
final class CastFormats {

    private static final String SPACE = "[[:space:]]*";

    private static final String YEAR = "(000[1-9]|00[1-9][0-9]|0[1-9][0-9][0-9]|[1-9][0-9][0-9][0-9])";

    private static final String FRACTION = "([.][0-9]*)?";

    /** An optional sign and up to 19 significant digits. */
    static final String INTEGER = "^" + SPACE + "[-+]?0*[0-9]{1,19}" + SPACE + "$";

    /** An optional sign and digits; the warehouse checks the range. */
    static final String DIGITS = "^" + SPACE + "[-+]?[0-9]+" + SPACE + "$";

    private static final String DECIMAL = "[-+]?([0-9]+[.]?[0-9]*|[.][0-9]+)([eE][-+]?[0-9]+)?";

    /** A decimal number with an optional exponent, as {@code new BigDecimal(s.trim())} reads. */
    static final String NUMBER = "^" + SPACE + DECIMAL + SPACE + "$";

    /** {@link #NUMBER}, {@code NaN} or {@code Infinity}, as {@code Double.parseDouble(s.trim())} reads. */
    static final String FLOATING = "^" + SPACE + "(" + DECIMAL + "|[-+]?NaN|[-+]?Infinity)" + SPACE + "$";

    static final String DATE = "^" + SPACE + YEAR + "-(0?[1-9]|1[0-2])-(0?[1-9]|[12][0-9]|3[01])" + SPACE + "$";

    static final String TIME =
            "^" + SPACE + "([01]?[0-9]|2[0-3]):[0-5]?[0-9](:[0-5]?[0-9]" + FRACTION + ")?" + SPACE + "$";

    static final String TIMESTAMP = "^" + SPACE + YEAR + "-(0[1-9]|1[0-2])-(0[1-9]|[12][0-9]|3[01])"
            + "( ([01][0-9]|2[0-3]):[0-5][0-9]:[0-5][0-9]" + FRACTION + ")?" + SPACE + "$";

    private static final SqlFunction REGEXP_LIKE = booleanFunction("REGEXP_LIKE");

    /** MySQL's and MariaDB's {@code (value REGEXP pattern)}: MariaDB has no REGEXP_LIKE. */
    private static final SqlFunction REGEXP = infix("REGEXP");

    private static final SqlFunction REGEXP_MATCHES = booleanFunction("REGEXP_MATCHES");

    /** Postgres's {@code (value ~ pattern)}. */
    private static final SqlFunction POSIX_MATCH = infix("~");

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

    /** {@code pattern} in the syntax of {@code engine}'s regular expressions. */
    static String pattern(String pattern, TargetEngine engine) {
        return engine == TargetEngine.H2 ? pattern.replace("[[:space:]]", "\\s") : pattern;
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
