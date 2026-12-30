/*
 *   Copyright 2026 Spicule Ltd
 *   Apache License, Version 2.0.
 */
package bi.saiku.ossie.sql.factory;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import bi.saiku.ossie.sql.OssieEngine;
import bi.saiku.ossie.sql.OssieQuery;
import bi.saiku.ossie.sql.OssieResult;
import bi.saiku.ossie.sql.internal.OssieSchemaFactory;
import java.math.BigDecimal;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Properties;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

/**
 * A Calcite connection opened over {@link OssieSchemaFactory} (a {@code jdbc:calcite:} connection
 * with a model, as an application that writes its own SQL opens one) gives the numbers {@link
 * OssieEngine#openConnection()} gives for the same SQL. Each subclass runs it on one warehouse.
 */
public abstract class FactoryPathContract {

    /** Source table the documents read; created afresh before each test. */
    protected static final String TABLE = "fp_measures";

    static final String CURRENT_MODEL =
            """
            version: 0.3.0.dev0
            name: Fp
            datasets:
            - name: m
              source: fp_measures
              primary_key: [id]
              fields:
              - {name: id, expression: {sql: id}}
              - {name: grp, expression: {sql: grp}}
              - {name: qty, expression: {sql: qty}}
            metrics:
            - {name: avg_qty, expression: {sql: AVG(m.qty)}}
            """;

    static final String LEGACY_MODEL =
            """
            version: 0.2.0.dev0
            semantic_model:
            - name: Fp
              datasets:
              - name: m
                source: fp_measures
                primary_key: [id]
                fields:
                - name: id
                  expression: {dialects: [{dialect: ANSI_SQL, expression: id}]}
                - name: grp
                  expression: {dialects: [{dialect: ANSI_SQL, expression: grp}]}
                - name: qty
                  expression: {dialects: [{dialect: ANSI_SQL, expression: qty}]}
              metrics:
              - name: avg_qty
                expression: {dialects: [{dialect: ANSI_SQL, expression: AVG(qty)}]}
            """;

    /** Integer means: group a is (1 + 2 + 5) / 3, group b is 4 (its NULL is not counted). */
    static final List<String> AVERAGE_QUERIES = List.of(
            "SELECT AVG(\"qty\") AS av FROM \"m\"",
            "SELECT * FROM \"avg_qty\"",
            "SELECT \"m\".\"grp\", AVG(\"m\".\"qty\") AS av FROM \"m\" GROUP BY \"m\".\"grp\" ORDER BY 1");

    protected abstract String jdbcUrl();

    protected String user() {
        return null;
    }

    protected String password() {
        return null;
    }

    @BeforeEach
    void seed() throws SQLException {
        try (Connection c = DriverManager.getConnection(jdbcUrl(), user(), password());
                Statement st = c.createStatement()) {
            st.execute("DROP TABLE IF EXISTS " + TABLE);
            st.execute("CREATE TABLE " + TABLE + " (id INT PRIMARY KEY, grp VARCHAR(8), qty INT)");
            st.execute("INSERT INTO " + TABLE
                    + " VALUES (1, 'a', 1), (2, 'a', 2), (3, 'a', 5), (4, 'b', 4), (5, 'b', NULL)");
        }
    }

    /** The document of {@code version}: the current shape, or the legacy shape. */
    static String model(String version) {
        return version.equals("0.3.0.dev0") ? CURRENT_MODEL : LEGACY_MODEL.replace("0.2.0.dev0", version);
    }

    @ParameterizedTest
    @ValueSource(strings = {"0.3.0.dev0", "0.2.0.dev0", "0.1.0"})
    void integerAverageOnFactoryConnectionEqualsEnginePath(String version) throws Exception {
        List<List<String>> viaFactory = runAll(factoryConnection(model(version), version));
        List<List<String>> viaEngine = runAllOnEngine(model(version));
        assertEquals(viaEngine, viaFactory);
        assertMean("3.000000", viaFactory.get(0).get(0));
        assertMean("3.000000", viaFactory.get(1).get(0));
        assertEquals("a", viaFactory.get(2).get(0).split("\\|")[0]);
        assertMean("2.666667", viaFactory.get(2).get(0).split("\\|")[1]);
        assertMean("4.000000", viaFactory.get(2).get(1).split("\\|")[1]);
    }

    /** The shelf path keeps the fraction of an integer mean too, for every document version. */
    @ParameterizedTest
    @ValueSource(strings = {"0.3.0.dev0", "0.2.0.dev0", "0.1.0"})
    void integerAverageMetricOnTheShelfKeepsItsFraction(String version) throws Exception {
        try (OssieEngine engine = OssieEngine.builder()
                .semanticModelYaml(model(version))
                .jdbcUrl(jdbcUrl())
                .credentials(user(), password())
                .build()) {
            OssieResult result = engine.execute(OssieQuery.builder()
                    .factDataset("m")
                    .rows("m", "grp")
                    .values("avg_qty")
                    .sortByField("m", "grp", "ASC")
                    .build());
            List<Map<String, Object>> records = result.getRecords();
            assertMean("2.666667", cell(records.get(0).get("avg_qty")));
            assertMean("4.000000", cell(records.get(1).get("avg_qty")));
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {"0.3.0.dev0", "0.2.0.dev0", "0.1.0"})
    void factoryConnectionWithoutOssieTypeSystemIsRefused(String version) throws Exception {
        try (Connection c = factoryConnection(model(version), null)) {
            SQLException e = assertThrows(SQLException.class, () -> rows(c, AVERAGE_QUERIES.get(2)));
            assertTrue(rootMessage(e).contains("typeSystem=" + OssieSchemaFactory.TYPE_SYSTEM), rootMessage(e));
        }
    }

    /**
     * A Calcite connection over {@link OssieSchemaFactory}, with the connection properties of a
     * document of {@code version}, or none when it is null.
     */
    Connection factoryConnection(String yaml, String version) throws SQLException {
        Properties props = new Properties();
        props.setProperty("model", "inline:" + calciteModel(yaml));
        props.setProperty("caseSensitive", "false");
        if (version != null) props.putAll(OssieSchemaFactory.connectionProperties(version));
        return DriverManager.getConnection("jdbc:calcite:", props);
    }

    private List<List<String>> runAllOnEngine(String yaml) throws Exception {
        try (OssieEngine engine = OssieEngine.builder()
                .semanticModelYaml(yaml)
                .jdbcUrl(jdbcUrl())
                .credentials(user(), password())
                .build()) {
            return runAll(engine.openConnection());
        }
    }

    private String calciteModel(String yaml) {
        StringBuilder operand = new StringBuilder();
        operand.append(json(OssieSchemaFactory.OP_OSSIE_YAML_INLINE))
                .append(':')
                .append(json(yaml));
        operand.append(',')
                .append(json(OssieSchemaFactory.OP_JDBC_URL))
                .append(':')
                .append(json(jdbcUrl()));
        if (user() != null) {
            operand.append(',')
                    .append(json(OssieSchemaFactory.OP_JDBC_USER))
                    .append(':')
                    .append(json(user()));
        }
        if (password() != null) {
            operand.append(',')
                    .append(json(OssieSchemaFactory.OP_JDBC_PASSWORD))
                    .append(':')
                    .append(json(password()));
        }
        return "{\"version\":\"1.0\",\"defaultSchema\":\"Fp\",\"schemas\":[{\"name\":\"Fp\",\"type\":\"custom\","
                + "\"factory\":\"" + OssieSchemaFactory.class.getName() + "\",\"operand\":{" + operand + "}}]}";
    }

    private static String json(String s) {
        return "\"" + s.replace("\\", "\\\\").replace("\"", "\\\"").replace("\n", "\\n") + "\"";
    }

    private static List<List<String>> runAll(Connection connection) throws SQLException {
        try (Connection c = connection) {
            List<List<String>> results = new ArrayList<>();
            for (String sql : AVERAGE_QUERIES) results.add(rows(c, sql));
            return results;
        }
    }

    static List<String> rows(Connection c, String sql) throws SQLException {
        try (Statement st = c.createStatement();
                ResultSet rs = st.executeQuery(sql)) {
            int n = rs.getMetaData().getColumnCount();
            List<String> rows = new ArrayList<>();
            while (rs.next()) {
                List<String> cells = new ArrayList<>();
                for (int i = 1; i <= n; i++) cells.add(cell(rs.getObject(i)));
                rows.add(String.join("|", cells));
            }
            return rows;
        }
    }

    private static String cell(Object value) {
        if (value instanceof BigDecimal d) return d.stripTrailingZeros().toPlainString();
        return String.valueOf(value);
    }

    private static void assertMean(String expected, String actual) {
        assertEquals(0, new BigDecimal(expected).compareTo(new BigDecimal(actual)), actual);
    }

    private static String rootMessage(Throwable t) {
        Throwable root = t;
        while (root.getCause() != null) root = root.getCause();
        return String.valueOf(root.getMessage());
    }
}
