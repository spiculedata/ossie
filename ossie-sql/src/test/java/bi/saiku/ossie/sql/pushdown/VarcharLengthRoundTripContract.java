/*
 *   Copyright 2026 Spicule Ltd
 *   Apache License, Version 2.0.
 */
package bi.saiku.ossie.sql.pushdown;

import static org.junit.jupiter.api.Assertions.assertEquals;

import bi.saiku.ossie.sql.OssieEngine;
import bi.saiku.ossie.sql.OssieQuery;
import bi.saiku.ossie.sql.OssieResult;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

/**
 * {@code CAST(s AS VARCHAR(n))} and {@code CAST(s AS CHAR(n))} truncate to n characters, as in
 * Calcite and standard SQL. DuckDB ignores VARCHAR lengths and returned the whole string; H2 and
 * MySQL got the cast but compared the whole string when it was compared with a literal. Comparisons,
 * IN lists and LIKE on the column itself must still compare the whole value: {@code 'abcd' IN
 * ('abc')} is false.
 */
public abstract class VarcharLengthRoundTripContract extends ExpressionRoundTripContract {

    /** {@code [WHERE condition, ids it keeps]}; the table has the one row id 1. */
    private static final Object[][] FILTERS = {
        {"\"s\" IN ('abc')", List.of()},
        {"\"s\" = 'abc'", List.of()},
        {"\"s\" IN ('abc', 'abcd')", List.of(1)},
        {"\"s\" IN ('abc', 'xyz')", List.of()},
        {"\"s\" <> 'abc'", List.of(1)},
        {"\"s\" LIKE 'abc'", List.of()},
        {"\"s\" LIKE 'abc%'", List.of(1)},
        {"\"s\" > 'abc'", List.of(1)},
        {"CAST(\"s\" AS VARCHAR(3)) = 'abc'", List.of(1)},
        {"\"e\" IN ('ab', 'abcd')", List.of(1)},
        {"CAST(\"s\" AS CHAR(2)) = 'ab'", List.of(1)},
        {"CAST(\"s\" AS VARCHAR(3)) <= 'abc'", List.of(1)},
        {"CAST(\"s\" AS VARCHAR(2)) IN ('ab', 'xy')", List.of(1)},
    };

    @Override
    protected String table() {
        return "varchar_vals";
    }

    @Override
    protected List<Column> columns() {
        return List.of(new Column("s", "VARCHAR(20)", "'abcd'"), new Column("e", "VARCHAR(20)", "'ab'"));
    }

    @Override
    protected List<Case> cases() {
        return List.of(
                new Case("CAST(s AS VARCHAR(2))", "ab"),
                new Case("CAST(s AS VARCHAR(2)) || '|'", "ab|"),
                new Case("CAST(s AS VARCHAR(4))", "abcd"),
                new Case("CAST(s AS VARCHAR(10))", "abcd"),
                new Case("UPPER(CAST(s AS VARCHAR(3)))", "ABC"),
                new Case("CASE WHEN s IN ('abc') THEN 1 ELSE 0 END", 0),
                new Case("CASE WHEN s = 'abc' THEN 1 ELSE 0 END", 0),
                new Case("CASE WHEN s IN ('abc', 'abcd') THEN 1 ELSE 0 END", 1),
                new Case("CASE WHEN s <> 'abc' THEN 1 ELSE 0 END", 1),
                new Case("CASE WHEN s LIKE 'abc' THEN 1 ELSE 0 END", 0),
                new Case("CASE WHEN s LIKE 'abc%' THEN 1 ELSE 0 END", 1),
                new Case("CASE WHEN s > 'abc' THEN 1 ELSE 0 END", 1),
                new Case("CASE WHEN CAST(s AS VARCHAR(3)) = 'abc' THEN 1 ELSE 0 END", 1),
                new Case("CASE WHEN e IN ('ab', 'abcd') THEN 1 ELSE 0 END", 1),
                new Case("CASE WHEN CAST(s AS CHAR(2)) = 'ab' THEN 1 ELSE 0 END", 1),
                new Case("CASE WHEN CAST(s AS VARCHAR(2)) <> 'ab' THEN 1 ELSE 0 END", 0),
                new Case("CASE WHEN CAST(s AS VARCHAR(3)) <= 'abc' THEN 1 ELSE 0 END", 1),
                new Case("CASE WHEN CAST(s AS VARCHAR(2)) IN ('ab', 'xy') THEN 1 ELSE 0 END", 1),
                new Case("CASE WHEN CAST(s AS VARCHAR(2)) LIKE 'ab' THEN 1 ELSE 0 END", 1));
    }

    @ParameterizedTest
    @ValueSource(strings = {"0.3.0.dev0", "0.2.0.dev0"})
    void rawSqlFiltersCompareWholeValues(String version) throws Exception {
        String doc = version.startsWith("0.3") ? currentDoc() : legacyDoc();
        try (OssieEngine engine = engine(doc);
                Connection factory = DriverManager.getConnection(factoryUrl(doc, version))) {
            for (Object[] f : FILTERS) {
                String sql = "SELECT \"id\" FROM \"varchar_vals\" WHERE " + f[0];
                assertEquals(f[1], ids(engine.executeSql(sql)), "executeSql " + version + " WHERE " + f[0]);
                assertEquals(f[1], ids(factory, sql), "OssieSchemaFactory " + version + " WHERE " + f[0]);
            }
        }
    }

    @Test
    void shelfFiltersCompareWholeValues() throws Exception {
        try (OssieEngine engine = engine(currentDoc())) {
            assertEquals(List.of(), shelf(engine, "IN", List.of("abc")));
            assertEquals(List.of(), shelf(engine, "EQ", List.of("abc")));
            assertEquals(List.of(1), shelf(engine, "IN", List.of("abc", "abcd")));
            assertEquals(List.of(1), shelf(engine, "EQ", List.of("abcd")));
        }
    }

    private List<Integer> shelf(OssieEngine engine, String op, List<String> values) throws SQLException {
        OssieQuery.Builder q = OssieQuery.builder().factDataset(table()).rows(table(), "id");
        q = values.size() == 1 ? q.filter(table(), "s", op, values.get(0)) : q.filter(table(), "s", op, values);
        return ids(engine.execute(q.build()));
    }

    private static List<Integer> ids(OssieResult result) {
        List<Integer> ids = new ArrayList<>();
        for (Map<String, Object> r : result.getRecords())
            ids.add(((Number) r.values().iterator().next()).intValue());
        return ids;
    }

    private static List<Integer> ids(Connection c, String sql) throws SQLException {
        try (Statement st = c.createStatement();
                ResultSet rs = st.executeQuery(sql)) {
            List<Integer> ids = new ArrayList<>();
            while (rs.next()) ids.add(rs.getInt(1));
            return ids;
        }
    }
}
