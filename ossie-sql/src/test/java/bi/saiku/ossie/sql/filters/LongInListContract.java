/*
 *   Copyright 2026 Spicule Ltd
 *   Apache License, Version 2.0.
 */
package bi.saiku.ossie.sql.filters;

import static org.junit.jupiter.api.Assertions.assertEquals;

import bi.saiku.ossie.sql.OssieEngine;
import bi.saiku.ossie.sql.OssieQuery;
import bi.saiku.ossie.sql.internal.OssieSchemaFactory;
import java.io.IOException;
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
import java.util.stream.Collectors;
import java.util.stream.IntStream;
import java.util.stream.Stream;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.TestInstance;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;

/**
 * IN and NOT IN lists of 19, 20, 21, 500 and 3001 values on a {@code CHAR(8)} column and on a
 * {@code VARCHAR(8)} column holding a value with a trailing space give what the same predicate
 * gives run directly on the warehouse, with and without a NULL among the values. Calcite plans an
 * IN list of 20 or more values differently from a shorter one by default, so the sizes straddle
 * that point. Covered through {@link OssieEngine#execute(OssieQuery)} (IN without NULL only: shelf
 * filters have no NOT IN and reject a NULL value) and through raw SQL with literal values over a {@code
 * jdbc:calcite:model=...;caseSensitive=false} connection on {@link OssieSchemaFactory}, in the
 * shape a shelf translator writes it.
 */
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
public abstract class LongInListContract {

    private static final String TABLE = "long_in_vals";

    /** {@code [id, c, v]}; v of row 3 ends with a space. */
    private static final String[][] ROWS = {
        {"1", "EAST", "EAST"},
        {"2", "WEST", "WEST"},
        {"3", "EAST", "EAST "},
        {"4", "NORTH", "NORTH"},
        {"5", null, null},
        {"6", "F0007", "F0007"}
    };

    private static final List<Integer> SIZES = List.of(19, 20, 21, 500, 3001);

    /** Stack size each case runs with: small, like many server worker threads. */
    private static final long SMALL_STACK = 512 * 1024;

    private static final String CURRENT_DOC =
            """
            version: 0.3.0.dev0
            name: Ln
            datasets:
            - name: t
              source: long_in_vals
              primary_key: [id]
              fields:
              - {name: id, expression: {sql: id}}
              - {name: c, expression: {sql: c}}
              - {name: v, expression: {sql: v}}
              metrics:
              - {name: cnt, expression: {sql: "COUNT(*)"}}
            """;

    private static final String LEGACY_DOC =
            """
            version: 0.2.0.dev0
            semantic_model:
            - name: Ln
              datasets:
              - name: t
                source: long_in_vals
                primary_key: [id]
                fields:
                - name: id
                  expression: {dialects: [{dialect: ANSI_SQL, expression: id}]}
                - name: c
                  expression: {dialects: [{dialect: ANSI_SQL, expression: c}]}
                - name: v
                  expression: {dialects: [{dialect: ANSI_SQL, expression: v}]}
              metrics:
              - name: cnt
                expression: {dialects: [{dialect: ANSI_SQL, expression: "COUNT(*)"}]}
            """;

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
     * The predicate to run directly on the warehouse as the expected result of {@code predicate}.
     * The predicate itself, unless the warehouse evaluates it differently from its own rules.
     */
    protected String oracle(String predicate) {
        return predicate;
    }

    @BeforeAll
    void seed() throws SQLException {
        try (Connection c = warehouse();
                Statement st = c.createStatement()) {
            st.execute("DROP TABLE IF EXISTS " + TABLE);
            st.execute("CREATE TABLE " + TABLE + " (id INT PRIMARY KEY, c CHAR(8), v VARCHAR(8))");
            for (String[] row : ROWS) {
                st.execute("INSERT INTO " + TABLE + " VALUES (" + row[0] + ", " + literal(row[1]) + ", "
                        + literal(row[2]) + ")");
            }
        }
    }

    static Stream<Arguments> versions() {
        return Stream.of(Arguments.of("0.3.0.dev0"), Arguments.of("0.2.0.dev0"));
    }

    /**
     * {@code size} values: two that match, one with a trailing space, the rest fillers (one of
     * which matches row 6); with {@code withNull}, one filler in the middle is NULL.
     */
    static List<String> values(int size, boolean withNull) {
        List<String> values = new ArrayList<>(List.of("EAST", "WEST", "EAST "));
        IntStream.range(0, size - values.size())
                .mapToObj(i -> String.format("F%04d", i))
                .forEach(values::add);
        if (withNull) values.set(size / 2, null);
        return values;
    }

    /** Shelf IN filters through {@link OssieEngine#execute}, against the predicate run directly. */
    @ParameterizedTest
    @MethodSource("versions")
    void shelfInListsMatchTheWarehouse(String version) throws Exception {
        String cnt = version.equals("0.3.0.dev0") ? "t.cnt" : "cnt";
        try (OssieEngine engine = OssieEngine.builder()
                .semanticModelYaml(doc(version))
                .jdbcUrl(jdbcUrl())
                .credentials(user(), password())
                .build()) {
            List<String> mismatches = new ArrayList<>();
            for (String col : List.of("c", "v")) {
                for (int size : SIZES) {
                    List<String> values = values(size, false);
                    String predicate = col + " IN (" + literals(values) + ")";
                    OssieQuery total = OssieQuery.builder()
                            .factDataset("t")
                            .values(cnt)
                            .filter("t", col, "IN", values)
                            .build();
                    check(
                            mismatches,
                            "engine total " + col + " IN " + size,
                            direct("SELECT COUNT(*) FROM " + TABLE + " WHERE " + oracle(predicate)),
                            () -> sorted(records(engine, total)));
                    OssieQuery grouped = OssieQuery.builder()
                            .factDataset("t")
                            .rows("t", col)
                            .values(cnt)
                            .filter("t", col, "IN", values)
                            .build();
                    check(
                            mismatches,
                            "engine grouped " + col + " IN " + size,
                            expected(col, predicate),
                            () -> sorted(records(engine, grouped)));
                }
            }
            assertEquals(List.of(), mismatches);
        }
    }

    /** Raw literal SQL over a model-URL factory connection, against the predicate run directly. */
    @ParameterizedTest
    @MethodSource("versions")
    void literalInListsOnModelUrlConnectionMatchTheWarehouse(String version) throws Exception {
        try (Connection calcite = modelUrlConnection(version)) {
            List<String> mismatches = new ArrayList<>();
            for (String col : List.of("c", "v")) {
                for (int size : SIZES) {
                    for (boolean withNull : List.of(false, true)) {
                        String list = literals(values(size, withNull));
                        for (String op : List.of("IN", "NOT IN")) {
                            String name = col + " " + op + " " + size + (withNull ? " with NULL" : "");
                            String where = " FROM \"t\" WHERE \"t\".\"" + col + "\" " + op + " (" + list + ")";
                            String predicate = col + " " + op + " (" + list + ")";
                            check(
                                    mismatches,
                                    "factory total " + name,
                                    direct("SELECT COUNT(*) FROM " + TABLE + " WHERE " + oracle(predicate)),
                                    () -> sorted(rows(calcite, "SELECT COUNT(*) AS \"cnt\"" + where)));
                            check(
                                    mismatches,
                                    "factory grouped " + name,
                                    expected(col, predicate),
                                    () -> sorted(rows(
                                            calcite,
                                            "SELECT \"t\".\"" + col + "\" AS \"t." + col + "\", COUNT(*) AS \"cnt\""
                                                    + where + " GROUP BY \"t\".\"" + col + "\"")));
                        }
                    }
                }
            }
            assertEquals(List.of(), mismatches);
        }
    }

    /** Lists in the expression of a model metric, read through its view (sizes at and past Calcite's threshold). */
    private static final List<Integer> VIEW_SIZES = List.of(20, 500);

    /**
     * Model metrics with IN and NOT IN lists in their expressions, read with raw SQL through their
     * metric views on an engine connection and on a model-URL factory connection, against the same
     * expression run directly on the warehouse.
     */
    @ParameterizedTest
    @MethodSource("versions")
    void longInListsInMetricViewsMatchTheWarehouse(String version) throws Exception {
        Map<String, String> metrics = viewMetrics();
        String doc = withMetrics(version, metrics);
        try (OssieEngine engine = OssieEngine.builder()
                        .semanticModelYaml(doc)
                        .jdbcUrl(jdbcUrl())
                        .credentials(user(), password())
                        .build();
                Connection engineConnection = engine.openConnection();
                Connection factory = modelUrlConnection(version, doc)) {
            List<String> mismatches = new ArrayList<>();
            for (Map.Entry<String, String> m : metrics.entrySet()) {
                List<String> expected =
                        direct("SELECT COUNT(CASE WHEN " + oracle(m.getValue()) + " THEN 1 END) FROM " + TABLE);
                String sql = "SELECT * FROM \"" + m.getKey() + "\"";
                check(mismatches, "engine view " + m.getKey(), expected, () -> rows(engineConnection, sql));
                check(mismatches, "factory view " + m.getKey(), expected, () -> rows(factory, sql));
            }
            assertEquals(List.of(), mismatches);
        }
    }

    /** Metric name to its predicate on {@code c} or {@code v}. */
    private static Map<String, String> viewMetrics() {
        Map<String, String> metrics = new java.util.LinkedHashMap<>();
        for (String col : List.of("c", "v")) {
            for (int size : VIEW_SIZES) {
                for (boolean withNull : List.of(false, true)) {
                    for (String op : List.of("IN", "NOT IN")) {
                        String name = "m_" + col + "_" + op.replace(" ", "").toLowerCase(java.util.Locale.ROOT) + "_"
                                + size + (withNull ? "_null" : "");
                        metrics.put(name, col + " " + op + " (" + literals(values(size, withNull)) + ")");
                    }
                }
            }
        }
        return metrics;
    }

    /** The document of {@code version} with a model metric counting the rows each predicate keeps. */
    private static String withMetrics(String version, Map<String, String> metrics) {
        boolean current = version.equals("0.3.0.dev0");
        StringBuilder doc = new StringBuilder(doc(version));
        if (current) doc.append("metrics:\n");
        for (Map.Entry<String, String> m : metrics.entrySet()) {
            String expression = "COUNT(CASE WHEN t." + m.getValue() + " THEN 1 END)";
            String yaml = json(expression);
            doc.append(
                    current
                            ? "- {name: " + m.getKey() + ", expression: {sql: " + yaml + "}}\n"
                            : "  - name: " + m.getKey()
                                    + "\n    expression: {dialects: [{dialect: ANSI_SQL, expression: " + yaml
                                    + "}]}\n");
        }
        return doc.toString();
    }

    /**
     * Runs one case on a thread with {@link #SMALL_STACK} bytes of stack, recording it in {@code
     * mismatches} when it differs from {@code expected}.
     */
    private static void check(List<String> mismatches, String name, List<String> expected, Case actual)
            throws InterruptedException {
        List<Object> outcome = new ArrayList<>();
        Thread thread = new Thread(
                null,
                () -> {
                    try {
                        outcome.add(actual.run());
                    } catch (Exception | StackOverflowError e) {
                        String message = String.valueOf(e.getMessage());
                        outcome.add(e.getClass().getSimpleName() + ": "
                                + message.substring(0, Math.min(message.length(), 200)));
                    }
                },
                "long-in-list-case",
                SMALL_STACK);
        thread.start();
        thread.join();
        if (!expected.equals(outcome.get(0)))
            mismatches.add(name + ": expected " + expected + " got " + outcome.get(0));
    }

    @FunctionalInterface
    private interface Case {
        List<String> run() throws Exception;
    }

    private List<String> expected(String col, String predicate) throws SQLException {
        return direct(
                "SELECT " + col + ", COUNT(*) FROM " + TABLE + " WHERE " + oracle(predicate) + " GROUP BY " + col);
    }

    /** The connection form a client builds from a model file: model URL, case-insensitive. */
    private Connection modelUrlConnection(String version) throws SQLException, IOException {
        return modelUrlConnection(version, doc(version));
    }

    private Connection modelUrlConnection(String version, String doc) throws SQLException, IOException {
        Map<String, String> operand = new java.util.LinkedHashMap<>();
        operand.put(OssieSchemaFactory.OP_OSSIE_YAML_INLINE, doc);
        operand.put(OssieSchemaFactory.OP_JDBC_URL, jdbcUrl());
        if (user() != null) operand.put(OssieSchemaFactory.OP_JDBC_USER, user());
        if (password() != null) operand.put(OssieSchemaFactory.OP_JDBC_PASSWORD, password());
        String operandJson = operand.entrySet().stream()
                .map(e -> json(e.getKey()) + ":" + json(e.getValue()))
                .collect(Collectors.joining(","));
        Path model = modelDir.resolve("model-" + version + ".json");
        Files.writeString(
                model,
                "{\"version\":\"1.0\",\"defaultSchema\":\"Ln\",\"schemas\":[{\"name\":\"Ln\",\"type\":\"custom\","
                        + "\"factory\":\"" + OssieSchemaFactory.class.getName() + "\",\"operand\":{" + operandJson
                        + "}}]}");
        StringBuilder url = new StringBuilder("jdbc:calcite:model=" + model + ";caseSensitive=false");
        OssieSchemaFactory.connectionProperties(version)
                .forEach((k, v) -> url.append(';').append(k).append('=').append(v));
        return DriverManager.getConnection(url.toString());
    }

    private static String doc(String version) {
        return version.equals("0.3.0.dev0") ? CURRENT_DOC : LEGACY_DOC;
    }

    private Connection warehouse() throws SQLException {
        return DriverManager.getConnection(jdbcUrl(), user(), password());
    }

    private List<String> direct(String sql) throws SQLException {
        try (Connection c = warehouse()) {
            return sorted(rows(c, sql));
        }
    }

    private static List<String> records(OssieEngine engine, OssieQuery query) throws SQLException {
        List<String> rows = new ArrayList<>();
        for (Map<String, Object> r : engine.execute(query).getRecords()) {
            rows.add(r.values().stream().map(LongInListContract::cell).collect(Collectors.joining("|")));
        }
        return rows;
    }

    private static List<String> rows(Connection c, String sql) throws SQLException {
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

    /** Counts compared as numbers; text as is, so padding shows. */
    private static String cell(Object value) {
        return value instanceof Number n ? Long.toString(n.longValue()) : "[" + value + "]";
    }

    private static List<String> sorted(List<String> rows) {
        return rows.stream().sorted().toList();
    }

    static String literals(List<String> values) {
        return values.stream().map(LongInListContract::literal).collect(Collectors.joining(", "));
    }

    private static String literal(String value) {
        return value == null ? "NULL" : "'" + value.replace("'", "''") + "'";
    }

    private static String json(String s) {
        return "\"" + s.replace("\\", "\\\\").replace("\"", "\\\"").replace("\n", "\\n") + "\"";
    }
}
