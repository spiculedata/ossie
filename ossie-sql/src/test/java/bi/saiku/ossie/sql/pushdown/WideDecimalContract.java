/*
 *   Copyright 2026 Spicule Ltd
 *   Apache License, Version 2.0.
 */
package bi.saiku.ossie.sql.pushdown;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import bi.saiku.ossie.sql.OssieEngine;
import bi.saiku.ossie.sql.OssieQuery;
import bi.saiku.ossie.sql.internal.OssieSchemaFactory;
import java.math.BigDecimal;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.List;
import java.util.Map;
import java.util.Properties;
import java.util.TreeMap;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestInstance;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

/**
 * A warehouse DECIMAL column wider than 19 digits keeps its values on every warehouse and path: a
 * metric of a {@code 0.3.0.dev0} or legacy document, raw SQL through {@link OssieEngine#executeSql}
 * and {@link OssieEngine#openConnection}, and a {@code jdbc:calcite:model=} connection over {@code
 * OssieSchemaFactory} opened with {@link OssieSchemaFactory#connectionProperties}. Calcite used to
 * type such a column as {@code DECIMAL(19, s)} and cast it to that type where it aligns types
 * ({@code COALESCE}, window aggregates), which MySQL clamps without an error.
 *
 * <p>A connection whose type system allows only 19 digits (Calcite's default: a factory connection
 * without the {@code typeSystem} property, and a legacy document while {@link
 * OssieSchemaFactory#connectionProperties} names no type system for it) cannot type the column
 * exactly: each query must return the exact value or fail, never another value; on MySQL, whose
 * {@code CAST} clamps, it must fail with an error that names the {@code typeSystem} property.
 */
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
public abstract class WideDecimalContract {

    private static final BigDecimal BIG = new BigDecimal("1234567890123456789012345.67");
    private static final BigDecimal BIG_SUM = new BigDecimal("1234567890123456789012346.92");
    private static final BigDecimal BIG_MEAN = new BigDecimal("617283945061728394506173.46");

    private static final String CURRENT_DOC =
            """
            version: 0.3.0.dev0
            name: Wide
            datasets:
            - name: wd
              source: wd
              primary_key: [id]
              fields:
              - {name: id, expression: {sql: "id"}}
              - {name: big, expression: {sql: "big"}}
              metrics:
              - {name: total_big, expression: {sql: "SUM(big)"}}
              - {name: max_big0, expression: {sql: "MAX(COALESCE(big, 0))"}}
              - {name: avg_big, expression: {sql: "AVG(big)"}}
            - name: wc
              source: wc
              primary_key: [id]
              fields:
              - {name: id, expression: {sql: "id"}}
            """;

    private static final String LEGACY_DOC =
            """
            version: 0.2.0.dev0
            semantic_model:
            - name: Wide
              datasets:
              - name: wd
                source: wd
                primary_key: [id]
                fields:
                - name: id
                  expression: {dialects: [{dialect: ANSI_SQL, expression: id}]}
                - name: big
                  expression: {dialects: [{dialect: ANSI_SQL, expression: big}]}
              - name: wc
                source: wc
                primary_key: [id]
                fields:
                - name: id
                  expression: {dialects: [{dialect: ANSI_SQL, expression: id}]}
              metrics:
              - name: total_big
                expression: {dialects: [{dialect: ANSI_SQL, expression: "SUM(wd.big)"}]}
              - name: max_big0
                expression: {dialects: [{dialect: ANSI_SQL, expression: "MAX(COALESCE(wd.big, 0))"}]}
              - name: avg_big
                expression: {dialects: [{dialect: ANSI_SQL, expression: "AVG(wd.big)"}]}
            """;

    private static final String AVG_QUERY = "SELECT AVG(\"big\") FROM \"wd\"";

    /** Raw queries and their exact results. */
    private static final Map<String, BigDecimal> RAW = Map.of(
            "SELECT COALESCE(\"big\", 0) FROM \"wd\" WHERE \"id\" = 1",
            BIG,
            "SELECT \"big\" FROM \"wd\" WHERE \"id\" = 1",
            BIG,
            "SELECT SUM(\"big\") FROM \"wd\"",
            BIG_SUM,
            "SELECT MAX(\"big\") FROM \"wd\"",
            BIG,
            "SELECT SUM(\"big\") OVER () FROM \"wd\" WHERE \"id\" < 3 ORDER BY 1 LIMIT 1",
            BIG_SUM,
            AVG_QUERY,
            BIG_MEAN,
            "SELECT \"big\" - 1 FROM \"wd\" WHERE \"id\" = 1",
            BIG.subtract(BigDecimal.ONE));

    @TempDir
    Path modelDir;

    protected abstract String jdbcUrl();

    protected String user() {
        return null;
    }

    protected String password() {
        return null;
    }

    /**
     * Whether a DECIMAL quotient (here the mean, {@code SUM / COUNT}) is exact on this warehouse.
     * DuckDB divides DECIMALs in DOUBLE; its exact quotient is a separate change.
     */
    protected boolean dividesDecimalsExactly() {
        return true;
    }

    /** Whether the warehouse's {@code CAST} to a narrower DECIMAL clamps instead of failing. */
    protected boolean castsClamp() {
        return false;
    }

    @BeforeAll
    void seed() throws SQLException {
        execute(
                "DROP TABLE IF EXISTS wd",
                "CREATE TABLE wd (id INT, big DECIMAL(30,2))",
                "INSERT INTO wd VALUES (1, 1234567890123456789012345.67)",
                "INSERT INTO wd VALUES (2, 1.25)",
                "INSERT INTO wd VALUES (3, NULL)",
                "DROP TABLE IF EXISTS wc",
                "CREATE TABLE wc (id INT, k DECIMAL(38,0), k35 DECIMAL(35,0), w DECIMAL(38,2), n DECIMAL(10,2),"
                        + " f DECIMAL(10,4), b BIGINT)",
                "INSERT INTO wc VALUES (1, 1, 1, 1.00, 1.00, 1.0000, 1)",
                "INSERT INTO wc VALUES (2, 2, 2, 2.00, 1.50, 2.0001, 2)",
                "INSERT INTO wc VALUES (3, NULL, NULL, NULL, NULL, NULL, NULL)");
    }

    /**
     * Comparisons of a wide DECIMAL column with a literal of more decimal places, each with the
     * number of rows of {@code wc} it holds for. Calcite compares in the common DECIMAL type, which
     * has at most 38 (or 19) digits and drops scale to keep the integer digits: {@code k = 1.2345}
     * on a {@code DECIMAL(38, 0)} column became {@code k = 1}.
     */
    private static final Map<String, Integer> LITERAL_COMPARISONS = Map.ofEntries(
            Map.entry("\"k\" = 1.2345", 0),
            Map.entry("\"k\" <> 1.2345", 2),
            Map.entry("\"k\" < 1.2345", 1),
            Map.entry("\"k\" <= 1.2345", 1),
            Map.entry("\"k\" > 1.2345", 1),
            Map.entry("\"k\" >= 1.2345", 1),
            Map.entry("1.2345 < \"k\"", 1),
            Map.entry("\"k\" > 0.5", 2),
            Map.entry("\"k\" >= -0.5", 2),
            Map.entry("\"k\" IN (1.5, 2.5)", 0),
            Map.entry("\"k\" IN (1.0, 2.5)", 1),
            Map.entry("\"k\" NOT IN (1.5, 2.5)", 2),
            Map.entry("\"k\" BETWEEN 0.5 AND 1.5", 1),
            Map.entry("\"k\" IS DISTINCT FROM 1.5", 3),
            Map.entry("(\"k\" = 1.5) IS NULL", 1),
            Map.entry("(\"k\" <> 1.5) IS NULL", 1),
            Map.entry("\"k35\" = 1.0004", 0),
            Map.entry("\"k35\" < 1.0004", 1),
            Map.entry("\"w\" = 1.001", 0),
            Map.entry("\"w\" < 1.995", 1),
            Map.entry("\"w\" <= 2.001", 2),
            Map.entry("\"b\" = 1.5", 0),
            Map.entry("\"b\" < 1.5", 1),
            Map.entry("\"b\" >= 1.5", 1),
            Map.entry("\"b\" IN (1.5, 2)", 1));

    /** Comparisons of a wide DECIMAL column with a column of more decimal places. */
    private static final Map<String, Integer> COLUMN_COMPARISONS = Map.of(
            "\"k\" = \"n\"", 1,
            "\"k\" > \"n\"", 1,
            "\"k\" <= \"n\"", 1,
            "\"b\" = \"n\"", 1,
            "\"b\" > \"n\"", 1,
            "\"w\" = \"f\"", 1,
            "\"w\" < \"f\"", 1);

    /**
     * A comparison that Calcite would make in a DECIMAL type too narrow for both operands gives the
     * exact answer, or fails with an error that says so: a literal is compared exactly; a column of
     * a narrower type with more decimal places may fail. Columns the connection cannot type at all
     * (wider than 19 digits on a 19-digit connection) fail as they do elsewhere.
     */
    @ParameterizedTest
    @ValueSource(strings = {"0.3.0.dev0", "0.2.0.dev0"})
    void comparisonsWithMoreDecimalPlacesAreExactOrFail(String version) throws Exception {
        try (OssieEngine engine = engine(doc(version));
                Connection viaEngine = engine.openConnection()) {
            boolean wide = allows38Digits(version);
            Map<String, Integer> all = new TreeMap<>(LITERAL_COMPARISONS);
            all.putAll(COLUMN_COMPARISONS);
            all.put("JOIN", 1);
            List<String> wrong = new java.util.ArrayList<>();
            for (Map.Entry<String, Integer> c : all.entrySet()) {
                String sql = c.getKey().equals("JOIN")
                        ? "SELECT COUNT(*) FROM \"wc\" a JOIN \"wc\" c ON a.\"k\" = c.\"n\""
                        : "SELECT COUNT(*) FROM \"wc\" WHERE " + c.getKey();
                // a literal on a column the connection types is always compared exactly
                boolean typed = wide || c.getKey().startsWith("\"b\"");
                boolean literal = LITERAL_COMPARISONS.containsKey(c.getKey());
                for (Query query : List.<Query>of(
                        () -> engine.executeSql(sql)
                                .getRecords()
                                .get(0)
                                .values()
                                .iterator()
                                .next(),
                        () -> first(viaEngine, sql))) {
                    Object count;
                    try {
                        count = query.run();
                    } catch (Exception e) {
                        String message = messages(e);
                        boolean clear = message.contains("cannot type exactly")
                                || message.contains("cannot be compared exactly");
                        if ((literal && typed) || !clear) wrong.add(sql + " failed: " + message.split("\n")[0]);
                        continue;
                    }
                    if (((Number) count).longValue() != c.getValue()) {
                        wrong.add(sql + " gave " + count + ", not " + c.getValue());
                    }
                }
            }
            assertEquals(List.of(), wrong, version);
        }
    }

    protected void execute(String... statements) throws SQLException {
        try (Connection c = DriverManager.getConnection(jdbcUrl(), user(), password());
                Statement st = c.createStatement()) {
            for (String sql : statements) st.execute(sql);
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {"0.3.0.dev0", "0.2.0.dev0"})
    void rawQueriesKeepTheValuesOnEveryPath(String version) throws Exception {
        String doc = doc(version);
        try (OssieEngine engine = engine(doc);
                Connection viaEngine = engine.openConnection();
                Connection viaFactory = DriverManager.getConnection(
                        factoryUrl(doc), OssieSchemaFactory.connectionProperties(version))) {
            boolean exact = allows38Digits(version);
            for (Map.Entry<String, BigDecimal> q : raw().entrySet()) {
                String sql = q.getKey();
                assertExactOrFails(
                        exact,
                        q.getValue(),
                        () -> engine.executeSql(sql)
                                .getRecords()
                                .get(0)
                                .values()
                                .iterator()
                                .next(),
                        "executeSql: " + sql);
                assertExactOrFails(exact, q.getValue(), () -> first(viaEngine, sql), "openConnection: " + sql);
                assertExactOrFails(exact, q.getValue(), () -> first(viaFactory, sql), "factory: " + sql);
            }
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {"0.3.0.dev0", "0.2.0.dev0"})
    void metricsKeepTheValues(String version) throws Exception {
        // dataset metrics of a 0.3.0.dev0 document are named dataset.metric
        String prefix = version.equals("0.3.0.dev0") ? "wd." : "";
        try (OssieEngine engine = engine(doc(version))) {
            OssieQuery.Builder query = OssieQuery.builder()
                    .factDataset("wd")
                    .values(prefix + "total_big")
                    .values(prefix + "max_big0");
            if (dividesDecimalsExactly()) query.values(prefix + "avg_big");
            Map<String, Object> row;
            try {
                row = engine.execute(query.build()).getRecords().get(0);
            } catch (Exception e) {
                assertTrue(!allows38Digits(version), "metrics: " + rootMessage(e));
                assertClearOnClampingWarehouse(e);
                return;
            }
            assertTrue(!castsClamp() || allows38Digits(version), "expected an error: " + row);
            assertSameNumber(BIG_SUM, row.get(prefix + "total_big"), "total_big");
            assertSameNumber(BIG, row.get(prefix + "max_big0"), "max_big0");
            if (dividesDecimalsExactly()) assertSameNumber(BIG_MEAN, row.get(prefix + "avg_big"), "avg_big");
        }
    }

    /** Without {@code typeSystem} a factory connection allows 19 digits: exact or an error. */
    @Test
    void legacyFactoryConnectionWithoutTypeSystemIsExactOrFails() throws Exception {
        try (Connection c = DriverManager.getConnection(factoryUrl(LEGACY_DOC), new Properties())) {
            for (Map.Entry<String, BigDecimal> q : raw().entrySet()) {
                assertExactOrFails(
                        false, q.getValue(), () -> first(c, q.getKey()), "factory without typeSystem: " + q.getKey());
            }
        }
    }

    /** Whether connections for {@code version} allow 38-digit DECIMALs. */
    private static boolean allows38Digits(String version) {
        return OssieSchemaFactory.connectionProperties(version).containsKey(OssieSchemaFactory.TYPE_SYSTEM_PROPERTY);
    }

    private interface Query {
        Object run() throws Exception;
    }

    /**
     * {@code query} returns {@code expected}; or, unless {@code exact} is required, fails, with an
     * error naming {@code typeSystem} on a warehouse whose {@code CAST} clamps (where it must fail).
     */
    private void assertExactOrFails(boolean exact, BigDecimal expected, Query query, String what) {
        Object value;
        try {
            value = query.run();
        } catch (Exception e) {
            assertTrue(!exact, what + ": " + rootMessage(e));
            assertClearOnClampingWarehouse(e);
            return;
        }
        assertTrue(exact || !castsClamp(), "expected an error on a warehouse whose CAST clamps: " + what);
        assertSameNumber(expected, value, what);
    }

    private void assertClearOnClampingWarehouse(Exception e) {
        if (castsClamp()) assertTrue(rootMessage(e).contains("typeSystem"), rootMessage(e));
    }

    private Map<String, BigDecimal> raw() {
        Map<String, BigDecimal> raw = new TreeMap<>(RAW);
        if (!dividesDecimalsExactly()) raw.remove(AVG_QUERY);
        return raw;
    }

    protected static void assertSameNumber(BigDecimal expected, Object actual, String what) {
        assertTrue(actual instanceof BigDecimal, what + " = " + actual);
        assertEquals(0, expected.compareTo((BigDecimal) actual), what + " = " + actual);
    }

    /** The messages of {@code t} and its causes. */
    private static String messages(Throwable t) {
        StringBuilder all = new StringBuilder();
        for (Throwable c = t; c != null; c = c.getCause())
            all.append(c.getMessage()).append('\n');
        return all.toString();
    }

    protected static String rootMessage(Throwable t) {
        while (t.getCause() != null) t = t.getCause();
        return String.valueOf(t.getMessage());
    }

    /** {@code sql} fails on every path with an error that contains each of {@code fragments}. */
    protected void assertFailsOnEveryPath(String doc, String version, String sql, String... fragments)
            throws Exception {
        try (OssieEngine engine = engine(doc);
                Connection viaEngine = engine.openConnection();
                Connection viaFactory = DriverManager.getConnection(
                        factoryUrl(doc), OssieSchemaFactory.connectionProperties(version))) {
            List<Throwable> errors = List.of(
                    assertThrows(Exception.class, () -> engine.executeSql(sql), "executeSql"),
                    assertThrows(SQLException.class, () -> first(viaEngine, sql), "openConnection"),
                    assertThrows(SQLException.class, () -> first(viaFactory, sql), "factory"));
            for (Throwable e : errors) {
                String message = messages(e);
                for (String fragment : fragments) assertTrue(message.contains(fragment), message);
            }
        }
    }

    private static Object first(Connection c, String sql) throws SQLException {
        try (Statement st = c.createStatement();
                ResultSet rs = st.executeQuery(sql)) {
            assertTrue(rs.next(), sql);
            return rs.getObject(1);
        }
    }

    private static String doc(String version) {
        return version.equals("0.3.0.dev0") ? CURRENT_DOC : LEGACY_DOC;
    }

    protected OssieEngine engine(String doc) throws Exception {
        return OssieEngine.builder()
                .semanticModelYaml(doc)
                .jdbcUrl(jdbcUrl())
                .credentials(user(), password())
                .build();
    }

    /** A {@code jdbc:calcite:model=} URL whose schema is built by {@code OssieSchemaFactory}. */
    protected String factoryUrl(String doc) throws Exception {
        Path yaml = Files.writeString(Files.createTempFile(modelDir, "wide-", ".yaml"), doc);
        String credentials =
                user() == null ? "" : ",\"jdbcUser\":\"" + user() + "\",\"jdbcPassword\":\"" + password() + "\"";
        String model = "{\"version\":\"1.0\",\"defaultSchema\":\"Wide\",\"schemas\":[{\"name\":\"Wide\","
                + "\"type\":\"custom\",\"factory\":\"bi.saiku.ossie.sql.internal.OssieSchemaFactory\","
                + "\"operand\":{\"ossieYaml\":\"" + yaml + "\",\"jdbcUrl\":\"" + jdbcUrl() + "\"" + credentials
                + "}}]}";
        Path json = Files.writeString(Files.createTempFile(modelDir, "wide-", ".json"), model);
        return "jdbc:calcite:model=" + json + ";caseSensitive=false";
    }
}
