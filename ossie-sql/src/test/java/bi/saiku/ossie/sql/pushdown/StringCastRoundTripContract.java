/*
 *   Copyright 2026 Spicule Ltd
 *   Apache License, Version 2.0.
 */
package bi.saiku.ossie.sql.pushdown;

import java.sql.Date;
import java.sql.Time;
import java.sql.Timestamp;
import java.util.ArrayList;
import java.util.List;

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
                new Case("CAST(t8 AS DECIMAL(10, 2))", 100),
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
                new Case("CAST(t8 AS DECIMAL(3, 0))", 100),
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
}
