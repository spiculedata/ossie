/*
 *   Copyright 2026 Spicule Ltd
 *   Apache License, Version 2.0.
 */
package bi.saiku.ossie.sql.pushdown;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import bi.saiku.ossie.OssieYamlReader;
import bi.saiku.ossie.sql.OssieEngine;
import bi.saiku.ossie.sql.OssieQuery;
import bi.saiku.ossie.sql.OssieResult;
import java.math.BigDecimal;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestInstance;
import org.junit.jupiter.api.function.Executable;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

/**
 * Arithmetic operators must give Calcite's value, or fail, on every warehouse and through every path
 * that pushes them down: a computed field or metric of a document (0.3 and legacy), raw SQL through
 * {@link OssieEngine#executeSql} and {@link OssieEngine#openConnection}, and a {@code
 * jdbc:calcite:model=} connection built by {@code OssieSchemaFactory}.
 *
 * <ul>
 *   <li>{@code ^} is bitwise XOR, as Calcite parses it, with Calcite's precedence (that of {@code
 *       +}, left-associative). PostgreSQL and DuckDB read {@code ^} as POWER, H2 does not know it,
 *       and MySQL's {@code ^} is unsigned and binds tighter than {@code +}.
 *   <li>Integer divided by integer truncates toward zero in raw SQL and legacy expressions, as in
 *       Calcite; MySQL and DuckDB divide exactly. A {@code 0.3.0.dev0} expression keeps true
 *       division (expression_language.md: "{@code /} is true division").
 *   <li>Division by zero raises an error for integer, DECIMAL and DOUBLE operands, as standard SQL
 *       does; MySQL returns NULL and DuckDB returns NULL or infinity. A NULL divisor still gives NULL.
 * </ul>
 */
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
public abstract class ArithmeticRoundTripContract {

    /** i, j of rows 1..4. */
    private static final Integer[][] IJ = {{-7, 2}, {7, -2}, {5, 3}, {null, 3}};

    private static final String CURRENT_DOC =
            """
            version: 0.3.0.dev0
            name: Arith
            datasets:
            - name: arith_vals
              source: arith_vals
              primary_key: [id]
              fields:
              - {name: id, expression: {sql: "id"}}
              - {name: i, expression: {sql: "i"}}
              - {name: j, expression: {sql: "j"}}
              - {name: z, expression: {sql: "z"}}
              - {name: dx, expression: {sql: "dx"}}
              - {name: dz, expression: {sql: "dz"}}
              - {name: f, expression: {sql: "f"}}
              - {name: fz, expression: {sql: "fz"}}
              - {name: i_xor_j, expression: {sql: "(i + 1) ^ j"}}
              - {name: i_div_j, expression: {sql: "i / j"}}
              - {name: i_div_z, expression: {sql: "i / z"}}
              - {name: dx_div_dz, expression: {sql: "dx / dz"}}
              - {name: f_div_fz, expression: {sql: "f / fz"}}
              metrics:
              - {name: max_xor, expression: {sql: "MAX(i ^ j)"}}
              - {name: sum_i_div_sum_z, expression: {sql: "SUM(i) / SUM(z)"}}
              - {name: sum_f_div_sum_fz, expression: {sql: "SUM(f) / SUM(fz)"}}
            """;

    private static final String LEGACY_DOC =
            """
            version: 0.2.0.dev0
            semantic_model:
            - name: Arith
              datasets:
              - name: arith_vals
                source: arith_vals
                primary_key: [id]
                fields:
                - name: id
                  expression: {dialects: [{dialect: ANSI_SQL, expression: id}]}
              metrics:
              - name: max_xor
                expression: {dialects: [{dialect: ANSI_SQL, expression: "MAX(arith_vals.i ^ arith_vals.j)"}]}
              - name: ratio
                expression: {dialects: [{dialect: ANSI_SQL, expression: "SUM(arith_vals.i) / SUM(arith_vals.j)"}]}
              - name: ratio_twice
                expression:
                  dialects:
                  - {dialect: ANSI_SQL, expression: "(SUM(arith_vals.i) / SUM(arith_vals.j)) * 2"}
              - name: sum_i_div_sum_z
                expression: {dialects: [{dialect: ANSI_SQL, expression: "SUM(arith_vals.i) / SUM(arith_vals.z)"}]}
              - name: sum_f_div_sum_fz
                expression: {dialects: [{dialect: ANSI_SQL, expression: "SUM(arith_vals.f) / SUM(arith_vals.fz)"}]}
            """;

    /** XOR in raw SQL, in the shape Saiku sends (qualified, double-quoted identifiers). */
    private static final String RAW_XOR = "SELECT \"t\".\"id\", \"t\".\"i\" ^ \"t\".\"j\" AS x1,"
            + " (\"t\".\"i\" + 1) ^ \"t\".\"j\" AS x2, \"t\".\"i\" ^ \"t\".\"j\" + 1 AS x3,"
            + " \"t\".\"i\" ^ (\"t\".\"j\" * 3) AS x4, 2 ^ 3 AS x5"
            + " FROM \"arith_vals\" AS \"t\" ORDER BY \"t\".\"id\"";

    /** Integer division in raw SQL. */
    private static final String RAW_DIVISION = "SELECT \"t\".\"id\", \"t\".\"i\" / \"t\".\"j\" AS q,"
            + " (\"t\".\"i\" / \"t\".\"j\") * 2 AS q2,"
            + " CASE WHEN \"t\".\"i\" / \"t\".\"j\" = -3 THEN 1 ELSE 0 END AS is_minus_three,"
            + " -\"t\".\"i\" / 2 AS q3"
            + " FROM \"arith_vals\" AS \"t\" ORDER BY \"t\".\"id\"";

    /** Raw SQL that divides by zero on some row; each must fail. */
    private static final List<String> RAW_DIVISIONS_BY_ZERO = List.of(
            "SELECT \"i\" / \"z\" FROM \"arith_vals\"",
            "SELECT \"dx\" / \"dz\" FROM \"arith_vals\"",
            "SELECT \"f\" / \"fz\" FROM \"arith_vals\"",
            "SELECT \"i\" / (\"z\" * 2) FROM \"arith_vals\"",
            "SELECT \"id\" FROM \"arith_vals\" WHERE \"i\" / \"z\" > 0",
            "SELECT SUM(\"i\") / SUM(\"z\") FROM \"arith_vals\"");

    /** Raw SQL that divides a NULL dividend by zero: NULL, no error, as in standard SQL. */
    private static final String RAW_NULL_BY_ZERO = "SELECT \"t\".\"i\" / \"t\".\"z\", \"t\".\"dx\" / \"t\".\"dz\","
            + " \"t\".\"f\" / \"t\".\"fz\", SUM(\"t\".\"i\") / SUM(\"t\".\"z\")"
            + " FROM \"arith_vals\" AS \"t\" WHERE \"t\".\"id\" = 4 GROUP BY \"t\".\"i\", \"t\".\"z\","
            + " \"t\".\"dx\", \"t\".\"dz\", \"t\".\"f\", \"t\".\"fz\"";

    /** Raw SQL that guards its divisor or divides by a non-zero value: all four rows, no error. */
    private static final String RAW_SAFE_DIVISIONS = "SELECT \"t\".\"id\", \"t\".\"i\" / NULLIF(\"t\".\"z\", 0),"
            + " \"t\".\"f\" / \"t\".\"j\", \"t\".\"dx\" / 2 FROM \"arith_vals\" AS \"t\" ORDER BY \"t\".\"id\"";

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

    /** The warehouse's name for a double-precision column type. */
    protected String doubleType() {
        return "DOUBLE PRECISION";
    }

    @BeforeAll
    void seed() throws SQLException {
        try (Connection c = DriverManager.getConnection(jdbcUrl(), user(), password());
                Statement st = c.createStatement()) {
            st.execute("DROP TABLE IF EXISTS arith_vals");
            st.execute("CREATE TABLE arith_vals (id INT, i INT, j INT, z INT, dx DECIMAL(10,2), dz DECIMAL(10,2), f "
                    + doubleType() + ", fz " + doubleType() + ")");
            st.execute("INSERT INTO arith_vals VALUES (1, -7, 2, 0, 2.50, 0.00, 2.5, 0.0)");
            st.execute("INSERT INTO arith_vals VALUES (2, 7, -2, 0, -2.50, 0.00, -2.5, 0.0)");
            st.execute("INSERT INTO arith_vals VALUES (3, 5, 3, 0, 1.00, 0.00, 1.0, 0.0)");
            st.execute("INSERT INTO arith_vals VALUES (4, NULL, 3, 0, NULL, 0.00, NULL, 0.0)");
        }
    }

    // ---- ^ (bitwise XOR) ----

    @ParameterizedTest
    @ValueSource(strings = {"0.3.0.dev0", "0.2.0.dev0"})
    void rawSqlXorIsBitwiseXor(String version) throws Exception {
        List<List<Object>> expected = new ArrayList<>();
        for (int r = 0; r < IJ.length; r++) {
            Integer i = IJ[r][0];
            int j = IJ[r][1];
            expected.add(Arrays.asList(
                    (long) r + 1,
                    i == null ? null : (long) (i ^ j),
                    i == null ? null : (long) ((i + 1) ^ j),
                    i == null ? null : (long) ((i ^ j) + 1),
                    i == null ? null : (long) (i ^ (j * 3)),
                    (long) (2 ^ 3)));
        }
        assertOnEveryRawPath(version, RAW_XOR, expected);
    }

    @ParameterizedTest
    @ValueSource(strings = {"0.3.0.dev0", "0.2.0.dev0"})
    void documentXorIsBitwiseXor(String version) throws Exception {
        boolean current = version.equals("0.3.0.dev0");
        try (OssieEngine engine = engine(current ? CURRENT_DOC : LEGACY_DOC)) {
            if (current) {
                List<Object> xors = column(engine.execute(byId("i_xor_j")), 1);
                assertEquals(Arrays.asList((long) (-6 ^ 2), (long) (8 ^ -2), (long) (6 ^ 3), null), xors);
            }
            String metric = current ? "arith_vals.max_xor" : "max_xor";
            OssieResult max = engine.execute(OssieQuery.builder()
                    .factDataset("arith_vals")
                    .values(metric)
                    .build());
            assertEquals(6L, longValue(max.getRecords().get(0).get(metric)));
        }
    }

    // ---- integer division ----

    @ParameterizedTest
    @ValueSource(strings = {"0.3.0.dev0", "0.2.0.dev0"})
    void rawSqlIntegerDivisionTruncatesTowardZero(String version) throws Exception {
        List<List<Object>> expected = new ArrayList<>();
        for (int r = 0; r < IJ.length; r++) {
            Integer i = IJ[r][0];
            int j = IJ[r][1];
            expected.add(Arrays.asList(
                    (long) r + 1,
                    i == null ? null : (long) (i / j),
                    i == null ? null : (long) ((i / j) * 2),
                    i != null && i / j == -3 ? 1L : 0L,
                    i == null ? null : (long) (-i / 2)));
        }
        assertOnEveryRawPath(version, RAW_DIVISION, expected);
    }

    @Test
    void legacyMetricIntegerDivisionTruncatesTowardZero() throws Exception {
        try (OssieEngine engine = engine(LEGACY_DOC)) {
            OssieResult ratios = engine.execute(OssieQuery.builder()
                    .factDataset("arith_vals")
                    .values("ratio")
                    .values("ratio_twice")
                    .build());
            Map<String, Object> r = ratios.getRecords().get(0);
            // SUM(i) = 5, SUM(j) = 6: 5 / 6 is 0, and so is (5 / 6) * 2
            assertEquals(0L, longValue(r.get("ratio")));
            assertEquals(0L, longValue(r.get("ratio_twice")));
        }
    }

    @Test
    void currentDocumentDivisionStaysTrueDivision() throws Exception {
        try (OssieEngine engine = engine(CURRENT_DOC)) {
            List<Object> quotients = column(engine.execute(byId("i_div_j")), 1);
            List<BigDecimal> expected =
                    Arrays.asList(new BigDecimal("-3.5"), new BigDecimal("-3.5"), new BigDecimal("1.6666"), null);
            for (int r = 0; r < expected.size(); r++) {
                Object q = quotients.get(r);
                if (expected.get(r) == null) {
                    assertEquals(null, q);
                } else {
                    BigDecimal actual = new BigDecimal(q.toString()).setScale(4, java.math.RoundingMode.DOWN);
                    assertEquals(0, expected.get(r).compareTo(actual), "row " + (r + 1) + ": " + q);
                }
            }
        }
    }

    // ---- division by zero ----

    @ParameterizedTest
    @ValueSource(strings = {"0.3.0.dev0", "0.2.0.dev0"})
    void rawSqlDivisionByZeroFails(String version) throws Exception {
        String doc = version.equals("0.3.0.dev0") ? CURRENT_DOC : LEGACY_DOC;
        try (OssieEngine engine = engine(doc)) {
            for (String sql : RAW_DIVISIONS_BY_ZERO) {
                assertDivisionByZero(() -> engine.executeSql(sql).getRecords(), "executeSql: " + sql);
                try (Connection c = engine.openConnection()) {
                    assertDivisionByZero(() -> rows(c, sql), "openConnection: " + sql);
                }
            }
        }
        try (Connection c = DriverManager.getConnection(factoryUrl(doc))) {
            for (String sql : RAW_DIVISIONS_BY_ZERO) {
                assertDivisionByZero(() -> rows(c, sql), "OssieSchemaFactory: " + sql);
            }
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {"0.3.0.dev0", "0.2.0.dev0"})
    void documentDivisionByZeroFails(String version) throws Exception {
        boolean current = version.equals("0.3.0.dev0");
        String prefix = current ? "arith_vals." : "";
        try (OssieEngine engine = engine(current ? CURRENT_DOC : LEGACY_DOC)) {
            // legacy dataset fields are columns, so only 0.3 documents have computed fields
            List<String> fields = current ? List.of("i_div_z", "dx_div_dz", "f_div_fz") : List.of();
            for (String field : fields) {
                assertDivisionByZero(() -> engine.execute(byId(field)), "field " + field);
            }
            for (String metric : List.of("sum_i_div_sum_z", "sum_f_div_sum_fz")) {
                OssieQuery query = OssieQuery.builder()
                        .factDataset("arith_vals")
                        .values(prefix + metric)
                        .build();
                assertDivisionByZero(() -> engine.execute(query), "metric " + metric);
            }
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {"0.3.0.dev0", "0.2.0.dev0"})
    void guardedOrNonZeroDivisorsDoNotFail(String version) throws Exception {
        String doc = version.equals("0.3.0.dev0") ? CURRENT_DOC : LEGACY_DOC;
        try (OssieEngine engine = engine(doc)) {
            List<Map<String, Object>> records =
                    engine.executeSql(RAW_SAFE_DIVISIONS).getRecords();
            assertEquals(4, records.size());
            for (Map<String, Object> r : records) {
                assertEquals(null, new ArrayList<>(r.values()).get(1), "i / NULLIF(z, 0)");
            }
            List<Object> fOverJ = records.stream()
                    .map(r -> new ArrayList<>(r.values()).get(2))
                    .toList();
            assertEquals(1.25, ((Number) fOverJ.get(0)).doubleValue(), 1e-9);
            assertEquals(null, fOverJ.get(3));
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {"0.3.0.dev0", "0.2.0.dev0"})
    void nullDividedByZeroIsNull(String version) throws Exception {
        assertOnEveryRawPath(version, RAW_NULL_BY_ZERO, List.of(Arrays.asList(null, null, null, null)));
    }

    // ---- helpers ----

    private void assertOnEveryRawPath(String version, String sql, List<List<Object>> expected) throws Exception {
        String doc = version.equals("0.3.0.dev0") ? CURRENT_DOC : LEGACY_DOC;
        try (OssieEngine engine = engine(doc)) {
            assertEquals(expected, rows(engine.executeSql(sql)), "executeSql");
            try (Connection c = engine.openConnection()) {
                assertEquals(expected, rows(c, sql), "openConnection");
            }
        }
        try (Connection c = DriverManager.getConnection(factoryUrl(doc))) {
            assertEquals(expected, rows(c, sql), "OssieSchemaFactory");
        }
    }

    /** {@code action} fails, and some exception in its cause chain reports a division by zero. */
    private static void assertDivisionByZero(Executable action, String what) {
        Throwable thrown = assertThrows(Throwable.class, action, what + " returned a value");
        StringBuilder messages = new StringBuilder();
        for (Throwable t = thrown; t != null; t = t.getCause()) {
            messages.append(t.getMessage()).append(" | ");
        }
        assertTrue(
                messages.toString().toLowerCase(Locale.ROOT).contains("division by zero"),
                what + " failed without reporting a division by zero: " + messages);
    }

    private static OssieQuery byId(String field) {
        return OssieQuery.builder()
                .factDataset("arith_vals")
                .rows("arith_vals", "id")
                .rows("arith_vals", field)
                .sortByField("arith_vals", "id", "ASC")
                .build();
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
        Path yaml = Files.writeString(Files.createTempFile(modelDir, "arith-", ".yaml"), doc);
        String credentials =
                user() == null ? "" : ",\"jdbcUser\":\"" + user() + "\",\"jdbcPassword\":\"" + password() + "\"";
        String model = "{\"version\":\"1.0\",\"defaultSchema\":\"Arith\",\"schemas\":[{\"name\":\"Arith\","
                + "\"type\":\"custom\",\"factory\":\"bi.saiku.ossie.sql.internal.OssieSchemaFactory\","
                + "\"operand\":{\"ossieYaml\":\"" + yaml + "\",\"jdbcUrl\":\"" + jdbcUrl() + "\"" + credentials
                + "}}]}";
        Path json = Files.writeString(Files.createTempFile(modelDir, "arith-", ".json"), model);
        // 0.3 documents need the Ossie type system on the connection, as OssieEngine sets it
        String typeSystem =
                "0.3.0.dev0".equals(new OssieYamlReader().readString(doc).getVersion())
                        ? ";typeSystem=bi.saiku.ossie.sql.internal.OssieTypeSystem#INSTANCE"
                        : "";
        return "jdbc:calcite:model=" + json + ";caseSensitive=false" + typeSystem;
    }

    private static List<List<Object>> rows(Connection c, String sql) throws SQLException {
        try (Statement st = c.createStatement();
                ResultSet rs = st.executeQuery(sql)) {
            int n = rs.getMetaData().getColumnCount();
            List<List<Object>> rows = new ArrayList<>();
            while (rs.next()) {
                List<Object> row = new ArrayList<>();
                for (int k = 1; k <= n; k++) row.add(longValue(rs.getObject(k)));
                rows.add(row);
            }
            return rows;
        }
    }

    private static List<List<Object>> rows(OssieResult result) {
        List<List<Object>> rows = new ArrayList<>();
        for (Map<String, Object> r : result.getRecords()) {
            rows.add(r.values().stream()
                    .map(ArithmeticRoundTripContract::longValue)
                    .toList());
        }
        return rows;
    }

    private static List<Object> column(OssieResult result, int index) {
        return rows(result).stream().map(r -> r.get(index)).toList();
    }

    /** Integral numbers as Long (warehouses differ in INT/BIGINT), anything else as is. */
    private static Object longValue(Object v) {
        if (v instanceof Integer || v instanceof Long || v instanceof Short || v instanceof Byte) {
            return ((Number) v).longValue();
        }
        return v;
    }
}
