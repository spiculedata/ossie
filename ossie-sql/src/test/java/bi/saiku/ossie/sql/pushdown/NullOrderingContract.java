/*
 *   Copyright 2026 Spicule Ltd
 *   Apache License, Version 2.0.
 */
package bi.saiku.ossie.sql.pushdown;

import static org.junit.jupiter.api.Assertions.assertAll;
import static org.junit.jupiter.api.Assertions.assertEquals;

import bi.saiku.ossie.OssieYamlReader;
import bi.saiku.ossie.sql.OssieEngine;
import bi.saiku.ossie.sql.OssieQuery;
import bi.saiku.ossie.sql.OssieResult;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.sql.Types;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.TestInstance;
import org.junit.jupiter.api.function.Executable;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

/**
 * NULLs sort the same way on every warehouse and for documents of every version: last for {@code
 * ASC} and first for {@code DESC} unless the query says {@code NULLS FIRST} or {@code NULLS LAST}
 * (core-spec/expression_language.md, "Window ORDER BY NULL Placement"; Calcite's {@code
 * defaultNullCollation=HIGH}), and an explicit {@code NULLS FIRST}/{@code NULLS LAST} is always
 * honoured. Each order runs through raw SQL ({@link OssieEngine#executeSql}, and an {@code
 * OssieSchemaFactory} connection) as a plain sort, a top-N ({@code LIMIT}), a sort of a grouped
 * expression and a window {@code ORDER BY}, and through a shelf query's sort, with and without a
 * limit.
 */
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
public abstract class NullOrderingContract {

    /** {@code k} of row id = index + 1. */
    private static final List<String> KEYS = Arrays.asList("b", "a", null, "c");

    /** {@code [ORDER BY suffix, row ids in the expected order]}. */
    private static final Object[][] ORDERS = {
        {"ASC", List.of(2, 1, 4, 3)},
        {"ASC NULLS FIRST", List.of(3, 2, 1, 4)},
        {"ASC NULLS LAST", List.of(2, 1, 4, 3)},
        {"DESC", List.of(3, 4, 1, 2)},
        {"DESC NULLS FIRST", List.of(3, 4, 1, 2)},
        {"DESC NULLS LAST", List.of(4, 1, 2, 3)},
    };

    private static final int TOP_N = 2;

    private static final String CURRENT_DOC =
            """
            version: 0.3.0.dev0
            name: Nulls
            datasets:
            - name: null_order
              source: null_order
              primary_key: [id]
              fields:
              - {name: id, expression: {sql: "id"}}
              - {name: k, expression: {sql: "k"}}
            """;

    private static final String LEGACY_DOC =
            """
            version: 0.2.0.dev0
            semantic_model:
            - name: Nulls
              datasets:
              - name: null_order
                source: null_order
                primary_key: [id]
                fields:
                - name: id
                  expression: {dialects: [{dialect: ANSI_SQL, expression: id}]}
                - name: k
                  expression: {dialects: [{dialect: ANSI_SQL, expression: k}]}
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

    @BeforeAll
    void seed() throws SQLException {
        try (Connection c = DriverManager.getConnection(jdbcUrl(), user(), password())) {
            try (Statement st = c.createStatement()) {
                st.execute("DROP TABLE IF EXISTS null_order");
                st.execute("CREATE TABLE null_order (id INT, k VARCHAR(8))");
            }
            try (PreparedStatement ps = c.prepareStatement("INSERT INTO null_order VALUES (?, ?)")) {
                for (int i = 0; i < KEYS.size(); i++) {
                    ps.setInt(1, i + 1);
                    if (KEYS.get(i) == null) ps.setNull(2, Types.VARCHAR);
                    else ps.setString(2, KEYS.get(i));
                    ps.executeUpdate();
                }
            }
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {"0.3.0.dev0", "0.2.0.dev0"})
    void rawSqlSortsPlaceNullsLikeCalcite(String version) throws Exception {
        String doc = doc(version);
        try (OssieEngine engine = engine(doc);
                Connection factory = DriverManager.getConnection(factoryUrl(doc))) {
            List<Executable> checks = new ArrayList<>();
            for (Object[] order : ORDERS) {
                String suffix = (String) order[0];
                List<Integer> expected = ints((List<?>) order[1]);
                String sql = "SELECT \"id\" FROM \"null_order\" ORDER BY \"k\" " + suffix;
                checks.add(() -> assertEquals(expected, ints(column(engine.executeSql(sql))), "executeSql " + sql));
                checks.add(() -> assertEquals(expected, ints(column(factory, sql)), "OssieSchemaFactory " + sql));

                List<Integer> topRows = expected.subList(0, TOP_N);
                String top = sql + " LIMIT " + TOP_N;
                checks.add(() -> assertEquals(topRows, ints(column(engine.executeSql(top))), "executeSql " + top));
                checks.add(() -> assertEquals(topRows, ints(column(factory, top)), "OssieSchemaFactory " + top));

                List<Object> groups = upperKeys(expected);
                String grouped = "SELECT UPPER(\"k\") FROM \"null_order\" GROUP BY UPPER(\"k\") ORDER BY 1 " + suffix;
                checks.add(
                        () -> assertGrouped(groups, () -> column(engine.executeSql(grouped)), "executeSql " + grouped));
                checks.add(
                        () -> assertGrouped(groups, () -> column(factory, grouped), "OssieSchemaFactory " + grouped));

                List<Long> numbers = rowNumbers(expected);
                String window =
                        "SELECT ROW_NUMBER() OVER (ORDER BY \"k\" " + suffix + ") FROM \"null_order\" ORDER BY \"id\"";
                checks.add(
                        () -> assertEquals(numbers, longs(column(engine.executeSql(window))), "executeSql " + window));
                checks.add(() -> assertEquals(numbers, longs(column(factory, window)), "OssieSchemaFactory " + window));
            }
            assertAll(checks);
        }
    }

    /**
     * Whether the warehouse may reject the NULL placement key Calcite adds to a sort of a grouped
     * expression (MySQL's {@code only_full_group_by}). Such a query must still fail rather than
     * return rows in another order.
     */
    protected boolean mayRejectGroupedNullKeys() {
        return false;
    }

    private void assertGrouped(List<Object> expected, Rows rows, String message) throws Exception {
        List<Object> actual;
        try {
            actual = rows.get();
        } catch (SQLException e) {
            if (mayRejectGroupedNullKeys()) return;
            throw e;
        }
        assertEquals(expected, actual, message);
    }

    @FunctionalInterface
    private interface Rows {
        List<Object> get() throws Exception;
    }

    @ParameterizedTest
    @ValueSource(strings = {"0.3.0.dev0", "0.2.0.dev0"})
    void shelfSortsPlaceNullsLikeCalcite(String version) throws Exception {
        try (OssieEngine engine = engine(doc(version))) {
            List<Executable> checks = new ArrayList<>();
            for (Object[] order : ORDERS) {
                String suffix = (String) order[0];
                if (suffix.contains("NULLS")) continue; // a shelf sort names a direction only
                List<String> expected = keys(ints((List<?>) order[1]));
                checks.add(() -> assertEquals(expected, shelfKeys(engine, suffix, null), "shelf " + suffix));
                checks.add(() -> assertEquals(
                        expected.subList(0, TOP_N), shelfKeys(engine, suffix, TOP_N), "shelf top-N " + suffix));
            }
            assertAll(checks);
        }
    }

    private static List<String> shelfKeys(OssieEngine engine, String direction, Integer limit) throws Exception {
        OssieQuery.Builder query = OssieQuery.builder()
                .factDataset("null_order")
                .rows("null_order", "k")
                .sortByField("null_order", "k", direction);
        if (limit != null) query.limit(limit);
        OssieResult result = engine.execute(query.build());
        List<String> keys = new ArrayList<>();
        for (Map<String, Object> r : result.getRecords()) keys.add((String) r.get("null_order.k"));
        return keys;
    }

    private static String doc(String version) {
        return version.equals("0.3.0.dev0") ? CURRENT_DOC : LEGACY_DOC;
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
        Path yaml = Files.writeString(Files.createTempFile(modelDir, "nulls-", ".yaml"), doc);
        String credentials =
                user() == null ? "" : ",\"jdbcUser\":\"" + user() + "\",\"jdbcPassword\":\"" + password() + "\"";
        String model = "{\"version\":\"1.0\",\"defaultSchema\":\"Nulls\",\"schemas\":[{\"name\":\"Nulls\","
                + "\"type\":\"custom\",\"factory\":\"bi.saiku.ossie.sql.internal.OssieSchemaFactory\","
                + "\"operand\":{\"ossieYaml\":\"" + yaml + "\",\"jdbcUrl\":\"" + jdbcUrl() + "\"" + credentials
                + "}}]}";
        Path json = Files.writeString(Files.createTempFile(modelDir, "nulls-", ".json"), model);
        // 0.3 documents need the Ossie type system on the connection, as OssieEngine sets it
        String typeSystem =
                "0.3.0.dev0".equals(new OssieYamlReader().readString(doc).getVersion())
                        ? ";typeSystem=bi.saiku.ossie.sql.internal.OssieTypeSystem#INSTANCE"
                        : "";
        return "jdbc:calcite:model=" + json + ";caseSensitive=false" + typeSystem;
    }

    private static List<String> keys(List<Integer> ids) {
        return ids.stream().map(id -> KEYS.get(id - 1)).toList();
    }

    /** Distinct upper-cased keys in the order of {@code ids} (every key is distinct). */
    private static List<Object> upperKeys(List<Integer> ids) {
        return keys(ids).stream()
                .map(k -> (Object) (k == null ? null : k.toUpperCase()))
                .toList();
    }

    /** {@code ROW_NUMBER()} of each row, by id, when rows are numbered in the order of {@code ids}. */
    private static List<Long> rowNumbers(List<Integer> ids) {
        Long[] numbers = new Long[KEYS.size()];
        for (int i = 0; i < ids.size(); i++) numbers[ids.get(i) - 1] = (long) (i + 1);
        return List.of(numbers);
    }

    private static List<Integer> ints(List<?> values) {
        return values.stream().map(v -> ((Number) v).intValue()).toList();
    }

    private static List<Long> longs(List<?> values) {
        return values.stream().map(v -> ((Number) v).longValue()).toList();
    }

    private static List<Object> column(OssieResult result) {
        List<Object> values = new ArrayList<>();
        for (Map<String, Object> r : result.getRecords())
            values.add(r.values().iterator().next());
        return values;
    }

    private static List<Object> column(Connection c, String sql) throws SQLException {
        try (Statement st = c.createStatement();
                ResultSet rs = st.executeQuery(sql)) {
            List<Object> values = new ArrayList<>();
            while (rs.next()) values.add(rs.getObject(1));
            return values;
        }
    }
}
