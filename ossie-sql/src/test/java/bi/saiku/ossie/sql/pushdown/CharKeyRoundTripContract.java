/*
 *   Copyright 2026 Spicule Ltd
 *   Apache License, Version 2.0.
 */
package bi.saiku.ossie.sql.pushdown;

import static org.junit.jupiter.api.Assertions.assertEquals;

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
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.TestInstance;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

/**
 * A {@code CHAR(n)} value compared with a {@code VARCHAR} value, or with an expression of one, is
 * compared without its trailing pad, on every warehouse and every path: a dimension with a {@code
 * CHAR(5)} key joins a fact with a {@code VARCHAR(5)} key, and {@code c = v} holds for {@code c =
 * 'ab'} and {@code v = 'ab'}. Trailing spaces of the {@code VARCHAR} value still count, as on
 * Postgres, MySQL and DuckDB.
 */
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
public abstract class CharKeyRoundTripContract {

    /** {@code [WHERE condition on ck_cmp, ids it keeps]}. */
    private static final Object[][] FILTERS = {
        {"\"c\" = \"v\"", List.of(1, 3)},
        {"\"v\" = \"c\"", List.of(1, 3)},
        {"\"c\" <> \"v\"", List.of(2, 4)},
        {"\"c\" < \"v\"", List.of(2, 4)},
        {"\"c\" >= \"v\"", List.of(1, 3)},
        {"\"c\" IN (\"v\", 'zz')", List.of(1, 3)},
        {"\"c\" IS NOT DISTINCT FROM \"v\"", List.of(1, 3)},
        {"TRIM(\"c\") = \"v\"", List.of(1, 3)},
        {"UPPER(\"c\") = UPPER(\"v\")", List.of(1, 3)},
        {"\"c\" = 'ab'", List.of(1, 4)},
        {"UPPER(\"c\") = 'AB'", List.of(1, 4)},
        {"LOWER(\"c\") IN ('ab', 'cd')", List.of(1, 4)},
        {"\"c\" || '' = 'ab'", List.of(1, 4)},
        {"CAST(\"c\" AS VARCHAR(5)) = 'ab'", List.of(1, 4)},
        {"COALESCE(\"c\", 'zz') = 'ab'", List.of(1, 4)},
        {"\"c\" BETWEEN 'a' AND 'ab'", List.of(1, 2, 4)},
        {"UPPER(\"c\") BETWEEN 'A' AND 'AB'", List.of(1, 2, 4)},
    };

    private static final String JOIN_BY_NAME = "SELECT d.\"name\", SUM(f.\"amt\") AS t FROM \"ck_fact\" f"
            + " JOIN \"ck_dim\" d ON f.\"k\" = d.\"k\" GROUP BY d.\"name\" ORDER BY 1";
    private static final String KEYS_IN_DIM =
            "SELECT COUNT(*) FROM \"ck_fact\" f WHERE f.\"k\" IN (SELECT \"k\" FROM \"ck_dim\")";
    private static final String WHERE_JOIN = "SELECT f.\"id\" FROM \"ck_fact\" f, \"ck_dim\" d"
            + " WHERE d.\"k\" = f.\"k\" AND d.\"name\" = 'AB-name' ORDER BY 1";

    @TempDir
    Path modelDir;

    protected abstract String jdbcUrl();

    protected String user() {
        return null;
    }

    protected String password() {
        return null;
    }

    @BeforeAll
    void seed() throws SQLException {
        try (Connection c = DriverManager.getConnection(jdbcUrl(), user(), password());
                Statement st = c.createStatement()) {
            for (String t : List.of("ck_fact", "ck_dim", "ck_cmp")) st.execute("DROP TABLE IF EXISTS " + t);
            st.execute("CREATE TABLE ck_dim (k CHAR(5) PRIMARY KEY, name VARCHAR(10))");
            st.execute("CREATE TABLE ck_fact (id INT PRIMARY KEY, k VARCHAR(5), amt INT)");
            st.execute("CREATE TABLE ck_cmp (id INT PRIMARY KEY, c CHAR(5), v VARCHAR(5))");
            st.execute("INSERT INTO ck_dim VALUES ('ab', 'AB-name'), ('cd', 'CD-name')");
            st.execute("INSERT INTO ck_fact VALUES (1, 'ab', 10), (2, 'cd', 20), (3, 'ab', 5)");
            st.execute("INSERT INTO ck_cmp VALUES (1, 'ab', 'ab'), (2, 'a', 'ab'), (3, 'abc', 'abc'),"
                    + " (4, 'ab', 'abc'), (5, NULL, 'x')");
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {"0.3.0.dev0", "0.2.0.dev0"})
    void shelfJoinOnCharKey(String version) throws Exception {
        try (OssieEngine engine = engine(doc(version))) {
            OssieResult r = engine.execute(OssieQuery.builder()
                    .factDataset("ck_fact")
                    .rows("ck_dim", "name")
                    .values("total")
                    .build());
            Map<String, Integer> totals = new TreeMap<>();
            for (Map<String, Object> row : r.getRecords())
                totals.put(String.valueOf(row.get("ck_dim.name")), ((Number) row.get("total")).intValue());
            assertEquals(Map.of("AB-name", 15, "CD-name", 20), totals, version);
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {"0.3.0.dev0", "0.2.0.dev0"})
    void rawSqlJoinOnCharKey(String version) throws Exception {
        String doc = doc(version);
        try (OssieEngine engine = engine(doc);
                Connection open = engine.openConnection();
                Connection factory = DriverManager.getConnection(factoryUrl(doc, version))) {
            for (Connection c : List.of(open, factory)) {
                String path = (c == open ? "openConnection " : "OssieSchemaFactory ") + version;
                assertEquals(List.of(List.of("AB-name", 15), List.of("CD-name", 20)), rows(c, JOIN_BY_NAME), path);
                assertEquals(List.of(List.of(3)), rows(c, KEYS_IN_DIM), path);
                assertEquals(List.of(List.of(1), List.of(3)), rows(c, WHERE_JOIN), path);
            }
            assertEquals(2, engine.executeSql(JOIN_BY_NAME).getRecords().size(), "executeSql " + version);
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {"0.3.0.dev0", "0.2.0.dev0"})
    void charComparedWithVarchar(String version) throws Exception {
        String doc = doc(version);
        List<String> failures = new ArrayList<>();
        try (OssieEngine engine = engine(doc);
                Connection factory = DriverManager.getConnection(factoryUrl(doc, version))) {
            for (Object[] f : FILTERS) {
                String sql = "SELECT \"id\" FROM \"ck_cmp\" WHERE " + f[0] + " ORDER BY 1";
                List<Integer> viaEngine = new ArrayList<>();
                for (Map<String, Object> row : engine.executeSql(sql).getRecords())
                    viaEngine.add(((Number) row.values().iterator().next()).intValue());
                List<Integer> viaFactory = new ArrayList<>();
                for (List<Object> row : rows(factory, sql)) viaFactory.add((Integer) row.get(0));
                if (!f[1].equals(viaEngine)) failures.add("executeSql WHERE " + f[0] + " -> " + viaEngine);
                if (!f[1].equals(viaFactory)) failures.add("OssieSchemaFactory WHERE " + f[0] + " -> " + viaFactory);
            }
        }
        assertEquals(List.of(), failures, version);
    }

    private OssieEngine engine(String doc) throws Exception {
        return OssieEngine.builder()
                .semanticModelYaml(doc)
                .jdbcUrl(jdbcUrl())
                .credentials(user(), password())
                .build();
    }

    private static String doc(String version) {
        return version.startsWith("0.3") ? CURRENT : LEGACY;
    }

    private String factoryUrl(String doc, String version) throws Exception {
        Path yaml = Files.writeString(Files.createTempFile(modelDir, "ck-", ".yaml"), doc);
        String credentials =
                user() == null ? "" : ",\"jdbcUser\":\"" + user() + "\",\"jdbcPassword\":\"" + password() + "\"";
        String model = "{\"version\":\"1.0\",\"defaultSchema\":\"CharKeys\",\"schemas\":[{\"name\":\"CharKeys\","
                + "\"type\":\"custom\",\"factory\":\"bi.saiku.ossie.sql.internal.OssieSchemaFactory\","
                + "\"operand\":{\"ossieYaml\":\"" + yaml + "\",\"jdbcUrl\":\"" + jdbcUrl() + "\"" + credentials
                + "}}]}";
        Path json = Files.writeString(Files.createTempFile(modelDir, "ck-", ".json"), model);
        String typeSystem =
                version.startsWith("0.3") ? ";typeSystem=bi.saiku.ossie.sql.internal.OssieTypeSystem#INSTANCE" : "";
        return "jdbc:calcite:model=" + json + ";caseSensitive=false" + typeSystem;
    }

    private static List<List<Object>> rows(Connection c, String sql) throws SQLException {
        try (Statement st = c.createStatement();
                ResultSet rs = st.executeQuery(sql)) {
            List<List<Object>> rows = new ArrayList<>();
            int n = rs.getMetaData().getColumnCount();
            while (rs.next()) {
                List<Object> row = new ArrayList<>();
                for (int i = 1; i <= n; i++) {
                    Object v = rs.getObject(i);
                    row.add(v instanceof Number num ? (Object) num.intValue() : v);
                }
                rows.add(row);
            }
            return rows;
        }
    }

    private static final String CURRENT =
            """
            version: 0.3.0.dev0
            name: CharKeys
            datasets:
            - name: ck_dim
              source: ck_dim
              primary_key: [k]
              fields:
              - {name: k, expression: {sql: "k"}}
              - {name: name, expression: {sql: "name"}}
            - name: ck_fact
              source: ck_fact
              primary_key: [id]
              fields:
              - {name: id, expression: {sql: "id"}}
              - {name: k, expression: {sql: "k"}}
              - {name: amt, expression: {sql: "amt"}}
            - name: ck_cmp
              source: ck_cmp
              primary_key: [id]
              fields:
              - {name: id, expression: {sql: "id"}}
              - {name: c, expression: {sql: "c"}}
              - {name: v, expression: {sql: "v"}}
            relationships:
            - {name: fact_dim, from: ck_fact, to: ck_dim, from_columns: [k], to_columns: [k]}
            metrics:
            - {name: total, expression: {sql: "SUM(ck_fact.amt)"}}
            """;

    private static final String LEGACY =
            """
            version: 0.2.0.dev0
            semantic_model:
            - name: CharKeys
              datasets:
              - name: ck_dim
                source: ck_dim
                primary_key: [k]
                fields:
                - name: k
                  expression: {dialects: [{dialect: ANSI_SQL, expression: k}]}
                - name: name
                  expression: {dialects: [{dialect: ANSI_SQL, expression: name}]}
              - name: ck_fact
                source: ck_fact
                primary_key: [id]
                fields:
                - name: id
                  expression: {dialects: [{dialect: ANSI_SQL, expression: id}]}
                - name: k
                  expression: {dialects: [{dialect: ANSI_SQL, expression: k}]}
                - name: amt
                  expression: {dialects: [{dialect: ANSI_SQL, expression: amt}]}
              - name: ck_cmp
                source: ck_cmp
                primary_key: [id]
                fields:
                - name: id
                  expression: {dialects: [{dialect: ANSI_SQL, expression: id}]}
                - name: c
                  expression: {dialects: [{dialect: ANSI_SQL, expression: c}]}
                - name: v
                  expression: {dialects: [{dialect: ANSI_SQL, expression: v}]}
              relationships:
              - {name: fact_dim, from: ck_fact, to: ck_dim, from_columns: [k], to_columns: [k]}
              metrics:
              - name: total
                expression: {dialects: [{dialect: ANSI_SQL, expression: "SUM(ck_fact.amt)"}]}
            """;
}
