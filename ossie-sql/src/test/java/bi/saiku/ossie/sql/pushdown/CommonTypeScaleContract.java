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
import java.util.Map;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.TestInstance;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

/**
 * Where Calcite gives two exact numbers a common DECIMAL type ({@code COALESCE}, {@code CASE},
 * {@code NULLIF}, {@code UNION}, {@code IN} lists, {@code VALUES}), the type has at most the type
 * system's precision (38, or 19 on a 19-digit connection) and keeps integer digits by dropping
 * decimal places: {@code COALESCE(k, 1.5)} on a {@code DECIMAL(38, 0)} column, or on a BIGINT under
 * 19 digits, would round {@code 1.5}. Each query must return the exact value or fail with an error
 * that says decimal places would be dropped, on every path.
 */
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
public abstract class CommonTypeScaleContract {

    private static final String CURRENT_DOC =
            """
            version: 0.3.0.dev0
            name: Ct
            datasets:
            - name: ct
              source: ct
              primary_key: [id]
              fields:
              - {name: id, expression: {sql: "id"}}
            - name: cx
              source: cx
              primary_key: [id]
              fields:
              - {name: id, expression: {sql: "id"}}
            """;

    private static final String LEGACY_DOC =
            """
            version: 0.2.0.dev0
            semantic_model:
            - name: Ct
              datasets:
              - name: ct
                source: ct
                primary_key: [id]
                fields:
                - name: id
                  expression: {dialects: [{dialect: ANSI_SQL, expression: id}]}
              - name: cx
                source: cx
                primary_key: [id]
                fields:
                - name: id
                  expression: {dialects: [{dialect: ANSI_SQL, expression: id}]}
            """;

    /** The queries and their exact single values: row 1 has values, row 2 NULLs. */
    private static final Map<String, String> QUERIES = new LinkedHashMap<>();

    /**
     * Queries with no narrowing common type, next to unrelated fractions: they must run, unless a
     * 19-digit connection cannot read the DECIMAL(38, s) columns at all.
     */
    private static final Map<String, String> MUST_RUN = new LinkedHashMap<>();

    static {
        String one = " FROM \"ct\" WHERE \"id\" = 1";
        String two = " FROM \"ct\" WHERE \"id\" = 2";
        QUERIES.put("SELECT COALESCE(\"k\", 1.5)" + two, "1.5");
        QUERIES.put("SELECT COALESCE(\"k\", 1.5)" + one, "1");
        QUERIES.put("SELECT COALESCE(\"b\", 1.5)" + two, "1.5");
        QUERIES.put("SELECT COALESCE(\"i\", 1.5)" + two, "1.5");
        QUERIES.put("SELECT CASE WHEN \"id\" = 1 THEN 1.5 ELSE \"k\" END" + one, "1.5");
        QUERIES.put("SELECT CASE WHEN \"id\" = 1 THEN 1.5 ELSE \"b\" END" + one, "1.5");
        QUERIES.put("SELECT NULLIF(1.5, \"k\")" + one, "1.5");
        QUERIES.put("SELECT NULLIF(1.5, \"b\")" + one, "1.5");
        QUERIES.put("SELECT COALESCE(\"w10\", \"w2\")" + one, "0.1234567891");
        QUERIES.put("SELECT COALESCE(\"w2\", \"w10\")" + two, "NULL");
        QUERIES.put("SELECT CASE WHEN \"id\" = 1 THEN \"w10\" ELSE \"w2\" END" + one, "0.1234567891");
        QUERIES.put(
                "SELECT MAX(\"v\") FROM (SELECT \"k\" AS \"v\"" + one + " UNION ALL SELECT 1.5" + one + ") t", "1.5");
        QUERIES.put(
                "SELECT MAX(\"v\") FROM (SELECT \"b\" AS \"v\"" + one + " UNION ALL SELECT 1.5" + one + ") t", "1.5");
        QUERIES.put(
                "SELECT MIN(\"v\") FROM (SELECT \"w2\" AS \"v\"" + one + " UNION SELECT \"w10\"" + one + ") t",
                "0.1234567891");
        QUERIES.put("SELECT COUNT(*) FROM \"ct\" WHERE \"k\" IN (1.5, 2.5)", "0");
        QUERIES.put("SELECT COUNT(*) FROM \"ct\" WHERE \"b\" IN (1.5, 2.5)", "0");
        QUERIES.put("SELECT COUNT(*) FROM \"ct\" WHERE \"w2\" IN (1.25, 0.1234567891)", "1");
        QUERIES.put("SELECT COUNT(*) FROM \"ct\" WHERE \"w10\" IN (1.25, 0.1234567891)", "1");
        QUERIES.put("SELECT MAX(\"v\") FROM (VALUES (1.5), (CAST(1 AS BIGINT))) AS t(\"v\")", "1.5");
        QUERIES.put("SELECT MIN(\"v\") FROM (VALUES (CAST(1 AS BIGINT)), (0.25)) AS t(\"v\")", "0.25");
        // where Calcite drops the CASE, or the common type is a subquery's, VALUES' or a CAST's
        String x1 = " FROM \"cx\" WHERE \"id\" = 1";
        String x2 = " FROM \"cx\" WHERE \"id\" = 2";
        QUERIES.put("SELECT COUNT(*) FROM \"cx\" WHERE \"w10\" IN (SELECT \"w2\" FROM \"cx\")", "1");
        QUERIES.put("SELECT COUNT(*) FROM \"cx\" WHERE \"w2\" IN (SELECT \"w10\" FROM \"cx\")", "1");
        QUERIES.put("SELECT COALESCE(\"nn10\", \"w2\")" + x1, "0.1234567891");
        QUERIES.put("SELECT CASE WHEN TRUE THEN \"w10\" ELSE \"w2\" END" + x1, "0.1234567891");
        QUERIES.put("SELECT CASE WHEN 1 = 1 THEN \"w10\" ELSE \"w2\" END" + x1, "0.1234567891");
        QUERIES.put("SELECT COUNT(*) FROM \"cx\" WHERE \"k\" IN (SELECT * FROM (VALUES (1.5), (2.5)) v(x))", "0");
        QUERIES.put("SELECT COALESCE(\"k\", CAST('1.5' AS DECIMAL(2,1)))" + x2, "1.5");
        QUERIES.put("SELECT CASE WHEN \"id\" = 2 THEN CAST('0.25' AS DECIMAL(3,2)) ELSE \"k\" END" + x2, "0.25");
        MUST_RUN.put("SELECT COALESCE(SUM(\"k\"), 0) FROM \"cx\" WHERE \"d\" > 0.5", "6");
        MUST_RUN.put("SELECT SUM(CASE WHEN \"d\" > 0.5 THEN \"k\" ELSE 0 END) FROM \"cx\"", "6");
        MUST_RUN.put("SELECT SUM(CASE WHEN \"id\" = 1 THEN \"k\" ELSE 2 END) FROM \"cx\" WHERE \"d\" > 1.5", "3");
        MUST_RUN.put("SELECT SUM(COALESCE(\"w2\", 0)) FROM \"cx\" WHERE \"w10\" > 0.001", "3.87");
        MUST_RUN.put("SELECT COALESCE(\"k\", 0) + 0.5" + x2, "0.5");
        MUST_RUN.put("SELECT COALESCE(SUM(\"k\"), 0) FROM \"cx\" HAVING AVG(\"d\") > 0.25", "9");
        MUST_RUN.put(
                "SELECT SUM(\"v\") FROM (SELECT \"k\" AS \"v\" FROM \"cx\" WHERE \"d\" > 0.5"
                        + " UNION ALL SELECT 0 FROM \"cx\" WHERE \"id\" = 1) x",
                "6");
        MUST_RUN.put("SELECT COALESCE(\"k\", 1) FROM \"cx\" WHERE \"d\" < 1.25", "3");
    }

    @TempDir
    Path modelDir;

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
            st.execute("DROP TABLE IF EXISTS ct");
            st.execute("CREATE TABLE ct (id INT, k DECIMAL(38,0), b BIGINT, i INT, w2 DECIMAL(38,2),"
                    + " w10 DECIMAL(38,10))");
            st.execute("INSERT INTO ct VALUES (1, 1, 1, 1, 1.25, 0.1234567891)");
            st.execute("INSERT INTO ct VALUES (2, NULL, NULL, NULL, NULL, NULL)");
            st.execute("DROP TABLE IF EXISTS cx");
            st.execute("CREATE TABLE cx (id INT, k DECIMAL(38,0), w2 DECIMAL(38,2), w10 DECIMAL(38,10),"
                    + " d DECIMAL(10,2), nn10 DECIMAL(38,10) NOT NULL)");
            st.execute("INSERT INTO cx VALUES (1, 1, 1.25, 0.1234567891, 12.34, 0.1234567891)");
            st.execute("INSERT INTO cx VALUES (2, NULL, NULL, NULL, NULL, 0.5)");
            st.execute("INSERT INTO cx VALUES (3, 5, 2.50, 2.5, 2.50, 2.5)");
            st.execute("INSERT INTO cx VALUES (4, 3, 0.12, 7, 0.12, 7)");
        }
    }

    private interface Query {
        Object run() throws Exception;
    }

    @ParameterizedTest
    @ValueSource(strings = {"0.3.0.dev0", "0.2.0.dev0"})
    void commonTypesKeepDecimalPlacesOrFail(String version) throws Exception {
        String doc = version.equals("0.3.0.dev0") ? CURRENT_DOC : LEGACY_DOC;
        List<String> wrong = new ArrayList<>();
        try (OssieEngine engine = OssieEngine.builder()
                        .semanticModelYaml(doc)
                        .jdbcUrl(jdbcUrl())
                        .credentials(user(), password())
                        .build();
                Connection viaEngine = engine.openConnection();
                Connection viaFactory = DriverManager.getConnection(
                        factoryUrl(doc), OssieSchemaFactory.connectionProperties(version))) {
            Map<String, String> all = new LinkedHashMap<>(QUERIES);
            all.putAll(MUST_RUN);
            for (Map.Entry<String, String> q : all.entrySet()) {
                String sql = q.getKey();
                Map<String, Query> paths = new LinkedHashMap<>();
                paths.put("executeSql", () -> engine.executeSql(sql)
                        .getRecords()
                        .get(0)
                        .values()
                        .iterator()
                        .next());
                paths.put("openConnection", () -> first(viaEngine, sql));
                paths.put("factory", () -> first(viaFactory, sql));
                for (Map.Entry<String, Query> path : paths.entrySet()) {
                    String outcome = outcome(path.getValue(), q.getValue());
                    System.out.println("CTS " + getClass().getSimpleName() + " " + version + " " + path.getKey() + " | "
                            + sql + " | " + outcome);
                    boolean mustRun = MUST_RUN.containsKey(sql);
                    if (outcome.startsWith("WRONG")
                            || outcome.startsWith("ERROR(unclear)")
                            || (mustRun && outcome.startsWith("ERROR") && !outcome.contains("cannot type exactly"))) {
                        wrong.add(path.getKey() + ": " + sql + " -> " + outcome);
                    }
                }
            }
        }
        assertEquals(List.of(), wrong, version);
    }

    /** "OK", "WRONG <value>", "ERROR(clear) ..." or "ERROR(unclear) ...". */
    private static String outcome(Query query, String expected) {
        Object value;
        try {
            value = query.run();
        } catch (Exception e) {
            String message = messages(e);
            boolean clear = message.contains("decimal places") || message.contains("cannot type exactly");
            return (clear ? "ERROR(clear) " : "ERROR(unclear) ") + firstLine(rootMessage(e));
        }
        if (expected.equals("NULL")) return value == null ? "OK" : "WRONG " + value;
        if (value == null) return "WRONG null";
        BigDecimal actual = new BigDecimal(value.toString());
        return actual.compareTo(new BigDecimal(expected)) == 0 ? "OK " + value : "WRONG " + value;
    }

    private static String firstLine(String s) {
        return s.split("\n")[0];
    }

    private static String messages(Throwable t) {
        StringBuilder all = new StringBuilder();
        for (Throwable c = t; c != null; c = c.getCause())
            all.append(c.getMessage()).append('\n');
        return all.toString();
    }

    private static String rootMessage(Throwable t) {
        while (t.getCause() != null) t = t.getCause();
        return String.valueOf(t.getMessage());
    }

    private static Object first(Connection c, String sql) throws SQLException {
        try (Statement st = c.createStatement();
                ResultSet rs = st.executeQuery(sql)) {
            rs.next();
            return rs.getObject(1);
        }
    }

    private String factoryUrl(String doc) throws Exception {
        Path yaml = Files.writeString(Files.createTempFile(modelDir, "ct-", ".yaml"), doc);
        String credentials =
                user() == null ? "" : ",\"jdbcUser\":\"" + user() + "\",\"jdbcPassword\":\"" + password() + "\"";
        String model = "{\"version\":\"1.0\",\"defaultSchema\":\"Ct\",\"schemas\":[{\"name\":\"Ct\","
                + "\"type\":\"custom\",\"factory\":\"bi.saiku.ossie.sql.internal.OssieSchemaFactory\","
                + "\"operand\":{\"ossieYaml\":\"" + yaml + "\",\"jdbcUrl\":\"" + jdbcUrl() + "\"" + credentials
                + "}}]}";
        Path json = Files.writeString(Files.createTempFile(modelDir, "ct-", ".json"), model);
        return "jdbc:calcite:model=" + json + ";caseSensitive=false";
    }
}
