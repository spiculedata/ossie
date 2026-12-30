/*
 *   Copyright 2026 Spicule Ltd
 *   Apache License, Version 2.0.
 */
package bi.saiku.ossie.sql.pushdown;

import static org.junit.jupiter.api.Assertions.assertEquals;

import bi.saiku.ossie.OssieYamlReader;
import bi.saiku.ossie.sql.OssieEngine;
import bi.saiku.ossie.sql.OssieQuery;
import bi.saiku.ossie.sql.OssieResult;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestInstance;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

/**
 * String concatenation ({@code ||}) must return the concatenated string on every warehouse, through
 * every path that pushes it down: a computed field or metric of a document, raw SQL through {@link
 * OssieEngine#executeSql} and {@link OssieEngine#openConnection}, and a {@code jdbc:calcite:model=}
 * connection built by {@code OssieSchemaFactory}. Each result is compared with the same expression
 * run directly on the warehouse in its own concatenation syntax, and the values that do not depend
 * on CHAR padding are also checked literally. NULL operands make the result NULL; empty strings,
 * numbers (cast to text) and CHAR(n) columns are covered.
 */
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
public abstract class ConcatRoundTripContract {

    /** {@code a || '|' || b} for rows 1..5. */
    private static final List<String> A_BAR_B = Arrays.asList("x|y", null, "|", null, "0|1");

    /** {@code n || b} (n cast to text) for rows 1..5. */
    private static final List<String> N_B = Arrays.asList("1y", null, "0", null, "121");

    private static final String CURRENT_DOC =
            """
            version: 0.3.0.dev0
            name: Concat
            datasets:
            - name: concat_vals
              source: concat_vals
              primary_key: [id]
              fields:
              - {name: id, expression: {sql: "id"}}
              - {name: a, expression: {sql: "a"}}
              - {name: b, expression: {sql: "b"}}
              - {name: c, expression: {sql: "c"}}
              - {name: n, expression: {sql: "n"}}
              - {name: a_bar_b, expression: {sql: "a || '|' || b"}}
              - {name: c_b, expression: {sql: "c || b"}}
              - {name: n_b, expression: {sql: "CAST(n AS VARCHAR(20)) || b"}}
              metrics:
              - {name: max_a_dash_b, expression: {sql: "MAX(a || '-' || b)"}}
            """;

    private static final String LEGACY_DOC =
            """
            version: 0.2.0.dev0
            semantic_model:
            - name: Concat
              datasets:
              - name: concat_vals
                source: concat_vals
                primary_key: [id]
                fields:
                - name: id
                  expression: {dialects: [{dialect: ANSI_SQL, expression: id}]}
                - name: a
                  expression: {dialects: [{dialect: ANSI_SQL, expression: a}]}
                - name: b
                  expression: {dialects: [{dialect: ANSI_SQL, expression: b}]}
                - name: c
                  expression: {dialects: [{dialect: ANSI_SQL, expression: c}]}
                - name: n
                  expression: {dialects: [{dialect: ANSI_SQL, expression: n}]}
              metrics:
              - name: max_a_dash_b
                expression:
                  dialects:
                  - {dialect: ANSI_SQL, expression: "MAX(concat_vals.a || '-' || concat_vals.b)"}
            """;

    /** Raw SQL in the shape Saiku sends: qualified, double-quoted identifiers. */
    private static final String RAW_SQL = "SELECT \"t\".\"id\", \"t\".\"a\" || '|' || \"t\".\"b\" AS x,"
            + " \"t\".\"c\" || \"t\".\"b\" AS y, \"t\".\"n\" || \"t\".\"b\" AS z"
            + " FROM \"concat_vals\" AS \"t\" ORDER BY \"t\".\"id\"";

    @TempDir
    Path modelDir;

    /** JDBC URL of the warehouse under test. */
    protected abstract String jdbcUrl();

    protected String user() {
        return null;
    }

    protected String password() {
        return null;
    }

    /** {@code left || right} in the warehouse's own syntax, for the direct reference queries. */
    protected String concat(String left, String right) {
        return "(" + left + " || " + right + ")";
    }

    /**
     * The CHAR(5) column {@code c} as a concatenation operand with its pad kept (standard SQL), for the
     * direct reference queries.
     */
    protected String paddedCharColumn() {
        return "c";
    }

    /** Text type the warehouse casts a number to, for the direct reference queries. */
    protected String textCastType() {
        return "VARCHAR(20)";
    }

    @BeforeAll
    void seed() throws SQLException {
        try (Connection c = DriverManager.getConnection(jdbcUrl(), user(), password());
                Statement st = c.createStatement()) {
            st.execute("DROP TABLE IF EXISTS concat_vals");
            st.execute("CREATE TABLE concat_vals (id INT, a VARCHAR(20), b VARCHAR(20), c CHAR(5), n INT)");
            st.execute("INSERT INTO concat_vals VALUES (1, 'x', 'y', 'ab', 1)");
            st.execute("INSERT INTO concat_vals VALUES (2, NULL, 'y', NULL, NULL)");
            st.execute("INSERT INTO concat_vals VALUES (3, '', '', '', 0)");
            st.execute("INSERT INTO concat_vals VALUES (4, 'p', NULL, 'abcde', -5)");
            st.execute("INSERT INTO concat_vals VALUES (5, '0', '1', '1', 12)");
        }
    }

    @Test
    void computedFieldsConcatenate() throws Exception {
        try (OssieEngine engine = engine(CURRENT_DOC)) {
            OssieResult result = engine.execute(OssieQuery.builder()
                    .factDataset("concat_vals")
                    .rows("concat_vals", "id")
                    .rows("concat_vals", "a_bar_b")
                    .rows("concat_vals", "c_b")
                    .rows("concat_vals", "n_b")
                    .sortByField("concat_vals", "id", "ASC")
                    .build());
            List<List<Object>> rows = new ArrayList<>();
            for (Map<String, Object> r : result.getRecords()) {
                rows.add(Arrays.asList(
                        ((Number) r.get("concat_vals.id")).intValue(),
                        r.get("concat_vals.a_bar_b"),
                        r.get("concat_vals.c_b"),
                        r.get("concat_vals.n_b")));
            }
            assertEquals(direct(), rows);
            assertEquals(A_BAR_B, column(rows, 1));
            assertEquals(N_B, column(rows, 3));
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {"0.3.0.dev0", "0.2.0.dev0"})
    void metricsConcatenate(String version) throws Exception {
        boolean current = version.equals("0.3.0.dev0");
        String metric = current ? "concat_vals.max_a_dash_b" : "max_a_dash_b";
        try (OssieEngine engine = engine(current ? CURRENT_DOC : LEGACY_DOC)) {
            OssieResult result = engine.execute(OssieQuery.builder()
                    .factDataset("concat_vals")
                    .values(metric)
                    .build());
            Object max = result.getRecords().get(0).get(metric);
            assertEquals(directMax(), max);
            assertEquals("x-y", max);
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {"0.3.0.dev0", "0.2.0.dev0"})
    void rawSqlConcatenatesOnEveryPath(String version) throws Exception {
        String doc = version.equals("0.3.0.dev0") ? CURRENT_DOC : LEGACY_DOC;
        List<List<Object>> expected = direct();
        try (OssieEngine engine = engine(doc)) {
            assertEquals(expected, rows(engine.executeSql(RAW_SQL)), "executeSql");
            try (Connection c = engine.openConnection()) {
                assertEquals(expected, rows(c, RAW_SQL), "openConnection");
            }
        }
        try (Connection c = DriverManager.getConnection(factoryUrl(doc))) {
            List<List<Object>> viaFactory = rows(c, RAW_SQL);
            assertEquals(expected, viaFactory, "OssieSchemaFactory");
            assertEquals(A_BAR_B, column(viaFactory, 1));
            assertEquals(N_B, column(viaFactory, 3));
        }
    }

    private OssieEngine engine(String doc) throws Exception {
        return OssieEngine.builder()
                .semanticModelYaml(doc)
                .jdbcUrl(jdbcUrl())
                .credentials(user(), password())
                .build();
    }

    /** A {@code jdbc:calcite:model=} URL whose schema is built by {@code OssieSchemaFactory}. */
    private String factoryUrl(String doc) throws Exception {
        Path yaml = Files.writeString(Files.createTempFile(modelDir, "concat-", ".yaml"), doc);
        String credentials =
                user() == null ? "" : ",\"jdbcUser\":\"" + user() + "\",\"jdbcPassword\":\"" + password() + "\"";
        String model = "{\"version\":\"1.0\",\"defaultSchema\":\"Concat\",\"schemas\":[{\"name\":\"Concat\","
                + "\"type\":\"custom\",\"factory\":\"bi.saiku.ossie.sql.internal.OssieSchemaFactory\","
                + "\"operand\":{\"ossieYaml\":\"" + yaml + "\",\"jdbcUrl\":\"" + jdbcUrl() + "\"" + credentials
                + "}}]}";
        Path json = Files.writeString(Files.createTempFile(modelDir, "concat-", ".json"), model);
        // 0.3 documents need the Ossie type system on the connection, as OssieEngine sets it
        String typeSystem =
                "0.3.0.dev0".equals(new OssieYamlReader().readString(doc).getVersion())
                        ? ";typeSystem=bi.saiku.ossie.sql.internal.OssieTypeSystem#INSTANCE"
                        : "";
        return "jdbc:calcite:model=" + json + ";caseSensitive=false" + typeSystem;
    }

    /** {@link #RAW_SQL} run directly on the warehouse in its own syntax. */
    private List<List<Object>> direct() throws SQLException {
        String sql = "SELECT id, " + concat(concat("a", "'|'"), "b") + ", " + concat(paddedCharColumn(), "b") + ", "
                + concat("CAST(n AS " + textCastType() + ")", "b") + " FROM concat_vals ORDER BY id";
        try (Connection c = DriverManager.getConnection(jdbcUrl(), user(), password())) {
            return rows(c, sql);
        }
    }

    private Object directMax() throws SQLException {
        String sql = "SELECT MAX(" + concat(concat("a", "'-'"), "b") + ") FROM concat_vals";
        try (Connection c = DriverManager.getConnection(jdbcUrl(), user(), password());
                Statement st = c.createStatement();
                ResultSet rs = st.executeQuery(sql)) {
            rs.next();
            return rs.getString(1);
        }
    }

    private static List<List<Object>> rows(Connection c, String sql) throws SQLException {
        try (Statement st = c.createStatement();
                ResultSet rs = st.executeQuery(sql)) {
            List<List<Object>> rows = new ArrayList<>();
            while (rs.next()) {
                rows.add(Arrays.asList(rs.getInt(1), rs.getString(2), rs.getString(3), rs.getString(4)));
            }
            return rows;
        }
    }

    private static List<List<Object>> rows(OssieResult result) {
        List<List<Object>> rows = new ArrayList<>();
        for (Map<String, Object> r : result.getRecords()) {
            List<Object> cells = new ArrayList<>(r.values());
            cells.set(0, ((Number) cells.get(0)).intValue());
            rows.add(cells);
        }
        return rows;
    }

    private static List<Object> column(List<List<Object>> rows, int index) {
        return rows.stream().map(r -> r.get(index)).toList();
    }
}
