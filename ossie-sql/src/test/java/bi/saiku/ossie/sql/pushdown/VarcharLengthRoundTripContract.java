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
        return List.of(
                new Column("s", "VARCHAR(20)", "'abcd'"),
                new Column("e", "VARCHAR(20)", "'ab'"),
                new Column("n", "INT", "-1"),
                new Column("big", "BIGINT", "9223372036854775807"));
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
                new Case("CASE WHEN CAST(s AS VARCHAR(2)) LIKE 'ab' THEN 1 ELSE 0 END", 1),
                new Case("CASE WHEN CAST(s AS VARCHAR(2)) = 'abc' THEN 1 ELSE 0 END", 0),
                new Case("CASE WHEN CAST(s AS VARCHAR(2)) <> 'abc' THEN 1 ELSE 0 END", 1),
                new Case("CASE WHEN CAST(s AS VARCHAR(2)) IN ('abc', 'cd') THEN 1 ELSE 0 END", 0),
                new Case(
                        "CASE WHEN CAST(s AS VARCHAR(2)) IN ('ab', 'x1', 'x2', 'x3', 'x4', 'x5', 'x6', 'x7', 'x8', 'x9', 'x10', 'x11', 'x12', 'x13', 'x14', 'x15', 'x16', 'x17', 'x18', 'x19', 'x20', 'x21', 'x22', 'x23') THEN 1 ELSE 0 END",
                        1),
                new Case("CASE WHEN CAST(s AS VARCHAR(2)) = SUBSTRING(s FROM 1 FOR 2) THEN 1 ELSE 0 END", 1),
                new Case("CAST(CAST(s AS VARCHAR(2)) AS VARCHAR(10))", "ab"),
                new Case("CAST(n AS VARCHAR(1))", "-"),
                new Case("CAST(n AS VARCHAR(5))", "-1"),
                new Case("CAST(big AS VARCHAR(3))", "922"));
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

    /** {@code [WHERE condition on varchar_rng, ids it keeps]}: strings of different lengths. */
    private static final Object[][] RANGES = {
        {"\"v\" BETWEEN 'a' AND 'ab'", List.of(1, 2, 5)},
        {"\"v\" >= 'a' AND \"v\" <= 'ab'", List.of(1, 2, 5)},
        {"\"v\" BETWEEN 'aa' AND 'abc'", List.of(1, 3, 5)},
        {"\"w\" BETWEEN 'a' AND 'ab'", List.of(1, 2, 5)},
        {"\"v\" < 'ab'", List.of(2, 5)},
        {"\"v\" <= 'ab'", List.of(1, 2, 5)},
        {"\"v\" > 'a'", List.of(1, 3, 4, 5)},
        {"\"v\" >= 'ab'", List.of(1, 3, 4)},
        {"\"v\" IN ('a', 'ab')", List.of(1, 2)},
        {"\"v\" NOT BETWEEN 'a' AND 'ab'", List.of(3, 4)},
    };

    @ParameterizedTest
    @ValueSource(strings = {"0.3.0.dev0", "0.2.0.dev0"})
    void rangesOfStringsOfDifferentLengths(String version) throws Exception {
        try (Connection c = DriverManager.getConnection(jdbcUrl(), user(), password());
                Statement st = c.createStatement()) {
            st.execute("DROP TABLE IF EXISTS varchar_rng");
            st.execute("CREATE TABLE varchar_rng (id INT, v VARCHAR(5), w VARCHAR(20))");
            st.execute("INSERT INTO varchar_rng VALUES (1, 'ab', 'ab'), (2, 'a', 'a'), (3, 'abc', 'abc'),"
                    + " (4, 'b', 'b'), (5, 'aa', 'aa')");
        }
        String doc = version.startsWith("0.3")
                ? currentDoc() + rangeDataset(version)
                : legacyDoc().replace("  metrics:\n", rangeDataset(version) + "  metrics:\n");
        List<String> failures = new ArrayList<>();
        try (OssieEngine engine = engine(doc);
                Connection factory = DriverManager.getConnection(factoryUrl(doc, version))) {
            for (Object[] f : RANGES) {
                String sql = "SELECT \"id\" FROM \"varchar_rng\" WHERE " + f[0] + " ORDER BY 1";
                List<Integer> viaEngine = ids(engine.executeSql(sql));
                List<Integer> viaFactory = ids(factory, sql);
                if (!f[1].equals(viaEngine)) failures.add("executeSql WHERE " + f[0] + " -> " + viaEngine);
                if (!f[1].equals(viaFactory)) failures.add("OssieSchemaFactory WHERE " + f[0] + " -> " + viaFactory);
            }
        }
        assertEquals(List.of(), failures, version);
    }

    /** The {@code varchar_rng} dataset, appended to the contract's document. */
    private static String rangeDataset(String version) {
        if (version.startsWith("0.3")) {
            return "- name: varchar_rng\n  source: varchar_rng\n  primary_key: [id]\n  fields:\n"
                    + "  - {name: id, expression: {sql: \"id\"}}\n  - {name: v, expression: {sql: \"v\"}}\n"
                    + "  - {name: w, expression: {sql: \"w\"}}\n";
        }
        StringBuilder legacy = new StringBuilder(
                "  - name: varchar_rng\n    source: varchar_rng\n    primary_key: [id]\n    fields:\n");
        for (String column : List.of("id", "v", "w"))
            legacy.append("    - name: ")
                    .append(column)
                    .append("\n      expression: {dialects: [{dialect: ANSI_SQL, expression: ")
                    .append(column)
                    .append("}]}\n");
        return legacy.toString();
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
