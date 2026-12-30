/*
 *   Copyright 2026 Spicule Ltd
 *   Apache License, Version 2.0.
 */
package bi.saiku.ossie.sql.pushdown;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import bi.saiku.ossie.sql.OssieEngine;
import java.sql.Connection;
import java.sql.Date;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.Time;
import java.sql.Timestamp;
import java.util.ArrayList;
import java.util.List;
import java.util.function.Consumer;
import org.apache.calcite.runtime.Hook;
import org.apache.calcite.tools.Program;
import org.apache.calcite.tools.Programs;
import org.apache.calcite.util.Holder;
import org.junit.jupiter.api.Test;

/**
 * A cast of a character string to a number or a date fails when the string is not a valid value of
 * the type, as in Calcite and standard SQL; core-spec/expression_language.md gives {@code TRY_CAST}
 * as the cast that "Returns NULL on failure". MySQL returned 0 (or the leading digits, or a clamped
 * value) for an invalid number and NULL for an invalid date; DuckDB rounded {@code '1.5'} and {@code
 * '1e2'} to integers.
 */
public abstract class StringCastRoundTripContract extends ExpressionRoundTripContract {

    @Override
    protected String table() {
        return "cast_vals";
    }

    @Override
    protected List<Column> columns() {
        List<Column> all = new ArrayList<>(baseColumns());
        all.addAll(precisionColumns());
        all.addAll(whitespaceColumns());
        return List.copyOf(all);
    }

    private static List<Column> baseColumns() {
        return List.of(
                new Column("t", "VARCHAR(30)", "'abc'"),
                new Column("t2", "VARCHAR(30)", "' 12 '"),
                new Column("t3", "VARCHAR(30)", "'1.5'"),
                new Column("t4", "VARCHAR(30)", "'+5'"),
                new Column("t6", "VARCHAR(30)", "'-12'"),
                new Column("t7", "VARCHAR(30)", "''"),
                new Column("t8", "VARCHAR(30)", "'1e2'"),
                new Column("t9", "VARCHAR(30)", "'2024-02-29'"),
                new Column("t5", "VARCHAR(30)", "'2024-02-30'"),
                new Column("big", "VARCHAR(30)", "'99999999999999999999'"),
                new Column("bmax", "VARCHAR(30)", "'9223372036854775807'"),
                new Column("bmin", "VARCHAR(30)", "'-9223372036854775808'"),
                new Column("bover", "VARCHAR(30)", "'9223372036854775808'"),
                new Column("bunder", "VARCHAR(30)", "'-9223372036854775809'"),
                new Column("bzeros", "VARCHAR(30)", "' 0009223372036854775807 '"),
                new Column("imax", "VARCHAR(30)", "'2147483647'"),
                new Column("imin", "VARCHAR(30)", "'-2147483648'"),
                new Column("iover", "VARCHAR(30)", "'2147483648'"),
                new Column("ns", "VARCHAR(30)", "NULL"),
                new Column("dover", "VARCHAR(30)", "'12345'"),
                new Column("dbig", "VARCHAR(30)", "'1e400'"),
                new Column("dexp", "VARCHAR(30)", "'1e3'"),
                new Column("dmax", "VARCHAR(30)", "'99.9'"),
                new Column("dmin", "VARCHAR(30)", "'-99.9'"),
                new Column("dnear", "VARCHAR(30)", "'99.94'"),
                new Column("hex", "VARCHAR(30)", "'0x1A'"),
                new Column("unders", "VARCHAR(30)", "'1_000'"),
                new Column("inf", "VARCHAR(30)", "'inf'"),
                new Column("nan", "VARCHAR(30)", "'NaN'"),
                new Column("onex", "VARCHAR(30)", "'1abc'"),
                new Column("infinity", "VARCHAR(30)", "'Infinity'"),
                new Column("dshort", "VARCHAR(30)", "'2023-2-3'"),
                new Column("dspace", "VARCHAR(30)", "' 2023-02-03 '"),
                new Column("dtail", "VARCHAR(30)", "'2023-02-03abc'"),
                new Column("dcompact", "VARCHAR(30)", "'20240229'"),
                new Column("dslash", "VARCHAR(30)", "'2023/02/03'"),
                new Column("dtime", "VARCHAR(30)", "'2023-02-03 10:11:12'"),
                new Column("diso", "VARCHAR(30)", "'2023-02-03T10:11:12'"),
                new Column("dlong", "VARCHAR(30)", "'02023-02-03'"),
                new Column("dneg", "VARCHAR(30)", "'-2023-02-03'"),
                new Column("dzero", "VARCHAR(30)", "'0000-02-03'"),
                new Column("dyy", "VARCHAR(30)", "'23-02-03'"),
                new Column("tm", "VARCHAR(30)", "'10:11:12'"),
                new Column("tshort", "VARCHAR(30)", "'1:2:3'"),
                new Column("thm", "VARCHAR(30)", "'10:11'"),
                new Column("thour", "VARCHAR(30)", "'10'"),
                new Column("tover", "VARCHAR(30)", "'25:00:00'"),
                new Column("ttail", "VARCHAR(30)", "'10:11:12abc'"),
                new Column("tsmin", "VARCHAR(30)", "'2023-02-03 10:11'"),
                new Column("tsshort", "VARCHAR(30)", "'2023-2-3 10:11:12'"),
                new Column("tszone", "VARCHAR(30)", "'2023-02-03 10:11:12+01:00'"));
    }

    @Override
    protected List<Case> cases() {
        return commonCases();
    }

    /** The cases every warehouse must pass. */
    protected final List<Case> commonCases() {
        List<Case> all = new ArrayList<>(baseCases());
        all.addAll(precisionCases());
        all.addAll(millisecondCases());
        all.addAll(whitespaceCases());
        return List.copyOf(all);
    }

    /**
     * Whether the warehouse's cast skips only space and tab before a number (MySQL, MariaDB), so
     * that {@code '\n5'} must fail there although Calcite trims it.
     */
    protected boolean skipsOnlySpaceAndTabBeforeNumbers() {
        return false;
    }

    /** Whether the warehouse trims U+0001 from a number as Calcite does (H2, whose casts are Java's). */
    protected boolean trimsControlCharactersFromNumbers() {
        return false;
    }

    /**
     * Whether a string with an exponent casts to a DECIMAL (Postgres, H2); MySQL and DuckDB fail it,
     * as they have no exact type to truncate it in.
     */
    protected boolean castsExponentToDecimal() {
        return true;
    }

    /** Values whose DECIMAL scale or millisecond Calcite truncates or rounds as no warehouse does. */
    private static List<Column> precisionColumns() {
        return List.of(
                new Column("p125", "VARCHAR(60)", "'1.25'"),
                new Column("pneg125", "VARCHAR(60)", "'-1.25'"),
                new Column("p9996", "VARCHAR(60)", "'99.96'"),
                new Column("p999999", "VARCHAR(60)", "'99.9999'"),
                new Column("pneg9996", "VARCHAR(60)", "'-99.96'"),
                new Column("pdot99", "VARCHAR(60)", "'.99'"),
                new Column("pnegdot5", "VARCHAR(60)", "'-.5'"),
                new Column("p12345", "VARCHAR(60)", "'12.345'"),
                new Column("pnines", "VARCHAR(60)", "'0.2999999999999999999999999999999999999999'"),
                new Column("pexp", "VARCHAR(60)", "'1.29e0'"),
                new Column("p100", "VARCHAR(60)", "'100'"),
                new Column("ptime", "VARCHAR(60)", "'10:11:12.789'"),
                new Column("ptimeup", "VARCHAR(60)", "' 10:11:12.7885 '"),
                new Column("ptimedot", "VARCHAR(60)", "'10:11:12.'"),
                new Column("ptimecarry", "VARCHAR(60)", "'23:59:59.9999999'"),
                new Column("pts", "VARCHAR(60)", "'2023-02-03 10:11:12.7899'"),
                new Column("ptshalf", "VARCHAR(60)", "'2023-02-03 10:11:12.7885'"),
                new Column("ptsold", "VARCHAR(60)", "'1960-02-03 10:11:12.7885'"),
                new Column("ptscarry", "VARCHAR(60)", "'2023-12-31 23:59:59.9999'"),
                new Column("ptsfive", "VARCHAR(60)", "'2023-02-03 10:11:12.5'"),
                new Column("pday", "VARCHAR(60)", "'2023-02-03'"),
                new Column("pms1234", "VARCHAR(60)", "'2024-01-01 10:00:00.1234'"),
                new Column("pms1235", "VARCHAR(60)", "'2024-01-01 10:00:00.1235'"),
                new Column("pms1239", "VARCHAR(60)", "'2024-01-01 10:00:00.1239'"),
                new Column("pms9995", "VARCHAR(60)", "'2024-01-01 10:00:00.9995'"),
                new Column("ppre1235", "VARCHAR(60)", "'1969-12-31 23:59:59.1235'"),
                new Column("ppre9995", "VARCHAR(60)", "'1969-12-31 23:59:59.9995'"),
                new Column("p1900", "VARCHAR(60)", "'1900-01-01 00:00:00.0005'"),
                new Column("ptm1234", "VARCHAR(60)", "'10:00:00.1234'"),
                new Column("ptm1235", "VARCHAR(60)", "'10:00:00.1235'"),
                new Column("ptm0005", "VARCHAR(60)", "'00:00:00.0005'"),
                new Column("ptm9995", "VARCHAR(60)", "'10:00:00.9995'"),
                new Column("ptm1239", "VARCHAR(60)", "'10:00:00.1239'"),
                new Column("pr123", "VARCHAR(60)", "'2024-01-01 10:00:00.123'"),
                new Column("pr1", "VARCHAR(60)", "'2024-01-01 10:00:00.1'"),
                new Column("ptr123", "VARCHAR(60)", "'10:00:00.123'"),
                new Column("pc1295", "VARCHAR(60)", "'2024-01-01 10:00:00.1295'"),
                new Column("pc1996", "VARCHAR(60)", "'2024-01-01 10:00:00.1996'"),
                new Column("ptc9995", "VARCHAR(60)", "'23:59:59.9995'"));
    }

    private List<Case> precisionCases() {
        Object exponent = castsExponentToDecimal() ? 1.2 : ERROR;
        return List.of(
                new Case("CAST(p125 AS DECIMAL(3, 1))", 1.2),
                new Case("CAST(pneg125 AS DECIMAL(3, 1))", -1.2),
                new Case("CAST(p9996 AS DECIMAL(3, 1))", 99.9),
                new Case("CAST(p999999 AS DECIMAL(3, 1))", 99.9),
                new Case("CAST(p999999 AS DECIMAL(4, 2))", 99.99),
                new Case("CAST(pneg9996 AS DECIMAL(3, 1))", -99.9),
                new Case("CAST(pdot99 AS DECIMAL(2, 0))", 0),
                new Case("CAST(pnegdot5 AS DECIMAL(2, 0))", 0),
                new Case("CAST(p12345 AS DECIMAL(10, 2))", 12.34),
                new Case("CAST(p12345 AS DECIMAL(38, 1))", 12.3),
                new Case("CAST(pnines AS DECIMAL(3, 1))", 0.2),
                new Case("CAST(pexp AS DECIMAL(3, 1))", exponent),
                new Case("CAST(p100 AS DECIMAL(3, 1))", ERROR),
                new Case("CAST(p9996 AS DECIMAL(10, 1)) = 99.9", true),
                new Case("CAST(ptime AS TIME) = TIME '10:11:12'", true),
                new Case("CAST(ptime AS TIME) = TIME '10:11:12.789'", false),
                new Case("CAST(ptime AS TIME(3)) = TIME '10:11:12.789'", true),
                new Case("CAST(ptimeup AS TIME) = TIME '10:11:12'", true),
                new Case("CAST(ptimeup AS TIME(3)) = TIME '10:11:12.789'", true),
                new Case("CAST(ptimedot AS TIME) = TIME '10:11:12'", true),
                new Case("CAST(ptimecarry AS TIME) = TIME '23:59:59'", true),
                new Case("CAST(ptimecarry AS TIME(3))", ERROR),
                new Case("CAST(pts AS TIMESTAMP)", Timestamp.valueOf("2023-02-03 10:11:12")),
                new Case("CAST(pts AS TIMESTAMP(3))", Timestamp.valueOf("2023-02-03 10:11:12.79")),
                new Case("CAST(ptshalf AS TIMESTAMP(3))", Timestamp.valueOf("2023-02-03 10:11:12.789")),
                new Case("CAST(ptsold AS TIMESTAMP(3))", Timestamp.valueOf("1960-02-03 10:11:12.789")),
                new Case("CAST(ptsold AS TIMESTAMP)", Timestamp.valueOf("1960-02-03 10:11:12")),
                new Case("CAST(ptscarry AS TIMESTAMP(3))", Timestamp.valueOf("2024-01-01 00:00:00")),
                new Case("CAST(ptscarry AS TIMESTAMP)", Timestamp.valueOf("2023-12-31 23:59:59")),
                new Case("EXTRACT(SECOND FROM CAST(ptsfive AS TIMESTAMP))", 12L),
                new Case("CAST(ptsfive AS TIMESTAMP) = TIMESTAMP '2023-02-03 10:11:12'", true),
                new Case("CAST(ptsfive AS TIMESTAMP(3)) > TIMESTAMP '2023-02-03 10:11:12'", true));
    }

    /**
     * Text with more fractional digits cast to a TIME or TIMESTAMP. At precision 3, Calcite's
     * milliseconds: Avatica keeps the first three and adds one when the fourth is 5 or more, carrying
     * into the next second (Calcite 1.41 and 1.42 agree). Below precision 3 (TIMESTAMP and TIME are
     * precision 0), Ossie truncates to the precision, as it does a narrowing cast of a time or
     * timestamp: Calcite's runtime kept the milliseconds under a narrower type, which a wider literal
     * compared with then saw. And Calcite's text for a TIME or TIMESTAMP: whole seconds, the
     * milliseconds dropped.
     */
    private static List<Case> millisecondCases() {
        List<Case> cases = new ArrayList<>();
        // {column, TIMESTAMP(3) (Calcite: round at the 4th digit), truncated to 2 digits, to whole seconds}
        String[][] timestamps = {
            {"pms1234", "2024-01-01 10:00:00.123", "2024-01-01 10:00:00.12", "2024-01-01 10:00:00"},
            {"pms1235", "2024-01-01 10:00:00.124", "2024-01-01 10:00:00.12", "2024-01-01 10:00:00"},
            {"pms1239", "2024-01-01 10:00:00.124", "2024-01-01 10:00:00.12", "2024-01-01 10:00:00"},
            {"pms9995", "2024-01-01 10:00:01", "2024-01-01 10:00:00.99", "2024-01-01 10:00:00"},
            {"ppre1235", "1969-12-31 23:59:59.124", "1969-12-31 23:59:59.12", "1969-12-31 23:59:59"},
            {"ppre9995", "1970-01-01 00:00:00", "1969-12-31 23:59:59.99", "1969-12-31 23:59:59"},
            {"p1900", "1900-01-01 00:00:00.001", "1900-01-01 00:00:00", "1900-01-01 00:00:00"}
        };
        for (String[] t : timestamps) {
            cases.add(new Case("CAST(" + t[0] + " AS TIMESTAMP(3))", Timestamp.valueOf(t[1])));
            cases.add(new Case("CAST(" + t[0] + " AS TIMESTAMP(2))", Timestamp.valueOf(t[2])));
            cases.add(new Case("CAST(" + t[0] + " AS TIMESTAMP(0))", Timestamp.valueOf(t[3])));
            cases.add(new Case("CAST(" + t[0] + " AS TIMESTAMP)", Timestamp.valueOf(t[3])));
        }
        String[][] times = {
            {"ptm1234", "10:00:00.123", "10:00:00.12", "10:00:00"},
            {"ptm1235", "10:00:00.124", "10:00:00.12", "10:00:00"},
            {"ptm1239", "10:00:00.124", "10:00:00.12", "10:00:00"},
            {"ptm0005", "00:00:00.001", "00:00:00", "00:00:00"},
            {"ptm9995", "10:00:01", "10:00:00.99", "10:00:00"}
        };
        for (String[] t : times) {
            cases.add(new Case("CAST(" + t[0] + " AS TIME(3)) = TIME '" + t[1] + "'", true));
            cases.add(new Case("CAST(" + t[0] + " AS TIME(2)) = TIME '" + t[2] + "'", true));
            cases.add(new Case("CAST(" + t[0] + " AS TIME(0)) = TIME '" + t[3] + "'", true));
            cases.add(new Case("CAST(" + t[0] + " AS TIME) = TIME '" + t[3] + "'", true));
        }
        // A narrowing cast compared with a wider literal: no hidden milliseconds (#40 + #51 gave [1, 3])
        cases.add(new Case("CAST(pr123 AS TIMESTAMP(0)) = TIMESTAMP '2024-01-01 10:00:00.1'", false));
        cases.add(new Case("CAST(pr1 AS TIMESTAMP(0)) = TIMESTAMP '2024-01-01 10:00:00.1'", false));
        cases.add(new Case("CAST(pr123 AS TIMESTAMP(0)) = TIMESTAMP '2024-01-01 10:00:00.12'", false));
        cases.add(new Case("CAST(pr123 AS TIMESTAMP(0)) = TIMESTAMP '2024-01-01 10:00:00'", true));
        cases.add(new Case("CAST(pr123 AS TIMESTAMP(1)) = TIMESTAMP '2024-01-01 10:00:00.1'", true));
        cases.add(new Case("CAST(pr123 AS TIMESTAMP(1)) = TIMESTAMP '2024-01-01 10:00:00.12'", false));
        cases.add(new Case("CAST(pr123 AS TIMESTAMP) = TIMESTAMP '2024-01-01 10:00:00.12'", false));
        cases.add(new Case("CAST(ptr123 AS TIME(0)) = TIME '10:00:00.1'", false));
        cases.add(new Case("CAST(ptr123 AS TIME(0)) = TIME '10:00:00'", true));
        cases.add(new Case("CAST(ptr123 AS TIME) = TIME '10:00:00.1'", false));
        // A string literal follows the same rule: Calcite folded it rounding to milliseconds first
        for (String[] lit : LITERAL_TRUNCATIONS) {
            String literal = "CAST('" + lit[1] + "' AS " + lit[2] + ")";
            cases.add(new Case("CAST(" + lit[0] + " AS " + lit[2] + ") = " + literal, true));
            cases.add(new Case("CAST(" + lit[0] + " AS " + lit[2] + ") = '" + lit[1] + "'", true));
            cases.add(new Case(literal + " = " + lit[3], true));
        }
        cases.add(new Case(
                "CAST('2024-01-01 10:00:00.1239' AS TIMESTAMP(3))", Timestamp.valueOf("2024-01-01 10:00:00.124")));
        cases.add(new Case("CAST('2024-01-01 10:00:00.1239' AS TIMESTAMP)", Timestamp.valueOf("2024-01-01 10:00:00")));
        cases.add(
                new Case("CAST('1969-12-31 23:59:59.9995' AS TIMESTAMP(3))", Timestamp.valueOf("1970-01-01 00:00:00")));
        // Calcite reads only a date as a DATE: the text of a timestamp fails, column or literal
        cases.add(new Case("CAST(pms1234 AS DATE)", ERROR));
        cases.add(new Case("CAST('2024-01-01 10:00:00.123' AS DATE)", ERROR));
        cases.add(new Case("CAST(CAST(pts AS TIMESTAMP) AS VARCHAR(30))", "2023-02-03 10:11:12"));
        cases.add(new Case("CAST(CAST(pts AS TIMESTAMP(3)) AS VARCHAR(30))", "2023-02-03 10:11:12"));
        cases.add(new Case("CAST(CAST(pday AS TIMESTAMP) AS VARCHAR(30))", "2023-02-03 00:00:00"));
        cases.add(new Case("CAST(CAST(ppre1235 AS TIMESTAMP) AS VARCHAR(30))", "1969-12-31 23:59:59"));
        cases.add(new Case("CAST(CAST(pms9995 AS TIMESTAMP(3)) AS VARCHAR(30))", "2024-01-01 10:00:01"));
        cases.add(new Case("CAST(CAST(ptime AS TIME) AS VARCHAR(30))", "10:11:12"));
        cases.add(new Case("CAST(CAST(ptime AS TIME(3)) AS VARCHAR(30))", "10:11:12"));
        cases.add(new Case("CAST(CAST(ptm9995 AS TIME(3)) AS VARCHAR(30))", "10:00:01"));
        return cases;
    }

    /** ASCII whitespace Calcite trims, and Unicode spaces and a control character it does not. */
    private static final char[] TRIMMED = {'\n', '\r', '\f', '\u000B', '\t'};

    private static final char[] UNTRIMMED = {'\u00A0', '\u2003', '\u3000', '\u0085'};

    private static final String[][] WHITESPACE_VALUES = {
        {"n", "5"}, {"f", "1.25"}, {"d", "2023-02-03"}, {"t", "10:11:12"}, {"s", "2023-02-03 10:11:12"}
    };

    private static String whitespaceColumn(String kind, int index, boolean trimmed, boolean leading) {
        return "w" + kind + (trimmed ? "a" : "u") + index + (leading ? "l" : "r");
    }

    private static List<Column> whitespaceColumns() {
        List<Column> columns = new ArrayList<>();
        for (String[] value : WHITESPACE_VALUES) {
            for (boolean trimmed : new boolean[] {true, false}) {
                char[] chars = trimmed ? TRIMMED : UNTRIMMED;
                for (int i = 0; i < chars.length; i++) {
                    for (boolean leading : new boolean[] {true, false}) {
                        String text = leading ? chars[i] + value[1] : value[1] + chars[i];
                        columns.add(new Column(
                                whitespaceColumn(value[0], i, trimmed, leading), "VARCHAR(30)", "'" + text + "'"));
                    }
                }
            }
        }
        columns.add(new Column("wctl", "VARCHAR(30)", "'\u00015'"));
        return columns;
    }

    private List<Case> whitespaceCases() {
        List<Case> cases = new ArrayList<>();
        for (String[] value : WHITESPACE_VALUES) {
            for (boolean trimmed : new boolean[] {true, false}) {
                int count = trimmed ? TRIMMED.length : UNTRIMMED.length;
                for (int i = 0; i < count; i++) {
                    char c = trimmed ? TRIMMED[i] : UNTRIMMED[i];
                    for (boolean leading : new boolean[] {true, false}) {
                        String column = whitespaceColumn(value[0], i, trimmed, leading);
                        for (String[] target : whitespaceTargets(value[0])) {
                            Object expected = trimmed ? whitespaceValue(value[0], c, leading, target[1]) : ERROR;
                            cases.add(new Case("CAST(" + column + " AS " + target[0] + ")", expected));
                        }
                    }
                }
            }
        }
        // Calcite trims U+0001 from a number; the warehouses but H2 fail it
        cases.add(new Case("CAST(wctl AS INTEGER)", trimsControlCharactersFromNumbers() ? 5 : ERROR));
        return cases;
    }

    private Object whitespaceValue(String kind, char c, boolean leading, String value) {
        boolean number = kind.equals("n") || kind.equals("f");
        if (number && leading && c != '\t' && skipsOnlySpaceAndTabBeforeNumbers()) return ERROR;
        return switch (kind) {
            case "d" -> Date.valueOf(value);
            case "t" -> Time.valueOf(value);
            case "s" -> Timestamp.valueOf(value);
            default -> value.contains(".") ? (Object) Double.valueOf(value) : (Object) Integer.valueOf(value);
        };
    }

    private static String[][] whitespaceTargets(String kind) {
        return switch (kind) {
            case "n" -> new String[][] {{"INTEGER", "5"}, {"BIGINT", "5"}, {"DECIMAL(10, 2)", "5"}, {"DOUBLE", "5.0"}};
            case "f" -> new String[][] {{"DECIMAL(10, 2)", "1.25"}, {"DOUBLE", "1.25"}};
            case "d" -> new String[][] {{"DATE", "2023-02-03"}};
            case "t" -> new String[][] {{"TIME", "10:11:12"}};
            default -> new String[][] {{"TIMESTAMP", "2023-02-03 10:11:12"}};
        };
    }

    private List<Case> baseCases() {
        return List.of(
                new Case("CAST(t AS INTEGER)", ERROR),
                new Case("CAST(t2 AS INTEGER)", 12),
                new Case("CAST(t3 AS INTEGER)", ERROR),
                new Case("CAST(t4 AS INTEGER)", 5),
                new Case("CAST(t6 AS INTEGER)", -12),
                new Case("CAST(t7 AS INTEGER)", ERROR),
                new Case("CAST(t8 AS INTEGER)", ERROR),
                new Case("CAST(ns AS INTEGER)", null),
                new Case("CAST(t6 AS INTEGER) + 1", -11),
                new Case("CAST(t AS BIGINT)", ERROR),
                new Case("CAST(big AS BIGINT)", ERROR),
                new Case("CAST(bmax AS BIGINT)", 9223372036854775807L),
                new Case("CAST(bmin AS BIGINT)", -9223372036854775808L),
                new Case("CAST(bover AS BIGINT)", ERROR),
                new Case("CAST(bunder AS BIGINT)", ERROR),
                new Case("CAST(bzeros AS BIGINT)", 9223372036854775807L),
                new Case("CAST(imax AS INTEGER)", 2147483647),
                new Case("CAST(imin AS INTEGER)", -2147483648),
                new Case("CAST(iover AS INTEGER)", ERROR),
                new Case("CAST(bmax AS INTEGER)", ERROR),
                new Case("CAST(t AS DECIMAL(10, 2))", ERROR),
                new Case("CAST(t3 AS DECIMAL(10, 2))", 1.5),
                new Case("CAST(t8 AS DECIMAL(10, 2))", castsExponentToDecimal() ? 100 : ERROR),
                new Case("CAST(t AS DOUBLE)", ERROR),
                new Case("CAST(t2 AS DOUBLE)", 12),
                new Case("CAST(t8 AS DOUBLE)", 100),
                new Case("CAST(ns AS DOUBLE)", null),
                new Case("CAST(t9 AS DATE)", Date.valueOf("2024-02-29")),
                new Case("CAST(t5 AS DATE)", ERROR),
                new Case("CAST(t AS DATE)", ERROR),
                new Case("CAST(ns AS DATE)", null),
                // MySQL and MariaDB type a CASE of a DATE and a BIGINT error as VARCHAR unless the error is cast
                new Case("EXTRACT(DAY FROM CAST(t9 AS DATE))", 29L),
                new Case("CAST(t9 AS DATE) > DATE '2024-02-03'", true),
                // a value too large for the DECIMAL
                new Case("CAST(dover AS DECIMAL(3, 1))", ERROR),
                new Case("CAST(iover AS DECIMAL(10, 2))", ERROR),
                new Case("CAST(dbig AS DECIMAL(10, 2))", ERROR),
                new Case("CAST(dexp AS DECIMAL(3, 0))", ERROR),
                new Case("CAST(dmax AS DECIMAL(3, 1))", 99.9),
                new Case("CAST(dmin AS DECIMAL(3, 1))", -99.9),
                new Case("CAST(dnear AS DECIMAL(3, 1))", 99.9),
                new Case("CAST(t8 AS DECIMAL(3, 0))", castsExponentToDecimal() ? 100 : ERROR),
                new Case("CAST(imax AS DECIMAL(10, 0))", 2147483647),
                // numbers Calcite does not read
                new Case("CAST(hex AS INTEGER)", ERROR),
                new Case("CAST(hex AS BIGINT)", ERROR),
                new Case("CAST(hex AS DECIMAL(10, 2))", ERROR),
                new Case("CAST(hex AS DOUBLE)", ERROR),
                new Case("CAST(unders AS INTEGER)", ERROR),
                new Case("CAST(unders AS BIGINT)", ERROR),
                new Case("CAST(unders AS DECIMAL(10, 2))", ERROR),
                new Case("CAST(unders AS DOUBLE)", ERROR),
                new Case("CAST(inf AS DOUBLE)", ERROR),
                new Case("CAST(nan AS DECIMAL(10, 2))", ERROR),
                // dates in Calcite's formats only
                new Case("CAST(dshort AS DATE)", Date.valueOf("2023-02-03")),
                new Case("CAST(dspace AS DATE)", Date.valueOf("2023-02-03")),
                new Case("CAST(dtail AS DATE)", ERROR),
                new Case("CAST(dcompact AS DATE)", ERROR),
                new Case("CAST(dslash AS DATE)", ERROR),
                new Case("CAST(dtime AS DATE)", ERROR),
                new Case("CAST(diso AS DATE)", ERROR),
                new Case("CAST(dlong AS DATE)", ERROR),
                new Case("CAST(dneg AS DATE)", ERROR),
                new Case("CAST(dzero AS DATE)", ERROR),
                new Case("CAST(dyy AS DATE)", ERROR),
                new Case("CAST(tm AS DATE)", ERROR),
                new Case("CAST(tm AS TIME)", Time.valueOf("10:11:12")),
                new Case("CAST(tshort AS TIME)", Time.valueOf("01:02:03")),
                new Case("CAST(thm AS TIME)", Time.valueOf("10:11:00")),
                new Case("CAST(t9 AS TIME)", ERROR),
                new Case("CAST(thour AS TIME)", ERROR),
                new Case("CAST(tover AS TIME)", ERROR),
                new Case("CAST(ttail AS TIME)", ERROR),
                new Case("CAST(ns AS TIME)", null),
                new Case("CAST(dtime AS TIMESTAMP)", Timestamp.valueOf("2023-02-03 10:11:12")),
                new Case("CAST(t9 AS TIMESTAMP)", Timestamp.valueOf("2024-02-29 00:00:00")),
                new Case("CAST(dtail AS TIMESTAMP)", ERROR),
                new Case("CAST(diso AS TIMESTAMP)", ERROR),
                new Case("CAST(tsmin AS TIMESTAMP)", ERROR),
                new Case("CAST(tsshort AS TIMESTAMP)", ERROR),
                new Case("CAST(tszone AS TIMESTAMP)", ERROR),
                new Case("CAST(dcompact AS TIMESTAMP)", ERROR),
                new Case("CAST(ns AS TIMESTAMP)", null),
                // a character column compared with a number or a date keeps its cast
                new Case("CASE WHEN t = 1 THEN 'y' ELSE 'n' END", ERROR),
                new Case("CASE WHEN onex = 1 THEN 'y' ELSE 'n' END", ERROR),
                new Case("CASE WHEN t4 = 5 THEN 'y' ELSE 'n' END", "y"),
                new Case("CASE WHEN t2 > 11 THEN 'y' ELSE 'n' END", "y"),
                new Case("CASE WHEN dcompact = DATE '2024-02-29' THEN 'y' ELSE 'n' END", ERROR),
                new Case("CASE WHEN dshort = DATE '2023-02-03' THEN 'y' ELSE 'n' END", "y"));
    }

    /** {@link #cases()} followed by {@code more}, for a warehouse's own cases. */
    protected final List<Case> withCases(List<Case> more) {
        List<Case> all = new ArrayList<>(commonCases());
        all.addAll(more);
        return List.copyOf(all);
    }

    /** {column holding the text, the text, target type, the truncated value as a typed literal}. */
    private static final String[][] LITERAL_TRUNCATIONS = {
        {"pc1295", "2024-01-01 10:00:00.1295", "TIMESTAMP(2)", "TIMESTAMP '2024-01-01 10:00:00.12'"},
        {"pc1996", "2024-01-01 10:00:00.1996", "TIMESTAMP(1)", "TIMESTAMP '2024-01-01 10:00:00.1'"},
        {"pms9995", "2024-01-01 10:00:00.9995", "TIMESTAMP(0)", "TIMESTAMP '2024-01-01 10:00:00'"},
        {"ptc9995", "23:59:59.9995", "TIME(0)", "TIME '23:59:59'"}
    };

    /** Folded literals in a UNION ALL and an IN list of VALUES agree with the column's text. */
    @Test
    void foldedLiteralsInUnionAndValuesFollowTheColumnRule() throws Exception {
        for (String version : List.of("0.3.0.dev0", "0.2.0.dev0")) {
            String doc = version.startsWith("0.3") ? currentDoc() : legacyDoc();
            try (OssieEngine engine = engine(doc);
                    Connection open = engine.openConnection();
                    Connection factory = DriverManager.getConnection(factoryUrl(doc, version))) {
                for (String[] lit : LITERAL_TRUNCATIONS) {
                    String cast = "CAST(\"" + lit[0] + "\" AS " + lit[2] + ")";
                    String literal = "CAST('" + lit[1] + "' AS " + lit[2] + ")";
                    String union = "SELECT COUNT(DISTINCT x) FROM (SELECT " + cast + " AS x FROM \"" + table()
                            + "\" UNION ALL SELECT " + literal + " FROM (VALUES (1)) AS v(o)) AS u";
                    String in = "SELECT COUNT(*) FROM \"" + table() + "\" WHERE " + cast + " IN (SELECT " + literal
                            + " FROM (VALUES (1), (2)) AS v(o))";
                    for (Connection c : List.of(open, factory)) {
                        assertEquals(1L, count(c, union), version + " UNION: " + lit[1]);
                        assertEquals(1L, count(c, in), version + " IN VALUES: " + lit[1]);
                    }
                    assertEquals(
                            1L,
                            ((Number) engine.executeSql(union)
                                            .getRecords()
                                            .get(0)
                                            .values()
                                            .iterator()
                                            .next())
                                    .longValue(),
                            version + " executeSql UNION: " + lit[1]);
                }
            }
        }
    }

    /**
     * Text that reaches a cast through a one-row derived table, a CTE or a VALUES list follows the
     * column rule too, or the statement fails; Calcite would otherwise fold or evaluate the cast
     * itself, rounding.
     */
    @Test
    void textFromOneRowRelationsFollowsTheColumnRule() throws Exception {
        List<String> failures = new java.util.ArrayList<>();
        for (String version : List.of("0.3.0.dev0", "0.2.0.dev0")) {
            String doc = version.startsWith("0.3") ? currentDoc() : legacyDoc();
            try (OssieEngine engine = engine(doc);
                    Connection open = engine.openConnection();
                    Connection factory = DriverManager.getConnection(factoryUrl(doc, version))) {
                for (String[] lit : LITERAL_TRUNCATIONS) {
                    for (String sql : oneRowRelationCounts(lit)) {
                        String label = version + " " + sql;
                        for (Connection c : List.of(open, factory)) {
                            oneOrRefused(failures, () -> count(c, sql), label);
                        }
                        oneOrRefused(
                                failures,
                                () -> ((Number) engine.executeSql(sql)
                                                .getRecords()
                                                .get(0)
                                                .values()
                                                .iterator()
                                                .next())
                                        .longValue(),
                                "executeSql " + label);
                    }
                }
            }
        }
        assertEquals(List.of(), failures);
    }

    /**
     * A {@code Hook.PROGRAM} handler that replaces the statement's program, instead of wrapping it,
     * would leave Calcite's rounding executor on the planner: the statement fails rather than
     * return the rounded value. One that wraps it keeps the cut.
     */
    @Test
    void aReplacedPlannerProgramFailsInsteadOfRounding() throws Exception {
        String[] lit = LITERAL_TRUNCATIONS[2];
        String sql = oneRowRelationCounts(lit).get(0);
        try (OssieEngine engine = engine(currentDoc());
                Connection open = engine.openConnection()) {
            try (Hook.Closeable ignored =
                    Hook.PROGRAM.addThread((Consumer<Holder<Program>>) holder -> holder.set(Programs.standard()))) {
                Exception e = assertThrows(Exception.class, () -> count(open, sql), sql);
                String message = String.valueOf(rootCause(e).getMessage());
                // The auto-join guard (#37) makes the same check, and reports first when it is installed.
                assertTrue(
                        message.contains("program was replaced") || message.contains("replaced the program"), message);
            }
            Program noop = (planner, rel, traits, materializations, lattices) -> rel;
            try (Hook.Closeable ignored = Hook.PROGRAM.addThread(
                    (Consumer<Holder<Program>>) holder -> holder.set(Programs.sequence(noop, holder.get())))) {
                assertEquals(1L, count(open, sql), sql);
            }
            assertEquals(1L, count(open, sql), sql);
        }
    }

    /** Counts of 1 where the text from a one-row relation is cut as a column's text is. */
    private List<String> oneRowRelationCounts(String[] lit) {
        String t = "\"" + table() + "\"";
        String cast = "CAST(" + t + ".\"" + lit[0] + "\" AS " + lit[2] + ")";
        String text = "'" + lit[1] + "'";
        String varchar = "CAST(" + text + " AS VARCHAR(40))";
        String castX = "CAST(\"x\" AS " + lit[2] + ")";
        String other = lit[2].startsWith("TIME(") ? "'00:00:00'" : "'2024-01-02 00:00:00'";
        return List.of(
                "SELECT COUNT(*) FROM " + t + ", (SELECT " + text + " AS \"x\") AS \"v\" WHERE " + cast
                        + " = CAST(\"v\".\"x\" AS " + lit[2] + ")",
                "WITH \"v\"(\"x\") AS (SELECT " + text + ") SELECT COUNT(*) FROM " + t + " JOIN \"v\" ON " + cast
                        + " = " + castX,
                "SELECT COUNT(*) FROM " + t + " WHERE " + cast + " IN (SELECT " + castX + " FROM (VALUES (" + text
                        + ")) AS \"v\"(\"x\"))",
                "SELECT COUNT(*) FROM " + t + " WHERE " + cast + " IN (SELECT " + castX + " FROM (VALUES (" + varchar
                        + ")) AS \"v\"(\"x\"))",
                "SELECT COUNT(*) FROM " + t + " WHERE " + cast + " = (SELECT " + castX + " FROM (VALUES (" + text
                        + ")) AS \"v\"(\"x\"))",
                "SELECT COUNT(*) FROM (SELECT " + castX + " AS \"y\" FROM (VALUES (" + varchar
                        + ")) AS \"v\"(\"x\")) AS \"z\" WHERE \"y\" = " + lit[3],
                "SELECT COUNT(*) FROM (SELECT " + castX + " AS \"y\" FROM (VALUES (" + text + "), (" + other
                        + ")) AS \"v\"(\"x\")) AS \"z\" WHERE \"y\" = " + lit[3]);
    }

    private interface Count {
        long get() throws Exception;
    }

    /** The count is 1, or the statement fails saying Ossie cannot cut the text itself. */
    private static void oneOrRefused(List<String> failures, Count count, String label) {
        long value;
        try {
            value = count.get();
        } catch (Exception e) {
            String message = String.valueOf(rootCause(e).getMessage());
            if (!message.contains("fractional digits")) failures.add(label + " failed: " + message);
            return;
        }
        if (value != 1L) failures.add(label + " returned " + value);
    }

    private static Throwable rootCause(Throwable e) {
        Throwable t = e;
        while (t.getCause() != null && t.getCause() != t) t = t.getCause();
        return t;
    }

    private static long count(Connection connection, String sql) throws Exception {
        try (java.sql.Statement st = connection.createStatement();
                ResultSet rs = st.executeQuery(sql)) {
            rs.next();
            return rs.getLong(1);
        }
    }

    /** {bound text, condition on the cast of it, rows of the one-row table it keeps}. */
    private static final String[][] BOUND_CASTS = {
        {
            "2024-01-01 10:00:00.123",
            "CAST(CAST(? AS VARCHAR(30)) AS TIMESTAMP(0)) = TIMESTAMP '2024-01-01 10:00:00.1'",
            "0"
        },
        {
            "2024-01-01 10:00:00.123",
            "CAST(CAST(? AS VARCHAR(30)) AS TIMESTAMP(0)) = TIMESTAMP '2024-01-01 10:00:00'",
            "1"
        },
        {
            "2024-01-01 10:00:00.129",
            "CAST(CAST(? AS VARCHAR(30)) AS TIMESTAMP(1)) = TIMESTAMP '2024-01-01 10:00:00.1'",
            "1"
        },
        {
            "2024-01-01 10:00:00.1239",
            "CAST(CAST(? AS VARCHAR(30)) AS TIMESTAMP(3)) = TIMESTAMP '2024-01-01 10:00:00.124'",
            "1"
        },
        {"10:00:00.123", "CAST(CAST(? AS VARCHAR(30)) AS TIME(0)) = TIME '10:00:00.1'", "0"},
        {"10:00:00.123", "CAST(CAST(? AS VARCHAR(30)) AS TIME(0)) = TIME '10:00:00'", "1"},
        {"10:00:00.1239", "CAST(CAST(? AS VARCHAR(30)) AS TIME(3)) = TIME '10:00:00.124'", "1"}
    };

    /** A bound string cast to a time or timestamp follows the same rule as a column's text. */
    @Test
    void boundTextCastToTimeFollowsTheColumnRule() throws Exception {
        String doc = currentDoc();
        try (OssieEngine engine = engine(doc);
                Connection open = engine.openConnection();
                Connection factory = DriverManager.getConnection(factoryUrl(doc, "0.3.0.dev0"))) {
            for (String[] bound : BOUND_CASTS) {
                String sql = "SELECT COUNT(*) FROM \"" + table() + "\" WHERE " + bound[1];
                assertEquals(Long.parseLong(bound[2]), count(open, sql, bound[0]), "openConnection: " + bound[1]);
                assertEquals(Long.parseLong(bound[2]), count(factory, sql, bound[0]), "factory: " + bound[1]);
            }
        }
    }

    private static long count(Connection connection, String sql, String text) throws Exception {
        try (PreparedStatement ps = connection.prepareStatement(sql)) {
            ps.setString(1, text);
            try (ResultSet rs = ps.executeQuery()) {
                rs.next();
                return rs.getLong(1);
            }
        }
    }
}
