/*
 *   Copyright 2026 Spicule Ltd
 *   Apache License, Version 2.0.
 */
package bi.saiku.ossie.sql.pushdown;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import bi.saiku.ossie.OssieYamlReader;
import bi.saiku.ossie.sql.OssieEngine;
import bi.saiku.ossie.sql.OssieQuery;
import bi.saiku.ossie.sql.OssieResult;
import java.math.BigDecimal;
import java.math.RoundingMode;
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
import java.util.function.Consumer;
import org.apache.calcite.runtime.Hook;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestInstance;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

/**
 * DECIMAL quotients and {@code ROUND} of a DOUBLE must return the same, correct value on every
 * warehouse, through every path that pushes them down: a field or metric of a {@code 0.3.0.dev0}
 * or legacy document, raw SQL through {@link OssieEngine#executeSql} and {@link
 * OssieEngine#openConnection}, and a {@code jdbc:calcite:model=} connection built by {@code
 * OssieSchemaFactory}.
 *
 * <p>A DECIMAL quotient is correct when it has at least as many decimal places as its declared
 * scale (and at least 6) and equals the exact quotient rounded half away from zero at its last
 * place: {@code 1657 / 7} may be {@code 236.714286} or {@code 236.7142857142857143}, but not
 * {@code 236.714285} (truncated) nor {@code 236.71} (too few places). {@code ROUND} of a DOUBLE
 * breaks ties half away from zero (core-spec/expression_language.md, "Numeric Semantics":
 * "{@code ROUND(2.5, 0)} is {@code 3}, {@code ROUND(-2.5, 0)} is {@code -3}"), as Calcite's
 * {@code ROUND} does.
 */
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
public abstract class NumericPushdownContract {

    /** Fewest decimal places a quotient must keep: Calcite's minimum DECIMAL division scale. */
    private static final int MIN_QUOTIENT_SCALE = 6;

    private static final BigDecimal AMOUNT_SUM = new BigDecimal("1657.00");
    private static final BigDecimal ROWS = new BigDecimal("7");
    private static final BigDecimal QTY_SUM = new BigDecimal("20");
    private static final BigDecimal WIDE_A = new BigDecimal("12345678901234567.89");
    private static final BigDecimal SEVEN = new BigDecimal("7.00");

    /** {@code ROUND(dbl)} and {@code ROUND(dbl, 0)} for rows 1..7, ties half away from zero. */
    private static final List<Double> ROUNDED = List.of(3.0, -3.0, 1.0, 2.0, 4.0, 5.0, -1.0);

    /** {@code ROUND(dbl * 10, -1)} for rows 1..7. */
    private static final List<Double> ROUNDED_TENS = List.of(30.0, -30.0, 10.0, 20.0, 40.0, 50.0, -10.0);

    private static final String CURRENT_DOC =
            """
            version: 0.3.0.dev0
            name: Numeric
            datasets:
            - name: np
              source: np
              primary_key: [id]
              fields:
              - {name: id, expression: {sql: "id"}}
              - {name: amount, expression: {sql: "amount"}}
              - {name: qty, expression: {sql: "qty"}}
              - {name: a, expression: {sql: "a"}}
              - {name: b, expression: {sql: "b"}}
              - {name: dbl, expression: {sql: "dbl"}}
              - {name: a_div_b, expression: {sql: "a / b"}}
              metrics:
              - {name: total_amount, expression: {sql: "SUM(amount)"}}
              - {name: order_count, expression: {sql: "COUNT(id)"}}
              - {name: max_round, expression: {sql: "MAX(ROUND(dbl, 0))"}}
            - name: npr
              source: npr
              primary_key: [id]
              fields:
              - {name: id, expression: {sql: "id"}}
            - name: npv
              source: npv
              primary_key: [id]
              fields:
              - {name: id, expression: {sql: "id"}}
            - name: npw
              source: npw
              primary_key: [id]
              fields:
              - {name: id, expression: {sql: "id"}}
            - name: npz
              source: npz
              primary_key: [id]
              fields:
              - {name: id, expression: {sql: "id"}}
              - {name: a, expression: {sql: "a"}}
              - {name: b, expression: {sql: "b"}}
              metrics:
              - {name: safe_ratio, expression: {sql: "SUM(CASE WHEN b <> 0 THEN a / b END)"}}
            metrics:
            - {name: avg_order, expression: {sql: "AGG(np.total_amount) / AGG(np.order_count)"}}
            - {name: avg_order2, expression: {sql: "SUM(np.amount) / COUNT(np.id)"}}
            """;

    private static final String LEGACY_DOC =
            """
            version: 0.2.0.dev0
            semantic_model:
            - name: Numeric
              datasets:
              - name: np
                source: np
                primary_key: [id]
                fields:
                - name: id
                  expression: {dialects: [{dialect: ANSI_SQL, expression: id}]}
                - name: amount
                  expression: {dialects: [{dialect: ANSI_SQL, expression: amount}]}
                - name: a
                  expression: {dialects: [{dialect: ANSI_SQL, expression: a}]}
                - name: b
                  expression: {dialects: [{dialect: ANSI_SQL, expression: b}]}
                - name: dbl
                  expression: {dialects: [{dialect: ANSI_SQL, expression: dbl}]}
              - name: npz
                source: npz
                primary_key: [id]
                fields:
                - name: id
                  expression: {dialects: [{dialect: ANSI_SQL, expression: id}]}
              - name: npq
                source: npq
                primary_key: [id]
                fields:
                - name: id
                  expression: {dialects: [{dialect: ANSI_SQL, expression: id}]}
              - name: npr
                source: npr
                primary_key: [id]
                fields:
                - name: id
                  expression: {dialects: [{dialect: ANSI_SQL, expression: id}]}
              - name: nph
                source: nph
                primary_key: [id]
                fields:
                - name: id
                  expression: {dialects: [{dialect: ANSI_SQL, expression: id}]}
              - name: npv
                source: npv
                primary_key: [id]
                fields:
                - name: id
                  expression: {dialects: [{dialect: ANSI_SQL, expression: id}]}
              - name: npw
                source: npw
                primary_key: [id]
                fields:
                - name: id
                  expression: {dialects: [{dialect: ANSI_SQL, expression: id}]}
              metrics:
              - name: avg_order
                expression: {dialects: [{dialect: ANSI_SQL, expression: "SUM(np.amount) * 1.0 / COUNT(np.id)"}]}
              - name: a_div_b
                expression: {dialects: [{dialect: ANSI_SQL, expression: "SUM(np.a) / SUM(np.b)"}]}
              - name: max_round
                expression: {dialects: [{dialect: ANSI_SQL, expression: "MAX(ROUND(np.dbl, 0))"}]}
              - name: safe_ratio
                expression:
                  dialects:
                  - {dialect: ANSI_SQL, expression: "SUM(CASE WHEN npz.b <> 0 THEN npz.a / npz.b END)"}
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

    /** The warehouse's name for a DOUBLE column. */
    protected String doubleType() {
        return "DOUBLE";
    }

    @BeforeAll
    void seed() throws SQLException {
        try (Connection c = DriverManager.getConnection(jdbcUrl(), user(), password());
                Statement st = c.createStatement()) {
            st.execute("DROP TABLE IF EXISTS np");
            st.execute("CREATE TABLE np (id INT, amount DECIMAL(10,2), qty INT, a DECIMAL(19,2), b DECIMAL(10,2), dbl "
                    + doubleType() + ", d18 DECIMAL(18,2), d2 " + doubleType() + ")");
            st.execute("INSERT INTO np VALUES (1, 100.00, 1, 12345678901234567.89, 7.00, 2.5, 9999999999999999.99,"
                    + " 123456789012345.67)");
            st.execute("INSERT INTO np VALUES (2, 200.00, 2, 1.00, 3.00, -2.5, 1.00, 4.5e299)");
            st.execute("INSERT INTO np VALUES (3, 300.00, 3, 2.00, 3.00, 0.5, 1.00, -0.125)");
            st.execute("INSERT INTO np VALUES (4, 400.00, 4, 10.00, 3.00, 1.5, 1.00, 0)");
            st.execute("INSERT INTO np VALUES (5, 500.00, 5, 1.00, 7.00, 3.5, 1.00, 0)");
            st.execute("INSERT INTO np VALUES (6, 157.00, 2, 1.00, 1.00, 4.5, 1.00, 0)");
            st.execute("INSERT INTO np VALUES (7, 0.00, 3, 1.00, 1.00, -0.5, 1.00, 0)");
            st.execute("DROP TABLE IF EXISTS npr");
            st.execute("CREATE TABLE npr (id INT, d " + doubleType() + ", p INT, a DECIMAL(10,2), b DECIMAL(10,2))");
            for (int k = 0; k < ROUNDED_DOUBLES.length; k++) {
                st.execute("INSERT INTO npr VALUES (" + (k + 1) + ", " + ROUNDED_DOUBLES[k] + ", " + PLACES[k]
                        + ", 1.00, 3.00)");
            }
            // NULL operands: a NULL double, NULL places, a NULL dividend and a NULL divisor
            st.execute("INSERT INTO npr VALUES (" + NULL_ROW + ", NULL, 2, NULL, 3.00)");
            st.execute("INSERT INTO npr VALUES (" + (NULL_ROW + 1) + ", 1.5, NULL, 1.00, NULL)");
            st.execute("DROP TABLE IF EXISTS npq");
            st.execute("CREATE TABLE npq (id INT, d " + doubleType() + ")");
            StringBuilder values = new StringBuilder();
            double[] many = manyDoubles();
            for (int k = 0; k < many.length; k++) {
                values.append(k == 0 ? "" : ", ")
                        .append("(")
                        .append(k + 1)
                        .append(", ")
                        .append(many[k])
                        .append(")");
            }
            st.execute("INSERT INTO npq VALUES " + values);
            st.execute("DROP TABLE IF EXISTS nph");
            st.execute("CREATE TABLE nph (id INT, d " + doubleType() + ")");
            StringBuilder huge = new StringBuilder();
            double[] hugeDoubles = hugeDoubles();
            for (int k = 0; k < hugeDoubles.length; k++) {
                huge.append(k == 0 ? "" : ", ")
                        .append("(")
                        .append(k + 1)
                        .append(", ")
                        .append(hugeDoubles[k])
                        .append(")");
            }
            st.execute("INSERT INTO nph VALUES " + huge);
            st.execute("DROP TABLE IF EXISTS npv");
            st.execute("CREATE TABLE npv (id INT, g VARCHAR(2), d DECIMAL(10,2), f DECIMAL(10,6), n INT)");
            st.execute("INSERT INTO npv VALUES (1, 'a', 1.00, 0.000001, 1), (2, 'a', -1.00, -0.000001, -2),"
                    + " (3, 'a', 2.50, 0.000002, 3), (4, 'b', -2.50, 0.333333, -7), (5, 'b', 276.17, -0.000003, 5),"
                    + " (6, 'b', 0.05, 0.000005, 0)");
            st.execute("DROP TABLE IF EXISTS npw");
            st.execute("CREATE TABLE npw (id INT, g VARCHAR(2), d DECIMAL(10,2), f DECIMAL(10,6))");
            st.execute("INSERT INTO npw VALUES (1, 'a', 0.02, 0.000001), (2, 'a', 0.03, -0.000001),"
                    + " (3, 'a', NULL, 0.000002), (4, 'b', 276.17, 0.333333), (5, 'b', -2.50, 0.000005),"
                    + " (6, 'b', 1.00, 0.000000), (7, 'c', 5.00, 0.100000)");
            st.execute("DROP TABLE IF EXISTS npz");
            st.execute("CREATE TABLE npz (id INT, a DECIMAL(10,2), b DECIMAL(10,2))");
            st.execute("INSERT INTO npz VALUES (1, 6.00, 3.00), (2, 5.00, 0.00), (3, 1.00, 2.00)");
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {"0.3.0.dev0", "0.2.0.dev0"})
    void rawDecimalQuotientsAreCorrectOnEveryPath(String version) throws Exception {
        String doc = doc(version);
        List<Quotient> quotients = new ArrayList<>(List.of(
                new Quotient("SELECT SUM(\"amount\") * 1.0 / COUNT(\"id\") FROM \"np\"", AMOUNT_SUM, ROWS),
                new Quotient("SELECT SUM(\"amount\") / COUNT(\"id\") FROM \"np\"", AMOUNT_SUM, ROWS),
                new Quotient("SELECT \"a\" / \"b\" FROM \"np\" WHERE \"id\" = 1", WIDE_A, SEVEN),
                new Quotient("SELECT \"a\" / \"b\" FROM \"np\" WHERE \"id\" = 2", BigDecimal.ONE, new BigDecimal(3))));
        if (isCurrent(version)) {
            // legacy AVG of an integer is an INTEGER (Calcite's default type)
            quotients.add(new Quotient(
                    "SELECT AVG(\"qty\") OVER () FROM \"np\" WHERE \"id\" < 8 ORDER BY 1 LIMIT 1", QTY_SUM, ROWS));
        }
        try (OssieEngine engine = engine(doc);
                Connection viaEngine = engine.openConnection();
                Connection viaFactory = DriverManager.getConnection(factoryUrl(doc))) {
            for (Quotient q : quotients) {
                OssieResult result = engine.executeSql(q.sql());
                assertQuotient(q, result.getRecords().get(0).values().iterator().next(), 0, "executeSql");
                assertQuotientVia(viaEngine, q, "openConnection");
                assertQuotientVia(viaFactory, q, "OssieSchemaFactory");
            }
        }
    }

    @Test
    void currentDocumentQuotientsAreCorrect() throws Exception {
        try (OssieEngine engine = engine(CURRENT_DOC)) {
            for (String metric : List.of("avg_order", "avg_order2")) {
                Object value = engine.execute(OssieQuery.builder()
                                .factDataset("np")
                                .values(metric)
                                .build())
                        .getRecords()
                        .get(0)
                        .get(metric);
                assertQuotient(new Quotient(metric, AMOUNT_SUM, ROWS), value, 0, "metric");
            }
            Object field = engine.execute(OssieQuery.builder()
                            .factDataset("np")
                            .rows("np", "id")
                            .rows("np", "a_div_b")
                            .filter("np", "id", "EQ", "1")
                            .build())
                    .getRecords()
                    .get(0)
                    .get("np.a_div_b");
            assertQuotient(new Quotient("a_div_b", WIDE_A, SEVEN), field, 0, "field");
        }
    }

    @Test
    void legacyDocumentQuotientsAreCorrect() throws Exception {
        try (OssieEngine engine = engine(LEGACY_DOC)) {
            Object avg = engine.execute(OssieQuery.builder()
                            .factDataset("np")
                            .values("avg_order")
                            .build())
                    .getRecords()
                    .get(0)
                    .get("avg_order");
            assertQuotient(new Quotient("avg_order", AMOUNT_SUM, ROWS), avg, 0, "metric");
            Object wide = engine.execute(OssieQuery.builder()
                            .factDataset("np")
                            .values("a_div_b")
                            .filter("np", "id", "EQ", "1")
                            .build())
                    .getRecords()
                    .get(0)
                    .get("a_div_b");
            assertQuotient(new Quotient("a_div_b", WIDE_A, SEVEN), wide, 0, "metric");
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {"0.3.0.dev0", "0.2.0.dev0"})
    void rawRoundOfDoubleBreaksTiesAwayFromZeroOnEveryPath(String version) throws Exception {
        String doc = doc(version);
        String sql = "SELECT ROUND(\"dbl\"), ROUND(\"dbl\", 0), ROUND(\"dbl\" * 10, -1) FROM \"np\" ORDER BY \"id\"";
        List<List<Double>> expected = List.of(ROUNDED, ROUNDED, ROUNDED_TENS);
        try (OssieEngine engine = engine(doc)) {
            OssieResult result = engine.executeSql(sql);
            List<List<Double>> viaExecute =
                    new ArrayList<>(List.of(new ArrayList<>(), new ArrayList<>(), new ArrayList<>()));
            result.getRecords().forEach(r -> {
                List<Object> cells = new ArrayList<>(r.values());
                for (int i = 0; i < 3; i++) viaExecute.get(i).add(((Number) cells.get(i)).doubleValue());
            });
            assertEquals(expected, viaExecute, "executeSql");
            try (Connection c = engine.openConnection()) {
                assertEquals(expected, doubles(c, sql), "openConnection");
            }
        }
        try (Connection c = DriverManager.getConnection(factoryUrl(doc))) {
            assertEquals(expected, doubles(c, sql), "OssieSchemaFactory");
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {"0.3.0.dev0", "0.2.0.dev0"})
    void roundOfDoubleInMetricsBreaksTiesAwayFromZero(String version) throws Exception {
        boolean current = isCurrent(version);
        String metric = current ? "np.max_round" : "max_round";
        try (OssieEngine engine = engine(doc(version))) {
            Object max = engine.execute(OssieQuery.builder()
                            .factDataset("np")
                            .values(metric)
                            .build())
                    .getRecords()
                    .get(0)
                    .get(metric);
            assertEquals(5.0, ((Number) max).doubleValue(), metric);
        }
    }

    /**
     * A DECIMAL cast to fewer decimal places, and a legacy {@code AVG} of a DECIMAL column (which
     * Calcite casts to the column's type), round half away from zero on every warehouse, as
     * Postgres, MySQL and H2 cast: 200.00 / 3 is 66.67, 157.00 * 0.005 is 0.79 and the mean of 200,
     * 500 and 157 is 285.67.
     */
    @ParameterizedTest
    @ValueSource(strings = {"0.3.0.dev0", "0.2.0.dev0"})
    void decimalCastsToFewerPlacesRoundOnEveryPath(String version) throws Exception {
        String doc = doc(version);
        String cast = "SELECT CAST(\"amount\" / 3 AS DECIMAL(10, 2)) FROM \"np\" WHERE \"id\" = 2";
        String avg = "SELECT AVG(\"amount\") FROM \"np\" WHERE \"id\" IN (2, 5, 6)";
        String product = "SELECT CAST(\"amount\" * 0.005 AS DECIMAL(10, 2)) FROM \"np\" WHERE \"id\" = 6";
        BigDecimal mean = new BigDecimal(isCurrent(version) ? "285.666667" : "285.67");
        try (OssieEngine engine = engine(doc);
                Connection viaEngine = engine.openConnection();
                Connection viaFactory = DriverManager.getConnection(factoryUrl(doc))) {
            assertEquals(new BigDecimal("66.67"), first(engine.executeSql(cast)), "executeSql");
            assertEquals(mean, first(engine.executeSql(avg)), "executeSql");
            assertEquals(new BigDecimal("0.79"), first(engine.executeSql(product)), "executeSql");
            for (Connection c : List.of(viaEngine, viaFactory)) {
                assertEquals(new BigDecimal("66.67"), first(c, cast), cast);
                assertEquals(mean, first(c, avg), avg);
                assertEquals(new BigDecimal("0.79"), first(c, product), product);
            }
        }
    }

    /**
     * Each operand of a quotient and of a {@code ROUND} is written once in the pushed SQL, so its
     * length grows linearly with nesting: 7 nested divisions or {@code ROUND}s push a few KB, not
     * megabytes. 10.00 / 3.00 / 3.00 / ... also keeps its value where an intermediate quotient has
     * 19 decimal places.
     */
    @ParameterizedTest
    @ValueSource(strings = {"0.3.0.dev0", "0.2.0.dev0"})
    void nestedDivisionsAndRoundsPushLinearSql(String version) throws Exception {
        try (OssieEngine engine = engine(doc(version))) {
            int[] divisions = new int[MAX_NESTING];
            int[] rounds = new int[MAX_NESTING];
            for (int depth = 1; depth <= MAX_NESTING; depth++) {
                String divided = "SELECT " + "\"a\"" + " / \"b\"".repeat(depth) + " FROM \"np\" WHERE \"id\" = 4";
                divisions[depth - 1] = pushedSqlLength(engine, divided);
                BigDecimal quotient = assertInstanceOf(BigDecimal.class, first(engine.executeSql(divided)), divided);
                assertTrue(quotient.scale() >= MIN_QUOTIENT_SCALE, divided + " = " + quotient);
                // each quotient is rounded at its last place, at least the 6th
                assertEquals(10 / Math.pow(3, depth), quotient.doubleValue(), depth * 1e-6, divided);
                StringBuilder rounded = new StringBuilder("\"dbl\" / 4");
                for (int d = depth - 1; d >= 0; d--) rounded = new StringBuilder("ROUND(" + rounded + ", " + d + ")");
                String roundSql = "SELECT " + rounded + " FROM \"np\" WHERE \"id\" = 2";
                rounds[depth - 1] = pushedSqlLength(engine, roundSql);
                assertEquals(-1.0, ((Number) first(engine.executeSql(roundSql))).doubleValue(), roundSql);
            }
            assertLinear(divisions, "divisions");
            assertLinear(rounds, "ROUNDs");
        }
    }

    /** 9999999999999999.99 / 7.00 of a DECIMAL(18, 2) column is exact: the scaling does not overflow. */
    @ParameterizedTest
    @ValueSource(strings = {"0.3.0.dev0", "0.2.0.dev0"})
    void quotientOfAFullDecimalColumnIsExact(String version) throws Exception {
        Quotient q = new Quotient(
                "SELECT \"d18\" / \"b\" FROM \"np\" WHERE \"id\" = 1", new BigDecimal("9999999999999999.99"), SEVEN);
        try (OssieEngine engine = engine(doc(version));
                Connection viaEngine = engine.openConnection()) {
            assertQuotient(q, first(engine.executeSql(q.sql())), 0, "executeSql");
            assertQuotientVia(viaEngine, q, "openConnection");
        }
    }

    /**
     * {@code ROUND} of a DOUBLE keeps every digit of the stored value (123456789012345.67 to 2
     * places is itself) and works for values far outside DECIMAL's range (4.5e299), or fails with
     * an error where the warehouse cannot round it ({@link #roundsHugeDoubles()}).
     */
    @ParameterizedTest
    @ValueSource(strings = {"0.3.0.dev0", "0.2.0.dev0"})
    void roundOfDoubleKeepsEveryDigit(String version) throws Exception {
        String sql = "SELECT ROUND(\"d2\", 2) FROM \"np\" WHERE \"id\" IN (1, 3) ORDER BY \"id\"";
        String huge = "SELECT ROUND(\"d2\", 10) FROM \"np\" WHERE \"id\" = 2";
        try (OssieEngine engine = engine(doc(version))) {
            List<Double> rounded = new ArrayList<>();
            engine.executeSql(sql)
                    .getRecords()
                    .forEach(r -> rounded.add(((Number) r.values().iterator().next()).doubleValue()));
            assertEquals(List.of(123456789012345.67, -0.13), rounded, sql);
            if (roundsHugeDoubles()) {
                assertEquals(4.5e299, ((Number) first(engine.executeSql(huge))).doubleValue(), huge);
            } else {
                assertThrows(SQLException.class, () -> engine.executeSql(huge).getRecords(), huge);
            }
        }
    }

    /**
     * {@code SUM(CASE WHEN b <> 0 THEN a / b END)} returns a value: the quotient is not evaluated,
     * or not an error, on the rows the CASE leaves out.
     */
    @ParameterizedTest
    @ValueSource(strings = {"0.3.0.dev0", "0.2.0.dev0"})
    void guardedQuotientInAnAggregateReturnsAValue(String version) throws Exception {
        String sql = "SELECT SUM(CASE WHEN \"b\" <> 0 THEN \"a\" / \"b\" END) FROM \"npz\"";
        String metric = isCurrent(version) ? "npz.safe_ratio" : "safe_ratio";
        try (OssieEngine engine = engine(doc(version))) {
            assertEquals(2.5, ((Number) first(engine.executeSql(sql))).doubleValue(), 1e-9, sql);
            Object value = engine.execute(OssieQuery.builder()
                            .factDataset("npz")
                            .values(metric)
                            .build())
                    .getRecords()
                    .get(0)
                    .get(metric);
            assertEquals(2.5, ((Number) value).doubleValue(), 1e-9, metric);
        }
    }

    /** Whether the warehouse rounds a DOUBLE outside DECIMAL's range; otherwise it must fail. */
    /** DOUBLEs that {@link #roundOfDoubleIsExactForEveryPlacesForm} rounds, one per row of {@code npr}. */
    private static final double[] ROUNDED_DOUBLES = {
        123456789012345.67, -0.125, 1.005, 2.675, -2.5, 4.5e299, 1.5e38, 8.5e34, -9.5e36, 1.23456789e-10, 0, 7.25e17
    };

    /** The places column of {@code npr}, one per row. */
    private static final int[] PLACES = {2, 2, 2, 2, 0, 10, -1, 1, -2, 13, 3, -1};

    /** The first of the rows of {@code npr} with NULL operands. */
    private static final int NULL_ROW = 100;

    /** Places that {@link #roundOfDoubleIsExactForEveryPlacesForm} rounds to as a literal. */
    private static final int[] LITERAL_PLACES = {-3, -1, 0, 1, 2, 5, 12, 13, 20, 25};

    /**
     * ROUND of a DOUBLE column gives the value Calcite computes (the shortest decimal form rounded
     * half away from zero) for every row, with literal places of every sign and size, with places
     * from a column, and without places: on every engine, with no error.
     */
    @ParameterizedTest
    @ValueSource(strings = {"0.3.0.dev0", "0.2.0.dev0"})
    void roundOfDoubleIsExactForEveryPlacesForm(String version) throws Exception {
        try (OssieEngine engine = engine(doc(version))) {
            List<String> forms = new ArrayList<>();
            forms.add("ROUND(\"d\")");
            forms.add("ROUND(\"d\", \"p\")");
            for (int k : LITERAL_PLACES) forms.add("ROUND(\"d\", " + k + ")");
            for (String form : forms) {
                String sql = "SELECT \"id\", " + form + " FROM \"npr\" WHERE \"id\" < " + NULL_ROW + " ORDER BY \"id\"";
                List<java.util.Map<String, Object>> records =
                        engine.executeSql(sql).getRecords();
                assertEquals(ROUNDED_DOUBLES.length, records.size(), sql);
                for (int k = 0; k < ROUNDED_DOUBLES.length; k++) {
                    Object[] row = records.get(k).values().toArray();
                    int places =
                            form.contains("\"p\"") ? PLACES[k] : form.equals("ROUND(\"d\")") ? 0 : literalPlaces(form);
                    double expected = BigDecimal.valueOf(ROUNDED_DOUBLES[k])
                            .setScale(places, RoundingMode.HALF_UP)
                            .doubleValue();
                    assertEquals(expected, ((Number) row[1]).doubleValue(), sql + " for " + ROUNDED_DOUBLES[k]);
                }
            }
        }
    }

    /**
     * A NULL double, NULL places, a NULL dividend or a NULL divisor gives NULL, for every form of
     * ROUND and of DECIMAL division, and counts as NULL in COUNT and IS NULL.
     */
    @ParameterizedTest
    @ValueSource(strings = {"0.3.0.dev0", "0.2.0.dev0"})
    void nullOperandsGiveNull(String version) throws Exception {
        try (OssieEngine engine = engine(doc(version))) {
            List<String> forms = new ArrayList<>(List.of(
                    "ROUND(\"d\")",
                    "ROUND(\"d\", \"p\")",
                    "ROUND(\"d\" * 2, \"p\")",
                    "\"a\" / \"b\"",
                    "\"a\" / \"b\" / \"b\""));
            for (int k : LITERAL_PLACES) {
                forms.add("ROUND(\"d\", " + k + ")");
                forms.add("ROUND(\"d\" * 2, " + k + ")");
            }
            for (String form : forms) {
                boolean byPlaces = form.contains("\"p\"");
                boolean division = form.contains("/");
                // a warehouse that fails loudly for a ROUND it cannot compute reads the NULL row only
                boolean loud = form.contains("* 2") && !byPlaces && !roundsCompoundExactlyTo(literalPlaces(form));
                String where = " FROM \"npr\" WHERE \"id\" " + (loud ? "= " : ">= ") + NULL_ROW;
                // row NULL_ROW: d and a are NULL; row NULL_ROW + 1: p and b are NULL
                long rows = loud ? 1 : 2;
                long nulls = loud ? 1 : byPlaces || division ? 2 : 1;
                String counts = "SELECT COUNT(" + form + "), SUM(CASE WHEN " + form + " IS NULL THEN 1 ELSE 0 END),"
                        + " MIN(COALESCE(" + form + ", -7))" + where;
                Object[] row =
                        engine.executeSql(counts).getRecords().get(0).values().toArray();
                assertEquals(rows - nulls, ((Number) row[0]).longValue(), counts);
                assertEquals(nulls, ((Number) row[1]).longValue(), counts);
                if (nulls == rows) assertEquals(-7.0, ((Number) row[2]).doubleValue(), counts);
            }
        }
    }

    /**
     * Whether ROUND of a DOUBLE expression that is not a column or a literal is exact at {@code
     * places} on this warehouse (otherwise it fails loudly, as MySQL does past 12 places).
     */
    protected boolean roundsCompoundExactlyTo(int places) {
        return true;
    }

    /**
     * Many DOUBLEs of every magnitude from 1e-6 to 1e20, most with a short decimal form ending in
     * 5 (ties at some place, which a DOUBLE holds only approximately), from a fixed seed.
     */
    private static double[] manyDoubles() {
        java.util.Random random = new java.util.Random(43);
        double[] many = new double[MANY_DOUBLES];
        for (int k = 0; k < many.length; k++) {
            int digits = 1 + random.nextInt(15);
            long unscaled = Math.abs(random.nextLong()) % (long) Math.pow(10, digits);
            if (k % 3 != 0) unscaled = unscaled / 10 * 10 + 5;
            int scale = random.nextInt(digits + 7) - 5;
            double value = BigDecimal.valueOf(unscaled, scale).doubleValue();
            many[k] = k % 2 == 0 ? value : -value;
        }
        return many;
    }

    private static final int MANY_DOUBLES = 400;

    /** {@link #manyDoubles} rounded at many places give Calcite's value on every engine. */
    @Test
    void roundOfManyDoublesMatchesCalcite() throws Exception {
        double[] many = manyDoubles();
        try (OssieEngine engine = engine(doc("0.2.0.dev0"))) {
            for (int k : new int[] {-3, -1, 0, 1, 2, 3, 6, 10, 15}) {
                String sql = "SELECT \"id\", ROUND(\"d\", " + k + ") FROM \"npq\" ORDER BY \"id\"";
                List<java.util.Map<String, Object>> records =
                        engine.executeSql(sql).getRecords();
                for (int i = 0; i < many.length; i++) {
                    double expected = BigDecimal.valueOf(many[i])
                            .setScale(k, RoundingMode.HALF_UP)
                            .doubleValue();
                    Object actual = records.get(i).values().toArray()[1];
                    assertEquals(expected, ((Number) actual).doubleValue(), sql + " for " + many[i]);
                }
            }
        }
    }

    /**
     * Quotients inside AVG, VAR and STDDEV, and quotients fed to an aggregate, are rounded once, at
     * the end: as Postgres, MySQL and H2 give them, and as Calcite gives the exact values. Groups
     * {@code a} and {@code b} of {@code npv}.
     */
    @ParameterizedTest
    @ValueSource(strings = {"0.3.0.dev0", "0.2.0.dev0"})
    void quotientsInsideAggregatesAreRoundedOnce(String version) throws Exception {
        boolean current = isCurrent(version);
        String by = " FROM \"npv\" GROUP BY \"g\" ORDER BY \"g\"";
        java.util.Map<String, List<String>> expected = new java.util.LinkedHashMap<>();
        expected.put(
                "SELECT AVG(\"d\" / 3)" + by,
                current ? List.of("0.2777777777778", "30.4133333333333") : List.of("0.277778", "30.413333"));
        expected.put(
                "SELECT VAR_SAMP(\"d\")" + by,
                current ? List.of("3.083333", "25650.9543") : List.of("3.08", "25650.95"));
        expected.put("SELECT STDDEV_POP(\"f\")" + by, List.of("0.000001", "0.157134"));
        expected.put("SELECT STDDEV_SAMP(\"n\")" + by, current ? List.of("2.516611", "6.027714") : List.of("2", "6"));
        expected.put("SELECT VAR_POP(\"n\")" + by, current ? List.of("4.222222", "24.222222") : List.of("4", "24"));
        expected.put("SELECT AVG(\"f\")" + by, List.of("0.000001", "0.111112"));
        expected.put("SELECT AVG(\"n\")" + by, current ? List.of("0.666667", "-0.666667") : List.of("0", "0"));
        expected.put(
                "SELECT \"f\" / 2 FROM \"npv\" ORDER BY \"id\"",
                List.of("0.0000005", "-0.0000005", "0.000001", "0.1666665", "-0.0000015", "0.0000025"));
        String doc = doc(version);
        List<String> wrong = new ArrayList<>();
        try (OssieEngine engine = engine(doc);
                Connection viaEngine = engine.openConnection();
                Connection viaFactory = DriverManager.getConnection(factoryUrl(doc))) {
            for (java.util.Map.Entry<String, List<String>> e : expected.entrySet()) {
                List<Object> viaExecute = new ArrayList<>();
                for (java.util.Map<String, Object> r :
                        engine.executeSql(e.getKey()).getRecords()) {
                    viaExecute.add(r.values().iterator().next());
                }
                compareDecimals(e.getKey() + " (executeSql)", e.getValue(), viaExecute, wrong);
                compareDecimals(e.getKey() + " (openConnection)", e.getValue(), column(viaEngine, e.getKey()), wrong);
                compareDecimals(e.getKey() + " (factory)", e.getValue(), column(viaFactory, e.getKey()), wrong);
            }
        }
        assertEquals(List.of(), wrong, version);
    }

    /**
     * Quotients read by {@code HAVING}, by window aggregates, by products and by variances, on
     * table {@code npw}: each runs on every path and gives the exact value rounded once at the
     * scale the result is declared with ({@link #EXACT_ONCE}), or, for a variance of a quotient,
     * within the rounding of the quotient at its declared scale ({@link #TYPED_OPERANDS}).
     */
    @ParameterizedTest
    @ValueSource(strings = {"0.3.0.dev0", "0.2.0.dev0"})
    void havingWindowsAndProductsOverQuotientsAreExact(String version) throws Exception {
        String doc = doc(version);
        List<String> wrong = new ArrayList<>();
        try (OssieEngine engine = engine(doc);
                Connection viaEngine = engine.openConnection();
                Connection viaFactory = DriverManager.getConnection(factoryUrl(doc))) {
            for (Connection c : List.of(viaEngine, viaFactory)) {
                String path = c == viaEngine ? " (openConnection)" : " (factory)";
                for (java.util.Map.Entry<String, List<String>> e : EXACT_ONCE.entrySet()) {
                    compareAtDeclaredScale(e.getKey() + path, e.getValue(), c, e.getKey(), wrong, Slack.NONE);
                }
                for (java.util.Map.Entry<String, List<String>> e : ROUNDED_ROWS.entrySet()) {
                    compareAtDeclaredScale(e.getKey() + path, e.getValue(), c, e.getKey(), wrong, Slack.ROW_HALVES);
                }
                for (java.util.Map.Entry<String, List<String>> e : TYPED_OPERANDS.entrySet()) {
                    compareAtDeclaredScale(e.getKey() + path, e.getValue(), c, e.getKey(), wrong, Slack.TYPED);
                }
                for (java.util.Map.Entry<String, List<String>> e : HAVING.entrySet()) {
                    List<String> keys = new ArrayList<>();
                    try (Statement st = c.createStatement();
                            ResultSet rs = st.executeQuery(e.getKey())) {
                        while (rs.next()) keys.add(rs.getString(1));
                    } catch (SQLException x) {
                        keys.add("ERROR " + rootMessage(x));
                    }
                    if (!keys.equals(e.getValue())) wrong.add(e.getKey() + path + " gave " + keys);
                }
            }
        }
        assertEquals(List.of(), wrong, version);
    }

    private static final String W_GROUPS = " FROM \"npw\" GROUP BY \"g\" ORDER BY \"g\"";

    private static final String W_ROWS = " FROM \"npw\" ORDER BY \"id\"";

    /** Exact values, to more places than any declared scale. */
    private static final java.util.Map<String, List<String>> EXACT_ONCE = java.util.Map.of(
            "SELECT \"g\", AVG(\"d\" / 3)" + W_GROUPS,
            List.of(
                    "0.008333333333333333333333333333333",
                    "30.518888888888888888888888888888889",
                    "1.666666666666666666666666666666667"),
            "SELECT \"g\", STDDEV_SAMP(\"f\")" + W_GROUPS,
            List.of("0.000001527525231651946668862682", "0.192448453920350665240961917017", "null"),
            "SELECT \"g\", STDDEV_POP(\"d\")" + W_GROUPS,
            List.of("0.005", "130.549159663664204257488601960903", "0"),
            "SELECT \"id\", SUM(\"d\" / 3) OVER (ORDER BY \"id\" ROWS BETWEEN 1 PRECEDING AND CURRENT ROW)" + W_ROWS,
            List.of(
                    "0.006666666666666666666666666666667",
                    "0.016666666666666666666666666666667",
                    "0.01",
                    "92.056666666666666666666666666666667",
                    "91.223333333333333333333333333333333",
                    "-0.5",
                    "2"),
            "SELECT \"id\", STDDEV_POP(\"d\") OVER (PARTITION BY \"g\")" + W_ROWS,
            List.of(
                    "0.005",
                    "0.005",
                    "0.005",
                    "130.549159663664204257488601960903",
                    "130.549159663664204257488601960903",
                    "130.549159663664204257488601960903",
                    "0"),
            "SELECT \"id\", AVG(\"d\" / 7) OVER (PARTITION BY \"g\")" + W_ROWS,
            List.of(
                    "0.003571428571428571428571428571429",
                    "0.003571428571428571428571428571429",
                    "0.003571428571428571428571428571429",
                    "13.079523809523809523809523809523810",
                    "13.079523809523809523809523809523810",
                    "13.079523809523809523809523809523810",
                    "0.714285714285714285714285714285714"),
            "SELECT \"g\", AVG(\"d\") FROM \"npw\" GROUP BY \"g\" HAVING AVG(\"d\") >= 0.5 ORDER BY \"g\"",
            List.of("91.556666666666666666666666666666667", "5"),
            "SELECT \"id\", (\"d\" / 3) * (\"d\" / 7)" + W_ROWS,
            List.of(
                    "0.000019047619047619047619047619",
                    "0.000042857142857142857142857143",
                    "null",
                    "3631.898519047619047619047619047619",
                    "0.297619047619047619047619047619",
                    "0.047619047619047619047619047619",
                    "1.190476190476190476190476190476"));

    /**
     * Exact values of sums of products of quotients. A product of quotients has a declared scale, and
     * a warehouse that rounds each row's product there (DuckDB) sums values that are each within half
     * a unit, so the sum of a group's (at most three) rows is within 1.5 units of the exact sum; one
     * that keeps more places is closer.
     */
    private static final java.util.Map<String, List<String>> ROUNDED_ROWS = java.util.Map.of(
            "SELECT \"g\", SUM((\"d\" / 3) * (\"d\" / 7))" + W_GROUPS,
            List.of(
                    "0.000061904761904761904761904762",
                    "3632.243757142857142857142857142857",
                    "1.190476190476190476190476190476"));

    /**
     * Exact values of variances of a quotient. Calcite squares the quotient cast to its type and sums
     * it as it is, so where a warehouse computes the quotient with more places the two differ in the
     * last places of the variance's scale.
     */
    private static final java.util.Map<String, List<String>> TYPED_OPERANDS = java.util.Map.of(
            "SELECT \"g\", VAR_POP(\"d\" / 3)" + W_GROUPS,
            List.of("0.000002777777777777777777777778", "1893.675898765432098765432098765432", "0"),
            "SELECT \"g\", VAR_SAMP(\"d\" / 3)" + W_GROUPS,
            List.of("0.000005555555555555555555555556", "2840.513848148148148148148148148148", "null"),
            "SELECT \"g\", STDDEV_SAMP(\"d\" / 3)" + W_GROUPS,
            List.of("0.002357022603955158414669481207", "53.296471254184813507992196425682", "null"));

    /** Groups kept by {@code HAVING} over means, deviations and quotients. */
    private static final java.util.Map<String, List<String>> HAVING = java.util.Map.of(
            "SELECT \"g\" FROM \"npw\" GROUP BY \"g\" HAVING AVG(\"d\") >= 0.5 ORDER BY \"g\"",
            List.of("b", "c"),
            "SELECT \"g\" FROM \"npw\" GROUP BY \"g\" HAVING STDDEV_POP(\"d\") >= 0 ORDER BY \"g\"",
            List.of("a", "b", "c"),
            "SELECT \"g\" FROM \"npw\" GROUP BY \"g\" HAVING VAR_SAMP(\"d\") IS NULL ORDER BY \"g\"",
            List.of("c"),
            "SELECT \"g\" FROM \"npw\" GROUP BY \"g\" HAVING AVG(\"d\" / 3) > 0.3 ORDER BY \"g\"",
            List.of("b", "c"),
            "SELECT \"g\" FROM \"npw\" GROUP BY \"g\" HAVING STDDEV_SAMP(\"f\") > 0.0000015 ORDER BY \"g\"",
            List.of("a", "b"));

    /**
     * Column 2 of {@code sql}, at the scale its metadata declares, against {@code exact} rounded
     * half up at that scale; with {@link Slack#ROW_HALVES}, within 1.5 units of that scale (half a unit for each of at most
     * three rows); with
     * {@link Slack#TYPED}, within half a unit of that scale and 1e-9, or a
     * relative 1e-9 (the rounding of quotients at their declared scales, which a product carries).
     */
    private static void compareAtDeclaredScale(
            String what, List<String> exact, Connection c, String sql, List<String> wrong, Slack slack) {
        List<String> got = new ArrayList<>();
        boolean same;
        try (Statement st = c.createStatement();
                ResultSet rs = st.executeQuery(sql)) {
            int scale = rs.getMetaData().getScale(2);
            boolean decimal = rs.getMetaData().getColumnType(2) == java.sql.Types.DECIMAL;
            List<BigDecimal> values = new ArrayList<>();
            while (rs.next()) {
                Object o = rs.getObject(2);
                values.add(o == null ? null : new BigDecimal(o.toString()));
                got.add(String.valueOf(o));
            }
            same = values.size() == exact.size();
            for (int k = 0; same && k < values.size(); k++) {
                BigDecimal value = values.get(k);
                if (exact.get(k).equals("null") || value == null) {
                    same = exact.get(k).equals("null") && value == null;
                    continue;
                }
                BigDecimal expected = new BigDecimal(exact.get(k));
                if (slack == Slack.ROW_HALVES && decimal) {
                    same = value.subtract(expected).abs().compareTo(new BigDecimal("1.5").movePointLeft(scale)) <= 0;
                } else if (slack == Slack.TYPED) {
                    BigDecimal error = value.subtract(expected).abs();
                    BigDecimal halfUnit = decimal ? new BigDecimal("0.5").movePointLeft(scale) : BigDecimal.ZERO;
                    same = error.compareTo(halfUnit.add(new BigDecimal("1e-9"))) <= 0
                            || error.compareTo(expected.abs().multiply(new BigDecimal("1e-9"))) <= 0;
                } else if (decimal) {
                    same = value.setScale(scale, java.math.RoundingMode.HALF_UP)
                                    .compareTo(expected.setScale(scale, java.math.RoundingMode.HALF_UP))
                            == 0;
                } else {
                    same = value.subtract(expected)
                                    .abs()
                                    .compareTo(expected.abs().multiply(new BigDecimal("1e-12")))
                            <= 0;
                }
            }
            if (!same) wrong.add(what + " gave " + got + " at scale " + scale);
        } catch (SQLException x) {
            wrong.add(what + " failed: " + rootMessage(x));
        }
    }

    /** How far from the exact value, at the declared scale, a result may be. */
    private enum Slack {
        NONE,
        ROW_HALVES,
        TYPED
    }

    private static List<Object> column(Connection c, String sql) throws SQLException {
        List<Object> values = new ArrayList<>();
        try (Statement st = c.createStatement();
                ResultSet rs = st.executeQuery(sql)) {
            while (rs.next()) values.add(rs.getObject(1));
        }
        return values;
    }

    private static void compareDecimals(String what, List<String> expected, List<Object> actual, List<String> wrong) {
        boolean same = expected.size() == actual.size();
        for (int k = 0; same && k < expected.size(); k++) {
            same = actual.get(k) != null
                    && new BigDecimal(actual.get(k).toString()).compareTo(new BigDecimal(expected.get(k))) == 0;
        }
        if (!same) wrong.add(what + " gave " + actual + ", not " + expected);
    }

    /**
     * DOUBLEs from 1e16 to 1e22 with few digits, many of them a decimal exactly halfway between
     * two DOUBLEs (where a warehouse's text of a DOUBLE may not be its shortest form).
     */
    private static double[] hugeDoubles() {
        java.util.Random random = new java.util.Random(53);
        double[] huge = new double[HUGE_DOUBLES];
        huge[0] = -2.1021628631605E17;
        huge[1] = 2.5E16;
        for (int k = 2; k < huge.length; k++) {
            int digits = 1 + random.nextInt(15);
            long unscaled = 1 + Math.abs(random.nextLong()) % (long) Math.pow(10, digits);
            int exponent = 16 - digits + 1 + random.nextInt(7);
            double value =
                    BigDecimal.valueOf(unscaled).scaleByPowerOfTen(exponent).doubleValue();
            huge[k] = k % 2 == 0 ? value : -value;
        }
        return huge;
    }

    private static final int HUGE_DOUBLES = 2_000;

    /**
     * ROUND of a DOUBLE from 1e16 up, to negative places, rounds its shortest form as Calcite does,
     * or fails with an error that says it cannot be done exactly; never another value.
     */
    @Test
    void roundOfHugeDoublesToNegativePlacesIsExactOrFails() throws Exception {
        double[] huge = hugeDoubles();
        List<String> wrong = new ArrayList<>();
        try (OssieEngine engine = engine(doc("0.2.0.dev0"))) {
            for (int k : new int[] {-1, -2, -3, -5, -8, -12, 0, 2}) {
                hugeRange(engine, huge, k, 1, huge.length, wrong);
            }
        }
        assertEquals(List.of(), wrong.stream().limit(10).toList());
    }

    /** Checks rows {@code from..to}, splitting the range where the statement fails. */
    private static void hugeRange(OssieEngine engine, double[] huge, int k, int from, int to, List<String> wrong)
            throws Exception {
        String sql = "SELECT \"id\", ROUND(\"d\", " + k + ") FROM \"nph\" WHERE \"id\" BETWEEN " + from + " AND " + to
                + " ORDER BY \"id\"";
        List<java.util.Map<String, Object>> records;
        try {
            records = engine.executeSql(sql).getRecords();
        } catch (Exception e) {
            if (from == to) {
                if (!messages(e).contains("cannot be done exactly")) wrong.add(sql + ": " + rootMessage(e));
                return;
            }
            int middle = (from + to) / 2;
            hugeRange(engine, huge, k, from, middle, wrong);
            hugeRange(engine, huge, k, middle + 1, to, wrong);
            return;
        }
        for (java.util.Map<String, Object> record : records) {
            Object[] row = record.values().toArray();
            int id = ((Number) row[0]).intValue();
            double expected = BigDecimal.valueOf(huge[id - 1])
                    .setScale(k, RoundingMode.HALF_UP)
                    .doubleValue();
            double actual = ((Number) row[1]).doubleValue();
            if (Double.compare(expected, actual) != 0) {
                wrong.add("ROUND(" + huge[id - 1] + ", " + k + ") gave " + actual + ", not " + expected);
            }
        }
    }

    private static String messages(Throwable t) {
        StringBuilder all = new StringBuilder();
        for (Throwable c = t; c != null; c = c.getCause())
            all.append(c.getMessage()).append('\n');
        return all.toString();
    }

    private static String rootMessage(Throwable t) {
        Throwable root = t;
        while (root.getCause() != null) root = root.getCause();
        return String.valueOf(root.getMessage());
    }

    private static int literalPlaces(String form) {
        return Integer.parseInt(
                form.substring(form.indexOf(", ") + 2, form.length() - 1).trim());
    }

    protected boolean roundsHugeDoubles() {
        return true;
    }

    /** Longest pushed SQL for 7 nested divisions or ROUNDs. */
    private static final int MAX_PUSHED_LENGTH = 8_000;

    private static final int MAX_NESTING = 7;

    /** Each extra level adds about as much SQL as the second one did, and 7 levels stay small. */
    private static void assertLinear(int[] lengths, String what) {
        int step = lengths[1] - lengths[0];
        for (int k = 2; k < lengths.length; k++) {
            assertTrue(
                    lengths[k] - lengths[k - 1] <= step * 3 / 2 + 32,
                    "pushed SQL for 1.." + lengths.length + " nested " + what + " is " + Arrays.toString(lengths));
        }
        assertTrue(
                lengths[lengths.length - 1] <= MAX_PUSHED_LENGTH,
                "pushed SQL for 1.." + lengths.length + " nested " + what + " is " + Arrays.toString(lengths));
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

    private static Object first(OssieResult result) {
        return result.getRecords().get(0).values().iterator().next();
    }

    private static Object first(Connection c, String sql) throws SQLException {
        try (Statement st = c.createStatement();
                ResultSet rs = st.executeQuery(sql)) {
            assertTrue(rs.next(), sql);
            return rs.getObject(1);
        }
    }

    private record Quotient(String sql, BigDecimal dividend, BigDecimal divisor) {}

    private void assertQuotientVia(Connection c, Quotient q, String path) throws SQLException {
        try (Statement st = c.createStatement();
                ResultSet rs = st.executeQuery(q.sql())) {
            assertTrue(rs.next(), path + ": " + q.sql());
            assertQuotient(q, rs.getObject(1), rs.getMetaData().getScale(1), path);
        }
    }

    private static void assertQuotient(Quotient q, Object value, int declaredScale, String path) {
        String what = path + ": " + q.sql() + " = " + value;
        BigDecimal actual = assertInstanceOf(BigDecimal.class, value, what);
        int places = actual.scale();
        assertTrue(
                places >= Math.max(MIN_QUOTIENT_SCALE, declaredScale),
                what + " has too few decimal places (declared " + declaredScale + ")");
        assertEquals(q.dividend().divide(q.divisor(), places, RoundingMode.HALF_UP), actual, what);
    }

    private static List<List<Double>> doubles(Connection c, String sql) throws SQLException {
        List<List<Double>> columns = List.of(new ArrayList<>(), new ArrayList<>(), new ArrayList<>());
        try (Statement st = c.createStatement();
                ResultSet rs = st.executeQuery(sql)) {
            while (rs.next()) {
                for (int i = 0; i < 3; i++) columns.get(i).add(rs.getDouble(i + 1));
            }
        }
        return columns;
    }

    private static boolean isCurrent(String version) {
        return version.equals("0.3.0.dev0");
    }

    private static String doc(String version) {
        return isCurrent(version) ? CURRENT_DOC : LEGACY_DOC;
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
        Path yaml = Files.writeString(Files.createTempFile(modelDir, "numeric-", ".yaml"), doc);
        String credentials =
                user() == null ? "" : ",\"jdbcUser\":\"" + user() + "\",\"jdbcPassword\":\"" + password() + "\"";
        String model = "{\"version\":\"1.0\",\"defaultSchema\":\"Numeric\",\"schemas\":[{\"name\":\"Numeric\","
                + "\"type\":\"custom\",\"factory\":\"bi.saiku.ossie.sql.internal.OssieSchemaFactory\","
                + "\"operand\":{\"ossieYaml\":\"" + yaml + "\",\"jdbcUrl\":\"" + jdbcUrl() + "\"" + credentials
                + "}}]}";
        Path json = Files.writeString(Files.createTempFile(modelDir, "numeric-", ".json"), model);
        String typeSystem =
                "0.3.0.dev0".equals(new OssieYamlReader().readString(doc).getVersion())
                        ? ";typeSystem=bi.saiku.ossie.sql.internal.OssieTypeSystem#INSTANCE"
                        : "";
        return "jdbc:calcite:model=" + json + ";caseSensitive=false" + typeSystem;
    }
}
