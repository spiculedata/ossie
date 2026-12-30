/*
 *   Copyright 2026 Spicule Ltd
 *   Apache License, Version 2.0.
 */
package bi.saiku.ossie.sql.internal;

import bi.saiku.ossie.sql.OssieSql2026Rewriter.TargetEngine;

/**
 * The regular expressions {@link StringCastGuard} tests a string against before casting it to a
 * number, one per warehouse. Each accepts only strings Calcite casts to a value of the same kind: an
 * optional sign and decimal digits (no {@code 0x1A}, {@code 0o17}, {@code 0b101} or {@code 1_000},
 * which Postgres and DuckDB read as numbers), with optional surrounding ASCII whitespace.
 *
 * <ul>
 *   <li>MySQL and MariaDB: whitespace spelled out as characters ({@code [[:space:]]} also matches
 *       NBSP and other Unicode spaces, which the cast does not skip; {@code \v} is not VT in ICU);
 *       only space and tab before an integer (MySQL 8.4 reads 0 for an integer after a newline, VT,
 *       FF or CR); the end written {@code \z}, as {@code $} in ICU also matches before a final
 *       U+2028 or U+0085.
 *   <li>DuckDB: RE2's {@code [[:space:]]}, which is ASCII.
 *   <li>Postgres: whitespace spelled out as characters; {@code $} is the end of the string.
 * </ul>
 *
 * <p>A floating-point string may also be {@code NaN} or {@code Infinity}, signed, spelled as Java
 * (and Calcite) reads them, on DuckDB and Postgres; MySQL has neither, so there they fail.
 */
final class NumberPatterns {

    private static final String DIGITS = "[-+]?0*[0-9]{1,19}";

    private static final String DECIMAL = "[-+]?([0-9]+[.]?[0-9]*|[.][0-9]+)([eE][-+]?[0-9]+)?";

    private static final String SPECIAL = "[-+]?(NaN|Infinity)";

    private static final String ASCII_SPACE = "[ \t\n\u000b\f\r]*";

    private static final String MYSQL_INTEGER_LEAD = "[ \t]*";

    private static final String POSIX_SPACE = "[[:space:]]*";

    private NumberPatterns() {}

    /** An integer of up to 19 significant digits. */
    static String integer(TargetEngine engine) {
        return switch (engine) {
            case MYSQL -> "^" + MYSQL_INTEGER_LEAD + DIGITS + ASCII_SPACE + "\\z";
            case DUCKDB -> "^" + POSIX_SPACE + DIGITS + POSIX_SPACE + "$";
            default -> "^" + ASCII_SPACE + DIGITS + ASCII_SPACE + "$";
        };
    }

    /** A decimal number with an optional exponent. */
    static String decimal(TargetEngine engine) {
        return whole(engine, DECIMAL);
    }

    /** A decimal number with an optional exponent, or (not on MySQL) {@code NaN} or {@code Infinity}. */
    static String floating(TargetEngine engine) {
        return engine == TargetEngine.MYSQL ? decimal(engine) : whole(engine, "(" + DECIMAL + "|" + SPECIAL + ")");
    }

    private static String whole(TargetEngine engine, String body) {
        return switch (engine) {
            case MYSQL -> "^" + ASCII_SPACE + body + ASCII_SPACE + "\\z";
            case DUCKDB -> "^" + POSIX_SPACE + body + POSIX_SPACE + "$";
            default -> "^" + ASCII_SPACE + body + ASCII_SPACE + "$";
        };
    }
}
