/*
 *   Copyright 2026 Spicule Ltd
 *   Apache License, Version 2.0.
 */
package bi.saiku.ossie.sql.pushdown;

import java.util.ArrayList;
import java.util.List;

/**
 * CHAR(n) values keep their trailing pad inside expressions, as in Calcite and standard SQL: {@code
 * CAST('abc' AS CHAR(5)) || '|'} is {@code 'abc  |'}, and {@code CAST(s AS CHAR(2))} truncates.
 * Calcite types such an expression CHAR and pads its value when reading it, so a warehouse that
 * drops the pad first (Postgres when a bpchar meets a text function, MySQL and DuckDB, which do not
 * pad a CAST to CHAR) returned the pad in the wrong place ({@code 'abc|  '}); DuckDB did not
 * truncate a CAST to CHAR(n) at all.
 *
 * <p>A CHAR column keeps its pad where the warehouse stores one: H2 and Postgres. MySQL CHAR columns
 * are exposed as VARCHAR (MySQL strips the pad when reading them) and DuckDB has no CHAR type, so
 * their values have no pad to keep. A CHAR value converted to VARCHAR, explicitly or by Calcite
 * (a CASE of CHAR and VARCHAR branches), loses its pad, as on Postgres; see {@code
 * CharKeyRoundTripContract}.
 */
public abstract class CharPaddingRoundTripContract extends ExpressionRoundTripContract {

    @Override
    protected String table() {
        return "char_vals";
    }

    /** Whether the warehouse's CHAR(5) column reads back padded. */
    protected boolean charColumnsArePadded() {
        return true;
    }

    /** Whether the warehouse has CHAR_LENGTH (DuckDB does not; Calcite's name for it fails there). */
    protected boolean hasCharLength() {
        return true;
    }

    @Override
    protected List<Column> columns() {
        return List.of(
                new Column("s", "VARCHAR(20)", "'abc'"),
                new Column("c", "CHAR(5)", "'ab'"),
                new Column("n", "INT", "-1"));
    }

    @Override
    protected List<Case> cases() {
        boolean padded = charColumnsArePadded();
        List<Case> cases = new ArrayList<>(List.of(
                new Case("CAST(s AS CHAR(2))", "ab"),
                new Case("CAST(s AS CHAR(5))", "abc  "),
                new Case("CAST(s AS CHAR(5)) || '|'", "abc  |"),
                new Case("'|' || CAST(s AS CHAR(5))", "|abc  "),
                new Case("CAST(s AS CHAR(2)) || '|'", "ab|"),
                new Case("CASE WHEN n < 0 THEN 'a' ELSE 'bcd' END", "a  "),
                new Case("CASE WHEN n < 0 THEN 'a' ELSE 'bcd' END || '|'", "a  |"),
                new Case("TRIM(CAST(s AS CHAR(5))) || '|'", "abc|"),
                new Case("c", padded ? "ab   " : "ab"),
                new Case("c || '|'", padded ? "ab   |" : "ab|"),
                new Case("c || s", padded ? "ab   abc" : "ababc"),
                new Case("UPPER(c) || '|'", padded ? "AB   |" : "AB|"),
                new Case("POSITION(' ' IN c)", padded ? 3 : 0),
                new Case("SUBSTRING(c FROM 3)", padded ? "   " : ""),
                // converting a CHAR value to VARCHAR drops its pad (CharComparison), as on Postgres
                new Case("CAST(c AS VARCHAR(5)) || '|'", "ab|"),
                new Case("COALESCE(c, 'x') || '|'", padded ? "ab   |" : "ab|"),
                new Case("CASE WHEN n < 0 THEN c ELSE s END || '|'", "ab|"),
                new Case("TRIM(c) || '|'", "ab|"),
                new Case("CASE WHEN c = 'ab' THEN 1 ELSE 0 END", 1)));
        if (hasCharLength()) {
            cases.add(new Case("CHAR_LENGTH(CAST(s AS CHAR(5)))", 5));
            cases.add(new Case("CHAR_LENGTH(c)", padded ? 5 : 2));
        }
        return List.copyOf(cases);
    }
}
