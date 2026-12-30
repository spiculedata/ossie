/*
 *   Copyright 2026 Spicule Ltd
 *   Apache License, Version 2.0.
 */
package bi.saiku.ossie.sql.factory;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import bi.saiku.ossie.sql.OssieEngine;
import bi.saiku.ossie.sql.OssieQuery;
import bi.saiku.ossie.sql.internal.OssieSchemaFactory;
import java.math.BigDecimal;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.List;
import java.util.Map;
import java.util.Properties;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.TestInstance;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

/**
 * AVG of a column whose sum has more than 13 integer digits returns the mean, for every document
 * version: a BIGINT of epoch milliseconds, an INT summed over many rows, and a DECIMAL with scale 2.
 * The pushed-down SQL casts the sum to the 38-digit DECIMAL the Ossie type system derives; a
 * narrower cast would overflow on the warehouse. Covers the shelf path, raw SQL through {@link
 * OssieEngine#openConnection} and an {@code OssieSchemaFactory} connection.
 */
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
public abstract class LargeAverageContract {

    private static final String TABLE = "fp_large";

    /** Rows: enough INTs of 2000000001 for their sum to pass 10^13. */
    private static final int ROWS = 5001;

    private static final String BIG = "1700000000001";
    private static final String INT = "2000000001";
    private static final String DEC = "12345678901234.56";

    private static final String CURRENT =
            """
            version: 0.3.0.dev0
            name: Lg
            datasets:
            - name: m
              source: fp_large
              primary_key: [id]
              fields:
              - {name: id, expression: {sql: id}}
              - {name: b, expression: {sql: b}}
              - {name: i, expression: {sql: i}}
              - {name: d, expression: {sql: d}}
            metrics:
            - {name: avg_b, expression: {sql: AVG(m.b)}}
            - {name: avg_i, expression: {sql: AVG(m.i)}}
            - {name: avg_d, expression: {sql: AVG(m.d)}}
            """;

    private static final String LEGACY =
            """
            version: %s
            semantic_model:
            - name: Lg
              datasets:
              - name: m
                source: fp_large
                primary_key: [id]
                fields:
                - {name: id, expression: {dialects: [{dialect: ANSI_SQL, expression: id}]}}
                - {name: b, expression: {dialects: [{dialect: ANSI_SQL, expression: b}]}}
                - {name: i, expression: {dialects: [{dialect: ANSI_SQL, expression: i}]}}
                - {name: d, expression: {dialects: [{dialect: ANSI_SQL, expression: d}]}}
              metrics:
              - {name: avg_b, expression: {dialects: [{dialect: ANSI_SQL, expression: AVG(b)}]}}
              - {name: avg_i, expression: {dialects: [{dialect: ANSI_SQL, expression: AVG(i)}]}}
              - {name: avg_d, expression: {dialects: [{dialect: ANSI_SQL, expression: AVG(d)}]}}
            """;

    private static final String RAW = "SELECT AVG(\"b\"), AVG(\"i\"), AVG(\"d\") FROM \"m\"";

    protected abstract String jdbcUrl();

    protected String user() {
        return null;
    }

    /**
     * Whether the warehouse divides the DECIMAL sum by the count exactly. DuckDB divides DECIMALs in
     * DOUBLE, so a 19-digit mean is off in its last places (1700000000000.999936 for
     * 1700000000001) on main for every document version; #43 (exact DECIMAL quotients on DuckDB)
     * fixes that, and its DuckDB subclass then checks exact means too.
     */
    protected boolean dividesExactly() {
        return true;
    }

    protected String password() {
        return null;
    }

    @BeforeAll
    void seed() throws SQLException {
        try (Connection c = DriverManager.getConnection(jdbcUrl(), user(), password());
                Statement st = c.createStatement()) {
            st.execute("DROP TABLE IF EXISTS " + TABLE);
            st.execute("CREATE TABLE " + TABLE + " (id INT PRIMARY KEY, b BIGINT, i INT, d DECIMAL(18,2))");
            StringBuilder values = new StringBuilder();
            for (int id = 1; id <= ROWS; id++) {
                if (values.length() > 0) values.append(", ");
                values.append('(')
                        .append(id)
                        .append(", ")
                        .append(BIG)
                        .append(", ")
                        .append(INT)
                        .append(", ")
                        .append(DEC)
                        .append(')');
                if (id % 1000 == 0 || id == ROWS) {
                    st.execute("INSERT INTO " + TABLE + " VALUES " + values);
                    values.setLength(0);
                }
            }
        }
    }

    private static String doc(String version) {
        return version.equals("0.3.0.dev0") ? CURRENT : LEGACY.formatted(version);
    }

    @ParameterizedTest
    @ValueSource(strings = {"0.3.0.dev0", "0.2.0.dev0", "0.1.0"})
    void rawSqlAverageOfALargeSumIsTheMean(String version) throws Exception {
        try (OssieEngine engine = engine(doc(version));
                Connection c = engine.openConnection()) {
            assertMeans(row(c));
        }
        try (Connection c = factoryConnection(doc(version), version)) {
            assertMeans(row(c));
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {"0.3.0.dev0", "0.2.0.dev0", "0.1.0"})
    void shelfAverageOfALargeSumIsTheMean(String version) throws Exception {
        try (OssieEngine engine = engine(doc(version))) {
            Map<String, Object> r = engine.execute(OssieQuery.builder()
                            .factDataset("m")
                            .values("avg_b")
                            .values("avg_i")
                            .values("avg_d")
                            .build())
                    .getRecords()
                    .get(0);
            assertMeans(List.of(r.get("avg_b"), r.get("avg_i"), r.get("avg_d")));
        }
    }

    private void assertMeans(List<Object> cells) {
        assertMean(BIG, cells.get(0));
        assertMean(INT, cells.get(1));
        assertMean(DEC, cells.get(2));
    }

    private void assertMean(String expected, Object actual) {
        BigDecimal value = new BigDecimal(String.valueOf(actual));
        if (dividesExactly()) {
            assertEquals(0, new BigDecimal(expected).compareTo(value), "got " + actual);
        } else {
            // no overflow error, and the mean to DOUBLE precision
            assertTrue(
                    value.subtract(new BigDecimal(expected)).abs().compareTo(new BigDecimal("0.01")) < 0,
                    "got " + actual);
        }
    }

    private static List<Object> row(Connection c) throws SQLException {
        try (Statement st = c.createStatement();
                ResultSet rs = st.executeQuery(RAW)) {
            rs.next();
            return List.of(rs.getObject(1), rs.getObject(2), rs.getObject(3));
        }
    }

    private OssieEngine engine(String doc) throws Exception {
        return OssieEngine.builder()
                .semanticModelYaml(doc)
                .jdbcUrl(jdbcUrl())
                .credentials(user(), password())
                .build();
    }

    private Connection factoryConnection(String doc, String version) throws SQLException {
        Properties props = OssieSchemaFactory.connectionProperties(version);
        props.setProperty("caseSensitive", "false");
        props.setProperty(
                "model",
                "inline:{\"version\":\"1.0\",\"defaultSchema\":\"Lg\",\"schemas\":[{\"name\":\"Lg\",\"type\":\"custom\","
                        + "\"factory\":\"" + OssieSchemaFactory.class.getName() + "\",\"operand\":{"
                        + json(OssieSchemaFactory.OP_OSSIE_YAML_INLINE) + ":" + json(doc) + ","
                        + json(OssieSchemaFactory.OP_JDBC_URL) + ":" + json(jdbcUrl())
                        + (user() == null ? "" : "," + json(OssieSchemaFactory.OP_JDBC_USER) + ":" + json(user()))
                        + (password() == null
                                ? ""
                                : "," + json(OssieSchemaFactory.OP_JDBC_PASSWORD) + ":" + json(password()))
                        + "}}]}");
        return DriverManager.getConnection("jdbc:calcite:", props);
    }

    private static String json(String s) {
        return "\"" + s.replace("\\", "\\\\").replace("\"", "\\\"").replace("\n", "\\n") + "\"";
    }
}
