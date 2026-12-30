/*
 *   Copyright 2026 Spicule Ltd
 *   Apache License, Version 2.0.
 */
package bi.saiku.ossie.sql.subqueries;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import bi.saiku.ossie.OssieYamlReader;
import bi.saiku.ossie.sql.OssieEngine;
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
import org.junit.jupiter.api.TestInstance;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;

/**
 * A row-value {@code IN} / {@code NOT IN} subquery, {@code (a, b) [NOT] IN (SELECT c, d ...)}, must
 * follow SQL's three-valued logic when a compared column is NULL: a row is FALSE as soon as one
 * pair of non-null values differs, UNKNOWN if no pair differs but one is NULL, TRUE if every pair
 * is equal. Calcite's own rewrite returns UNKNOWN whenever any column of the left row is NULL, so
 * {@code NOT IN} dropped rows that differ in another column and {@code IN} as a value gave NULL
 * for FALSE, with no error. The expected values are PostgreSQL's for the same queries.
 *
 * <p>Covered on both document versions through {@link OssieEngine#executeSql}, {@link
 * OssieEngine#openConnection} and a {@code jdbc:calcite:model=} connection built by {@code
 * OssieSchemaFactory}. Single-column {@code NOT IN} with NULLs is the control.
 */
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
public abstract class MultiColumnInContract {

    private static final String CURRENT_DOC =
            """
            version: 0.3.0.dev0
            name: Mc
            datasets:
            - name: mc_kk
              source: mc_kk
              primary_key: [id]
              fields:
              - {name: id, expression: {sql: "id"}}
              - {name: k, expression: {sql: "k"}}
              - {name: g, expression: {sql: "g"}}
            - name: mc_ss
              source: mc_ss
              primary_key: [id]
              fields:
              - {name: id, expression: {sql: "id"}}
              - {name: s, expression: {sql: "s"}}
              - {name: g, expression: {sql: "g"}}
            """;

    private static final String LEGACY_DOC =
            """
            version: 0.2.0.dev0
            semantic_model:
            - name: Mc
              datasets:
              - name: mc_kk
                source: mc_kk
                primary_key: [id]
                fields:
                - name: id
                  expression: {dialects: [{dialect: ANSI_SQL, expression: id}]}
                - name: k
                  expression: {dialects: [{dialect: ANSI_SQL, expression: k}]}
                - name: g
                  expression: {dialects: [{dialect: ANSI_SQL, expression: g}]}
              - name: mc_ss
                source: mc_ss
                primary_key: [id]
                fields:
                - name: id
                  expression: {dialects: [{dialect: ANSI_SQL, expression: id}]}
                - name: s
                  expression: {dialects: [{dialect: ANSI_SQL, expression: s}]}
                - name: g
                  expression: {dialects: [{dialect: ANSI_SQL, expression: g}]}
            """;

    /**
     * An aggregate on the left cannot be rewritten, so with a nullable column the query must fail
     * (PostgreSQL gives a:3 c:1).
     */
    private static final String REFUSED = "refused";

    /** The query must fail, with any error. */
    private static final String FAILS = "fails";

    private static final String KK = "\"mc_kk\"";
    private static final String SS = "\"mc_ss\"";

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
        try (Connection c = DriverManager.getConnection(jdbcUrl(), user(), password());
                Statement st = c.createStatement()) {
            st.execute("DROP TABLE IF EXISTS mc_kk");
            st.execute("DROP TABLE IF EXISTS mc_ss");
            st.execute("CREATE TABLE mc_kk (id INT, k INT, g VARCHAR(5))");
            st.execute("INSERT INTO mc_kk VALUES (1, -3, 'a'), (2, -2, 'a'), (3, -1, 'a'), (4, 0, 'b'),"
                    + " (5, 1, 'b'), (6, 2, 'b'), (7, NULL, 'c'), (8, 3, NULL)");
            st.execute("CREATE TABLE mc_ss (id INT, s INT, g VARCHAR(5))");
            st.execute("INSERT INTO mc_ss VALUES (1, -1, 'a'), (2, 1, 'b'), (3, 2, 'b'), (4, NULL, 'b'),"
                    + " (5, -3, 'a'), (8, 3, 'c')");
        }
    }

    /** Query and PostgreSQL's answer: ids, or "id:value" for a second column. */
    static Stream<Arguments> queries() {
        String sub = "(SELECT \"s\", \"id\" FROM " + SS + ")";
        return Stream.of(
                // NOT IN in a filter: row 7 (k NULL) differs in id from every subquery row
                of("SELECT \"id\" FROM " + KK + " WHERE (\"k\", \"id\") NOT IN " + sub, "1 2 3 5 6 7"),
                of(
                        "SELECT \"id\" FROM " + KK + " WHERE (\"k\", \"id\") NOT IN (SELECT \"s\", \"id\" FROM " + SS
                                + " WHERE \"s\" IS NOT NULL)",
                        "1 2 3 4 5 6 7"),
                of("SELECT \"id\" FROM " + KK + " WHERE NOT ((\"k\", \"id\") IN " + sub + ")", "1 2 3 5 6 7"),
                of("SELECT \"id\" FROM " + KK + " WHERE \"id\" = 4 OR (\"k\", \"id\") NOT IN " + sub, "1 2 3 4 5 6 7"),
                // IN / NOT IN as a value: FALSE, not NULL, for row 7
                of(
                        "SELECT \"id\", (\"k\", \"id\") IN " + sub + " FROM " + KK,
                        "1:false 2:false 3:false 4:null 5:false 6:false 7:false 8:true"),
                of(
                        "SELECT \"id\", (\"k\", \"id\") NOT IN " + sub + " FROM " + KK,
                        "1:true 2:true 3:true 4:null 5:true 6:true 7:true 8:false"),
                of(
                        "SELECT \"id\", CASE WHEN (\"k\", \"id\") NOT IN " + sub + " THEN 1 ELSE 0 END FROM " + KK,
                        "1:1 2:1 3:1 4:0 5:1 6:1 7:1 8:0"),
                // positive IN in a filter was already right
                of("SELECT \"id\" FROM " + KK + " WHERE (\"k\", \"id\") IN " + sub, "8"),
                // empty subquery
                of(
                        "SELECT \"id\" FROM " + KK + " WHERE (\"k\", \"id\") NOT IN (SELECT \"s\", \"id\" FROM " + SS
                                + " WHERE \"id\" < 0)",
                        "1 2 3 4 5 6 7 8"),
                of(
                        "SELECT \"id\", (\"k\", \"id\") IN (SELECT \"s\", \"id\" FROM " + SS
                                + " WHERE \"id\" < 0) FROM " + KK,
                        "1:false 2:false 3:false 4:false 5:false 6:false 7:false 8:false"),
                // three columns, a NULL on the right, a correlated subquery
                of(
                        "SELECT \"id\" FROM " + KK
                                + " WHERE (\"k\", \"id\", \"g\") NOT IN (SELECT \"s\", \"id\", \"g\" FROM " + SS + ")",
                        "1 2 3 5 6 7"),
                of(
                        "SELECT \"id\", (\"k\", \"g\") IN (SELECT \"s\", \"g\" FROM " + SS + ") FROM " + KK,
                        "1:true 2:false 3:true 4:null 5:true 6:true 7:null 8:null"),
                of(
                        "SELECT \"id\" FROM " + KK + " WHERE (\"g\", \"k\") NOT IN (SELECT \"g\", \"s\" FROM " + SS
                                + " WHERE \"id\" IN (1, 2))",
                        "1 2 4 6 7 8"),
                of(
                        "SELECT \"id\" FROM " + KK + " WHERE (\"k\", \"id\") NOT IN (SELECT \"s\", \"id\" FROM " + SS
                                + " WHERE " + SS + ".\"id\" <> " + KK + ".\"id\" + 100)",
                        "1 2 3 5 6 7"),
                // two in one select list, in a join condition, in HAVING, an expression, a UNION
                of(
                        "SELECT \"id\", (\"k\", \"id\") IN " + sub + ", (\"k\", \"g\") IN (SELECT \"s\", \"g\" FROM "
                                + SS + ") FROM " + KK,
                        failsOnCalcite141(
                                "1:false:true 2:false:false 3:false:true 4:null:null 5:false:true 6:false:true"
                                        + " 7:false:null 8:true:null")),
                of(
                        "SELECT " + KK + ".\"id\" FROM " + KK + " JOIN " + SS + " ON " + SS + ".\"id\" = 1 AND (" + KK
                                + ".\"k\", " + KK + ".\"id\") NOT IN " + sub,
                        failsOnCalcite141("1 2 3 5 6 7")),
                of(
                        "SELECT \"g\", COUNT(*) FROM " + KK + " GROUP BY \"g\" HAVING (\"g\", COUNT(*)) NOT IN (SELECT"
                                + " \"g\", \"id\" FROM " + SS + ")",
                        REFUSED),
                // ...but runs when no compared column can be NULL
                of(
                        "SELECT COUNT(*) FROM " + KK + " GROUP BY \"g\" HAVING (COUNT(*), COUNT(*)) NOT IN (SELECT"
                                + " COUNT(*), COUNT(*) FROM " + SS + " WHERE \"g\" = 'a')",
                        "1 1 3 3"),
                of("SELECT \"id\" FROM " + KK + " WHERE (\"k\" + 0, \"id\") NOT IN " + sub, "1 2 3 5 6 7"),
                of(
                        "SELECT \"id\" FROM " + KK + " WHERE (\"k\", \"id\") NOT IN (SELECT \"s\", \"id\" FROM " + SS
                                + " UNION ALL SELECT CAST(NULL AS INTEGER), 7 FROM " + SS + " WHERE \"id\" = 1)",
                        "1 2 3 5 6"),
                // HAVING on group keys, with NULL keys that differ in the other column
                of(
                        "SELECT MIN(\"id\") FROM " + KK + " GROUP BY \"g\", \"k\" HAVING (\"g\", \"k\") NOT IN"
                                + " (SELECT \"g\", \"s\" FROM " + SS + " WHERE \"g\" = 'a')",
                        "2 4 5 6 7 8"),
                of(
                        "SELECT MIN(\"id\") FROM " + KK + " GROUP BY \"g\", \"k\" HAVING COUNT(*) > 0 AND (\"g\","
                                + " \"k\") NOT IN (SELECT \"g\", \"s\" FROM " + SS + " WHERE \"g\" = 'a')",
                        "2 4 5 6 7 8"),
                // ...but not next to an aggregate under OR, which cannot move to WHERE
                of(
                        "SELECT MIN(\"id\") FROM " + KK + " GROUP BY \"g\", \"k\" HAVING COUNT(*) > 5 OR (\"g\","
                                + " \"k\") NOT IN (SELECT \"g\", \"s\" FROM " + SS + " WHERE \"g\" = 'a')",
                        REFUSED),
                // simplified to a cast of a boolean (MySQL / MariaDB have no CAST AS BOOLEAN)
                of(
                        "SELECT \"id\", COALESCE((\"k\", \"id\") NOT IN " + sub + ", FALSE) FROM " + KK,
                        "1:true 2:true 3:true 4:false 5:true 6:true 7:true 8:false"),
                of(
                        "SELECT \"id\", (\"k\", \"id\") NOT IN (SELECT \"s\", 1 FROM " + SS
                                + " WHERE \"s\" IS NULL) FROM " + KK,
                        "1:null 2:true 3:true 4:true 5:true 6:true 7:true 8:true"),
                // <> ALL is NOT IN and = ANY is IN
                of(
                        "SELECT \"id\", (\"k\", \"id\") <> ALL " + sub + " FROM " + KK,
                        "1:true 2:true 3:true 4:null 5:true 6:true 7:true 8:false"),
                of(
                        "SELECT \"id\", (\"k\", \"id\") = ANY " + sub + " FROM " + KK,
                        "1:false 2:false 3:false 4:null 5:false 6:false 7:false 8:true"),
                of("SELECT \"id\" FROM " + KK + " WHERE (\"k\", \"id\") <> ALL " + sub, "1 2 3 5 6 7"),
                of("SELECT \"id\" FROM " + KK + " WHERE (\"k\", \"id\") = ANY " + sub, "8"),
                // a row-value NOT IN inside the subquery, and a subquery with ORDER BY ... LIMIT
                of(
                        "SELECT \"id\" FROM " + KK + " WHERE (\"k\", \"id\") NOT IN (SELECT \"s\", \"id\" FROM " + SS
                                + " WHERE (\"s\", \"g\") NOT IN (SELECT \"k\", \"g\" FROM " + KK
                                + " AS \"kkb\" WHERE \"kkb\".\"id\" > 5))",
                        "1 2 3 4 5 6 7 8"),
                of(
                        "SELECT \"id\" FROM " + KK + " WHERE (\"k\", \"id\") NOT IN (SELECT \"s\", \"id\" FROM " + SS
                                + " ORDER BY \"id\" LIMIT 2)",
                        failsOnCalcite141("1 2 3 4 5 6 7 8")),
                // correlated on a compared column by <>, which Calcite's decorrelator mixed up
                of(
                        "SELECT \"id\" FROM " + KK + " WHERE (\"k\", \"id\") NOT IN (SELECT \"s\", \"id\" FROM " + SS
                                + " WHERE " + SS + ".\"s\" <> " + KK + ".\"k\")",
                        "1 2 3 4 5 6 7 8"),
                // ...which it still would below a DISTINCT, or for IN as a value
                of(
                        "SELECT \"id\" FROM " + KK
                                + " WHERE (\"k\", \"id\") NOT IN (SELECT DISTINCT \"s\", \"id\" FROM " + SS + " WHERE "
                                + SS + ".\"s\" <> " + KK + ".\"k\")",
                        REFUSED),
                of(
                        "SELECT \"id\", (\"k\", \"id\") IN (SELECT \"s\", \"id\" FROM " + SS + " WHERE " + SS
                                + ".\"s\" <> " + KK + ".\"k\") FROM " + KK,
                        REFUSED),
                // inside a scalar sub-query: 5 of the 6 mc_ss rows differ from every mc_kk row
                of(
                        "SELECT \"id\", (SELECT COUNT(*) FROM " + SS + " WHERE (\"s\", " + SS
                                + ".\"id\") NOT IN (SELECT \"kkb\".\"k\", \"kkb\".\"id\" FROM " + KK
                                + " AS \"kkb\" WHERE \"kkb\".\"id\" > 5)) FROM " + KK,
                        "1:5 2:5 3:5 4:5 5:5 6:5 7:5 8:5"),
                // ...and refused when it refers past the query it is in
                of(
                        "SELECT \"id\", (SELECT COUNT(*) FROM " + SS + " WHERE (\"s\", " + SS
                                + ".\"id\") NOT IN (SELECT \"kkb\".\"k\", \"kkb\".\"id\" FROM " + KK
                                + " AS \"kkb\" WHERE \"kkb\".\"id\" = " + KK + ".\"id\")) FROM " + KK,
                        REFUSED),
                of(
                        "SELECT \"id\", (SELECT COUNT(*) FROM " + SS + " WHERE NOT EXISTS (SELECT 1 FROM " + KK
                                + " AS \"kkb\" WHERE \"kkb\".\"id\" = " + KK + ".\"id\" AND \"kkb\".\"k\" = " + SS
                                + ".\"s\")) FROM " + KK,
                        REFUSED),
                // EXISTS of a query with a sub-query and no outer row was true for every row
                of(
                        "SELECT \"id\" FROM " + KK + " WHERE EXISTS (SELECT 1 FROM " + SS + " WHERE EXISTS (SELECT 1"
                                + " FROM " + KK + " AS \"kkb\" WHERE \"kkb\".\"id\" = " + SS + ".\"id\" + 100))",
                        ""),
                of(
                        "SELECT \"id\" FROM " + KK + " WHERE NOT EXISTS (SELECT 1 FROM " + SS + " WHERE NOT EXISTS"
                                + " (SELECT 1 FROM " + KK + " AS \"kkb\" WHERE \"kkb\".\"id\" = " + SS + ".\"id\"))",
                        "1 2 3 4 5 6 7 8"),
                // control: single-column NOT IN with NULLs
                of("SELECT \"id\" FROM " + KK + " WHERE \"k\" NOT IN (SELECT \"s\" FROM " + SS + ")", ""),
                of(
                        "SELECT \"id\" FROM " + KK + " WHERE \"k\" NOT IN (SELECT \"s\" FROM " + SS
                                + " WHERE \"s\" IS NOT NULL)",
                        "2 4"),
                of(
                        "SELECT \"id\", \"k\" IN (SELECT \"s\" FROM " + SS + ") FROM " + KK,
                        "1:true 2:null 3:true 4:null 5:true 6:true 7:null 8:true"));
    }

    /**
     * {@code expected}, but on Calcite 1.41 a failure: its decorrelator cannot plan two correlated
     * scalar subqueries in one select list, one in a join condition, or a NOT IN over a subquery
     * with ORDER BY ... LIMIT, and the statement fails to prepare (loudly). Calcite 1.42 plans
     * them.
     */
    private static String failsOnCalcite141(String expected) {
        return new org.apache.calcite.jdbc.Driver().getMinorVersion() < 42 ? FAILS : expected;
    }

    private static Arguments of(String sql, String expected) {
        return Arguments.of(sql + " ORDER BY 1", expected);
    }

    @ParameterizedTest
    @MethodSource("queries")
    void rowValueInFollowsThreeValuedLogicOnEveryPath(String sql, String expected) throws Exception {
        for (String doc : List.of(CURRENT_DOC, LEGACY_DOC)) {
            String version = new OssieYamlReader().readString(doc).getVersion();
            try (OssieEngine engine = engine(doc)) {
                check(expected, () -> text(engine.executeSql(sql)), version + " executeSql: " + sql);
                try (Connection c = engine.openConnection()) {
                    check(expected, () -> text(c, sql), version + " openConnection: " + sql);
                }
            }
            try (Connection c = DriverManager.getConnection(factoryUrl(doc))) {
                check(expected, () -> text(c, sql), version + " OssieSchemaFactory: " + sql);
            }
        }
    }

    /** A query's result as text. */
    interface Answer {
        String get() throws Exception;
    }

    /** {@code answer} is {@code expected}, or a failure naming the problem if {@code expected} is {@link #REFUSED}. */
    private static void check(String expected, Answer answer, String what) throws Exception {
        if (expected.equals(FAILS)) {
            // an SQLException, or Calcite's AssertionError when assertions are on (as in tests)
            assertThrows(Throwable.class, answer::get, what + " returned a value");
            return;
        }
        if (!expected.equals(REFUSED)) {
            assertEquals(expected, answer.get(), what);
            return;
        }
        Exception e = assertThrows(Exception.class, answer::get, what + " returned a value");
        StringBuilder messages = new StringBuilder();
        for (Throwable t = e; t != null; t = t.getCause())
            messages.append(t.getMessage()).append(" | ");
        assertTrue(messages.toString().contains("row-value IN / NOT IN"), what + ": " + messages);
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
        Path yaml = Files.writeString(Files.createTempFile(modelDir, "mc-", ".yaml"), doc);
        String credentials =
                user() == null ? "" : ",\"jdbcUser\":\"" + user() + "\",\"jdbcPassword\":\"" + password() + "\"";
        String model = "{\"version\":\"1.0\",\"defaultSchema\":\"Mc\",\"schemas\":[{\"name\":\"Mc\","
                + "\"type\":\"custom\",\"factory\":\"bi.saiku.ossie.sql.internal.OssieSchemaFactory\","
                + "\"operand\":{\"ossieYaml\":\"" + yaml + "\",\"jdbcUrl\":\"" + jdbcUrl() + "\"" + credentials
                + "}}]}";
        Path json = Files.writeString(Files.createTempFile(modelDir, "mc-", ".json"), model);
        return "jdbc:calcite:model=" + json
                + ";caseSensitive=false;typeSystem=bi.saiku.ossie.sql.internal.OssieTypeSystem#INSTANCE";
    }

    private static String text(Connection c, String sql) throws SQLException {
        try (Statement st = c.createStatement();
                ResultSet rs = st.executeQuery(sql)) {
            int n = rs.getMetaData().getColumnCount();
            List<String> rows = new ArrayList<>();
            while (rs.next()) {
                List<Object> cells = new ArrayList<>();
                for (int k = 1; k <= n; k++) cells.add(rs.getObject(k));
                rows.add(cell(cells));
            }
            return String.join(" ", rows);
        }
    }

    private static String text(OssieResult result) {
        List<String> rows = new ArrayList<>();
        for (Map<String, Object> r : result.getRecords()) rows.add(cell(new ArrayList<>(r.values())));
        return String.join(" ", rows);
    }

    /** "id" or "id:value", with numbers as integers. */
    private static String cell(List<Object> cells) {
        List<String> parts = new ArrayList<>();
        for (Object v : cells) parts.add(v instanceof Number n ? String.valueOf(n.longValue()) : String.valueOf(v));
        return String.join(":", parts);
    }
}
