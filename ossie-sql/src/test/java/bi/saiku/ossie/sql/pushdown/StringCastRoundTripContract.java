/*
 *   Copyright 2026 Spicule Ltd
 *   Apache License, Version 2.0.
 */
package bi.saiku.ossie.sql.pushdown;

import java.sql.Date;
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
                new Column("ns", "VARCHAR(30)", "NULL"));
    }

    @Override
    protected List<Case> cases() {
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
                new Case("CAST(t9 AS DATE) > DATE '2024-02-03'", true));
    }
}
