/*
 *   Copyright 2026 Spicule Ltd
 *   Apache License, Version 2.0.
 */
package bi.saiku.ossie.sql.semantics;

import static org.junit.jupiter.api.Assertions.assertEquals;

import bi.saiku.ossie.sql.OssieEngine;
import bi.saiku.ossie.sql.OssieQuery;
import java.io.IOException;
import java.math.BigDecimal;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.Statement;
import java.util.Comparator;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

/**
 * {@code AVG} is the arithmetic mean whatever the argument type: an average of integers or of
 * DECIMALs keeps its fractional part (at least six decimal places) instead of being cast back to
 * the argument type. Runs on H2 through the engine's Calcite connection ({@code 0.3.0.dev0}).
 */
class AverageResultTypeTest {

    private static final String MODEL =
            """
            version: 0.3.0.dev0
            name: Avg
            datasets:
            - name: m
              source: MEASURES
              primary_key: [id]
              fields:
              - {name: id, expression: {sql: ID}}
              - {name: qty, expression: {sql: QTY}}
              - {name: big, expression: {sql: BIG}}
              - {name: amount, expression: {sql: AMOUNT}}
              - {name: ratio, expression: {sql: RATIO}}
              metrics:
              - {name: avg_qty, expression: {sql: AVG(qty)}}
              - {name: avg_big, expression: {sql: AVG(big)}}
              - {name: avg_amount, expression: {sql: AVG(amount)}}
              - {name: avg_ratio, expression: {sql: AVG(ratio)}}
            metrics:
            - {name: total_amount, expression: {sql: SUM(m.amount)}}
            - {name: mean_qty, expression: {sql: AVG(m.qty)}}
            """;

    private static Path dir;
    private static String jdbcUrl;

    @BeforeAll
    static void seed() throws Exception {
        dir = Files.createTempDirectory("ossie-avg-");
        jdbcUrl = "jdbc:h2:" + dir.resolve("avg").toAbsolutePath() + ";AUTO_SERVER=TRUE";
        try (Connection c = DriverManager.getConnection(jdbcUrl, "sa", "");
                Statement st = c.createStatement()) {
            st.execute("CREATE TABLE MEASURES (ID INT PRIMARY KEY, QTY INT, BIG BIGINT, AMOUNT DECIMAL(10, 2),"
                    + " RATIO DOUBLE)");
            st.execute("INSERT INTO MEASURES VALUES (1, 1, 9000000000000000000, 100.00, 1.0),"
                    + " (2, 2, 9000000000000000001, 50.00, 2.0), (3, 5, NULL, 0.50, NULL)");
        }
    }

    @AfterAll
    static void cleanUp() throws IOException {
        try (var walk = Files.walk(dir)) {
            walk.sorted(Comparator.reverseOrder()).map(Path::toFile).forEach(java.io.File::delete);
        }
    }

    private static Object metric(String metric, String aggregationOverride) throws Exception {
        try (OssieEngine engine = OssieEngine.builder()
                .semanticModelYaml(MODEL)
                .jdbcUrl(jdbcUrl)
                .credentials("sa", "")
                .build()) {
            OssieQuery.Builder q = OssieQuery.builder().factDataset("m");
            q = aggregationOverride == null ? q.values(metric) : q.values(metric, aggregationOverride);
            return engine.execute(q.build())
                    .getRecords()
                    .get(0)
                    .values()
                    .iterator()
                    .next();
        }
    }

    private static void assertMean(String expected, Object actual) {
        assertEquals(0, new BigDecimal(expected).compareTo(new BigDecimal(actual.toString())), "" + actual);
    }

    @Test
    void averageOfIntegersKeepsItsFraction() throws Exception {
        assertMean("2.666667", metric("m.avg_qty", null));
    }

    @Test
    void modelMetricAverageOfIntegersKeepsItsFraction() throws Exception {
        assertMean("2.666667", metric("mean_qty", null));
    }

    @Test
    void averageOfDecimalsKeepsAtLeastSixDecimalPlaces() throws Exception {
        assertMean("50.166667", metric("m.avg_amount", null));
    }

    @Test
    void averageAggregationOverrideKeepsAtLeastSixDecimalPlaces() throws Exception {
        assertMean("50.166667", metric("total_amount", "AVG"));
    }

    @Test
    void averageOfLargeBigintsNeitherOverflowsNorTruncates() throws Exception {
        assertMean("9000000000000000000.5", metric("m.avg_big", null));
    }

    @Test
    void averageOfDoublesStaysDouble() throws Exception {
        Object v = metric("m.avg_ratio", null);
        assertEquals(Double.class, v.getClass());
        assertEquals(1.5, (Double) v);
    }
}
