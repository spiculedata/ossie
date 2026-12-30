/*
 *   Copyright 2026 Spicule Ltd
 *   Apache License, Version 2.0.
 */
package bi.saiku.ossie.sql.pushdown;

import static org.junit.jupiter.api.Assertions.assertEquals;

import bi.saiku.ossie.sql.OssieEngine;
import java.math.BigDecimal;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.List;
import java.util.stream.Stream;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.TestInstance;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;

/**
 * DuckDB's DECIMAL quotients, averages, variances and narrowing casts give the values H2 gives
 * through Ossie (H2 divides DECIMALs exactly, at Calcite's declared scale), for both document
 * versions, except where H2 departs from Calcite ({@link #expected}). These are the review's PX44 and PR44 repros of #44; the fix is owned by #43
 * (NumericUnparse), so on a branch without it these tests fail.
 */
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class DuckDbExactDivisionReproTest {

    private static final String[][] ROWS = {
        {"1", "a", "1.00", "1.0000", "0.000001", "9223372036854775800", "1"},
        {"2", "a", "-1.00", "-2.5000", "-0.000001", "9223372036854775801", "-2"},
        {"3", "a", "2.50", "12345678901234567890.1234", "0.000002", "9223372036854775807", "3"},
        {"4", "b", "-2.50", "-0.0005", "0.333333", "3000000000", "-7"},
        {"5", "b", "276.17", "99999999999999999999999.9999", "-0.000003", "3000000001", "5"},
        {"6", "b", "0.05", "0.0015", "0.000005", "3000000003", "0"}
    };

    /** Row expressions, read for every row with a non-zero id. */
    private static final String[] EXPRESSIONS = {
        // PX44
        "\"d\" / 3",
        "\"d\" / 7",
        "\"d\" / -3",
        "\"d\" / 8",
        "-\"d\" / 8",
        "\"d\" / 0.3",
        "\"e\" / 3",
        "\"e\" / 7",
        "\"d\" / \"e\"",
        "\"f\" / 7",
        "\"f\" / 2",
        "\"n\" / 0.3",
        "\"n\" / 4.0",
        "\"b\" / 2.5",
        "\"d\" * \"f\" / 3",
        "CAST(\"d\" / 7 AS DECIMAL(10,2))",
        "CAST(\"f\" AS DECIMAL(10,5))",
        "CAST(\"d\" AS DECIMAL(10,1))",
        "CAST(\"e\" / 7 AS DECIMAL(38,2))",
        // PR44: a literal divisor after a CAST, a product, and a 38-digit dividend
        "CAST(\"f\" AS DECIMAL(18,8)) / 2",
        "CAST(\"f\" AS DECIMAL(18,8)) / 4",
        "\"f\" * \"f\" / 2",
        "CAST(\"e\" AS DECIMAL(38,20)) / 3",
        "\"d\" * \"f\" / NULLIF(\"n\", 0)"
    };

    /** Aggregates, per group. */
    private static final String[] AGGREGATES = {
        "AVG(\"d\")",
        "AVG(\"e\")",
        "AVG(\"f\")",
        "AVG(\"b\")",
        "AVG(\"n\")",
        "VAR_POP(\"b\")",
        "VAR_SAMP(\"d\")",
        "STDDEV_POP(\"f\")",
        "STDDEV_SAMP(\"n\")",
        "VAR_POP(\"n\")",
        "SUM(\"d\") / COUNT(\"d\")",
        "AVG(\"d\" / 3)",
        "CAST(AVG(\"d\") AS DECIMAL(10,1))"
    };

    @TempDir
    static Path dir;

    @BeforeAll
    void seed() throws SQLException {
        for (String url : List.of(duckDbUrl(), h2Url())) {
            try (Connection c = DriverManager.getConnection(url);
                    Statement st = c.createStatement()) {
                st.execute("DROP TABLE IF EXISTS dx");
                st.execute("CREATE TABLE dx (id INT, g VARCHAR(2), d DECIMAL(10,2), e DECIMAL(30,4),"
                        + " f DECIMAL(10,6), b BIGINT, n INT)");
                for (String[] r : ROWS) {
                    st.execute("INSERT INTO dx VALUES (" + r[0] + ", '" + r[1] + "', " + r[2] + ", " + r[3] + ", "
                            + r[4] + ", " + r[5] + ", " + r[6] + ")");
                }
            }
        }
    }

    static Stream<Arguments> cases() {
        List<Arguments> cases = new ArrayList<>();
        for (String version : List.of("0.3.0.dev0", "0.2.0.dev0")) {
            for (String x : EXPRESSIONS) {
                cases.add(Arguments.of(
                        version, "SELECT \"id\", " + x + " FROM \"dx\" WHERE \"id\" <> 0 ORDER BY \"id\""));
            }
            for (String x : AGGREGATES) {
                cases.add(Arguments.of(version, "SELECT \"g\", " + x + " FROM \"dx\" GROUP BY \"g\" ORDER BY \"g\""));
            }
        }
        return cases.stream();
    }

    @ParameterizedTest(name = "{0}: {1}")
    @MethodSource("cases")
    void duckDbGivesTheValuesH2Gives(String version, String sql) throws Exception {
        assertEquals(expected(version, sql), rows(duckDbUrl(), version, sql), sql);
    }

    /**
     * H2's rows for {@code sql}, except where H2 departs from Calcite: in a legacy document, AVG of
     * a BIGINT column is a BIGINT, which Calcite truncates (the integer mean of group a is
     * 27670116110564327408 / 3 = 9223372036854775802.67, so 9223372036854775802, as on MySQL and
     * MariaDB) while H2's cast to BIGINT rounds it to ...803.
     */
    private List<String> expected(String version, String sql) throws Exception {
        if (version.equals("0.2.0.dev0") && sql.contains("AVG(\"b\")")) {
            return List.of("a:9223372036854775802", "b:3000000001");
        }
        return rows(h2Url(), version, sql);
    }

    private List<String> rows(String url, String version, String sql) throws Exception {
        try (OssieEngine engine = OssieEngine.builder()
                        .jdbcUrl(url)
                        .semanticModelYaml(model(version))
                        .build();
                Connection c = engine.openConnection();
                Statement st = c.createStatement();
                ResultSet rs = st.executeQuery(sql)) {
            List<String> rows = new ArrayList<>();
            while (rs.next()) {
                Object value = rs.getObject(2);
                String text = value instanceof BigDecimal bd
                        ? bd.stripTrailingZeros().toPlainString()
                        : value == null
                                ? null
                                : new BigDecimal(value.toString())
                                        .stripTrailingZeros()
                                        .toPlainString();
                rows.add(rs.getString(1) + ":" + text);
            }
            return rows;
        } catch (SQLException e) {
            return List.of("ERROR");
        }
    }

    private static String model(String version) {
        StringBuilder fields = new StringBuilder();
        boolean current = version.startsWith("0.3");
        for (String x : "id g d e f b n".split(" ")) {
            fields.append(
                    current
                            ? "  - {name: " + x + ", expression: {sql: \"" + x + "\"}}\n"
                            : "    - name: " + x + "\n      expression: {dialects: [{dialect: ANSI_SQL, expression: "
                                    + x + "}]}\n");
        }
        return current
                ? "version: 0.3.0.dev0\nname: P\ndatasets:\n- name: dx\n  source: dx\n  primary_key: [id]\n  fields:\n"
                        + fields
                : "version: 0.2.0.dev0\nsemantic_model:\n- name: P\n  datasets:\n  - name: dx\n    source: dx\n"
                        + "    primary_key: [id]\n    fields:\n" + fields;
    }

    private static String duckDbUrl() {
        return "jdbc:duckdb:" + dir.resolve("repro.duckdb").toAbsolutePath();
    }

    private static String h2Url() {
        return "jdbc:h2:" + dir.resolve("repro-h2").toAbsolutePath();
    }
}
