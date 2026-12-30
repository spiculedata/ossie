/*
 *   Copyright 2026 Spicule Ltd
 *   Apache License, Version 2.0.
 */
package bi.saiku.ossie.sql.pushdown;

import static org.junit.jupiter.api.Assertions.assertEquals;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.List;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestInstance;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

/**
 * Averages, variances and decimal quotients of values with more digits than a DOUBLE holds come
 * back exact, for raw SQL on each path and both document versions. Run here on H2, PostgreSQL, MySQL
 * and MariaDB. DuckDB, which divides DECIMALs in DOUBLE and truncates some narrowing casts, fails
 * it until #43 (NumericUnparse) lands: its subclass is on the test-only branch
 * {@code tests/duckdb-exact-division}, which #43 takes in.
 */
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
public abstract class ExactArithmeticRoundTripContract {

    private static final String CURRENT_DOC =
            """
            version: 0.3.0.dev0
            name: M
            datasets:
            - name: exact_vals
              source: exact_vals
              primary_key: [id]
              fields:
              - {name: id, expression: {sql: "id"}}
            - name: exact_spread
              source: exact_spread
              primary_key: [id]
              fields:
              - {name: id, expression: {sql: "id"}}
            - name: exact_money
              source: exact_money
              primary_key: [id]
              fields:
              - {name: id, expression: {sql: "id"}}
            """;

    private static final String LEGACY_DOC =
            """
            version: 0.2.0.dev0
            semantic_model:
            - name: M
              datasets:
              - name: exact_vals
                source: exact_vals
                primary_key: [id]
                fields:
                - name: id
                  expression: {dialects: [{dialect: ANSI_SQL, expression: id}]}
              - name: exact_spread
                source: exact_spread
                primary_key: [id]
                fields:
                - name: id
                  expression: {dialects: [{dialect: ANSI_SQL, expression: id}]}
              - name: exact_money
                source: exact_money
                primary_key: [id]
                fields:
                - name: id
                  expression: {dialects: [{dialect: ANSI_SQL, expression: id}]}
            """;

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
            st.execute("DROP TABLE IF EXISTS exact_vals");
            st.execute("CREATE TABLE exact_vals (id INT, k BIGINT, d DECIMAL(30,4))");
            st.execute("INSERT INTO exact_vals VALUES (1, 9223372036854775807, 12345678901234567890.1234)");
            st.execute("INSERT INTO exact_vals VALUES (2, 9223372036854775806, 1.0000)");
            st.execute("INSERT INTO exact_vals VALUES (3, 9223372036854775800, -2.0000)");
            st.execute("INSERT INTO exact_vals VALUES (4, NULL, NULL)");
            st.execute("DROP TABLE IF EXISTS exact_money");
            st.execute("CREATE TABLE exact_money (id INT, amount DECIMAL(10,2))");
            st.execute("INSERT INTO exact_money VALUES (1, 100.00), (2, 50.00), (3, 1507.00), (4, 0.00), (5, 0.00),"
                    + " (6, 0.00)");
            st.execute("DROP TABLE IF EXISTS exact_spread");
            st.execute("CREATE TABLE exact_spread (id INT, x BIGINT)");
            st.execute(
                    "INSERT INTO exact_spread VALUES (1, 3000000000), (2, 3000000001), (3, 3000000002), (4, 3000000003)");
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {"0.3.0.dev0", "0.2.0.dev0"})
    void averageOfLargeIntegersIsExact(String version) throws Exception {
        // (2^63 - 1) + (2^63 - 2) + (2^63 - 8) = 27670116110564327413, / 3 = 9223372036854775804.33...
        // Calcite's AVG of a BIGINT is a BIGINT, truncated; the Ossie type system's is DECIMAL(38, 6)
        String expected = version.equals("0.3.0.dev0") ? "9223372036854775804.333333" : "9223372036854775804";
        assertOnEveryPath(version, "SELECT AVG(\"k\") FROM \"exact_vals\"", expected, -1);
    }

    @ParameterizedTest
    @ValueSource(strings = {"0.3.0.dev0", "0.2.0.dev0"})
    void castToFewerPlacesRoundsHalfAwayFromZero(String version) throws Exception {
        // 1657.00 / 6 = 276.1666...: Calcite's default type system casts the mean back to
        // DECIMAL(10, 2), the Ossie one keeps 6 places; DuckDB truncated the cast back to 276.16
        String mean = version.equals("0.3.0.dev0") ? "276.166667" : "276.17";
        assertOnEveryPath(version, "SELECT AVG(\"amount\") FROM \"exact_money\"", mean, -1);
        // 50.00 / 7 = 7.142857..., 1507.00 / 7 = 215.2857...
        assertOnEveryPath(
                version,
                "SELECT CAST(\"amount\" / 7 AS DECIMAL(10, 1)) FROM \"exact_money\" WHERE \"id\" = 3",
                "215.3",
                -1);
    }

    @Test
    void varianceOfLargeCloseValuesIsExact() throws Exception {
        // Calcite computes it from sums of squares in DECIMAL(38, 6) under the Ossie type system
        // (0.3 documents); the default one (legacy documents) keeps BIGINT, whose square of the sum
        // overflows: MySQL raises the error, other warehouses widen
        assertOnEveryPath("0.3.0.dev0", "SELECT VAR_POP(\"x\") FROM \"exact_spread\"", "1.25", -1);
    }

    @ParameterizedTest
    @ValueSource(strings = {"0.3.0.dev0", "0.2.0.dev0"})
    void decimalQuotientIsExact(String version) throws Exception {
        // warehouses return a quotient to different scales (PostgreSQL to 4 places here, H2 to 24),
        // so the value is compared to four places: every digit before the point must be right
        assertOnEveryPath(
                version, "SELECT \"d\" / 3 FROM \"exact_vals\" WHERE \"id\" = 1", "4115226300411522630.0411", 4);
        assertOnEveryPath(version, "SELECT \"d\" / 3 FROM \"exact_vals\" WHERE \"id\" = 3", "-0.6667", 4);
    }

    /** Every path gives {@code expected}; rounded half up to {@code scale} places first unless it is negative. */
    private void assertOnEveryPath(String version, String sql, String expected, int scale) throws Exception {
        String doc = version.equals("0.3.0.dev0") ? CURRENT_DOC : LEGACY_DOC;
        new RoundTripPaths(jdbcUrl(), user(), password(), modelDir).forEachPath(doc, (path, run) -> {
            List<List<Object>> rows = run.rows(sql);
            assertEquals(1, rows.size(), path + ": " + rows);
            Object value = rows.get(0).get(0);
            BigDecimal returned = new BigDecimal(String.valueOf(value));
            BigDecimal actual = scale < 0 ? returned : returned.setScale(scale, RoundingMode.HALF_UP);
            assertEquals(
                    0,
                    new BigDecimal(expected).compareTo(actual),
                    path + ": " + sql + " gave " + value + " ("
                            + value.getClass().getSimpleName() + "), not " + expected);
        });
    }
}
