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
import java.util.function.Consumer;
import org.apache.calcite.runtime.Hook;
import org.junit.jupiter.api.Assumptions;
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
              - {name: z2, expression: {sql: "z2"}}
              - {name: dx, expression: {sql: "dx"}}
              - {name: dz, expression: {sql: "dz"}}
              - {name: f, expression: {sql: "f"}}
              - {name: fz, expression: {sql: "fz"}}
              - {name: i_xor_j, expression: {sql: "(i + 1) ^ j"}}
              - {name: i_div_j, expression: {sql: "i / j"}}
              - {name: i_div_z, expression: {sql: "i / z"}}
              - {name: dx_div_dz, expression: {sql: "dx / dz"}}
              - {name: f_div_fz, expression: {sql: "f / fz"}}
              - {name: safe_ratio, expression: {sql: "CASE WHEN z2 <> 0 THEN i / z2 ELSE 0 END"}}
              - {name: i_mod_z, expression: {sql: "MOD(i, z)"}}
              metrics:
              - {name: max_xor, expression: {sql: "MAX(i ^ j)"}}
              - {name: sum_i_div_sum_z, expression: {sql: "SUM(i) / SUM(z)"}}
              - {name: sum_f_div_sum_fz, expression: {sql: "SUM(f) / SUM(fz)"}}
              - {name: row_safe_sum, expression: {sql: "SUM(CASE WHEN z2 <> 0 THEN i / z2 END)"}}
              - {name: row_safe_avg, expression: {sql: "AVG(CASE WHEN z2 <> 0 THEN f / z2 END)"}}
              - {name: mod_sum_i_sum_z, expression: {sql: "MOD(SUM(i), SUM(z))"}}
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
              - name: row_safe_sum
                expression:
                  dialects:
                  - {dialect: ANSI_SQL, expression: "SUM(CASE WHEN arith_vals.z2 <> 0 THEN arith_vals.i / arith_vals.z2 END)"}
              - name: row_safe_avg
                expression:
                  dialects:
                  - {dialect: ANSI_SQL, expression: "AVG(CASE WHEN arith_vals.z2 <> 0 THEN arith_vals.f / arith_vals.z2 END)"}
              - name: mod_sum_i_sum_z
                expression: {dialects: [{dialect: ANSI_SQL, expression: "MOD(SUM(arith_vals.i), SUM(arith_vals.z))"}]}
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
            "SELECT SUM(\"i\") / SUM(\"z\") FROM \"arith_vals\"",
            // every row passes z = 0, so the division runs whichever conjunct a warehouse tests first
            "SELECT \"id\" FROM \"arith_vals\" WHERE \"i\" / \"z\" <> 99 AND \"z\" = 0",
            "SELECT MOD(\"i\", \"z\") FROM \"arith_vals\"",
            "SELECT MOD(\"dx\", \"dz\") FROM \"arith_vals\"",
            "SELECT MOD(SUM(\"i\"), SUM(\"z\")) FROM \"arith_vals\"");

    /**
     * Divisions inside aggregates whose zero divisors (z2 of rows 1 and 4) a CASE or a FILTER keeps
     * out. Calcite turns {@code AGG(CASE WHEN c THEN x END)} into {@code AGG(x) FILTER (WHERE c)}.
     */
    private static final String RAW_GUARDED_AGGREGATES = "SELECT"
            + " SUM(CASE WHEN \"z2\" <> 0 THEN \"i\" / \"z2\" END),"
            + " COUNT(CASE WHEN \"z2\" <> 0 THEN \"i\" / \"z2\" END),"
            + " MAX(CASE WHEN \"z2\" <> 0 THEN \"f\" / \"z2\" END),"
            + " AVG(CASE WHEN \"z2\" <> 0 THEN \"f\" / \"z2\" END),"
            + " SUM(\"i\" / \"z2\") FILTER (WHERE \"z2\" <> 0),"
            + " AVG(\"f\" / \"z2\") FILTER (WHERE \"z2\" <> 0),"
            + " SUM(CASE WHEN \"z2\" > 0 THEN \"i\" / \"z2\" ELSE 0 END),"
            + " SUM(CASE WHEN \"z2\" <> 0 THEN MOD(\"i\", \"z2\") END),"
            + " SUM(MOD(\"i\", \"z2\")) FILTER (WHERE \"z2\" <> 0)"
            + " FROM \"arith_vals\"";

    /**
     * The values of {@link #RAW_GUARDED_AGGREGATES}: rows 2 and 3 divide 7 / 2 and 5 / 3, -2.5 / 2 and
     * 1.0 / 3; MOD(7, 2) + MOD(5, 3) = 3.
     */
    private static final double[] GUARDED_AGGREGATES = {
        4, 2, 1.0 / 3, (-1.25 + 1.0 / 3) / 2, 4, (-1.25 + 1.0 / 3) / 2, 4, 3, 3
    };

    /**
     * A cast of a string to INTEGER that fails for rows 1 and 4 ('x', 'y'), inside aggregates whose
     * CASE or FILTER keeps those rows out: 12 + 30.
     */
    private static final String RAW_GUARDED_CASTS = "SELECT"
            + " SUM(CASE WHEN \"z2\" <> 0 THEN CAST(\"s\" AS INTEGER) END),"
            + " MAX(CASE WHEN \"z2\" <> 0 THEN CAST(\"s\" AS INTEGER) END),"
            + " SUM(CAST(\"s\" AS INTEGER)) FILTER (WHERE \"z2\" <> 0)"
            + " FROM \"arith_vals\"";

    /** A division whose zero divisor the other conjunct or disjunct of a WHERE keeps out. */
    private static final List<String> RAW_GUARDED_FILTERS = List.of(
            "SELECT \"id\" FROM \"arith_vals\" WHERE \"i\" / \"z2\" <> 99 AND \"z2\" <> 0 ORDER BY \"id\"",
            "SELECT \"id\" FROM \"arith_vals\" WHERE \"z2\" <> 0 AND \"i\" / \"z2\" <> 99 ORDER BY \"id\"");

    /** Raw SQL that divides a NULL dividend by zero: NULL, no error, as in standard SQL. */
    private static final String RAW_NULL_BY_ZERO = "SELECT \"t\".\"i\" / \"t\".\"z\", \"t\".\"dx\" / \"t\".\"dz\","
            + " \"t\".\"f\" / \"t\".\"fz\", SUM(\"t\".\"i\") / SUM(\"t\".\"z\"), MOD(\"t\".\"i\", \"t\".\"z\")"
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

    /** The warehouse's unsigned BIGINT and INTEGER types, or null if it has none. */
    protected String[] unsignedTypes() {
        return null;
    }

    @BeforeAll
    void seed() throws SQLException {
        try (Connection c = DriverManager.getConnection(jdbcUrl(), user(), password());
                Statement st = c.createStatement()) {
            st.execute("DROP TABLE IF EXISTS arith_vals");
            st.execute("CREATE TABLE arith_vals (id INT, i INT, j INT, z INT, dx DECIMAL(10,2), dz DECIMAL(10,2), f "
                    + doubleType() + ", fz " + doubleType() + ", z2 INT, s VARCHAR(10))");
            st.execute("INSERT INTO arith_vals VALUES (1, -7, 2, 0, 2.50, 0.00, 2.5, 0.0, 0, 'x')");
            st.execute("INSERT INTO arith_vals VALUES (2, 7, -2, 0, -2.50, 0.00, -2.5, 0.0, 2, '12')");
            st.execute("INSERT INTO arith_vals VALUES (3, 5, 3, 0, 1.00, 0.00, 1.0, 0.0, 3, '30')");
            st.execute("INSERT INTO arith_vals VALUES (4, NULL, 3, 0, NULL, 0.00, NULL, 0.0, 0, 'y')");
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
            List<String> fields = current ? List.of("i_div_z", "dx_div_dz", "f_div_fz", "i_mod_z") : List.of();
            for (String field : fields) {
                assertDivisionByZero(() -> engine.execute(byId(field)), "field " + field);
            }
            for (String metric : List.of("sum_i_div_sum_z", "sum_f_div_sum_fz", "mod_sum_i_sum_z")) {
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
        assertOnEveryRawPath(version, RAW_NULL_BY_ZERO, List.of(Arrays.asList(null, null, null, null, null)));
    }

    // ---- divisions a CASE, FILTER or WHERE keeps from zero ----

    @ParameterizedTest
    @ValueSource(strings = {"0.3.0.dev0", "0.2.0.dev0"})
    void rawSqlGuardedDivisionsInsideAggregatesDoNotFail(String version) throws Exception {
        String doc = version.equals("0.3.0.dev0") ? CURRENT_DOC : LEGACY_DOC;
        try (OssieEngine engine = engine(doc)) {
            assertNumbers(GUARDED_AGGREGATES, rows(engine.executeSql(RAW_GUARDED_AGGREGATES)), "executeSql");
            try (Connection c = engine.openConnection()) {
                assertNumbers(GUARDED_AGGREGATES, rows(c, RAW_GUARDED_AGGREGATES), "openConnection");
            }
        }
        try (Connection c = DriverManager.getConnection(factoryUrl(doc))) {
            assertNumbers(GUARDED_AGGREGATES, rows(c, RAW_GUARDED_AGGREGATES), "OssieSchemaFactory");
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {"0.3.0.dev0", "0.2.0.dev0"})
    void rawSqlGuardedCastsInsideAggregatesDoNotFail(String version) throws Exception {
        String doc = version.equals("0.3.0.dev0") ? CURRENT_DOC : LEGACY_DOC;
        double[] expected = {42, 30, 42};
        try (OssieEngine engine = engine(doc)) {
            assertNumbers(expected, rows(engine.executeSql(RAW_GUARDED_CASTS)), "executeSql");
            try (Connection c = engine.openConnection()) {
                assertNumbers(expected, rows(c, RAW_GUARDED_CASTS), "openConnection");
            }
        }
        try (Connection c = DriverManager.getConnection(factoryUrl(doc))) {
            assertNumbers(expected, rows(c, RAW_GUARDED_CASTS), "OssieSchemaFactory");
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {"0.3.0.dev0", "0.2.0.dev0"})
    void rawSqlGuardedLogarithmsInsideAggregatesDoNotFail(String version) throws Exception {
        // LN and SQRT of a negative number fail on PostgreSQL and DuckDB; the CASE keeps row 2 out
        String sql = "SELECT SUM(CASE WHEN \"f\" > 0 THEN LN(\"f\") END),"
                + " SUM(CASE WHEN \"f\" > 0 THEN SQRT(\"f\") END) FROM \"arith_vals\"";
        double[] expected = {Math.log(2.5), Math.sqrt(2.5) + 1};
        String doc = version.equals("0.3.0.dev0") ? CURRENT_DOC : LEGACY_DOC;
        try (OssieEngine engine = engine(doc)) {
            assertNumbers(expected, rows(engine.executeSql(sql)), "executeSql");
        }
        try (Connection c = DriverManager.getConnection(factoryUrl(doc))) {
            assertNumbers(expected, rows(c, sql), "OssieSchemaFactory");
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {"0.3.0.dev0", "0.2.0.dev0"})
    void guardedDivisionInsideMetricDoesNotFail(String version) throws Exception {
        boolean current = version.equals("0.3.0.dev0");
        String prefix = current ? "arith_vals." : "";
        try (OssieEngine engine = engine(current ? CURRENT_DOC : LEGACY_DOC)) {
            OssieResult result = engine.execute(OssieQuery.builder()
                    .factDataset("arith_vals")
                    .values(prefix + "row_safe_sum")
                    .values(prefix + "row_safe_avg")
                    .build());
            Map<String, Object> r = result.getRecords().get(0);
            // 0.3: 7 / 2 + 5 / 3 in true division; legacy: integer division, 3 + 1
            double sum = current ? 3.5 + 5.0 / 3 : 4;
            assertEquals(sum, ((Number) r.get(prefix + "row_safe_sum")).doubleValue(), 1e-6, "row_safe_sum");
            assertEquals((-1.25 + 1.0 / 3) / 2, ((Number) r.get(prefix + "row_safe_avg")).doubleValue(), 1e-6);
            if (current) {
                List<Object> ratios = column(engine.execute(byId("safe_ratio")), 1);
                assertNumbers(new double[] {0, 3.5, 5.0 / 3, 0}, List.of(ratios), "safe_ratio");
            }
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {"0.3.0.dev0", "0.2.0.dev0"})
    void divisionGuardedByAnotherConditionDoesNotFail(String version) throws Exception {
        // PostgreSQL and H2 test the cheaper conjunct first, whichever is written first
        for (String sql : RAW_GUARDED_FILTERS) {
            assertOnEveryRawPath(version, sql, List.of(List.of(2L), List.of(3L)));
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {"0.3.0.dev0", "0.2.0.dev0"})
    void filterNextToAnArgumentlessFilterDoesNotFail(String version) throws Exception {
        // COUNT(*) FILTER cannot be pushed to a warehouse without FILTER, so Calcite aggregates
        // the rows itself, and must not compute i / z2 for the rows the FILTER of the SUM excludes
        String sql =
                "SELECT \"j\", COUNT(*) FILTER (WHERE \"z2\" <> 0), SUM(\"i\" / \"z2\") FILTER (WHERE \"z2\" <> 0),"
                        + " SUM(MOD(\"i\", \"z2\")) FILTER (WHERE \"z2\" <> 0)"
                        + " FROM \"arith_vals\" GROUP BY \"j\" ORDER BY \"j\"";
        Double[][] expected = {{-2.0, 1.0, 3.0, 1.0}, {2.0, 0.0, null, null}, {3.0, 1.0, 1.0, 2.0}};
        String doc = version.equals("0.3.0.dev0") ? CURRENT_DOC : LEGACY_DOC;
        try (OssieEngine engine = engine(doc)) {
            assertRows(expected, rows(engine.executeSql(sql)), "executeSql");
            try (Connection c = engine.openConnection()) {
                assertRows(expected, rows(c, sql), "openConnection");
            }
        }
        try (Connection c = DriverManager.getConnection(factoryUrl(doc))) {
            assertRows(expected, rows(c, sql), "OssieSchemaFactory");
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {"0.3.0.dev0", "0.2.0.dev0"})
    void filterConditionThatDividesDoesNotFail(String version) throws Exception {
        // the other conjunct keeps z2 = 0 (rows 1 and 4) out of the division: rows 2 (7 / 2 = 3) and 3 (5 / 3 = 1)
        String sql = "SELECT COUNT(*) FILTER (WHERE \"z2\" <> 0 AND \"i\" / \"z2\" > 2),"
                + " SUM(\"i\") FILTER (WHERE \"i\" / \"z2\" > 2 AND \"z2\" <> 0),"
                + " MAX(\"f\") FILTER (WHERE \"z2\" <> 0 AND MOD(\"i\", \"z2\") = 2)"
                + " FROM \"arith_vals\"";
        double[] expected = {1, 7, 1.0};
        String doc = version.equals("0.3.0.dev0") ? CURRENT_DOC : LEGACY_DOC;
        try (OssieEngine engine = engine(doc)) {
            assertNumbers(expected, rows(engine.executeSql(sql)), "executeSql");
            try (Connection c = engine.openConnection()) {
                assertNumbers(expected, rows(c, sql), "openConnection");
            }
        }
        try (Connection c = DriverManager.getConnection(factoryUrl(doc))) {
            assertNumbers(expected, rows(c, sql), "OssieSchemaFactory");
        }
    }

    /**
     * Whether the warehouse, as Ossie writes the SQL, leaves a division out when another disjunct of
     * an OR holds. PostgreSQL does not order disjuncts, and may raise the error instead.
     */
    protected boolean skipsDivisionInOr() {
        return false;
    }

    @ParameterizedTest
    @ValueSource(strings = {"0.3.0.dev0", "0.2.0.dev0"})
    void divisionInAnOrKeptOutByAnotherDisjunct(String version) throws Exception {
        Map<String, List<List<Object>>> cases = new java.util.LinkedHashMap<>();
        cases.put(
                "SELECT \"id\" FROM \"arith_vals\" WHERE \"i\" / \"z2\" > 2 OR \"z2\" = 0 ORDER BY \"id\"",
                List.of(List.of(1L), List.of(2L), List.of(4L)));
        cases.put(
                "SELECT \"id\" FROM \"arith_vals\" WHERE (\"i\" / \"z2\" > 2 AND \"z2\" <> 0) OR \"id\" = 1 ORDER BY \"id\"",
                List.of(List.of(1L), List.of(2L)));
        cases.put(
                "SELECT \"id\" FROM \"arith_vals\" WHERE NOT (\"i\" / \"z2\" <= 2 AND \"z2\" <> 0) ORDER BY \"id\"",
                List.of(List.of(1L), List.of(2L), List.of(4L)));
        cases.put(
                "SELECT \"id\" FROM \"arith_vals\" WHERE NOT (\"i\" / \"z2\" <= 2) OR NOT (\"z2\" <> 0) ORDER BY \"id\"",
                List.of(List.of(1L), List.of(2L), List.of(4L)));
        String doc = version.equals("0.3.0.dev0") ? CURRENT_DOC : LEGACY_DOC;
        try (OssieEngine engine = engine(doc)) {
            for (Map.Entry<String, List<List<Object>>> c : cases.entrySet()) {
                if (skipsDivisionInOr()) {
                    assertEquals(c.getValue(), rows(engine.executeSql(c.getKey())), c.getKey());
                } else {
                    // the rows Calcite's order of evaluation gives, or the error
                    try {
                        assertEquals(c.getValue(), rows(engine.executeSql(c.getKey())), c.getKey());
                    } catch (AssertionError e) {
                        throw e;
                    } catch (Exception e) {
                        assertDivisionByZero(
                                () -> {
                                    throw e;
                                },
                                c.getKey());
                    }
                }
            }
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {"0.3.0.dev0", "0.2.0.dev0"})
    void moduloOfAFractionKeepsTheFraction(String version) throws Exception {
        // H2 types MOD like its divisor, so MOD(2.50, 2) was 0 there
        String sql = "SELECT MOD(\"dx\", 2), MOD(\"f\", 2), MOD(\"dx\", \"j\") FROM \"arith_vals\" ORDER BY \"id\"";
        Double[][] expected = {{0.5, 0.5, 0.5}, {-0.5, -0.5, -0.5}, {1.0, 1.0, 1.0}, {null, null, null}};
        String doc = version.equals("0.3.0.dev0") ? CURRENT_DOC : LEGACY_DOC;
        try (OssieEngine engine = engine(doc)) {
            assertRows(expected, rows(engine.executeSql(sql)), "executeSql");
        }
        try (Connection c = DriverManager.getConnection(factoryUrl(doc))) {
            assertRows(expected, rows(c, sql), "OssieSchemaFactory");
        }
    }

    // ---- MOD ----

    @ParameterizedTest
    @ValueSource(strings = {"0.3.0.dev0", "0.2.0.dev0"})
    void rawSqlModuloKeepsTheSignOfTheDividend(String version) throws Exception {
        String sql = "SELECT MOD(\"i\", \"j\"), MOD(\"i\", 3), MOD(\"i\", NULLIF(\"z\", 0))"
                + " FROM \"arith_vals\" ORDER BY \"id\"";
        assertOnEveryRawPath(
                version,
                sql,
                List.of(
                        Arrays.asList(-1L, -1L, null),
                        Arrays.asList(1L, 1L, null),
                        Arrays.asList(2L, 2L, null),
                        Arrays.asList(null, null, null)));
    }

    // ---- result types ----

    /**
     * Quotients compare as numbers in MAX, MIN and ORDER BY, and come back as numbers: 90 / 10, 100 /
     * 10 and 25 / 10 are 9, 10 and 2 (2.5), which as text would order 9 above 10.
     */
    @ParameterizedTest
    @ValueSource(strings = {"0.3.0.dev0", "0.2.0.dev0"})
    void quotientsKeepTheirNumericType(String version) throws Exception {
        boolean current = version.equals("0.3.0.dev0");
        try (Connection c = DriverManager.getConnection(jdbcUrl(), user(), password());
                Statement st = c.createStatement()) {
            st.execute("DROP TABLE IF EXISTS arith_order");
            st.execute("CREATE TABLE arith_order (id INT, a INT, b INT, d DECIMAL(10,2), f " + doubleType() + ")");
            st.execute("INSERT INTO arith_order VALUES (1, 90, 10, 90.00, 90.0)");
            st.execute("INSERT INTO arith_order VALUES (2, 100, 10, 100.00, 100.0)");
            st.execute("INSERT INTO arith_order VALUES (3, 25, 10, 25.00, 25.0)");
        }
        String doc = current
                ? """
                version: 0.3.0.dev0
                name: Arith
                datasets:
                - name: arith_order
                  source: arith_order
                  primary_key: [id]
                  fields:
                  - {name: id, expression: {sql: "id"}}
                  - {name: a, expression: {sql: "a"}}
                  - {name: b, expression: {sql: "b"}}
                  - {name: d, expression: {sql: "d"}}
                  - {name: a_div_b, expression: {sql: "a / b"}}
                  metrics:
                  - {name: max_a_div_b, expression: {sql: "MAX(a / b)"}}
                  - {name: min_d_div_b, expression: {sql: "MIN(d / b)"}}
                  - {name: sum_a_div_sum_b, expression: {sql: "SUM(a) / SUM(b)"}}
                """
                : """
                version: 0.2.0.dev0
                semantic_model:
                - name: Arith
                  datasets:
                  - name: arith_order
                    source: arith_order
                    primary_key: [id]
                    fields:
                    - name: id
                      expression: {dialects: [{dialect: ANSI_SQL, expression: id}]}
                  metrics:
                  - name: max_a_div_b
                    expression: {dialects: [{dialect: ANSI_SQL, expression: "MAX(arith_order.a / arith_order.b)"}]}
                  - name: min_d_div_b
                    expression: {dialects: [{dialect: ANSI_SQL, expression: "MIN(arith_order.d / arith_order.b)"}]}
                  - name: sum_a_div_sum_b
                    expression: {dialects: [{dialect: ANSI_SQL, expression: "SUM(arith_order.a) / SUM(arith_order.b)"}]}
                """;
        String aggregates = "SELECT MAX(\"a\" / \"b\"), MIN(\"a\" / \"b\"), MAX(\"d\" / \"b\"), MIN(\"d\" / \"b\"),"
                + " MAX(\"f\" / \"b\"), MIN(\"f\" / \"b\"), SUM(\"a\" / \"b\"), AVG(\"d\" / \"b\")"
                + " FROM \"arith_order\"";
        double[] expected = {10, 2, 10, 2.5, 10, 2.5, 21, 21.5 / 3};
        List<String> orders = List.of(
                "SELECT \"id\" FROM \"arith_order\" ORDER BY \"a\" / \"b\" DESC",
                "SELECT \"id\" FROM \"arith_order\" ORDER BY \"d\" / \"b\" DESC",
                "SELECT \"id\" FROM \"arith_order\" ORDER BY \"f\" / \"b\" DESC");
        try (OssieEngine engine = engine(doc)) {
            assertNumbers(expected, rows(engine.executeSql(aggregates)), "executeSql");
            try (Connection c = engine.openConnection()) {
                assertNumbers(expected, rows(c, aggregates), "openConnection");
            }
            for (String sql : orders) {
                assertEquals(List.of(List.of(2L), List.of(1L), List.of(3L)), rows(engine.executeSql(sql)), sql);
            }
            String prefix = current ? "arith_order." : "";
            OssieResult metrics = engine.execute(OssieQuery.builder()
                    .factDataset("arith_order")
                    .values(prefix + "max_a_div_b")
                    .values(prefix + "min_d_div_b")
                    .values(prefix + "sum_a_div_sum_b")
                    .build());
            // 0.3 divides exactly: 215 / 30; legacy SUM(a) / SUM(b) is integer division
            assertNumbers(new double[] {10, 2.5, current ? 215.0 / 30 : 7}, rows(metrics), "metrics");
            if (current) {
                List<Object> ratios = column(
                        engine.execute(OssieQuery.builder()
                                .factDataset("arith_order")
                                .rows("arith_order", "id")
                                .rows("arith_order", "a_div_b")
                                .sortByField("arith_order", "id", "ASC")
                                .build()),
                        1);
                assertNumbers(new double[] {9, 10, 2.5}, List.of(ratios), "a_div_b");
            }
        }
        try (Connection c = DriverManager.getConnection(factoryUrl(doc))) {
            assertNumbers(expected, rows(c, aggregates), "OssieSchemaFactory");
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {"(", ""})
    void pushedSqlGrowsLinearlyWithChainedDivisions(String nesting) throws Exception {
        try (OssieEngine engine = engine(LEGACY_DOC)) {
            int[] lengths = new int[3];
            for (int k = 0; k < lengths.length; k++) {
                lengths[k] = pushedSqlLength(engine, chainedDivisions(4 * (k + 1), !nesting.isEmpty()));
            }
            int first = lengths[1] - lengths[0];
            int second = lengths[2] - lengths[1];
            assertTrue(
                    second <= first * 3 / 2 + 16,
                    "pushed SQL for 4, 8 and 12 divisions is " + Arrays.toString(lengths) + " characters long");
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {"0.3.0.dev0", "0.2.0.dev0"})
    void unsignedIntegerDivisionTruncatesTowardZero(String version) throws Exception {
        String[] types = unsignedTypes();
        Assumptions.assumeTrue(types != null, "no unsigned types");
        boolean current = version.equals("0.3.0.dev0");
        try (Connection c = DriverManager.getConnection(jdbcUrl(), user(), password());
                Statement st = c.createStatement()) {
            st.execute("DROP TABLE IF EXISTS arith_unsigned");
            st.execute("CREATE TABLE arith_unsigned (id INT, u " + types[0] + ", ui " + types[1] + ", i INT, w "
                    + types[0] + ")");
            st.execute("INSERT INTO arith_unsigned VALUES (1, 7, 7, -2, 18446744073709551615)");
            st.execute("INSERT INTO arith_unsigned VALUES (2, 10, 10, 3, 18446744073709551615)");
            st.execute("INSERT INTO arith_unsigned VALUES (3, 1, 1, 4, 18446744073709551615)");
        }
        // an unsigned column is still an integer: Calcite truncates the quotient toward zero (raw SQL
        // and legacy metrics); a 0.3 metric divides exactly, as OSSIE_SQL_2026 does
        String doc = current
                ? """
                version: 0.3.0.dev0
                name: Arith
                datasets:
                - name: arith_unsigned
                  source: arith_unsigned
                  primary_key: [id]
                  fields:
                  - {name: id, expression: {sql: "id"}}
                  - {name: u, expression: {sql: "u"}}
                  - {name: i, expression: {sql: "i"}}
                  metrics:
                  - {name: sum_u_div_i, expression: {sql: "SUM(u / i)"}}
                """
                : """
                version: 0.2.0.dev0
                semantic_model:
                - name: Arith
                  datasets:
                  - name: arith_unsigned
                    source: arith_unsigned
                    primary_key: [id]
                    fields:
                    - name: id
                      expression: {dialects: [{dialect: ANSI_SQL, expression: id}]}
                  metrics:
                  - name: sum_u_div_i
                    expression: {dialects: [{dialect: ANSI_SQL, expression: "SUM(arith_unsigned.u / arith_unsigned.i)"}]}
                """;
        // (ui / i is not here: on MySQL Calcite types it INTEGER UNSIGNED and Avatica cannot read -3)
        // A 0.3 document types a BIGINT UNSIGNED column DECIMAL(20, 0) (UnsignedColumns), so there
        // Calcite divides it as a DECIMAL: u / i is DECIMAL(31, 11) (-3.5, 3.33333333333, 0.25), as
        // H2 gives for a DECIMAL(20, 0) column through Ossie. MySQL / MariaDB compute a DECIMAL
        // quotient to only 4 more places than the dividend (div_precision_increment), so it is
        // compared to 1e-4 here; #43 (NumericUnparse) makes MySQL's quotient exact at the declared
        // scale. A legacy document's BIGINT keeps integer division.
        String quotients = "SELECT \"u\" / \"i\", \"u\" / 3 FROM \"arith_unsigned\" ORDER BY \"id\"";
        Double[][] expectedQuotients = current && decimalUnsignedBigint()
                ? new Double[][] {{-3.5, 7.0 / 3}, {10.0 / 3, 10.0 / 3}, {0.25, 1.0 / 3}}
                : new Double[][] {{-3.0, 2.0}, {3.0, 3.0}, {0.0, 0.0}};
        String aggregates = "SELECT SUM(\"u\" / \"i\"), SUM(\"u\"), AVG(\"u\"), MAX(\"ui\") FROM \"arith_unsigned\"";
        double[] expectedAggregates = current && decimalUnsignedBigint()
                ? new double[] {-3.5 + 10.0 / 3 + 0.25, 18, 6, 10}
                : new double[] {0, 18, 6, 10};
        String equal = "SELECT \"id\" FROM \"arith_unsigned\" WHERE \"u\" / \"i\" = 3";
        List<List<Object>> expectedEqual = current && decimalUnsignedBigint() ? List.of() : List.of(List.of(2L));
        String compare = "SELECT \"id\" FROM \"arith_unsigned\" WHERE \"u\" > 5 AND \"ui\" < 10 ORDER BY \"id\"";
        String big = "SELECT \"w\", \"w\" / 5 FROM \"arith_unsigned\" WHERE \"id\" = 1";
        try (OssieEngine engine = engine(doc)) {
            assertUnsignedResults(
                    rows(engine.executeSql(quotients)),
                    rows(engine.executeSql(aggregates)),
                    rows(engine.executeSql(equal)),
                    rows(engine.executeSql(compare)),
                    bigRows(() -> rows(engine.executeSql(big))),
                    expectedQuotients,
                    expectedAggregates,
                    expectedEqual,
                    current,
                    "executeSql");
            try (Connection c = engine.openConnection()) {
                assertUnsignedResults(
                        rows(c, quotients),
                        rows(c, aggregates),
                        rows(c, equal),
                        rows(c, compare),
                        bigRows(() -> rows(c, big)),
                        expectedQuotients,
                        expectedAggregates,
                        expectedEqual,
                        current,
                        "openConnection");
            }
            OssieResult metric = engine.execute(OssieQuery.builder()
                    .factDataset("arith_unsigned")
                    .values((current ? "arith_unsigned." : "") + "sum_u_div_i")
                    .build());
            double exact = -3.5 + 10.0 / 3 + 0.25;
            assertNumbers(new double[] {current ? exact : 0}, rows(metric), "metric SUM(u / i)");
        }
        try (Connection c = DriverManager.getConnection(factoryUrl(doc))) {
            assertUnsignedResults(
                    rows(c, quotients),
                    rows(c, aggregates),
                    rows(c, equal),
                    rows(c, compare),
                    bigRows(() -> rows(c, big)),
                    expectedQuotients,
                    expectedAggregates,
                    expectedEqual,
                    current,
                    "OssieSchemaFactory");
        }
    }

    private static void assertUnsignedResults(
            List<List<Object>> quotients,
            List<List<Object>> aggregates,
            List<List<Object>> equal,
            List<List<Object>> compare,
            List<List<Object>> big,
            Double[][] expectedQuotients,
            double[] expectedAggregates,
            List<List<Object>> expectedEqual,
            boolean current,
            String what) {
        assertRows(expectedQuotients, quotients, what + ": u / i, u / 3", UNSIGNED_QUOTIENT_TOLERANCE);
        assertNumbers(
                expectedAggregates,
                aggregates,
                what + ": SUM(u / i), SUM(u), AVG(u), MAX(ui)",
                UNSIGNED_QUOTIENT_TOLERANCE);
        assertEquals(expectedEqual, equal, what + ": WHERE u / i = 3");
        assertEquals(List.of(List.of(1L)), compare, what + ": WHERE u > 5 AND ui < 10");
        if (!current) {
            // a legacy document's BIGINT cannot hold 2^64 - 1: UnsignedColumns' guard refuses it
            assertEquals(null, big, what + ": w = 2^64 - 1 in a legacy document must fail with the guard: " + big);
            return;
        }
        assertTrue(big != null, what + ": w / 5 failed with the legacy guard in a 0.3 document");
        assertEquals(1, big.size(), what + ": " + big);
        assertEquals(
                0,
                new BigDecimal("18446744073709551615")
                        .compareTo(new BigDecimal(big.get(0).get(0).toString())),
                what + ": w = " + big);
        assertEquals(
                0,
                new BigDecimal("3689348814741910323")
                        .compareTo(new BigDecimal(big.get(0).get(1).toString())),
                what + ": w / 5 = " + big);
    }

    /** MySQL's DECIMAL quotient has 4 more places than the dividend (div_precision_increment); #43. */
    private static final double UNSIGNED_QUOTIENT_TOLERANCE = 1e-4;

    /** Whether a 0.3 document types this warehouse's unsigned BIGINT as DECIMAL(20, 0) (MySQL, MariaDB). */
    protected boolean decimalUnsignedBigint() {
        return unsignedTypes() != null;
    }

    /** A query that reads 2^64 - 1 from a BIGINT UNSIGNED column. */
    interface BigQuery {
        List<List<Object>> rows() throws Exception;
    }

    /**
     * The rows of {@code query}; null if it failed with the legacy guard's error (UnsignedColumns:
     * a legacy document's BIGINT cannot hold 2^64 - 1). Any other failure is rethrown.
     */
    private static List<List<Object>> bigRows(BigQuery query) throws Exception {
        try {
            return query.rows();
        } catch (Exception e) {
            for (Throwable t = e; t != null; t = t.getCause()) {
                if (String.valueOf(t.getMessage()).contains("use a 0.3 document")) return null;
            }
            throw e;
        }
    }

    /** {@code i / j / j / ...} or {@code i / (j / (j / ...))} with {@code n} divisions. */
    private static String chainedDivisions(int n, boolean nested) {
        StringBuilder e = new StringBuilder(nested ? "\"j\"" : "\"i\"");
        for (int k = 0; k < n; k++) {
            e = nested ? new StringBuilder("\"j\" / (").append(e).append(")") : e.append(" / \"j\"");
        }
        if (nested) e = new StringBuilder("\"i\" / (").append(e).append(")");
        return "SELECT " + e + " FROM \"arith_vals\" WHERE \"id\" < 4";
    }

    private static int pushedSqlLength(OssieEngine engine, String sql) throws Exception {
        List<String> pushed = new ArrayList<>();
        try (Hook.Closeable hook =
                Hook.QUERY_PLAN.addThread((Consumer<Object>) plan -> pushed.add(String.valueOf(plan)))) {
            engine.executeSql(sql).getRecords();
        }
        assertTrue(!pushed.isEmpty(), "no SQL was pushed for " + sql);
        return pushed.stream().mapToInt(String::length).max().orElseThrow();
    }

    /** Each value of the single row in {@code rows} is the number in {@code expected}, to 1e-6. */
    private static void assertNumbers(double[] expected, List<List<Object>> rows, String what) {
        assertNumbers(expected, rows, what, 1e-6);
    }

    private static void assertNumbers(double[] expected, List<List<Object>> rows, String what, double tolerance) {
        assertEquals(1, rows.size(), what + ": " + rows);
        List<Object> actual = rows.get(0);
        assertEquals(expected.length, actual.size(), what + ": " + actual);
        for (int k = 0; k < expected.length; k++) {
            Object v = actual.get(k);
            assertTrue(v instanceof Number, what + " column " + (k + 1) + ": " + v);
            assertEquals(
                    expected[k], ((Number) v).doubleValue(), tolerance, what + " column " + (k + 1) + ": " + actual);
        }
    }

    /** {@code rows} holds the numbers (or NULLs) of {@code expected}, row by row, to 1e-6. */
    private static void assertRows(Double[][] expected, List<List<Object>> rows, String what) {
        assertRows(expected, rows, what, 1e-6);
    }

    private static void assertRows(Double[][] expected, List<List<Object>> rows, String what, double tolerance) {
        assertEquals(expected.length, rows.size(), what + ": " + rows);
        for (int r = 0; r < expected.length; r++) {
            List<Object> actual = rows.get(r);
            assertEquals(expected[r].length, actual.size(), what + ": " + rows);
            for (int k = 0; k < expected[r].length; k++) {
                Object v = actual.get(k);
                if (expected[r][k] == null) {
                    assertEquals(null, v, what + " row " + (r + 1) + ": " + rows);
                } else {
                    assertTrue(v instanceof Number, what + " row " + (r + 1) + ": " + rows);
                    assertEquals(expected[r][k], ((Number) v).doubleValue(), tolerance, what + ": " + rows);
                }
            }
        }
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

    /**
     * {@code action} fails, and the innermost exception, the one the warehouse driver (or Calcite)
     * raised, reports a division by zero. Outer exceptions quote the pushed SQL, so they are not
     * evidence.
     */
    private static void assertDivisionByZero(Executable action, String what) {
        Throwable thrown = assertThrows(Throwable.class, action, what + " returned a value");
        Throwable root = thrown;
        while (root.getCause() != null && root.getCause() != root) root = root.getCause();
        String message = String.valueOf(root.getMessage()).toLowerCase(Locale.ROOT);
        assertTrue(
                message.contains("division by zero") || message.contains("/ by zero"),
                what + " failed without reporting a division by zero: " + root);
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
