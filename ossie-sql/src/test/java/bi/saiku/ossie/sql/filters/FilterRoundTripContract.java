/*
 *   Copyright 2026 Spicule Ltd
 *   Apache License, Version 2.0.
 */
package bi.saiku.ossie.sql.filters;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import bi.saiku.ossie.sql.OssieEngine;
import bi.saiku.ossie.sql.OssieQuery;
import bi.saiku.ossie.sql.OssieResult;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.stream.IntStream;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestInstance;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

/**
 * Shelf filter values must reach the warehouse unchanged: a filter on a value matches exactly the
 * rows that store that value, whatever characters it contains, and a comparison follows the type
 * of the column it is applied to. Each warehouse runs the same cases through a subclass; the
 * subclass provides the JDBC URL and the warehouse's DDL.
 */
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
public abstract class FilterRoundTripContract {

    /** Text values stored one per row in {@code filter_vals.v}; row id = index + 1. */
    static final List<String> TEXT_VALUES = List.of(
            "plain",
            "O'Brien",
            "''",
            "back\\slash",
            "\\'",
            "a\\'b",
            "ends with \\",
            "\\\\'",
            "nul\u0000char",
            "caf\u00e9",
            "\u65e5\u672c\u8a9e",
            "smile \uD83D\uDE00",
            "100%",
            "a_b",
            "%",
            "_",
            "007",
            "7",
            "-- not a comment",
            "x; y",
            "0123456789");

    /** {@code [id, n, amt, d, flag, ts, t]} for the typed rows. */
    private static final String[][] TYPED_ROWS = {
        {"1", "1", "10.50", "2024-01-31", "TRUE", "2024-01-31 10:00:00", "10:00:00"},
        {"2", "2", "100.00", "2024-02-29", "FALSE", "2024-02-29 23:59:59", "23:59:59"},
        {"3", "3", "100.50", "2024-03-01", "TRUE", "2024-03-01 00:00:00", "00:00:00"},
        {"4", "4", "-1.00", "2023-12-31", "FALSE", "2023-12-31 12:30:00", "12:30:00"},
    };

    /** Most values with characters outside ISO-8859-1 an IN filter may bind as parameters. */
    private static final int MAX_BOUND_IN_VALUES = 500;

    /** Stack size for queries with very long IN lists: small, like many server worker threads. */
    private static final long SMALL_STACK = 512 * 1024;

    private static final String NO_MATCH = "no such value";

    private static final String CURRENT_DOC =
            """
            version: 0.3.0.dev0
            name: Filters
            datasets:
            - name: filter_vals
              source: filter_vals
              primary_key: [id]
              fields:
              - {name: id, expression: {sql: "id"}}
              - {name: v, expression: {sql: "v"}}
              metrics:
              - {name: row_count, expression: {sql: "COUNT(id)"}}
            - name: typed_vals
              source: typed_vals
              primary_key: [id]
              fields:
              - {name: id, expression: {sql: "id"}}
              - {name: n, expression: {sql: "n"}}
              - {name: amt, expression: {sql: "amt"}}
              - {name: d, expression: {sql: "d"}}
              - {name: flag, expression: {sql: "flag"}}
              - {name: ts, expression: {sql: "ts"}}
              - {name: t, expression: {sql: "t"}}
            """;

    private static final String LEGACY_DOC =
            """
            version: 0.2.0.dev0
            semantic_model:
            - name: Filters
              datasets:
              - name: filter_vals
                source: filter_vals
                primary_key: [id]
                fields:
                - name: id
                  expression:
                    dialects:
                    - {dialect: ANSI_SQL, expression: id}
                - name: v
                  expression:
                    dialects:
                    - {dialect: ANSI_SQL, expression: v}
              - name: typed_vals
                source: typed_vals
                primary_key: [id]
                fields:
                - name: id
                  expression:
                    dialects:
                    - {dialect: ANSI_SQL, expression: id}
                - name: n
                  expression:
                    dialects:
                    - {dialect: ANSI_SQL, expression: n}
                - name: amt
                  expression:
                    dialects:
                    - {dialect: ANSI_SQL, expression: amt}
                - name: d
                  expression:
                    dialects:
                    - {dialect: ANSI_SQL, expression: d}
                - name: flag
                  expression:
                    dialects:
                    - {dialect: ANSI_SQL, expression: flag}
                - name: ts
                  expression:
                    dialects:
                    - {dialect: ANSI_SQL, expression: ts}
                - name: t
                  expression:
                    dialects:
                    - {dialect: ANSI_SQL, expression: t}
              metrics:
              - name: row_count
                expression:
                  dialects:
                  - {dialect: ANSI_SQL, expression: COUNT(filter_vals.id)}
            """;

    /** JDBC URL of the warehouse under test. */
    protected abstract String jdbcUrl();

    protected String user() {
        return null;
    }

    protected String password() {
        return null;
    }

    /** Column type for the text column; must compare exactly (case, accents, padding). */
    protected String textColumnType() {
        return "VARCHAR(64)";
    }

    /** Column type for date-time values without a time zone. */
    protected String timestampColumnType() {
        return "TIMESTAMP";
    }

    /** Whether the warehouse's SQL parser accepts U+0000 inside a string literal (DuckDB does not). */
    protected boolean parsesNulInStringLiterals() {
        return storesNulCharacters();
    }

    /** Whether the warehouse can store U+0000 in a text column (Postgres cannot). */
    protected boolean storesNulCharacters() {
        return true;
    }

    @BeforeAll
    void seed() throws SQLException {
        try (Connection c = DriverManager.getConnection(jdbcUrl(), user(), password())) {
            try (Statement st = c.createStatement()) {
                st.execute("DROP TABLE IF EXISTS filter_vals");
                st.execute("DROP TABLE IF EXISTS typed_vals");
                st.execute("CREATE TABLE filter_vals (id INT, v " + textColumnType() + ")");
                st.execute("CREATE TABLE typed_vals (id INT, n INT, amt DECIMAL(10,2), d DATE, flag BOOLEAN, ts "
                        + timestampColumnType() + ", t TIME)");
            }
            try (PreparedStatement ps = c.prepareStatement("INSERT INTO filter_vals VALUES (?, ?)")) {
                for (String v : storedValues()) {
                    ps.setInt(1, TEXT_VALUES.indexOf(v) + 1);
                    ps.setString(2, v);
                    ps.executeUpdate();
                }
            }
            try (Statement st = c.createStatement()) {
                for (String[] r : TYPED_ROWS) {
                    st.execute("INSERT INTO typed_vals VALUES (" + r[0] + ", " + r[1] + ", " + r[2] + ", DATE '" + r[3]
                            + "', " + r[4] + ", TIMESTAMP '" + r[5] + "', TIME '" + r[6] + "')");
                }
            }
        }
    }

    private List<String> storedValues() {
        return TEXT_VALUES.stream()
                .filter(v -> storesNulCharacters() || v.indexOf('\u0000') < 0)
                .toList();
    }

    @ParameterizedTest
    @ValueSource(strings = {"0.3.0.dev0", "0.2.0.dev0"})
    void filterValuesRoundTripExactly(String version) throws Exception {
        try (OssieEngine engine = engine(version)) {
            for (String v : storedValues()) {
                int id = TEXT_VALUES.indexOf(v) + 1;
                assertEquals(List.of(id), ids(engine, filterVals().filter("filter_vals", "v", "EQ", v)), describe(v));
            }
            List<String> all = new ArrayList<>(storedValues());
            all.add(NO_MATCH);
            List<Integer> allIds = storedValues().stream()
                    .map(v -> TEXT_VALUES.indexOf(v) + 1)
                    .sorted()
                    .toList();
            assertEquals(allIds, ids(engine, filterVals().filter("filter_vals", "v", "IN", all)));
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {"0.3.0.dev0", "0.2.0.dev0"})
    void notEqualFiltersExcludeOnlyTheSameValue(String version) throws Exception {
        try (OssieEngine engine = engine(version)) {
            for (String v : List.of("a\\'b", "ends with \\", "smile \uD83D\uDE00", "007")) {
                List<Integer> expected = storedValues().stream()
                        .filter(stored -> !stored.equals(v))
                        .map(stored -> TEXT_VALUES.indexOf(stored) + 1)
                        .sorted()
                        .toList();
                assertEquals(expected, ids(engine, filterVals().filter("filter_vals", "v", "NEQ", v)), describe(v));
            }
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {"0.3.0.dev0", "0.2.0.dev0"})
    void filterValuesNotStoredMatchNothing(String version) throws Exception {
        try (OssieEngine engine = engine(version)) {
            for (String v : List.of(NO_MATCH, "0123456789X", "plai", "\\", "'", "o'brien", "Plain")) {
                assertEquals(List.of(), ids(engine, filterVals().filter("filter_vals", "v", "EQ", v)), describe(v));
            }
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {"0.3.0.dev0", "0.2.0.dev0"})
    void numericLookingTextMatchesOnlyTheSameText(String version) throws Exception {
        try (OssieEngine engine = engine(version)) {
            assertEquals(List.of(17), ids(engine, filterVals().filter("filter_vals", "v", "EQ", "007")));
            assertEquals(List.of(18), ids(engine, filterVals().filter("filter_vals", "v", "EQ", "7")));
            assertEquals(
                    List.of(17, 18), ids(engine, filterVals().filter("filter_vals", "v", "IN", List.of("7", "007"))));
            String metric = version.equals("0.3.0.dev0") ? "filter_vals.row_count" : "row_count";
            OssieResult count = engine.execute(OssieQuery.builder()
                    .factDataset("filter_vals")
                    .values(metric)
                    .filter("filter_vals", "v", "EQ", "007")
                    .build());
            assertEquals("1", String.valueOf(count.getRecords().get(0).get(metric)));
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {"0.3.0.dev0", "0.2.0.dev0"})
    void comparisonsFollowTheColumnType(String version) throws Exception {
        try (OssieEngine engine = engine(version)) {
            assertEquals(List.of(3), typedIds(engine, "n", "EQ", "3"));
            assertEquals(List.of(1, 2), typedIds(engine, "n", "LT", "3"));
            assertEquals(List.of(1, 2), typedIds(engine, "n", "LT", "2.5"));
            assertEquals(List.of(3, 4), typedIds(engine, "n", "GTE", "3"));
            assertEquals(List.of(2, 3, 4), typedIds(engine, "n", "BETWEEN", "2", "4"));
            assertEquals(List.of(1, 4), typedIds(engine, "n", "IN", "1", "4"));
            assertEquals(List.of(2), typedIds(engine, "amt", "EQ", "100"));
            assertEquals(List.of(1, 2, 4), typedIds(engine, "amt", "LT", "100.5"));
            assertEquals(List.of(4), typedIds(engine, "amt", "LTE", "-1"));
            assertEquals(List.of(1, 2, 3), typedIds(engine, "amt", "BETWEEN", "10.5", "100.50"));
            assertEquals(List.of(2, 3), typedIds(engine, "amt", "IN", "100", "100.5"));
            assertEquals(List.of(1), typedIds(engine, "d", "EQ", "2024-01-31"));
            assertEquals(List.of(1, 4), typedIds(engine, "d", "LT", "2024-02-01"));
            assertEquals(List.of(1, 2), typedIds(engine, "d", "BETWEEN", "2024-01-01", "2024-02-29"));
            assertEquals(List.of(2, 4), typedIds(engine, "d", "IN", "2024-02-29", "2023-12-31"));
            assertEquals(List.of(1, 3), typedIds(engine, "flag", "EQ", "true"));
            assertEquals(List.of(1, 3), typedIds(engine, "flag", "EQ", "TRUE"));
            assertEquals(List.of(1, 3), typedIds(engine, "flag", "EQ", "1"));
            assertEquals(List.of(2, 4), typedIds(engine, "flag", "EQ", "false"));
            assertEquals(List.of(2, 4), typedIds(engine, "flag", "EQ", "0"));
            assertEquals(List.of(1), typedIds(engine, "ts", "EQ", "2024-01-31 10:00:00"));
            assertEquals(List.of(1, 4), typedIds(engine, "ts", "LT", "2024-02-01"));
            assertEquals(
                    List.of(1, 2), typedIds(engine, "ts", "BETWEEN", "2024-01-31T00:00:00", "2024-02-29 23:59:59"));
            assertEquals(List.of(3, 4), typedIds(engine, "ts", "IN", "2024-03-01 00:00", "2023-12-31 12:30:00"));
            assertEquals(List.of(1), typedIds(engine, "ts", "EQ", "2024-01-31 10:00:00.000"));
            assertEquals(List.of(1), typedIds(engine, "t", "EQ", "10:00:00"));
            assertEquals(List.of(1), typedIds(engine, "t", "EQ", "10:00"));
            assertEquals(List.of(1), typedIds(engine, "t", "EQ", "10:00:00.000"));
            assertEquals(List.of(1, 3), typedIds(engine, "t", "LT", "12:00:00"));
            assertEquals(List.of(1, 4), typedIds(engine, "t", "BETWEEN", "09:00:00", "12:30:00"));
            assertEquals(List.of(2, 3), typedIds(engine, "t", "IN", "23:59:59", "00:00:00"));
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {"0.3.0.dev0", "0.2.0.dev0"})
    void valuesThatDoNotFitTheColumnTypeAreRejected(String version) throws Exception {
        String[][] cases = {
            {"n", "1 OR 1=1"},
            {"n", "1e5"},
            {"n", " 1"},
            {"n", "abc"},
            {"n", "1;"},
            {"amt", "1,5"},
            {"amt", "NaN"},
            {"d", "2024-02-30"},
            {"d", "2024/01/31"},
            {"d", "2024-01-31' OR '1'='1"},
            {"d", "2024-1-31"},
            {"ts", "yesterday"},
            {"ts", "2024-01-31 10:00:00' OR '1'='1"},
            {"flag", "yes"},
            {"flag", "t"},
            {"flag", "TRUE' OR '1'='1"},
            {"t", "25:00:00"},
            {"t", "10:00:00.0001"},
            {"ts", "2024-01-31 10:00:00.1234"},
        };
        try (OssieEngine engine = engine(version)) {
            for (String[] c : cases) {
                assertThrows(
                        IllegalArgumentException.class, () -> typedIds(engine, c[0], "EQ", c[1]), c[0] + " " + c[1]);
            }
            assertThrows(IllegalArgumentException.class, () -> typedIds(engine, "n", "IN", "1", "x"));
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {"0.3.0.dev0", "0.2.0.dev0"})
    void veryLongInListsMatchExactly(String version) throws Exception {
        List<String> text = new ArrayList<>(
                IntStream.range(0, 1500).mapToObj(i -> "missing \\' " + i).toList());
        text.add("a\\'b");
        text.add("007");
        List<String> numbers = new ArrayList<>(IntStream.range(0, 1500)
                .mapToObj(i -> String.valueOf(100_000 + i))
                .toList());
        numbers.add("1");
        numbers.add("4");
        try (OssieEngine engine = engine(version)) {
            assertEquals(List.of(6, 17), ids(engine, filterVals().filter("filter_vals", "v", "IN", text)));
            assertEquals(List.of(1, 4), typedIds(engine, "n", "IN", numbers.toArray(String[]::new)));
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {"0.3.0.dev0", "0.2.0.dev0"})
    void inListsOutsideLatin1AreBoundUpToALimit(String version) throws Exception {
        List<String> some = new ArrayList<>(IntStream.range(0, 300)
                .mapToObj(i -> "missing \uD83D\uDE00 " + i)
                .toList());
        some.add("smile \uD83D\uDE00");
        some.add("\u65e5\u672c\u8a9e");
        some.add("007");
        List<String> tooMany = new ArrayList<>(IntStream.range(0, MAX_BOUND_IN_VALUES + 1)
                .mapToObj(i -> "missing \u65e5 " + i)
                .toList());
        try (OssieEngine engine = engine(version)) {
            assertEquals(List.of(11, 12, 17), ids(engine, filterVals().filter("filter_vals", "v", "IN", some)));
            IllegalArgumentException e = assertThrows(
                    IllegalArgumentException.class,
                    () -> ids(engine, filterVals().filter("filter_vals", "v", "IN", tooMany)));
            assertTrue(e.getMessage().contains(String.valueOf(MAX_BOUND_IN_VALUES)), e.getMessage());
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {"0.3.0.dev0", "0.2.0.dev0"})
    void mixedInListsMatchExactlyOnASmallStack(String version) throws Exception {
        List<String> some = mixedList(100, 3000);
        List<String> most = mixedList(MAX_BOUND_IN_VALUES, 3000);
        List<Integer> expected = List.of(6, 11, 12, 17);
        try (OssieEngine engine = engine(version)) {
            assertEquals(
                    expected, onSmallStack(() -> ids(engine, filterVals().filter("filter_vals", "v", "IN", some))));
            assertEquals(
                    expected, onSmallStack(() -> ids(engine, filterVals().filter("filter_vals", "v", "IN", most))));
        }
    }

    @Test
    void inListsWithNullValuesAreRejected() {
        IllegalArgumentException e = assertThrows(IllegalArgumentException.class, () -> filterVals()
                .filter("filter_vals", "v", "IN", java.util.Arrays.asList(null, "plain")));
        assertTrue(e.getMessage().contains("IS_NULL"), e.getMessage());
    }

    /** {@code nonLatin1} values outside ISO-8859-1 and {@code latin1} inside it, four of them stored. */
    private static List<String> mixedList(int nonLatin1, int latin1) {
        List<String> values = new ArrayList<>();
        for (int i = 0; i < nonLatin1 - 2; i++) values.add("missing \u4e2d " + i);
        for (int i = 0; i < latin1 - 2; i++) values.add("missing \\' " + i);
        values.addAll(List.of("smile \uD83D\uDE00", "\u65e5\u672c\u8a9e", "a\\'b", "007"));
        return values;
    }

    private interface Query<T> {
        T run() throws Exception;
    }

    /** Runs {@code query} on a thread with {@link #SMALL_STACK} bytes of stack. */
    private static <T> T onSmallStack(Query<T> query) throws Exception {
        List<T> result = new ArrayList<>();
        List<Throwable> failure = new ArrayList<>();
        Thread thread = new Thread(
                null,
                () -> {
                    try {
                        result.add(query.run());
                    } catch (Throwable t) {
                        failure.add(t);
                    }
                },
                "small-stack-query",
                SMALL_STACK);
        thread.start();
        thread.join();
        if (!failure.isEmpty() && failure.get(0) instanceof Exception e) throw e;
        if (!failure.isEmpty()) throw new AssertionError(failure.get(0));
        return result.get(0);
    }

    @ParameterizedTest
    @ValueSource(strings = {"0.3.0.dev0", "0.2.0.dev0"})
    void longInListsMatchExactly(String version) throws Exception {
        List<String> values = new ArrayList<>(
                IntStream.range(0, 30).mapToObj(i -> "missing " + i).toList());
        values.add("a\\'b");
        values.add("007");
        try (OssieEngine engine = engine(version)) {
            assertEquals(List.of(6, 17), ids(engine, filterVals().filter("filter_vals", "v", "IN", values)));
        }
    }

    /**
     * Raw SQL through {@link OssieEngine#executeSql}: a string literal written in Calcite's syntax
     * (quotes doubled) must reach the warehouse with the same value. Calcite reads string literals
     * as ISO-8859-1, so values outside it are left to the bound-parameter path above.
     * DuckDB's parser cannot read U+0000 inside a string literal, so that value is skipped there.
     */
    @ParameterizedTest
    @ValueSource(strings = {"0.3.0.dev0", "0.2.0.dev0"})
    void rawSqlStringLiteralsRoundTripExactly(String version) throws Exception {
        try (OssieEngine engine = engine(version)) {
            for (String v : storedValues()) {
                if (!v.chars().allMatch(ch -> ch <= 0xFF)) continue;
                if (!parsesNulInStringLiterals() && v.indexOf('\u0000') >= 0) continue;
                String literal = "'" + v.replace("'", "''") + "'";
                OssieResult r = engine.executeSql(
                        "SELECT \"id\" FROM \"filter_vals\" WHERE \"v\" = " + literal + " ORDER BY \"id\"");
                assertEquals(List.of(TEXT_VALUES.indexOf(v) + 1), column(r, "id"), describe(v));
            }
        }
    }

    private OssieEngine engine(String version) throws Exception {
        String doc = version.equals("0.3.0.dev0") ? CURRENT_DOC : LEGACY_DOC;
        return OssieEngine.builder()
                .semanticModelYaml(doc)
                .jdbcUrl(jdbcUrl())
                .credentials(user(), password())
                .build();
    }

    private static OssieQuery.Builder filterVals() {
        return OssieQuery.builder()
                .factDataset("filter_vals")
                .rows("filter_vals", "id")
                .sortByField("filter_vals", "id", "ASC");
    }

    private static List<Integer> typedIds(OssieEngine engine, String field, String op, String... values)
            throws SQLException {
        OssieQuery.Builder q = OssieQuery.builder()
                .factDataset("typed_vals")
                .rows("typed_vals", "id")
                .sortByField("typed_vals", "id", "ASC");
        q = values.length == 1 && !op.equals("IN")
                ? q.filter("typed_vals", field, op, values[0])
                : q.filter("typed_vals", field, op, List.of(values));
        return column(engine.execute(q.build()), "typed_vals.id");
    }

    private static List<Integer> ids(OssieEngine engine, OssieQuery.Builder query) throws SQLException {
        return column(engine.execute(query.build()), "filter_vals.id");
    }

    private static List<Integer> column(OssieResult result, String key) {
        List<Integer> ids = new ArrayList<>();
        for (Map<String, Object> row : result.getRecords()) ids.add(((Number) row.get(key)).intValue());
        return ids;
    }

    private static String describe(String v) {
        StringBuilder sb = new StringBuilder("filter value [");
        v.codePoints().forEach(cp -> {
            if (cp < 0x20 || cp > 0x7E) sb.append(String.format("\\u%04X", cp));
            else sb.appendCodePoint(cp);
        });
        return sb.append(']').toString();
    }
}
