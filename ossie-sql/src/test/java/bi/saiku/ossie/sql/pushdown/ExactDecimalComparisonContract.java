/*
 *   Copyright 2026 Spicule Ltd
 *   Apache License, Version 2.0.
 */
package bi.saiku.ossie.sql.pushdown;

import static org.junit.jupiter.api.Assertions.assertEquals;

import bi.saiku.ossie.sql.OssieEngine;
import bi.saiku.ossie.sql.internal.OssieSchemaFactory;
import java.math.BigDecimal;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.TestInstance;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

/**
 * Statements whose comparisons Calcite would make in a DECIMAL type too narrow for both operands,
 * wherever the narrowing cast sits (a comparison operand, a join condition, the column of an {@code
 * IN}, {@code SOME} or {@code ALL} subquery, a scalar subquery, a {@code HAVING} literal), give the
 * warehouse's own answer, or fail with an error that says so. Those with a scale-0 side (a {@code
 * DECIMAL(38, 0)} or BIGINT against a column with decimal places) have an exact form and must give
 * the warehouse's answer. Checked through executeSql, openConnection and the schema factory.
 */
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
public abstract class ExactDecimalComparisonContract {

    private static final List<String> FIELDS = List.of("id", "k", "w", "s", "b");

    private static final String CURRENT_DOC =
            "version: 0.3.0.dev0\nname: X\ndatasets:\n- name: xc\n  source: xc\n  primary_key: [id]\n  fields:\n"
                    + String.join(
                            "",
                            FIELDS.stream()
                                    .map(f -> "  - {name: " + f + ", expression: {sql: \"" + f + "\"}}\n")
                                    .toList());

    private static final String LEGACY_DOC =
            "version: 0.2.0.dev0\nsemantic_model:\n- name: X\n  datasets:\n  - name: xc\n    source: xc\n"
                    + "    primary_key: [id]\n    fields:\n"
                    + String.join(
                            "",
                            FIELDS.stream()
                                    .map(f -> "    - name: " + f + "\n      expression: {dialects: [{dialect: ANSI_SQL,"
                                            + " expression: " + f + "}]}\n")
                                    .toList());

    /** Statements, unquoted, each with whether it must give the warehouse's answer (no error). */
    private static final Map<String, Boolean> QUERIES = new LinkedHashMap<>();

    private static void must(String sql) {
        QUERIES.put(sql, true);
    }

    private static void may(String sql) {
        QUERIES.put(sql, false);
    }

    static {
        String ids = "SELECT id FROM xc WHERE ";
        for (String c : List.of("k", "b")) {
            must(ids + c + " = s ORDER BY id");
            must(ids + c + " <> s ORDER BY id");
            must(ids + c + " > s ORDER BY id");
            must(ids + c + " >= s ORDER BY id");
            must(ids + c + " < s ORDER BY id");
            must(ids + c + " <= s ORDER BY id");
            must(ids + "s = " + c + " ORDER BY id");
            must(ids + "NOT (" + c + " = s) ORDER BY id");
            must("SELECT id, CASE WHEN " + c + " = s THEN 'y' WHEN NOT (" + c + " = s) THEN 'n' ELSE 'u' END FROM xc"
                    + " ORDER BY id");
            must("SELECT a.id FROM xc a JOIN xc d ON a." + c + " = d.s ORDER BY 1");
            must("SELECT a.id FROM xc a JOIN xc d ON a." + c + " > d.s AND d.id = 2 ORDER BY 1");
            must(ids + "EXISTS (SELECT 1 FROM xc d WHERE d.s = xc." + c + ") ORDER BY id");
            must(ids + c + " IN (SELECT s FROM xc) ORDER BY id");
            must(ids + "(id, " + c + ") IN (SELECT id, s FROM xc) ORDER BY id");
            must(ids + "(" + c + ", id) IN (SELECT s, id FROM xc) ORDER BY id");
            must(ids + "(id, s) IN (SELECT id, " + c + " FROM xc) ORDER BY id");
            must(ids + "EXISTS (SELECT 1 FROM xc d WHERE xc.s = d." + c + ") ORDER BY id");
            must(ids + "EXISTS (SELECT 1 FROM xc d WHERE d.s = xc." + c + " AND d.id > 1) ORDER BY id");
            must(ids + c + " NOT IN (SELECT s FROM xc WHERE s IS NOT NULL) ORDER BY id");
            must(ids + c + " NOT IN (SELECT s FROM xc) ORDER BY id");
            must(ids + "s IN (SELECT " + c + " FROM xc) ORDER BY id");
            must(ids + c + " IN (SELECT 1.5 FROM xc) ORDER BY id");
            must(ids + c + " IN (SELECT CAST(-1.5 AS DECIMAL(2,1)) FROM xc) ORDER BY id");
            must(ids + c + " > ALL (SELECT CAST(-1.5 AS DECIMAL(2,1)) FROM xc WHERE id = 1) ORDER BY id");
            must(ids + c + " > SOME (SELECT CAST(-1.5 AS DECIMAL(2,1)) FROM xc WHERE id = 1) ORDER BY id");
            must(ids + c + " > ALL (SELECT s FROM xc WHERE id = 2) ORDER BY id");
            must(ids + c + " >= ALL (SELECT s FROM xc WHERE id = 2) ORDER BY id");
            must(ids + c + " < SOME (SELECT s FROM xc WHERE id IN (2, 4)) ORDER BY id");
            must(ids + c + " <= ALL (SELECT s FROM xc WHERE id IN (2, 6)) ORDER BY id");
            must("SELECT COUNT(*) FROM xc WHERE " + c + " > (SELECT -1.5 FROM xc WHERE id = 1)");
            must(ids + c + " = (SELECT MAX(s) FROM xc WHERE id < 5) ORDER BY id");
            must(ids + c + " < (SELECT MAX(s) FROM xc) ORDER BY id");
            must("SELECT COUNT(*) FROM xc HAVING SUM(" + c + ") > -3.5");
            must("SELECT COUNT(*) FROM xc HAVING SUM(" + c + ") = -3.5");
            must("SELECT COUNT(*) FROM xc HAVING SUM(" + c + ") < -2.5");
            must("SELECT COUNT(*) FROM xc HAVING MIN(" + c + ") <= -2.5");
            must(ids + c + " > -1.5 ORDER BY id");
            must(ids + c + " IN (-1.5, 2) ORDER BY id");
        }
        // a DECIMAL(38, 2) against more places: exact, or an error
        may(ids + "w = s ORDER BY id");
        may(ids + "w > s ORDER BY id");
        may(ids + "w IN (SELECT s FROM xc) ORDER BY id");
        may("SELECT a.id FROM xc a JOIN xc d ON a.w = d.s ORDER BY 1");
        may(ids + "k IN (SELECT w FROM xc) ORDER BY id");
        may(ids + "k < ALL (SELECT w FROM xc WHERE id = 5) ORDER BY id");
        may("SELECT COUNT(*) FROM xc HAVING SUM(w) > -3.555");
    }

    @TempDir
    Path modelDir;

    protected abstract String jdbcUrl();

    /**
     * Answers, by statement, where the warehouse itself rounds: there the exact answer is given
     * here rather than read from the warehouse.
     */
    protected Map<String, String> exactAnswers() {
        return Map.of();
    }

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
            st.execute("DROP TABLE IF EXISTS xc");
            st.execute("CREATE TABLE xc (id INT, k DECIMAL(38,0), w DECIMAL(38,2), s DECIMAL(10,4), b BIGINT)");
            st.execute("INSERT INTO xc VALUES (1, -3, -3.00, -3.0000, -3)");
            st.execute("INSERT INTO xc VALUES (2, -2, -1.50, -1.5000, -2)");
            st.execute("INSERT INTO xc VALUES (3, -1, -1.00, -1.0000, -1)");
            st.execute("INSERT INTO xc VALUES (4, 0, 0.00, 0.2500, 0)");
            st.execute("INSERT INTO xc VALUES (5, 1, 1.50, 1.0000, 1)");
            st.execute("INSERT INTO xc VALUES (6, 2, 2.00, 2.5000, 2)");
            st.execute("INSERT INTO xc VALUES (7, NULL, NULL, NULL, NULL)");
            st.execute("DROP TABLE IF EXISTS xw");
            st.execute("CREATE TABLE xw (id INT, g INT, i INT, m DECIMAL(19,2), w DECIMAL(38,2))");
            st.execute("INSERT INTO xw VALUES (1, 1, 1, 1.25, 1.25), (2, 1, 2, 2.50, 2.50), (3, 1, 4, 4.75, 4.75),"
                    + " (4, 2, 5, -1.00, -1.00), (5, 2, 8, 3.00, 3.00), (6, 3, 7, 0.10, 0.10)");
            st.execute("DROP TABLE IF EXISTS xo");
            st.execute("CREATE TABLE xo (id INT, k DECIMAL(38,0))");
            st.execute("INSERT INTO xo VALUES (1, 100000000000000000000000000000000001),"
                    + " (2, 100000000000000000000000000000000002)");
        }
    }

    private interface Rows {
        String run() throws Exception;
    }

    @ParameterizedTest
    @ValueSource(strings = {"0.3.0.dev0", "0.2.0.dev0"})
    void comparisonsGiveTheWarehousesAnswerOrFail(String version) throws Exception {
        boolean legacy = !version.equals("0.3.0.dev0");
        String doc = legacy ? LEGACY_DOC : CURRENT_DOC;
        List<String> wrong = new ArrayList<>();
        try (OssieEngine engine = OssieEngine.builder()
                        .semanticModelYaml(doc)
                        .jdbcUrl(jdbcUrl())
                        .credentials(user(), password())
                        .build();
                Connection viaEngine = engine.openConnection();
                Connection viaFactory =
                        DriverManager.getConnection(factoryUrl(doc), OssieSchemaFactory.connectionProperties(version));
                Connection warehouse = DriverManager.getConnection(jdbcUrl(), user(), password())) {
            for (Map.Entry<String, Boolean> q : QUERIES.entrySet()) {
                String want;
                try {
                    want = exactAnswers().containsKey(q.getKey())
                            ? exactAnswers().get(q.getKey())
                            : rows(warehouse, q.getKey());
                } catch (SQLException e) {
                    continue; // the warehouse cannot run it (DuckDB: a multi-column IN), so there is no answer
                }
                String sql = quote(q.getKey());
                // a legacy connection types neither k nor w (38 digits): reading them fails clearly
                boolean mustBeExact = q.getValue() && !(legacy && readsWideColumn(q.getKey()));
                Map<String, Rows> paths = new LinkedHashMap<>();
                paths.put("executeSql", () -> rows(engine.executeSql(sql).getRecords()));
                paths.put("openConnection", () -> rows(viaEngine, sql));
                paths.put("factory", () -> rows(viaFactory, sql));
                for (Map.Entry<String, Rows> path : paths.entrySet()) {
                    String got;
                    try {
                        got = path.getValue().run();
                    } catch (Exception e) {
                        got = "ERROR " + messages(e);
                    }
                    String tag = got.equals(want) ? "OK" : got.startsWith("ERROR") ? "LOUD" : "SILENT";
                    System.out.println("XDC " + getClass().getSimpleName() + " " + version + " " + path.getKey() + " "
                            + tag + " | " + q.getKey() + " | ossie=" + got.split("\n")[0] + " warehouse=" + want);
                    boolean clear = got.contains("cannot be compared exactly")
                            || got.contains("decimal places")
                            || got.contains("cannot type exactly");
                    if (tag.equals("SILENT") || (tag.equals("LOUD") && (mustBeExact || !clear))) {
                        wrong.add(path.getKey() + " " + tag + ": " + q.getKey() + " -> " + got.split("\n")[0]
                                + " (warehouse " + want + ")");
                    }
                }
            }
        }
        assertEquals(List.of(), wrong, version);
    }

    /** Column values of {@code xc}, rows 1 to 6 (row 7 is all NULL), for exact aggregates. */
    private static final Map<String, List<String>> COLUMN_VALUES = Map.of(
            "k", List.of("-3", "-2", "-1", "0", "1", "2"),
            "w", List.of("-3.00", "-1.50", "-1.00", "0.00", "1.50", "2.00"),
            "s", List.of("-3.0000", "-1.5000", "-1.0000", "0.2500", "1.0000", "2.5000"),
            "b", List.of("-3", "-2", "-1", "0", "1", "2"));

    /** {@code [where, row ids]}: groups of rows the aggregates run over. */
    private static final Object[][] GROUPS = {
        {"id IN (5, 6)", List.of(5, 6)},
        {"id IN (1, 2, 3, 5)", List.of(1, 2, 3, 5)},
        {"id IN (2, 4, 5)", List.of(2, 4, 5)},
        {"id < 7", List.of(1, 2, 3, 4, 5, 6)},
    };

    /**
     * AVG, STDDEV and VAR of exact columns keep their fraction (to within one unit in the last
     * place of at least six decimal places) or fail with a clear error: AVG of a DECIMAL(38, 0)
     * over 1 and 2 is 1.5, not 2. AVG must give a value on a 0.3 connection. Legacy documents keep
     * Calcite's result type, the argument's, and are compared at its scale.
     */
    @ParameterizedTest
    @ValueSource(strings = {"0.3.0.dev0", "0.2.0.dev0"})
    void meansAndDeviationsKeepTheirFraction(String version) throws Exception {
        boolean legacy = !version.equals("0.3.0.dev0");
        String doc = legacy ? LEGACY_DOC : CURRENT_DOC;
        List<String> wrong = new ArrayList<>();
        try (OssieEngine engine = OssieEngine.builder()
                        .semanticModelYaml(doc)
                        .jdbcUrl(jdbcUrl())
                        .credentials(user(), password())
                        .build();
                Connection viaEngine = engine.openConnection();
                Connection viaFactory = DriverManager.getConnection(
                        factoryUrl(doc), OssieSchemaFactory.connectionProperties(version))) {
            for (String column : List.of("k", "w", "s", "b")) {
                for (String function : List.of("AVG", "STDDEV_POP", "STDDEV_SAMP", "VAR_POP", "VAR_SAMP")) {
                    for (Object[] group : GROUPS) {
                        List<BigDecimal> values = new ArrayList<>();
                        for (Object id : (List<?>) group[1])
                            values.add(new BigDecimal(COLUMN_VALUES.get(column).get((Integer) id - 1)));
                        BigDecimal exact = exactAggregate(function, values);
                        String sql = quote("SELECT " + function + "(" + column + ") FROM xc WHERE " + group[0]);
                        boolean mustRun = !legacy && function.equals("AVG");
                        for (Connection c : List.of(viaEngine, viaFactory)) {
                            String path = c == viaEngine ? "openConnection" : "factory";
                            try (Statement st = c.createStatement();
                                    ResultSet rs = st.executeQuery(sql)) {
                                rs.next();
                                Object got = rs.getObject(1);
                                // legacy documents keep Calcite's type, the argument's, for the result
                                int places = legacy ? rs.getMetaData().getScale(1) : 6;
                                if (exact == null ? got != null : !close(got, exact, places)) {
                                    wrong.add(path + " SILENT " + sql + " -> " + got + " (exact " + exact + ")");
                                }
                            } catch (SQLException | RuntimeException e) {
                                String m = messages(e);
                                boolean clear = m.contains("decimal places") || m.contains("cannot type exactly");
                                if (mustRun || !clear) wrong.add(path + " LOUD " + sql + " -> " + m.split("\n")[0]);
                            }
                        }
                    }
                }
            }
        }
        assertEquals(List.of(), wrong, version);
    }

    /**
     * A mean too large for its six decimal places (36 integer digits) gives the exact mean or fails;
     * MySQL, whose CAST would clamp it to the largest DECIMAL(38, 6), must not.
     */
    @org.junit.jupiter.api.Test
    void aMeanTooLargeForItsTypeIsExactOrFails() throws Exception {
        String doc = "version: 0.3.0.dev0\nname: X\ndatasets:\n- name: xo\n  source: xo\n  primary_key: [id]\n"
                + "  fields:\n  - {name: id, expression: {sql: \"id\"}}\n  - {name: k, expression: {sql: \"k\"}}\n";
        BigDecimal exact = new BigDecimal("100000000000000000000000000000000001.5");
        try (OssieEngine engine = OssieEngine.builder()
                        .semanticModelYaml(doc)
                        .jdbcUrl(jdbcUrl())
                        .credentials(user(), password())
                        .build();
                Connection c = engine.openConnection();
                Statement st = c.createStatement();
                ResultSet rs = st.executeQuery("SELECT AVG(\"k\") FROM \"xo\"")) {
            rs.next();
            Object got = rs.getObject(1);
            org.junit.jupiter.api.Assertions.assertTrue(close(got, exact, 6), "AVG gave " + got);
        } catch (SQLException e) {
            // loud: fine
        }
    }

    /** Columns of {@code xw}, each by group {@code g} (rows 1-3, 4-5, 6). */
    private static final Map<String, List<List<String>>> WINDOW_VALUES = Map.of(
            "i", List.of(List.of("1", "2", "4"), List.of("5", "8"), List.of("7")),
            "m", List.of(List.of("1.25", "2.50", "4.75"), List.of("-1.00", "3.00"), List.of("0.10")),
            "w", List.of(List.of("1.25", "2.50", "4.75"), List.of("-1.00", "3.00"), List.of("0.10")));

    /**
     * Windowed STDDEV and VAR, alone and beside AVG, of an INT, a DECIMAL(19, 2) and a DECIMAL(38, 2)
     * are within one unit at their declared scale (at least six places on 0.3) or fail with the clear
     * "would drop decimal places" error. Calcite writes a windowed variance as sums and counts cast
     * to fewer places, and no check of the plan can tell those casts from a common type a user's
     * expression needs ({@link #windowedValuesInACommonTypeFail}), so today they fail on both
     * versions.
     */
    @ParameterizedTest
    @ValueSource(strings = {"0.3.0.dev0", "0.2.0.dev0"})
    void windowedDeviationsKeepTheirFraction(String version) throws Exception {
        boolean legacy = !version.equals("0.3.0.dev0");
        String fields = "  - {name: id, expression: {sql: \"id\"}}\n";
        String doc = legacy
                ? "version: 0.2.0.dev0\nsemantic_model:\n- name: X\n  datasets:\n  - name: xw\n    source: xw\n"
                        + "    primary_key: [id]\n    fields:\n    - name: id\n"
                        + "      expression: {dialects: [{dialect: ANSI_SQL, expression: id}]}\n"
                : "version: 0.3.0.dev0\nname: X\ndatasets:\n- name: xw\n  source: xw\n  primary_key: [id]\n"
                        + "  fields:\n" + fields;
        List<String> wrong = new ArrayList<>();
        try (OssieEngine engine = OssieEngine.builder()
                        .semanticModelYaml(doc)
                        .jdbcUrl(jdbcUrl())
                        .credentials(user(), password())
                        .build();
                Connection viaEngine = engine.openConnection();
                Connection viaFactory = DriverManager.getConnection(
                        factoryUrl(doc), OssieSchemaFactory.connectionProperties(version))) {
            for (String column : List.of("i", "m", "w")) {
                for (String function : List.of("STDDEV_POP", "STDDEV_SAMP", "VAR_POP", "VAR_SAMP")) {
                    for (boolean withAvg : List.of(false, true)) {
                        String over = function + "(\"" + column + "\") OVER (PARTITION BY \"g\")";
                        String sql = "SELECT "
                                + (withAvg ? "AVG(\"" + column + "\") OVER (PARTITION BY \"g\"), " : "")
                                + over + " FROM \"xw\" ORDER BY \"id\"";
                        for (Connection c : List.of(viaEngine, viaFactory)) {
                            String path = c == viaEngine ? "openConnection" : "factory";
                            try (Statement st = c.createStatement();
                                    ResultSet rs = st.executeQuery(sql)) {
                                int at = withAvg ? 2 : 1;
                                // at the result's declared scale (at least 6 on 0.3), whatever places come back
                                int declared = rs.getMetaData().getScale(at);
                                int places = legacy ? declared : Math.max(declared, 6);
                                for (List<String> group : WINDOW_VALUES.get(column)) {
                                    BigDecimal exact = exactAggregate(
                                            function,
                                            group.stream().map(BigDecimal::new).toList());
                                    for (int r = 0; r < group.size(); r++) {
                                        rs.next();
                                        Object got = rs.getObject(at);
                                        boolean right = exact == null ? got == null : within(got, exact, places);
                                        if (!right) {
                                            wrong.add(
                                                    path + " SILENT " + sql + " -> " + got + " (exact " + exact + ")");
                                        }
                                    }
                                }
                            } catch (SQLException | RuntimeException e) {
                                String m = messages(e);
                                boolean clear = m.contains("decimal places") || m.contains("cannot type exactly");
                                if (!clear) wrong.add(path + " LOUD " + sql + " -> " + m.split("\n")[0]);
                            }
                        }
                    }
                }
            }
        }
        assertEquals(List.of(), wrong, version);
    }

    /**
     * Windowed quotients and other values with places, given the common type of a CASE or COALESCE
     * with a DECIMAL(38, 0): no
     * DECIMAL holds both, so each fails with a clear error on every path, as any other quotient
     * does, rather than giving the quotient rounded to a whole number (row 7's mean -0.25 as 0,
     * -1.5 as -2), and so do a windowed STDDEV, a DOUBLE cast to a DECIMAL, or a user's quotient
     * inside a hand-written copy of Calcite's variance, each given that common type.
     */
    @ParameterizedTest
    @ValueSource(strings = {"0.3.0.dev0", "0.2.0.dev0"})
    void windowedValuesInACommonTypeFail(String version) throws Exception {
        boolean legacy = !version.equals("0.3.0.dev0");
        String doc = legacy ? LEGACY_DOC : CURRENT_DOC;
        List<String> queries = List.of(
                "SELECT id, COALESCE(k, SUM(s) OVER () / COUNT(*) OVER ()) FROM xc ORDER BY id",
                "SELECT id, COALESCE(k, AVG(s) OVER ()) FROM xc ORDER BY id",
                "SELECT id, CASE WHEN id > 4 THEN k ELSE s / COUNT(*) OVER () END FROM xc ORDER BY id",
                "SELECT id, CASE WHEN id > 4 THEN k ELSE s / (COUNT(*) OVER () - 5) END FROM xc ORDER BY id",
                "SELECT id, CASE WHEN id > 4 THEN k ELSE s / (1 + 0 * COUNT(*) OVER ()) END FROM xc ORDER BY id",
                "SELECT id, COALESCE(k, STDDEV_POP(s) OVER () * 2) FROM xc ORDER BY id",
                "SELECT id, COALESCE(k, STDDEV_POP(s) OVER () * 1) FROM xc ORDER BY id",
                "SELECT id, COALESCE(k, CAST(SQRT(ABS(s)) AS DECIMAL(10,4)) * 1) FROM xc ORDER BY id",
                "SELECT id, (CAST(SUM(s * s) OVER () AS DECIMAL(38,8))"
                        + " - CASE WHEN id > 4 THEN k ELSE s END / COUNT(*) OVER ()) / COUNT(*) OVER ()"
                        + " FROM xc ORDER BY id");
        List<String> wrong = new ArrayList<>();
        try (OssieEngine engine = OssieEngine.builder()
                        .semanticModelYaml(doc)
                        .jdbcUrl(jdbcUrl())
                        .credentials(user(), password())
                        .build();
                Connection viaEngine = engine.openConnection();
                Connection viaFactory = DriverManager.getConnection(
                        factoryUrl(doc), OssieSchemaFactory.connectionProperties(version))) {
            for (String query : queries) {
                String sql = quote(query);
                Map<String, Rows> paths = new LinkedHashMap<>();
                paths.put("executeSql", () -> rows(engine.executeSql(sql).getRecords()));
                paths.put("openConnection", () -> rows(viaEngine, sql));
                paths.put("factory", () -> rows(viaFactory, sql));
                for (Map.Entry<String, Rows> path : paths.entrySet()) {
                    try {
                        String got = path.getValue().run();
                        wrong.add(path.getKey() + " SILENT: " + query + " -> " + got.replace('\n', ' '));
                    } catch (Exception e) {
                        String m = messages(e);
                        if (!m.contains("decimal places") && !m.contains("cannot type exactly")) {
                            wrong.add(path.getKey() + " UNCLEAR: " + query + " -> " + m.split("\n")[0]);
                        }
                    }
                }
            }
        }
        assertEquals(List.of(), wrong, version);
    }

    /** Whether {@code got} is within one unit in the last of {@code places} places of exact. */
    private static boolean within(Object got, BigDecimal exact, int places) {
        if (got == null) return false;
        BigDecimal value = new BigDecimal(got.toString());
        return value.subtract(exact).abs().compareTo(BigDecimal.ONE.movePointLeft(places)) < 0;
    }

    /** Whether {@code got} is within one unit in its last place, of at least {@code places}, of exact. */
    private static boolean close(Object got, BigDecimal exact, int places) {
        if (got == null) return false;
        BigDecimal value = new BigDecimal(got.toString());
        int scale = Math.max(value.scale(), places);
        return value.subtract(exact).abs().compareTo(BigDecimal.ONE.movePointLeft(scale)) < 0;
    }

    private static BigDecimal exactAggregate(String function, List<BigDecimal> values) {
        java.math.MathContext mc = new java.math.MathContext(50);
        int n = values.size();
        BigDecimal sum = values.stream().reduce(BigDecimal.ZERO, BigDecimal::add);
        BigDecimal mean = sum.divide(BigDecimal.valueOf(n), mc);
        if (function.equals("AVG")) return mean;
        BigDecimal squares = values.stream().map(v -> v.subtract(mean).pow(2)).reduce(BigDecimal.ZERO, BigDecimal::add);
        boolean sample = function.endsWith("SAMP");
        if (sample && n < 2) return null;
        BigDecimal variance = squares.divide(BigDecimal.valueOf(sample ? n - 1 : n), mc);
        return function.startsWith("VAR") ? variance : variance.sqrt(mc);
    }

    private static final Set<String> WIDE = Set.of("k", "w");

    private static boolean readsWideColumn(String sql) {
        return java.util.Arrays.stream(sql.split("[^a-z0-9_]+")).anyMatch(WIDE::contains);
    }

    /** {@code sql} with the table and its columns quoted for the Ossie schema. */
    private static String quote(String sql) {
        return sql.replaceAll("\\bxc\\b", "\"xc\"").replaceAll("(?<![\\w\"])(id|k|w|s|b)(?![\\w\"])", "\"$1\"");
    }

    private static String rows(Connection c, String sql) throws SQLException {
        try (Statement st = c.createStatement();
                ResultSet rs = st.executeQuery(sql)) {
            List<String> rows = new ArrayList<>();
            int columns = rs.getMetaData().getColumnCount();
            while (rs.next()) {
                List<String> row = new ArrayList<>();
                for (int i = 1; i <= columns; i++) row.add(text(rs.getObject(i)));
                rows.add(String.join("|", row));
            }
            return rows.toString();
        }
    }

    private static String rows(List<Map<String, Object>> records) {
        return records.stream()
                .map(r -> String.join(
                        "|",
                        r.values().stream()
                                .map(ExactDecimalComparisonContract::text)
                                .toList()))
                .toList()
                .toString();
    }

    private static String text(Object value) {
        if (value instanceof Number n)
            return new BigDecimal(n.toString()).stripTrailingZeros().toPlainString();
        return String.valueOf(value).toLowerCase(Locale.ROOT);
    }

    private static String messages(Throwable t) {
        StringBuilder all = new StringBuilder();
        for (Throwable c = t; c != null; c = c.getCause())
            all.append(c.getMessage()).append('\n');
        return all.toString();
    }

    private String factoryUrl(String doc) throws Exception {
        Path yaml = Files.writeString(Files.createTempFile(modelDir, "xc-", ".yaml"), doc);
        String credentials =
                user() == null ? "" : ",\"jdbcUser\":\"" + user() + "\",\"jdbcPassword\":\"" + password() + "\"";
        String model = "{\"version\":\"1.0\",\"defaultSchema\":\"X\",\"schemas\":[{\"name\":\"X\","
                + "\"type\":\"custom\",\"factory\":\"bi.saiku.ossie.sql.internal.OssieSchemaFactory\","
                + "\"operand\":{\"ossieYaml\":\"" + yaml + "\",\"jdbcUrl\":\"" + jdbcUrl() + "\"" + credentials
                + "}}]}";
        Path json = Files.writeString(Files.createTempFile(modelDir, "xc-", ".json"), model);
        return "jdbc:calcite:model=" + json + ";caseSensitive=false";
    }
}
