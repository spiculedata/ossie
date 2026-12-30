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
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestInstance;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

/**
 * A {@code LIKE} without an {@code ESCAPE} clause has no escape character: {@code %} and {@code _}
 * are the only special characters, and a backslash in the pattern matches a backslash (Calcite's
 * semantics, and core-spec/expression_language.md, "Pattern Matching"). MySQL, PostgreSQL and H2
 * read a backslash as an escape by default, so the pushed-down pattern must say there is none. Each
 * case runs through raw SQL ({@link OssieEngine#executeSql}, and an {@code OssieSchemaFactory}
 * connection) and through a computed field, and must match the same rows on every warehouse.
 */
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
public abstract class LikeRoundTripContract {

    /** Stored one per row in {@code like_vals.v}; row id = index + 1. */
    private static final List<String> VALUES = List.of(
            "a_b",
            "a\\b",
            "axb",
            "a\\_b",
            "a\\xb",
            "100%",
            "100\\%",
            "C:\\Users\\x",
            "C:Users\\x",
            "a!b",
            "a!_b",
            "50!%");

    /** {@code [pattern, ids it matches]}: the pattern as written in SQL text (quotes not doubled). */
    private static final Object[][] CASES = {
        {"a\\_b", List.of(4, 5)},
        {"a\\b", List.of(2)},
        {"a_b", List.of(1, 2, 3, 10)},
        {"100\\%", List.of(7)},
        {"C:\\Users\\%", List.of(8)},
        {"%\\%", List.of(2, 4, 5, 7, 8, 9)},
        {"a%b", List.of(1, 2, 3, 4, 5, 10, 11)},
        // '!' is an ordinary character too (MariaDB's pattern is written with '!' as its escape)
        {"a!b", List.of(10)},
        {"a!_b", List.of(11)},
        {"%!%", List.of(10, 11, 12)},
        {"50!%", List.of(12)},
    };

    private static final String CURRENT_DOC =
            """
            version: 0.3.0.dev0
            name: Likes
            datasets:
            - name: like_vals
              source: like_vals
              primary_key: [id]
              fields:
              - {name: id, expression: {sql: "id"}}
              - {name: v, expression: {sql: "v"}}
              - {name: is_a_any_b, expression: {sql: "CASE WHEN v LIKE 'a\\\\_b' THEN 1 ELSE 0 END"}}
              - {name: has_bang, expression: {sql: "CASE WHEN v LIKE '%!%' THEN 1 ELSE 0 END"}}
            """;

    private static final String LEGACY_DOC =
            """
            version: 0.2.0.dev0
            semantic_model:
            - name: Likes
              datasets:
              - name: like_vals
                source: like_vals
                primary_key: [id]
                fields:
                - name: id
                  expression: {dialects: [{dialect: ANSI_SQL, expression: id}]}
                - name: v
                  expression: {dialects: [{dialect: ANSI_SQL, expression: v}]}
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

    /** Column type for the text column; must compare exactly (case, accents, padding). */
    protected String textColumnType() {
        return "VARCHAR(64)";
    }

    @BeforeAll
    void seed() throws SQLException {
        try (Connection c = DriverManager.getConnection(jdbcUrl(), user(), password())) {
            try (Statement st = c.createStatement()) {
                st.execute("DROP TABLE IF EXISTS like_vals");
                st.execute("CREATE TABLE like_vals (id INT, v " + textColumnType() + ")");
            }
            try (PreparedStatement ps = c.prepareStatement("INSERT INTO like_vals VALUES (?, ?)")) {
                for (int i = 0; i < VALUES.size(); i++) {
                    ps.setInt(1, i + 1);
                    ps.setString(2, VALUES.get(i));
                    ps.executeUpdate();
                }
            }
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {"0.3.0.dev0", "0.2.0.dev0"})
    void rawSqlLikeHasNoDefaultEscape(String version) throws Exception {
        String doc = version.equals("0.3.0.dev0") ? CURRENT_DOC : LEGACY_DOC;
        try (OssieEngine engine = engine(doc);
                Connection factory = DriverManager.getConnection(factoryUrl(doc))) {
            for (Object[] c : CASES) {
                String pattern = (String) c[0];
                List<Integer> expected = ids((List<?>) c[1]);
                String like = "SELECT \"t\".\"id\" FROM \"like_vals\" AS \"t\" WHERE \"t\".\"v\" LIKE '" + pattern
                        + "' ORDER BY \"t\".\"id\"";
                assertEquals(expected, ids(engine.executeSql(like)), "executeSql LIKE " + pattern);
                assertEquals(expected, ids(factory, like), "OssieSchemaFactory LIKE " + pattern);
                String notLike = like.replace(" LIKE ", " NOT LIKE ");
                assertEquals(complement(expected), ids(engine.executeSql(notLike)), "NOT LIKE " + pattern);
            }
        }
    }

    /**
     * {@code [SIMILAR TO pattern, ids it matches]}, as Calcite evaluates them: no escape character,
     * {@code %} and {@code _} as in LIKE, {@code | * + ? ( ) [ ]} as in a regular expression.
     */
    private static final Object[][] SIMILAR_CASES = {
        {"a\\_b", List.of(4, 5)},
        {"a_b", List.of(1, 2, 3, 10)},
        {"a%b", List.of(1, 2, 3, 4, 5, 10, 11)},
        {"100\\%", List.of(7)},
        {"C:\\Users\\%", List.of(8)},
        {"a(x|!)b", List.of(3, 10)},
        {"[ab]%", List.of(1, 2, 3, 4, 5, 10, 11)},
        {"(a|5)%!%", List.of(10, 11, 12)},
        {"a!_b", List.of(11)},
        {"a*b", List.of()},
        {"a.b", List.of(1, 2, 3, 10)},
    };

    /** Whether the warehouse runs SIMILAR TO (H2 and MySQL reject it, which is an error, not a wrong value). */
    protected boolean runsSimilarTo() {
        return false;
    }

    @ParameterizedTest
    @ValueSource(strings = {"0.3.0.dev0", "0.2.0.dev0"})
    void similarToHasNoDefaultEscape(String version) throws Exception {
        Assumptions.assumeTrue(runsSimilarTo(), "no SIMILAR TO on this warehouse");
        String doc = version.equals("0.3.0.dev0") ? CURRENT_DOC : LEGACY_DOC;
        List<String> failures = new ArrayList<>();
        try (OssieEngine engine = engine(doc);
                Connection factory = DriverManager.getConnection(factoryUrl(doc))) {
            for (Object[] c : SIMILAR_CASES) {
                String sql = "SELECT \"t\".\"id\" FROM \"like_vals\" AS \"t\" WHERE \"t\".\"v\" SIMILAR TO '" + c[0]
                        + "' ORDER BY \"t\".\"id\"";
                List<Integer> expected = castIds(c[1]);
                try {
                    List<Integer> viaEngine = ids(engine.executeSql(sql));
                    List<Integer> viaFactory = ids(factory, sql);
                    List<Integer> negated = ids(engine.executeSql(sql.replace(" SIMILAR TO ", " NOT SIMILAR TO ")));
                    if (!expected.equals(viaEngine)) failures.add("executeSql SIMILAR TO " + c[0] + " -> " + viaEngine);
                    if (!expected.equals(viaFactory)) failures.add("factory SIMILAR TO " + c[0] + " -> " + viaFactory);
                    if (!complement(expected).equals(negated))
                        failures.add("NOT SIMILAR TO " + c[0] + " -> " + negated);
                } catch (Exception e) {
                    failures.add("SIMILAR TO " + c[0] + " failed: " + rootMessage(e));
                }
            }
            String escaped =
                    "SELECT \"id\" FROM \"like_vals\" WHERE \"v\" SIMILAR TO 'a!_b' ESCAPE '!' ORDER BY \"id\"";
            try {
                List<Integer> viaEscape = ids(engine.executeSql(escaped));
                if (!List.of(1).equals(viaEscape)) failures.add("SIMILAR TO 'a!_b' ESCAPE '!' -> " + viaEscape);
            } catch (Exception e) {
                failures.add("SIMILAR TO 'a!_b' ESCAPE '!' failed: " + rootMessage(e));
            }
            // A pattern that is not a literal, or that Calcite rejects ("Invalid regular expression"
            // for these characters in brackets), is not pushed down with another meaning.
            for (String pattern : List.of("\"v\"", "'[%]'", "'a[x_y]b'", "'[a|b]%'", "'[(]'")) {
                String sql = "SELECT \"id\" FROM \"like_vals\" WHERE \"v\" NOT SIMILAR TO " + pattern;
                try {
                    failures.add(
                            "NOT SIMILAR TO " + pattern + " -> " + ids(engine.executeSql(sql)) + ", expected an error");
                } catch (Exception expected) {
                    // fails, as in Calcite
                }
            }
        }
        assertEquals(List.of(), failures, version);
    }

    private static String rootMessage(Throwable e) {
        Throwable t = e;
        while (t.getCause() != null) t = t.getCause();
        return String.valueOf(t.getMessage()).lines().findFirst().orElse("");
    }

    @SuppressWarnings("unchecked")
    private static List<Integer> castIds(Object ids) {
        return (List<Integer>) ids;
    }

    @ParameterizedTest
    @ValueSource(strings = {"0.3.0.dev0", "0.2.0.dev0"})
    void explicitEscapeIsKept(String version) throws Exception {
        try (OssieEngine engine = engine(version.equals("0.3.0.dev0") ? CURRENT_DOC : LEGACY_DOC)) {
            String sql = "SELECT \"id\" FROM \"like_vals\" WHERE \"v\" LIKE 'a!_b' ESCAPE '!' ORDER BY \"id\"";
            assertEquals(List.of(1), ids(engine.executeSql(sql)));
        }
    }

    @Test
    void computedFieldLikeHasNoDefaultEscape() throws Exception {
        try (OssieEngine engine = engine(CURRENT_DOC)) {
            OssieResult result = engine.execute(OssieQuery.builder()
                    .factDataset("like_vals")
                    .rows("like_vals", "id")
                    .rows("like_vals", "is_a_any_b")
                    .rows("like_vals", "has_bang")
                    .sortByField("like_vals", "id", "ASC")
                    .build());
            List<Integer> matched = new ArrayList<>();
            List<Integer> bangs = new ArrayList<>();
            for (Map<String, Object> r : result.getRecords()) {
                int id = ((Number) r.get("like_vals.id")).intValue();
                if (((Number) r.get("like_vals.is_a_any_b")).intValue() == 1) matched.add(id);
                if (((Number) r.get("like_vals.has_bang")).intValue() == 1) bangs.add(id);
            }
            assertEquals(List.of(4, 5), matched);
            assertEquals(List.of(10, 11, 12), bangs);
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
        Path yaml = Files.writeString(Files.createTempFile(modelDir, "likes-", ".yaml"), doc);
        String credentials =
                user() == null ? "" : ",\"jdbcUser\":\"" + user() + "\",\"jdbcPassword\":\"" + password() + "\"";
        String model = "{\"version\":\"1.0\",\"defaultSchema\":\"Likes\",\"schemas\":[{\"name\":\"Likes\","
                + "\"type\":\"custom\",\"factory\":\"bi.saiku.ossie.sql.internal.OssieSchemaFactory\","
                + "\"operand\":{\"ossieYaml\":\"" + yaml + "\",\"jdbcUrl\":\"" + jdbcUrl() + "\"" + credentials
                + "}}]}";
        Path json = Files.writeString(Files.createTempFile(modelDir, "likes-", ".json"), model);
        // 0.3 documents need the Ossie type system on the connection, as OssieEngine sets it
        String typeSystem =
                "0.3.0.dev0".equals(new OssieYamlReader().readString(doc).getVersion())
                        ? ";typeSystem=bi.saiku.ossie.sql.internal.OssieTypeSystem#INSTANCE"
                        : "";
        return "jdbc:calcite:model=" + json + ";caseSensitive=false" + typeSystem;
    }

    private static List<Integer> complement(List<Integer> ids) {
        List<Integer> rest = new ArrayList<>();
        for (int id = 1; id <= VALUES.size(); id++) if (!ids.contains(id)) rest.add(id);
        return rest;
    }

    private static List<Integer> ids(List<?> values) {
        return values.stream().map(v -> (Integer) v).toList();
    }

    private static List<Integer> ids(OssieResult result) {
        List<Integer> ids = new ArrayList<>();
        for (Map<String, Object> r : result.getRecords())
            ids.add(((Number) r.values().iterator().next()).intValue());
        return ids;
    }

    private static List<Integer> ids(Connection c, String sql) throws SQLException {
        try (Statement st = c.createStatement();
                ResultSet rs = st.executeQuery(sql)) {
            List<Integer> ids = new ArrayList<>();
            while (rs.next()) ids.add(rs.getInt(1));
            return ids;
        }
    }
}
