/*
 *   Copyright 2026 Spicule Ltd
 *   Apache License, Version 2.0.
 */
package bi.saiku.ossie.sql.pushdown;

import java.util.List;

/**
 * {@code SUBSTRING(s FROM start [FOR length])} with Calcite's (standard SQL) semantics on every
 * warehouse: the result is the characters at positions {@code start} to {@code start + length - 1}
 * that exist, so a start of zero or less does not count from the end of the string and shortens the
 * result; a negative length is an error. MySQL, H2 and DuckDB count a negative start from the end
 * (MySQL also returns '' for a start of 0) and return a value for a negative length. H2 returns ''
 * when start + length is beyond the INTEGER range.
 */
public abstract class SubstringRoundTripContract extends ExpressionRoundTripContract {

    @Override
    protected String table() {
        return "substr_vals";
    }

    @Override
    protected List<Column> columns() {
        return List.of(
                new Column("s", "VARCHAR(20)", "'abc'"),
                new Column("n", "INT", "-1"),
                new Column("z", "INT", "0"),
                new Column("m", "INT", "2"),
                new Column("k", "INT", "-2"),
                new Column("nn", "INT", "NULL"),
                new Column("imax", "INT", "2147483647"));
    }

    @Override
    protected List<Case> cases() {
        return List.of(
                new Case("SUBSTRING(s FROM -1 FOR 2)", ""),
                new Case("SUBSTRING(s FROM 0 FOR 2)", "a"),
                new Case("SUBSTRING(s FROM -1 FOR 3)", "a"),
                new Case("SUBSTRING(s FROM -1 FOR 9)", "abc"),
                new Case("SUBSTRING(s FROM 0)", "abc"),
                new Case("SUBSTRING(s FROM -1)", "abc"),
                new Case("SUBSTRING(s FROM 2)", "bc"),
                new Case("SUBSTRING(s FROM 2 FOR 5)", "bc"),
                new Case("SUBSTRING(s FROM 4)", ""),
                new Case("SUBSTRING(s FROM 2 FOR 0)", ""),
                new Case("SUBSTRING(s FROM n FOR m)", ""),
                new Case("SUBSTRING(s FROM z FOR m)", "a"),
                new Case("SUBSTRING(s FROM n + 1 FOR m)", "a"),
                new Case("SUBSTRING(s FROM n)", "abc"),
                new Case("SUBSTRING(s FROM m FOR m)", "bc"),
                new Case("SUBSTRING(s, -1, 2)", ""),
                new Case("SUBSTRING(s FROM n FOR m) || '|'", "|"),
                new Case("SUBSTRING(s FROM nn FOR m)", null),
                new Case("SUBSTRING(s FROM n FOR nn)", null),
                new Case("SUBSTRING(s FROM nn)", null),
                new Case("SUBSTRING(s FROM 2 FOR -1)", ERROR),
                new Case("SUBSTRING(s FROM 2 FOR k)", ERROR),
                new Case("SUBSTRING(s FROM n FOR k)", ERROR),
                // start + length beyond the INTEGER range (H2 returned '')
                new Case("SUBSTRING(s FROM 2 FOR 2147483647)", "bc"),
                new Case("SUBSTRING(s FROM 1 FOR 2147483647)", "abc"),
                new Case("SUBSTRING(s FROM m FOR imax)", "bc"),
                new Case("SUBSTRING(s FROM 2 FOR imax)", "bc"),
                new Case("SUBSTRING(s FROM m FOR 2147483647)", "bc"),
                new Case("SUBSTRING(s FROM 2147483647 FOR 2147483647)", ""),
                new Case("SUBSTRING(s FROM imax FOR imax)", ""),
                new Case("SUBSTRING(s FROM z FOR imax)", "abc"),
                new Case("SUBSTRING(s FROM m FOR nn)", null));
    }
}
