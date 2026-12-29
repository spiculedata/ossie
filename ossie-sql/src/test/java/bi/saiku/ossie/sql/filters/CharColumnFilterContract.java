/*
 *   Copyright 2026 Spicule Ltd
 *   Apache License, Version 2.0.
 */
package bi.saiku.ossie.sql.filters;

import static org.junit.jupiter.api.Assertions.assertEquals;

import bi.saiku.ossie.sql.OssieEngine;
import bi.saiku.ossie.sql.OssieQuery;
import bi.saiku.ossie.sql.internal.OssieSchemaFactory;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.Properties;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Collectors;
import java.util.stream.IntStream;
import java.util.stream.Stream;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.TestInstance;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

/**
 * Filters and groups on a fixed-width {@code CHAR(8)} column, and on a {@code VARCHAR(8)} column
 * holding a value with a trailing space, give what the same predicate gives run directly on the
 * warehouse. Covered through {@link OssieEngine#execute(OssieQuery)} and through raw SQL with
 * literal values over a Calcite connection opened with {@link OssieSchemaFactory}, in the shape a
 * shelf translator writes it ({@code "t"."c" IN ('EAST', 'WEST')}). Each warehouse runs the cases
 * through a subclass.
 */
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
public abstract class CharColumnFilterContract {

    private static final String TABLE = "char_vals";

    /** {@code [id, c, v]}; v of row 3 ends with a space. */
    private static final String[][] ROWS = {
        {"1", "EAST", "EAST"}, {"2", "WEST", "WEST"}, {"3", "EAST", "EAST "}, {"4", "NORTH", "NORTH"}, {"5", null, null}
    };

    /** 25 values: an IN list Calcite plans differently from a short one. */
    private static final List<String> LONG_LIST = Stream.concat(
                    Stream.of("EAST", "WEST"), IntStream.range(0, 23).mapToObj(i -> "X" + "Y".repeat(i % 6) + i))
            .toList();

    /** Longer than the columns: Calcite widens the comparison type for it. */
    private static final String LONGER = "longer-than-8";

    private static final String CURRENT_DOC =
            """
            version: 0.3.0.dev0
            name: Ch
            datasets:
            - name: t
              source: char_vals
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
            - name: Ch
              datasets:
              - name: t
                source: char_vals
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

    protected abstract String jdbcUrl();

    /**
     * Whether an IN list of 20 or more values on the {@code CHAR} column matches as on the warehouse.
     * Known gap on Postgres: Calcite plans the list as a join with {@code VALUES} padded to the
     * column's width, which Postgres compares with the column as text, so it matches no rows.
     */
    protected boolean matchesLongInListsOnChar() {
        return true;
    }

    private boolean testsLongInList(String col) {
        return !col.equals("c") || matchesLongInListsOnChar();
    }

    /**
     * The predicate to run directly on the warehouse as the expected result of {@code predicate}.
     * The predicate itself, unless the warehouse evaluates it differently from its own rules.
     */
    protected String oracle(String predicate) {
        return predicate;
    }

    /**
     * {@code predicate} with its {@code IN (a, b, ...)} list written as the same condition on a
     * subquery, {@code IN (SELECT * FROM (VALUES (a), (b), ...))}.
     */
    protected static String inListAsSubquery(String predicate) {
        Matcher m = Pattern.compile("^(\\w+ (?:NOT )?IN) \\((.*)\\)$").matcher(predicate);
        if (!m.matches()) return predicate;
        String rows =
                Arrays.stream(m.group(2).split(", ")).map(v -> "(" + v + ")").collect(Collectors.joining(", "));
        return m.group(1) + " (SELECT * FROM (VALUES " + rows + "))";
    }

    protected String user() {
        return null;
    }

    protected String password() {
        return null;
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

    /** Shelf filters through {@link OssieEngine#execute}, against the predicate run directly. */
    @ParameterizedTest
    @ValueSource(strings = {"0.3.0.dev0", "0.2.0.dev0"})
    void shelfFiltersMatchTheWarehouse(String version) throws Exception {
        String cnt = version.equals("0.3.0.dev0") ? "t.cnt" : "cnt";
        try (OssieEngine engine = engine(version)) {
            for (String col : List.of("c", "v")) {
                assertShelf(engine, cnt, col, "EQ", "EAST", col + " = 'EAST'");
                assertShelf(engine, cnt, col, "EQ", "EAST ", col + " = 'EAST '");
                assertShelf(engine, cnt, col, "NEQ", "EAST", col + " <> 'EAST'");
                assertShelf(engine, cnt, col, "IN", List.of("EAST"), col + " IN ('EAST')");
                assertShelf(engine, cnt, col, "IN", List.of("EAST", "WEST"), col + " IN ('EAST', 'WEST')");
                assertShelf(engine, cnt, col, "IN", List.of("EAST "), col + " IN ('EAST ')");
                assertShelf(engine, cnt, col, "IN", List.of("EAST", "\u65e5"), col + " IN ('EAST')");
                assertShelf(engine, cnt, col, "IN", List.of("EAST ", LONGER), col + " IN ('EAST ', '" + LONGER + "')");
                if (testsLongInList(col)) {
                    assertShelf(engine, cnt, col, "IN", LONG_LIST, col + " IN (" + literals(LONG_LIST) + ")");
                }
                assertShelf(engine, cnt, col, "BETWEEN", List.of("EAST", "EAST"), col + " BETWEEN 'EAST' AND 'EAST'");
            }
            OssieQuery byC = OssieQuery.builder()
                    .factDataset("t")
                    .rows("t", "c")
                    .values(cnt)
                    .build();
            assertEquals(direct("SELECT c, COUNT(*) FROM " + TABLE + " GROUP BY c"), sorted(records(engine, byC)));
        }
    }

    /** Raw SQL with literal values over a factory connection, against the predicate run directly. */
    @ParameterizedTest
    @ValueSource(strings = {"0.3.0.dev0", "0.2.0.dev0"})
    void literalSqlOnFactoryConnectionMatchesTheWarehouse(String version) throws Exception {
        try (Connection calcite = factoryConnection(version)) {
            for (String col : List.of("c", "v")) {
                String ref = "\"t\".\"" + col + "\"";
                assertSql(calcite, ref + " = 'EAST'", col + " = 'EAST'");
                assertSql(calcite, ref + " = 'EAST '", col + " = 'EAST '");
                assertSql(calcite, ref + " <> 'EAST'", col + " <> 'EAST'");
                assertSql(calcite, ref + " IN ('EAST')", col + " IN ('EAST')");
                assertSql(calcite, ref + " IN ('EAST', 'WEST')", col + " IN ('EAST', 'WEST')");
                assertSql(calcite, ref + " IN ('EAST ', 'NORTH')", col + " IN ('EAST ', 'NORTH')");
                assertSql(calcite, ref + " NOT IN ('EAST', 'WEST')", col + " NOT IN ('EAST', 'WEST')");
                assertSql(calcite, ref + " IN ('EAST ', '" + LONGER + "')", col + " IN ('EAST ', '" + LONGER + "')");
                if (testsLongInList(col)) {
                    String list = literals(LONG_LIST);
                    assertSql(calcite, ref + " IN (" + list + ")", col + " IN (" + list + ")");
                    assertSql(calcite, ref + " NOT IN (" + list + ")", col + " NOT IN (" + list + ")");
                }
                assertSql(calcite, ref + " BETWEEN 'EAST' AND 'EAST'", col + " BETWEEN 'EAST' AND 'EAST'");
                assertSql(calcite, ref + " BETWEEN 'A' AND 'F'", col + " BETWEEN 'A' AND 'F'");
            }
            assertEquals(
                    direct("SELECT c, COUNT(*) FROM " + TABLE + " GROUP BY c"),
                    sorted(rows(
                            calcite,
                            "SELECT \"t\".\"c\" AS \"t.c\", COUNT(*) AS \"cnt\" FROM \"t\" GROUP BY \"t\".\"c\"")));
            assertEquals(
                    direct("SELECT c, COUNT(*) FROM " + TABLE + " WHERE " + oracle("c IN ('EAST', 'WEST')")
                            + " GROUP BY c"),
                    sorted(rows(
                            calcite,
                            "SELECT \"t\".\"c\" AS \"t.c\", COUNT(*) AS \"cnt\" FROM \"t\""
                                    + " WHERE \"t\".\"c\" IN ('EAST', 'WEST') GROUP BY \"t\".\"c\"")));
        }
    }

    private void assertShelf(OssieEngine engine, String cnt, String col, String op, Object value, String predicate)
            throws Exception {
        OssieQuery.Builder q = OssieQuery.builder().factDataset("t").values(cnt);
        q = value instanceof List<?> list
                ? q.filter("t", col, op, list.stream().map(String::valueOf).toList())
                : q.filter("t", col, op, (String) value);
        List<String> got = records(engine, q.build());
        assertEquals(
                direct("SELECT COUNT(*) FROM " + TABLE + " WHERE " + oracle(predicate)),
                got,
                col + " " + op + " " + value);
    }

    private void assertSql(Connection calcite, String predicate, String directPredicate) throws SQLException {
        String sql = "SELECT COUNT(*) AS \"cnt\" FROM \"t\" WHERE " + predicate;
        assertEquals(
                direct("SELECT COUNT(*) FROM " + TABLE + " WHERE " + oracle(directPredicate)), rows(calcite, sql), sql);
    }

    private OssieEngine engine(String version) throws Exception {
        return OssieEngine.builder()
                .semanticModelYaml(version.equals("0.3.0.dev0") ? CURRENT_DOC : LEGACY_DOC)
                .jdbcUrl(jdbcUrl())
                .credentials(user(), password())
                .build();
    }

    private Connection factoryConnection(String version) throws SQLException {
        Map<String, String> operand = new java.util.LinkedHashMap<>();
        operand.put(OssieSchemaFactory.OP_OSSIE_YAML_INLINE, version.equals("0.3.0.dev0") ? CURRENT_DOC : LEGACY_DOC);
        operand.put(OssieSchemaFactory.OP_JDBC_URL, jdbcUrl());
        if (user() != null) operand.put(OssieSchemaFactory.OP_JDBC_USER, user());
        if (password() != null) operand.put(OssieSchemaFactory.OP_JDBC_PASSWORD, password());
        String operandJson = operand.entrySet().stream()
                .map(e -> json(e.getKey()) + ":" + json(e.getValue()))
                .collect(Collectors.joining(","));
        Properties props = OssieSchemaFactory.connectionProperties(version);
        props.setProperty(
                "model",
                "inline:{\"version\":\"1.0\",\"defaultSchema\":\"Ch\",\"schemas\":[{\"name\":\"Ch\",\"type\":\"custom\","
                        + "\"factory\":\"" + OssieSchemaFactory.class.getName() + "\",\"operand\":{" + operandJson
                        + "}}]}");
        props.setProperty("caseSensitive", "false");
        return DriverManager.getConnection("jdbc:calcite:", props);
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
            rows.add(r.values().stream().map(CharColumnFilterContract::cell).collect(Collectors.joining("|")));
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

    private static String literals(List<String> values) {
        return values.stream().map(CharColumnFilterContract::literal).collect(Collectors.joining(", "));
    }

    private static String literal(String value) {
        return value == null ? "NULL" : "'" + value.replace("'", "''") + "'";
    }

    private static String json(String s) {
        return "\"" + s.replace("\\", "\\\\").replace("\"", "\\\"").replace("\n", "\\n") + "\"";
    }
}
