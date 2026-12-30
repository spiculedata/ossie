/*
 *   Copyright 2026 Spicule Ltd
 *   Apache License, Version 2.0.
 */
package bi.saiku.ossie.sql.pushdown;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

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
import java.util.List;
import java.util.Map;
import java.util.stream.Stream;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestInstance;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;

/**
 * Columns whose warehouse type Calcite's JDBC adapter types as {@code ANY}.
 *
 * <p>A large text column ({@link #textType}: MySQL and MariaDB {@code TEXT}, {@code MEDIUMTEXT}
 * and {@code LONGTEXT}) must behave exactly as a {@code VARCHAR} column holding
 * the same values: every comparison, cast and string function returns what it returns for the
 * {@code VARCHAR} column, or fails as it fails, and filters and joins on it keep the same rows.
 * Before, such a column was {@code ANY} and its casts went to the warehouse unguarded: MySQL cast
 * {@code 'abc'} to the integer 0.
 *
 * <p>A column whose type has no Calcite type ({@link #untypedType}: MySQL {@code JSON}, MariaDB
 * {@code UUID}, H2 {@code ENUM}, Postgres {@code jsonb}, DuckDB {@code UUID}) can be read, grouped,
 * cast to text and joined with itself, but a cast to another type, a comparison with a typed value
 * and arithmetic fail with a message naming the column: the warehouse's rules for its type would
 * otherwise decide the value (MySQL cast {@code JSON "7abc"} to 7).
 *
 * <p>Each case runs through {@link OssieEngine#executeSql}, {@link OssieEngine#openConnection} and a
 * {@code jdbc:calcite:model=} connection built by {@code OssieSchemaFactory}.
 */
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
public abstract class UntypedColumnRoundTripContract {

    /** Values of the text columns, by id (row 5 is NULL). */
    private static final List<String> TEXT_VALUES =
            java.util.Arrays.asList("abc", "1.25", "42", "B", null, "abc ", "Abc", " 7", "2023-02-03");

    /** Expressions over a text column {@code {c}}, compared between {@code tx*} and {@code vc}. */
    private static final List<String> TEXT_EXPRESSIONS = List.of(
            "{c} = 'abc'",
            "{c} <> 'abc'",
            "{c} < 'b'",
            "{c} >= '42'",
            "{c} LIKE 'a%'",
            "{c} IN ('abc', '42')",
            "{c} IS NULL",
            "{c} = \"vc\"",
            "CAST({c} AS INTEGER)",
            "CAST({c} AS DECIMAL(3,1))",
            "CAST({c} AS DOUBLE)",
            "CAST({c} AS DATE)",
            "{c} || 'z'",
            "UPPER({c})",
            "CHAR_LENGTH({c})",
            "SUBSTRING({c} FROM 2 FOR 2)",
            "TRIM({c})",
            "COALESCE({c}, 'none')",
            "CASE WHEN {c} = '42' THEN 1 ELSE 0 END");

    private static final String CURRENT_DOC_TEMPLATE =
            """
            version: 0.3.0.dev0
            name: Untyped
            datasets:
            - name: untyped_vals
              source: untyped_vals
              primary_key: [id]
              fields:
              - {name: id, expression: {sql: "id"}}
              - {name: vc, expression: {sql: "vc"}}
            %s
              - {name: payload, expression: {sql: "payload"}}
            - name: untyped_keys
              source: untyped_keys
              primary_key: [k]
              fields:
              - {name: k, expression: {sql: "k"}}
              - {name: label, expression: {sql: "label"}}
            metrics:
            - name: payload_count
              expression: {sql: "COUNT(untyped_vals.payload)"}
            - name: payload_sum
              expression: {sql: "SUM(untyped_vals.payload)"}
            - name: payload_max
              expression: {sql: "MAX(untyped_vals.payload)"}
            - name: payload_abs_sum
              expression: {sql: "SUM(ABS(untyped_vals.payload))"}
            """;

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

    /** The warehouse's large text types, each the type of one column {@code tx1, tx2, ...}. */
    protected abstract List<String> textTypes();

    /** A warehouse type that Calcite types as {@code ANY} and that has no Calcite type. */
    protected abstract String untypedType();

    /** A value of {@link #untypedType} as a SQL literal of the warehouse. */
    protected abstract String untypedValue();

    /**
     * The text of {@link #untypedValue} when the column may be compared with a character literal as
     * text, or null when such a comparison is refused (JSON, whose text is not the value).
     */
    protected String untypedText() {
        return null;
    }

    /**
     * Text of another value of {@link #untypedType}, which matches no row; the default suits a type
     * whose literals are compared as written ({@code ENUM}).
     */
    protected String untypedOtherText() {
        return "zzz";
    }

    /** Whether {@link #untypedText} is compared ignoring case (a UUID, written in lower case). */
    protected boolean untypedTextIgnoresCase() {
        return false;
    }

    /** The warehouse's {@code DECIMAL(p, s) UNSIGNED}, or null when it has none. */
    protected String decimalUnsignedType() {
        return null;
    }

    private List<String> textColumns() {
        List<String> columns = new ArrayList<>();
        for (int i = 1; i <= textTypes().size(); i++) columns.add("tx" + i);
        return columns;
    }

    @BeforeAll
    void seed() throws SQLException {
        try (Connection c = DriverManager.getConnection(jdbcUrl(), user(), password());
                Statement st = c.createStatement()) {
            st.execute("DROP TABLE IF EXISTS untyped_vals");
            st.execute("DROP TABLE IF EXISTS untyped_keys");
            StringBuilder ddl = new StringBuilder("CREATE TABLE untyped_vals (id INT, vc VARCHAR(64)");
            for (int i = 0; i < textTypes().size(); i++)
                ddl.append(", tx").append(i + 1).append(' ').append(textTypes().get(i));
            ddl.append(", payload ").append(untypedType());
            if (decimalUnsignedType() != null) ddl.append(", du ").append(decimalUnsignedType());
            st.execute(ddl.append(')').toString());
            for (int id = 1; id <= TEXT_VALUES.size(); id++) {
                String value = TEXT_VALUES.get(id - 1);
                String literal = value == null ? "NULL" : "'" + value + "'";
                StringBuilder insert = new StringBuilder("INSERT INTO untyped_vals VALUES (" + id + ", " + literal);
                for (int i = 0; i < textTypes().size(); i++) insert.append(", ").append(literal);
                insert.append(", ").append(id == 5 ? "NULL" : untypedValue());
                if (decimalUnsignedType() != null) insert.append(", ").append(id == 5 ? "NULL" : id + ".25");
                st.execute(insert.append(')').toString());
            }
            st.execute("CREATE TABLE untyped_keys (k VARCHAR(64), label VARCHAR(10))");
            st.execute("INSERT INTO untyped_keys VALUES ('abc', 'lower'), ('42', 'answer'), ('Abc', 'upper'),"
                    + " ('zzz', 'none')");
        }
    }

    private String doc() {
        StringBuilder fields = new StringBuilder();
        for (String column : textColumns()) {
            fields.append("  - {name: ")
                    .append(column)
                    .append(", expression: {sql: \"")
                    .append(column)
                    .append("\"}}\n");
        }
        if (decimalUnsignedType() != null) fields.append("  - {name: du, expression: {sql: \"du\"}}\n");
        return CURRENT_DOC_TEMPLATE.formatted(fields.toString().stripTrailing());
    }

    Stream<String> textExpressions() {
        return TEXT_EXPRESSIONS.stream();
    }

    @ParameterizedTest
    @MethodSource("textExpressions")
    void textColumnsComputeAsVarchar(String expression) throws Exception {
        try (OssieEngine engine = engine()) {
            for (int id = 1; id <= TEXT_VALUES.size(); id++) {
                String expected = outcome(
                        engine,
                        "SELECT " + expression.replace("{c}", "\"vc\"") + " AS v FROM \"untyped_vals\" WHERE \"id\" = "
                                + id);
                for (String column : textColumns()) {
                    String actual = outcome(
                            engine,
                            "SELECT " + expression.replace("{c}", "\"" + column + "\"")
                                    + " AS v FROM \"untyped_vals\" WHERE \"id\" = " + id);
                    assertEquals(expected, actual, column + " row " + id + ": " + expression);
                }
            }
        }
    }

    @Test
    void textColumnsFilterGroupAndJoinAsVarchar() throws Exception {
        List<String> queries = List.of(
                "SELECT \"id\" FROM \"untyped_vals\" WHERE {c} = 'abc' ORDER BY \"id\"",
                "SELECT \"id\" FROM \"untyped_vals\" WHERE {c} IN ('abc', '42', 'B') ORDER BY \"id\"",
                "SELECT \"id\" FROM \"untyped_vals\" WHERE {c} > 'A' AND {c} < 'b' ORDER BY \"id\"",
                "SELECT {c} AS v, COUNT(*) AS n FROM \"untyped_vals\" GROUP BY {c} ORDER BY 2, 1",
                "SELECT \"v\".\"id\", \"k\".\"label\" FROM \"untyped_vals\" AS \"v\" JOIN \"untyped_keys\" AS \"k\""
                        + " ON {c} = \"k\".\"k\" ORDER BY 1, 2",
                "SELECT \"a\".\"id\", \"b\".\"id\" FROM \"untyped_vals\" AS \"a\" JOIN \"untyped_vals\" AS \"b\""
                        + " ON {ca} = {cb} ORDER BY 1, 2");
        try (OssieEngine engine = engine()) {
            for (String query : queries) {
                String expected = outcome(engine, columnIn(query, "vc"));
                for (String column : textColumns()) {
                    assertEquals(expected, outcome(engine, columnIn(query, column)), column + ": " + query);
                }
            }
        }
    }

    private static String columnIn(String query, String column) {
        return query.replace("{c}", "\"v\".\"" + column + "\"")
                .replace("{ca}", "\"a\".\"" + column + "\"")
                .replace("{cb}", "\"b\".\"" + column + "\"")
                .replace("FROM \"untyped_vals\" WHERE", "FROM \"untyped_vals\" AS \"v\" WHERE")
                .replace("FROM \"untyped_vals\" GROUP", "FROM \"untyped_vals\" AS \"v\" GROUP");
    }

    Stream<String> refusedUses() {
        Stream<String> uses = Stream.of(
                "CAST(\"payload\" AS INTEGER)",
                "CAST(\"payload\" AS DECIMAL(10,2))",
                "CAST(\"payload\" AS DATE)",
                "\"payload\" < 'b'",
                "\"payload\" BETWEEN 'a' AND 'b'",
                "\"payload\" = \"vc\"",
                "\"payload\" = 7",
                "\"payload\" IN (7, 8)",
                "\"payload\" LIKE 'a%'",
                "\"payload\" + 1",
                "- \"payload\"",
                "\"payload\" + INTERVAL '1' HOUR",
                "ABS(\"payload\")",
                "FLOOR(\"payload\")",
                "ROUND(\"payload\")",
                "POWER(\"payload\", 1)",
                "SIGN(\"payload\")",
                "SQRT(\"payload\")",
                "UPPER(\"payload\")",
                "\"payload\" || 'z'",
                "CASE \"payload\" WHEN 7 THEN 'seven' ELSE 'other' END",
                "SUM(\"payload\") OVER ()",
                "\"id\" IN (SELECT CAST(\"payload\" AS INTEGER) FROM \"untyped_vals\")",
                "(SELECT MAX(\"y\".\"payload\") FROM \"untyped_vals\" AS \"y\")",
                "EXISTS (SELECT 1 FROM \"untyped_vals\" AS \"y\" WHERE \"y\".\"payload\" = 7)");
        return untypedText() == null
                ? Stream.concat(uses, Stream.of("\"payload\" = 'abc'", "\"payload\" IN ('abc', 'def')"))
                : uses;
    }

    Stream<String> refusedAggregates() {
        return Stream.of(
                "SUM(\"payload\")",
                "AVG(\"payload\")",
                "MIN(\"payload\")",
                "MAX(\"payload\")",
                "STDDEV_POP(\"payload\")",
                "SUM(CASE WHEN \"id\" > 0 THEN \"payload\" END)",
                "SUM(ABS(\"payload\"))",
                "SUM(\"id\") FILTER (WHERE \"payload\" = 7)");
    }

    @ParameterizedTest
    @MethodSource("refusedAggregates")
    void untypedAggregatesFailOnEveryPath(String aggregate) throws Exception {
        String sql = "SELECT " + aggregate + " AS v FROM \"untyped_vals\"";
        try (OssieEngine engine = engine()) {
            assertRefused(assertThrows(Exception.class, () -> engine.executeSql(sql)), aggregate);
            try (Connection c = engine.openConnection()) {
                assertRefused(assertThrows(Exception.class, () -> rows(c, sql)), aggregate);
            }
        }
        try (Connection c = DriverManager.getConnection(factoryUrl())) {
            assertRefused(assertThrows(Exception.class, () -> rows(c, sql)), aggregate);
        }
    }

    @ParameterizedTest
    @org.junit.jupiter.params.provider.ValueSource(strings = {"payload_sum", "payload_max", "payload_abs_sum"})
    void modelMetricsOverUntypedColumnsFail(String metric) throws Exception {
        try (OssieEngine engine = engine()) {
            assertRefused(
                    assertThrows(
                            Exception.class,
                            () -> engine.execute(OssieQuery.builder()
                                    .factDataset("untyped_vals")
                                    .values(metric)
                                    .build())),
                    metric);
        }
    }

    @Test
    void untypedColumnsCompareWithTextLiteralsAsText() throws Exception {
        assumeTrue(untypedText() != null, "this warehouse's untyped column is not compared as text");
        String text = untypedText();
        String other = untypedOtherText();
        String all = "[[1], [2], [3], [4], [6], [7], [8], [9]]";
        List<String[]> cases = new ArrayList<>(List.of(
                new String[] {"\"payload\" = '" + text + "'", all},
                new String[] {"'" + text + "' = \"payload\"", all},
                new String[] {"\"payload\" IN ('" + text + "', '" + other + "')", all},
                new String[] {"\"payload\" <> '" + text + "'", "[]"},
                new String[] {"\"payload\" NOT IN ('" + text + "')", "[]"},
                new String[] {"\"payload\" = '" + other + "'", "[]"},
                new String[] {"\"payload\" IS NOT DISTINCT FROM '" + text + "'", all}));
        String upper = text.toUpperCase(java.util.Locale.ROOT);
        if (!upper.equals(text)) {
            cases.add(new String[] {"\"payload\" = '" + upper + "'", untypedTextIgnoresCase() ? all : "[]"});
        }
        try (OssieEngine engine = engine()) {
            for (String[] c : cases) {
                String sql = "SELECT \"id\" FROM \"untyped_vals\" WHERE " + c[0] + " ORDER BY \"id\"";
                assertEquals(c[1], rows(engine.executeSql(sql)).toString(), c[0]);
                try (Connection open = engine.openConnection()) {
                    assertEquals(c[1], rows(open, sql).toString(), "openConnection: " + c[0]);
                }
            }
            OssieResult filtered = engine.execute(OssieQuery.builder()
                    .factDataset("untyped_vals")
                    .values("payload_count")
                    .filter("untyped_vals", "payload", "in", List.of(text, other))
                    .build());
            assertEquals("[[8]]", rows(filtered).toString(), "shelf filter in");
        }
        try (Connection c = DriverManager.getConnection(factoryUrl())) {
            assertEquals(
                    all,
                    rows(c, "SELECT \"id\" FROM \"untyped_vals\" WHERE \"payload\" = '" + text + "' ORDER BY \"id\"")
                            .toString());
        }
    }

    @ParameterizedTest
    @MethodSource("refusedUses")
    void untypedColumnUsesFailOnEveryPath(String expression) throws Exception {
        String sql = "SELECT \"id\", " + expression + " AS v FROM \"untyped_vals\" ORDER BY \"id\"";
        try (OssieEngine engine = engine()) {
            assertRefused(assertThrows(Exception.class, () -> engine.executeSql(sql)), expression);
            try (Connection c = engine.openConnection()) {
                assertRefused(assertThrows(Exception.class, () -> rows(c, sql)), expression);
            }
        }
        try (Connection c = DriverManager.getConnection(factoryUrl())) {
            assertRefused(assertThrows(Exception.class, () -> rows(c, sql)), expression);
        }
        // A window is not allowed in WHERE, and Calcite simplifies a CASE or EXISTS IS NOT NULL to TRUE.
        if (expression.contains(" OVER ") || expression.startsWith("CASE") || expression.startsWith("EXISTS")) return;
        String filter = "SELECT \"id\" FROM \"untyped_vals\" WHERE " + expression + " IS NOT NULL";
        try (OssieEngine engine = engine()) {
            assertRefused(assertThrows(Exception.class, () -> engine.executeSql(filter)), expression);
        }
    }

    private static void assertRefused(Exception e, String expression) {
        StringBuilder messages = new StringBuilder();
        for (Throwable t = e; t != null; t = t.getCause())
            messages.append(t.getMessage()).append('\n');
        String all = messages.toString();
        assertTrue(
                all.contains("whose warehouse type has no SQL type in Ossie")
                        && all.toLowerCase(java.util.Locale.ROOT).contains("untyped_vals.payload"),
                expression + ": " + messages);
    }

    @Test
    void untypedColumnsReadGroupCastToTextAndJoinThemselves() throws Exception {
        String direct = directText("SELECT id, CAST(payload AS " + textCastType() + ") FROM untyped_vals ORDER BY id");
        List<String> queries = List.of(
                "SELECT \"id\", CAST(\"payload\" AS VARCHAR(200)) AS v FROM \"untyped_vals\" ORDER BY \"id\"",
                "SELECT \"id\", TRIM(CAST(\"payload\" AS VARCHAR(200))) AS v FROM \"untyped_vals\" ORDER BY \"id\"");
        try (OssieEngine engine = engine()) {
            for (String query : queries) assertEquals(direct, outcome(engine, query), query);
            assertEquals(
                    "[[1], [2], [3], [4], [5], [6], [7], [8], [9]]",
                    outcome(
                            engine,
                            "SELECT \"id\" FROM \"untyped_vals\" WHERE \"payload\" IS NULL OR \"id\" > 0"
                                    + " ORDER BY \"id\""));
            assertEquals(
                    "[[1, 8]]",
                    outcome(
                            engine,
                            "SELECT COUNT(DISTINCT \"payload\") AS d, COUNT(\"payload\") AS n"
                                    + " FROM \"untyped_vals\""));
            assertEquals(
                    "[[8]]",
                    outcome(
                            engine,
                            "SELECT COUNT(*) AS n FROM \"untyped_vals\" WHERE \"id\" IN"
                                    + " (SELECT \"y\".\"id\" FROM \"untyped_vals\" AS \"y\" WHERE \"y\".\"payload\" IS NOT NULL)"));
            assertEquals(
                    "[[8]]",
                    rows(engine.execute(OssieQuery.builder()
                                    .factDataset("untyped_vals")
                                    .values("payload_count")
                                    .build()))
                            .toString());
            // JSON values that are equal can differ in text (MySQL's 1 and 1.0): such a join is refused
            assertEquals(
                    untypedType().toUpperCase(java.util.Locale.ROOT).contains("JSON") ? "ERROR" : "[[8]]",
                    outcome(
                            engine,
                            "SELECT COUNT(*) AS n FROM \"untyped_vals\" AS \"a\" JOIN \"untyped_vals\" AS \"b\""
                                    + " ON \"a\".\"payload\" = \"b\".\"payload\" AND \"a\".\"id\" = \"b\".\"id\""));
        }
    }

    /** The warehouse's text type for a direct cast of {@link #untypedType}. */
    protected String textCastType() {
        return "VARCHAR(200)";
    }

    @Test
    void decimalUnsignedComputesAsDecimal() throws Exception {
        assumeTrue(decimalUnsignedType() != null, "no DECIMAL UNSIGNED on this warehouse");
        try (OssieEngine engine = engine()) {
            assertEquals(
                    "[[1, 2.50, -8.75, 1, true], [2, 4.50, -7.75, 2, false], [3, 6.50, -6.75, 3, false],"
                            + " [4, 8.50, -5.75, 4, false], [5, null, null, null, null], [6, 12.50, -3.75, 6, false],"
                            + " [7, 14.50, -2.75, 7, false], [8, 16.50, -1.75, 8, false], [9, 18.50, -0.75, 9, false]]",
                    outcome(
                            engine,
                            "SELECT \"id\", \"du\" * 2 AS d2, \"du\" - 10 AS m, CAST(\"du\" AS INTEGER) AS i,"
                                    + " \"du\" = 1.25 AS e FROM \"untyped_vals\" ORDER BY \"id\""));
            assertEquals("[[42.00]]", outcome(engine, "SELECT SUM(\"du\") AS s FROM \"untyped_vals\""));
        }
    }

    private OssieEngine engine() throws Exception {
        return OssieEngine.builder()
                .semanticModelYaml(doc())
                .jdbcUrl(jdbcUrl())
                .credentials(user(), password())
                .build();
    }

    /** A {@code jdbc:calcite:model=} URL whose schema is built by {@code OssieSchemaFactory}. */
    private String factoryUrl() throws Exception {
        String doc = doc();
        Path yaml = Files.writeString(Files.createTempFile(modelDir, "untyped-", ".yaml"), doc);
        String credentials =
                user() == null ? "" : ",\"jdbcUser\":\"" + user() + "\",\"jdbcPassword\":\"" + password() + "\"";
        String model = "{\"version\":\"1.0\",\"defaultSchema\":\"Untyped\",\"schemas\":[{\"name\":\"Untyped\","
                + "\"type\":\"custom\",\"factory\":\"bi.saiku.ossie.sql.internal.OssieSchemaFactory\","
                + "\"operand\":{\"ossieYaml\":\"" + yaml + "\",\"jdbcUrl\":\"" + jdbcUrl() + "\"" + credentials
                + "}}]}";
        Path json = Files.writeString(Files.createTempFile(modelDir, "untyped-", ".json"), model);
        String typeSystem =
                "0.3.0.dev0".equals(new OssieYamlReader().readString(doc).getVersion())
                        ? ";typeSystem=bi.saiku.ossie.sql.internal.OssieTypeSystem#INSTANCE"
                        : "";
        return "jdbc:calcite:model=" + json + ";caseSensitive=false" + typeSystem;
    }

    /** The rows of {@code sql} through {@link OssieEngine#executeSql}, or "ERROR" when it fails. */
    private static String outcome(OssieEngine engine, String sql) {
        try {
            return rows(engine.executeSql(sql)).toString();
        } catch (Exception e) {
            return "ERROR";
        }
    }

    private String directText(String sql) throws SQLException {
        try (Connection c = DriverManager.getConnection(jdbcUrl(), user(), password())) {
            return rows(c, sql).toString();
        }
    }

    private static List<List<Object>> rows(OssieResult result) {
        List<List<Object>> rows = new ArrayList<>();
        for (Map<String, Object> r : result.getRecords())
            rows.add(new ArrayList<>(r.values().stream()
                    .map(UntypedColumnRoundTripContract::normalized)
                    .toList()));
        return rows;
    }

    private static List<List<Object>> rows(Connection c, String sql) throws SQLException {
        try (Statement st = c.createStatement();
                ResultSet rs = st.executeQuery(sql)) {
            List<List<Object>> rows = new ArrayList<>();
            int n = rs.getMetaData().getColumnCount();
            while (rs.next()) {
                List<Object> row = new ArrayList<>();
                for (int i = 1; i <= n; i++) row.add(normalized(rs.getObject(i)));
                rows.add(row);
            }
            return rows;
        }
    }

    /** Integers as long, everything else as its string, so results of different paths compare. */
    private static Object normalized(Object value) {
        if (value == null) return null;
        if (value instanceof Byte || value instanceof Short || value instanceof Integer || value instanceof Long) {
            return ((Number) value).longValue();
        }
        return value.toString();
    }
}
